using System.Globalization;
using System.Net;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text.Json;

namespace BiliDownload.Core;

/// <summary>网易云歌曲获取服务（供 DownloadQueue 与 MediaRouter 注入）。</summary>
public interface INeteaseService
{
    Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct = default);

    Task<NeteaseDownload> FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct, DownloadTransfer transfer) =>
        FetchSongAsync(item, quality, workDirectory, progress, ct);

    Task<string?> GetLyricsAsync(string songId, CancellationToken ct = default) => Task.FromResult<string?>(null);
}

public sealed record NeteaseDownload(string Path, AudioTrack Track, int Quality = 0);

public sealed record NeteaseAccount(string Nickname, long UserId, int VipType)
{
    public bool IsVip => VipType > 0;
}

public sealed record NeteaseQr(string Key, string Content);

public enum NeteaseQrState
{
    Waiting,
    Scanned,
    Confirmed,
    Expired,
    Failed,
    WebLoginRequired
}

public sealed record NeteaseQrPoll(NeteaseQrState State, string Message = "",
    string? CookieHeader = null, string? Nickname = null, long UserId = 0);

public enum NeteaseSearchKind { Song = 1, Album = 10, Artist = 100, Playlist = 1000 }

public sealed record NeteaseSearchCollection(string Id, string Title, string Subtitle, string Cover, string Url, int TrackCount);

public sealed record NeteaseSearchPage(IReadOnlyList<MediaItem> Songs, IReadOnlyList<NeteaseSearchCollection> Collections, int? NextOffset);

/// <summary>网易云音乐 Web API 客户端。协议参考 docs/netease-research.md §C。</summary>
public sealed class NeteaseClient : IDisposable, INeteaseService
{
    public const string UserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private const string MusicUrl = "https://music.163.com";
    private const string EapiUrl = "https://interface3.music.163.com";
    private const string MusicReferer = "https://music.163.com/";
    private const string PlaylistDetailUrl = MusicUrl + "/api/v6/playlist/detail";
    private const string PlaylistDetailWeapiUrl = MusicUrl + "/weapi/v6/playlist/detail";
    private const string SongDetailUrl = MusicUrl + "/weapi/v3/song/detail";
    private const string SearchUrl = MusicUrl + "/api/cloudsearch/pc";
    private const string AlbumDetailUrl = MusicUrl + "/weapi/v1/album/";
    private const string ArtistTopUrl = MusicUrl + "/api/artist/top/song?id=";
    private const string AccountUrl = MusicUrl + "/weapi/w/nuser/account/get";
    private const string QrKeyUrl = MusicUrl + "/weapi/login/qrcode/unikey";
    private const string QrLoginUrl = MusicUrl + "/weapi/login/qrcode/client/login";
    private const string QrWebLoginMessage = "网易云音乐要求在官方网页完成登录验证，请改用网页登录。";
    private const string PlayerUrlWeapi = MusicUrl + "/weapi/song/enhance/player/url";
    private const string PlayerUrlPlain = MusicUrl + "/api/song/enhance/player/url/v1";
    private const string CookieDomain = ".music.163.com";

    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(18);
    private static readonly TimeSpan DownloadTimeout = TimeSpan.FromSeconds(60);
    private const int DownloadRetries = 3;

    private readonly HttpClient _http;
    private readonly HttpClient _mediaHttp;
    private readonly Func<NetworkSettings>? _network;
    private readonly Dictionary<string, SongInfo> _cache = new(StringComparer.Ordinal);
    private readonly object _cacheLock = new();
    private sealed record Session(long Generation, CookieContainer Cookies, SessionState State = SessionState.Guest,
        string? Nickname = null, long UserId = 0)
    {
        public string Header => Cookies.GetCookieHeader(new Uri(MusicUrl)).Trim();
        public string Csrf => WeapiCrypto.CsrfToken(Header);
        public bool IsLoggedIn => State is SessionState.Saved or SessionState.Authenticated;
    }

    private readonly object _sessionLock = new();
    private volatile Session _session = new(0, new());

    public long SessionGeneration => _session.Generation;
    public CookieContainer Cookies => _session.Cookies;
    public SessionState SessionState => _session.State;
    public string? Nickname => _session.Nickname;
    public long UserId => _session.UserId;
    public bool IsLoggedIn => _session.IsLoggedIn;

    public NeteaseClient(HttpMessageHandler? handler = null, Func<NetworkSettings>? network = null)
    {
        _network = network;
        _http = new HttpClient(handler ?? NetworkSettings.CreateHandler(network,
            allowAutoRedirect: false, decompression: DecompressionMethods.All))
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
        // Range offsets describe the transferred file bytes. Leave media responses untouched.
        _mediaHttp = handler != null ? _http : new HttpClient(NetworkSettings.CreateHandler(network, allowAutoRedirect: false))
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
    }

    // ---------- 会话 ----------

    public void ClearNetworkCache()
    {
        lock (_cacheLock) _cache.Clear();
    }

    public void RestoreSession(string cookieHeader, string? nickname = null)
    {
        var filtered = NeteaseSession.FromCookieHeader(cookieHeader);
        var cookies = ParseCookies(filtered);
        var state = NeteaseSession.HasAuthCookie(filtered) ? SessionState.Saved : SessionState.Guest;
        lock (_sessionLock)
            _session = new(SessionGeneration + 1, cookies, state, string.IsNullOrWhiteSpace(nickname) ? null : nickname.Trim());
    }

    public string ExportCookieHeader() => _session.Header;

    public void ClearSession()
    {
        lock (_sessionLock) _session = new(SessionGeneration + 1, new());
    }

    /// <summary>在线验证候选会话并返回服务器更新后的 Cookie，始终保留当前登录。</summary>
    public async Task<(NeteaseAccount Account, string CookieHeader)?> VerifyCookieHeaderAsync(
        string cookieHeader, CancellationToken ct = default)
    {
        var candidate = new Session(SessionGeneration, ParseCookies(NeteaseSession.FromCookieHeader(cookieHeader)));
        var account = await RequestAccountAsync(candidate, ct);
        return account == null ? null : (account, candidate.Header);
    }

    /// <summary>仅在验证通过且期间没有切换账号时采用候选会话。</summary>
    public async Task<NeteaseAccount?> ValidateCookieHeaderAsync(string cookieHeader, CancellationToken ct = default)
    {
        var generation = SessionGeneration;
        if (await VerifyCookieHeaderAsync(cookieHeader, ct) is not { } verified) return null;
        var cookies = ParseCookies(verified.CookieHeader);
        lock (_sessionLock)
        {
            ct.ThrowIfCancellationRequested();
            EnsureCurrent(generation);
            _session = new(generation + 1, cookies, SessionState.Authenticated, verified.Account.Nickname, verified.Account.UserId);
        }
        return verified.Account;
    }

    public async Task<NeteaseAccount?> FetchAccountAsync(CancellationToken ct = default)
    {
        var session = _session;
        var account = await RequestAccountAsync(session, ct);
        lock (_sessionLock)
        {
            EnsureCurrent(session.Generation);
            _session = account != null
                ? session with { State = SessionState.Authenticated, Nickname = account.Nickname, UserId = account.UserId }
                : session with { State = NeteaseSession.HasAuthCookie(session.Header) ? SessionState.Expired : SessionState.Guest };
        }
        return account;
    }

    private void EnsureCurrent(long generation)
    {
        if (SessionGeneration != generation) throw new BiliException("网易云音乐登录状态已改变，请重试。");
    }

    private async Task<NeteaseAccount?> RequestAccountAsync(Session session, CancellationToken ct)
    {
        var data = new Dictionary<string, string> { ["csrf_token"] = session.Csrf };
        using var doc = await PostWeapiAsync(AccountUrl, data, session, ct);
        var root = doc.RootElement;
        if (root.TryGetProperty("account", out var account) && account.ValueKind == JsonValueKind.Object &&
            account.TryGetProperty("id", out var idNode) && idNode.ValueKind == JsonValueKind.Number)
        {
            var profile = root.TryGetProperty("profile", out var node) && node.ValueKind == JsonValueKind.Object ? node : account;
            var nickname = profile.Str("nickname");
            if (nickname.Length == 0) nickname = account.Str("userName");
            var userId = profile.Num("userId");
            if (userId <= 0) userId = (long)account.Num("id");
            var vip = (int)profile.Num("vipType");
            if (vip == 0) vip = (int)account.Num("vipType");
            return new NeteaseAccount(string.IsNullOrWhiteSpace(nickname) ? "网易云用户" : nickname.Trim(), userId, vip);
        }
        return null;
    }

    // ---------- 二维码登录 ----------

    public async Task<NeteaseQr> CreateQrLoginAsync(CancellationToken ct = default)
    {
        using var doc = await PostWeapiAsync(QrKeyUrl, QrLoginPayload(null), _session, ct);
        var root = doc.RootElement;
        if (QrRequiresWebLogin(root))
            throw new BiliException(QrWebLoginMessage, BiliErrorKind.NeteaseWebLoginRequired, apiCode: root.Num("code"));
        var key = root.Str("unikey");
        if (root.Num("code") != 200 || string.IsNullOrWhiteSpace(key))
            throw new BiliException("获取网易云音乐登录二维码失败，请稍后重试。", BiliErrorKind.RequestRestricted);
        return new NeteaseQr(key, MusicUrl + "/login?codekey=" + Uri.EscapeDataString(key));
    }

    public async Task<NeteaseQrPoll> PollQrLoginAsync(string key, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(key)) throw new ArgumentException("二维码 key 不能为空。", nameof(key));
        var session = _session;
        using var doc = await PostWeapiAsync(QrLoginUrl, QrLoginPayload(key), session, ct);
        EnsureCurrent(session.Generation);
        var root = doc.RootElement;
        if (QrRequiresWebLogin(root)) return new NeteaseQrPoll(NeteaseQrState.WebLoginRequired, QrWebLoginMessage);
        var code = (int)root.Num("code");
        return code switch
        {
            800 => new NeteaseQrPoll(NeteaseQrState.Expired, "二维码已过期，请重新获取。"),
            801 => new NeteaseQrPoll(NeteaseQrState.Waiting, "请使用网易云音乐 App 扫码登录。"),
            802 => new NeteaseQrPoll(NeteaseQrState.Scanned, "已扫码，请在手机上确认登录。"),
            803 => ConfirmedPoll(root, session),
            _ => new NeteaseQrPoll(NeteaseQrState.Failed,
                root.Str("message", root.Str("msg", "登录失败，请重试。")))
        };
    }

    internal static string QrLoginPayload(string? key) => key == null
        ? JsonSerializer.Serialize(new { type = 1, noCheckToken = true })
        : JsonSerializer.Serialize(new { key, type = 1, noCheckToken = true });

    private static bool QrRequiresWebLogin(JsonElement root)
    {
        static bool PromptsForOtherLogin(string message) => message.Contains("请切换", StringComparison.Ordinal) ||
            (message.Contains("升级", StringComparison.Ordinal) && message.Contains("版本", StringComparison.Ordinal));

        return root.Num("code") == 8821 || PromptsForOtherLogin(root.Str("message")) || PromptsForOtherLogin(root.Str("msg"));
    }

    private static NeteaseQrPoll ConfirmedPoll(JsonElement root, Session session)
    {
        var merged = NeteaseSession.Merge(session.Header, root.Str("cookie"));
        var nickname = root.Str("nickname");
        var userId = root.Num("userId");
        return new NeteaseQrPoll(NeteaseQrState.Confirmed, "登录成功。", merged,
            nickname.Length > 0 ? nickname : null, userId > 0 ? userId : 0);
    }

    // ---------- 链接解析 ----------

    public async Task<string> ExpandShortLinkAsync(string url, CancellationToken ct = default)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri) || !NeteaseLink.IsShort(uri)) return url;
        var session = _session;
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(RequestTimeout);
        try
        {
            var seen = new HashSet<string>(StringComparer.Ordinal);
            for (var hop = 0; hop < 6 && NeteaseLink.IsShort(uri); hop++)
            {
                if (uri.Scheme == "http") uri = new UriBuilder(uri) { Scheme = "https", Port = -1 }.Uri;
                if (!seen.Add(uri.AbsoluteUri)) break;
                using var request = NewRequest(HttpMethod.Get, uri.AbsoluteUri, session);
                using var response = await SendAsync(_http, request, session, cts.Token);
                if (!BiliMediaCdn.IsRedirect(response.StatusCode) || response.Headers.Location is not { } location ||
                    !Uri.TryCreate(uri, location, out var target) || NeteaseLink.Parse(target) is not { } link) break;
                if (!link.Short) return target.AbsoluteUri;
                uri = target;
            }
            return url;
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new BiliException("展开网易云短链接超时，请稍后重试。", BiliErrorKind.RequestRestricted);
        }
        catch (HttpRequestException)
        {
            throw new BiliException("展开网易云短链接失败，请稍后重试。", BiliErrorKind.RequestRestricted);
        }
    }

    private async Task<List<NeteaseLink>> ExtractLinksAsync(string input, CancellationToken ct)
    {
        var result = new List<NeteaseLink>();
        var seen = new HashSet<string>(StringComparer.Ordinal);
        foreach (var uri in LinkParser.ExtractSupported(input))
        {
            if (NeteaseLink.IsShort(uri))
            {
                var expanded = await ExpandShortLinkAsync(uri.AbsoluteUri, ct);
                if (Uri.TryCreate(expanded, UriKind.Absolute, out var target) &&
                    NeteaseLink.Parse(target) is { } shortLink && shortLink.HasTarget) Add(shortLink);
                continue;
            }
            if (NeteaseLink.Parse(uri) is { HasTarget: true } link) Add(link);
        }
        if (result.Count == 0)
        {
            var trimmed = input.Trim();
            if (trimmed.Length is > 0 and <= 20 && trimmed.All(char.IsAsciiDigit) && long.TryParse(trimmed, out _))
                Add(new NeteaseLink(SongId: trimmed));
        }
        return result;

        void Add(NeteaseLink link)
        {
            var key = link.SongId ?? link.AlbumId ?? link.PlaylistId ?? link.ArtistId ?? "";
            if (key.Length > 0 && seen.Add(key)) result.Add(link);
        }
    }

    /// <summary>解析网易云链接或 share 文本，返回歌曲 / 专辑 / 歌单 / 歌手目录。</summary>
    public async Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default)
    {
        var links = await ExtractLinksAsync(input, ct);
        if (links.Count == 0)
            throw new BiliException("无法识别网易云音乐链接，请粘贴歌曲、专辑、歌单或歌手链接。", BiliErrorKind.Unknown);
        var catalogs = new List<MediaCatalog>();
        foreach (var link in links)
        {
            var catalog = await ResolveLinkAsync(link, ct);
            if (catalog != null) catalogs.Add(catalog);
        }
        if (catalogs.Count == 0) throw new BiliException("没有找到可下载的歌曲。", BiliErrorKind.Unknown);
        return catalogs;
    }

    private async Task<MediaCatalog?> ResolveLinkAsync(NeteaseLink link, CancellationToken ct)
    {
        if (link.SongId != null)
        {
            var songs = await FetchSongDetailsAsync([link.SongId], ct);
            var song = songs.FirstOrDefault(s => s.Available);
            if (song == null) return null;
            return new MediaCatalog(song.Name, [ToItem(song, 1, 1, null)], TargetItemId: "ne:" + song.Id);
        }
        if (link.PlaylistId != null)
        {
            var (title, songs) = await FetchPlaylistAsync(link.PlaylistId, ct);
            var items = songs.Where(s => s.Available).ToArray();
            if (items.Length == 0) return null;
            var playlistKey = "ne:playlist:" + link.PlaylistId;
            var collectionTitle = string.IsNullOrWhiteSpace(title) ? null : title;
            return new MediaCatalog(collectionTitle ?? "网易云歌单",
                items.Select((s, i) => ToItem(s, i + 1, items.Length, playlistKey, collectionTitle)).ToArray());
        }
        if (link.AlbumId != null)
        {
            var (title, songs) = await FetchAlbumAsync(link.AlbumId, ct);
            var items = songs.Where(s => s.Available).ToArray();
            if (items.Length == 0) return null;
            var albumKey = "ne:album:" + link.AlbumId;
            var collectionTitle = string.IsNullOrWhiteSpace(title)
                ? items.Select(s => s.Album).FirstOrDefault(album => !string.IsNullOrWhiteSpace(album)) : title;
            return new MediaCatalog(collectionTitle ?? "网易云专辑",
                items.Select((s, i) => ToItem(s, i + 1, items.Length, albumKey, collectionTitle)).ToArray());
        }
        if (link.ArtistId != null)
        {
            var (title, songs) = await FetchArtistAsync(link.ArtistId, ct);
            var items = songs.Where(s => s.Available).ToArray();
            if (items.Length == 0) return null;
            var artistKey = "ne:artist:" + link.ArtistId;
            return new MediaCatalog(title,
                items.Select((s, i) => ToItem(s, i + 1, items.Length, artistKey)).ToArray());
        }
        return null;
    }

    public Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) =>
        Task.FromResult(NeteaseQuality.Variants(item));

    public async Task<NeteaseSearchPage> SearchAsync(string query, NeteaseSearchKind kind, int offset = 0, int limit = 30,
        CancellationToken ct = default)
    {
        var (rowsKey, countKey) = kind switch
        {
            NeteaseSearchKind.Song => ("songs", "songCount"),
            NeteaseSearchKind.Album => ("albums", "albumCount"),
            NeteaseSearchKind.Artist => ("artists", "artistCount"),
            NeteaseSearchKind.Playlist => ("playlists", "playlistCount"),
            _ => throw new ArgumentOutOfRangeException(nameof(kind))
        };
        ArgumentOutOfRangeException.ThrowIfNegative(offset);
        ArgumentOutOfRangeException.ThrowIfLessThan(limit, 1);
        ArgumentOutOfRangeException.ThrowIfGreaterThan(limit, 100);
        var keyword = query.Trim();
        if (keyword.Length == 0) return new([], [], null);

        using var document = await PostFormJsonAsync(SearchUrl, new Dictionary<string, string>
        {
            ["s"] = keyword,
            ["type"] = ((int)kind).ToString(CultureInfo.InvariantCulture),
            ["offset"] = offset.ToString(CultureInfo.InvariantCulture),
            ["limit"] = limit.ToString(CultureInfo.InvariantCulture)
        }, _session, ct);
        var root = document.RootElement;
        if (root.Num("code") != 200)
            throw new BiliException("网易云搜索失败，请稍后重试。", BiliErrorKind.RequestRestricted);
        if (!root.TryGetProperty("result", out var result) || result.ValueKind != JsonValueKind.Object ||
            !result.TryGetProperty(rowsKey, out var rows) || rows.ValueKind != JsonValueKind.Array)
            return new([], [], null);

        var songs = new List<MediaItem>();
        var collections = new List<NeteaseSearchCollection>();
        var index = (long)offset;
        foreach (var row in rows.EnumerateArray())
        {
            index++;
            if (kind == NeteaseSearchKind.Song)
            {
                if (TryParseSong(row) is not { Available: true } song) continue;
                if (row.TryGetProperty("privilege", out var privilege) && ReadPlaybackCap(privilege) is > 0 and var cap)
                    song = song with { MaxBitrate = cap };
                songs.Add(ToItem(song, (int)Math.Min(index, int.MaxValue), 1, null));
            }
            else if (ReadSearchCollection(row, kind) is { } collection)
            {
                collections.Add(collection);
            }
        }

        var received = rows.GetArrayLength();
        var nextOffset = (long)offset + received;
        var hasMore = ReadSearchFlag(result, "hasMore") ?? ReadSearchFlag(result, "more") ??
            (result.Num(countKey) is > 0 and var count ? nextOffset < count : received >= limit);
        return new(songs, collections, received > 0 && nextOffset <= int.MaxValue && hasMore ? (int)nextOffset : null);
    }

    private static bool? ReadSearchFlag(JsonElement result, string name) =>
        result.TryGetProperty(name, out var flag) && flag.ValueKind is JsonValueKind.True or JsonValueKind.False
            ? flag.GetBoolean() : null;

    private static int ReadPlaybackCap(JsonElement privilege)
    {
        var level = NeteaseQuality.CodeForLevel(privilege.Str("plLevel"));
        if (level > 0) return level * 1000;
        if (privilege.Num("pl") is > 0 and <= int.MaxValue and var playable) return (int)playable;
        level = NeteaseQuality.CodeForLevel(privilege.Str("maxBrLevel"));
        if (level > 0) return level * 1000;
        return privilege.Num("maxbr") is > 0 and <= int.MaxValue and var maximum ? (int)maximum : 0;
    }

    private static NeteaseSearchCollection? ReadSearchCollection(JsonElement row, NeteaseSearchKind kind)
    {
        if (row.ValueKind != JsonValueKind.Object) return null;
        var id = ReadId(row, "id");
        var title = row.Str("name").Trim();
        if (!long.TryParse(id, NumberStyles.None, CultureInfo.InvariantCulture, out var numericId) || numericId <= 0 ||
            title.Length == 0) return null;
        if (kind == NeteaseSearchKind.Artist)
        {
            var alias = string.Join(" / ", row.StringArray("alias").Where(name => !string.IsNullOrWhiteSpace(name)));
            var picture = row.Str("picUrl");
            if (string.IsNullOrWhiteSpace(picture)) picture = row.Str("img1v1Url");
            var songCount = row.Num("musicSize");
            if (songCount <= 0) songCount = row.Num("trackCount");
            return new(id, title, alias, NormalizeCover(picture), MusicUrl + "/artist?id=" + id,
                (int)Math.Clamp(songCount, 0, int.MaxValue));
        }
        var album = kind == NeteaseSearchKind.Album;
        var subtitle = "";
        if (row.TryGetProperty(album ? "artist" : "creator", out var owner))
            subtitle = album ? owner.Str("name") : owner.Str("nickname");
        if (album && subtitle.Length == 0 && row.TryGetProperty("artists", out var artists) && artists.ValueKind == JsonValueKind.Array)
            subtitle = string.Join(" / ", artists.EnumerateArray().Select(artist => artist.Str("name")).Where(name => name.Length > 0));
        var cover = NormalizeCover(row.Str(album ? "picUrl" : "coverImgUrl"));
        var count = Math.Clamp(row.Num(album ? "size" : "trackCount"), 0, int.MaxValue);
        return new(id, title, subtitle, cover, MusicUrl + (album ? "/album?id=" : "/playlist?id=") + id, (int)count);
    }

    // ---------- 元数据请求 ----------

    private async Task<(string Title, IReadOnlyList<SongInfo> Songs)> FetchPlaylistAsync(string id, CancellationToken ct)
    {
        var session = _session;
        JsonDocument doc;
        try
        {
            doc = await PostFormJsonAsync(PlaylistDetailUrl,
                new Dictionary<string, string> { ["id"] = id, ["n"] = "100000", ["s"] = "8" }, session, ct);
        }
        catch (BiliException ex) when (ex.Kind != BiliErrorKind.NeteaseSession)
        {
            doc = await PostWeapiAsync(PlaylistDetailWeapiUrl,
                new Dictionary<string, string> { ["id"] = id, ["n"] = "100000", ["s"] = "8", ["csrf_token"] = session.Csrf }, session, ct);
        }
        using (doc)
        {
        var root = doc.RootElement;
        var playlist = root.TryGetProperty("playlist", out var node) && node.ValueKind == JsonValueKind.Object ? node : root;
        var title = playlist.Str("name");
        var ids = new List<string>();
        if (playlist.TryGetProperty("trackIds", out var trackIds) && trackIds.ValueKind == JsonValueKind.Array)
            foreach (var item in trackIds.EnumerateArray())
            {
                var trackId = item.ValueKind == JsonValueKind.Number ? item.GetRawText() : ReadId(item, "id");
                if (trackId.Length > 0) ids.Add(trackId);
            }
        var songs = new List<SongInfo>();
        if (playlist.TryGetProperty("tracks", out var tracks) && tracks.ValueKind == JsonValueKind.Array)
            foreach (var item in tracks.EnumerateArray())
                if (TryParseSong(item) is { } song) songs.Add(song);
        var known = songs.Select(s => s.Id).ToHashSet(StringComparer.Ordinal);
        var missing = ids.Where(trackId => !known.Contains(trackId)).Distinct().ToArray();
        if (missing.Length > 0) songs.AddRange(await FetchSongDetailsAsync(missing, ct));
        if (ids.Count > 0)
        {
            var map = songs.GroupBy(s => s.Id).ToDictionary(g => g.Key, g => g.First(), StringComparer.Ordinal);
            songs = ids.Select(trackId => map.TryGetValue(trackId, out var song) ? song : null)
                .OfType<SongInfo>().ToList();
        }
        return (title, songs);
        }
    }

    private async Task<(string Title, IReadOnlyList<SongInfo> Songs)> FetchAlbumAsync(string id, CancellationToken ct)
    {
        var session = _session;
        using var doc = await PostWeapiAsync(AlbumDetailUrl + id,
            new Dictionary<string, string> { ["csrf_token"] = session.Csrf }, session, ct);
        var root = doc.RootElement;
        var album = root.TryGetProperty("album", out var node) && node.ValueKind == JsonValueKind.Object ? node : root;
        var title = album.Str("name");
        var songs = new List<SongInfo>();
        if (root.TryGetProperty("songs", out var array) && array.ValueKind == JsonValueKind.Array)
            foreach (var item in array.EnumerateArray())
                if (TryParseSong(item) is { } song) songs.Add(song);
        return (title, songs);
    }

    private async Task<(string Title, IReadOnlyList<SongInfo> Songs)> FetchArtistAsync(string id, CancellationToken ct)
    {
        using var doc = await GetJsonAsync(ArtistTopUrl + id, _session, ct);
        var root = doc.RootElement;
        var title = root.TryGetProperty("artist", out var artistNode) && artistNode.ValueKind == JsonValueKind.Object
            ? artistNode.Str("name")
            : root.Str("artist");
        var songs = new List<SongInfo>();
        if (root.TryGetProperty("songs", out var array) && array.ValueKind == JsonValueKind.Array)
            foreach (var item in array.EnumerateArray())
                if (TryParseSong(item) is { } song) songs.Add(song);
        if (title.Length == 0) title = songs.FirstOrDefault(s => s.Artist != "未知歌手")?.Artist ?? "网易云歌手";
        return (title, songs);
    }

    private async Task<IReadOnlyList<SongInfo>> FetchSongDetailsAsync(IReadOnlyList<string> ids, CancellationToken ct)
    {
        var result = new List<SongInfo>();
        for (var offset = 0; offset < ids.Count; offset += 500)
        {
            if (offset == 0 && ids.Count == 1 && TryReadCache(ids[0]) is { } cached)
            {
                result.Add(cached);
                continue;
            }
            var batch = ids.Skip(offset).Take(500).Select(id => new { id }).ToArray();
            var json = JsonSerializer.Serialize(batch);
            var session = _session;
            using var doc = await PostWeapiAsync(SongDetailUrl,
                new Dictionary<string, string> { ["c"] = json, ["csrf_token"] = session.Csrf }, session, ct);
            var root = doc.RootElement;
            if (root.TryGetProperty("songs", out var songs) && songs.ValueKind == JsonValueKind.Array)
                foreach (var item in songs.EnumerateArray())
                    if (TryParseSong(item) is { } song)
                    {
                        result.Add(song);
                        CacheSong(song);
                    }
        }
        return result;
    }

    private SongInfo? TryReadCache(string id)
    {
        lock (_cacheLock) return _cache.TryGetValue(id, out var song) ? song : null;
    }

    private void CacheSong(SongInfo song)
    {
        lock (_cacheLock)
        {
            if (_cache.Count >= 500) _cache.Clear();
            _cache[song.Id] = song;
        }
    }

    private static string ReadId(JsonElement node, string property)
    {
        if (node.ValueKind != JsonValueKind.Object || !node.TryGetProperty(property, out var value)) return "";
        return value.ValueKind switch
        {
            JsonValueKind.Number => value.GetRawText(),
            JsonValueKind.String => value.GetString()?.Trim() ?? "",
            _ => ""
        };
    }

    private static SongInfo? TryParseSong(JsonElement song)
    {
        if (song.ValueKind != JsonValueKind.Object) return null;
        var id = ReadId(song, "id");
        if (id.Length == 0) id = ReadId(song, "songId");
        if (id.Length == 0) return null;
        var name = song.Str("name", song.Str("title"));
        var artists = new List<string>();
        foreach (var key in new[] { "ar", "artists" })
            if (song.TryGetProperty(key, out var node) && node.ValueKind == JsonValueKind.Array)
                foreach (var item in node.EnumerateArray())
                {
                    var artistName = item.ValueKind == JsonValueKind.Object ? item.Str("name") : "";
                    if (artistName.Length > 0 && !artists.Contains(artistName, StringComparer.Ordinal)) artists.Add(artistName);
                }
        if (artists.Count == 0) artists.Add("未知歌手");
        var albumName = "";
        var coverUrl = "";
        foreach (var key in new[] { "al", "album" })
            if (song.TryGetProperty(key, out var node) && node.ValueKind == JsonValueKind.Object)
            {
                if (albumName.Length == 0) albumName = node.Str("name");
                if (coverUrl.Length == 0) coverUrl = node.Str("picUrl");
            }
        var duration = (int)song.Num("dt");
        if (duration <= 0) duration = (int)song.Num("duration");
        var fee = (int)song.Num("fee");
        var maxBitrate = 0;
        foreach (var key in new[] { "sq", "hr", "h", "m", "l" })
            if (song.TryGetProperty(key, out var quality) && quality.ValueKind == JsonValueKind.Object)
            {
                var bitrate = (int)quality.Num("br");
                if (bitrate > maxBitrate) maxBitrate = bitrate;
            }
        if (song.TryGetProperty("privilege", out var privilege) && privilege.ValueKind == JsonValueKind.Object)
        {
            var playable = (int)privilege.Num("pl");
            if (playable > maxBitrate) maxBitrate = playable;
            var maximum = (int)privilege.Num("maxbr");
            if (maximum > maxBitrate) maxBitrate = maximum;
            if (maxBitrate == 0)
            {
                var levelCode = NeteaseQuality.CodeForLevel(privilege.Str("maxBrLevel"));
                if (levelCode > 0) maxBitrate = levelCode * 1000;
            }
        }
        var available = true;
        if (song.TryGetProperty("st", out var status) && status.ValueKind == JsonValueKind.Number && status.GetInt64() < 0)
            available = false;
        if (song.TryGetProperty("privilege", out var privilegeStatus) && privilegeStatus.ValueKind == JsonValueKind.Object &&
            privilegeStatus.TryGetProperty("st", out var privilegeSt) && privilegeSt.ValueKind == JsonValueKind.Number &&
            privilegeSt.GetInt64() < 0)
            available = false;
        return new SongInfo(id, name.Length > 0 ? name : "未知歌曲", string.Join(" / ", artists), albumName,
            NormalizeCover(coverUrl), duration, maxBitrate, fee, available);
    }

    private static string NormalizeCover(string url)
    {
        if (url.Length == 0) return "";
        var result = url.StartsWith("http://", StringComparison.OrdinalIgnoreCase)
            ? "https://" + url[7..]
            : url;
        if (!result.Contains("param=", StringComparison.Ordinal))
            result += result.Contains('?') ? "&param=500y500" : "?param=500y500";
        return result;
    }

    private static MediaItem ToItem(SongInfo song, int index, int count, string? playlistId, string? collectionTitle = null) => new(
        Id: "ne:" + song.Id,
        Title: song.Name,
        PartTitle: song.Artist,
        Cover: song.CoverUrl,
        Kind: MediaKind.Video,
        Aid: 0,
        Bvid: "",
        Cid: 0,
        EpisodeId: 0,
        Index: index,
        PageUrl: MusicUrl + "/song?id=" + song.Id,
        PartCount: count,
        YoutubeId: null,
        PlaylistId: playlistId,
        Music: true,
        X: null,
        Netease: new NeteaseSong(song.Id, song.Artist, song.Album, song.CoverUrl,
            song.DurationMs, song.MaxBitrate, song.Fee),
        CollectionTitle: collectionTitle);

    // ---------- 下载 ----------

    /// <summary>获取原文歌词和翻译，返回可直接保存的 LRC。</summary>
    public async Task<string?> GetLyricsAsync(string songId, CancellationToken ct = default)
    {
        if (string.IsNullOrEmpty(songId) || songId.Any(value => value is < '0' or > '9')) return null;

        using var document = await GetJsonAsync(MusicUrl + "/api/song/lyric?id=" + songId + "&lv=1&tv=-1", _session, ct);
        var root = document.RootElement;
        if (root.ValueKind != JsonValueKind.Object) return null;
        var code = root.Num("code");
        if (code is not (0 or 200)) throw new BiliException($"网易云音乐请求失败（code {code}），请稍后重试。");
        if (root.Num("nolyric") != 0 || root.Num("uncollected") != 0) return null;

        var original = root.TryGetProperty("lrc", out var lrc) ? lrc.Str("lyric") : null;
        if (string.IsNullOrWhiteSpace(original)) return null;
        var translation = root.TryGetProperty("tlyric", out var tlyric) ? tlyric.Str("lyric") : null;
        return NeteaseLyrics.Merge(original, translation);
    }

    public async Task<NeteaseDownload> FetchAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress = null, CancellationToken ct = default, DownloadTransfer? transfer = null)
    {
        var song = item.Netease ?? throw new BiliException("该条目不是网易云音乐歌曲。", BiliErrorKind.Unknown);
        if (string.IsNullOrWhiteSpace(workDirectory)) throw new ArgumentException("下载目录不能为空。", nameof(workDirectory));
        var requested = NeteaseQuality.LevelFor(quality);
        var candidates = NeteaseQuality.Levels
            .Where(level => level.Bitrate <= requested.Bitrate)
            .OrderByDescending(level => level.Bitrate)
            .ToList();
        if (candidates.Count == 0) candidates.Add(NeteaseQuality.Standard);
        UrlResult? result = null;
        var attempted = requested;
        var sawTrial = false;
        var session = _session;
        BiliException? firstError = null;
        foreach (var level in candidates)
        {
            UrlResult? attempt;
            try
            {
                attempt = await TryFetchUrlAsync(song, level, session, ct);
            }
            catch (BiliException ex) when (ex.Kind != BiliErrorKind.NeteaseSession)
            {
                firstError ??= ex;
                continue;
            }
            if (attempt == null) continue;
            if (attempt.Trial)
            {
                sawTrial = true;
                continue;
            }
            if (attempt.Url.Length > 0)
            {
                result = attempt;
                attempted = level;
                break;
            }
        }
        if (result == null)
        {
            if (sawTrial)
                throw new BiliException("网易云会员专享，当前仅可试听，请登录有会员的账号或选择更低音质。", BiliErrorKind.NeteaseVip);
            if (!session.IsLoggedIn)
                throw new BiliException("该歌曲需要登录网易云音乐账号，请登录后重试。", BiliErrorKind.NeteaseSession);
            throw song.Fee switch
            {
                1 => new BiliException("该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。", BiliErrorKind.NeteaseVip),
                4 => new BiliException("该歌曲需要购买专辑后才能下载。", BiliErrorKind.NeteaseVip),
                8 => new BiliException("该歌曲仅提供低音质版本，请选择更低音质。", BiliErrorKind.NeteaseVip),
                _ => firstError ?? new BiliException("该歌曲暂时无法下载（可能因版权限制或下架）。", BiliErrorKind.Unknown)
            };
        }
        var bitrate = result.Br > 0 ? (int)Math.Round(result.Br / 1000d) : 0;
        var actualQuality = NeteaseQuality.ActualCode(result.Level, bitrate,
            result.Type.Length > 0 ? result.Type : attempted.Container, attempted.Code);
        var actualLevel = result.Level.Length > 0 ? result.Level : NeteaseQuality.LevelFor(actualQuality).Level;
        var extension = ResolveExtension(result, actualQuality);
        Directory.CreateDirectory(workDirectory);
        var path = Path.Combine(workDirectory, "song" + extension);
        var url = result.Url.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ? "https://" + result.Url[7..] : result.Url;
        var source = new DownloadSource(song.SongId, actualLevel,
            extension, result.Br, result.Size, result.Md5);
        await DownloadAsync(url, path, source, progress, session, ct, transfer);
        path = await DecodeEncryptedAsync(path, ct);
        var fileInfo = new FileInfo(path);
        var bytes = fileInfo.Length;
        var codec = NcmDecoder.CodecFromExtension(Path.GetExtension(path));
        var seconds = song.DurationMs > 0 ? song.DurationMs / 1000d : 0;
        var track = new AudioTrack(
            Id: $"{item.Id}-{actualLevel}",
            Codec: codec,
            Bitrate: bitrate > 0 ? bitrate : NeteaseQuality.LevelFor(actualQuality).Bitrate,
            Language: "zh",
            Channels: 2,
            Duration: seconds,
            Mixed: false,
            DownloadBytes: bytes,
            AudioBytes: bytes,
            Tags: new MusicTags(item.Title, song.Artist, song.Album, song.CoverUrl),
            Container: Path.GetExtension(path).TrimStart('.'),
            Drc: false);
        return new NeteaseDownload(path, track, actualQuality);
    }

    async Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct) =>
        await FetchAsync(item, quality, workDirectory, progress, ct);

    Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct, DownloadTransfer transfer) =>
        FetchAsync(item, quality, workDirectory, progress, ct, transfer);

    private sealed record UrlResult(string Url, long Size, int Br, string Type, string Level, int Code, bool Trial, string Md5);

    private async Task<UrlResult?> TryFetchUrlAsync(NeteaseSong song, NeteaseQualityLevel level, Session session, CancellationToken ct)
    {
        var errors = new List<BiliException>();
        UrlResult? last = null;
        if (session.IsLoggedIn)
        {
            try
            {
                var header = $"{{\"os\":\"pc\",\"appver\":\"\",\"osver\":\"\",\"deviceId\":\"{RandomHex(8)}\",\"requestId\":\"{RandomHex(8)}\"}}";
                var json = $"{{\"ids\":\"[{song.SongId}]\",\"level\":\"{level.Level}\",\"encodeType\":\"{level.EncodeType}\",\"header\":{header}}}";
                using var doc = await PostEapiAsync("/eapi/song/enhance/player/url/v1", json, session, ct);
                var eapiResult = ParseUrlResponse(doc.RootElement);
                if (!string.IsNullOrEmpty(eapiResult?.Url) && !eapiResult.Trial) return eapiResult;
                last = eapiResult ?? last;
            }
            catch (BiliException ex) when (ex.Kind != BiliErrorKind.NeteaseSession) { errors.Add(ex); }
        }
        try
        {
            var json = $"{{\"ids\":\"[{song.SongId}]\",\"br\":{level.Bitrate * 1000}}}";
            using var doc = await PostWeapiAsync(PlayerUrlWeapi, json, session, ct);
            var weapiResult = ParseUrlResponse(doc.RootElement);
            if (!string.IsNullOrEmpty(weapiResult?.Url) && !weapiResult.Trial) return weapiResult;
            last = weapiResult ?? last;
        }
        catch (BiliException ex) when (ex.Kind != BiliErrorKind.NeteaseSession) { errors.Add(ex); }
        try
        {
            var url = $"{PlayerUrlPlain}?ids=%5B{song.SongId}%5D&level={level.Level}&encodeType={level.EncodeType}";
            using var doc = await GetJsonAsync(url, session, ct);
            var plainResult = ParseUrlResponse(doc.RootElement);
            if (!string.IsNullOrEmpty(plainResult?.Url) && !plainResult.Trial) return plainResult;
            last = plainResult ?? last;
        }
        catch (BiliException ex) when (ex.Kind != BiliErrorKind.NeteaseSession) { errors.Add(ex); }
        if (last != null) return last;
        if (errors.Count > 0) throw errors[0];
        return null;
    }

    private static UrlResult? ParseUrlResponse(JsonElement root)
    {
        if (!root.TryGetProperty("data", out var data) || data.ValueKind != JsonValueKind.Array || data.GetArrayLength() == 0)
            return null;
        var node = data[0];
        if (node.ValueKind != JsonValueKind.Object) return null;
        var trial = node.TryGetProperty("freeTrialInfo", out var freeTrial) && freeTrial.ValueKind == JsonValueKind.Object;
        var md5 = node.Str("md5");
        return new UrlResult(
            node.Str("url"),
            node.Num("size"),
            (int)node.Num("br"),
            node.Str("type", node.Str("encodeType")),
            node.Str("level"),
            (int)node.Num("code"),
            trial,
            md5.Length == 32 && md5.All(char.IsAsciiHexDigit) ? md5.ToLowerInvariant() : "");
    }

    private static string ResolveExtension(UrlResult result, int quality)
    {
        var type = result.Type.ToLowerInvariant();
        if (type is "mp3" or "flac" or "wav" or "m4a" or "aac" or "ogg" or "ape") return "." + type;
        return NeteaseQuality.ExtensionFor(quality);
    }

    private sealed record DownloadSource(string SongId, string Level, string Extension, int Bitrate, long Size, string Md5);
    private sealed record DownloadCheckpoint(DownloadSource Source, string? ETag, DateTimeOffset? Modified, long? Total);
    private enum DownloadPartResult { Complete, Continue, Reset }

    private async Task DownloadAsync(string url, string path, DownloadSource source,
        Action<double>? progress, Session session, CancellationToken ct, DownloadTransfer? transfer)
    {
        var partial = path + ".part";
        var metadata = partial + ".json";
        var reset = false;
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                while (true)
                {
                    var part = await DownloadPartAsync(url, partial, metadata, source, progress, session, ct, transfer);
                    if (part == DownloadPartResult.Complete) break;
                    if (part == DownloadPartResult.Continue) continue;
                    File.Delete(metadata);
                    File.Delete(partial);
                    if (reset) throw new BiliException("音频服务器返回了无效的断点位置。", BiliErrorKind.RequestRestricted);
                    reset = true;
                }
                ct.ThrowIfCancellationRequested();
                File.Move(partial, path, true);
                File.Delete(metadata);
                progress?.Invoke(1d);
                return;
            }
            catch (OperationCanceledException) when (!ct.IsCancellationRequested)
            {
                if (attempt == DownloadRetries)
                    throw new BiliException("音频下载超时，请稍后重试。", BiliErrorKind.RequestRestricted);
            }
            catch (HttpRequestException ex)
            {
                ct.ThrowIfCancellationRequested();
                var status = (int?)ex.StatusCode;
                if (attempt == DownloadRetries || status is not (null or 408 or 429 or >= 500 and < 600))
                    throw new BiliException(status.HasValue ? $"音频下载失败（HTTP {status.Value}），请稍后重试。" :
                        "音频下载失败，请检查网络后重试。", BiliErrorKind.RequestRestricted, status);
            }
            await Task.Delay(TimeSpan.FromMilliseconds(500 << attempt), ct);
        }
    }

    private async Task<DownloadPartResult> DownloadPartAsync(string url, string partial, string metadata, DownloadSource key,
        Action<double>? progress, Session session, CancellationToken ct, DownloadTransfer? transfer)
    {
        DownloadCheckpoint? checkpoint = null;
        var offset = 0L;
        if (File.Exists(partial) && File.Exists(metadata) && new FileInfo(metadata).Length <= 64 * 1024)
        {
            try
            {
                checkpoint = JsonSerializer.Deserialize<DownloadCheckpoint>(await File.ReadAllTextAsync(metadata, ct));
                if (checkpoint?.Source == key)
                {
                    offset = new FileInfo(partial).Length;
                    if (checkpoint.Total is { } knownTotal && (key.Size <= 0 || knownTotal == key.Size))
                    {
                        if (offset == knownTotal && offset > 0) return DownloadPartResult.Complete;
                        if (offset > knownTotal) offset = 0;
                    }
                    else if (checkpoint.Total != null) offset = 0;
                    if (checkpoint.Modified == null && string.IsNullOrEmpty(key.Md5) &&
                        (!EntityTagHeaderValue.TryParse(checkpoint.ETag, out var parsed) || parsed.IsWeak || parsed.Tag == "*"))
                        offset = 0;
                }
            }
            catch (JsonException) { /* An interrupted write left no usable checkpoint. */ }
        }
        if (offset == 0) checkpoint = null;

        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        deadline.CancelAfter(DownloadTimeout);
        using var response = await OpenMediaAsync(url, offset, checkpoint, session, deadline.Token);
        if (response.StatusCode == HttpStatusCode.RequestedRangeNotSatisfiable && offset > 0)
            return DownloadPartResult.Reset;
        response.EnsureSuccessStatusCode();
        var headers = response.Content.Headers;
        if (response.StatusCode is not (HttpStatusCode.OK or HttpStatusCode.PartialContent) ||
            response.StatusCode == HttpStatusCode.OK && headers.Contains("Content-Range"))
            throw new BiliException("音频服务器返回了无效的断点位置。", BiliErrorKind.RequestRestricted);
        if (headers.ContentEncoding.Any(encoding => !string.Equals(encoding, "identity", StringComparison.OrdinalIgnoreCase)))
            throw new BiliException("音频下载格式异常，请稍后重试。", BiliErrorKind.RequestRestricted);

        var tag = response.Headers.ETag is { IsWeak: false, Tag: not "*" } strong ? strong.ToString() : null;
        var modified = headers.LastModified;
        var length = headers.ContentLength;
        var total = length;
        if (response.StatusCode == HttpStatusCode.PartialContent)
        {
            var range = headers.ContentRange;
            if (range is not { From: { } start, To: { } end, Length: { } fullSize } ||
                !string.Equals(range.Unit, "bytes", StringComparison.OrdinalIgnoreCase) ||
                start != offset || end < start || end >= fullSize ||
                length.HasValue && length != end - start + 1)
                return DownloadPartResult.Reset;
            if (checkpoint?.Total is { } previousTotal && previousTotal != fullSize ||
                checkpoint?.ETag is { } previousTag && tag != null && previousTag != tag ||
                (checkpoint?.ETag == null || tag == null) && checkpoint?.Modified is { } previousDate && modified != null && previousDate != modified)
                return DownloadPartResult.Reset;
            length = end - start + 1;
            total = fullSize;
            tag ??= checkpoint?.ETag;
            modified ??= checkpoint?.Modified;
        }
        else
        {
            offset = 0;
        }

        if (key.Size > 0)
        {
            if (total.HasValue && total != key.Size)
                throw new BiliException("音频长度与歌曲信息不符，请重新解析。");
            total = key.Size;
            length ??= key.Size;
        }
        if (offset + length < total && tag == null && modified == null && string.IsNullOrEmpty(key.Md5))
            throw new BiliException("音频服务器未提供可验证的续传信息。");

        using var input = await response.Content.ReadAsStreamAsync(deadline.Token);
        var buffer = new byte[81920];
        var read = await ReadMediaAsync(input, buffer.AsMemory(0, MediaDownloader.ReadSize(buffer.Length, transfer)), deadline.Token);
        if (read == 0 || read > length) throw new HttpRequestException("音频下载意外中断。");
        ct.ThrowIfCancellationRequested();
        deadline.CancelAfter(Timeout.InfiniteTimeSpan);
        if (offset == 0) File.Delete(metadata);
        await using var output = new FileStream(partial, offset == 0 ? FileMode.Create : FileMode.Append,
            FileAccess.Write, FileShare.Read, bufferSize: 81920, useAsync: true);
        var updated = new DownloadCheckpoint(key, tag, modified, total);
        if (offset == 0 || updated != checkpoint) await SaveDownloadCheckpointAsync(metadata, updated, ct);
        var etaSize = total ?? key.Size;
        var received = 0L;
        var reported = -1;
        while (read > 0)
        {
            if (length.HasValue && read > length.Value - received)
            {
                File.Delete(metadata);
                throw new HttpRequestException("收到的音频长度与服务器声明不符。");
            }
            received += read;
            var copied = offset + received;
            if (transfer != null)
                await transfer.ReadAsync(read, etaSize > 0 && etaSize >= copied ? etaSize - copied : null, ct);
            await output.WriteAsync(buffer.AsMemory(0, read), ct);
            if (total is > 0 && copied < total.Value)
            {
                var percent = (int)(copied / (double)total.Value * 100);
                if (percent != reported)
                {
                    reported = percent;
                    progress?.Invoke(copied / (double)total.Value);
                }
            }
            deadline.CancelAfter(DownloadTimeout);
            read = await ReadMediaAsync(input,
                buffer.AsMemory(0, MediaDownloader.ReadSize(buffer.Length, transfer)), deadline.Token);
            deadline.CancelAfter(Timeout.InfiniteTimeSpan);
        }
        if (length.HasValue && received != length.Value) throw new HttpRequestException("音频下载意外中断。");
        return offset + received < total ? DownloadPartResult.Continue : DownloadPartResult.Complete;
    }

    private static async Task SaveDownloadCheckpointAsync(string path, DownloadCheckpoint checkpoint, CancellationToken ct)
    {
        var temporary = path + ".tmp";
        try
        {
            await File.WriteAllTextAsync(temporary, JsonSerializer.Serialize(checkpoint), ct);
            File.Move(temporary, path, true);
        }
        finally { File.Delete(temporary); }
    }

    private static async ValueTask<int> ReadMediaAsync(Stream input, Memory<byte> buffer, CancellationToken ct)
    {
        try { return await input.ReadAsync(buffer, ct); }
        catch (IOException ex) { throw new HttpRequestException("音频下载意外中断。", ex); }
    }

    private async Task<HttpResponseMessage> OpenMediaAsync(string url, long offset, DownloadCheckpoint? checkpoint,
        Session session, CancellationToken ct)
    {
        for (var hop = 0; hop < 5; hop++)
        {
            if (!Uri.TryCreate(url, UriKind.Absolute, out var media) || !LinkParser.IsWebLink(media) ||
                media.Scheme != "https" || !(NeteaseLink.IsMusicHost(media.IdnHost) ||
                media.IdnHost.EndsWith(".music.126.net", StringComparison.OrdinalIgnoreCase)))
                throw new BiliException("音频下载地址不受支持。", BiliErrorKind.RequestRestricted);
            using var request = NewRequest(HttpMethod.Get, url, session);
            request.Headers.AcceptEncoding.ParseAdd("identity");
            if (offset > 0)
            {
                request.Headers.Range = new RangeHeaderValue(offset, null);
                if (EntityTagHeaderValue.TryParse(checkpoint?.ETag, out var tag) && tag is { IsWeak: false, Tag: not "*" })
                    request.Headers.IfRange = new RangeConditionHeaderValue(tag);
                else if (checkpoint?.Modified is { } modified)
                    request.Headers.IfRange = new RangeConditionHeaderValue(modified);
            }
            var response = await SendAsync(_mediaHttp, request, session, ct);
            if ((int)response.StatusCode is not (301 or 302 or 303 or 307 or 308) || response.Headers.Location is not { } location)
                return response;
            response.Dispose();
            if (!Uri.TryCreate(media, location, out var next) || !LinkParser.IsWebLink(next))
                throw new BiliException("音频下载跳转到不支持的地址。", BiliErrorKind.RequestRestricted);
            url = next.Scheme == "http" ? new UriBuilder(next) { Scheme = "https", Port = -1 }.Uri.AbsoluteUri : next.AbsoluteUri;
        }
        throw new BiliException("音频下载重定向次数过多，请稍后重试。", BiliErrorKind.RequestRestricted);
    }

    private static async Task<string> DecodeEncryptedAsync(string path, CancellationToken ct)
    {
        await using (var probe = File.OpenRead(path))
        {
            var head = new byte[16];
            var read = await probe.ReadAsync(head, ct);
            if (read < 16 || !EncryptedAudio.IsEncrypted(path, head)) return path;
        }
        var temporary = path + ".dec";
        try
        {
            DecodedAudio decoded;
            await using (var input = File.OpenRead(path))
            await using (var output = File.Create(temporary))
            {
                decoded = EncryptedAudio.Unlock(input, output, path);
            }
            var target = string.IsNullOrWhiteSpace(decoded.Extension) ? path : Path.ChangeExtension(path, decoded.Extension);
            File.Move(temporary, target, true);
            if (!string.Equals(target, path, StringComparison.OrdinalIgnoreCase) && File.Exists(path))
                File.Delete(path);
            return target;
        }
        finally
        {
            if (File.Exists(temporary)) File.Delete(temporary);
        }
    }

    // ---------- HTTP 基础设施 ----------

    private HttpRequestMessage NewRequest(HttpMethod method, string url, Session session, IReadOnlyDictionary<string, string>? form = null)
    {
        var uri = new Uri(url);
        var request = new HttpRequestMessage(method, uri);
        request.Headers.TryAddWithoutValidation("User-Agent", UserAgent);
        request.Headers.TryAddWithoutValidation("Referer", MusicReferer);
        request.Headers.TryAddWithoutValidation("Origin", MusicUrl);
        request.Headers.TryAddWithoutValidation("Accept", "*/*");
        request.Headers.TryAddWithoutValidation("Accept-Language", "zh-CN,zh;q=0.9");
        if (_network?.Invoke().RealIpFor(uri) is { } realIp)
        {
            request.Headers.Add("X-Real-IP", realIp);
            request.Headers.Add("X-Forwarded-For", realIp);
        }
        if (NeteaseSession.IsNeteaseDomain(uri.Host))
        {
            var cookie = session.Cookies.GetCookieHeader(uri);
            request.Headers.TryAddWithoutValidation("Cookie",
                string.IsNullOrEmpty(cookie) ? "__remember_me=true; NMTID=" + RandomHex(16) : cookie);
        }
        if (form != null) request.Content = new FormUrlEncodedContent(form);
        return request;
    }

    private static CookieContainer ParseCookies(string cookieHeader)
    {
        var cookies = new CookieContainer();
        foreach (var part in cookieHeader.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            var split = part.IndexOf('=');
            if (split <= 0) continue;
            TryAddCookie(cookies, part[..split].Trim(), part[(split + 1)..].Trim());
        }
        return cookies;
    }

    private static void TryAddCookie(CookieContainer cookies, string name, string value)
    {
        if (name.Length == 0 || value.Length == 0) return;
        try
        {
            cookies.Add(new Cookie(name, value) { Domain = CookieDomain, Path = "/" });
        }
        catch (CookieException)
        {
            // 忽略无法解析的第三方 cookie。
        }
    }

    private static void CaptureCookies(HttpResponseMessage response, CookieContainer cookies)
    {
        if (!response.Headers.TryGetValues("Set-Cookie", out var values)) return;
        foreach (var header in values)
        {
            var pair = header.Split(';', 2)[0].Trim();
            var split = pair.IndexOf('=');
            if (split <= 0) continue;
            TryAddCookie(cookies, pair[..split].Trim(), pair[(split + 1)..].Trim());
        }
    }

    private async Task<HttpResponseMessage> SendAsync(HttpClient client, HttpRequestMessage request, Session session, CancellationToken ct)
    {
        static BiliException Unauthorized() => new("网易云音乐登录已过期，请重新登录后重试。", BiliErrorKind.NeteaseSession, 401);

        HttpResponseMessage response;
        try
        {
            response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct);
        }
        catch (HttpRequestException ex) when (ex.StatusCode == HttpStatusCode.Unauthorized)
        {
            throw Unauthorized();
        }
        if (response.StatusCode == HttpStatusCode.Unauthorized)
        {
            response.Dispose();
            throw Unauthorized();
        }
        // The request owns its cookie destination even if the active session changes during capture.
        if (session.Generation == SessionGeneration && NeteaseSession.IsNeteaseDomain(request.RequestUri!.Host))
            CaptureCookies(response, session.Cookies);
        return response;
    }

    private async Task<string> SendTextAsync(HttpRequestMessage request, Session session, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(RequestTimeout);
        HttpResponseMessage response;
        try
        {
            response = await SendAsync(_http, request, session, cts.Token);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new BiliException("连接网易云音乐超时，请检查网络后重试。", BiliErrorKind.RequestRestricted);
        }
        catch (HttpRequestException)
        {
            throw new BiliException("网络请求失败，请稍后重试。", BiliErrorKind.RequestRestricted);
        }
        using (response)
        {
            var status = (int)response.StatusCode;
            if (status is 403 or 429 or 460 or 503)
                throw new BiliException("网易云音乐请求受限，请稍后重试。", BiliErrorKind.RequestRestricted, status);
            if (status is 301 or 302 or 303 or 307 or 308)
                throw new BiliException("网易云音乐链接发生跳转，请重试。", BiliErrorKind.Unknown, status);
            if (!response.IsSuccessStatusCode)
                throw new BiliException($"网易云音乐请求失败（HTTP {status}），请稍后重试。",
                    BiliErrorKind.RequestRestricted, status);
            await response.Content.LoadIntoBufferAsync(16 * 1024 * 1024, cts.Token);
            var text = await response.Content.ReadAsStringAsync(cts.Token);
            if (text.Length == 0) throw new EmptyBodyException();
            return text;
        }
    }

    private Task<JsonDocument> PostFormJsonAsync(string url, IReadOnlyDictionary<string, string> form,
        Session session, CancellationToken ct) => SendJsonAsync(HttpMethod.Post, url, form, session, ct);

    private Task<JsonDocument> GetJsonAsync(string url, Session session, CancellationToken ct) =>
        SendJsonAsync(HttpMethod.Get, url, null, session, ct);

    private async Task<JsonDocument> SendJsonAsync(HttpMethod method, string url, IReadOnlyDictionary<string, string>? form,
        Session session, CancellationToken ct)
    {
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                using var request = NewRequest(method, url, session, form);
                return ParseJson(await SendTextAsync(request, session, ct));
            }
            catch (EmptyBodyException) when (attempt < 2)
            {
                await Task.Delay(600 * (attempt + 1), ct);
            }
            catch (EmptyBodyException)
            {
                throw new BiliException("网易云音乐返回了空响应，请稍后重试。", BiliErrorKind.RequestRestricted);
            }
        }
    }

    private static JsonDocument ParseJson(string text)
    {
        try
        {
            var document = JsonDocument.Parse(text);
            if (document.RootElement.ValueKind == JsonValueKind.Object) return document;
            document.Dispose();
            throw new JsonException();
        }
        catch (JsonException)
        {
            throw new BiliException("网易云音乐返回了无法解析的数据，请稍后重试。", BiliErrorKind.RequestRestricted);
        }
    }

    private Task<JsonDocument> PostWeapiAsync(string url, IReadOnlyDictionary<string, string> data, Session session, CancellationToken ct) =>
        PostWeapiAsync(url, JsonSerializer.Serialize(data), session, ct);

    private Task<JsonDocument> PostWeapiAsync(string url, string json, Session session, CancellationToken ct)
    {
        var (parameters, encSecKey) = WeapiCrypto.Encrypt(json);
        return PostFormJsonAsync(url, new Dictionary<string, string>
        {
            ["params"] = parameters,
            ["encSecKey"] = encSecKey
        }, session, ct);
    }

    private Task<JsonDocument> PostEapiAsync(string eapiPath, string json, Session session, CancellationToken ct)
    {
        var apiPath = eapiPath.StartsWith("/eapi/", StringComparison.Ordinal) ? "/api/" + eapiPath[6..] : eapiPath;
        return PostFormJsonAsync(EapiUrl + eapiPath, new Dictionary<string, string>
        {
            ["params"] = EapiCrypto.Encrypt(apiPath, json)
        }, session, ct);
    }

    private static string RandomHex(int bytes) => Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    private sealed class EmptyBodyException : Exception
    {
    }

    private sealed record SongInfo(string Id, string Name, string Artist, string Album, string CoverUrl,
        int DurationMs, int MaxBitrate, int Fee, bool Available);

    public void Dispose()
    {
        if (_mediaHttp != _http) _mediaHttp.Dispose();
        _http.Dispose();
    }
}
