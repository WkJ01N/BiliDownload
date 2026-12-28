using System.Globalization;
using System.Text;
using System.Text.Json;

namespace BiliDownload.Core;

public enum DanmakuMotion { Scroll, Reverse, Top, Bottom, Advanced, BasPath, BasText }

public readonly record struct AdvancedDanmakuPoint(float X, float Y);

public sealed record AdvancedDanmakuSpec(
    float StartX,
    float StartY,
    float EndX,
    float EndY,
    bool NormalizedCoords,
    float StartAlpha,
    float EndAlpha,
    int DurationMs,
    float RotateZDeg = 0f,
    float RotateYDeg = 0f,
    int MoveDurationMs = 0,
    int MoveDelayMs = 0,
    bool HasOutline = true,
    string FontFamily = "",
    bool LinearSpeedup = false,
    IReadOnlyList<AdvancedDanmakuPoint>? PathPoints = null);

public sealed record DanmakuComment(
    long Id,
    int TimeMs,
    DanmakuMotion Motion,
    int FontSize,
    int RgbColor,
    string Text,
    int Weight = 0,
    bool IsHighLike = false,
    bool IsVipGradual = false,
    AdvancedDanmakuSpec? Advanced = null,
    BasPathSpec? BasPath = null,
    BasTextSpec? BasText = null);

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
    bool ShowSourceBvidIntro = true,
    bool IncludeAdvancedDanmaku = true,
    bool IncludeRegularDanmaku = true)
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
        ShowSourceBvidIntro: ShowSourceBvidIntro,
        IncludeAdvancedDanmaku: IncludeAdvancedDanmaku,
        IncludeRegularDanmaku: IncludeRegularDanmaku);
}

public readonly record struct BasSampleState(
    float X,
    float Y,
    float Alpha,
    float Scale,
    float RotateZDeg,
    float RotateYDeg);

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
    bool IsVipGradual = false,
    bool IsAdvanced = false,
    float? EndY = null,
    float EndOpacity = -1f,
    float RotateZDeg = 0f,
    float RotateYDeg = 0f,
    int MoveDelayMs = 0,
    int MoveDurationMs = -1,
    bool LinearSpeedup = false,
    bool HasOutline = true,
    string? FontFamily = null,
    IReadOnlyList<AdvancedDanmakuPoint>? PathPoints = null,
    BasPathSpec? BasPath = null,
    BasTextSpec? BasText = null,
    int VideoWidth = 0,
    int VideoHeight = 0)
{
    public bool IsBas => BasPath != null || BasText != null;

    public BasSampleState SampleBasState(int timeMs)
    {
        var keyframes = BasPath?.Keyframes ?? BasText?.Keyframes;
        if (keyframes == null || keyframes.Count == 0)
            return new BasSampleState(StartX, TopY, Opacity, 1f, RotateZDeg, RotateYDeg);

        BasKeyframe chosen = keyframes[^1];
        for (var i = 0; i < keyframes.Count; i++)
        {
            var kf = keyframes[i];
            if (timeMs < kf.StartMs)
            {
                if (i == 0) return new BasSampleState(0f, 0f, 0f, 1f, 0f, 0f);
                chosen = keyframes[i - 1];
                break;
            }
            if (timeMs <= kf.EndMs)
            {
                chosen = kf;
                break;
            }
        }
        var span = Math.Max(1, chosen.EndMs - chosen.StartMs);
        var t = Math.Clamp((float)(timeMs - chosen.StartMs) / span, 0f, 1f);
        var w = VideoWidth > 0 ? VideoWidth : 1280f;
        var h = VideoHeight > 0 ? VideoHeight : 720f;
        var xRaw = chosen.FromX + (chosen.ToX - chosen.FromX) * t;
        var yRaw = chosen.FromY + (chosen.ToY - chosen.FromY) * t;
        var x = chosen.XPercent ? xRaw * w : xRaw * (w / 1280f);
        var y = chosen.YPercent ? yRaw * h : yRaw * (h / 720f);
        var alpha = Math.Clamp((chosen.FromAlpha + (chosen.ToAlpha - chosen.FromAlpha) * t) * Opacity, 0f, 1f);
        var scale = Math.Clamp(chosen.FromScale + (chosen.ToScale - chosen.FromScale) * t, 0.01f, 20f);
        var rotZ = chosen.FromRotateZ + (chosen.ToRotateZ - chosen.FromRotateZ) * t;
        var rotY = chosen.FromRotateY + (chosen.ToRotateY - chosen.FromRotateY) * t;
        return new BasSampleState(x, y, alpha, scale, rotZ, rotY);
    }
    public float MotionProgress(int timeMs)
    {
        if (!IsAdvanced)
        {
            if (IsFixed || EndMs <= StartMs) return 0f;
            return Math.Clamp((float)(timeMs - StartMs) / (EndMs - StartMs), 0f, 1f);
        }
        var elapsed = timeMs - StartMs;
        if (elapsed <= MoveDelayMs) return 0f;
        var effectiveDur = MoveDurationMs > 0 ? MoveDurationMs : Math.Max(1, EndMs - StartMs - MoveDelayMs);
        var raw = Math.Clamp((float)(elapsed - MoveDelayMs) / effectiveDur, 0f, 1f);
        return LinearSpeedup ? raw * raw : raw;
    }

    public (float X, float Y) CurrentPosition(int timeMs)
    {
        if (!IsAdvanced)
            return (CurrentX(timeMs), TopY);

        var t = MotionProgress(timeMs);
        if (PathPoints is { Count: >= 2 } pts)
            return InterpolatePath(pts, t);

        var endY = EndY ?? TopY;
        return (StartX + (EndX - StartX) * t, TopY + (endY - TopY) * t);
    }

    public float CurrentX(int timeMs)
    {
        if (IsAdvanced) return CurrentPosition(timeMs).X;
        if (IsFixed || EndMs <= StartMs) return StartX;
        var t = Math.Clamp((float)(timeMs - StartMs) / (EndMs - StartMs), 0f, 1f);
        return StartX + (EndX - StartX) * t;
    }

    public float CurrentOpacity(int timeMs)
    {
        if (!IsAdvanced || EndOpacity < 0f || EndMs <= StartMs) return Opacity;
        var life = Math.Clamp((float)(timeMs - StartMs) / (EndMs - StartMs), 0f, 1f);
        return Math.Clamp(Opacity + (EndOpacity - Opacity) * life, 0f, 1f);
    }

    private static (float X, float Y) InterpolatePath(IReadOnlyList<AdvancedDanmakuPoint> pts, float t)
    {
        if (t <= 0f) return (pts[0].X, pts[0].Y);
        if (t >= 1f) return (pts[^1].X, pts[^1].Y);
        var totalLen = 0f;
        for (var i = 1; i < pts.Count; i++)
        {
            var dx = pts[i].X - pts[i - 1].X;
            var dy = pts[i].Y - pts[i - 1].Y;
            totalLen += MathF.Sqrt(dx * dx + dy * dy);
        }
        if (totalLen <= 0.001f) return (pts[0].X, pts[0].Y);
        var target = totalLen * t;
        var acc = 0f;
        for (var i = 1; i < pts.Count; i++)
        {
            var dx = pts[i].X - pts[i - 1].X;
            var dy = pts[i].Y - pts[i - 1].Y;
            var seg = MathF.Sqrt(dx * dx + dy * dy);
            if (acc + seg >= target && seg > 0.0001f)
            {
                var local = Math.Clamp((target - acc) / seg, 0f, 1f);
                return (pts[i - 1].X + dx * local, pts[i - 1].Y + dy * local);
            }
            acc += seg;
        }
        return (pts[^1].X, pts[^1].Y);
    }
}

public readonly record struct DanmakuViewMeta(int State, int TotalSegments, IReadOnlyList<string>? SpecialDms = null);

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
        List<string>? specialDms = null;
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
            else if (field == 6 && wire == 2)
            {
                if (!TryReadBytes(data, ref pos, out var urlBytes)) break;
                if ((specialDms?.Count ?? 0) < 12 && urlBytes.Length is > 0 and <= 2048)
                {
                    var url = Encoding.UTF8.GetString(urlBytes).Trim();
                    if (url.Length > 0)
                    {
                        specialDms ??= new List<string>(4);
                        specialDms.Add(url);
                    }
                }
            }
            else if (!SkipField(data, ref pos, wire))
            {
                break;
            }
        }
        return new DanmakuViewMeta(state, Math.Clamp(totalSegments, 0, 100), specialDms);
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
                ParseElemInto(elemBytes, result, MaxCommentsPerSegment - result.Count);
            }
            else if (!SkipField(data, ref pos, wire))
            {
                break;
            }
        }
        return result;
    }

    private static void ParseElemInto(ReadOnlySpan<byte> data, List<DanmakuComment> destination, int remainingCapacity)
    {
        if (remainingCapacity <= 0) return;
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
                    if (!TryReadVarint(data, ref pos, out var idVal)) return;
                    id = (long)idVal;
                    break;
                case (2, 0):
                    if (!TryReadVarint(data, ref pos, out var progVal)) return;
                    progressMs = (int)Math.Clamp((long)progVal, -1L, 86_400_000L);
                    break;
                case (3, 0):
                    if (!TryReadVarint(data, ref pos, out var modeVal)) return;
                    mode = (int)modeVal;
                    break;
                case (4, 0):
                    if (!TryReadVarint(data, ref pos, out var fsVal)) return;
                    fontSize = (int)Math.Clamp((long)fsVal, 8L, 256L);
                    break;
                case (5, 0):
                    if (!TryReadVarint(data, ref pos, out var colorVal)) return;
                    rgb = (int)(colorVal & 0xFFFFFFUL);
                    break;
                case (7, 2):
                    if (!TryReadBytes(data, ref pos, out var strBytes)) return;
                    content = Encoding.UTF8.GetString(strBytes);
                    break;
                case (9, 0):
                    if (!TryReadVarint(data, ref pos, out var weightVal)) return;
                    weight = (int)Math.Clamp((long)weightVal, 0L, 11L);
                    break;
                case (13, 0):
                    if (!TryReadVarint(data, ref pos, out var attrVal)) return;
                    isHighLike = (attrVal & 4UL) != 0;
                    break;
                case (24, 0):
                    if (!TryReadVarint(data, ref pos, out var colorfulVal)) return;
                    isVipGradual = colorfulVal == 60001UL;
                    break;
                default:
                    if (!SkipField(data, ref pos, wire)) return;
                    break;
            }
        }

        if (progressMs < 0 || string.IsNullOrWhiteSpace(content)) return;
        if (mode == 9)
        {
            var basItems = BasDanmakuParser.ParseScript(id, progressMs, content, Math.Min(remainingCapacity, 4096));
            if (basItems.Count > 0) destination.AddRange(basItems);
            return;
        }
        if (mode == 7)
        {
            if (ParseAdvancedSpec(content) is not { } adv) return;
            var advFontSize = Math.Clamp(fontSize, 8, 256);
            destination.Add(new DanmakuComment(id, progressMs, DanmakuMotion.Advanced, advFontSize, rgb, adv.Text, weight, isHighLike, isVipGradual, adv.Spec));
            return;
        }
        var motion = mode switch
        {
            1 or 2 or 3 => DanmakuMotion.Scroll,
            4 => DanmakuMotion.Bottom,
            5 => DanmakuMotion.Top,
            6 => DanmakuMotion.Reverse,
            _ => (DanmakuMotion?)null,
        };
        if (motion == null) return;
        var clean = CleanCommentText(content);
        if (clean.Length == 0) return;
        destination.Add(new DanmakuComment(id, progressMs, motion.Value, Math.Clamp(fontSize, 12, 48), rgb, clean, weight, isHighLike, isVipGradual));
    }

    /// <summary>
    /// Parses a Bilibili Mode 7 JSON array payload:
    /// [0:startX, 1:startY, 2:"startAlpha-endAlpha", 3:durationSec, 4:text,
    ///  5:rotateZ, 6:rotateY, 7:endX, 8:endY, 9:moveDurationMs, 10:moveDelayMs,
    ///  11:hasOutline, 12:fontFamily, 13:linearSpeedup, 14:svgPath]
    /// </summary>
    public static (string Text, AdvancedDanmakuSpec Spec)? ParseAdvancedSpec(string rawContent)
    {
        if (string.IsNullOrWhiteSpace(rawContent) || rawContent.Length > 8192) return null;
        var trimmed = rawContent.Trim();
        if (!trimmed.StartsWith('[')) return null;

        try
        {
            var sanitized = SanitizeMode7Json(trimmed);
            using var doc = JsonDocument.Parse(sanitized, new JsonDocumentOptions { AllowTrailingCommas = true, MaxDepth = 8 });
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Array || root.GetArrayLength() < 5) return null;

            var len = root.GetArrayLength();
            if (!TryReadJsonFloat(root[0], out var startX) || !TryReadJsonFloat(root[1], out var startY)) return null;
            var (startAlpha, endAlpha) = ParseAlphaPair(root[2]);
            if (!TryReadJsonFloat(root[3], out var durationSec) || !float.IsFinite(durationSec) || durationSec <= 0.02f) return null;
            var durationMs = Math.Clamp((int)Math.Round(durationSec * 1000f), 100, 60_000);

            var rawText = root[4].ValueKind == JsonValueKind.String ? root[4].GetString() : root[4].ToString();
            var text = CleanAdvancedText(rawText ?? "");
            if (text.Length == 0) return null;

            var rotateZ = len > 5 && TryReadJsonFloat(root[5], out var rz) ? NormalizeAngle(rz) : 0f;
            var rotateY = len > 6 && TryReadJsonFloat(root[6], out var ry) ? NormalizeAngle(ry) : 0f;
            var endX = len > 7 && TryReadJsonFloat(root[7], out var ex) ? ex : startX;
            var endY = len > 8 && TryReadJsonFloat(root[8], out var ey) ? ey : startY;
            var moveDelayMs = len > 10 && TryReadJsonFloat(root[10], out var delayF)
                ? Math.Clamp((int)Math.Round(delayF), 0, durationMs)
                : 0;
            var defaultMoveDur = Math.Max(0, durationMs - moveDelayMs);
            var moveDurationMs = len > 9 && TryReadJsonFloat(root[9], out var moveDurF) && moveDurF > 0f
                ? Math.Clamp((int)Math.Round(moveDurF), 1, durationMs)
                : defaultMoveDur;
            var hasOutline = len <= 11 || ReadJsonBool(root[11], defaultValue: true);
            var fontFamily = len > 12 && root[12].ValueKind == JsonValueKind.String
                ? CleanFontFamily(root[12].GetString())
                : "";
            var linearSpeedup = len > 13 && ReadJsonBool(root[13], defaultValue: false);
            var pathPoints = len > 14 && root[14].ValueKind == JsonValueKind.String
                ? ParseSvgPolyline(root[14].GetString())
                : null;

            var normalized = IsNormalizedCoord(startX) && IsNormalizedCoord(startY) &&
                IsNormalizedCoord(endX) && IsNormalizedCoord(endY) &&
                (pathPoints == null || pathPoints.All(p => IsNormalizedCoord(p.X) && IsNormalizedCoord(p.Y)));

            var spec = new AdvancedDanmakuSpec(
                StartX: startX,
                StartY: startY,
                EndX: endX,
                EndY: endY,
                NormalizedCoords: normalized,
                StartAlpha: startAlpha,
                EndAlpha: endAlpha,
                DurationMs: durationMs,
                RotateZDeg: rotateZ,
                RotateYDeg: rotateY,
                MoveDurationMs: moveDurationMs,
                MoveDelayMs: moveDelayMs,
                HasOutline: hasOutline,
                FontFamily: fontFamily,
                LinearSpeedup: linearSpeedup,
                PathPoints: pathPoints);
            return (text, spec);
        }
        catch (JsonException)
        {
            return null;
        }
    }

    private static bool IsNormalizedCoord(float v) => float.IsFinite(v) && MathF.Abs(v) <= 1.001f;

    private static float NormalizeAngle(float deg) => float.IsFinite(deg) ? Math.Clamp(deg, -3600f, 3600f) : 0f;

    private static string SanitizeMode7Json(string raw)
    {
        var sb = new StringBuilder(raw.Length + 16);
        var inString = false;
        var escaped = false;
        foreach (var ch in raw)
        {
            if (inString)
            {
                if (escaped)
                {
                    sb.Append(ch);
                    escaped = false;
                }
                else if (ch == '\\')
                {
                    sb.Append(ch);
                    escaped = true;
                }
                else if (ch == '"')
                {
                    sb.Append(ch);
                    inString = false;
                }
                else if (ch == '\n')
                {
                    sb.Append("\\n");
                }
                else if (ch == '\r')
                {
                    sb.Append("\\r");
                }
                else if (ch == '\t')
                {
                    sb.Append("\\t");
                }
                else if (ch < 0x20)
                {
                    sb.Append(' ');
                }
                else
                {
                    sb.Append(ch);
                }
            }
            else
            {
                if (ch == '"') inString = true;
                sb.Append(ch);
            }
        }
        return sb.ToString();
    }

    private static bool TryReadJsonFloat(JsonElement el, out float value)
    {
        value = 0f;
        switch (el.ValueKind)
        {
            case JsonValueKind.Number:
                if (el.TryGetSingle(out var f) && float.IsFinite(f)) { value = f; return true; }
                return false;
            case JsonValueKind.String:
                var s = el.GetString()?.Trim();
                if (string.IsNullOrEmpty(s)) return false;
                if (float.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out var parsed) && float.IsFinite(parsed))
                {
                    value = parsed;
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    private static bool ReadJsonBool(JsonElement el, bool defaultValue) => el.ValueKind switch
    {
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        JsonValueKind.Number => el.TryGetDouble(out var d) ? Math.Abs(d) > 0.0001 : defaultValue,
        JsonValueKind.String => el.GetString()?.Trim().ToLowerInvariant() switch
        {
            "true" or "1" or "yes" => true,
            "false" or "0" or "no" => false,
            _ => defaultValue,
        },
        _ => defaultValue,
    };

    private static (float Start, float End) ParseAlphaPair(JsonElement el)
    {
        if (el.ValueKind == JsonValueKind.Number && el.TryGetSingle(out var single) && float.IsFinite(single))
        {
            var c = Math.Clamp(single, 0f, 1f);
            return (c, c);
        }
        if (el.ValueKind == JsonValueKind.String)
        {
            var raw = el.GetString()?.Trim() ?? "";
            var dash = raw.IndexOf('-', raw.StartsWith('-') ? 1 : 0);
            if (dash > 0)
            {
                var ok1 = float.TryParse(raw.AsSpan(0, dash).Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var a1);
                var ok2 = float.TryParse(raw.AsSpan(dash + 1).Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var a2);
                if (ok1 && ok2 && float.IsFinite(a1) && float.IsFinite(a2))
                    return (Math.Clamp(a1, 0f, 1f), Math.Clamp(a2, 0f, 1f));
            }
            if (float.TryParse(raw, NumberStyles.Float, CultureInfo.InvariantCulture, out var a) && float.IsFinite(a))
            {
                var c = Math.Clamp(a, 0f, 1f);
                return (c, c);
            }
        }
        return (1f, 1f);
    }

    private static string CleanAdvancedText(string raw)
    {
        if (string.IsNullOrEmpty(raw)) return "";
        var normalized = raw.Replace("\r\n", "\n").Replace('\r', '\n').Replace("/n", "\n");
        var sb = new StringBuilder(Math.Min(normalized.Length, 2048));
        var runes = 0;
        var lines = 1;
        foreach (var rune in normalized.EnumerateRunes())
        {
            if (runes >= 2048) break;
            if (rune.Value == '\n')
            {
                if (lines >= 64) break;
                sb.Append('\n');
                lines++;
            }
            else if (rune.Value is '\u2028' or '\u2029' || Rune.IsControl(rune))
            {
                sb.Append(' ');
            }
            else
            {
                sb.Append(rune);
            }
            runes++;
        }
        return sb.ToString().TrimEnd();
    }

    internal static string CleanFontFamily(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return "";
        foreach (var part in raw.Split(',', StringSplitOptions.RemoveEmptyEntries))
        {
            var sb = new StringBuilder(Math.Min(part.Length, 64));
            foreach (var ch in part.Trim())
            {
                if (sb.Length >= 64) break;
                if (char.IsControl(ch) || ch is '\\' or '{' or '}' or ',' or ';' or '"' or '\'') continue;
                sb.Append(ch);
            }
            var candidate = sb.ToString().Trim();
            if (candidate.Length > 0) return candidate;
        }
        return "";
    }

    internal static List<AdvancedDanmakuPoint>? ParseSvgPolyline(string? path)
    {
        if (string.IsNullOrWhiteSpace(path)) return null;
        var points = new List<AdvancedDanmakuPoint>();
        var idx = 0;
        var len = path.Length;
        var cmd = '\0';
        var curX = 0f;
        var curY = 0f;

        void SkipSep()
        {
            while (idx < len && (char.IsWhiteSpace(path[idx]) || path[idx] == ',')) idx++;
        }

        bool TryNextFloat(out float val)
        {
            SkipSep();
            val = 0f;
            var start = idx;
            if (idx < len && path[idx] is '+' or '-') idx++;
            var hasDigit = false;
            while (idx < len && char.IsAsciiDigit(path[idx])) { idx++; hasDigit = true; }
            if (idx < len && path[idx] == '.')
            {
                idx++;
                while (idx < len && char.IsAsciiDigit(path[idx])) { idx++; hasDigit = true; }
            }
            if (hasDigit && idx < len && path[idx] is 'e' or 'E')
            {
                var expStart = idx++;
                if (idx < len && path[idx] is '+' or '-') idx++;
                var expDigits = false;
                while (idx < len && char.IsAsciiDigit(path[idx])) { idx++; expDigits = true; }
                if (!expDigits) idx = expStart;
            }
            if (!hasDigit) { idx = start; return false; }
            return float.TryParse(path.AsSpan(start, idx - start), NumberStyles.Float, CultureInfo.InvariantCulture, out val) && float.IsFinite(val);
        }

        while (idx < len && points.Count < 64)
        {
            SkipSep();
            if (idx >= len) break;
            if (char.IsAsciiLetter(path[idx]))
            {
                cmd = path[idx++];
            }
            else if (cmd == '\0')
            {
                break;
            }

            switch (cmd)
            {
                case 'M' or 'L':
                    if (!TryNextFloat(out var x) || !TryNextFloat(out var y)) { idx = len; break; }
                    curX = x; curY = y;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    if (cmd == 'M') cmd = 'L';
                    break;
                case 'm' or 'l':
                    if (!TryNextFloat(out var dx) || !TryNextFloat(out var dy)) { idx = len; break; }
                    curX += dx; curY += dy;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    if (cmd == 'm') cmd = 'l';
                    break;
                case 'H':
                    if (!TryNextFloat(out var hx)) { idx = len; break; }
                    curX = hx;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    break;
                case 'h':
                    if (!TryNextFloat(out var hdx)) { idx = len; break; }
                    curX += hdx;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    break;
                case 'V':
                    if (!TryNextFloat(out var vy)) { idx = len; break; }
                    curY = vy;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    break;
                case 'v':
                    if (!TryNextFloat(out var vdy)) { idx = len; break; }
                    curY += vdy;
                    points.Add(new AdvancedDanmakuPoint(curX, curY));
                    break;
                case 'Q' or 'q':
                    if (!TryNextFloat(out var qx1) || !TryNextFloat(out var qy1) ||
                        !TryNextFloat(out var qx2) || !TryNextFloat(out var qy2)) { idx = len; break; }
                    if (cmd == 'q') { qx1 += curX; qy1 += curY; qx2 += curX; qy2 += curY; }
                    for (var s = 1; s <= 4 && points.Count < 64; s++)
                    {
                        var t = s / 4f;
                        var u = 1f - t;
                        var px = u * u * curX + 2f * u * t * qx1 + t * t * qx2;
                        var py = u * u * curY + 2f * u * t * qy1 + t * t * qy2;
                        points.Add(new AdvancedDanmakuPoint(px, py));
                    }
                    curX = qx2; curY = qy2;
                    break;
                case 'C' or 'c':
                    if (!TryNextFloat(out var cx1) || !TryNextFloat(out var cy1) ||
                        !TryNextFloat(out var cx2) || !TryNextFloat(out var cy2) ||
                        !TryNextFloat(out var cx3) || !TryNextFloat(out var cy3)) { idx = len; break; }
                    if (cmd == 'c') { cx1 += curX; cy1 += curY; cx2 += curX; cy2 += curY; cx3 += curX; cy3 += curY; }
                    for (var s = 1; s <= 6 && points.Count < 64; s++)
                    {
                        var t = s / 6f;
                        var u = 1f - t;
                        var px = u * u * u * curX + 3f * u * u * t * cx1 + 3f * u * t * t * cx2 + t * t * t * cx3;
                        var py = u * u * u * curY + 3f * u * u * t * cy1 + 3f * u * t * t * cy2 + t * t * t * cy3;
                        points.Add(new AdvancedDanmakuPoint(px, py));
                    }
                    curX = cx3; curY = cy3;
                    break;
                case 'Z' or 'z':
                    if (points.Count > 0 && points.Count < 64)
                    {
                        curX = points[0].X; curY = points[0].Y;
                        points.Add(points[0]);
                    }
                    cmd = '\0';
                    break;
                default:
                    idx = len;
                    break;
            }
        }
        return points.Count >= 2 ? points : null;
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
        const int maxAdvancedPlaced = 4000;
        const int maxBasPlaced = 25_000;
        var advancedPlacedCount = 0;
        var basPlacedCount = 0;

        var placed = new List<PlacedDanmaku>(Math.Min(filtered.Count, 8192));

        foreach (var comment in filtered)
        {
            if (comment.Motion is DanmakuMotion.BasPath or DanmakuMotion.BasText)
            {
                if (!style.IncludeAdvancedDanmaku || basPlacedCount >= maxBasPlaced) continue;
                if (comment.Motion == DanmakuMotion.BasPath && comment.BasPath is { Keyframes.Count: > 0 } basPath)
                {
                    basPlacedCount++;
                    var startMs = basPath.Keyframes[0].StartMs;
                    var endMs = basPath.Keyframes[^1].EndMs;
                    placed.Add(new PlacedDanmaku(
                        StartMs: startMs,
                        EndMs: endMs,
                        StartX: 0f,
                        EndX: 0f,
                        TopY: 0f,
                        FontPx: baseFontPx,
                        WidthPx: width,
                        RgbColor: basPath.FillColorRgb,
                        Opacity: style.Opacity,
                        OutlinePx: 0f,
                        Bold: false,
                        IsFixed: true,
                        Text: "",
                        IsAdvanced: true,
                        HasOutline: basPath.BorderWidth > 0f,
                        BasPath: basPath,
                        VideoWidth: width,
                        VideoHeight: height));
                }
                else if (comment.Motion == DanmakuMotion.BasText && comment.BasText is { Keyframes.Count: > 0 } basText)
                {
                    basPlacedCount++;
                    var startMs = basText.Keyframes[0].StartMs;
                    var endMs = basText.Keyframes[^1].EndMs;
                    var fsPx = basText.FontSizePercent
                        ? Math.Clamp(basText.FontSizeValue * width, 8f, 240f)
                        : Math.Clamp(basText.FontSizeValue * (shortEdge / 568f) * style.FontScale, 8f, 240f);
                    var textW = EstimateMultilineWidthPx(comment.Text, fsPx);
                    var basOutline = basText.TextShadow ? Math.Clamp(style.OutlineWidth * (fsPx / 32f), 0.8f, 6.0f) : 0f;
                    placed.Add(new PlacedDanmaku(
                        StartMs: startMs,
                        EndMs: endMs,
                        StartX: 0f,
                        EndX: 0f,
                        TopY: 0f,
                        FontPx: fsPx,
                        WidthPx: textW,
                        RgbColor: comment.RgbColor,
                        Opacity: style.Opacity,
                        OutlinePx: basOutline,
                        Bold: basText.Bold,
                        IsFixed: true,
                        Text: comment.Text,
                        IsAdvanced: true,
                        HasOutline: basText.TextShadow,
                        FontFamily: string.IsNullOrWhiteSpace(basText.FontFamily) ? null : basText.FontFamily,
                        BasText: basText,
                        VideoWidth: width,
                        VideoHeight: height));
                }
                continue;
            }

            if (comment.Motion == DanmakuMotion.Advanced)
            {
                if (!style.IncludeAdvancedDanmaku || comment.Advanced is not { } spec || advancedPlacedCount >= maxAdvancedPlaced)
                    continue;
                advancedPlacedCount++;
                var (stageW, stageH) = ResolveMode7Stage(spec);
                var scaleX = spec.NormalizedCoords ? (float)width : width / stageW;
                var scaleY = spec.NormalizedCoords ? (float)height : height / stageH;
                var sx = spec.StartX * scaleX;
                var sy = spec.StartY * scaleY;
                var ex = spec.EndX * scaleX;
                var ey = spec.EndY * scaleY;
                List<AdvancedDanmakuPoint>? mappedPath = null;
                if (spec.PathPoints is { Count: >= 2 } rawPath)
                {
                    mappedPath = new List<AdvancedDanmakuPoint>(rawPath.Count);
                    foreach (var pt in rawPath)
                        mappedPath.Add(new AdvancedDanmakuPoint(pt.X * scaleX, pt.Y * scaleY));
                    sx = mappedPath[0].X;
                    sy = mappedPath[0].Y;
                    ex = mappedPath[^1].X;
                    ey = mappedPath[^1].Y;
                }
                var advFontPx = Math.Clamp(comment.FontSize * (shortEdge / 568f) * style.FontScale, 8f, 240f);
                var advWidthPx = EstimateMultilineWidthPx(comment.Text, advFontPx);
                var advStartAlpha = Math.Clamp(spec.StartAlpha * style.Opacity, 0f, 1f);
                var advEndAlpha = Math.Clamp(spec.EndAlpha * style.Opacity, 0f, 1f);
                var advOutline = spec.HasOutline ? Math.Clamp(style.OutlineWidth * (advFontPx / 32f), 0.8f, 6.0f) : 0f;
                var advEndMs = comment.TimeMs + Math.Clamp(spec.DurationMs, 100, 60_000);
                placed.Add(new PlacedDanmaku(
                    StartMs: comment.TimeMs,
                    EndMs: advEndMs,
                    StartX: sx,
                    EndX: ex,
                    TopY: sy,
                    FontPx: advFontPx,
                    WidthPx: advWidthPx,
                    RgbColor: comment.RgbColor,
                    Opacity: advStartAlpha,
                    OutlinePx: advOutline,
                    Bold: style.Bold,
                    IsFixed: true,
                    Text: comment.Text,
                    IsHighLike: false,
                    IsVipGradual: comment.IsVipGradual,
                    IsAdvanced: true,
                    EndY: ey,
                    EndOpacity: advEndAlpha,
                    RotateZDeg: spec.RotateZDeg,
                    RotateYDeg: spec.RotateYDeg,
                    MoveDelayMs: spec.MoveDelayMs,
                    MoveDurationMs: spec.MoveDurationMs,
                    LinearSpeedup: spec.LinearSpeedup,
                    HasOutline: spec.HasOutline,
                    FontFamily: string.IsNullOrWhiteSpace(spec.FontFamily) ? null : spec.FontFamily,
                    PathPoints: mappedPath));
                continue;
            }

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
            if (item.BasPath != null)
            {
                // Full BAS vector animations (e.g. Bad Apple 6000+ Bezier frames) are rendered natively on GPU.
                continue;
            }
            if (item.BasText != null)
            {
                AppendBasTextAssDialogues(sb, item);
                continue;
            }
            if (item.IsAdvanced)
            {
                AppendAdvancedAssDialogues(sb, item, style);
                continue;
            }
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

    private static void AppendAdvancedAssDialogues(StringBuilder sb, PlacedDanmaku item, DanmakuStyleSettings style)
    {
        var effectiveRgb = item.IsVipGradual ? VipPinkStartRgb : item.RgbColor;
        var bgr = ((effectiveRgb & 0xFF) << 16) | (effectiveRgb & 0xFF00) | ((effectiveRgb >> 16) & 0xFF);
        var fs = (int)Math.Round(item.FontPx);
        var safe = EscapeAssText(item.Text).Replace("\n", "\\N");
        var extraTags = new StringBuilder();
        if (!string.IsNullOrWhiteSpace(item.FontFamily))
            extraTags.Append("\\fn").Append(item.FontFamily);
        if (!item.HasOutline)
            extraTags.Append("\\bord0\\shad0");
        if (MathF.Abs(item.RotateZDeg) > 0.01f)
            extraTags.Append(CultureInfo.InvariantCulture, $"\\frz{-item.RotateZDeg:0.##}");
        if (MathF.Abs(item.RotateYDeg) > 0.01f)
            extraTags.Append(CultureInfo.InvariantCulture, $"\\fry{-item.RotateYDeg:0.##}");

        static int ToAssAlpha(float opacity) => Math.Clamp((int)Math.Round((1f - Math.Clamp(opacity, 0f, 1f)) * 255f), 0, 255);

        void EmitLine(int segStartMs, int segEndMs, string motionTag, float opStart, float opEnd)
        {
            if (segEndMs <= segStartMs) return;
            var a1 = ToAssAlpha(opStart);
            var a2 = ToAssAlpha(opEnd);
            var alphaTag = a1 != a2
                ? FormattableString.Invariant($"\\alpha&H{a1:X2}&\\t(0,{segEndMs - segStartMs},\\alpha&H{a2:X2}&)")
                : FormattableString.Invariant($"\\alpha&H{a1:X2}&");
            sb.Append(CultureInfo.InvariantCulture,
                $"Dialogue: 2,{FormatAssTimestamp(segStartMs)},{FormatAssTimestamp(segEndMs)},Danmaku,,0,0,0,,{{\\an7{motionTag}\\fs{fs}\\c&H{bgr:X6}&{extraTags}{alphaTag}}}{safe}\n");
        }

        if (item.PathPoints is { Count: >= 2 } pts)
        {
            var moveStart = Math.Min(item.EndMs, item.StartMs + Math.Max(0, item.MoveDelayMs));
            var moveDur = item.MoveDurationMs > 0 ? item.MoveDurationMs : Math.Max(1, item.EndMs - moveStart);
            var moveEnd = Math.Min(item.EndMs, moveStart + moveDur);
            if (moveStart > item.StartMs)
            {
                EmitLine(item.StartMs, moveStart,
                    FormattableString.Invariant($"\\pos({(int)Math.Round(pts[0].X)},{(int)Math.Round(pts[0].Y)})"),
                    item.CurrentOpacity(item.StartMs), item.CurrentOpacity(moveStart));
            }
            var totalLen = 0f;
            var segLens = new float[pts.Count - 1];
            for (var i = 0; i < segLens.Length; i++)
            {
                var dx = pts[i + 1].X - pts[i].X;
                var dy = pts[i + 1].Y - pts[i].Y;
                segLens[i] = MathF.Sqrt(dx * dx + dy * dy);
                totalLen += segLens[i];
            }
            var curMs = moveStart;
            var spanMs = Math.Max(1, moveEnd - moveStart);
            for (var i = 0; i < segLens.Length; i++)
            {
                var nextMs = i == segLens.Length - 1
                    ? moveEnd
                    : moveStart + (int)Math.Round(spanMs * (segLens.Take(i + 1).Sum() / Math.Max(0.001f, totalLen)));
                var x1 = (int)Math.Round(pts[i].X);
                var y1 = (int)Math.Round(pts[i].Y);
                var x2 = (int)Math.Round(pts[i + 1].X);
                var y2 = (int)Math.Round(pts[i + 1].Y);
                EmitLine(curMs, nextMs, FormattableString.Invariant($"\\move({x1},{y1},{x2},{y2})"),
                    item.CurrentOpacity(curMs), item.CurrentOpacity(nextMs));
                curMs = nextMs;
            }
            if (item.EndMs > moveEnd)
            {
                EmitLine(moveEnd, item.EndMs,
                    FormattableString.Invariant($"\\pos({(int)Math.Round(pts[^1].X)},{(int)Math.Round(pts[^1].Y)})"),
                    item.CurrentOpacity(moveEnd), item.CurrentOpacity(item.EndMs));
            }
            return;
        }

        var sx = (int)Math.Round(item.StartX);
        var sy = (int)Math.Round(item.TopY);
        var ex = (int)Math.Round(item.EndX);
        var ey = (int)Math.Round(item.EndY ?? item.TopY);
        var motion = sx == ex && sy == ey
            ? FormattableString.Invariant($"\\pos({sx},{sy})")
            : item.MoveDelayMs > 0 || (item.MoveDurationMs > 0 && item.MoveDelayMs + item.MoveDurationMs < item.EndMs - item.StartMs)
                ? FormattableString.Invariant($"\\move({sx},{sy},{ex},{ey},{item.MoveDelayMs},{Math.Min(item.EndMs - item.StartMs, item.MoveDelayMs + (item.MoveDurationMs > 0 ? item.MoveDurationMs : item.EndMs - item.StartMs))})")
                : FormattableString.Invariant($"\\move({sx},{sy},{ex},{ey})");
        EmitLine(item.StartMs, item.EndMs, motion, item.Opacity, item.EndOpacity >= 0f ? item.EndOpacity : item.Opacity);
    }

    private static (float Width, float Height) ResolveMode7Stage(AdvancedDanmakuSpec spec)
    {
        var maxX = 0f;
        var maxY = 0f;
        void Consider(float x, float y)
        {
            var ax = MathF.Abs(x);
            var ay = MathF.Abs(y);
            // Ignore extreme intentional fly-off coordinates (e.g. 9999) when inferring stage size
            if (ax < 2500f && ax > maxX) maxX = ax;
            if (ay < 2500f && ay > maxY) maxY = ay;
        }
        Consider(spec.StartX, spec.StartY);
        Consider(spec.EndX, spec.EndY);
        if (spec.PathPoints != null)
        {
            foreach (var p in spec.PathPoints) Consider(p.X, p.Y);
        }
        if (maxX <= 682f && maxY <= 440f) return (672f, 438f);
        if (maxX <= 1380f && maxY <= 860f) return (1280f, 720f);
        return (1920f, 1080f);
    }

    private static void AppendBasTextAssDialogues(StringBuilder sb, PlacedDanmaku item)
    {
        var bt = item.BasText;
        if (bt == null || bt.Keyframes.Count == 0) return;
        var bgr = ((item.RgbColor & 0xFF) << 16) | (item.RgbColor & 0xFF00) | ((item.RgbColor >> 16) & 0xFF);
        var fs = (int)Math.Round(item.FontPx);
        var safe = EscapeAssText(item.Text).Replace("\n", "\\N");
        var extra = new StringBuilder();
        if (!string.IsNullOrWhiteSpace(item.FontFamily)) extra.Append("\\fn").Append(item.FontFamily);
        if (!item.HasOutline) extra.Append("\\bord0\\shad0");
        var w = item.VideoWidth > 0 ? item.VideoWidth : 1280f;
        var h = item.VideoHeight > 0 ? item.VideoHeight : 720f;
        foreach (var kf in bt.Keyframes)
        {
            if (kf.EndMs <= kf.StartMs) continue;
            var x1 = (int)Math.Round(kf.XPercent ? kf.FromX * w : kf.FromX * (w / 1280f));
            var y1 = (int)Math.Round(kf.YPercent ? kf.FromY * h : kf.FromY * (h / 720f));
            var x2 = (int)Math.Round(kf.XPercent ? kf.ToX * w : kf.ToX * (w / 1280f));
            var y2 = (int)Math.Round(kf.YPercent ? kf.ToY * h : kf.ToY * (h / 720f));
            var a1 = Math.Clamp((int)Math.Round((1f - Math.Clamp(kf.FromAlpha * item.Opacity, 0f, 1f)) * 255f), 0, 255);
            var a2 = Math.Clamp((int)Math.Round((1f - Math.Clamp(kf.ToAlpha * item.Opacity, 0f, 1f)) * 255f), 0, 255);
            var motion = x1 == x2 && y1 == y2
                ? FormattableString.Invariant($"\\pos({x1},{y1})")
                : FormattableString.Invariant($"\\move({x1},{y1},{x2},{y2})");
            var alphaTag = a1 != a2
                ? FormattableString.Invariant($"\\alpha&H{a1:X2}&\\t(0,{kf.EndMs - kf.StartMs},\\alpha&H{a2:X2}&)")
                : FormattableString.Invariant($"\\alpha&H{a1:X2}&");
            var rotTag = MathF.Abs(kf.FromRotateZ) > 0.01f
                ? FormattableString.Invariant($"\\frz{-kf.FromRotateZ:0.##}")
                : "";
            sb.Append(CultureInfo.InvariantCulture,
                $"Dialogue: 2,{FormatAssTimestamp(kf.StartMs)},{FormatAssTimestamp(kf.EndMs)},Danmaku,,0,0,0,,{{\\an7{motion}\\fs{fs}\\c&H{bgr:X6}&{extra}{rotTag}{alphaTag}}}{safe}\n");
        }
    }

    public static float EstimateMultilineWidthPx(string text, float fontPx)
    {
        if (string.IsNullOrEmpty(text)) return 0f;
        var maxW = 0f;
        foreach (var line in text.Split('\n'))
            maxW = Math.Max(maxW, EstimateTextWidthPx(line, fontPx));
        return maxW;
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
            .Where(c => c.TimeMs >= 0 && (
                c.Motion == DanmakuMotion.Advanced
                    ? style.IncludeAdvancedDanmaku && c.Advanced != null && c.Text.Length > 0
                    : c.Motion == DanmakuMotion.BasPath
                        ? style.IncludeAdvancedDanmaku && c.BasPath != null
                        : c.Motion == DanmakuMotion.BasText
                            ? style.IncludeAdvancedDanmaku && c.BasText != null && c.Text.Length > 0
                            : c.Text.Length > 0 && (c.Id == -1L || (style.IncludeRegularDanmaku && (style.MinWeight <= 0 || c.Weight >= style.MinWeight)))))
            .OrderBy(c => c.TimeMs)
            .ThenBy(c => c.Id)
            .ToList();

        if (!style.MergeDuplicates || sorted.Count <= 1) return sorted;

        var merged = new List<DanmakuComment>(sorted.Count);
        var recentByKey = new Dictionary<(DanmakuMotion, string), (int Index, int LastTimeMs, int Count)>();

        foreach (var comment in sorted)
        {
            if (comment.Motion is DanmakuMotion.Advanced or DanmakuMotion.BasPath or DanmakuMotion.BasText)
            {
                merged.Add(comment);
                continue;
            }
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

    public const long SampleAdvancedPreviewId = -2L;

    public static IReadOnlyList<DanmakuComment> WithSampleAdvancedPreview(
        IReadOnlyList<DanmakuComment> comments,
        DanmakuStyleSettings? styleSettings = null)
    {
        var style = (styleSettings ?? DanmakuStyleSettings.Default).Normalize();
        if (!style.IncludeAdvancedDanmaku) return comments;
        var adv = new DanmakuComment(
            Id: SampleAdvancedPreviewId,
            TimeMs: 400,
            Motion: DanmakuMotion.Advanced,
            FontSize: 28,
            RgbColor: 0x7CE8FF,
            Text: "✦ 高级定位弹幕 ✦",
            Weight: 10,
            Advanced: new AdvancedDanmakuSpec(
                StartX: 0.56f,
                StartY: 0.58f,
                EndX: 0.62f,
                EndY: 0.50f,
                NormalizedCoords: true,
                StartAlpha: 0.96f,
                EndAlpha: 0.68f,
                DurationMs: 5000,
                RotateZDeg: -8f,
                RotateYDeg: 0f,
                MoveDurationMs: 4000,
                MoveDelayMs: 0,
                HasOutline: true));
        var merged = new List<DanmakuComment>(comments.Count + 1);
        merged.AddRange(comments);
        merged.Add(adv);
        return merged;
    }
}

public enum DanmakuBurnProfile { None, BvidIntroOnly, RegularOnly, AdvancedOnly, RegularAndAdvanced }

public static class DanmakuBurnBitrate
{
    public static DanmakuBurnProfile DetectProfile(IReadOnlyList<PlacedDanmaku> placed)
    {
        if (placed.Count == 0) return DanmakuBurnProfile.None;
        var hasRegular = false;
        var hasAdvanced = false;
        foreach (var item in placed)
        {
            if (item.IsAdvanced || item.IsBas)
            {
                hasAdvanced = true;
            }
            else if (!(item.StartMs == 0 && item.IsFixed && item.Text.StartsWith("原视频：", StringComparison.Ordinal)))
            {
                hasRegular = true;
            }
            if (hasRegular && hasAdvanced) return DanmakuBurnProfile.RegularAndAdvanced;
        }
        return (hasRegular, hasAdvanced) switch
        {
            (true, true) => DanmakuBurnProfile.RegularAndAdvanced,
            (true, false) => DanmakuBurnProfile.RegularOnly,
            (false, true) => DanmakuBurnProfile.AdvancedOnly,
            _ => DanmakuBurnProfile.BvidIntroOnly,
        };
    }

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
        string? sourceCodec = null,
        DanmakuBurnProfile profile = DanmakuBurnProfile.RegularOnly)
    {
        var safeW = Math.Max(16u, width);
        var safeH = Math.Max(16u, height);
        var safeFps = Math.Clamp(fps, 15.0, 120.0);
        // Sublinear FPS scaling: 60fps needs ~1.41x of 30fps, not 2.0x.
        var fpsScale = Math.Sqrt(safeFps / 30.0);
        var refBps = (long)Math.Round(safeW * (double)safeH * 30.0 * fpsScale * 0.055);
        var (minRatio, minLow, minHigh, maxRatio, maxHigh, fallbackScale) = profile switch
        {
            DanmakuBurnProfile.BvidIntroOnly => (0.16, 250_000L, 1_600_000L, 2.00, 20_000_000L, 0.85),
            DanmakuBurnProfile.AdvancedOnly => (0.28, 400_000L, 2_800_000L, 2.15, 22_000_000L, 0.96),
            DanmakuBurnProfile.RegularAndAdvanced => (0.40, 600_000L, 4_000_000L, 2.35, 24_000_000L, 1.06),
            _ => (0.35, 500_000L, 3_500_000L, 2.20, 22_000_000L, 1.00),
        };
        var minBps = Math.Clamp((long)Math.Round(refBps * minRatio), minLow, minHigh);
        var maxBps = Math.Clamp((long)Math.Round(refBps * maxRatio), 3_000_000L, maxHigh);
        if (sourceVideoBitrateBps <= 0)
            return (uint)Math.Clamp((long)Math.Round(refBps * fallbackScale), minBps, maxBps);

        var codec = (sourceCodec ?? "").ToLowerInvariant();
        var codecFactor = codec.Contains("hevc") || codec.Contains("h265")
            ? profile switch
            {
                DanmakuBurnProfile.BvidIntroOnly => 1.12,
                DanmakuBurnProfile.AdvancedOnly => 1.16,
                DanmakuBurnProfile.RegularAndAdvanced => 1.24,
                _ => 1.18,
            }
            : codec.Contains("av01") || codec.Contains("av1") || codec.Contains("vp9")
                ? profile switch
                {
                    DanmakuBurnProfile.BvidIntroOnly => 1.16,
                    DanmakuBurnProfile.AdvancedOnly => 1.20,
                    DanmakuBurnProfile.RegularAndAdvanced => 1.28,
                    _ => 1.22,
                }
                : profile switch
                {
                    DanmakuBurnProfile.BvidIntroOnly => 1.00,
                    DanmakuBurnProfile.AdvancedOnly => 1.03,
                    DanmakuBurnProfile.RegularAndAdvanced => 1.10,
                    _ => 1.05,
                };
        var target = (long)Math.Round(sourceVideoBitrateBps * codecFactor);
        return (uint)Math.Clamp(target, minBps, maxBps);
    }
}
