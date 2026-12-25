using System.Net;
using System.Net.Http.Headers;
using System.Text.Json;
using Microsoft.Win32.SafeHandles;

namespace BiliDownload.Core;

internal sealed class DownloadSegment
{
    public long Start { get; init; }
    public long Current { get; set; }
    public long End { get; set; }
    public bool Active { get; set; }
    public bool Completed => Current > End;
    public long Remaining => Math.Max(0L, End - Current + 1L);
}

internal sealed record SegmentedCheckpoint(
    string Key,
    string? ETag,
    DateTimeOffset? Modified,
    long Total,
    SegmentedRangeState[] Segments);

internal sealed record SegmentedRangeState(long Start, long Current, long End);

internal sealed class SegmentCoordinator
{
    public const long MinSegmentedBytes = 4L * 1024 * 1024;
    public const long MinStealRemainingBytes = 2L * 1024 * 1024;

    private readonly object gate = new();
    private readonly List<DownloadSegment> segments = [];
    public long TotalBytes { get; }

    public SegmentCoordinator(long totalBytes, IEnumerable<SegmentedRangeState> initial)
    {
        TotalBytes = totalBytes;
        foreach (var range in initial)
        {
            if (range.Start < 0 || range.End < range.Start || range.End >= totalBytes || range.Current < range.Start)
                continue;
            segments.Add(new DownloadSegment
            {
                Start = range.Start,
                Current = Math.Min(range.Current, range.End + 1),
                End = range.End,
            });
        }
    }

    public static SegmentCoordinator CreateUniform(long totalBytes, int threadCount)
    {
        var count = Math.Clamp(threadCount, 1, 6);
        var chunk = totalBytes / count;
        var list = new List<SegmentedRangeState>(count);
        for (var i = 0; i < count; i++)
        {
            var start = i * chunk;
            var end = i == count - 1 ? totalBytes - 1 : (i + 1) * chunk - 1;
            list.Add(new SegmentedRangeState(start, start, end));
        }
        return new SegmentCoordinator(totalBytes, list);
    }

    public long CompletedBytes()
    {
        lock (gate)
        {
            long sum = 0;
            foreach (var seg in segments) sum += Math.Max(0L, Math.Min(seg.Current, seg.End + 1) - seg.Start);
            return sum;
        }
    }

    public bool IsAllCompleted()
    {
        lock (gate) return segments.Count > 0 && segments.All(s => s.Completed);
    }

    /// <summary>Claims an idle unfinished segment, or steals the upper half of the largest active segment.</summary>
    public DownloadSegment? ClaimOrSteal()
    {
        lock (gate)
        {
            var idle = segments.FirstOrDefault(s => !s.Active && !s.Completed);
            if (idle != null)
            {
                idle.Active = true;
                return idle;
            }

            DownloadSegment? donor = null;
            long maxRemaining = MinStealRemainingBytes - 1;
            foreach (var candidate in segments)
            {
                if (candidate.Active && candidate.Remaining > maxRemaining)
                {
                    donor = candidate;
                    maxRemaining = candidate.Remaining;
                }
            }
            if (donor == null) return null;

            var splitStart = donor.Current + (donor.Remaining / 2);
            if (splitStart <= donor.Current || splitStart > donor.End) return null;

            var stolen = new DownloadSegment
            {
                Start = splitStart,
                Current = splitStart,
                End = donor.End,
                Active = true,
            };
            donor.End = splitStart - 1;
            segments.Add(stolen);
            return stolen;
        }
    }

    public void Advance(DownloadSegment segment, int bytes)
    {
        lock (gate) segment.Current += bytes;
    }

    public (long Current, long End) SnapshotBounds(DownloadSegment segment)
    {
        lock (gate) return (segment.Current, segment.End);
    }

    public void Release(DownloadSegment segment)
    {
        lock (gate) segment.Active = false;
    }

    public SegmentedRangeState[] SnapshotRanges()
    {
        lock (gate) return segments.Select(s => new SegmentedRangeState(s.Start, s.Current, s.End)).ToArray();
    }
}

internal sealed class SlowStallDetector
{
    public const long MinBytesPerSecond = 150L * 1024;
    public const int WindowSeconds = 10;

    private readonly object gate = new();
    private readonly Func<long> clockMs;
    private readonly long minBytesPerSecond;
    private readonly long windowMs;
    private long windowStartMs;
    private long windowBytes;

    public SlowStallDetector(
        Func<long>? clockMs = null,
        long minBytesPerSecond = MinBytesPerSecond,
        long windowMs = WindowSeconds * 1000L)
    {
        this.clockMs = clockMs ?? (() => Environment.TickCount64);
        this.minBytesPerSecond = minBytesPerSecond;
        this.windowMs = windowMs;
        windowStartMs = this.clockMs();
    }

    public bool RecordAndCheckStalled(long bytesDelta, bool hasSpeedLimit, bool hasAlternativeMirror)
    {
        if (hasSpeedLimit || !hasAlternativeMirror)
        {
            Reset();
            return false;
        }
        lock (gate)
        {
            var now = clockMs();
            windowBytes += Math.Max(0L, bytesDelta);
            var elapsed = now - windowStartMs;
            if (elapsed < windowMs) return false;
            var bps = windowBytes * 1000L / Math.Max(1L, elapsed);
            if (bps < minBytesPerSecond) return true;
            windowStartMs = now;
            windowBytes = 0;
            return false;
        }
    }

    public void Reset()
    {
        lock (gate)
        {
            windowStartMs = clockMs();
            windowBytes = 0;
        }
    }
}

internal static class SegmentedDownloader
{
    internal const int BufferBytes = 256 * 1024;
    private const long CheckpointIntervalMs = 1500;
    private const long ProgressIntervalMs = 180;

    internal static string SegmentMetadataPath(string file) => file + ".seg.json";

    internal static async Task<bool> TryDownloadAsync(
        HttpClient http,
        string key,
        Uri uri,
        string file,
        int threads,
        TimeSpan headerTimeout,
        TimeSpan readTimeout,
        bool hasAlternativeMirror,
        Action<double> progress,
        Action<long, long?>? onBytes,
        DownloadTransfer? transfer,
        long? estimatedBytes,
        bool moreParts,
        Action markWrite,
        CancellationToken ct)
    {
        if (threads <= 1) return false;
        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(file))!);
        var segMeta = SegmentMetadataPath(file);
        var saved = await LoadCheckpointAsync(segMeta, key, ct);
        if (saved != null && File.Exists(file) && new FileInfo(file).Length == saved.Total)
        {
            var existingCoord = new SegmentCoordinator(saved.Total, saved.Segments);
            if (existingCoord.IsAllCompleted())
            {
                onBytes?.Invoke(saved.Total, saved.Total);
                progress(1);
                return true;
            }
        }

        // Probe range support with a 1-byte Range GET (some Bilibili CDNs reject HEAD).
        using var probeDeadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        using var probeResp = await SendRangeAsync(http, uri, 0, 0, null, headerTimeout, probeDeadline, ct);
        if (probeResp.StatusCode != HttpStatusCode.PartialContent) return false;
        var range = probeResp.Content.Headers.ContentRange;
        if (range is null || !range.Unit.Equals("bytes", StringComparison.OrdinalIgnoreCase) ||
            range.From != 0 || range.To != 0 || range.Length is not { } total || total < SegmentCoordinator.MinSegmentedBytes)
            return false;
        if (probeResp.Content.Headers.ContentEncoding.Any(v => !v.Equals("identity", StringComparison.OrdinalIgnoreCase)))
            return false;

        var etag = probeResp.Headers.ETag is { IsWeak: false } strong && strong.Tag != "*" ? strong.Tag : null;
        var modified = probeResp.Content.Headers.LastModified;
        var validator = etag != null ? new RangeConditionHeaderValue(new EntityTagHeaderValue(etag))
            : modified.HasValue ? new RangeConditionHeaderValue(modified.Value) : null;
        if (validator is null) return false;

        SegmentCoordinator coordinator;
        var canResume = saved != null &&
            saved.Total == total &&
            File.Exists(file) &&
            new FileInfo(file).Length == total &&
            (saved.ETag == null || etag == null || saved.ETag == etag) &&
            (saved.Modified == null || modified == null || saved.Modified == modified);

        if (canResume && saved != null)
        {
            coordinator = new SegmentCoordinator(total, saved.Segments);
        }
        else
        {
            File.Delete(segMeta);
            File.Delete(file + ".json");
            using (var prealloc = new FileStream(file, FileMode.Create, FileAccess.Write, FileShare.ReadWrite))
                prealloc.SetLength(total);
            coordinator = SegmentCoordinator.CreateUniform(total, threads);
            await SaveCheckpointAsync(segMeta, new SegmentedCheckpoint(key, etag, modified, total, coordinator.SnapshotRanges()), ct);
        }

        using var stallCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var stallDetector = new SlowStallDetector();
        var stalledOut = 0;
        var lastCheckpointMs = Environment.TickCount64;
        var lastProgressMs = 0L;
        var checkpointGate = new SemaphoreSlim(1, 1);

        void EmitProgress(bool force)
        {
            var now = Environment.TickCount64;
            if (!force && now - lastProgressMs < ProgressIntervalMs) return;
            lastProgressMs = now;
            var done = coordinator.CompletedBytes();
            onBytes?.Invoke(done, total);
            progress(total > 0 ? Math.Clamp((double)done / total, 0, 1) : 0);
        }

        async Task PersistCheckpointAsync(bool force)
        {
            var now = Environment.TickCount64;
            if (!force && now - lastCheckpointMs < CheckpointIntervalMs) return;
            if (!await checkpointGate.WaitAsync(0, CancellationToken.None)) return;
            try
            {
                lastCheckpointMs = Environment.TickCount64;
                await SaveCheckpointAsync(segMeta, new SegmentedCheckpoint(key, etag, modified, total, coordinator.SnapshotRanges()), CancellationToken.None);
            }
            catch { }
            finally { checkpointGate.Release(); }
        }

        EmitProgress(force: true);
        using SafeFileHandle handle = File.OpenHandle(file, FileMode.Open, FileAccess.Write, FileShare.ReadWrite, FileOptions.Asynchronous | FileOptions.RandomAccess);

        async Task RunWorkerAsync()
        {
            var buffer = new byte[BufferBytes];
            while (!stallCts.IsCancellationRequested)
            {
                var segment = coordinator.ClaimOrSteal();
                if (segment == null) return;
                try
                {
                    while (!stallCts.IsCancellationRequested)
                    {
                        var (current, end) = coordinator.SnapshotBounds(segment);
                        if (current > end) break;
                        using var segDeadline = CancellationTokenSource.CreateLinkedTokenSource(stallCts.Token);
                        using var response = await SendRangeAsync(http, uri, current, end, validator, headerTimeout, segDeadline, stallCts.Token);
                        if (response.StatusCode == HttpStatusCode.PreconditionFailed)
                            throw new BiliException("视频源请求受限，请稍后重试。未登录时可尝试登录后重试，登录不保证解除限制。",
                                BiliErrorKind.RequestRestricted, httpStatus: 412);
                        if (response.StatusCode != HttpStatusCode.PartialContent)
                            throw new MediaTransferException($"视频源返回 HTTP {(int)response.StatusCode}。");
                        var cr = response.Content.Headers.ContentRange;
                        if (cr is null || !cr.Unit.Equals("bytes", StringComparison.OrdinalIgnoreCase) || cr.From != current)
                            throw new MediaTransferException("服务器返回的断点范围不匹配，请重试。");

                        await using var stream = await ReadWithTimeoutAsync(
                            token => new ValueTask<Stream>(response.Content.ReadAsStreamAsync(token)),
                            segDeadline, readTimeout, "视频源数据读取超时，请检查网络后重试。", stallCts.Token);

                        while (!stallCts.IsCancellationRequested)
                        {
                            var (pos, boundEnd) = coordinator.SnapshotBounds(segment);
                            if (pos > boundEnd) break;
                            var maxWant = (int)Math.Min(MediaDownloader.ReadSize(buffer.Length, transfer), boundEnd - pos + 1);
                            var read = await ReadWithTimeoutAsync(
                                token => stream.ReadAsync(buffer.AsMemory(0, maxWant), token),
                                segDeadline, readTimeout, "视频源数据读取超时，请检查网络后重试。", stallCts.Token);
                            if (read <= 0) break;

                            if (transfer != null)
                            {
                                var remaining = moreParts && estimatedBytes is > 0
                                    ? Math.Max(0, estimatedBytes.Value - coordinator.CompletedBytes())
                                    : Math.Max(0, total - coordinator.CompletedBytes());
                                await transfer.ReadAsync(read, remaining, stallCts.Token);
                            }

                            await RandomAccess.WriteAsync(handle, buffer.AsMemory(0, read), pos, stallCts.Token);
                            coordinator.Advance(segment, read);
                            markWrite();
                            EmitProgress(force: false);
                            await PersistCheckpointAsync(force: false);

                            if (stallDetector.RecordAndCheckStalled(
                                    read,
                                    hasSpeedLimit: transfer?.SpeedLimitKbPerSecond > 0,
                                    hasAlternativeMirror: hasAlternativeMirror))
                            {
                                Interlocked.Exchange(ref stalledOut, 1);
                                BiliMediaCdn.ReportSlowHost(uri);
                                stallCts.Cancel();
                                return;
                            }
                        }
                        var (afterPos, afterEnd) = coordinator.SnapshotBounds(segment);
                        if (afterPos <= afterEnd)
                            throw new MediaTransferException("视频源提前结束传输，媒体文件未下载完整。请重试。");
                    }
                }
                finally
                {
                    coordinator.Release(segment);
                }
            }
        }

        try
        {
            var workers = Enumerable.Range(0, threads).Select(_ => RunWorkerAsync()).ToArray();
            await Task.WhenAll(workers);
        }
        catch (OperationCanceledException) when (stalledOut == 1 && !ct.IsCancellationRequested)
        {
            await PersistCheckpointAsync(force: true);
            throw new MediaTransferException("当前视频源节点持续过慢，正在切换备用镜像。");
        }
        catch
        {
            await PersistCheckpointAsync(force: true);
            throw;
        }

        if (stalledOut == 1 && !ct.IsCancellationRequested)
        {
            await PersistCheckpointAsync(force: true);
            throw new MediaTransferException("当前视频源节点持续过慢，正在切换备用镜像。");
        }

        ct.ThrowIfCancellationRequested();
        if (!coordinator.IsAllCompleted())
        {
            await PersistCheckpointAsync(force: true);
            throw new MediaTransferException("视频源提前结束传输，媒体文件未下载完整。请重试。");
        }

        File.Delete(segMeta);
        onBytes?.Invoke(total, total);
        progress(1);
        return true;
    }

    private static async Task<HttpResponseMessage> SendRangeAsync(
        HttpClient http, Uri uri, long from, long to, RangeConditionHeaderValue? validator,
        TimeSpan headerTimeout, CancellationTokenSource deadline, CancellationToken ct)
    {
        for (var redirects = 0; ; redirects++)
        {
            using var req = new HttpRequestMessage(HttpMethod.Get, uri);
            req.Headers.Range = new RangeHeaderValue(from, to);
            if (validator != null) req.Headers.IfRange = validator;
            var resp = await ReadWithTimeoutAsync(
                token => new ValueTask<HttpResponseMessage>(http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, token)),
                deadline, headerTimeout, "连接视频源或等待响应超时。", ct);
            if (ct.IsCancellationRequested)
            {
                resp.Dispose();
                ct.ThrowIfCancellationRequested();
            }
            if (!BiliMediaCdn.IsRedirect(resp.StatusCode)) return resp;
            using (resp)
            {
                if (redirects >= BiliMediaCdn.MaxRedirects)
                    throw new MediaTransferException("视频源重定向次数过多。");
                uri = BiliMediaCdn.ResolveRedirect(uri, resp.Headers.Location)
                    ?? throw new MediaTransferException("视频源没有提供安全的 HTTPS 重定向地址。");
            }
        }
    }

    private static async ValueTask<T> ReadWithTimeoutAsync<T>(
        Func<CancellationToken, ValueTask<T>> op,
        CancellationTokenSource deadline, TimeSpan timeout, string message, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        deadline.CancelAfter(timeout);
        try { return await op(deadline.Token); }
        catch (Exception ex) when (ex is HttpRequestException or IOException or TimeoutException or OperationCanceledException)
        {
            ct.ThrowIfCancellationRequested();
            throw new MediaTransferException(message, ex);
        }
        finally { deadline.CancelAfter(Timeout.InfiniteTimeSpan); }
    }

    private static async Task<SegmentedCheckpoint?> LoadCheckpointAsync(string path, string key, CancellationToken ct)
    {
        if (!File.Exists(path) || new FileInfo(path).Length > 128 * 1024) return null;
        try
        {
            var cp = JsonSerializer.Deserialize<SegmentedCheckpoint>(await File.ReadAllTextAsync(path, ct));
            return cp?.Key == key && cp.Total > 0 && cp.Segments is { Length: > 0 } ? cp : null;
        }
        catch { return null; }
    }

    private static async Task SaveCheckpointAsync(string path, SegmentedCheckpoint checkpoint, CancellationToken ct)
    {
        var draft = path + ".tmp";
        try
        {
            await File.WriteAllTextAsync(draft, JsonSerializer.Serialize(checkpoint), ct);
            File.Move(draft, path, overwrite: true);
        }
        finally { File.Delete(draft); }
    }
}
