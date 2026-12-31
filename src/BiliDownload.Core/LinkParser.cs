using System.Globalization;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public static partial class LinkParser
{
    [GeneratedRegex(@"https?://(?:[a-z0-9-]+\.)*(?:bilibili\.com|b23\.tv|bili2233\.cn|bili22\.cn|bili23\.cn|bili33\.cn|acg\.tv|youtube\.com|youtu\.be|x\.com|twitter\.com|fxtwitter\.com|vxtwitter\.com|fixupx\.com|fixvx\.com|twittervx\.com|t\.co|163\.com|163cn\.tv|soundcloud\.com|douyin\.com|iesdouyin\.com|xiaohongshu\.com|xhslink\.com|tiktok\.com|instagram\.com|instagr\.am|twitch\.tv|nicovideo\.jp|nico\.ms|reddit\.com|redd\.it|vimeo\.com|facebook\.com|fb\.watch|bandcamp\.com|pixiv\.net|osu\.ppy\.sh|old\.ppy\.sh)(?::\d+)?(?=[/?#\s<>""，。；！？、）】]|$)(?:[/?#][^\s<>""，。；！？、）】]*)?", RegexOptions.IgnoreCase)]
    private static partial Regex Links();
    [GeneratedRegex(@"(?<![a-zA-Z0-9])(?:BV[0-9a-zA-Z]{10}|av\d+)(?![a-zA-Z0-9])", RegexOptions.IgnoreCase)]
    private static partial Regex VideoIds();

    public static IReadOnlyList<Uri> Extract(string input) => ExtractSupported(input).Where(IsAllowed).ToArray();

    public static IReadOnlyList<Uri> ExtractSupported(string input)
    {
        var result = new Dictionary<string, Uri>(StringComparer.Ordinal);
        foreach (var uri in EnumerateSupported(input))
        {
            var external = ExternalMediaLink.Parse(uri);
            var key = external?.Canonical ?? uri.AbsoluteUri;
            if (!result.TryAdd(key, uri) && external?.SourceUrl != null) result[key] = uri;
        }
        return result.Values.ToArray();
    }

    internal static IEnumerable<Uri> EnumerateSupported(string input)
    {
        var found = false;
        foreach (Match match in Links().Matches(input))
        {
            var value = match.Value.TrimEnd('.', ',', ';', ')', ']', '!', '?');
            if (!Uri.TryCreate(value, UriKind.Absolute, out var uri)) continue;
            if (ExternalMediaLink.Parse(uri) is { } external)
            {
                found = true;
                yield return new Uri(external.RequestUrl);
                continue;
            }
            if (!IsAllowed(uri) && YoutubeLink.Parse(uri) == null && XLink.Parse(uri) == null && !XLink.IsShort(uri) &&
                NeteaseLink.Parse(uri) == null && !NeteaseLink.IsShort(uri)) continue;
            found = true;
            yield return uri;
        }
        if (!found && !input.Contains("://", StringComparison.Ordinal))
            foreach (Match match in VideoIds().Matches(input))
                yield return new Uri("https://www.bilibili.com/video/" + match.Value);
    }

    public static bool IsBiliShortHost(string host) =>
        host.Equals("b23.tv", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("bili2233.cn", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("bili22.cn", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("bili23.cn", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("bili33.cn", StringComparison.OrdinalIgnoreCase) ||
        host.Equals("acg.tv", StringComparison.OrdinalIgnoreCase);

    internal static bool IsWebLink(Uri uri) => uri.IsAbsoluteUri && uri.Scheme is "http" or "https" &&
        uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
        !uri.OriginalString.Any(c => char.IsControl(c) || char.IsWhiteSpace(c) || c == '\\');

    public static bool IsAllowed(Uri uri) => IsWebLink(uri) &&
        (IsBiliShortHost(uri.Host) ||
         uri.Host.Equals("bilibili.com", StringComparison.OrdinalIgnoreCase) ||
         uri.Host.EndsWith(".bilibili.com", StringComparison.OrdinalIgnoreCase));

    public static BiliCollectionLink? ParseBiliCollection(Uri uri)
    {
        if (!uri.IsAbsoluteUri || !IsAllowed(uri) || uri.UserInfo.Length != 0) return null;
        var parts = uri.AbsolutePath.Trim('/').Split('/');
        if (uri.IdnHost is "bilibili.com" or "www.bilibili.com" or "m.bilibili.com")
        {
            if (parts is ["medialist", "detail", var detail] &&
                detail.StartsWith("ml", StringComparison.Ordinal) && PositiveId(detail[2..]) is { } mediaId)
                return new(BiliCollectionKind.Favorites, mediaId);
            if (parts is ["favlist"] && PositiveId(BiliClient.ParseQuery(uri).GetValueOrDefault("fid")) is { } folder)
                return new(BiliCollectionKind.Favorites, folder);
            return null;
        }
        if (uri.IdnHost != "space.bilibili.com") return null;

        var query = BiliClient.ParseQuery(uri);
        if (parts is ["favlist"] && PositiveId(query.GetValueOrDefault("fid")) is { } publicFolder)
            return new(BiliCollectionKind.Favorites, publicFolder);
        if (PositiveId(parts[0]) is not { } owner) return null;
        if (parts is [_] or [_, "video"] or [_, "upload"] or [_, "upload", "video"])
            return new(BiliCollectionKind.Submissions, owner, owner);
        if (parts is [_, "favlist"] && PositiveId(query.GetValueOrDefault("fid")) is { } favorite)
            return new(BiliCollectionKind.Favorites, favorite, owner);
        if (parts is [_, "lists", var listId] && PositiveId(listId) is { } list)
        {
            return query.GetValueOrDefault("type") switch
            {
                "series" => new(BiliCollectionKind.Series, list, owner),
                null or "" or "season" => new(BiliCollectionKind.Season, list, owner),
                _ => null
            };
        }
        if (parts is [_, "channel", var channel] && PositiveId(query.GetValueOrDefault("sid")) is { } sid)
        {
            return channel switch
            {
                "collectiondetail" => new(BiliCollectionKind.Season, sid, owner),
                "seriesdetail" => new(BiliCollectionKind.Series, sid, owner),
                _ => null
            };
        }
        return null;
    }

    private static long? PositiveId(string? input) =>
        long.TryParse(input, NumberStyles.None, CultureInfo.InvariantCulture, out var id) && id > 0 ? id : null;

    public static string SafeName(string name)
    {
        var invalid = Path.GetInvalidFileNameChars().Concat("<>:\"/\\|?*").ToHashSet();
        var safe = new string(name.Select(c => invalid.Contains(c) || char.IsControl(c) ? '_' : c).ToArray()).Trim().TrimEnd('.');
        if (safe.Length > 100) safe = safe[..100];
        return string.IsNullOrWhiteSpace(safe) ? "video" : safe;
    }
}

public enum BiliCollectionKind { Favorites, Season, Series, Submissions }

public sealed record BiliCollectionLink(BiliCollectionKind Kind, long Id, long Owner = 0)
{
    public string Canonical => Kind switch
    {
        BiliCollectionKind.Favorites when Owner > 0 =>
            FormattableString.Invariant($"https://space.bilibili.com/{Owner}/favlist?fid={Id}"),
        BiliCollectionKind.Favorites => FormattableString.Invariant($"https://www.bilibili.com/medialist/detail/ml{Id}"),
        BiliCollectionKind.Season => FormattableString.Invariant($"https://space.bilibili.com/{Owner}/lists/{Id}?type=season"),
        BiliCollectionKind.Series => FormattableString.Invariant($"https://space.bilibili.com/{Owner}/lists/{Id}?type=series"),
        _ => FormattableString.Invariant($"https://space.bilibili.com/{Owner}/video")
    };

    internal string Key => Kind switch
    {
        BiliCollectionKind.Favorites => FormattableString.Invariant($"bili:favorites:{Id}"),
        BiliCollectionKind.Season => FormattableString.Invariant($"bili:season:{Id}"),
        BiliCollectionKind.Series => FormattableString.Invariant($"bili:series:{Id}"),
        _ => FormattableString.Invariant($"bili:submissions:{Id}")
    };
}
