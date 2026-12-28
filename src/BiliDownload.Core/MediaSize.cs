using System.Globalization;
using System.Text.Json;

namespace BiliDownload.Core;

public readonly record struct BurnSizeEstimate(long NominalBytes, long MinBytes, long MaxBytes);

public sealed record BurnSizeSource(
    double DurationSeconds,
    int Width,
    int Height,
    double Fps,
    long VideoBitrateBps,
    long AudioBitrateBps,
    string SourceCodec)
{
    public BurnSizeEstimate? Estimate(DanmakuBurnProfile profile) =>
        MediaSize.EstimateBurnFromStream(DurationSeconds, Width, Height, Fps, VideoBitrateBps, AudioBitrateBps, SourceCodec, profile);
}

public readonly record struct SelectionSizeEntry(
    long? NormalBytes = null,
    BurnSizeEstimate? BurnEstimate = null,
    DanmakuBurnProfile BurnProfile = DanmakuBurnProfile.None,
    bool BurnUnpredictable = false)
{
    public bool IsBurn => BurnProfile != DanmakuBurnProfile.None;
}

public static class MediaSize {
    private const double BurnContainerOverhead = 1.015;
    private const long DefaultProgressiveAudioBps = 128_000L;

    public static long? Estimate(JsonElement data, JsonElement video) {
        if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("dash", out var dash) || dash.ValueKind != JsonValueKind.Object) return null;
        var duration = dash.TryGetProperty("duration", out var d) && d.ValueKind == JsonValueKind.Number && d.TryGetDouble(out var seconds) ? seconds : data.Num("timelength") / 1000.0;
        var bandwidth = video.Num("bandwidth");
        if (bandwidth <= 0 || duration <= 0 || !double.IsFinite(duration)) return null;
        if (dash.TryGetProperty("audio", out var audio) && audio.ValueKind == JsonValueKind.Array && audio.GetArrayLength() > 0) {
            var aac = audio.EnumerateArray().Where(a => a.Str("codecs").StartsWith("mp4a")).ToArray();
            if (aac.Length == 0 || aac.Max(a => a.Num("bandwidth")) <= 0) return null;
            var audioRate = aac.Max(a => a.Num("bandwidth"));
            if (audioRate > long.MaxValue - bandwidth) return null;
            bandwidth += audioRate;
        }
        var bytes = duration * bandwidth / 8;
        return bytes > 0 && bytes < long.MaxValue ? (long)Math.Ceiling(bytes) : null;
    }

    public static BurnSizeSource? ExtractDashBurnSource(JsonElement data, JsonElement video) {
        if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("dash", out var dash) || dash.ValueKind != JsonValueKind.Object) return null;
        var duration = dash.TryGetProperty("duration", out var d) && d.ValueKind == JsonValueKind.Number && d.TryGetDouble(out var seconds)
            ? seconds : data.Num("timelength") / 1000.0;
        var videoBandwidth = video.Num("bandwidth");
        if (videoBandwidth <= 0 || duration <= 0 || !double.IsFinite(duration)) return null;
        long audioBandwidth = 0;
        if (dash.TryGetProperty("audio", out var audio) && audio.ValueKind == JsonValueKind.Array && audio.GetArrayLength() > 0) {
            var aac = audio.EnumerateArray().Where(a => a.Str("codecs").StartsWith("mp4a")).ToArray();
            if (aac.Length == 0 || aac.Max(a => a.Num("bandwidth")) <= 0) return null;
            audioBandwidth = aac.Max(a => a.Num("bandwidth"));
        }
        var quality = (int)video.Num("id");
        var width = (int)video.Num("width");
        var height = (int)video.Num("height");
        if (width <= 0 || height <= 0) {
            if (DefaultDimensionsForQuality(quality) is not { } fallback) return null;
            width = fallback.Width;
            height = fallback.Height;
        }
        var fpsRaw = video.Str("frameRate");
        if (string.IsNullOrWhiteSpace(fpsRaw)) fpsRaw = video.Str("frame_rate");
        var fps = ParseFrameRate(fpsRaw, quality);
        var codecs = video.Str("codecs");
        var sourceCodec = !string.IsNullOrWhiteSpace(codecs)
            ? codecs
            : video.Num("codecid") switch { 12 => "hevc", 13 => "av1", _ => "avc" };
        return new BurnSizeSource(duration, width, height, fps, videoBandwidth, audioBandwidth, sourceCodec);
    }

    public static BurnSizeSource? ExtractProgressiveBurnSource(JsonElement data, JsonElement durl, int quality) {
        if (Progressive(durl) is not { } progressiveBytes) return null;
        var durationMs = data.ValueKind == JsonValueKind.Object ? data.Num("timelength") : 0;
        if (durationMs <= 0 && durl.ValueKind == JsonValueKind.Array) {
            long sumMs = 0;
            foreach (var part in durl.EnumerateArray()) {
                var len = part.Num("length");
                if (len <= 0 || len > long.MaxValue - sumMs) { sumMs = 0; break; }
                sumMs += len;
            }
            durationMs = sumMs;
        }
        if (durationMs <= 0 || DefaultDimensionsForQuality(quality) is not { } dims) return null;
        var fps = quality is 74 or 116 ? 60.0 : 30.0;
        var durationUs = durationMs <= long.MaxValue / 1000L ? durationMs * 1000L : 0L;
        var videoBps = DanmakuBurnBitrate.MeasureSourceVideoBitrateBps(progressiveBytes, durationUs, 0, 0, hasAudio: true);
        return new BurnSizeSource(durationMs / 1000.0, dims.Width, dims.Height, fps, videoBps, DefaultProgressiveAudioBps, "avc");
    }

    public static BurnSizeEstimate? EstimateBurn(JsonElement data, JsonElement video, DanmakuBurnProfile profile = DanmakuBurnProfile.RegularOnly) =>
        ExtractDashBurnSource(data, video)?.Estimate(profile);

    public static BurnSizeEstimate? EstimateProgressiveBurn(JsonElement data, JsonElement durl, int quality, DanmakuBurnProfile profile = DanmakuBurnProfile.RegularOnly) =>
        ExtractProgressiveBurnSource(data, durl, quality)?.Estimate(profile);

    public static BurnSizeEstimate? EstimateBurnFromStream(
        double durationSeconds,
        int width,
        int height,
        double fps,
        long sourceVideoBitrateBps,
        long audioBitrateBps = 0,
        string? sourceCodec = null,
        DanmakuBurnProfile profile = DanmakuBurnProfile.RegularOnly) {
        if (profile == DanmakuBurnProfile.None) return null;
        if (!double.IsFinite(durationSeconds) || durationSeconds <= 0 || width <= 0 || height <= 0 || audioBitrateBps < 0) return null;
        var targetVideoBps = DanmakuBurnBitrate.ComputeTargetBitrate((uint)width, (uint)height, fps, sourceVideoBitrateBps, sourceCodec, profile);
        var (lowFactor, highFactor) = profile switch {
            DanmakuBurnProfile.BvidIntroOnly => (0.90, 1.08),
            DanmakuBurnProfile.AdvancedOnly => (0.85, 1.16),
            DanmakuBurnProfile.RegularAndAdvanced => (0.88, 1.18),
            _ => (0.86, 1.15),
        };
        var totalBps = (double)targetVideoBps + audioBitrateBps;
        var rawBytes = durationSeconds * totalBps / 8.0 * BurnContainerOverhead;
        var maxRaw = rawBytes * highFactor;
        if (!double.IsFinite(rawBytes) || !double.IsFinite(maxRaw) || rawBytes <= 0 || maxRaw >= long.MaxValue) return null;
        var nominal = (long)Math.Ceiling(rawBytes);
        var minBytes = Math.Clamp((long)Math.Ceiling(rawBytes * lowFactor), 1L, nominal);
        var maxBytes = Math.Max(nominal, (long)Math.Ceiling(maxRaw));
        return new BurnSizeEstimate(nominal, minBytes, maxBytes);
    }

    public static double ParseFrameRate(string? raw, int quality) {
        var fallback = quality is 74 or 116 ? 60.0 : 30.0;
        if (string.IsNullOrWhiteSpace(raw)) return fallback;
        var trimmed = raw.Trim();
        var slash = trimmed.IndexOf('/');
        double parsed;
        if (slash > 0 && slash < trimmed.Length - 1) {
            if (!double.TryParse(trimmed.AsSpan(0, slash), NumberStyles.Float, CultureInfo.InvariantCulture, out var num) ||
                !double.TryParse(trimmed.AsSpan(slash + 1), NumberStyles.Float, CultureInfo.InvariantCulture, out var den) ||
                !double.IsFinite(num) || !double.IsFinite(den) || den <= 0)
                return fallback;
            parsed = num / den;
        } else if (!double.TryParse(trimmed, NumberStyles.Float, CultureInfo.InvariantCulture, out parsed)) {
            return fallback;
        }
        return double.IsFinite(parsed) && parsed > 1.0 && parsed <= 240.0 ? parsed : fallback;
    }

    public static (int Width, int Height)? DefaultDimensionsForQuality(int quality) => quality switch {
        6 => (426, 240),
        16 => (640, 360),
        32 => (854, 480),
        64 or 74 => (1280, 720),
        80 or 112 or 116 => (1920, 1080),
        120 or 125 or 126 => (3840, 2160),
        127 => (7680, 4320),
        _ => null,
    };

    public static DanmakuBurnProfile ResolveBurnProfile(
        MediaItem item,
        BiliDanmakuFormat configuredFormat,
        bool includeRegularDanmaku,
        bool includeAdvancedDanmaku) {
        if (item.Cid <= 0 || item.UsesBridge || item.Netease != null || item.X != null) return DanmakuBurnProfile.None;
        if (!includeRegularDanmaku && !includeAdvancedDanmaku) return DanmakuBurnProfile.None;
        var resolved = configuredFormat == BiliDanmakuFormat.Disabled
            ? BiliDanmakuFormat.BurnMp4
            : configuredFormat;
        if (resolved != BiliDanmakuFormat.BurnMp4) return DanmakuBurnProfile.None;
        return (includeRegularDanmaku, includeAdvancedDanmaku) switch {
            (true, true) => DanmakuBurnProfile.RegularAndAdvanced,
            (true, false) => DanmakuBurnProfile.RegularOnly,
            (false, true) => DanmakuBurnProfile.AdvancedOnly,
            _ => DanmakuBurnProfile.None,
        };
    }

    public static bool WillBurnDanmakuMp4(
        MediaItem item,
        BiliDanmakuFormat configuredFormat,
        bool includeRegularDanmaku,
        bool includeAdvancedDanmaku) =>
        ResolveBurnProfile(item, configuredFormat, includeRegularDanmaku, includeAdvancedDanmaku) != DanmakuBurnProfile.None;

    public static string BurnProfileBadgePrefix(DanmakuBurnProfile profile) => profile switch {
        DanmakuBurnProfile.BvidIntroOnly => "BV号烧录",
        DanmakuBurnProfile.RegularOnly => "弹幕烧录",
        DanmakuBurnProfile.AdvancedOnly => "高级弹幕烧录",
        DanmakuBurnProfile.RegularAndAdvanced => "全弹幕烧录",
        _ => "烧录",
    };

    public static string BurnProfileSummaryPrefix(DanmakuBurnProfile profile) => profile switch {
        DanmakuBurnProfile.BvidIntroOnly => "仅烧录 BV 号约 ",
        DanmakuBurnProfile.RegularOnly => "普通弹幕烧录约 ",
        DanmakuBurnProfile.AdvancedOnly => "高级弹幕烧录约 ",
        DanmakuBurnProfile.RegularAndAdvanced => "普通+高级弹幕烧录约 ",
        _ => "烧录后约 ",
    };

    public static long? Progressive(JsonElement durl) {
        if (durl.ValueKind != JsonValueKind.Array || durl.GetArrayLength() == 0) return null;
        long total = 0;
        foreach (var part in durl.EnumerateArray()) {
            var bytes = part.Num("size");
            if (bytes <= 0 || bytes > long.MaxValue - total) return null;
            total += bytes;
        }
        return total;
    }

    public static string Format(long? bytes) => bytes is > 0
        ? bytes >= 1073741824L ? $"{bytes / 1073741824.0:F2} GiB"
        : bytes >= 1048576L ? $"{bytes / 1048576.0:F1} MiB"
        : $"{Math.Max(1.0, bytes.Value / 1024.0):F0} KiB"
        : "大小未知";

    public static string FormatRange(long minBytes, long maxBytes) {
        if (minBytes <= 0 || maxBytes <= 0) return "大小未知";
        if (minBytes > maxBytes) (minBytes, maxBytes) = (maxBytes, minBytes);
        var low = Format(minBytes);
        var high = Format(maxBytes);
        if (low == high) return low;
        foreach (var unit in new[] { " GiB", " MiB", " KiB" }) {
            if (low.EndsWith(unit, StringComparison.Ordinal) && high.EndsWith(unit, StringComparison.Ordinal))
                return $"{low[..^unit.Length]}–{high}";
        }
        return $"{low}–{high}";
    }

    public static string FormatSelectionSummary(IEnumerable<SelectionSizeEntry> entries) {
        long nominalTotal = 0, minTotal = 0, maxTotal = 0, unpredictableOriginalTotal = 0;
        var unknown = 0;
        var unpredictable = 0;
        var anyBurn = false;
        var overflow = false;
        var uniformProfile = DanmakuBurnProfile.None;
        var mixedProfiles = false;

        static bool TryAdd(ref long acc, long value) {
            if (value > long.MaxValue - acc) return false;
            acc += value;
            return true;
        }

        foreach (var entry in entries) {
            if (entry.IsBurn) {
                anyBurn = true;
                if (uniformProfile == DanmakuBurnProfile.None) uniformProfile = entry.BurnProfile;
                else if (uniformProfile != entry.BurnProfile) mixedProfiles = true;

                if (entry.BurnUnpredictable) {
                    unpredictable++;
                    if (entry.NormalBytes is > 0 and var orig && orig <= long.MaxValue - unpredictableOriginalTotal)
                        unpredictableOriginalTotal += orig;
                } else if (entry.BurnEstimate is { NominalBytes: > 0 } burn) {
                    if (!TryAdd(ref nominalTotal, burn.NominalBytes) ||
                        !TryAdd(ref minTotal, burn.MinBytes) ||
                        !TryAdd(ref maxTotal, burn.MaxBytes))
                        overflow = true;
                } else {
                    unknown++;
                }
            } else if (entry.NormalBytes is > 0 and var bytes) {
                mixedProfiles = true;
                if (!TryAdd(ref nominalTotal, bytes) ||
                    !TryAdd(ref minTotal, bytes) ||
                    !TryAdd(ref maxTotal, bytes))
                    overflow = true;
            } else {
                mixedProfiles = true;
                unknown++;
            }
        }

        if (overflow) return Format(null);
        if (!anyBurn) return Format(nominalTotal) + (unknown > 0 ? $"（另有 {unknown} 项未知）" : "");
        if (unpredictable > 0) {
            if (nominalTotal <= 0) {
                return unpredictableOriginalTotal > 0
                    ? $"原片 {Format(unpredictableOriginalTotal)}（FFmpeg 质量模式烧录大小不定）"
                    : "FFmpeg 质量模式烧录大小不定";
            }
            return $"约 {Format(nominalTotal)}（另有 {unpredictable} 项 FFmpeg 烧录大小不定）";
        }
        if (nominalTotal <= 0) return "烧录大小未知";
        var range = FormatRange(minTotal, maxTotal);
        var prefix = mixedProfiles ? "烧录后约 " : BurnProfileSummaryPrefix(uniformProfile);
        return unknown > 0
            ? $"{prefix}{Format(nominalTotal)}（{range}，另有 {unknown} 项未知）"
            : $"{prefix}{Format(nominalTotal)}（{range}）";
    }
}
