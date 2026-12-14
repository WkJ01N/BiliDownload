using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static partial class PortableLinkImport
{
    internal const int MaxLinkLength = 2048;
    private const int MaxTextBytes = 1024 * 1024;
    private const int MaxTextLinks = 100;
    private static readonly Encoding Utf8 = new UTF8Encoding(false, true);
    private static readonly Encoding Utf16LittleEndian = new UnicodeEncoding(false, false, true);
    private static readonly Encoding Utf16BigEndian = new UnicodeEncoding(true, false, true);

    public static async Task<IReadOnlyList<string>> ReadAsync(Stream input, CancellationToken ct = default)
    {
        var content = await ReadBoundedAsync(input, MaxTextBytes, "链接文件不能超过 1 MB。", ct).ConfigureAwait(false);
        string decoded;
        try { decoded = DecodeText(content.Span); }
        catch (DecoderFallbackException ex)
        {
            throw new InvalidDataException("链接文件编码无效，请使用 UTF-8 或带 BOM 的 UTF-16。", ex);
        }

        using var reader = new StringReader(decoded);
        var unique = new Dictionary<string, int>(StringComparer.Ordinal);
        var links = new List<string>();
        while (reader.ReadLine() is { } line)
        {
            ct.ThrowIfCancellationRequested();
            var trimmed = line.TrimStart();
            if (trimmed.Length == 0 || trimmed[0] == '#') continue;
            foreach (var uri in LinkParser.EnumerateSupported(trimmed))
            {
                ct.ThrowIfCancellationRequested();
                if (Normalize(uri, allowShort: true) is not { } link) continue;
                var source = ExternalMediaLink.Parse(uri)?.SourceUrl;
                if (!unique.TryAdd(link, links.Count))
                {
                    if (source != null) links[unique[link]] = source;
                    continue;
                }
                if (links.Count == MaxTextLinks) throw new InvalidDataException("链接文件最多可导入 100 条不同的链接。");
                links.Add(source ?? link);
            }
        }
        return links.AsReadOnly();
    }

    private static string DecodeText(ReadOnlySpan<byte> content)
    {
        if (content.StartsWith<byte>([0xff, 0xfe])) return Utf16LittleEndian.GetString(content[2..]);
        if (content.StartsWith<byte>([0xfe, 0xff])) return Utf16BigEndian.GetString(content[2..]);
        if (content.StartsWith<byte>([0xef, 0xbb, 0xbf])) content = content[3..];
        return Utf8.GetString(content);
    }

    internal static async Task<ReadOnlyMemory<byte>> ReadBoundedAsync(Stream input, int limit, string sizeError, CancellationToken ct)
    {
        using var content = new MemoryStream();
        var buffer = new byte[16 * 1024];
        while (true)
        {
            var read = await input.ReadAsync(buffer.AsMemory(0, Math.Min(buffer.Length, limit - (int)content.Length + 1)), ct)
                .ConfigureAwait(false);
            if (read == 0) return content.GetBuffer().AsMemory(0, (int)content.Length);
            if (content.Length + read > limit) throw new InvalidDataException(sizeError);
            content.Write(buffer, 0, read);
        }
    }

    internal static string? Normalize(string? value, bool allowShort) =>
        value is { Length: > 0 and <= MaxLinkLength } && !value.Any(c => char.IsControl(c) || char.IsWhiteSpace(c)) &&
        Uri.TryCreate(value, UriKind.Absolute, out var uri) ? Normalize(uri, allowShort) : null;

    private static string? Normalize(Uri uri, bool allowShort)
    {
        if (uri.OriginalString.Length > MaxLinkLength || uri.Scheme is not ("http" or "https") ||
            !uri.IsDefaultPort || uri.UserInfo.Length != 0) return null;

        if (YoutubeLink.Parse(uri) is { } youtube) return youtube.Canonical;
        if (ExternalMediaLink.Parse(uri) is { } external) return !external.IsShort || allowShort ? external.Canonical : null;
        if (XLink.Parse(uri) is { } post) return post.Canonical;
        if (NeteaseLink.Parse(uri) is { Short: false } netease)
        {
            if (netease.SongId is { } song) return NeteaseUrl("song", song);
            if (netease.AlbumId is { } album) return NeteaseUrl("album", album);
            if (netease.PlaylistId is { } playlist) return NeteaseUrl("playlist", playlist);
            if (netease.ArtistId is { } artist) return NeteaseUrl("artist", artist);
        }

        if (LinkParser.IsBiliShortHost(uri.IdnHost) || uri.IdnHost is "t.co" or "163cn.tv")
        {
            var path = uri.AbsolutePath.TrimEnd('/');
            return allowShort && (uri.IdnHost == "t.co" ? XLink.IsShort(uri) : ShortPath().IsMatch(path))
                ? "https://" + uri.IdnHost + path : null;
        }

        if (LinkParser.ParseBiliCollection(uri) is { } collection)
            return collection.Kind == BiliCollectionKind.Favorites ? (collection with { Owner = 0 }).Canonical : collection.Canonical;
        if (!LinkParser.IsAllowed(uri)) return null;

        var match = BiliVideoPath().Match(uri.AbsolutePath);
        if (match.Success && BiliVideoId(match.Groups[1].Value) is { } video)
        {
            var page = BiliClient.ParseQuery(uri).GetValueOrDefault("p");
            var index = page is { Length: <= 10 } && int.TryParse(page, NumberStyles.None, CultureInfo.InvariantCulture, out var parsedPage)
                ? parsedPage : 1;
            return BiliVideoUrl(video, index);
        }

        match = BiliEpisodePath().Match(uri.AbsolutePath);
        if (!match.Success || !TryPositiveNumber(match.Groups[4].Value, out var id)) return null;
        var (section, route, prefix) = (match.Groups[1].Value.ToLowerInvariant(), match.Groups[2].Value.ToLowerInvariant(),
            match.Groups[3].Value.ToLowerInvariant());
        if (prefix == "md") return section == "bangumi" ? FormattableString.Invariant($"https://www.bilibili.com/bangumi/media/md{id}") : null;
        return route == "play" ? FormattableString.Invariant($"https://www.bilibili.com/{section}/play/{prefix}{id}") : null;
    }

    // Build source links from download identifiers, independently of share parameters, media URLs and task paths.
    internal static string? SourceFor(MediaItem item)
    {
        if (item.Netease is { } song && TryPositiveNumber(song.SongId, out var songId))
            return NeteaseUrl("song", songId.ToString(CultureInfo.InvariantCulture));
        if (item.X is { PostId: { } postId } post && XPostId().IsMatch(postId))
        {
            var selector = post.Kind switch { "image" => "photo", "gif" or "video" => "video", _ => null };
            return selector != null && item.Index is >= 1 and <= 4
                ? new XLink(postId, selector, item.Index).Canonical : new XLink(postId).Canonical;
        }
        if (item.YoutubeId is { } youtube && YoutubeVideoId().IsMatch(youtube))
            return new YoutubeLink(youtube, null, item.Music).Canonical;
        if (item.EpisodeId > 0)
        {
            var section = item.Kind == MediaKind.Course ? "cheese" : "bangumi";
            return FormattableString.Invariant($"https://www.bilibili.com/{section}/play/ep{item.EpisodeId}");
        }
        if (BiliVideoId(item.Bvid) is { } video) return BiliVideoUrl(video, item.Index);
        if (item.Aid > 0) return BiliVideoUrl(FormattableString.Invariant($"av{item.Aid}"), item.Index);
        return Normalize(item.PageUrl, allowShort: false);
    }

    private static string NeteaseUrl(string kind, string id) => $"https://music.163.com/{kind}?id={id}";

    private static string BiliVideoUrl(string video, int index) => "https://www.bilibili.com/video/" + video +
        (index > 1 ? FormattableString.Invariant($"?p={index}") : "");

    private static string? BiliVideoId(string? value)
    {
        if (value == null || !BiliId().IsMatch(value)) return null;
        if (value.StartsWith("BV", StringComparison.OrdinalIgnoreCase)) return "BV" + value[2..];
        return TryPositiveNumber(value[2..], out var id) ? FormattableString.Invariant($"av{id}") : null;
    }

    private static bool TryPositiveNumber(string? value, out long id)
    {
        id = 0;
        return value is { Length: > 0 and <= 19 } && long.TryParse(value, NumberStyles.None, CultureInfo.InvariantCulture, out id) && id > 0;
    }

    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex ShortPath();

    [GeneratedRegex(@"\A(?i:/video/)((?i:BV)[A-Za-z0-9]{10}|(?i:av)[0-9]{1,19})(?i:\.html)?/?\z", RegexOptions.CultureInvariant)]
    private static partial Regex BiliVideoPath();

    [GeneratedRegex(@"\A/(bangumi|cheese)/(play|media)/(ep|ss|md)([0-9]{1,19})(?:\.html)?/?\z", RegexOptions.IgnoreCase | RegexOptions.CultureInvariant)]
    private static partial Regex BiliEpisodePath();

    [GeneratedRegex(@"\A(?:(?i:BV)[A-Za-z0-9]{10}|(?i:av)[0-9]{1,19})\z", RegexOptions.CultureInvariant)]
    private static partial Regex BiliId();

    [GeneratedRegex(@"\A[A-Za-z0-9_-]{11}\z", RegexOptions.CultureInvariant)]
    private static partial Regex YoutubeVideoId();

    [GeneratedRegex(@"\A[1-9][0-9]{0,19}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XPostId();
}
