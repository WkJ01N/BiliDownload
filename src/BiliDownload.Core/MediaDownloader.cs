using System.Diagnostics;
using System.Globalization;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public sealed class MediaDownloader : IDisposable
{
    private const string MissingFfmpeg = "找不到 FFmpeg，请到“设置 → 组件管理”下载安装，或配置已有 ffmpeg.exe 的路径。";
    private const int MaxResumeRetries = 3;
    private const string EarlyEnd = "视频源提前结束传输，媒体文件未下载完整。请重试。";
    private const string UnknownTotal = "视频源未提供文件总长度，无法确认分段下载是否完整。请重试。";
    private readonly HttpClient http;
    private readonly TimeSpan headerTimeout;
    private readonly TimeSpan readTimeout;

    private sealed record Checkpoint(string Key, string? ETag, DateTimeOffset? Modified, long? Total)
    {
        public EntityTagHeaderValue? StrongTag() => EntityTagHeaderValue.TryParse(ETag, out var tag) &&
            !tag.IsWeak && tag.Tag != "*" ? tag : null;
    }

    public MediaDownloader(HttpMessageHandler? handler = null, Func<NetworkSettings>? network = null)
        : this(handler, network, TimeSpan.FromSeconds(12), TimeSpan.FromSeconds(25)) { }

    internal MediaDownloader(HttpMessageHandler? handler, Func<NetworkSettings>? network,
        TimeSpan headerTimeout, TimeSpan readTimeout)
    {
        this.headerTimeout = headerTimeout;
        this.readTimeout = readTimeout;
        http = new(handler ?? NetworkSettings.CreateMediaHandler(network)) { Timeout = Timeout.InfiniteTimeSpan };
        http.DefaultRequestHeaders.UserAgent.ParseAdd(BiliClient.UserAgent);
        http.DefaultRequestHeaders.Referrer = new Uri("https://www.bilibili.com/");
        http.DefaultRequestHeaders.Add("Origin", "https://www.bilibili.com");
        http.DefaultRequestHeaders.AcceptEncoding.ParseAdd("identity");
    }
    public static async Task CheckFfmpegAsync(string executable, CancellationToken ct)
    {
        try { await RunAsync(executable, ["-version"], ct); }
        catch (System.ComponentModel.Win32Exception) { throw new BiliException(MissingFfmpeg); }
    }

    public async Task DownloadPartAsync(StreamPart part, string file, Action<double> progress, CancellationToken ct,
        DownloadTransfer? transfer = null, long? estimatedBytes = null, bool moreParts = false,
        int maxSegments = 1, Action<long, long?>? onBytes = null)
    {
        ct.ThrowIfCancellationRequested();
        MediaTransferException? last = null;
        var candidates = BiliMediaCdn.Prioritize(part.Url, part.Backups);
        for (var idx = 0; idx < candidates.Count; idx++)
        {
            var url = candidates[idx];
            var hasMoreMirrors = idx + 1 < candidates.Count;
            for (var retry = 0; ; retry++)
            {
                ct.ThrowIfCancellationRequested();
                var wroteBytes = false;
                try
                {
                    var shouldTrySegmented = maxSegments > 1 && (
                        estimatedBytes is >= SegmentCoordinator.MinSegmentedBytes ||
                        File.Exists(file + ".seg.json") ||
                        url.IdnHost.EndsWith(".bilivideo.com", StringComparison.OrdinalIgnoreCase));
                    if (shouldTrySegmented && await SegmentedDownloader.TryDownloadAsync(
                            http, part.Key, url, file, maxSegments, headerTimeout, readTimeout, hasMoreMirrors,
                            progress, onBytes, transfer, estimatedBytes, moreParts, () => wroteBytes = true, ct))
                        return;

                    await TransferAsync(part.Key, url, file, progress, ct, transfer, estimatedBytes, moreParts,
                        () => wroteBytes = true, hasMoreMirrors, onBytes);
                    return;
                }
                catch (MediaTransferException ex)
                {
                    ct.ThrowIfCancellationRequested();
                    last = ex;
                    if (BiliMediaCdn.IsSlowHost(url.IdnHost.TrimEnd('.').ToLowerInvariant()) && hasMoreMirrors) break;
                    if (!wroteBytes || retry >= MaxResumeRetries) break;
                    await Task.Delay(TimeSpan.FromMilliseconds(250 << retry), ct);
                }
            }
        }
        ct.ThrowIfCancellationRequested();
        throw last ?? new MediaTransferException("没有可用的安全视频下载地址。");
    }

    private async Task TransferAsync(string key, Uri uri, string file, Action<double> progress, CancellationToken ct,
        DownloadTransfer? transfer, long? estimatedBytes, bool moreParts, Action markWrite,
        bool hasAlternativeMirror = false, Action<long, long?>? onBytes = null)
    {
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(file))!);
        var metadata = file + ".json";
        var checkpoint = await LoadCheckpointAsync(metadata, key, ct);
        var cachedBytes = File.Exists(file) ? new FileInfo(file).Length : 0;
        if (cachedBytes > 0 && cachedBytes == checkpoint?.Total)
        {
            onBytes?.Invoke(cachedBytes, cachedBytes);
            progress(1);
            return;
        }

        var resume = cachedBytes > 0 && (checkpoint?.Total is null || cachedBytes < checkpoint.Total) ? checkpoint : null;
        var validator = resume?.StrongTag() is { } tag ? new RangeConditionHeaderValue(tag) :
            resume?.Modified is { } modified ? new RangeConditionHeaderValue(modified) : null;
        var requestedOffset = validator is null ? 0 : cachedBytes;
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        using var initialResponse = await RequestMediaAsync(uri, requestedOffset, validator, deadline, ct);
        HttpResponseMessage? restart = null;
        if (requestedOffset > 0 && resume?.Total is null && initialResponse.StatusCode == HttpStatusCode.RequestedRangeNotSatisfiable &&
            initialResponse.Content.Headers.ContentRange is { From: null, To: null, Length: { } actualLength } rangeRejected &&
            rangeRejected.Unit.Equals("bytes", StringComparison.OrdinalIgnoreCase) && actualLength <= requestedOffset)
        {
            // A CDN can reject a stale open-ended checkpoint. Probe from zero before replacing it.
            initialResponse.Dispose();
            requestedOffset = 0;
            restart = await RequestMediaAsync(uri, 0, null, deadline, ct);
        }
        using var restartResponse = restart;
        var response = restartResponse ?? initialResponse;

        if (response.StatusCode is not (HttpStatusCode.OK or HttpStatusCode.PartialContent))
            throw HttpError(response.StatusCode);
        if (response.StatusCode == HttpStatusCode.OK && response.Content.Headers.Contains("Content-Range"))
            throw new MediaTransferException("服务器返回的断点范围不匹配，请重试。");
        if (response.Content.Headers.ContentEncoding.Any(value => !value.Equals("identity", StringComparison.OrdinalIgnoreCase)))
            throw new MediaTransferException("视频源返回了不受支持的压缩编码。");

        var offset = 0L;
        var responseLength = response.Content.Headers.ContentLength;
        var total = responseLength;
        var etag = response.Headers.ETag is { IsWeak: false } strong && strong.Tag != "*" ? strong.Tag : null;
        var lastModified = response.Content.Headers.LastModified;
        if (response.StatusCode == HttpStatusCode.PartialContent)
        {
            var range = response.Content.Headers.ContentRange;
            if (range is null || !range.Unit.Equals("bytes", StringComparison.OrdinalIgnoreCase) ||
                range.From != requestedOffset || range.To is not { } lastByte || lastByte == long.MaxValue ||
                range.Length is { } fullLength && lastByte >= fullLength ||
                responseLength is { } bytes && bytes != lastByte - requestedOffset + 1)
                throw new MediaTransferException("服务器返回的断点范围不匹配，请重试。");
            offset = requestedOffset;
            responseLength = lastByte - offset + 1;
            total = range.Length;
            if (offset > 0 && resume is not null)
            {
                var previousTag = resume.StrongTag()?.Tag;
                if (resume.Total is { } previousTotal && (lastByte >= previousTotal || total is not null && total != previousTotal) ||
                    previousTag is not null && etag is not null && previousTag != etag ||
                    (previousTag is null || etag is null) && resume.Modified is not null &&
                    lastModified is not null && resume.Modified != lastModified)
                    throw new MediaTransferException("视频源内容已改变，无法从当前断点续传。");
                total ??= resume.Total;
                etag ??= previousTag;
                lastModified ??= resume.Modified;
            }
            // Without a validator this segment cannot be safely joined to a subsequent range.
            if (total is null && etag is null && lastModified is null)
                throw new MediaTransferException(UnknownTotal);
        }

        var next = new Checkpoint(key, etag, lastModified, total);
        var buffer = new byte[64 * 1024];
        const string stalled = "视频源数据读取超时，请检查网络后重试。";
        await using var source = await ReceiveAsync(token => new ValueTask<Stream>(response.Content.ReadAsStreamAsync(token)),
            deadline, readTimeout, stalled, ct);
        ValueTask<int> ReadNextAsync() => ReceiveAsync(token => source.ReadAsync(buffer.AsMemory(0, ReadSize(buffer.Length, transfer)), token),
            deadline, readTimeout, stalled, ct);
        var count = await ReadNextAsync();
        if (count == 0) throw new MediaTransferException(EarlyEnd);
        if (responseLength is { } expected && count > expected)
            throw new MediaTransferException("视频源返回的数据超出声明的长度。");
        ct.ThrowIfCancellationRequested();

        // Preserve the prior checkpoint until the replacement response delivers a valid first block.
        if (offset == 0) File.Delete(metadata);
        await using var output = new FileStream(file, offset == 0 ? FileMode.Create : FileMode.Append,
            FileAccess.Write, FileShare.Read, bufferSize: 65536, useAsync: true);
        var received = offset;
        var save = offset == 0 || next != checkpoint;
        var stallDetector = new SlowStallDetector();
        do
        {
            if (responseLength is { } length && count > length - (received - offset))
            {
                File.Delete(metadata);
                throw new MediaTransferException("视频源返回的数据超出声明的长度。");
            }
            received += count;
            if (transfer != null)
            {
                var remaining = RemainingBytes(received, total, estimatedBytes, moreParts);
                await transfer.ReadAsync(count, remaining, ct);
            }
            await output.WriteAsync(buffer.AsMemory(0, count), ct);
            if (etag is not null || lastModified is not null) markWrite();
            if (save)
            {
                await SaveCheckpointAsync(metadata, next, ct);
                save = false;
            }
            onBytes?.Invoke(received, total);
            progress(total is > 0 ? (double)received / total.Value : 0);
            if (stallDetector.RecordAndCheckStalled(count, transfer?.SpeedLimitKbPerSecond > 0, hasAlternativeMirror))
            {
                BiliMediaCdn.ReportSlowHost(uri);
                throw new MediaTransferException("当前视频源节点持续过慢，正在切换备用镜像。");
            }
            count = await ReadNextAsync();
        } while (count > 0);
        if (responseLength.HasValue && received - offset != responseLength.Value)
            throw new MediaTransferException(EarlyEnd);
        // A 206 Content-Length only counts this range. Resume with If-Range until a total
        // is known, or let the bounded retry loop switch sources. A complete 200 may be chunked.
        if (response.StatusCode == HttpStatusCode.PartialContent && total is null)
            throw new MediaTransferException(UnknownTotal);
        if (total.HasValue && received != total.Value)
            throw new MediaTransferException(EarlyEnd);
        ct.ThrowIfCancellationRequested();
        onBytes?.Invoke(received, total ?? received);
        progress(1);
    }

    private async Task<HttpResponseMessage> RequestMediaAsync(Uri uri, long offset, RangeConditionHeaderValue? validator,
        CancellationTokenSource deadline, CancellationToken ct)
    {
        for (var redirects = 0; ; redirects++)
        {
            using var request = new HttpRequestMessage(HttpMethod.Get, uri);
            if (validator != null)
            {
                request.Headers.Range = new RangeHeaderValue(offset, null);
                request.Headers.IfRange = validator;
            }
            var response = await ReceiveAsync(token => new ValueTask<HttpResponseMessage>(
                http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, token)), deadline, headerTimeout,
                "连接视频源或等待响应超时。", ct);
            if (ct.IsCancellationRequested)
            {
                response.Dispose();
                ct.ThrowIfCancellationRequested();
            }
            if (!BiliMediaCdn.IsRedirect(response.StatusCode)) return response;

            using (response)
            {
                if (redirects >= BiliMediaCdn.MaxRedirects)
                    throw new MediaTransferException("视频源重定向次数过多。");
                uri = BiliMediaCdn.ResolveRedirect(uri, response.Headers.Location) ??
                    throw new MediaTransferException("视频源没有提供安全的 HTTPS 重定向地址。");
            }
        }
    }

    private static async ValueTask<T> ReceiveAsync<T>(Func<CancellationToken, ValueTask<T>> receive,
        CancellationTokenSource deadline, TimeSpan timeout, string timeoutMessage, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        deadline.CancelAfter(timeout);
        try { return await receive(deadline.Token); }
        catch (Exception ex) when (ex is HttpRequestException or IOException or SocketException or
            AuthenticationException or TimeoutException or OperationCanceledException)
        {
            ct.ThrowIfCancellationRequested();
            if (ex is HttpRequestException { StatusCode: { } status }) throw HttpError(status);
            throw new MediaTransferException(TransferMessage(ex, timeoutMessage), ex);
        }
        finally { deadline.CancelAfter(Timeout.InfiniteTimeSpan); }
    }

    private static string TransferMessage(Exception error, string timeoutMessage)
    {
        // HttpClient wraps transport errors differently before headers and during body reads.
        for (Exception? cause = error; cause != null; cause = cause.InnerException)
        {
            var reason = cause switch
            {
                HttpRequestException request => request.HttpRequestError,
                HttpIOException read => read.HttpRequestError,
                _ => HttpRequestError.Unknown
            };
            if (reason == HttpRequestError.NameResolutionError ||
                cause is SocketException { SocketErrorCode: SocketError.HostNotFound or SocketError.NoData or SocketError.TryAgain or SocketError.NoRecovery })
                return "视频源域名解析失败，请检查网络或 DNS 设置。";
            if (reason == HttpRequestError.SecureConnectionError || cause is AuthenticationException)
                return "视频源 TLS 握手失败，请检查系统时间和网络设置。";
            if (reason == HttpRequestError.ResponseEnded || cause is EndOfStreamException) return EarlyEnd;
            if (cause is TimeoutException or OperationCanceledException or SocketException { SocketErrorCode: SocketError.TimedOut })
                return timeoutMessage;
        }
        return "视频源连接中断，请检查网络后重试。";
    }

    private static Exception HttpError(HttpStatusCode status) => status == HttpStatusCode.PreconditionFailed
        ? new BiliException("视频源请求受限，请稍后重试。可尝试登录账号后重试，登录不保证解除限制。",
            BiliErrorKind.RequestRestricted, httpStatus: 412)
        : new MediaTransferException($"视频源返回 HTTP {(int)status}。");

    private static async Task<Checkpoint?> LoadCheckpointAsync(string metadata, string key, CancellationToken ct)
    {
        if (!File.Exists(metadata) || new FileInfo(metadata).Length > 64 * 1024) return null;
        try
        {
            var checkpoint = JsonSerializer.Deserialize<Checkpoint>(await File.ReadAllTextAsync(metadata, ct));
            return checkpoint?.Key == key ? checkpoint : null;
        }
        catch (JsonException) { return null; }
    }

    private static async Task SaveCheckpointAsync(string metadata, Checkpoint checkpoint, CancellationToken ct)
    {
        var draft = metadata + ".tmp";
        try
        {
            await File.WriteAllTextAsync(draft, JsonSerializer.Serialize(checkpoint), ct);
            File.Move(draft, metadata, overwrite: true);
        }
        finally { File.Delete(draft); }
    }

    internal static int ReadSize(int capacity, DownloadTransfer? transfer) =>
        transfer?.SpeedLimitKbPerSecond is > 0 and var limit ? (int)Math.Min(capacity, (long)limit * 512) : capacity;

    private static long? RemainingBytes(long received, long? total, long? estimate, bool moreParts)
    {
        if (!moreParts && total.HasValue) return Math.Max(0, total.Value - received);
        return estimate is { } size && size > received && (!total.HasValue || size > total.Value) ? size - received : null;
    }

    public static Task MergeAsync(string ffmpeg, IReadOnlyList<string> videos, string? audio, string output, CancellationToken ct) =>
        MergeAsync(ffmpeg, videos, audio, output, ct, onProgress: null);

    public static async Task MergeAsync(string ffmpeg, IReadOnlyList<string> videos, string? audio, string output, CancellationToken ct,
        Func<double, Task>? onProgress)
    {
        var args = new List<string> { "-hide_banner", "-loglevel", onProgress == null ? "error" : "info", "-nostdin", "-y" };
        if (videos.Count == 1) args.AddRange(["-i", videos[0]]);
        else
        {
            // Generated local basenames only; no shell or user text enters the concat file.
            var concat = Path.Combine(Path.GetDirectoryName(videos[0])!, "segments.txt");
            await File.WriteAllLinesAsync(concat, videos.Select(v => "file '" + Path.GetFileName(v) + "'"), ct);
            args.AddRange(["-f", "concat", "-safe", "1", "-i", concat]);
        }
        if (audio != null) args.AddRange(["-i", audio, "-map", "0:v:0", "-map", "1:a:0"]);
        args.AddRange(["-c", "copy", "-movflags", "+faststart"]);
        if (onProgress != null) args.AddRange(["-nostats", "-progress", "pipe:1"]);
        args.AddRange(["-f", "mp4", output]);
        var tracker = onProgress == null ? null : new FfmpegProgressTracker(onProgress);
        try
        {
            await RunWithDiagnosticsAsync(ffmpeg, args, ct,
                onOutputLine: tracker == null ? null : tracker.ReportAsync,
                onDiagnosticLine: tracker == null ? null : tracker.ReadDiagnostic);
        }
        catch (System.ComponentModel.Win32Exception) { throw new BiliException(MissingFfmpeg); }
        if (!File.Exists(output) || new FileInfo(output).Length == 0) throw new BiliException("合并未生成有效文件。");
    }
    internal static Task RunAsync(string executable, IEnumerable<string> arguments, CancellationToken ct, bool requireAudio = false) =>
        RunWithDiagnosticsAsync(executable, arguments, ct, requireAudio);

    internal static async Task<string> RunWithDiagnosticsAsync(string executable, IEnumerable<string> arguments, CancellationToken ct,
        bool requireAudio = false, string? workingDirectory = null, Func<string, Task>? onOutputLine = null,
        Action<string>? onDiagnosticLine = null)
    {
        ct.ThrowIfCancellationRequested();
        using var process = new Process { StartInfo = new ProcessStartInfo(executable) {
            UseShellExecute = false, CreateNoWindow = true, RedirectStandardError = true, RedirectStandardOutput = true } };
        if (workingDirectory != null) process.StartInfo.WorkingDirectory = workingDirectory;
        foreach (var argument in arguments) process.StartInfo.ArgumentList.Add(argument);
        process.Start();
        using var registration = ct.Register(() => KillProcess(process));
        var errors = ReadBoundedTextAsync(process.StandardError, 4 * 1024 * 1024, ct, onDiagnosticLine);
        var output = onOutputLine == null ? DrainTextAsync(process.StandardOutput, ct) : ReadOutputLinesAsync();
        // A cancelled run must release files before the caller removes the partial output.
        await Task.WhenAll(process.WaitForExitAsync(), output, errors);
        ct.ThrowIfCancellationRequested();
        var diagnostic = await errors;
        if (process.ExitCode != 0 && requireAudio && diagnostic.Contains("matches no streams", StringComparison.OrdinalIgnoreCase))
            throw new BiliException("此视频没有音轨，可返回解析页保存视频。", BiliErrorKind.NoAudio);
        // Do not surface stderr: it can contain signed source URLs or local sensitive paths.
        if (process.ExitCode != 0) throw new BiliException("FFmpeg 处理失败，请确认媒体源完整、目标目录可写且 FFmpeg 可运行。");
        return diagnostic;

        async Task ReadOutputLinesAsync()
        {
            try
            {
                while (await process.StandardOutput.ReadLineAsync(ct).ConfigureAwait(false) is { } line)
                    await onOutputLine!(line).ConfigureAwait(false);
            }
            catch
            {
                KillProcess(process);
                throw;
            }
        }
    }

    internal static void KillProcess(Process process)
    {
        try { if (!process.HasExited) process.Kill(true); }
        catch (Exception ex) when (ex is InvalidOperationException or System.ComponentModel.Win32Exception) { }
    }

    private static async Task<string> ReadBoundedTextAsync(StreamReader reader, int maxChars, CancellationToken ct,
        Action<string>? onLine)
    {
        var sb = new System.Text.StringBuilder();
        if (onLine != null)
        {
            while (await reader.ReadLineAsync(ct).ConfigureAwait(false) is { } line)
            {
                onLine(line);
                var remaining = maxChars - sb.Length;
                if (remaining > 0) sb.AppendLine(line[..Math.Min(line.Length, remaining)]);
            }
            return sb.ToString();
        }
        var buffer = new char[8192];
        while (true)
        {
            var read = await reader.ReadAsync(buffer.AsMemory(), ct);
            if (read == 0) break;
            var remaining = maxChars - sb.Length;
            if (remaining > 0) sb.Append(buffer, 0, Math.Min(read, remaining));
        }
        return sb.ToString();
    }

    private static async Task DrainTextAsync(StreamReader reader, CancellationToken ct)
    {
        var buffer = new char[8192];
        while (await reader.ReadAsync(buffer.AsMemory(), ct) > 0) { }
    }
    public void Dispose() => http.Dispose();
}

internal static class DownloadProgressMath
{
    public const double DefaultVideoWeight = 0.92;
    public const double DefaultAudioWeight = 0.08;

    public static double ComputeComposite(
        ReadOnlySpan<long> received,
        ReadOnlySpan<long> total,
        ReadOnlySpan<double> fraction,
        int videoPartCount,
        long? estimatedTotalBytes,
        double previousProgress = 0)
    {
        var count = Math.Min(received.Length, Math.Min(total.Length, fraction.Length));
        if (count == 0) return Math.Clamp(previousProgress, 0, 1);

        long sumRecv = 0;
        long knownTotal = 0;
        var unknownCount = 0;
        var allDone = true;
        for (var i = 0; i < count; i++)
        {
            sumRecv += Math.Max(0L, received[i]);
            if (total[i] > 0) knownTotal += total[i];
            else unknownCount++;
            if (fraction[i] < 1.0) allDone = false;
        }
        if (allDone) return 1.0;

        double raw;
        if (unknownCount == 0 && knownTotal > 0)
        {
            raw = Math.Clamp((double)sumRecv / knownTotal, 0, 1);
        }
        else if (count == 2 && videoPartCount == 1)
        {
            var r0 = Math.Max(0L, received[0]);
            var r1 = Math.Max(0L, received[1]);
            var t0 = total[0];
            var t1 = total[1];
            var estVideo = t0 > 0
                ? t0
                : estimatedTotalBytes is > 0 and var est && est > t1
                    ? Math.Max(r0, est - Math.Max(t1, r1))
                    : t1 > 0
                        ? Math.Max(r0, t1 * 11L)
                        : 0L;
            var estAudio = t1 > 0
                ? t1
                : estimatedTotalBytes is > 0 and var est2 && est2 > t0
                    ? Math.Max(r1, est2 - Math.Max(t0, r0))
                    : t0 > 0
                        ? Math.Max(r1, Math.Max(1L, t0 / 11L))
                        : 0L;
            var combinedTotal = estVideo + estAudio;
            raw = combinedTotal > 0 && sumRecv > 0
                ? Math.Clamp((double)sumRecv / Math.Max(combinedTotal, sumRecv), 0, 0.99)
                : Math.Clamp(
                    DefaultVideoWeight * Math.Clamp(fraction[0], 0, 1) +
                    DefaultAudioWeight * Math.Clamp(fraction[1], 0, 1),
                    0, 0.99);
        }
        else if (estimatedTotalBytes is > 0 and var estTotal && sumRecv > 0)
        {
            var denom = Math.Max(estTotal, Math.Max(knownTotal, sumRecv));
            raw = Math.Clamp((double)sumRecv / denom, 0, 0.99);
        }
        else
        {
            double avg = 0;
            for (var i = 0; i < count; i++) avg += Math.Clamp(fraction[i], 0, 1);
            raw = Math.Clamp(avg / count, 0, 0.99);
        }

        return Math.Clamp(Math.Max(previousProgress, raw), 0, 1);
    }
}

internal sealed class FfmpegProgressTracker(Func<double, Task> publish)
{
    private static readonly Regex ClockPattern = new(@"^(?<h>\d+):(?<m>\d{2}):(?<s>\d{2}(?:\.\d+)?)$", RegexOptions.Compiled);
    private double durationSeconds;
    private double lastFraction;

    internal static bool TryParseClockSeconds(ReadOnlySpan<char> text, out double seconds)
    {
        var trimmed = text.Trim().ToString();
        var match = ClockPattern.Match(trimmed);
        if (match.Success &&
            long.TryParse(match.Groups["h"].ValueSpan, NumberStyles.Integer, CultureInfo.InvariantCulture, out var hours) &&
            int.TryParse(match.Groups["m"].ValueSpan, NumberStyles.Integer, CultureInfo.InvariantCulture, out var minutes) &&
            double.TryParse(match.Groups["s"].ValueSpan, NumberStyles.Float, CultureInfo.InvariantCulture, out var secs) &&
            double.IsFinite(secs) && secs >= 0)
        {
            seconds = hours * 3600d + minutes * 60d + secs;
            return seconds > 0;
        }
        seconds = 0;
        return false;
    }

    internal void ReadDiagnostic(string line)
    {
        const string prefix = "Duration:";
        var text = line.AsSpan().TrimStart();
        if (Volatile.Read(ref durationSeconds) > 0 || !text.StartsWith(prefix, StringComparison.Ordinal)) return;
        var comma = text.IndexOf(',');
        if (comma > prefix.Length && TryParseClockSeconds(text[prefix.Length..comma], out var seconds))
            Volatile.Write(ref durationSeconds, seconds);
    }

    internal Task ReportAsync(string line)
    {
        if (string.Equals(line, "progress=end", StringComparison.Ordinal))
        {
            if (lastFraction >= 1) return Task.CompletedTask;
            lastFraction = 1;
            return publish(1);
        }

        var duration = Volatile.Read(ref durationSeconds);
        if (duration <= 0) return Task.CompletedTask;

        double? elapsedSeconds = null;
        if (line.StartsWith("out_time_us=", StringComparison.Ordinal))
        {
            if (long.TryParse(line.AsSpan("out_time_us=".Length), NumberStyles.Integer, CultureInfo.InvariantCulture, out var us) && us >= 0)
                elapsedSeconds = us / 1_000_000d;
        }
        else if (line.StartsWith("out_time=", StringComparison.Ordinal))
        {
            if (TryParseClockSeconds(line.AsSpan("out_time=".Length), out var secs))
                elapsedSeconds = secs;
        }

        if (elapsedSeconds is not { } elapsed) return Task.CompletedTask;
        var fraction = Math.Clamp(elapsed / duration, 0, 1);
        if (fraction <= lastFraction) return Task.CompletedTask;
        lastFraction = fraction;
        return publish(fraction);
    }
}
