using System.Globalization;
using System.Text.Json;

namespace BiliDownload.Core;

public sealed partial class BiliClient
{
    private const string BiliApiHost = "https://api.bilibili.com";
    private const int FavoritePageSize = 20;
    private const int SpacePageSize = 30;

    public async Task<MediaCatalog> PageAsync(PlaylistCursor cursor, CancellationToken ct = default)
    {
        var link = cursor.BiliCollection ?? throw new ArgumentException("Missing Bili collection.", nameof(cursor));
        var page = cursor.Start;
        ArgumentOutOfRangeException.ThrowIfLessThan(page, 1);
        var referer = new Uri(link.Canonical);
        var (rows, title, hasMore) = link.Kind switch
        {
            BiliCollectionKind.Favorites => await FavoritePageAsync(link, page, referer, ct),
            BiliCollectionKind.Season => await SeasonPageAsync(link, page, referer, ct),
            BiliCollectionKind.Series => await SeriesPageAsync(link, page, cursor.CollectionTitle, referer, ct),
            BiliCollectionKind.Submissions => await SubmissionsPageAsync(link, page, referer, ct),
            _ => throw new ArgumentOutOfRangeException(nameof(cursor))
        };
        if (!string.IsNullOrWhiteSpace(cursor.CollectionTitle)) title = cursor.CollectionTitle;
        var ids = rows.Select(row => ArchiveVideoId(row, link.Kind == BiliCollectionKind.Favorites))
            .OfType<string>().Distinct(StringComparer.Ordinal).ToArray();

        using var slots = new SemaphoreSlim(3);
        var videos = await Task.WhenAll(ids.Select(async id =>
        {
            await slots.WaitAsync(ct);
            try
            {
                // Space and favorites rows may omit cid and all but the first part.
                var video = await FetchVideoAsync(id, ct);
                if (!video.TryGetProperty("pages", out var parts) || parts.ValueKind != JsonValueKind.Array)
                    return Array.Empty<MediaItem>();
                return ReadVideoCatalog(video, page: 0).Items.Where(item => item.Cid > 0 && item.Bvid.Length != 0)
                    .Select(item => item with { PlaylistId = cursor.Id, CollectionTitle = title }).ToArray();
            }
            catch (BiliException ex) when (ex.ApiCode is -404 or 62002 or 62004 || ex.HttpStatus == 404)
            {
                return Array.Empty<MediaItem>();
            }
            finally { slots.Release(); }
        }));
        var items = videos.SelectMany(video => video).DistinctBy(item => item.Id).ToArray();
        var more = hasMore && page < int.MaxValue ? cursor with { Start = page + 1, CollectionTitle = title } : null;
        return new(title, items, More: more);
    }

    private async Task<(JsonElement[] Rows, string Title, bool More)> FavoritePageAsync(BiliCollectionLink link,
        int page, Uri referer, CancellationToken ct)
    {
        JsonElement data;
        try
        {
            data = await ApiAsync(FormattableString.Invariant(
                $"{BiliApiHost}/x/v3/fav/resource/list?media_id={link.Id}&pn={page}&ps={FavoritePageSize}&platform=web"), referer, ct);
        }
        catch (BiliException ex) when (ex.ApiCode == -403 || ex.HttpStatus == 403)
        {
            throw new BiliException("此收藏夹未公开，请登录有权限的 B 站账号后重试。", BiliErrorKind.LoginRequired,
                ex.HttpStatus, ex.ApiCode);
        }
        var info = ObjectProperty(data, "info");
        var rows = CollectionRows(data, "medias");
        var title = TitleOrDefault(info.Str("title"), $"收藏夹 {link.Id}");
        var more = HasCollectionPage(data, page, FavoritePageSize, info.Num("media_count"), rows.Length);
        return (rows, title, more);
    }

    private async Task<(JsonElement[] Rows, string Title, bool More)> SeasonPageAsync(BiliCollectionLink link,
        int page, Uri referer, CancellationToken ct)
    {
        var data = await ApiAsync(FormattableString.Invariant(
            $"{BiliApiHost}/x/polymer/web-space/seasons_archives_list?mid={link.Owner}&season_id={link.Id}&page_num={page}&page_size={SpacePageSize}"), referer, ct);
        var meta = ObjectProperty(data, "meta");
        var pager = ObjectProperty(data, "page");
        var rows = CollectionRows(data, "archives");
        return (rows, TitleOrDefault(meta.Str("name"), $"合集 {link.Id}"),
            HasCollectionPage(data, page, PageSize(pager, "page_size", SpacePageSize),
                pager.Num("total") > 0 ? pager.Num("total") : meta.Num("total"), rows.Length));
    }

    private async Task<(JsonElement[] Rows, string Title, bool More)> SeriesPageAsync(BiliCollectionLink link,
        int page, string? knownTitle, Uri referer, CancellationToken ct)
    {
        var data = await ApiAsync(FormattableString.Invariant(
            $"{BiliApiHost}/x/series/archives?mid={link.Owner}&series_id={link.Id}&pn={page}&ps={SpacePageSize}"), referer, ct);
        var meta = ObjectProperty(data, "meta");
        var title = knownTitle ?? meta.Str("name");
        if (string.IsNullOrWhiteSpace(title))
        {
            try
            {
                var details = await ApiAsync(FormattableString.Invariant(
                    $"{BiliApiHost}/x/series/series?series_id={link.Id}"), referer, ct);
                title = ObjectProperty(details, "meta").Str("name");
            }
            catch (Exception ex) when (ex is BiliException or HttpRequestException or JsonException)
            {
                // The title is optional when the archive endpoint succeeds.
            }
        }
        var pager = ObjectProperty(data, "page");
        var rows = CollectionRows(data, "archives");
        return (rows, TitleOrDefault(title, $"系列 {link.Id}"),
            HasCollectionPage(data, page, PageSize(pager, "size", SpacePageSize), pager.Num("total"), rows.Length));
    }

    private async Task<(JsonElement[] Rows, string Title, bool More)> SubmissionsPageAsync(BiliCollectionLink link,
        int page, Uri referer, CancellationToken ct)
    {
        var url = await SignedApiUrlAsync("x/space/wbi/arc/search", new Dictionary<string, string>
        {
            ["mid"] = link.Owner.ToString(CultureInfo.InvariantCulture),
            ["pn"] = page.ToString(CultureInfo.InvariantCulture),
            ["ps"] = SpacePageSize.ToString(CultureInfo.InvariantCulture),
            ["order"] = "pubdate",
            ["tid"] = "0",
            ["keyword"] = "",
            ["platform"] = "web",
            ["order_avoided"] = "true",
            ["web_location"] = "333.1387",
            ["special_type"] = "",
            ["index"] = "0",
        }, ct);
        var data = await ApiAsync(url, referer, ct);
        var pager = ObjectProperty(data, "page");
        var rows = CollectionRows(ObjectProperty(data, "list"), "vlist");
        var author = rows.Select(row => row.Str("author")).FirstOrDefault(name => !string.IsNullOrWhiteSpace(name));
        var title = author != null ? $"{author}的投稿" : $"UP 主 {link.Owner} 的投稿";
        return (rows, title, HasCollectionPage(data, page, PageSize(pager, "ps", SpacePageSize), pager.Num("count"), rows.Length));
    }

    private static string? ArchiveVideoId(JsonElement row, bool isFavorite)
    {
        if (isFavorite && (row.Num("type") is not (0 or 2) || (row.Num("attr") & 1) != 0)) return null;
        var bvid = row.Str("bvid");
        if (!ValidBvid(bvid)) bvid = row.Str("bv_id");
        if (ValidBvid(bvid))
            return bvid;
        var aid = row.Num("aid");
        if (aid <= 0) aid = row.Num("id");
        return aid > 0 ? FormattableString.Invariant($"av{aid}") : null;
    }

    private static bool ValidBvid(string text) =>
        text.Length == 12 && text.StartsWith("BV", StringComparison.OrdinalIgnoreCase) && text.All(char.IsAsciiLetterOrDigit);

    private static int PageSize(JsonElement pager, string name, int fallback) =>
        pager.Num(name) is > 0 and <= int.MaxValue and var size ? (int)size : fallback;

    private static bool HasCollectionPage(JsonElement data, int page, int pageSize, long total, int rowCount)
    {
        if (rowCount == 0) return false;
        if (data.ValueKind == JsonValueKind.Object && data.TryGetProperty("has_more", out var flag))
        {
            if (flag.ValueKind is JsonValueKind.True or JsonValueKind.False) return flag.GetBoolean();
            if (flag.ValueKind == JsonValueKind.Number && flag.TryGetInt32(out var more)) return more != 0;
        }
        return total > 0 ? (long)page * pageSize < total : rowCount >= pageSize;
    }

    private static string TitleOrDefault(string title, string fallback) => string.IsNullOrWhiteSpace(title) ? fallback : title;

    private static JsonElement ObjectProperty(JsonElement source, string key) =>
        source.ValueKind == JsonValueKind.Object && source.TryGetProperty(key, out var value) && value.ValueKind == JsonValueKind.Object
            ? value : default;

    private static JsonElement[] CollectionRows(JsonElement source, string key) =>
        source.ValueKind == JsonValueKind.Object && source.TryGetProperty(key, out var rows) && rows.ValueKind == JsonValueKind.Array
            ? rows.EnumerateArray().ToArray() : [];
}
