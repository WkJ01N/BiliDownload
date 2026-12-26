using System.Globalization;
using System.Text;

namespace BiliDownload.Core;

public enum DanmakuMotion { Scroll, Reverse, Top, Bottom }

public sealed record DanmakuComment(
    long Id,
    int TimeMs,
    DanmakuMotion Motion,
    int FontSize,
    int RgbColor,
    string Text,
    int Weight = 0,
    bool IsHighLike = false,
    bool IsVipGradual = false);

public sealed record DanmakuStyleSettings(
    float Opacity = 1.0f,
    float FontScale = 0.9f,
    float DisplayAreaRatio = 0.75f,
    float ScrollDurationSec = 8.0f,
    float OutlineWidth = 1.5f,
    bool Bold = true,
    bool MergeDuplicates = true,
    int MinWeight = 0,
    int MaxOnScreen = 60,
    string FontFamily = "",
    bool ShowSourceBvidIntro = true)
{
    public static readonly DanmakuStyleSettings Default = new();

    public DanmakuStyleSettings Normalize() => new(
        Opacity: float.IsFinite(Opacity) ? Math.Clamp(Opacity, 0.25f, 1.0f) : Default.Opacity,
        FontScale: float.IsFinite(FontScale) ? Math.Clamp(FontScale, 0.6f, 1.6f) : Default.FontScale,
        DisplayAreaRatio: float.IsFinite(DisplayAreaRatio) ? Math.Clamp(DisplayAreaRatio, 0.25f, 1.0f) : Default.DisplayAreaRatio,
        ScrollDurationSec: float.IsFinite(ScrollDurationSec) ? Math.Clamp(ScrollDurationSec, 4.0f, 14.0f) : Default.ScrollDurationSec,
        OutlineWidth: float.IsFinite(OutlineWidth) ? Math.Clamp(OutlineWidth, 0.5f, 3.0f) : Default.OutlineWidth,
        Bold: Bold,
        MergeDuplicates: MergeDuplicates,
        MinWeight: Math.Clamp(MinWeight, 0, 10),
        MaxOnScreen: MaxOnScreen <= 0 ? 0 : Math.Clamp(MaxOnScreen, 15, 200),
        FontFamily: (FontFamily ?? "").Trim(),
        ShowSourceBvidIntro: ShowSourceBvidIntro);
}

public sealed record PlacedDanmaku(
    int StartMs,
    int EndMs,
    float StartX,
    float EndX,
    float TopY,
    float FontPx,
    float WidthPx,
    int RgbColor,
    float Opacity,
    float OutlinePx,
    bool Bold,
    bool IsFixed,
    string Text,
    bool IsHighLike = false,
    bool IsVipGradual = false)
{
    public float CurrentX(int timeMs)
    {
        if (IsFixed || EndMs <= StartMs) return StartX;
        var t = Math.Clamp((float)(timeMs - StartMs) / (EndMs - StartMs), 0f, 1f);
        return StartX + (EndX - StartX) * t;
    }
}

public readonly record struct DanmakuViewMeta(int State, int TotalSegments);

/// <summary>
/// Zero-dependency wire reader for Bilibili's protobuf danmaku APIs:
/// - DmWebViewReply (/x/v2/dm/web/view): state=1, dmSge=4 (pageSize=1, total=2)
/// - DmSegMobileReply (/x/v2/dm/web/seg.so): elems=1 (DanmakuElem: id=1, progress=2, mode=3, fontsize=4, color=5, content=7, weight=9, attr=13[bit2=highLike], colorful=24[60001=VipGradualColor])
/// </summary>
public static class DanmakuProtobuf
{
    private const int MaxCommentsPerSegment = 50_000;

    public static DanmakuViewMeta ParseViewReply(ReadOnlySpan<byte> data)
    {
        var state = 0;
        var totalSegments = 0;
        var pos = 0;
        while (pos < data.Length)
        {
            if (!TryReadVarint(data, ref pos, out var tag)) break;
            var field = (int)(tag >> 3);
            var wire = (int)(tag & 0x7);
            if (field == 1 && wire == 0)
            {
                if (!TryReadVarint(data, ref pos, out var v)) break;
                state = (int)v;
            }
            else if (field == 4 && wire == 2)
            {
                if (!TryReadBytes(data, ref pos, out var nested)) break;
                totalSegments = ParseSegConfigTotal(nested);
            }
            else if (!SkipField(data, ref pos, wire))
            {
                break;
            }
        }
        return new DanmakuViewMeta(state, Math.Clamp(totalSegments, 0, 100));
    }

    private static int ParseSegConfigTotal(ReadOnlySpan<byte> data)
    {
        var total = 0;
        var pos = 0;
        while (pos < data.Length)
        {
            if (!TryReadVarint(data, ref pos, out var tag)) break;
            var field = (int)(tag >> 3);
            var wire = (int)(tag & 0x7);
            if (field == 2 && wire == 0)
            {
                if (!TryReadVarint(data, ref pos, out var v)) break;
                total = (int)Math.Clamp((long)v, 0L, 100L);
            }
            else if (!SkipField(data, ref pos, wire))
            {
                break;
            }
        }
        return total;
    }

    public static List<DanmakuComment> ParseSegReply(ReadOnlySpan<byte> data)
    {
        var result = new List<DanmakuComment>();
        var pos = 0;
        while (pos < data.Length && result.Count < MaxCommentsPerSegment)
        {
            if (!TryReadVarint(data, ref pos, out var tag)) break;
            var field = (int)(tag >> 3);
            var wire = (int)(tag & 0x7);
            if (field == 1 && wire == 2)
            {
                if (!TryReadBytes(data, ref pos, out var elemBytes)) break;
                if (ParseElem(elemBytes) is { } comment) result.Add(comment);
            }
            else if (!SkipField(data, ref pos, wire))
            {
                break;
            }
        }
        return result;
    }

    private static DanmakuComment? ParseElem(ReadOnlySpan<byte> data)
    {
        long id = 0;
        var progressMs = -1;
        var mode = 0;
        var fontSize = 25;
        var rgb = 0xFFFFFF;
        var weight = 0;
        var isHighLike = false;
        var isVipGradual = false;
        string? content = null;

        var pos = 0;
        while (pos < data.Length)
        {
            if (!TryReadVarint(data, ref pos, out var tag)) break;
            var field = (int)(tag >> 3);
            var wire = (int)(tag & 0x7);
            switch (field, wire)
            {
                case (1, 0):
                    if (!TryReadVarint(data, ref pos, out var idVal)) return null;
                    id = (long)idVal;
                    break;
                case (2, 0):
                    if (!TryReadVarint(data, ref pos, out var progVal)) return null;
                    progressMs = (int)Math.Clamp((long)progVal, -1L, 86_400_000L);
                    break;
                case (3, 0):
                    if (!TryReadVarint(data, ref pos, out var modeVal)) return null;
                    mode = (int)modeVal;
                    break;
                case (4, 0):
                    if (!TryReadVarint(data, ref pos, out var fsVal)) return null;
                    fontSize = (int)Math.Clamp((long)fsVal, 12L, 48L);
                    break;
                case (5, 0):
                    if (!TryReadVarint(data, ref pos, out var colorVal)) return null;
                    rgb = (int)(colorVal & 0xFFFFFFUL);
                    break;
                case (7, 2):
                    if (!TryReadBytes(data, ref pos, out var strBytes)) return null;
                    content = Encoding.UTF8.GetString(strBytes);
                    break;
                case (9, 0):
                    if (!TryReadVarint(data, ref pos, out var weightVal)) return null;
                    weight = (int)Math.Clamp((long)weightVal, 0L, 11L);
                    break;
                case (13, 0):
                    if (!TryReadVarint(data, ref pos, out var attrVal)) return null;
                    isHighLike = (attrVal & 4UL) != 0;
                    break;
                case (24, 0):
                    if (!TryReadVarint(data, ref pos, out var colorfulVal)) return null;
                    isVipGradual = colorfulVal == 60001UL;
                    break;
                default:
                    if (!SkipField(data, ref pos, wire)) return null;
                    break;
            }
        }

        if (progressMs < 0 || string.IsNullOrWhiteSpace(content)) return null;
        var motion = mode switch
        {
            1 or 2 or 3 => DanmakuMotion.Scroll,
            4 => DanmakuMotion.Bottom,
            5 => DanmakuMotion.Top,
            6 => DanmakuMotion.Reverse,
            _ => (DanmakuMotion?)null,
        };
        if (motion == null) return null;
        var clean = CleanCommentText(content);
        if (clean.Length == 0) return null;
        return new DanmakuComment(id, progressMs, motion.Value, fontSize, rgb, clean, weight, isHighLike, isVipGradual);
    }

    internal static string CleanCommentText(string raw)
    {
        var trimmed = raw.Trim();
        if (trimmed.Length == 0) return "";
        var sb = new StringBuilder(Math.Min(trimmed.Length, 256));
        var runes = 0;
        foreach (var rune in trimmed.EnumerateRunes())
        {
            if (runes >= 256) break;
            if (rune.Value is '\u2028' or '\u2029' || Rune.IsControl(rune))
            {
                sb.Append(' ');
            }
            else
            {
                sb.Append(rune);
            }
            runes++;
        }
        return sb.ToString().Trim();
    }

    private static bool TryReadVarint(ReadOnlySpan<byte> data, ref int pos, out ulong value)
    {
        value = 0;
        var shift = 0;
        while (pos < data.Length && shift < 64)
        {
            var b = data[pos++];
            value |= (ulong)(b & 0x7F) << shift;
            if ((b & 0x80) == 0) return true;
            shift += 7;
        }
        return false;
    }

    private static bool TryReadBytes(ReadOnlySpan<byte> data, ref int pos, out ReadOnlySpan<byte> slice)
    {
        slice = default;
        if (!TryReadVarint(data, ref pos, out var len)) return false;
        if (len > (ulong)(data.Length - pos)) return false;
        var count = (int)len;
        slice = data.Slice(pos, count);
        pos += count;
        return true;
    }

    private static bool SkipField(ReadOnlySpan<byte> data, ref int pos, int wire)
    {
        switch (wire)
        {
            case 0:
                return TryReadVarint(data, ref pos, out _);
            case 1:
                if (data.Length - pos < 8) return false;
                pos += 8;
                return true;
            case 2:
                return TryReadBytes(data, ref pos, out _);
            case 5:
                if (data.Length - pos < 4) return false;
                pos += 4;
                return true;
            default:
                return false;
        }
    }
}

public static class DanmakuLayoutEngine
{
    private const int FixedDurationMs = 4200;
    private const int DuplicateWindowMs = 4000;

    public const int HighLikeGoldRgb = 0xFFD15C;
    public const int VipPinkStartRgb = 0xFB7299;
    public const int VipPinkMidRgb = 0xFF98B9;
    public const int VipPinkEndRgb = 0xFFB870;
    public const float HighLikeIconAdvanceFactor = 1.16f;

    public static float HighLikeIconAdvancePx(float fontPx) => fontPx * HighLikeIconAdvanceFactor;

    public const string SamplePreviewBvid = "BV1xx411c7mD";

    public static IReadOnlyList<DanmakuComment> WithSourceBvidIntro(
        IReadOnlyList<DanmakuComment> comments,
        string? bvid,
        DanmakuStyleSettings? styleSettings = null)
    {
        var style = (styleSettings ?? DanmakuStyleSettings.Default).Normalize();
        if (!style.ShowSourceBvidIntro) return comments;
        var cleanBvid = (bvid ?? "").Trim();
        if (cleanBvid.Length == 0) return comments;
        var introText = $"原视频：{cleanBvid}";
        if (comments.Count > 0 && comments[0].Id == -1L && comments[0].Text == introText) return comments;
        var intro = new DanmakuComment(
            Id: -1L,
            TimeMs: 0,
            Motion: DanmakuMotion.Top,
            FontSize: 25,
            RgbColor: 0xFFFFFF,
            Text: introText,
            Weight: 10);
        var merged = new List<DanmakuComment>(comments.Count + 1) { intro };
        merged.AddRange(comments);
        return merged;
    }

    public static IReadOnlyList<PlacedDanmaku> Layout(
        IReadOnlyList<DanmakuComment> rawComments,
        int videoWidth,
        int videoHeight,
        DanmakuStyleSettings? styleSettings = null)
    {
        if (rawComments.Count == 0) return [];
        var style = (styleSettings ?? DanmakuStyleSettings.Default).Normalize();
        var width = Math.Max(320, videoWidth);
        var height = Math.Max(240, videoHeight);

        var filtered = FilterAndDeduplicate(rawComments, style);
        if (filtered.Count == 0) return [];

        // Scale typography smoothly to real video dimensions (handles 480p, 1080p, 4K, and 9:16 portrait!).
        var shortEdge = Math.Min(width, height);
        var minBaseFont = Math.Max(10f, shortEdge * 0.02f);
        var baseFontPx = Math.Clamp(shortEdge * 0.044f * style.FontScale, minBaseFont, 112f);
        var lineHeight = baseFontPx * 1.28f;
        var topMargin = Math.Max(10f, height * 0.02f);
        var bottomMargin = Math.Max(14f, height * 0.03f);
        var outlinePx = Math.Clamp(style.OutlineWidth * (baseFontPx / 32f), 0.8f, 6.0f);
        var gapPx = Math.Max(14f, baseFontPx * 0.65f);
        var scrollDurationMs = (int)Math.Round(style.ScrollDurationSec * 1000f);

        var usableScrollHeight = Math.Max(lineHeight, height * style.DisplayAreaRatio - topMargin);
        var scrollLaneCount = Math.Clamp((int)Math.Floor(usableScrollHeight / lineHeight), 2, 32);
        var fixedLaneCount = Math.Clamp((int)Math.Floor((height * 0.45f) / lineHeight), 2, 10);

        var scrollSlots = new ScrollSlot?[scrollLaneCount];
        var topUntil = new int[fixedLaneCount];
        var bottomUntil = new int[fixedLaneCount];
        var activeEndHeap = style.MaxOnScreen > 0 ? new PriorityQueue<int, int>() : null;

        var placed = new List<PlacedDanmaku>(Math.Min(filtered.Count, 4096));

        foreach (var comment in filtered)
        {
            if (activeEndHeap != null)
            {
                while (activeEndHeap.Count > 0 && activeEndHeap.Peek() <= comment.TimeMs)
                    activeEndHeap.Dequeue();
                if (activeEndHeap.Count >= style.MaxOnScreen) continue;
            }

            var sizeRatio = Math.Clamp(comment.FontSize / 25f, 0.72f, 1.44f);
            var fontPx = Math.Clamp(baseFontPx * sizeRatio, 9f, 128f);
            var textWidthPx = EstimateTextWidthPx(comment.Text, fontPx) + (comment.IsHighLike ? HighLikeIconAdvancePx(fontPx) : 0f);

            if (comment.Motion is DanmakuMotion.Top or DanmakuMotion.Bottom)
            {
                var isTop = comment.Motion == DanmakuMotion.Top;
                var lanes = isTop ? topUntil : bottomUntil;
                var lane = Array.FindIndex(lanes, until => until <= comment.TimeMs);
                if (lane < 0) continue;
                var endMs = comment.TimeMs + FixedDurationMs;
                lanes[lane] = endMs;
                var topY = isTop
                    ? topMargin + lane * lineHeight
                    : Math.Max(topMargin, height - bottomMargin - (lane + 1) * lineHeight);
                var x = (width - textWidthPx) * 0.5f;
                placed.Add(new PlacedDanmaku(
                    StartMs: comment.TimeMs,
                    EndMs: endMs,
                    StartX: x,
                    EndX: x,
                    TopY: topY,
                    FontPx: fontPx,
                    WidthPx: textWidthPx,
                    RgbColor: comment.RgbColor,
                    Opacity: style.Opacity,
                    OutlinePx: outlinePx,
                    Bold: style.Bold,
                    IsFixed: true,
                    Text: comment.Text,
                    IsHighLike: comment.IsHighLike,
                    IsVipGradual: comment.IsVipGradual));
                activeEndHeap?.Enqueue(endMs, endMs);
            }
            else
            {
                var reverse = comment.Motion == DanmakuMotion.Reverse;
                var lane = Array.FindIndex(scrollSlots, slot => CanFollow(slot, comment.TimeMs, textWidthPx, reverse, width, scrollDurationMs, gapPx));
                if (lane < 0) continue;
                var endMs = comment.TimeMs + scrollDurationMs;
                scrollSlots[lane] = new ScrollSlot(comment.TimeMs, textWidthPx, reverse);
                var topY = topMargin + lane * lineHeight;
                var startX = reverse ? -textWidthPx : (float)width;
                var endX = reverse ? (float)width : -textWidthPx;
                placed.Add(new PlacedDanmaku(
                    StartMs: comment.TimeMs,
                    EndMs: endMs,
                    StartX: startX,
                    EndX: endX,
                    TopY: topY,
                    FontPx: fontPx,
                    WidthPx: textWidthPx,
                    RgbColor: comment.RgbColor,
                    Opacity: style.Opacity,
                    OutlinePx: outlinePx,
                    Bold: style.Bold,
                    IsFixed: false,
                    Text: comment.Text,
                    IsHighLike: comment.IsHighLike,
                    IsVipGradual: comment.IsVipGradual));
                activeEndHeap?.Enqueue(endMs, endMs);
            }
        }

        return placed;
    }

    public static string ToStyledAss(
        IReadOnlyList<PlacedDanmaku> placed,
        int videoWidth,
        int videoHeight,
        DanmakuStyleSettings? styleSettings = null)
    {
        var style = (styleSettings ?? DanmakuStyleSettings.Default).Normalize();
        var width = Math.Max(320, videoWidth);
        var height = Math.Max(240, videoHeight);
        var fontName = string.IsNullOrWhiteSpace(style.FontFamily) ? "Microsoft YaHei UI" : style.FontFamily;
        var alphaHex = ((int)Math.Round((1f - style.Opacity) * 255f)).ToString("X2", CultureInfo.InvariantCulture);
        var boldFlag = style.Bold ? -1 : 0;
        var outline = style.OutlineWidth.ToString("0.0", CultureInfo.InvariantCulture);
        var baseFs = (int)Math.Round(Math.Clamp(Math.Min(width, height) * 0.044f * style.FontScale, 16f, 112f));

        var sb = new StringBuilder(placed.Count * 110 + 512);
        sb.Append(CultureInfo.InvariantCulture,
            $"""
            [Script Info]
            ScriptType: v4.00+
            PlayResX: {width}
            PlayResY: {height}
            WrapStyle: 2
            ScaledBorderAndShadow: yes

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Danmaku,{fontName},{baseFs},&H{alphaHex}FFFFFF,&H{alphaHex}FFFFFF,&H{alphaHex}000000,&H80000000,{boldFlag},0,0,0,100,100,0,0,1,{outline},0.8,7,0,0,0,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            """);
        sb.Append('\n');

        foreach (var item in placed)
        {
            var start = FormatAssTimestamp(item.StartMs);
            var end = FormatAssTimestamp(item.EndMs);
            var effectiveRgb = item.IsVipGradual ? VipPinkStartRgb : item.RgbColor;
            var bgr = ((effectiveRgb & 0xFF) << 16) | (effectiveRgb & 0xFF00) | ((effectiveRgb >> 16) & 0xFF);
            var fs = (int)Math.Round(item.FontPx);
            var safe = EscapeAssText(item.Text);
            var prefix = item.IsHighLike
                ? $"{{\\c&H5CD1FF&}}{BuildAssThumbsUpDrawing(item.FontPx)}{{\\c&H{bgr:X6}&}} "
                : "";
            if (item.IsFixed)
            {
                var cx = (int)Math.Round(width * 0.5f);
                var y = (int)Math.Round(item.TopY);
                sb.Append(CultureInfo.InvariantCulture,
                    $"Dialogue: 1,{start},{end},Danmaku,,0,0,0,,{{\\an8\\pos({cx},{y})\\fs{fs}\\c&H{bgr:X6}&}}{prefix}{safe}\n");
            }
            else
            {
                var x1 = (int)Math.Round(item.StartX);
                var x2 = (int)Math.Round(item.EndX);
                var y = (int)Math.Round(item.TopY);
                sb.Append(CultureInfo.InvariantCulture,
                    $"Dialogue: 0,{start},{end},Danmaku,,0,0,0,,{{\\an7\\move({x1},{y},{x2},{y})\\fs{fs}\\c&H{bgr:X6}&}}{prefix}{safe}\n");
            }
        }
        return sb.ToString();
    }

    public static float EstimateTextWidthPx(string text, float fontPx)
    {
        if (string.IsNullOrEmpty(text)) return 0f;
        var units = 0f;
        foreach (var rune in text.EnumerateRunes())
        {
            var v = rune.Value;
            units += v switch
            {
                ' ' or '\t' => 0.34f,
                >= 0x21 and <= 0x2F or >= 0x3A and <= 0x40 or >= 0x5B and <= 0x60 or >= 0x7B and <= 0x7E => 0.44f,
                >= 'A' and <= 'Z' => 0.66f,
                >= 'a' and <= 'z' or >= '0' and <= '9' => 0.56f,
                >= 0x1F000 => 1.18f, // Emoji
                >= 0x2E80 => 1.02f,  // CJK / full-width
                _ => 0.72f,
            };
        }
        return units * fontPx + 10f;
    }

    private static List<DanmakuComment> FilterAndDeduplicate(IReadOnlyList<DanmakuComment> rawComments, DanmakuStyleSettings style)
    {
        var sorted = rawComments
            .Where(c => c.TimeMs >= 0 && c.Text.Length > 0 && (style.MinWeight <= 0 || c.Weight >= style.MinWeight))
            .OrderBy(c => c.TimeMs)
            .ThenBy(c => c.Id)
            .ToList();

        if (!style.MergeDuplicates || sorted.Count <= 1) return sorted;

        var merged = new List<DanmakuComment>(sorted.Count);
        var recentByKey = new Dictionary<(DanmakuMotion, string), (int Index, int LastTimeMs, int Count)>();

        foreach (var comment in sorted)
        {
            var normKey = (comment.Motion, comment.Text.ToLowerInvariant());
            if (recentByKey.TryGetValue(normKey, out var existing) && comment.TimeMs - existing.LastTimeMs <= DuplicateWindowMs)
            {
                var nextCount = existing.Count + 1;
                recentByKey[normKey] = (existing.Index, comment.TimeMs, nextCount);
                var anchor = merged[existing.Index];
                merged[existing.Index] = anchor with
                {
                    Text = $"{comment.Text} ×{nextCount}",
                    Weight = Math.Max(anchor.Weight, comment.Weight),
                    IsHighLike = anchor.IsHighLike || comment.IsHighLike,
                    IsVipGradual = anchor.IsVipGradual || comment.IsVipGradual,
                };
            }
            else
            {
                var idx = merged.Count;
                merged.Add(comment);
                recentByKey[normKey] = (idx, comment.TimeMs, 1);
            }
        }
        return merged;
    }

    private readonly record struct ScrollSlot(int StartMs, float WidthPx, bool Reverse);

    private static bool CanFollow(ScrollSlot? previous, int startMs, float widthPx, bool reverse, int screenWidth, int durationMs, float gapPx)
    {
        if (previous is not { } prev) return true;
        var elapsed = startMs - prev.StartMs;
        if (elapsed >= durationMs) return true;
        if (prev.Reverse != reverse) return false;
        // 1) Previous tail must have entered the screen with gapPx margin at startMs.
        var prevSpeed = (screenWidth + prev.WidthPx) / durationMs;
        var prevDist = prevSpeed * elapsed;
        if (prevDist < prev.WidthPx + gapPx) return false;
        // 2) Current head must not catch up to previous tail before previous exits the screen.
        var curSpeed = (screenWidth + widthPx) / durationMs;
        var remaining = durationMs - elapsed;
        var curDistWhenPrevExits = curSpeed * remaining;
        return curDistWhenPrevExits <= screenWidth - gapPx;
    }

    private static string FormatAssTimestamp(int ms)
    {
        var cs = Math.Max(0, ms) / 10;
        return FormattableString.Invariant($"{cs / 360000}:{cs / 6000 % 60:D2}:{cs / 100 % 60:D2}.{cs % 100:D2}");
    }

    private static string EscapeAssText(string text) =>
        text.Replace('\\', '＼').Replace('{', '｛').Replace('}', '｝');

    private static string BuildAssThumbsUpDrawing(float fontPx)
    {
        var s = Math.Max(12f, fontPx * 0.84f) / 24f;
        int P(float v) => (int)Math.Round(v * s);
        // Cuff + raised thumb silhouette in 24x24 normalized coordinates
        return FormattableString.Invariant(
            $"{{\\p1}}m {P(2)} {P(11)} l {P(6)} {P(11)} {P(6)} {P(21)} {P(2)} {P(21)} m {P(8)} {P(11)} l {P(13)} {P(3)} {P(15)} {P(3)} {P(15)} {P(9)} {P(21)} {P(9)} {P(22)} {P(11)} {P(20)} {P(20)} {P(18)} {P(21)} {P(8)} {P(21)}{{\\p0}}");
    }

    public static IReadOnlyList<DanmakuComment> SamplePreviewComments() =>
    [
        new(1, 100, DanmakuMotion.Scroll, 25, 0xFFFFFF, "前方高能名场面！！🔥", Weight: 10, IsHighLike: true),
        new(2, 300, DanmakuMotion.Top, 25, 0xFB7299, "大会员高赞置顶 · 重点标记 ✨", Weight: 9, IsHighLike: true, IsVipGradual: true),
        new(3, 550, DanmakuMotion.Scroll, 25, 0xFB7299, "大会员粉渐变弹幕太好看了吧", Weight: 8, IsVipGradual: true),
        new(4, 750, DanmakuMotion.Scroll, 25, 0x66CCFF, "画质拉满，这弹幕质感太爽了", Weight: 7),
        new(5, 950, DanmakuMotion.Bottom, 25, 0xA8FF78, "底部弹幕（自动避开原生字幕）", Weight: 6),
        new(6, 1150, DanmakuMotion.Scroll, 25, 0xFF85C0, "支持彩色 Emoji 和自适应横竖屏 🎉", Weight: 5),
        new(7, 1350, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈 ×12", Weight: 4),
        new(8, 1550, DanmakuMotion.Scroll, 25, 0xFFFFFF, "空降成功！感谢指路", Weight: 3),
        new(9, 1750, DanmakuMotion.Scroll, 25, 0xFFD966, "这段反复看了十遍", Weight: 2),
        new(10, 1950, DanmakuMotion.Scroll, 25, 0xFFFFFF, "前排围观", Weight: 1),
        new(11, 2100, DanmakuMotion.Scroll, 25, 0xD0D4DC, "打卡打卡打卡", Weight: 0),
        new(12, 2250, DanmakuMotion.Scroll, 25, 0xD0D4DC, "路过水一条弹幕", Weight: 0),
    ];
}

public static class DanmakuBurnBitrate
{
    public static long MeasureSourceVideoBitrateBps(
        long fileSizeBytes,
        long durationUs,
        long containerVideoBitrateBps,
        long containerAudioBitrateBps,
        bool hasAudio)
    {
        if (containerVideoBitrateBps is >= 200_000 and <= 40_000_000)
            return containerVideoBitrateBps;
        if (fileSizeBytes <= 0 || durationUs <= 250_000)
            return 0;
        var totalBps = (long)Math.Round((fileSizeBytes * 8_000_000.0) / durationUs);
        var audioBps = !hasAudio
            ? 0L
            : containerAudioBitrateBps is >= 32_000 and <= 1_000_000
                ? containerAudioBitrateBps
                : 128_000L;
        return Math.Max(0L, totalBps - audioBps);
    }

    public static uint ComputeTargetBitrate(
        uint width,
        uint height,
        double fps,
        long sourceVideoBitrateBps,
        string? sourceCodec = null)
    {
        var safeW = Math.Max(16u, width);
        var safeH = Math.Max(16u, height);
        var safeFps = Math.Clamp(fps, 15.0, 120.0);
        // Sublinear FPS scaling: 60fps needs ~1.41x of 30fps, not 2.0x.
        var fpsScale = Math.Sqrt(safeFps / 30.0);
        var refBps = (long)Math.Round(safeW * (double)safeH * 30.0 * fpsScale * 0.055);
        var minBps = Math.Clamp((long)Math.Round(refBps * 0.35), 500_000L, 3_500_000L);
        var maxBps = Math.Clamp((long)Math.Round(refBps * 2.20), 3_000_000L, 22_000_000L);
        if (sourceVideoBitrateBps <= 0)
            return (uint)Math.Clamp(refBps, minBps, maxBps);

        var codec = (sourceCodec ?? "").ToLowerInvariant();
        var codecFactor = codec.Contains("hevc") || codec.Contains("h265")
            ? 1.18
            : codec.Contains("av01") || codec.Contains("av1") || codec.Contains("vp9")
                ? 1.22
                : 1.05;
        var target = (long)Math.Round(sourceVideoBitrateBps * codecFactor);
        return (uint)Math.Clamp(target, minBps, maxBps);
    }
}
