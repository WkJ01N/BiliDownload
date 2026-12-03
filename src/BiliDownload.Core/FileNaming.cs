using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static class FileNaming
{
    public const string DefaultTemplate = "{name}";
    public static readonly string[] Variables = ["name", "title", "part", "index", "bvid", "id", "artist", "album", "platform", "quality", "collection"];
    public static void Validate(string template)
    {
        if (string.IsNullOrWhiteSpace(template)) throw new BiliException("文件名模板不能为空。");
        var rest = Regex.Replace(template, @"\{([^{}]+)\}", m => Variables.Contains(m.Groups[1].Value)
            ? "" : throw new BiliException($"未知的文件名变量：{m.Value}"));
        if (rest.Contains('{') || rest.Contains('}')) throw new BiliException("文件名模板的花括号不完整。");
    }
    public static string Render(MediaItem item, string template = DefaultTemplate, string? custom = null, string extension = ".mp4",
        int? quality = null, AudioOutput? audio = null)
    {
        if (custom != null) return Normalize(custom, extension);
        Validate(template);
        var part = item.PartTitle.Trim();
        string name;
        if (item.Netease is { } song)
        {
            name = string.IsNullOrWhiteSpace(song.Artist) ? item.Title : $"{song.Artist} - {item.Title}";
            if (item.PlaylistId != null) name = $"{item.Index:D2} {name}";
        }
        else if (item.ExternalPlatform == BridgePlatform.SoundCloud &&
            PreferTag(audio?.Track.Tags?.Artist, null, item.SourceTags?.Artist) is { Length: > 0 } artist)
        {
            name = $"{artist} - {item.Title}";
        }
        else
        {
            var numberedPlaylist = item.PlaylistId is { } playlist && !playlist.StartsWith("bili:", StringComparison.Ordinal);
            name = item.X != null ? $"{item.Title} {part}" : numberedPlaylist ? $"{item.Index:D2} {item.Title}" : item.PartCount > 1 || item.Kind != MediaKind.Video
                ? $"{item.Title} P{item.Index}" + (part.Length == 0 || part == item.Title.Trim() ? "" : " " + part)
                : item.Title;
        }
        var tags = audio?.Track.Tags;
        var values = new Dictionary<string, string> { ["name"] = name, ["title"] = item.Title,
            ["part"] = item.PartTitle, ["index"] = item.Index.ToString(), ["bvid"] = item.Bvid,
            ["id"] = item.Netease == null ? item.YoutubeId ?? item.Id : item.Id,
            ["artist"] = PreferTag(tags?.Artist, item.Netease?.Artist, item.SourceTags?.Artist),
            ["album"] = PreferTag(tags?.Album, item.Netease?.Album, item.SourceTags?.Album),
            ["platform"] = item switch { { Netease: not null } => "网易云", { X: not null } => "X", { ExternalPlatform: { } platform } => ExternalMediaLink.Label(platform),
                { YoutubeId: not null } or { Music: true } => "YouTube", _ => "B 站" },
            ["quality"] = QualityLabel(item, quality, audio), ["collection"] = item.CollectionTitle ?? "" };
        return Normalize(Regex.Replace(template, @"\{([^{}]+)\}", m => values[m.Groups[1].Value]), extension);
    }

    private static string PreferTag(string? selected, string? provider, string? source) =>
        !string.IsNullOrWhiteSpace(selected) ? selected : !string.IsNullOrWhiteSpace(provider) ? provider : source ?? "";

    public static string QualityLabel(MediaItem item, int? quality, AudioOutput? audio = null)
    {
        if (audio is { Mp3Kbps: > 0 }) return FormattableString.Invariant($"MP3 {audio.Mp3Kbps}k");
        if (item.Netease != null && quality is > 0) return NeteaseQuality.LevelFor(quality.Value).Label;
        if (audio is { Track: var track }) return track.Bitrate > 0
            ? FormattableString.Invariant($"{track.Codec} {track.Bitrate}k") : track.Codec;
        if (quality is not > 0) return "";
        return item.UsesBridge || item.Music || item.X != null
            ? quality.Value.ToString(CultureInfo.InvariantCulture) + "p" : BiliClient.QualityLabel(quality.Value);
    }

    public static string Normalize(string value, string extension = ".mp4")
    {
        value = value.Trim();
        if (value.EndsWith(extension, StringComparison.OrdinalIgnoreCase)) value = value[..^extension.Length];
        return (SanitizeSegment(value) ?? "video") + extension;
    }

    /// <summary>Gets the safe folder segment for a group with a known title.</summary>
    public static string? CollectionDirectoryName(MediaItem item)
    {
        if (item.X != null || item.PlaylistId?.StartsWith("ne:artist:", StringComparison.Ordinal) == true) return null;
        var title = item.CollectionTitle;
        if (string.IsNullOrWhiteSpace(title))
            title = item switch
            {
                { Netease: { } song, PlaylistId: { } id } when id.StartsWith("ne:album:", StringComparison.Ordinal) => song.Album,
                { Netease: null, UsesBridge: false, X: null, Music: false, Kind: MediaKind.Video, PartCount: > 1 } => item.Title,
                _ => null
            };
        if (title == null) return null;
        var start = 0;
        while (start < title.Length && (title[start] == '.' || char.IsWhiteSpace(title[start]))) start++;
        var segment = SanitizeSegment(title[start..]);
        return segment == null ? null : TrimSegment(segment, 240);
    }

    private static string? SanitizeSegment(string value)
    {
        value = Regex.Replace(value, "[\\p{Cc}<>:\"/\\\\|?*]", "_").Trim().TrimEnd('.', ' ');
        value = TrimSegment(value);
        if (string.IsNullOrWhiteSpace(value)) return null;
        var stem = value.Split('.', 2)[0].TrimEnd(' ');
        if (Regex.IsMatch(stem, @"^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³])$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
            value = "_" + value;
        return value;
    }

    private static string TrimSegment(string value, int utf8Limit = int.MaxValue)
    {
        var segment = new StringBuilder();
        var count = 0;
        var bytes = 0;
        Span<char> utf16 = stackalloc char[2];
        foreach (var rune in value.EnumerateRunes())
        {
            if (count == 100 || bytes + rune.Utf8SequenceLength > utf8Limit) break;
            var written = rune.EncodeToUtf16(utf16);
            segment.Append(utf16[..written]);
            bytes += rune.Utf8SequenceLength;
            count++;
        }
        return segment.ToString().TrimEnd('.', ' ');
    }
    public static string MoveUnique(string staging, string directory, string filename) => MoveUnique(staging, directory, filename, []);

    internal static string MoveUnique(string staging, string directory, string filename, IReadOnlyCollection<string> sidecarExtensions)
    {
        var stem = Path.GetFileNameWithoutExtension(filename);
        for (var n = 0; ; n++)
        {
            var path = Path.Combine(directory, n == 0 ? filename : $"{stem} ({n}){Path.GetExtension(filename)}");
            if (Path.Exists(path) || sidecarExtensions.Any(extension => Path.Exists(Path.ChangeExtension(path, extension)))) continue;
            try { File.Move(staging, path, false); return path; }
            catch (IOException) when (Path.Exists(path)) { }
        }
    }
}
