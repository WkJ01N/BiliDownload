using System.Globalization;
using System.Text;

namespace BiliDownload.Core;

public readonly record struct BasKeyframe(
    int StartMs,
    int EndMs,
    float FromAlpha,
    float ToAlpha,
    float FromX,
    float ToX,
    bool XPercent,
    float FromY,
    float ToY,
    bool YPercent,
    float FromScale,
    float ToScale,
    float FromRotateZ,
    float ToRotateZ,
    float FromRotateY,
    float ToRotateY);

public sealed record BasPathSpec(
    string SvgPathData,
    float ViewBoxX,
    float ViewBoxY,
    float ViewBoxWidth,
    float ViewBoxHeight,
    float WidthValue,
    bool WidthPercent,
    float HeightValue,
    bool HeightPercent,
    int FillColorRgb,
    float FillAlpha,
    int BorderColorRgb,
    float BorderWidth,
    float BorderAlpha,
    int ZIndex,
    IReadOnlyList<BasKeyframe> Keyframes);

public sealed record BasTextSpec(
    float FontSizeValue,
    bool FontSizePercent,
    string FontFamily,
    bool Bold,
    bool TextShadow,
    float AnchorX,
    float AnchorY,
    int ZIndex,
    IReadOnlyList<BasKeyframe> Keyframes);

public readonly record struct SvgPathSegment(
    byte Command, // 0=Move, 1=Line, 2=Cubic, 3=Quad, 4=Close
    float X1,
    float Y1,
    float X2,
    float Y2,
    float X3,
    float Y3);

public static class SvgPathParser
{
    public const byte CmdMove = 0;
    public const byte CmdLine = 1;
    public const byte CmdCubic = 2;
    public const byte CmdQuad = 3;
    public const byte CmdClose = 4;

    public static List<SvgPathSegment> Parse(string? d, int maxSegments = 40_000)
    {
        var result = new List<SvgPathSegment>();
        if (string.IsNullOrWhiteSpace(d)) return result;

        var idx = 0;
        var len = d.Length;
        var cmd = '\0';
        var curX = 0f;
        var curY = 0f;
        var startX = 0f;
        var startY = 0f;
        var lastCtrlX = 0f;
        var lastCtrlY = 0f;
        var lastCmd = '\0';

        void SkipSep()
        {
            while (idx < len && (char.IsWhiteSpace(d[idx]) || d[idx] == ',')) idx++;
        }

        bool HasNumber()
        {
            SkipSep();
            if (idx >= len) return false;
            var c = d[idx];
            return c is (>= '0' and <= '9') or '+' or '-' or '.';
        }

        bool TryNextFloat(out float value)
        {
            SkipSep();
            value = 0f;
            if (idx >= len) return false;
            var start = idx;
            if (d[idx] is '+' or '-') idx++;
            var hasDigit = false;
            while (idx < len && char.IsAsciiDigit(d[idx])) { idx++; hasDigit = true; }
            if (idx < len && d[idx] == '.')
            {
                idx++;
                while (idx < len && char.IsAsciiDigit(d[idx])) { idx++; hasDigit = true; }
            }
            if (hasDigit && idx < len && d[idx] is 'e' or 'E')
            {
                var expStart = idx++;
                if (idx < len && d[idx] is '+' or '-') idx++;
                var expDigits = false;
                while (idx < len && char.IsAsciiDigit(d[idx])) { idx++; expDigits = true; }
                if (!expDigits) idx = expStart;
            }
            if (!hasDigit) { idx = start; return false; }
            return float.TryParse(d.AsSpan(start, idx - start), NumberStyles.Float, CultureInfo.InvariantCulture, out value)
                && float.IsFinite(value);
        }

        while (idx < len && result.Count < maxSegments)
        {
            SkipSep();
            if (idx >= len) break;
            if (char.IsAsciiLetter(d[idx]))
            {
                cmd = d[idx++];
            }
            else if (cmd == '\0' || !HasNumber())
            {
                break;
            }

            switch (cmd)
            {
                case 'M' or 'm':
                {
                    if (!TryNextFloat(out var x) || !TryNextFloat(out var y)) { idx = len; break; }
                    if (cmd == 'm') { x += curX; y += curY; }
                    curX = x; curY = y; startX = x; startY = y;
                    lastCtrlX = curX; lastCtrlY = curY;
                    result.Add(new SvgPathSegment(CmdMove, curX, curY, 0, 0, 0, 0));
                    lastCmd = cmd;
                    // Subsequent coordinate pairs after M/m are implicit L/l per SVG spec
                    cmd = cmd == 'M' ? 'L' : 'l';
                    break;
                }
                case 'L' or 'l':
                {
                    if (!TryNextFloat(out var x) || !TryNextFloat(out var y)) { idx = len; break; }
                    if (cmd == 'l') { x += curX; y += curY; }
                    curX = x; curY = y;
                    lastCtrlX = curX; lastCtrlY = curY;
                    result.Add(new SvgPathSegment(CmdLine, curX, curY, 0, 0, 0, 0));
                    lastCmd = cmd;
                    break;
                }
                case 'H' or 'h':
                {
                    if (!TryNextFloat(out var x)) { idx = len; break; }
                    curX = cmd == 'h' ? curX + x : x;
                    lastCtrlX = curX; lastCtrlY = curY;
                    result.Add(new SvgPathSegment(CmdLine, curX, curY, 0, 0, 0, 0));
                    lastCmd = cmd;
                    break;
                }
                case 'V' or 'v':
                {
                    if (!TryNextFloat(out var y)) { idx = len; break; }
                    curY = cmd == 'v' ? curY + y : y;
                    lastCtrlX = curX; lastCtrlY = curY;
                    result.Add(new SvgPathSegment(CmdLine, curX, curY, 0, 0, 0, 0));
                    lastCmd = cmd;
                    break;
                }
                case 'C' or 'c':
                {
                    if (!TryNextFloat(out var x1) || !TryNextFloat(out var y1) ||
                        !TryNextFloat(out var x2) || !TryNextFloat(out var y2) ||
                        !TryNextFloat(out var x3) || !TryNextFloat(out var y3)) { idx = len; break; }
                    if (cmd == 'c')
                    {
                        x1 += curX; y1 += curY;
                        x2 += curX; y2 += curY;
                        x3 += curX; y3 += curY;
                    }
                    result.Add(new SvgPathSegment(CmdCubic, x1, y1, x2, y2, x3, y3));
                    lastCtrlX = x2; lastCtrlY = y2;
                    curX = x3; curY = y3;
                    lastCmd = cmd;
                    break;
                }
                case 'S' or 's':
                {
                    if (!TryNextFloat(out var x2) || !TryNextFloat(out var y2) ||
                        !TryNextFloat(out var x3) || !TryNextFloat(out var y3)) { idx = len; break; }
                    var x1 = lastCmd is 'C' or 'c' or 'S' or 's' ? 2f * curX - lastCtrlX : curX;
                    var y1 = lastCmd is 'C' or 'c' or 'S' or 's' ? 2f * curY - lastCtrlY : curY;
                    if (cmd == 's')
                    {
                        x2 += curX; y2 += curY;
                        x3 += curX; y3 += curY;
                    }
                    result.Add(new SvgPathSegment(CmdCubic, x1, y1, x2, y2, x3, y3));
                    lastCtrlX = x2; lastCtrlY = y2;
                    curX = x3; curY = y3;
                    lastCmd = cmd;
                    break;
                }
                case 'Q' or 'q':
                {
                    if (!TryNextFloat(out var x1) || !TryNextFloat(out var y1) ||
                        !TryNextFloat(out var x2) || !TryNextFloat(out var y2)) { idx = len; break; }
                    if (cmd == 'q')
                    {
                        x1 += curX; y1 += curY;
                        x2 += curX; y2 += curY;
                    }
                    result.Add(new SvgPathSegment(CmdQuad, x1, y1, x2, y2, 0, 0));
                    lastCtrlX = x1; lastCtrlY = y1;
                    curX = x2; curY = y2;
                    lastCmd = cmd;
                    break;
                }
                case 'T' or 't':
                {
                    if (!TryNextFloat(out var x2) || !TryNextFloat(out var y2)) { idx = len; break; }
                    var x1 = lastCmd is 'Q' or 'q' or 'T' or 't' ? 2f * curX - lastCtrlX : curX;
                    var y1 = lastCmd is 'Q' or 'q' or 'T' or 't' ? 2f * curY - lastCtrlY : curY;
                    if (cmd == 't') { x2 += curX; y2 += curY; }
                    result.Add(new SvgPathSegment(CmdQuad, x1, y1, x2, y2, 0, 0));
                    lastCtrlX = x1; lastCtrlY = y1;
                    curX = x2; curY = y2;
                    lastCmd = cmd;
                    break;
                }
                case 'Z' or 'z':
                {
                    result.Add(new SvgPathSegment(CmdClose, startX, startY, 0, 0, 0, 0));
                    curX = startX; curY = startY;
                    lastCtrlX = curX; lastCtrlY = curY;
                    lastCmd = cmd;
                    cmd = '\0';
                    break;
                }
                case 'A' or 'a':
                {
                    // Fallback arc approximation to line endpoint so remaining path commands stay in sync
                    if (!TryNextFloat(out _) || !TryNextFloat(out _) || !TryNextFloat(out _) ||
                        !TryNextFloat(out _) || !TryNextFloat(out _) ||
                        !TryNextFloat(out var ax) || !TryNextFloat(out var ay)) { idx = len; break; }
                    if (cmd == 'a') { ax += curX; ay += curY; }
                    curX = ax; curY = ay;
                    lastCtrlX = curX; lastCtrlY = curY;
                    result.Add(new SvgPathSegment(CmdLine, curX, curY, 0, 0, 0, 0));
                    lastCmd = cmd;
                    break;
                }
                default:
                    idx = len;
                    break;
            }
        }
        return result;
    }
}

/// <summary>
/// Parser for Bilibili Mode 9 BAS (Bilibili Animation Script) danmaku:
/// Supports def/let path &amp; text objects, SVG d + viewBox, and set / then set keyframe timelines.
/// </summary>
public static class BasDanmakuParser
{
    private sealed class BasObject
    {
        public string Name = "";
        public string Kind = ""; // "path" | "text"
        public Dictionary<string, string> Props = new(StringComparer.OrdinalIgnoreCase);
        public List<List<(Dictionary<string, string> Props, int DurationMs)>> Chains = [];
    }

    public static List<DanmakuComment> ParseScript(long elemId, int baseProgressMs, string script, int maxObjects = 4096)
    {
        var output = new List<DanmakuComment>();
        if (string.IsNullOrWhiteSpace(script) || baseProgressMs < 0) return output;

        var objects = new Dictionary<string, BasObject>(StringComparer.Ordinal);
        var order = new List<BasObject>();
        var idx = 0;
        var len = script.Length;

        void SkipWsAndComments()
        {
            while (idx < len)
            {
                var c = script[idx];
                if (char.IsWhiteSpace(c) || c == ';') { idx++; continue; }
                if (c == '/' && idx + 1 < len)
                {
                    if (script[idx + 1] == '/')
                    {
                        idx += 2;
                        while (idx < len && script[idx] != '\n') idx++;
                        continue;
                    }
                    if (script[idx + 1] == '*')
                    {
                        idx += 2;
                        while (idx + 1 < len && !(script[idx] == '*' && script[idx + 1] == '/')) idx++;
                        idx = Math.Min(len, idx + 2);
                        continue;
                    }
                }
                break;
            }
        }

        string ReadIdent()
        {
            SkipWsAndComments();
            var start = idx;
            while (idx < len && (char.IsLetterOrDigit(script[idx]) || script[idx] is '_' or '-')) idx++;
            return script[start..idx];
        }

        string? ReadQuotedString()
        {
            SkipWsAndComments();
            if (idx >= len || (script[idx] != '"' && script[idx] != '\'')) return null;
            var quote = script[idx++];
            var sb = new StringBuilder();
            while (idx < len)
            {
                var c = script[idx++];
                if (c == quote) return sb.ToString();
                if (c == '\\' && idx < len)
                {
                    var esc = script[idx++];
                    sb.Append(esc switch
                    {
                        'n' => '\n',
                        'r' => '\r',
                        't' => '\t',
                        '\\' => '\\',
                        '"' => '"',
                        '\'' => '\'',
                        _ => esc,
                    });
                }
                else
                {
                    sb.Append(c);
                }
            }
            return sb.ToString();
        }

        Dictionary<string, string>? ReadPropBlock()
        {
            SkipWsAndComments();
            if (idx >= len || script[idx] != '{') return null;
            idx++;
            var dict = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
            while (idx < len)
            {
                SkipWsAndComments();
                if (idx >= len) break;
                if (script[idx] == '}') { idx++; return dict; }
                if (script[idx] == ',') { idx++; continue; }
                var key = ReadIdent();
                if (key.Length == 0) { idx++; continue; }
                SkipWsAndComments();
                if (idx >= len || script[idx] != '=')
                {
                    // Skip nested block or unknown token safely
                    if (idx < len && script[idx] == '{') ReadPropBlock();
                    continue;
                }
                idx++; // '='
                SkipWsAndComments();
                if (idx >= len) break;
                string value;
                if (script[idx] is '"' or '\'')
                {
                    value = ReadQuotedString() ?? "";
                }
                else if (script[idx] == '{')
                {
                    ReadPropBlock();
                    value = "";
                }
                else
                {
                    var vStart = idx;
                    while (idx < len && script[idx] is not ('\r' or '\n' or '}' or ',' or ';'))
                    {
                        if (script[idx] == '/' && idx + 1 < len && script[idx + 1] is '/' or '*') break;
                        idx++;
                    }
                    value = script[vStart..idx].Trim();
                }
                dict[key] = value;
            }
            return dict;
        }

        int ReadOptionalDurationMs()
        {
            SkipWsAndComments();
            var save = idx;
            var start = idx;
            if (idx < len && script[idx] is '+' or '-') idx++;
            var hasDigit = false;
            while (idx < len && (char.IsAsciiDigit(script[idx]) || script[idx] == '.')) { idx++; hasDigit = true; }
            if (!hasDigit) { idx = save; return 0; }
            var numStr = script[start..idx];
            var unitStart = idx;
            while (idx < len && char.IsAsciiLetter(script[idx])) idx++;
            var unit = script[unitStart..idx].ToLowerInvariant();
            if (!double.TryParse(numStr, NumberStyles.Float, CultureInfo.InvariantCulture, out var val) || !double.IsFinite(val) || val < 0)
                return 0;
            var ms = unit switch
            {
                "ms" => (int)Math.Round(val),
                "s" or "" => (int)Math.Round(val * 1000.0),
                _ => (int)Math.Round(val * 1000.0),
            };
            // Optional easing keyword (e.g. "linear", "ease-in-out", "\"linear\"")
            SkipWsAndComments();
            if (idx < len && script[idx] is '"' or '\'')
            {
                ReadQuotedString();
            }
            else
            {
                var easeSave = idx;
                var maybeEase = ReadIdent();
                if (maybeEase is not ("linear" or "ease" or "ease-in" or "ease-out" or "ease-in-out"))
                    idx = easeSave;
            }
            return Math.Clamp(ms, 0, 600_000);
        }

        while (idx < len)
        {
            SkipWsAndComments();
            if (idx >= len) break;
            var kw = ReadIdent();
            if (kw.Length == 0) { idx++; continue; }

            if (kw is "let" or "def")
            {
                // Syntax: def/let <name> = <type> { ... }  OR  def <type> <name> { ... }
                var first = ReadIdent();
                SkipWsAndComments();
                string name;
                string kind;
                if (idx < len && script[idx] == '=')
                {
                    idx++;
                    name = first;
                    kind = ReadIdent();
                }
                else
                {
                    kind = first;
                    name = ReadIdent();
                }
                var props = ReadPropBlock();
                if (props != null && name.Length > 0 && kind.ToLowerInvariant() is "path" or "text")
                {
                    var obj = new BasObject { Name = name, Kind = kind.ToLowerInvariant(), Props = props };
                    objects[name] = obj;
                    if (order.Count < maxObjects) order.Add(obj);
                }
            }
            else if (kw == "set")
            {
                var target = ReadIdent();
                var props = ReadPropBlock();
                var durMs = ReadOptionalDurationMs();
                if (props == null || !objects.TryGetValue(target, out var obj)) continue;
                var chain = new List<(Dictionary<string, string>, int)> { (props, durMs) };

                // Consume chained `then set <target> { ... } <dur>` or `then { ... } <dur>`
                while (idx < len)
                {
                    SkipWsAndComments();
                    var save = idx;
                    if (ReadIdent() != "then") { idx = save; break; }
                    SkipWsAndComments();
                    var save2 = idx;
                    if (ReadIdent() == "set")
                    {
                        var nextTarget = ReadIdent();
                        var nextProps = ReadPropBlock();
                        var nextDur = ReadOptionalDurationMs();
                        if (nextProps != null && string.Equals(nextTarget, target, StringComparison.Ordinal))
                            chain.Add((nextProps, nextDur));
                    }
                    else
                    {
                        idx = save2;
                        var nextProps = ReadPropBlock();
                        var nextDur = ReadOptionalDurationMs();
                        if (nextProps != null) chain.Add((nextProps, nextDur));
                    }
                }
                obj.Chains.Add(chain);
            }
        }

        var objIndex = 0;
        foreach (var obj in order)
        {
            objIndex++;
            if (obj.Kind == "path")
            {
                if (!obj.Props.TryGetValue("d", out var d) || string.IsNullOrWhiteSpace(d)) continue;
                var (kf, visStart, visEnd) = BuildKeyframes(obj, baseProgressMs);
                if (kf.Count == 0 || visEnd <= visStart) continue;

                var (vbX, vbY, vbW, vbH) = ParseViewBox(obj.Props.GetValueOrDefault("viewBox"));
                var (wVal, wPct) = ParseLength(obj.Props.GetValueOrDefault("width"), 0f, false);
                var (hVal, hPct) = ParseLength(obj.Props.GetValueOrDefault("height"), 0f, false);
                var fillRgb = ParseColor(obj.Props.GetValueOrDefault("fillColor"), 0xFFFFFF);
                var fillAlpha = ParseFloat(obj.Props.GetValueOrDefault("fillAlpha"), 1f, 0f, 1f);
                var borderRgb = ParseColor(obj.Props.GetValueOrDefault("borderColor"), 0xFFFFFF);
                var borderW = ParseFloat(obj.Props.GetValueOrDefault("borderWidth"), 0f, 0f, 100f);
                var borderAlpha = ParseFloat(obj.Props.GetValueOrDefault("borderAlpha"), 1f, 0f, 1f);
                var zIndex = (int)Math.Round(ParseFloat(obj.Props.GetValueOrDefault("zIndex"), 0f, -1000f, 1000f));

                var synthId = (elemId << 14) ^ objIndex;
                var spec = new BasPathSpec(
                    SvgPathData: d.Trim(),
                    ViewBoxX: vbX, ViewBoxY: vbY, ViewBoxWidth: vbW, ViewBoxHeight: vbH,
                    WidthValue: wVal, WidthPercent: wPct,
                    HeightValue: hVal, HeightPercent: hPct,
                    FillColorRgb: fillRgb, FillAlpha: fillAlpha,
                    BorderColorRgb: borderRgb, BorderWidth: borderW, BorderAlpha: borderAlpha,
                    ZIndex: zIndex,
                    Keyframes: kf);
                output.Add(new DanmakuComment(
                    Id: synthId,
                    TimeMs: visStart,
                    Motion: DanmakuMotion.BasPath,
                    FontSize: 25,
                    RgbColor: fillRgb,
                    Text: "BAS",
                    Weight: 10,
                    BasPath: spec));
            }
            else if (obj.Kind == "text")
            {
                if (!obj.Props.TryGetValue("content", out var content) || string.IsNullOrWhiteSpace(content)) continue;
                var cleanContent = content.Replace("\r\n", "\n").Replace('\r', '\n').TrimEnd();
                if (cleanContent.Length == 0) continue;
                var (kf, visStart, visEnd) = BuildKeyframes(obj, baseProgressMs);
                if (kf.Count == 0 || visEnd <= visStart) continue;

                var colorRgb = ParseColor(obj.Props.GetValueOrDefault("color"), 0xFFFFFF);
                var (fsVal, fsPct) = ParseLength(obj.Props.GetValueOrDefault("fontSize"), 25f, false);
                var fontFamily = DanmakuProtobuf.CleanFontFamily(obj.Props.GetValueOrDefault("fontFamily"));
                var bold = ParseBool(obj.Props.GetValueOrDefault("bold"), true);
                var shadow = ParseBool(obj.Props.GetValueOrDefault("textShadow"), true);
                var anchorX = ParseFloat(obj.Props.GetValueOrDefault("anchorX"), 0f, 0f, 1f);
                var anchorY = ParseFloat(obj.Props.GetValueOrDefault("anchorY"), 0f, 0f, 1f);
                var zIndex = (int)Math.Round(ParseFloat(obj.Props.GetValueOrDefault("zIndex"), 0f, -1000f, 1000f));

                var synthId = (elemId << 14) ^ objIndex;
                var spec = new BasTextSpec(
                    FontSizeValue: fsVal, FontSizePercent: fsPct,
                    FontFamily: fontFamily, Bold: bold, TextShadow: shadow,
                    AnchorX: anchorX, AnchorY: anchorY, ZIndex: zIndex,
                    Keyframes: kf);
                output.Add(new DanmakuComment(
                    Id: synthId,
                    TimeMs: visStart,
                    Motion: DanmakuMotion.BasText,
                    FontSize: Math.Clamp((int)Math.Round(fsVal), 8, 200),
                    RgbColor: colorRgb,
                    Text: cleanContent,
                    Weight: 10,
                    BasText: spec));
            }
        }
        return output;
    }

    private static (List<BasKeyframe> Keyframes, int VisibleStartMs, int VisibleEndMs) BuildKeyframes(BasObject obj, int baseProgressMs)
    {
        var curAlpha = ParseFloat(obj.Props.GetValueOrDefault("alpha"), 1f, 0f, 1f);
        var (curX, xPct) = ParseLength(obj.Props.GetValueOrDefault("x"), 0f, false);
        var (curY, yPct) = ParseLength(obj.Props.GetValueOrDefault("y"), 0f, false);
        var curScale = ParseFloat(obj.Props.GetValueOrDefault("scale"), 1f, 0.01f, 20f);
        var curRotZ = ParseFloat(obj.Props.GetValueOrDefault("rotateZ"), 0f, -3600f, 3600f);
        var curRotY = ParseFloat(obj.Props.GetValueOrDefault("rotateY"), 0f, -3600f, 3600f);

        var rawFrames = new List<BasKeyframe>();
        if (obj.Chains.Count == 0)
        {
            var durMs = ParseDurationProp(obj.Props.GetValueOrDefault("duration"), 4000);
            if (curAlpha > 0.002f && durMs > 0)
            {
                rawFrames.Add(new BasKeyframe(
                    baseProgressMs, baseProgressMs + durMs,
                    curAlpha, curAlpha,
                    curX, curX, xPct,
                    curY, curY, yPct,
                    curScale, curScale,
                    curRotZ, curRotZ,
                    curRotY, curRotY));
            }
        }
        else
        {
            // Process the primary sequential chain (most BAS scripts use one set..then chain per object)
            var chain = obj.Chains[0];
            var tMs = baseProgressMs;
            foreach (var (stepProps, stepDur) in chain)
            {
                var nextAlpha = stepProps.TryGetValue("alpha", out var aStr) ? ParseFloat(aStr, curAlpha, 0f, 1f) : curAlpha;
                var (nextX, nextXPct) = stepProps.TryGetValue("x", out var xStr) ? ParseLength(xStr, curX, xPct) : (curX, xPct);
                var (nextY, nextYPct) = stepProps.TryGetValue("y", out var yStr) ? ParseLength(yStr, curY, yPct) : (curY, yPct);
                var nextScale = stepProps.TryGetValue("scale", out var sStr) ? ParseFloat(sStr, curScale, 0.01f, 20f) : curScale;
                var nextRotZ = stepProps.TryGetValue("rotateZ", out var rzStr) ? ParseFloat(rzStr, curRotZ, -3600f, 3600f) : curRotZ;
                var nextRotY = stepProps.TryGetValue("rotateY", out var ryStr) ? ParseFloat(ryStr, curRotY, -3600f, 3600f) : curRotY;

                if (stepDur > 0)
                {
                    if (curAlpha > 0.002f || nextAlpha > 0.002f)
                    {
                        rawFrames.Add(new BasKeyframe(
                            tMs, tMs + stepDur,
                            curAlpha, nextAlpha,
                            curX, nextX, nextXPct,
                            curY, nextY, nextYPct,
                            curScale, nextScale,
                            curRotZ, nextRotZ,
                            curRotY, nextRotY));
                    }
                    tMs += stepDur;
                }

                curAlpha = nextAlpha;
                curX = nextX; xPct = nextXPct;
                curY = nextY; yPct = nextYPct;
                curScale = nextScale;
                curRotZ = nextRotZ;
                curRotY = nextRotY;
            }
        }

        if (rawFrames.Count == 0) return (rawFrames, 0, 0);
        return (rawFrames, rawFrames[0].StartMs, rawFrames[^1].EndMs);
    }

    private static (float X, float Y, float W, float H) ParseViewBox(string? raw)
    {
        if (string.IsNullOrWhiteSpace(raw)) return (0f, 0f, 0f, 0f);
        var parts = raw.Split([' ', ',', '\t'], StringSplitOptions.RemoveEmptyEntries);
        if (parts.Length >= 4 &&
            float.TryParse(parts[0], NumberStyles.Float, CultureInfo.InvariantCulture, out var x) &&
            float.TryParse(parts[1], NumberStyles.Float, CultureInfo.InvariantCulture, out var y) &&
            float.TryParse(parts[2], NumberStyles.Float, CultureInfo.InvariantCulture, out var w) &&
            float.TryParse(parts[3], NumberStyles.Float, CultureInfo.InvariantCulture, out var h) &&
            float.IsFinite(w) && float.IsFinite(h) && w > 0f && h > 0f)
        {
            return (x, y, w, h);
        }
        return (0f, 0f, 0f, 0f);
    }

    private static (float Value, bool IsPercent) ParseLength(string? raw, float defaultVal, bool defaultPct)
    {
        if (string.IsNullOrWhiteSpace(raw)) return (defaultVal, defaultPct);
        var s = raw.Trim();
        if (s.EndsWith('%'))
        {
            if (float.TryParse(s.AsSpan(0, s.Length - 1), NumberStyles.Float, CultureInfo.InvariantCulture, out var p) && float.IsFinite(p))
                return (p / 100f, true);
        }
        else
        {
            if (s.EndsWith("px", StringComparison.OrdinalIgnoreCase)) s = s[..^2];
            if (float.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out var v) && float.IsFinite(v))
                return (v, false);
        }
        return (defaultVal, defaultPct);
    }

    private static float ParseFloat(string? raw, float defaultVal, float min, float max)
    {
        if (string.IsNullOrWhiteSpace(raw)) return defaultVal;
        return float.TryParse(raw.Trim(), NumberStyles.Float, CultureInfo.InvariantCulture, out var v) && float.IsFinite(v)
            ? Math.Clamp(v, min, max)
            : defaultVal;
    }

    private static int ParseColor(string? raw, int defaultRgb)
    {
        if (string.IsNullOrWhiteSpace(raw)) return defaultRgb;
        var s = raw.Trim();
        if (s.StartsWith("0x", StringComparison.OrdinalIgnoreCase)) s = s[2..];
        else if (s.StartsWith('#')) s = s[1..];
        if (s.Length == 6 && int.TryParse(s, NumberStyles.HexNumber, CultureInfo.InvariantCulture, out var hex))
            return hex & 0xFFFFFF;
        if (int.TryParse(raw.Trim(), NumberStyles.Integer, CultureInfo.InvariantCulture, out var dec) && dec is >= 0 and <= 0xFFFFFF)
            return dec;
        return defaultRgb;
    }

    private static bool ParseBool(string? raw, bool defaultVal) => raw?.Trim().ToLowerInvariant() switch
    {
        "1" or "true" or "yes" => true,
        "0" or "false" or "no" => false,
        _ => defaultVal,
    };

    private static int ParseDurationProp(string? raw, int defaultMs)
    {
        if (string.IsNullOrWhiteSpace(raw)) return defaultMs;
        var s = raw.Trim().ToLowerInvariant();
        if (s.EndsWith("ms") && double.TryParse(s[..^2], NumberStyles.Float, CultureInfo.InvariantCulture, out var ms))
            return Math.Clamp((int)Math.Round(ms), 50, 600_000);
        if (s.EndsWith('s') && double.TryParse(s[..^1], NumberStyles.Float, CultureInfo.InvariantCulture, out var sec))
            return Math.Clamp((int)Math.Round(sec * 1000.0), 50, 600_000);
        if (double.TryParse(s, NumberStyles.Float, CultureInfo.InvariantCulture, out var rawSec))
            return Math.Clamp((int)Math.Round(rawSec * 1000.0), 50, 600_000);
        return defaultMs;
    }
}
