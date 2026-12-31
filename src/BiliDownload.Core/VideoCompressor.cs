using System.ComponentModel;
using System.Globalization;

namespace BiliDownload.Core;

public enum VideoCompressionPreset
{
    None = 0,
    Light = 1,
    Balanced = 2,
    Compact = 3,
}

public enum VideoCompressionCodec
{
    H264 = 0,
    Hevc = 1,
}

public sealed record VideoCompressionOptions(
    VideoCompressionPreset Preset = VideoCompressionPreset.Balanced,
    bool PreferHevc = true,
    bool ReplaceOriginal = false);

public sealed record VideoCompressionPlan(
    bool ShouldCompress,
    uint TargetVideoBitrateBps,
    VideoCompressionCodec TargetCodec,
    string SkipReason = "");

public sealed record VideoCompressionOutcome(
    bool Compressed,
    bool KeptOriginal,
    long OriginalBytes,
    long FinalBytes,
    string OutputPath,
    string CodecUsed,
    bool UsedHardware,
    string Summary)
{
    public long SavedBytes => Math.Max(0L, OriginalBytes - FinalBytes);
    public double SavedPercent => OriginalBytes > 0 ? Math.Max(0.0, (OriginalBytes - FinalBytes) * 100.0 / OriginalBytes) : 0.0;
}

public sealed record LocalVideoCompressProgress(
    bool IsScanning,
    int CompletedCount,
    int TotalCount,
    string? CurrentFile,
    double? CurrentFileFraction,
    string Stage,
    long TotalOriginalBytes,
    long TotalSavedBytes);

public sealed record LocalVideoCompressFileResult(
    string SourcePath,
    bool Success,
    bool KeptOriginal,
    string? OutputPath,
    long OriginalBytes,
    long FinalBytes,
    string Message)
{
    public long SavedBytes => Math.Max(0L, OriginalBytes - FinalBytes);
}

public sealed record LocalVideoCompressBatchResult(
    IReadOnlyList<LocalVideoCompressFileResult> Files,
    int TotalCount,
    bool Canceled)
{
    public int SuccessCount => Files.Count(f => f.Success);
    public int CompressedCount => Files.Count(f => f.Success && !f.KeptOriginal);
    public int KeptOriginalCount => Files.Count(f => f.Success && f.KeptOriginal);
    public int FailureCount => Files.Count(f => !f.Success);
    public long TotalOriginalBytes => Files.Where(f => f.Success).Sum(f => f.OriginalBytes);
    public long TotalFinalBytes => Files.Where(f => f.Success).Sum(f => f.FinalBytes);
    public long TotalSavedBytes => Math.Max(0L, TotalOriginalBytes - TotalFinalBytes);
}

public delegate Task<VideoCompressionOutcome?> NativeGpuVideoCompressDelegate(
    string inputPath,
    string outputPath,
    VideoCompressionOptions options,
    Func<double?, string, Task>? progress,
    CancellationToken ct);

public static class VideoCompressionPolicy
{
    public static readonly string[] VideoExtensions =
    [
        ".mp4", ".mov", ".m4v", ".mkv", ".webm", ".flv", ".avi", ".wmv", ".ts"
    ];

    public static bool IsVideoExtension(string? pathOrExt)
    {
        if (string.IsNullOrWhiteSpace(pathOrExt)) return false;
        var ext = pathOrExt.StartsWith('.') ? pathOrExt : Path.GetExtension(pathOrExt);
        return VideoExtensions.Contains(ext, StringComparer.OrdinalIgnoreCase);
    }

    public static string PresetLabel(VideoCompressionPreset preset) => preset switch
    {
        VideoCompressionPreset.Light => "画质优先",
        VideoCompressionPreset.Balanced => "智能均衡",
        VideoCompressionPreset.Compact => "高压缩率",
        _ => "不压缩",
    };

    public static string PresetDescription(VideoCompressionPreset preset) => preset switch
    {
        VideoCompressionPreset.Light => "肉眼几乎无损，优先保留画面细节与原音轨，适度削减冗余码率。",
        VideoCompressionPreset.Balanced => "画质与体积最佳平衡，原音轨零重编码直通，通常可节省 25%–50% 体积。",
        VideoCompressionPreset.Compact => "保持原分辨率与原音轨，更积极地压缩视频码率，适合节省存储与分享。",
        _ => "保持原始下载文件不变。",
    };

    /// <summary>
    /// Computes an intelligent, quality-preserving target bitrate & codec plan.
    /// Guarantees we never inflate already-compact streams or crush low-bitrate video below a perceptual floor.
    /// </summary>
    public static VideoCompressionPlan Plan(
        uint width,
        uint height,
        double fps,
        long sourceVideoBitrateBps,
        string? sourceCodec,
        VideoCompressionPreset preset,
        bool preferHevc,
        bool hevcEncoderAvailable)
    {
        if (preset == VideoCompressionPreset.None)
            return new(false, 0, VideoCompressionCodec.H264, "未开启视频压缩");

        var safeW = Math.Max(16u, width);
        var safeH = Math.Max(16u, height);
        var safeFps = double.IsFinite(fps) ? Math.Clamp(fps, 15.0, 120.0) : 30.0;
        var useHevc = preferHevc && hevcEncoderAvailable;
        var targetCodec = useHevc ? VideoCompressionCodec.Hevc : VideoCompressionCodec.H264;

        // Perceptual reference bitrate (bits/sec) for visually transparent playback at this resolution & frame rate.
        // Sublinear FPS scaling: 60fps needs ~1.41x of 30fps, not 2.0x.
        var fpsScale = Math.Sqrt(safeFps / 30.0);
        var pixelsPerSec30 = safeW * (double)safeH * 30.0 * fpsScale;
        var h264RefBps = pixelsPerSec30 * 0.055; // ~3.4 Mbps @ 1080p30 H.264 High
        var codecEfficiency = useHevc ? 0.66 : 1.0;

        var (ratioH264Src, ratioModernSrc, floorFactor, capFactor) = preset switch
        {
            VideoCompressionPreset.Light => (0.80, 0.90, 0.42, 1.35),
            VideoCompressionPreset.Compact => (0.56, 0.68, 0.22, 0.92),
            _ => (0.68, 0.80, 0.30, 1.12), // Balanced
        };

        var src = (sourceCodec ?? "").ToLowerInvariant();
        var srcIsModern = src.Contains("hevc") || src.Contains("h265") || src.Contains("hvc1")
            || src.Contains("av01") || src.Contains("av1") || src.Contains("vp9");

        // Perceptual quality floor: never crush bitrate below this so visual quality stays clean.
        var minAbsoluteBps = useHevc ? 180_000L : 260_000L;
        var maxAbsoluteBps = useHevc ? 16_000_000L : 22_000_000L;
        var qualityFloorBps = Math.Clamp(
            (long)Math.Round(h264RefBps * codecEfficiency * floorFactor),
            minAbsoluteBps,
            useHevc ? 2_800_000L : 4_000_000L);
        var qualityCapBps = Math.Clamp(
            (long)Math.Round(h264RefBps * codecEfficiency * capFactor),
            Math.Max(qualityFloorBps + 100_000L, 1_500_000L),
            maxAbsoluteBps);

        if (sourceVideoBitrateBps <= 0)
        {
            var fallback = (long)Math.Round(h264RefBps * codecEfficiency * (preset switch
            {
                VideoCompressionPreset.Light => 0.78,
                VideoCompressionPreset.Compact => 0.52,
                _ => 0.64,
            }));
            var clamped = (uint)Math.Clamp(fallback, qualityFloorBps, qualityCapBps);
            return new(true, clamped, targetCodec);
        }

        // Effective reduction factor taking both source codec and target codec into account.
        double effectiveRatio;
        if (srcIsModern && !useHevc)
        {
            // Re-encoding already-HEVC/AV1 into H.264 needs higher bitrate for equal quality,
            // so only compress if source is noticeably over-bitrated compared to H.264 ceiling.
            effectiveRatio = preset switch
            {
                VideoCompressionPreset.Light => 0.88,
                VideoCompressionPreset.Compact => 0.72,
                _ => 0.82,
            };
        }
        else if (!srcIsModern && useHevc)
        {
            // H.264/older -> HEVC gets the biggest lossless-looking win!
            effectiveRatio = ratioH264Src * 0.82;
        }
        else
        {
            // Same generation (H.264->H.264 or HEVC->HEVC)
            effectiveRatio = srcIsModern ? ratioModernSrc : ratioH264Src;
        }

        // Target is the lesser of (source * effectiveRatio) and (qualityCapBps), bounded below by qualityFloorBps.
        var desired = Math.Min((long)Math.Round(sourceVideoBitrateBps * effectiveRatio), qualityCapBps);
        var target = Math.Max(desired, qualityFloorBps);

        // "能压多少是多少" guard: if we cannot save at least ~7% video bitrate without dropping below quality floor,
        // skip re-encoding to preserve original generation quality.
        if (target >= (long)Math.Round(sourceVideoBitrateBps * 0.93))
        {
            return new(false, 0, targetCodec, "原视频码率已足够紧凑，保留原画质无需重编码");
        }

        return new(true, (uint)Math.Clamp(target, minAbsoluteBps, maxAbsoluteBps), targetCodec);
    }

    /// <summary>
    /// Computes bitrate scaling factor when combining danmaku burn + video compression in a single pass
    /// to avoid two-generation quality loss.
    /// </summary>
    public static double CombinedBurnBitrateMultiplier(VideoCompressionPreset preset) => preset switch
    {
        VideoCompressionPreset.Light => 0.86,
        VideoCompressionPreset.Balanced => 0.74,
        VideoCompressionPreset.Compact => 0.60,
        _ => 1.0,
    };

    /// <summary>
    /// Rough UI estimate range for HomePage selection summary before downloading.
    /// </summary>
    public static (long LowBytes, long HighBytes)? EstimateCompressedRange(
        long? originalBytes,
        VideoCompressionPreset preset,
        bool preferHevc = true)
    {
        if (preset == VideoCompressionPreset.None || originalBytes is not > 0) return null;
        var (lowFactor, highFactor) = (preset, preferHevc) switch
        {
            (VideoCompressionPreset.Light, true) => (0.62, 0.88),
            (VideoCompressionPreset.Light, false) => (0.74, 0.94),
            (VideoCompressionPreset.Compact, true) => (0.40, 0.70),
            (VideoCompressionPreset.Compact, false) => (0.52, 0.80),
            (_, true) => (0.50, 0.80),
            (_, false) => (0.64, 0.88),
        };
        var low = Math.Max(1L, (long)Math.Ceiling(originalBytes.Value * lowFactor));
        var high = Math.Clamp((long)Math.Ceiling(originalBytes.Value * highFactor), low, originalBytes.Value);
        return (low, high);
    }

    /// <summary>
    /// Post-encode size guard: returns true only when the compressed output is genuinely smaller (saves >= 2%).
    /// </summary>
    public static bool ShouldKeepCompressedOutput(long originalBytes, long outputBytes) =>
        originalBytes > 0 && outputBytes > 0 && outputBytes < (long)Math.Floor(originalBytes * 0.98);

    public static string FormatSavings(long originalBytes, long finalBytes)
    {
        if (originalBytes <= 0 || finalBytes <= 0) return "压缩完成";
        if (finalBytes >= originalBytes)
            return $"保留原文件（{MediaSize.Format(originalBytes)}）";
        var saved = originalBytes - finalBytes;
        var pct = saved * 100.0 / originalBytes;
        return $"{MediaSize.Format(originalBytes)} → {MediaSize.Format(finalBytes)}（节省 {pct:F1}%，约 {MediaSize.Format(saved)}）";
    }

    public static string CompressedOutputFileName(string sourcePath)
    {
        var stem = Path.GetFileNameWithoutExtension(sourcePath);
        if (string.IsNullOrWhiteSpace(stem)) stem = "video";
        return FileNaming.Normalize($"{stem} [已压缩]", ".mp4");
    }
}

public interface IVideoCompressor
{
    bool HasNativeGpuCompress { get; }
    bool HasNativeHevcEncoder { get; }
    Task<VideoCompressionOutcome> CompressAsync(
        string inputPath,
        string outputPath,
        string ffmpegExecutable,
        VideoCompressionOptions options,
        Func<double?, string, Task>? progress = null,
        CancellationToken ct = default);
}

public sealed class VideoCompressor : IVideoCompressor
{
    private static readonly string[] HevcFfmpegEncoders = ["hevc_nvenc", "hevc_qsv", "hevc_amf", "hevc_mf"];
    private static readonly string[] H264FfmpegEncoders = ["h264_nvenc", "h264_qsv", "h264_amf", "h264_mf", "libopenh264"];

    private readonly Func<bool>? nativeGpuAvailable;
    private readonly Func<bool>? nativeHevcAvailable;
    private readonly NativeGpuVideoCompressDelegate? nativeGpuCompress;
    private readonly Func<string, string, CancellationToken, Task<string?>> readCapabilities;

    public VideoCompressor(
        Func<bool>? nativeGpuAvailable = null,
        Func<bool>? nativeHevcAvailable = null,
        NativeGpuVideoCompressDelegate? nativeGpuCompress = null)
        : this(nativeGpuAvailable, nativeHevcAvailable, nativeGpuCompress, AudioExporter.ReadCapabilitiesAsync) { }

    internal VideoCompressor(
        Func<bool>? nativeGpuAvailable,
        Func<bool>? nativeHevcAvailable,
        NativeGpuVideoCompressDelegate? nativeGpuCompress,
        Func<string, string, CancellationToken, Task<string?>> readCapabilities)
    {
        this.nativeGpuAvailable = nativeGpuAvailable;
        this.nativeHevcAvailable = nativeHevcAvailable;
        this.nativeGpuCompress = nativeGpuCompress;
        this.readCapabilities = readCapabilities;
    }

    public bool HasNativeGpuCompress => nativeGpuCompress != null && (nativeGpuAvailable?.Invoke() ?? true);
    public bool HasNativeHevcEncoder => HasNativeGpuCompress && (nativeHevcAvailable?.Invoke() ?? false);

    public async Task<VideoCompressionOutcome> CompressAsync(
        string inputPath,
        string outputPath,
        string ffmpegExecutable,
        VideoCompressionOptions options,
        Func<double?, string, Task>? progress = null,
        CancellationToken ct = default)
    {
        ct.ThrowIfCancellationRequested();
        if (!File.Exists(inputPath))
            throw new BiliException("找不到要压缩的视频文件。");
        var originalBytes = new FileInfo(inputPath).Length;
        if (originalBytes <= 0)
            throw new BiliException("视频文件为空，无法压缩。");
        if (options.Preset == VideoCompressionPreset.None)
        {
            return new VideoCompressionOutcome(false, true, originalBytes, originalBytes, inputPath, "copy", false,
                "未启用压缩，保留原文件。");
        }

        // 1) Try native Windows GPU hardware pipeline first (zero external dependencies, fastest NV12->NV12).
        if (HasNativeGpuCompress && nativeGpuCompress != null)
        {
            try
            {
                var nativeResult = await nativeGpuCompress(inputPath, outputPath, options, progress, ct).ConfigureAwait(false);
                if (nativeResult != null) return nativeResult;
            }
            catch (OperationCanceledException) { throw; }
            catch (Exception)
            {
                DeleteQuietly(outputPath);
                // Fall through to FFmpeg fallback for unsupported containers (e.g. MKV/WebM/FLV) or driver quirks.
            }
        }

        // 2) FFmpeg fallback (handles MKV/WebM/FLV/AVI/odd dimensions when full FFmpeg is available).
        if (!string.IsNullOrWhiteSpace(ffmpegExecutable))
        {
            var listing = await readCapabilities(ffmpegExecutable, "-encoders", ct).ConfigureAwait(false);
            var candidates = new List<string>();
            if (options.PreferHevc)
                candidates.AddRange(HevcFfmpegEncoders.Where(e => AudioExporter.HasCapability(listing, e)));
            candidates.AddRange(H264FfmpegEncoders.Where(e => AudioExporter.HasCapability(listing, e)));

            foreach (var encoder in candidates)
            {
                ct.ThrowIfCancellationRequested();
                DeleteQuietly(outputPath);
                var isHevc = encoder.StartsWith("hevc_", StringComparison.Ordinal);
                var isHw = encoder != "libopenh264";
                var codecTag = isHevc ? "HEVC" : "H.264";
                var stagePrefix = isHw ? $"GPU 硬件压缩 ({codecTag})" : $"软件压缩 ({codecTag})";
                if (progress != null) await progress(0.0, $"正在{stagePrefix}…").ConfigureAwait(false);

                var args = BuildFfmpegArguments(inputPath, outputPath, encoder, options.Preset);
                var tracker = new FfmpegProgressTracker(frac =>
                {
                    var pct = (int)Math.Round(Math.Clamp(frac, 0, 1) * 100);
                    return progress?.Invoke(frac, $"正在{stagePrefix} ({pct}%)…") ?? Task.CompletedTask;
                });

                try
                {
                    await MediaDownloader.RunWithDiagnosticsAsync(
                        ffmpegExecutable, args, ct,
                        onOutputLine: tracker.ReportAsync,
                        onDiagnosticLine: tracker.ReadDiagnostic).ConfigureAwait(false);
                    ct.ThrowIfCancellationRequested();
                    if (!File.Exists(outputPath)) continue;
                    var finalBytes = new FileInfo(outputPath).Length;
                    if (finalBytes <= 0)
                    {
                        DeleteQuietly(outputPath);
                        continue;
                    }
                    if (!VideoCompressionPolicy.ShouldKeepCompressedOutput(originalBytes, finalBytes))
                    {
                        DeleteQuietly(outputPath);
                        return new VideoCompressionOutcome(
                            Compressed: false,
                            KeptOriginal: true,
                            OriginalBytes: originalBytes,
                            FinalBytes: originalBytes,
                            OutputPath: inputPath,
                            CodecUsed: codecTag,
                            UsedHardware: isHw,
                            Summary: "原视频已足够紧凑，保留原文件以维持最佳画质");
                    }
                    return new VideoCompressionOutcome(
                        Compressed: true,
                        KeptOriginal: false,
                        OriginalBytes: originalBytes,
                        FinalBytes: finalBytes,
                        OutputPath: outputPath,
                        CodecUsed: codecTag,
                        UsedHardware: isHw,
                        Summary: VideoCompressionPolicy.FormatSavings(originalBytes, finalBytes));
                }
                catch (OperationCanceledException) { DeleteQuietly(outputPath); throw; }
                catch (Win32Exception) { DeleteQuietly(outputPath); break; }
                catch (BiliException) when (encoder != candidates[^1])
                {
                    DeleteQuietly(outputPath);
                }
            }
        }

        throw new BiliException(
            "当前视频格式或环境无法硬件压缩。如需压缩 MKV / WebM 等格式，请在设置中安装完整版 FFmpeg 后重试。",
            BiliErrorKind.AudioComponent);
    }

    internal static List<string> BuildFfmpegArguments(
        string inputPath,
        string outputPath,
        string encoder,
        VideoCompressionPreset preset)
    {
        var args = new List<string>
        {
            "-hide_banner", "-loglevel", "info", "-nostdin", "-y",
            "-protocol_whitelist", "file",
            "-i", Path.GetFullPath(inputPath),
            "-map", "0:v:0",
            "-map", "0:a:0?",
            "-c:v", encoder,
        };

        var isHevc = encoder.StartsWith("hevc_", StringComparison.Ordinal);
        var cq = (preset, isHevc) switch
        {
            (VideoCompressionPreset.Light, true) => "24",
            (VideoCompressionPreset.Light, false) => "22",
            (VideoCompressionPreset.Compact, true) => "30",
            (VideoCompressionPreset.Compact, false) => "28",
            (_, true) => "27",
            (_, false) => "25",
        };
        var mfQuality = preset switch
        {
            VideoCompressionPreset.Light => "76",
            VideoCompressionPreset.Compact => "56",
            _ => "66",
        };
        args.AddRange(encoder switch
        {
            "hevc_nvenc" => ["-rc", "vbr", "-cq", cq, "-b:v", "0", "-tag:v", "hvc1"],
            "hevc_qsv" => ["-global_quality", cq, "-tag:v", "hvc1"],
            "hevc_amf" => ["-rc", "cqp", "-qp_i", cq, "-qp_p", cq, "-tag:v", "hvc1"],
            "hevc_mf" => ["-hw_encoding", "1", "-rate_control", "quality", "-quality", mfQuality, "-tag:v", "hvc1"],
            "h264_nvenc" => ["-rc", "vbr", "-cq", cq, "-b:v", "0"],
            "h264_qsv" => ["-global_quality", cq],
            "h264_amf" => ["-rc", "cqp", "-qp_i", cq, "-qp_p", cq],
            "h264_mf" => ["-hw_encoding", "1", "-rate_control", "quality", "-quality", mfQuality],
            "libopenh264" => preset switch
            {
                VideoCompressionPreset.Light => ["-b:v", "3500k", "-maxrate", "5500k"],
                VideoCompressionPreset.Compact => ["-b:v", "1600k", "-maxrate", "2600k"],
                _ => ["-b:v", "2400k", "-maxrate", "3800k"],
            },
            _ => throw new ArgumentOutOfRangeException(nameof(encoder)),
        });

        args.AddRange([
            "-pix_fmt", "yuv420p",
            "-c:a", "copy",
            "-movflags", "+faststart",
            "-nostats", "-stats_period", "0.4", "-progress", "pipe:1",
            "-f", "mp4", Path.GetFullPath(outputPath),
        ]);
        return args;
    }

    public async Task<LocalVideoCompressBatchResult> CompressPathsAsync(
        IReadOnlyList<string> paths,
        string outputDirectory,
        VideoCompressionOptions options,
        string ffmpegExecutable,
        IProgress<LocalVideoCompressProgress>? progress = null,
        CancellationToken ct = default)
    {
        progress?.Report(new(true, 0, 0, null, null, "正在扫描视频文件…", 0, 0));
        var videos = await Task.Run(() => ExpandVideoFiles(paths, ct), ct).ConfigureAwait(false);
        if (videos.Count == 0)
            return new LocalVideoCompressBatchResult([], 0, Canceled: false);

        if (!options.ReplaceOriginal)
            Directory.CreateDirectory(outputDirectory);

        var results = new List<LocalVideoCompressFileResult>(videos.Count);
        long totalOriginal = 0;
        long totalSaved = 0;
        var canceled = false;

        for (var i = 0; i < videos.Count; i++)
        {
            if (ct.IsCancellationRequested) { canceled = true; break; }
            var source = videos[i];
            var sourceBytes = File.Exists(source) ? new FileInfo(source).Length : 0L;
            var stagingDir = Path.Combine(
                options.ReplaceOriginal ? (Path.GetDirectoryName(source) ?? outputDirectory) : outputDirectory,
                ".bili-compress-tmp");
            Directory.CreateDirectory(stagingDir);
            var tempOutput = Path.Combine(stagingDir, Guid.NewGuid().ToString("N") + ".mp4");
            progress?.Report(new(false, i, videos.Count, source, 0.0, "正在分析视频…", totalOriginal, totalSaved));

            try
            {
                var outcome = await CompressAsync(
                    source,
                    tempOutput,
                    ffmpegExecutable,
                    options,
                    progress: (frac, stage) =>
                    {
                        progress?.Report(new(false, i, videos.Count, source, frac, stage, totalOriginal, totalSaved));
                        return Task.CompletedTask;
                    },
                    ct: ct).ConfigureAwait(false);

                totalOriginal += outcome.OriginalBytes;
                if (outcome.KeptOriginal || !outcome.Compressed)
                {
                    DeleteQuietly(tempOutput);
                    results.Add(new(source, true, true, source, outcome.OriginalBytes, outcome.OriginalBytes, outcome.Summary));
                }
                else if (options.ReplaceOriginal)
                {
                    var target = Path.ChangeExtension(source, ".mp4");
                    var backup = source + ".bili-orig-bak";
                    try
                    {
                        if (string.Equals(target, source, StringComparison.OrdinalIgnoreCase))
                        {
                            File.Move(source, backup, overwrite: true);
                            try
                            {
                                File.Move(tempOutput, target, overwrite: true);
                                DeleteQuietly(backup);
                            }
                            catch
                            {
                                if (File.Exists(backup) && !File.Exists(source))
                                    File.Move(backup, source, overwrite: true);
                                throw;
                            }
                        }
                        else
                        {
                            var finalTarget = UniquePath(Path.GetDirectoryName(source)!, Path.GetFileName(target));
                            File.Move(tempOutput, finalTarget, overwrite: false);
                            DeleteQuietly(source);
                            target = finalTarget;
                        }
                        totalSaved += outcome.SavedBytes;
                        results.Add(new(source, true, false, target, outcome.OriginalBytes, outcome.FinalBytes,
                            $"{outcome.Summary}（已替换原文件 · {outcome.CodecUsed}）"));
                    }
                    finally
                    {
                        DeleteQuietly(backup);
                    }
                }
                else
                {
                    var desiredName = VideoCompressionPolicy.CompressedOutputFileName(source);
                    var finalPath = UniquePath(outputDirectory, desiredName);
                    File.Move(tempOutput, finalPath, overwrite: false);
                    totalSaved += outcome.SavedBytes;
                    results.Add(new(source, true, false, finalPath, outcome.OriginalBytes, outcome.FinalBytes,
                        $"{outcome.Summary} · {outcome.CodecUsed}"));
                }
            }
            catch (OperationCanceledException) when (ct.IsCancellationRequested)
            {
                DeleteQuietly(tempOutput);
                canceled = true;
                break;
            }
            catch (Exception ex)
            {
                DeleteQuietly(tempOutput);
                var msg = ex is BiliException ? ex.Message : "压缩失败，请检查文件是否损坏或被占用。";
                results.Add(new(source, false, false, null, sourceBytes, sourceBytes, msg));
            }
            finally
            {
                TryDeleteEmptyDir(stagingDir);
            }
        }

        progress?.Report(new(false, results.Count, videos.Count, null, 1.0, canceled ? "已取消" : "处理完成", totalOriginal, totalSaved));
        return new LocalVideoCompressBatchResult(results, videos.Count, canceled);
    }

    private static List<string> ExpandVideoFiles(IReadOnlyList<string> paths, CancellationToken ct)
    {
        var list = new List<string>();
        var seen = new HashSet<string>(OperatingSystem.IsWindows() ? StringComparer.OrdinalIgnoreCase : StringComparer.Ordinal);
        var enumOpts = new EnumerationOptions
        {
            RecurseSubdirectories = true,
            MaxRecursionDepth = 8,
            IgnoreInaccessible = true,
            AttributesToSkip = FileAttributes.ReparsePoint,
        };
        foreach (var raw in paths)
        {
            ct.ThrowIfCancellationRequested();
            if (string.IsNullOrWhiteSpace(raw)) continue;
            if (File.Exists(raw))
            {
                if (VideoCompressionPolicy.IsVideoExtension(raw) && seen.Add(raw))
                    list.Add(raw);
            }
            else if (Directory.Exists(raw))
            {
                try
                {
                    foreach (var entry in new DirectoryInfo(raw).EnumerateFiles("*", enumOpts))
                    {
                        ct.ThrowIfCancellationRequested();
                        if (VideoCompressionPolicy.IsVideoExtension(entry.FullName) && seen.Add(entry.FullName))
                            list.Add(entry.FullName);
                    }
                }
                catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
            }
        }
        return list;
    }

    private static string UniquePath(string directory, string fileName)
    {
        var candidate = Path.Combine(directory, fileName);
        var stem = Path.GetFileNameWithoutExtension(fileName);
        var ext = Path.GetExtension(fileName);
        var suffix = 0;
        while (File.Exists(candidate))
            candidate = Path.Combine(directory, $"{stem} ({++suffix}){ext}");
        return candidate;
    }

    private static void DeleteQuietly(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }

    private static void TryDeleteEmptyDir(string dir)
    {
        try
        {
            if (Directory.Exists(dir) && !Directory.EnumerateFileSystemEntries(dir).Any())
                Directory.Delete(dir);
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException) { }
    }
}
