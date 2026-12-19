using System.Globalization;
using System.Text;
using System.Xml;

namespace BiliDownload.Core;

public enum BiliDanmakuFormat { Disabled, Xml, Ass, EmbedMkv, BurnMp4 }

public static class BiliDanmaku
{
    internal const int MaximumXmlSize = 16 * 1024 * 1024;
    private const int Width = 1280;
    private const int ScrollDuration = 800;
    private const int FixedDuration = 400;
    private const int LaneHeight = 48;
    private const int Gap = 8;
    private const int MaximumComments = 100_000;
    private const int MaximumText = 256;
    private const int MaximumDepth = 32;

    private const string AssHeader = """
        [Script Info]
        ScriptType: v4.00+
        PlayResX: 1280
        PlayResY: 720
        WrapStyle: 2
        ScaledBorderAndShadow: yes

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Danmaku,Microsoft YaHei,25,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,7,0,0,0,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        """;

    private enum Placement { Scroll, Top, Bottom, Reverse }
    private sealed record Comment(int Start, Placement Placement, int Font, int Width, int Color, string Text);

    public static string? ToAss(Stream xml, CancellationToken ct = default)
    {
        using var reader = CreateReader(xml);
        if (!IsDanmakuRoot(reader)) return null;
        var comments = new List<Comment>();
        while (reader.Read())
        {
            ct.ThrowIfCancellationRequested();
            if (reader.Depth > MaximumDepth) return null;
            if (comments.Count >= MaximumComments || reader.NodeType != XmlNodeType.Element || reader.Depth != 1 ||
                reader.Name != "d" || reader.IsEmptyElement)
                continue;
            if (reader.GetAttribute("p") is { } attributes && ReadCommentText(reader, ct) is { } text &&
                ReadComment(attributes, text) is { } comment) comments.Add(comment);
        }
        if (comments.Count == 0) return null;

        var output = new StringBuilder(AssHeader).Append('\n');
        var scroll = new Comment?[9];
        var top = new int[3];
        var bottom = new int[3];
        // OrderBy retains document order for comments with equal timestamps.
        foreach (var comment in comments.OrderBy(row => row.Start))
        {
            ct.ThrowIfCancellationRequested();
            string position;
            int duration;
            if (comment.Placement is Placement.Top or Placement.Bottom)
            {
                duration = FixedDuration;
                var isTop = comment.Placement == Placement.Top;
                var lanes = isTop ? top : bottom;
                var lane = Array.FindIndex(lanes, until => until <= comment.Start);
                if (lane < 0) continue;
                lanes[lane] = comment.Start + duration;
                var y = isTop ? 16 + lane * LaneHeight : 704 - lane * LaneHeight;
                position = FormattableString.Invariant($"\\an{(isTop ? 8 : 2)}\\pos({Width / 2},{y})");
            }
            else
            {
                duration = ScrollDuration;
                var lane = Array.FindIndex(scroll, previous => CanFollow(previous, comment));
                if (lane < 0) continue;
                scroll[lane] = comment;
                var y = 160 + lane * LaneHeight;
                var (start, end) = comment.Placement == Placement.Reverse ? (-comment.Width, Width) : (Width, -comment.Width);
                position = FormattableString.Invariant($"\\an7\\move({start},{y},{end},{y})");
            }
            output.Append(CultureInfo.InvariantCulture,
                $"Dialogue: 0,{Timestamp(comment.Start)},{Timestamp(comment.Start + duration)},Danmaku,,0,0,0,,{{{position}\\fs{comment.Font}\\c&H{comment.Color:X6}&}}{comment.Text}\n");
        }
        return output.ToString();
    }

    internal static bool IsValidXml(Stream xml, CancellationToken ct)
    {
        using var reader = CreateReader(xml);
        if (!IsDanmakuRoot(reader)) return false;
        while (reader.Read())
        {
            ct.ThrowIfCancellationRequested();
            if (reader.Depth > MaximumDepth) return false;
        }
        return true;
    }

    private static bool IsDanmakuRoot(XmlReader reader) => reader.MoveToContent() == XmlNodeType.Element && reader.Name == "i";

    private static XmlReader CreateReader(Stream xml) => XmlReader.Create(xml, new XmlReaderSettings
    {
        DtdProcessing = DtdProcessing.Prohibit,
        XmlResolver = null,
        MaxCharactersInDocument = MaximumXmlSize,
    });

    private static string? ReadCommentText(XmlReader reader, CancellationToken ct)
    {
        var text = new StringBuilder();
        // Leave the reader on the closing tag, or the first nested element for the outer depth check.
        while (reader.Read() && reader.Depth > 1)
        {
            ct.ThrowIfCancellationRequested();
            if (reader.NodeType == XmlNodeType.Element) return null;
            if (reader.NodeType is not (XmlNodeType.Text or XmlNodeType.CDATA or XmlNodeType.Whitespace or XmlNodeType.SignificantWhitespace))
                continue;
            var value = reader.Value;
            if (value.Length > MaximumText * 2 - text.Length) return null;
            text.Append(value);
        }
        return text.ToString();
    }

    private static Comment? ReadComment(string attributes, string rawText)
    {
        Span<Range> fields = stackalloc Range[5];
        var values = attributes.AsSpan();
        if (values.Split(fields, ',') < 4 ||
            !decimal.TryParse(values[fields[0]], NumberStyles.Float, CultureInfo.InvariantCulture, out var seconds) ||
            seconds is < 0 or > 86400 ||
            !int.TryParse(values[fields[1]], NumberStyles.Integer, CultureInfo.InvariantCulture, out var mode))
            return null;
        var placement = mode switch
        {
            1 or 2 or 3 => Placement.Scroll,
            4 => Placement.Bottom,
            5 => Placement.Top,
            6 => Placement.Reverse,
            _ => (Placement?)null,
        };
        if (placement == null) return null;
        var text = rawText.Trim();
        if (text.Length == 0) return null;
        var length = 0;
        foreach (var unused in text.EnumerateRunes()) length++;
        if (length > MaximumText) return null;

        var safeText = string.Create(text.Length, text, (destination, original) =>
        {
            for (var index = 0; index < destination.Length; index++)
            {
                var c = original[index];
                destination[index] = c switch
                {
                    '\\' => '＼',
                    '{' => '｛',
                    '}' => '｝',
                    '\u2028' or '\u2029' => ' ',
                    _ => char.IsControl(c) ? ' ' : c,
                };
            }
        });
        var font = int.TryParse(values[fields[2]], NumberStyles.Integer, CultureInfo.InvariantCulture, out var size)
            ? Math.Clamp(size, 12, 40) : 25;
        var rgb = int.TryParse(values[fields[3]], NumberStyles.Integer, CultureInfo.InvariantCulture, out var color) &&
            color is >= 0 and <= 0xFFFFFF ? color : 0xFFFFFF;
        var bgr = ((rgb & 0xFF) << 16) | (rgb & 0xFF00) | (rgb >> 16);
        return new((int)decimal.Floor(seconds * 100), placement.Value, font, font * length + 6, bgr, safeText);
    }

    private static bool CanFollow(Comment? previous, Comment current)
    {
        if (previous == null) return true;
        var elapsed = current.Start - previous.Start;
        if (elapsed >= ScrollDuration) return true;
        if (previous.Placement != current.Placement) return false;
        // Check the gap when the new comment enters and when the leading comment exits.
        return (Width + previous.Width) * elapsed >= (previous.Width + Gap) * ScrollDuration &&
            (Width + current.Width) * (ScrollDuration - elapsed) <= (Width - Gap) * ScrollDuration;
    }

    private static string Timestamp(int time) =>
        FormattableString.Invariant($"{time / 360000}:{time / 6000 % 60:D2}:{time / 100 % 60:D2}.{time % 100:D2}");
}

public sealed partial class BiliClient
{
    public async Task<byte[]?> GetDanmakuAsync(MediaItem item, BiliDanmakuFormat format, CancellationToken ct = default)
    {
        if (format is not (BiliDanmakuFormat.Xml or BiliDanmakuFormat.Ass) || item.Cid <= 0 ||
            item.UsesBridge || item.Netease != null || item.X != null) return null;
        var url = FormattableString.Invariant($"https://comment.bilibili.com/{item.Cid}.xml");
        try
        {
            using var response = await danmakuHttp.GetAsync(url, HttpCompletionOption.ResponseHeadersRead, ct);
            if (!response.IsSuccessStatusCode || response.Content.Headers.ContentLength > BiliDanmaku.MaximumXmlSize) return null;
            await using var input = await response.Content.ReadAsStreamAsync(ct);
            using var xml = new MemoryStream();
            var buffer = new byte[81920];
            int count;
            while ((count = await input.ReadAsync(buffer, ct)) != 0)
            {
                if (xml.Length + count > BiliDanmaku.MaximumXmlSize) return null;
                xml.Write(buffer, 0, count);
            }
            xml.Position = 0;
            if (format == BiliDanmakuFormat.Xml) return BiliDanmaku.IsValidXml(xml, ct) ? xml.ToArray() : null;
            return BiliDanmaku.ToAss(xml, ct) is { } ass ? Encoding.UTF8.GetBytes(ass) : null;
        }
        catch (Exception ex) when (ex is XmlException or HttpRequestException or IOException)
        {
            return null;
        }
    }
}
