using System.Globalization;
using System.Text;
using System.Text.Json;

namespace BiliDownload.Core;

public static class VideoSubtitles
{
    public static string? ToSrt(JsonElement document)
    {
        if (document.ValueKind != JsonValueKind.Object || !document.TryGetProperty("body", out var body) ||
            body.ValueKind != JsonValueKind.Array) return null;

        var cues = new List<(long Start, long End, string Text)>();
        foreach (var row in body.EnumerateArray())
        {
            var text = string.Join('\n', row.Str("content").ReplaceLineEndings("\n")
                .Split('\n', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries));
            if (text.Length == 0 || !TryMilliseconds(row, "from", out var start) ||
                !TryMilliseconds(row, "to", out var end) || end <= start) continue;
            cues.Add((start, end, text));
        }

        if (cues.Count == 0) return null;
        var output = new StringBuilder();
        var index = 0;
        foreach (var (start, end, text) in cues.OrderBy(cue => cue.Start))
            output.Append(CultureInfo.InvariantCulture, $"{++index}\n{Timecode(start)} --> {Timecode(end)}\n{text}\n\n");
        return output.ToString();
    }

    internal static int LanguageRank(string language, string original, bool automatic)
    {
        static string BaseLanguage(string tag) => tag.ToLowerInvariant().Replace('_', '-').Split('-')[0];
        var code = BaseLanguage(language.StartsWith("ai-", StringComparison.OrdinalIgnoreCase) ? language[3..] : language);
        var group = code switch
        {
            "zh" or "cmn" or "yue" => 0,
            "en" => 1,
            _ when code.Length > 0 && code == BaseLanguage(original) => 2,
            _ => 3
        };
        return group * 2 + (automatic ? 1 : 0);
    }

    internal static Uri? BiliCaptionUri(string url)
    {
        if (url.StartsWith("//", StringComparison.Ordinal)) url = "https:" + url;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || uri.Scheme != Uri.UriSchemeHttps ||
            !uri.IsDefaultPort || uri.UserInfo.Length != 0) return null;
        var host = uri.IdnHost;
        return new[] { "hdslb.com", "bilibili.com", "bilivideo.com" }.Any(domain =>
            host.Equals(domain, StringComparison.OrdinalIgnoreCase) || host.EndsWith('.' + domain, StringComparison.OrdinalIgnoreCase))
            ? uri : null;
    }

    private static bool TryMilliseconds(JsonElement row, string key, out long milliseconds)
    {
        milliseconds = 0;
        if (row.ValueKind != JsonValueKind.Object || !row.TryGetProperty(key, out var number) ||
            number.ValueKind != JsonValueKind.Number || !number.TryGetDouble(out var seconds) ||
            !double.IsFinite(seconds) || seconds < 0 || seconds > TimeSpan.MaxValue.TotalSeconds) return false;
        milliseconds = (long)Math.Round(seconds * 1000, MidpointRounding.AwayFromZero);
        return true;
    }

    private static string Timecode(long ms) => string.Create(CultureInfo.InvariantCulture,
        $"{ms / 3_600_000:00}:{ms / 60_000 % 60:00}:{ms / 1000 % 60:00},{ms % 1000:000}");
}
