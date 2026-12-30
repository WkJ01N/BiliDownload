using System.ComponentModel;
using System.Globalization;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public delegate Task NativeGpuDanmakuBurnDelegate(
    string inputMp4,
    string outputMp4,
    IReadOnlyList<DanmakuComment> comments,
    DanmakuStyleSettings style,
    Func<double?, bool, Task>? progress,
    CancellationToken ct);

internal interface IDanmakuMuxer
{
    bool HasNativeGpuBurn => false;
    Task CheckCapabilitiesAsync(string ffmpeg, BiliDanmakuFormat format, CancellationToken ct);
    Task<bool> TryNativeBurnAsync(
        string mergedMp4,
        string outputMp4,
        IReadOnlyList<DanmakuComment> comments,
        DanmakuStyleSettings style,
        Func<double?, bool, Task>? progress,
        CancellationToken ct) => Task.FromResult(false);
    Task MuxAsync(string ffmpeg, BiliDanmakuFormat format, IReadOnlyList<string> videos, string? audio,
        ReadOnlyMemory<byte> ass, string work, string output, Func<double?, bool, Task>? progress, CancellationToken ct);
}

public sealed class DanmakuMuxer : IDanmakuMuxer
{
    private const string AssFile = "danmaku.ass";
    private const string ConcatFile = "danmaku-segments.txt";
    private const string SoftwareEncoder = "libopenh264";
    private static readonly string[] Encoders = ["h264_nvenc", "h264_qsv", "h264_amf", "h264_mf", SoftwareEncoder];
    private readonly Func<string, string, CancellationToken, Task<string?>> readCapabilities;
    private readonly RunFfmpeg run;
    private readonly Func<bool>? nativeGpuAvailable;
    private readonly NativeGpuDanmakuBurnDelegate? nativeGpuBurn;

    internal delegate Task RunFfmpeg(string executable, IReadOnlyList<string> args, string work,
        Func<string, Task>? onOutput, Action<string>? onDiagnostic, CancellationToken ct);

    public DanmakuMuxer(Func<bool>? nativeGpuAvailable = null, NativeGpuDanmakuBurnDelegate? nativeGpuBurn = null)
        : this(AudioExporter.ReadCapabilitiesAsync, async (executable, args, work, onOutput, onDiagnostic, ct) =>
        {
            await MediaDownloader.RunWithDiagnosticsAsync(executable, args, ct,
                workingDirectory: work, onOutputLine: onOutput, onDiagnosticLine: onDiagnostic);
        }, nativeGpuAvailable, nativeGpuBurn) { }

    internal DanmakuMuxer(Func<string, string, CancellationToken, Task<string?>> readCapabilities, RunFfmpeg run,
        Func<bool>? nativeGpuAvailable = null, NativeGpuDanmakuBurnDelegate? nativeGpuBurn = null)
    {
        this.readCapabilities = readCapabilities;
        this.run = run;
        this.nativeGpuAvailable = nativeGpuAvailable;
        this.nativeGpuBurn = nativeGpuBurn;
    }

    public bool HasNativeGpuBurn => nativeGpuBurn != null && (nativeGpuAvailable?.Invoke() ?? true);

    public static async Task<bool> SupportsAsync(string executable, BiliDanmakuFormat format, CancellationToken ct = default) =>
        (await GetEncodersAsync(executable, format, AudioExporter.ReadCapabilitiesAsync, ct)).Length > 0;

    public Task CheckCapabilitiesAsync(string ffmpeg, BiliDanmakuFormat format, CancellationToken ct) =>
        format == BiliDanmakuFormat.BurnMp4 && HasNativeGpuBurn
            ? Task.CompletedTask
            : RequireEncodersAsync(ffmpeg, format, ct);

    public async Task<bool> TryNativeBurnAsync(
        string mergedMp4,
        string outputMp4,
        IReadOnlyList<DanmakuComment> comments,
        DanmakuStyleSettings style,
        Func<double?, bool, Task>? progress,
        CancellationToken ct)
    {
        if (!HasNativeGpuBurn || nativeGpuBurn == null || comments.Count == 0) return false;
        await nativeGpuBurn(mergedMp4, outputMp4, comments, style, progress, ct).ConfigureAwait(false);
        return File.Exists(outputMp4) && new FileInfo(outputMp4).Length > 0;
    }

    private async Task<string[]> RequireEncodersAsync(string ffmpeg, BiliDanmakuFormat format, CancellationToken ct)
    {
        ct.ThrowIfCancellationRequested();
        var encoders = await GetEncodersAsync(ffmpeg, format, readCapabilities, ct);
        if (encoders.Length == 0) throw NeedFullFfmpeg();
        return encoders;
    }

    private static async Task<string[]> GetEncodersAsync(string executable, BiliDanmakuFormat format,
        Func<string, string, CancellationToken, Task<string?>> read, CancellationToken ct)
    {
        if (string.IsNullOrWhiteSpace(executable)) return [];
        if (format == BiliDanmakuFormat.EmbedMkv)
        {
            if (AudioExporter.HasCapability(await read(executable, "-muxers", ct), "matroska") &&
                AudioExporter.HasCapability(await read(executable, "-demuxers", ct), "ass")) return ["copy"];
        }
        else if (format == BiliDanmakuFormat.BurnMp4 && AudioExporter.HasCapability(await read(executable, "-filters", ct), "ass"))
        {
            var listing = await read(executable, "-encoders", ct);
            return Encoders.Where(encoder => AudioExporter.HasCapability(listing, encoder)).ToArray();
        }
        return [];
    }

    public async Task MuxAsync(string ffmpeg, BiliDanmakuFormat format, IReadOnlyList<string> videos, string? audio,
        ReadOnlyMemory<byte> ass, string work, string output, Func<double?, bool, Task>? progress, CancellationToken ct)
    {
        if (format is not (BiliDanmakuFormat.EmbedMkv or BiliDanmakuFormat.BurnMp4)) throw new ArgumentOutOfRangeException(nameof(format));
        if (videos.Count == 0) throw new ArgumentException("A video input is required.", nameof(videos));
        ct.ThrowIfCancellationRequested();
        if (ffmpeg.Contains(Path.DirectorySeparatorChar) || ffmpeg.Contains(Path.AltDirectorySeparatorChar))
            ffmpeg = Path.GetFullPath(ffmpeg);
        var encoders = await RequireEncodersAsync(ffmpeg, format, ct);

        work = Path.GetFullPath(work);
        output = Path.GetFullPath(output);
        var assPath = Path.Combine(work, AssFile);
        var concatPath = Path.Combine(work, ConcatFile);
        var success = false;
        try
        {
            await File.WriteAllBytesAsync(assPath, ass, ct);
            if (videos.Count > 1) await WriteConcatAsync(videos, work, concatPath, ct);
            foreach (var encoder in encoders)
            {
                ct.ThrowIfCancellationRequested();
                DeleteScratch(output);
                var burn = format == BiliDanmakuFormat.BurnMp4;
                var hardware = burn && encoder != SoftwareEncoder;
                var reporter = progress != null ? new BurnProgress(progress, hardware) : null;
                if (reporter != null && burn) await progress!(null, hardware);
                var args = BuildArguments(format, videos, audio, output, encoder);
                try
                {
                    await run(ffmpeg, args, work, reporter == null ? null : reporter.ReportAsync,
                        reporter == null ? null : reporter.ReadDiagnostic, ct);
                    ct.ThrowIfCancellationRequested();
                    if (!File.Exists(output) || new FileInfo(output).Length == 0)
                        throw new BiliException("弹幕处理未生成有效文件，请重试。");
                    success = true;
                    return;
                }
                catch (Win32Exception) { ct.ThrowIfCancellationRequested(); throw NeedFullFfmpeg(); }
                catch (BiliException) when (burn && encoder != encoders[^1])
                {
                    // A listed hardware encoder may have no usable driver or device for this input.
                    ct.ThrowIfCancellationRequested();
                }
            }
        }
        finally
        {
            DeleteScratch(assPath);
            if (videos.Count > 1) DeleteScratch(concatPath);
            if (!success) DeleteScratch(output);
        }
    }

    private static async Task WriteConcatAsync(IReadOnlyList<string> videos, string work, string path, CancellationToken ct)
    {
        var entries = new List<string>(videos.Count);
        foreach (var video in videos)
        {
            var fullPath = Path.GetFullPath(video);
            var basename = Path.GetFileName(fullPath);
            if (!string.Equals(Path.GetDirectoryName(fullPath), work, OperatingSystem.IsWindows() ? StringComparison.OrdinalIgnoreCase : StringComparison.Ordinal) ||
                !Regex.IsMatch(basename, @"\A[A-Za-z0-9_-][A-Za-z0-9_.-]*\z"))
                throw new BiliException("视频分段文件名无效，无法封装弹幕。");
            entries.Add($"file '{basename}'");
        }
        await File.WriteAllLinesAsync(path, entries, ct);
    }

    internal static List<string> BuildArguments(BiliDanmakuFormat format, IReadOnlyList<string> videos, string? audio, string output, string encoder)
    {
        var burn = format == BiliDanmakuFormat.BurnMp4;
        var args = new List<string> { "-hide_banner", "-loglevel", "info", "-nostdin", "-y", "-protocol_whitelist", "file" };
        if (videos.Count == 1) args.AddRange(["-i", Path.GetFullPath(videos[0])]);
        else args.AddRange(["-f", "concat", "-safe", "1", "-i", ConcatFile]);
        if (audio != null) args.AddRange(["-protocol_whitelist", "file", "-i", Path.GetFullPath(audio)]);
        if (!burn) args.AddRange(["-protocol_whitelist", "file", "-i", AssFile]);
        args.AddRange(["-map", "0:v:0", "-map", audio == null ? "0:a:0?" : "1:a:0"]);
        if (burn)
        {
            args.AddRange(["-vf", $"ass={AssFile}", "-c:v", encoder]);
            args.AddRange(encoder switch
            {
                "h264_nvenc" => ["-rc", "vbr", "-cq", "24", "-b:v", "0"],
                "h264_qsv" => ["-global_quality", "24"],
                "h264_amf" => ["-rc", "cqp", "-qp_i", "24", "-qp_p", "24"],
                "h264_mf" => ["-hw_encoding", "1", "-rate_control", "quality", "-quality", "68"],
                SoftwareEncoder => ["-b:v", "3M", "-maxrate", "5M"],
                _ => throw new ArgumentOutOfRangeException(nameof(encoder)),
            });
            args.AddRange(["-pix_fmt", "yuv420p", "-c:a", "copy",
                "-movflags", "+faststart", "-nostats", "-stats_period", "0.5", "-progress", "pipe:1", "-f", "mp4", output]);
        }
        else
        {
            args.AddRange(["-map", audio == null ? "1:s:0" : "2:s:0", "-c", "copy", "-metadata:s:s:0", "language=chi",
                "-metadata:s:s:0", "title=B站弹幕", "-disposition:s:0", "default",
                "-nostats", "-stats_period", "0.5", "-progress", "pipe:1", "-f", "matroska", output]);
        }
        return args;
    }

    private static BiliException NeedFullFfmpeg() =>
        new("内嵌或烧录弹幕需要完整版 FFmpeg，请在设置的组件管理中安装后重试。", BiliErrorKind.AudioComponent);

    private static void DeleteScratch(string path)
    {
        try { File.Delete(path); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }

    private sealed class BurnProgress(Func<double?, bool, Task> publish, bool hardware)
    {
        private double durationSeconds;
        private double lastFraction;

        internal void ReadDiagnostic(string line)
        {
            const string prefix = "Duration:";
            var text = line.AsSpan().TrimStart();
            if (durationSeconds != 0 || !text.StartsWith(prefix, StringComparison.Ordinal)) return;
            var comma = text.IndexOf(',');
            if (comma > prefix.Length && TimeSpan.TryParse(text[prefix.Length..comma].Trim(), CultureInfo.InvariantCulture, out var duration))
                Volatile.Write(ref durationSeconds, duration.TotalSeconds);
        }

        internal Task ReportAsync(string line)
        {
            const string prefix = "out_time_us=";
            var duration = Volatile.Read(ref durationSeconds);
            if (duration <= 0 || !line.StartsWith(prefix, StringComparison.Ordinal) ||
                !long.TryParse(line.AsSpan(prefix.Length), NumberStyles.Integer, CultureInfo.InvariantCulture, out var microseconds))
                return Task.CompletedTask;
            var fraction = Math.Clamp(microseconds / 1_000_000d / duration, 0, 1);
            if (fraction <= lastFraction) return Task.CompletedTask;
            lastFraction = fraction;
            return publish(fraction, hardware);
        }
    }
}
