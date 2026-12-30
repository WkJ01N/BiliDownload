using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static class FileNaming
{
    public const string DefaultTemplate = "{name}";
    private const int MaxPathLength = 259; // MAX_PATH includes the terminating NUL.
    private const string DirectoryTooLong = "保存路径过长，请选择较短的下载目录。";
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
            var performer = string.IsNullOrWhiteSpace(song.Artist) ? part : song.Artist;
            name = performer.Length == 0 || performer == item.Title.Trim() ? item.Title : $"{performer} - {item.Title}";
            if (item.PlaylistId != null) name = $"{item.Index:D2} {name}";
        }
        else if (item.X is { } post)
        {
            name = $"{post.Handle}-{post.PostId}" + (post.Markdown == null ? $"-{item.Index}" : "");
        }
        else if (item.IsExternalAudioItem &&
            PreferTag(audio?.Track.Tags?.Artist, null, item.SourceTags?.Artist) is { Length: > 0 } artist)
        {
            name = item.PartCount > 1 ? $"{item.Index:D2} {artist} - {item.Title}" : $"{artist} - {item.Title}";
        }
        else
        {
            var numberedPlaylist = item.PlaylistId is { } playlist && !playlist.StartsWith("bili:", StringComparison.Ordinal);
            name = numberedPlaylist ? $"{item.Index:D2} {item.Title}" : item.PartCount > 1 || item.Kind != MediaKind.Video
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

    internal static string CollectionDirectory(string directory, MediaItem item)
    {
        if (CollectionDirectoryName(item) is not { } child) return directory;
        // Keep one stable folder for the whole collection, even when the final codec changes.
        // Reserve a separator, a stem and room for a numbered audio file.
        var limit = FileNameBudget(directory) - 1 - "x (99).flac".Length;
        return Path.Combine(directory, FitSegment(child, Math.Max(1, limit)));
    }

    private static int FileNameBudget(string directory)
    {
        // Using a leaf accounts for drive roots, relative paths and trailing separators.
        var prefix = Path.GetFullPath(Path.Combine(directory, "x")).Length - 1;
        if (prefix >= MaxPathLength) throw new BiliException(DirectoryTooLong);
        return Math.Min(255, MaxPathLength - prefix);
    }

    internal static FileStream CreateStagingFile(string directory, string extension)
    {
        var limit = FileNameBudget(directory) - extension.Length;
        if (limit < 1) throw new BiliException(DirectoryTooLong);
        // TagLib needs the real extension. Shorten the temporary name too, and never truncate an existing file.
        for (var attempt = 0; ; attempt++)
        {
            var token = Guid.NewGuid().ToString("N");
            var name = "." + token + ".tmp";
            if (name.Length > limit) name = token[..Math.Min(limit, token.Length)];
            var path = Path.Combine(directory, name + extension);
            try { return new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, true); }
            catch (IOException) when (attempt < 10 && Path.Exists(path)) { }
        }
    }

    private static string? SanitizeSegment(string value)
    {
        value = Regex.Replace(value, "[\\p{Cc}<>:\"/\\\\|?*]", "_").Trim().TrimEnd('.', ' ');
        value = TrimSegment(value);
        if (string.IsNullOrWhiteSpace(value)) return null;
        return IsReserved(value) ? "_" + value : value;
    }

    private static bool IsReserved(string value) => Regex.IsMatch(value.Split('.', 2)[0].TrimEnd(' '),
        @"^(CON|PRN|AUX|NUL|CONIN\$|CONOUT\$|COM[1-9¹²³]|LPT[1-9¹²³])$", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant);

    private static string FitSegment(string value, int limit, int utf8Limit = int.MaxValue)
    {
        if (limit < 1 || utf8Limit < 1) throw new BiliException(DirectoryTooLong);
        if (value.Length > limit || Encoding.UTF8.GetByteCount(value) > utf8Limit)
            value = TrimSegment(value, utf8Limit, limit);
        if (string.IsNullOrWhiteSpace(value)) return "_";
        // Clipping can turn an otherwise valid stem such as "CONcert" into a device name.
        return IsReserved(value) ? TrimSegment("_" + value, utf8Limit, limit) : value;
    }

    private static string TrimSegment(string value, int utf8Limit = int.MaxValue, int utf16Limit = int.MaxValue)
    {
        var segment = new StringBuilder();
        var count = 0;
        var bytes = 0;
        Span<char> utf16 = stackalloc char[2];
        foreach (var rune in value.EnumerateRunes())
        {
            if (count == 100 || bytes + rune.Utf8SequenceLength > utf8Limit ||
                segment.Length + rune.Utf16SequenceLength > utf16Limit) break;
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
        var extension = Path.GetExtension(filename);
        var extensions = sidecarExtensions.Append(extension);
        var budget = FileNameBudget(directory) - extensions.Max(ext => ext.Length);
        var utf8Budget = OperatingSystem.IsWindows() ? int.MaxValue : 255 - extensions.Max(ext => Encoding.UTF8.GetByteCount(ext));
        for (var n = 0; ; n++)
        {
            var suffix = n == 0 ? "" : FormattableString.Invariant($" ({n})");
            var fitted = FitSegment(stem, budget - suffix.Length, utf8Budget - suffix.Length);
            var path = Path.Combine(directory, fitted + suffix + extension);
            if (Path.Exists(path) || sidecarExtensions.Any(extension => Path.Exists(Path.ChangeExtension(path, extension)))) continue;
            try { File.Move(staging, path, false); return path; }
            catch (IOException) when (Path.Exists(path)) { }
        }
    }
}
