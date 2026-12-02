using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

/// <summary>按毫秒时间戳合并网易云原文和翻译歌词。</summary>
public static partial class NeteaseLyrics
{
    [GeneratedRegex(@"\[(?<minutes>[0-9]+):(?<seconds>[0-5][0-9])(?:[.:](?<fraction>[0-9]{1,3}))?\]")]
    private static partial Regex Timestamp();

    public static string Merge(string original, string? translation)
    {
        if (string.IsNullOrWhiteSpace(original) || string.IsNullOrWhiteSpace(translation)) return original;

        var translatedCues = ReadCues(translation);
        if (!translatedCues.Values.Any(lines => lines.Any(line => line.Length > 0))) return original;
        var header = new List<string>();
        var originalCues = ReadCues(original, header);
        if (originalCues.Count == 0) return original;

        var result = new StringBuilder();
        foreach (var line in header) result.Append(line).Append('\n');
        foreach (var time in originalCues.Keys.Union(translatedCues.Keys).Order())
        {
            var lines = (originalCues.GetValueOrDefault(time) ?? [])
                .Concat(translatedCues.GetValueOrDefault(time) ?? [])
                .Where(line => line.Length > 0)
                .Distinct(StringComparer.Ordinal);
            result.Append(CultureInfo.InvariantCulture, $"[{time / 60000:D2}:{time / 1000 % 60:D2}.{time % 1000:D3}]")
                .AppendJoin(" / ", lines)
                .Append('\n');
        }
        return result.ToString();
    }

    private static Dictionary<long, List<string>> ReadCues(string lrc, List<string>? header = null)
    {
        var cues = new Dictionary<long, List<string>>();
        using var reader = new StringReader(lrc);
        while (reader.ReadLine() is { } line)
        {
            var text = line.Trim().TrimStart('\uFEFF');
            var times = new List<long>();
            var position = 0;
            for (var tag = Timestamp().Match(text); tag.Success && tag.Index == position; tag = tag.NextMatch())
            {
                if (!int.TryParse(tag.Groups["minutes"].ValueSpan, NumberStyles.None, CultureInfo.InvariantCulture,
                    out var minutes)) break;
                var seconds = int.Parse(tag.Groups["seconds"].ValueSpan, CultureInfo.InvariantCulture);
                var fraction = tag.Groups["fraction"].Value;
                var milliseconds = fraction.Length == 0 ? 0 : int.Parse(fraction.PadRight(3, '0'), CultureInfo.InvariantCulture);
                times.Add(minutes * 60000L + seconds * 1000 + milliseconds);
                position += tag.Length;
            }

            if (times.Count == 0)
            {
                if (text.Length > 0) header?.Add(text);
                continue;
            }

            var lyric = text[position..].Trim();
            foreach (var time in times)
            {
                if (!cues.TryGetValue(time, out var lines)) cues.Add(time, lines = []);
                lines.Add(lyric);
            }
        }
        return cues;
    }
}
