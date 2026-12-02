using System.Net;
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

public sealed record NeteaseDownload(string Path, AudioTrack Track);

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
    Failed
}

public sealed record NeteaseQrPoll(NeteaseQrState State, string Message = "",
    string? CookieHeader = null, string? Nickname = null, long UserId = 0);

/// <summary>网易云音乐 Web API 客户端。协议参考 docs/netease-research.md §C。</summary>
public sealed class NeteaseClient : IDisposable, INeteaseService
{
    public const string UserAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private const string MusicUrl = "https://music.163.com";
    private const string InterfaceUrl = "https://interface.music.163.com";
    private const string EapiUrl = "https://interface3.music.163.com";
    private const string MusicReferer = "https://music.163.com/";
    private const string PlaylistDetailUrl = MusicUrl + "/api/v6/playlist/detail";
    private const string PlaylistDetailWeapiUrl = MusicUrl + "/weapi/v6/playlist/detail";
    private const string SongDetailUrl = MusicUrl + "/weapi/v3/song/detail";
    private const string AlbumDetailUrl = MusicUrl + "/weapi/v1/album/";
    private const string ArtistTopUrl = MusicUrl + "/api/artist/top/song?id=";
    private const string AccountUrl = MusicUrl + "/weapi/w/nuser/account/get";
    private const string QrKeyUrl = InterfaceUrl + "/api/login/qrcode/unikey";
    private const string QrLoginUrl = InterfaceUrl + "/api/login/qrcode/client/login";
    private const string PlayerUrlWeapi = MusicUrl + "/weapi/song/enhance/player/url";
    private const string PlayerUrlPlain = MusicUrl + "/api/song/enhance/player/url/v1";
    private const string CookieDomain = ".music.163.com";

    private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(18);
    private static readonly TimeSpan DownloadTimeout = TimeSpan.FromMinutes(10);

    private readonly HttpClient _http;
    private readonly Func<NetworkSettings>? _network;
    private readonly Dictionary<string, SongInfo> _cache = new(StringComparer.Ordinal);
    private readonly object _cacheLock = new();
    private string? _nickname;
    private long _userId;

    public CookieContainer Cookies { get; private set; } = new();
    public SessionState SessionState { get; private set; } = SessionState.Guest;
    public string? Nickname => _nickname;
    public long UserId => _userId;
    public bool IsLoggedIn => SessionState is SessionState.Saved or SessionState.Authenticated;

    public NeteaseClient(HttpMessageHandler? handler = null, Func<NetworkSettings>? network = null)
    {
        _network = network;
        _http = new HttpClient(handler ?? NetworkSettings.CreateHandler(network,
            allowAutoRedirect: false, decompression: DecompressionMethods.All))
        {
            Timeout = Timeout.InfiniteTimeSpan
        };
    }

    // ---------- 会话 ----------

    public void RestoreSession(string cookieHeader, string? nickname = null)
    {
        var filtered = NeteaseSession.FromCookieHeader(cookieHeader);
        Cookies = new CookieContainer();
        ApplyCookieHeader(filtered);
        _nickname = string.IsNullOrWhiteSpace(nickname) ? null : nickname.Trim();
        _userId = 0;
        SessionState = NeteaseSession.HasAuthCookie(filtered) ? SessionState.Saved : SessionState.Guest;
    }

    public string ExportCookieHeader() => Cookies.GetCookieHeader(new Uri(MusicUrl)).Trim();

    public void ClearSession()
    {
        Cookies = new CookieContainer();
        _nickname = null;
        _userId = 0;
        SessionState = SessionState.Guest;
    }

    /// <summary>校验一段 Cookie 请求头是否可用；成功则采用该会话，失败恢复原会话。</summary>
    public async Task<NeteaseAccount?> ValidateCookieHeaderAsync(string cookieHeader, CancellationToken ct = default)
    {
        var backup = ExportCookieHeader();
        var backupNickname = _nickname;
        var backupUserId = _userId;
        var backupState = SessionState;
        RestoreSession(cookieHeader, backupNickname);
        try
        {
            var account = await FetchAccountAsync(ct);
            if (account != null) return account;
        }
        catch
        {
            if (backup.Length > 0) RestoreSession(backup, backupNickname); else ClearSession();
            _userId = backupUserId;
            SessionState = backupState;
            throw;
        }
        if (backup.Length > 0) RestoreSession(backup, backupNickname); else ClearSession();
        _userId = backupUserId;
        SessionState = backupState;
        return null;
    }

    public async Task<NeteaseAccount?> FetchAccountAsync(CancellationToken ct = default)
    {
        var data = new Dictionary<string, string> { ["csrf_token"] = Csrf };
        using var doc = await PostWeapiAsync(AccountUrl, data, ct);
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
            _nickname = string.IsNullOrWhiteSpace(nickname) ? "网易云用户" : nickname.Trim();
            _userId = userId;
            SessionState = SessionState.Authenticated;
            return new NeteaseAccount(_nickname, _userId, vip);
        }
        SessionState = NeteaseSession.HasAuthCookie(ExportCookieHeader()) ? SessionState.Expired : SessionState.Guest;
        return null;
    }

    // ---------- 二维码登录 ----------

    public async Task<NeteaseQr> CreateQrLoginAsync(CancellationToken ct = default)
    {
        using var doc = await PostFormJsonAsync(QrKeyUrl,
            new Dictionary<string, string> { ["type"] = "3" }, ct);
        var root = doc.RootElement;
        var key = root.Str("unikey");
        if (root.Num("code") != 200 || key.Length == 0)
            throw new BiliException("获取网易云音乐登录二维码失败，请稍后重试。", BiliErrorKind.RequestRestricted);
        return new NeteaseQr(key, "https://music.163.com/login?codekey=" + key);
    }

    public async Task<NeteaseQrPoll> PollQrLoginAsync(string key, CancellationToken ct = default)
    {
        if (string.IsNullOrWhiteSpace(key)) throw new ArgumentException("二维码 key 不能为空。", nameof(key));
        using var doc = await PostFormJsonAsync(QrLoginUrl,
            new Dictionary<string, string> { ["key"] = key, ["type"] = "3" }, ct);
        var root = doc.RootElement;
        var code = (int)root.Num("code");
        return code switch
        {
            800 => new NeteaseQrPoll(NeteaseQrState.Expired, "二维码已过期，请重新获取。"),
            801 => new NeteaseQrPoll(NeteaseQrState.Waiting, "请使用网易云音乐 App 扫码登录。"),
            802 => new NeteaseQrPoll(NeteaseQrState.Scanned, "已扫码，请在手机上确认登录。"),
            803 => ConfirmedPoll(root),
            _ => new NeteaseQrPoll(NeteaseQrState.Failed,
                root.Str("message", root.Str("msg", "登录失败，请重试。")))
        };
    }

    private NeteaseQrPoll ConfirmedPoll(JsonElement root)
    {
        var merged = NeteaseSession.Merge(ExportCookieHeader(), root.Str("cookie"));
        var nickname = root.Str("nickname");
        var userId = root.Num("userId");
        return new NeteaseQrPoll(NeteaseQrState.Confirmed, "登录成功。", merged,
            nickname.Length > 0 ? nickname : null, userId > 0 ? userId : 0);
    }

    // ---------- 链接解析 ----------

    public async Task<string> ExpandShortLinkAsync(string url, CancellationToken ct = default)
    {
        if (!Uri.TryCreate(url, UriKind.Absolute, out var uri)) return url;
        using var request = NewRequest(HttpMethod.Get, uri.AbsoluteUri);
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(RequestTimeout);
        try
        {
            using var response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cts.Token);
            CaptureCookies(response);
            var status = (int)response.StatusCode;
            if (status is 301 or 302 or 303 or 307 or 308 && response.Headers.Location is { } location)
                return location.IsAbsoluteUri ? location.AbsoluteUri : new Uri(uri, location).AbsoluteUri;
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
            throw new BiliException("无法识别网易云音乐链接，请粘贴歌曲、专辑或歌单链接。", BiliErrorKind.Unknown);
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

    // ---------- 元数据请求 ----------

    private async Task<(string Title, IReadOnlyList<SongInfo> Songs)> FetchPlaylistAsync(string id, CancellationToken ct)
    {
        JsonDocument doc;
        try
        {
            doc = await PostFormJsonAsync(PlaylistDetailUrl,
                new Dictionary<string, string> { ["id"] = id, ["n"] = "100000", ["s"] = "8" }, ct);
        }
        catch (BiliException)
        {
            doc = await PostWeapiAsync(PlaylistDetailWeapiUrl,
                new Dictionary<string, string> { ["id"] = id, ["n"] = "100000", ["s"] = "8", ["csrf_token"] = Csrf }, ct);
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
        using var doc = await PostWeapiAsync(AlbumDetailUrl + id,
            new Dictionary<string, string> { ["csrf_token"] = Csrf }, ct);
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
        using var doc = await GetJsonAsync(ArtistTopUrl + id, ct);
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
            using var doc = await PostWeapiAsync(SongDetailUrl,
                new Dictionary<string, string> { ["c"] = json, ["csrf_token"] = Csrf }, ct);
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

        using var document = await GetJsonAsync(MusicUrl + "/api/song/lyric?id=" + songId + "&lv=1&tv=-1", ct);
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
        var sawTrial = false;
        BiliException? firstError = null;
        foreach (var level in candidates)
        {
            UrlResult? attempt;
            try
            {
                attempt = await TryFetchUrlAsync(song, level, ct);
            }
            catch (BiliException ex)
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
                break;
            }
        }
        if (result == null)
        {
            if (sawTrial)
                throw new BiliException("网易云会员专享，当前仅可试听，请登录有会员的账号或选择更低音质。", BiliErrorKind.NeteaseVip);
            if (!IsLoggedIn)
                throw new BiliException("该歌曲需要登录网易云音乐账号，请登录后重试。", BiliErrorKind.NeteaseSession);
            throw song.Fee switch
            {
                1 => new BiliException("该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。", BiliErrorKind.NeteaseVip),
                4 => new BiliException("该歌曲需要购买专辑后才能下载。", BiliErrorKind.NeteaseVip),
                8 => new BiliException("该歌曲仅提供低音质版本，请选择更低音质。", BiliErrorKind.NeteaseVip),
                _ => firstError ?? new BiliException("该歌曲暂时无法下载（可能因版权限制或下架）。", BiliErrorKind.Unknown)
            };
        }
        var extension = ResolveExtension(result, requested);
        Directory.CreateDirectory(workDirectory);
        var path = Path.Combine(workDirectory, "song" + extension);
        var url = result.Url.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ? "https://" + result.Url[7..] : result.Url;
        await DownloadAsync(url, path, progress, ct, transfer, result.Size);
        path = await DecodeEncryptedAsync(path, ct);
        var fileInfo = new FileInfo(path);
        var bytes = fileInfo.Length;
        var actualLevel = NeteaseQuality.CodeForLevel(result.Level);
        if (actualLevel <= 0) actualLevel = requested.Code;
        var codec = NcmDecoder.CodecFromExtension(Path.GetExtension(path));
        var bitrate = result.Br > 0 ? (int)Math.Round(result.Br / 1000d) : requested.Bitrate;
        var seconds = song.DurationMs > 0 ? song.DurationMs / 1000d : 0;
        var track = new AudioTrack(
            Id: $"{item.Id}-{result.Level}",
            Codec: codec,
            Bitrate: bitrate,
            Language: "zh",
            Channels: 2,
            Duration: seconds,
            Mixed: false,
            DownloadBytes: bytes,
            AudioBytes: bytes,
            Tags: new MusicTags(item.Title, song.Artist, song.Album, song.CoverUrl),
            Container: Path.GetExtension(path).TrimStart('.'),
            Drc: false);
        return new NeteaseDownload(path, track);
    }

    async Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct) =>
        await FetchAsync(item, quality, workDirectory, progress, ct);

    Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct, DownloadTransfer transfer) =>
        FetchAsync(item, quality, workDirectory, progress, ct, transfer);

    private sealed record UrlResult(string Url, long Size, int Br, string Type, string Level, int Code, bool Trial);

    private async Task<UrlResult?> TryFetchUrlAsync(NeteaseSong song, NeteaseQualityLevel level, CancellationToken ct)
    {
        var errors = new List<BiliException>();
        UrlResult? last = null;
        if (IsLoggedIn)
        {
            try
            {
                var header = $"{{\"os\":\"pc\",\"appver\":\"\",\"osver\":\"\",\"deviceId\":\"{RandomHex(8)}\",\"requestId\":\"{RandomHex(8)}\"}}";
                var json = $"{{\"ids\":\"[{song.SongId}]\",\"level\":\"{level.Level}\",\"encodeType\":\"{level.EncodeType}\",\"header\":{header}}}";
                using var doc = await PostEapiAsync("/eapi/song/enhance/player/url/v1", json, ct);
                var eapiResult = ParseUrlResponse(doc.RootElement);
                if (!string.IsNullOrEmpty(eapiResult?.Url) && !eapiResult.Trial) return eapiResult;
                last = eapiResult ?? last;
            }
            catch (BiliException ex) { errors.Add(ex); }
        }
        try
        {
            var json = $"{{\"ids\":\"[{song.SongId}]\",\"br\":{level.Bitrate * 1000}}}";
            using var doc = await PostWeapiAsync(PlayerUrlWeapi, json, ct);
            var weapiResult = ParseUrlResponse(doc.RootElement);
            if (!string.IsNullOrEmpty(weapiResult?.Url) && !weapiResult.Trial) return weapiResult;
            last = weapiResult ?? last;
        }
        catch (BiliException ex) { errors.Add(ex); }
        try
        {
            var url = $"{PlayerUrlPlain}?ids=%5B{song.SongId}%5D&level={level.Level}&encodeType={level.EncodeType}";
            using var doc = await GetJsonAsync(url, ct);
            var plainResult = ParseUrlResponse(doc.RootElement);
            if (!string.IsNullOrEmpty(plainResult?.Url) && !plainResult.Trial) return plainResult;
            last = plainResult ?? last;
        }
        catch (BiliException ex) { errors.Add(ex); }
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
        return new UrlResult(
            node.Str("url"),
            node.Num("size"),
            (int)node.Num("br"),
            node.Str("type", node.Str("encodeType")),
            node.Str("level"),
            (int)node.Num("code"),
            trial);
    }

    private static string ResolveExtension(UrlResult result, NeteaseQualityLevel requested)
    {
        var type = result.Type.ToLowerInvariant();
        if (type is "mp3" or "flac" or "wav" or "m4a" or "aac" or "ogg" or "ape") return "." + type;
        var code = NeteaseQuality.CodeForLevel(result.Level);
        if (code <= 0) code = requested.Code;
        return NeteaseQuality.ExtensionFor(code);
    }

    private async Task DownloadAsync(string url, string path, Action<double>? progress, CancellationToken ct,
        DownloadTransfer? transfer, long estimatedSize)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(DownloadTimeout);
        var currentUrl = url;
        HttpResponseMessage? response = null;
        try
        {
            for (var hop = 0; hop < 5; hop++)
            {
                using var request = NewRequest(HttpMethod.Get, currentUrl);
                try
                {
                    response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cts.Token);
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    throw new BiliException("音频下载超时，请稍后重试。", BiliErrorKind.RequestRestricted);
                }
                catch (HttpRequestException)
                {
                    throw new BiliException("音频下载失败，请检查网络后重试。", BiliErrorKind.RequestRestricted);
                }
                var status = (int)response.StatusCode;
                if (status is 301 or 302 or 303 or 307 or 308 && response.Headers.Location is { } location)
                {
                    var next = location.IsAbsoluteUri ? location : new Uri(new Uri(currentUrl), location);
                    response.Dispose();
                    response = null;
                    if (next.Scheme is not ("http" or "https"))
                        throw new BiliException("音频下载跳转到不支持的地址。", BiliErrorKind.RequestRestricted);
                    currentUrl = next.Scheme == "http" ? "https://" + next.AbsoluteUri[7..] : next.AbsoluteUri;
                    continue;
                }
                break;
            }
            if (response == null)
                throw new BiliException("音频下载重定向次数过多，请稍后重试。", BiliErrorKind.RequestRestricted);
            using (response)
            {
                if (NeteaseSession.IsNeteaseDomain(new Uri(currentUrl).Host)) CaptureCookies(response);
                if (!response.IsSuccessStatusCode)
                    throw new BiliException($"音频下载失败（HTTP {(int)response.StatusCode}），请稍后重试。", BiliErrorKind.RequestRestricted);
                var total = response.Content.Headers.ContentLength ?? 0;
                var etaSize = total > 0 ? total : estimatedSize;
                try
                {
                    await using var source = await response.Content.ReadAsStreamAsync(cts.Token);
                    await using var destination = File.Create(path);
                    var buffer = new byte[81920];
                    long copied = 0;
                    var reported = -1;
                    while (true)
                    {
                        cts.CancelAfter(DownloadTimeout);
                        var read = await source.ReadAsync(buffer.AsMemory(0, MediaDownloader.ReadSize(buffer.Length, transfer)), cts.Token);
                        cts.CancelAfter(Timeout.InfiniteTimeSpan);
                        if (read == 0) break;
                        copied += read;
                        if (transfer != null)
                            await transfer.ReadAsync(read, etaSize > 0 && etaSize >= copied ? etaSize - copied : null, ct);
                        await destination.WriteAsync(buffer.AsMemory(0, read), ct);
                        if (total > 0)
                        {
                            var percent = (int)Math.Min(100, copied / (double)total * 100);
                            if (percent != reported)
                            {
                                reported = percent;
                                progress?.Invoke(Math.Min(1d, copied / (double)total));
                            }
                        }
                    }
                    if (copied == 0) throw new BiliException("音频下载失败：文件为空。", BiliErrorKind.RequestRestricted);
                    progress?.Invoke(1d);
                }
                catch (OperationCanceledException) when (!ct.IsCancellationRequested)
                {
                    throw new BiliException("音频下载超时，请稍后重试。", BiliErrorKind.RequestRestricted);
                }
            }
        }
        catch
        {
            response?.Dispose();
            throw;
        }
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

    private string Csrf => WeapiCrypto.CsrfToken(ExportCookieHeader());

    private HttpRequestMessage NewRequest(HttpMethod method, string url, IReadOnlyDictionary<string, string>? form = null)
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
            var cookie = Cookies.GetCookieHeader(uri);
            request.Headers.TryAddWithoutValidation("Cookie",
                string.IsNullOrEmpty(cookie) ? "__remember_me=true; NMTID=" + RandomHex(16) : cookie);
        }
        if (form != null) request.Content = new FormUrlEncodedContent(form);
        return request;
    }

    private void ApplyCookieHeader(string cookieHeader)
    {
        foreach (var part in cookieHeader.Split(';', StringSplitOptions.RemoveEmptyEntries | StringSplitOptions.TrimEntries))
        {
            var split = part.IndexOf('=');
            if (split <= 0) continue;
            TryAddCookie(part[..split].Trim(), part[(split + 1)..].Trim());
        }
    }

    private void TryAddCookie(string name, string value)
    {
        if (name.Length == 0 || value.Length == 0) return;
        try
        {
            Cookies.Add(new Cookie(name, value) { Domain = CookieDomain, Path = "/" });
        }
        catch (CookieException)
        {
            // 忽略无法解析的第三方 cookie。
        }
    }

    private void CaptureCookies(HttpResponseMessage response)
    {
        if (!response.Headers.TryGetValues("Set-Cookie", out var values)) return;
        foreach (var header in values)
        {
            var pair = header.Split(';', 2)[0].Trim();
            var split = pair.IndexOf('=');
            if (split <= 0) continue;
            TryAddCookie(pair[..split].Trim(), pair[(split + 1)..].Trim());
        }
    }

    private async Task<string> SendTextAsync(HttpRequestMessage request, CancellationToken ct)
    {
        using var cts = CancellationTokenSource.CreateLinkedTokenSource(ct);
        cts.CancelAfter(RequestTimeout);
        HttpResponseMessage response;
        try
        {
            response = await _http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, cts.Token);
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
            CaptureCookies(response);
            var status = (int)response.StatusCode;
            if (status is 403 or 429 or 460 or 503)
                throw new BiliException("网易云音乐请求受限，请稍后重试。", BiliErrorKind.RequestRestricted, status);
            if (status is 301 or 302 or 303 or 307 or 308)
                throw new BiliException("网易云音乐链接发生跳转，请重试。", BiliErrorKind.Unknown, status);
            if (!response.IsSuccessStatusCode)
                throw new BiliException($"网易云音乐请求失败（HTTP {status}），请稍后重试。",
                    BiliErrorKind.RequestRestricted, status);
            var text = await response.Content.ReadAsStringAsync(cts.Token);
            if (text.Length == 0) throw new EmptyBodyException();
            return text;
        }
    }

    private async Task<JsonDocument> PostFormJsonAsync(string url, IReadOnlyDictionary<string, string> form,
        CancellationToken ct)
    {
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                using var request = NewRequest(HttpMethod.Post, url, form);
                return ParseJson(await SendTextAsync(request, ct));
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

    private async Task<JsonDocument> GetJsonAsync(string url, CancellationToken ct)
    {
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                using var request = NewRequest(HttpMethod.Get, url);
                return ParseJson(await SendTextAsync(request, ct));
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
            return JsonDocument.Parse(text);
        }
        catch (JsonException)
        {
            throw new BiliException("网易云音乐返回了无法解析的数据，请稍后重试。", BiliErrorKind.RequestRestricted);
        }
    }

    private Task<JsonDocument> PostWeapiAsync(string url, IReadOnlyDictionary<string, string> data, CancellationToken ct) =>
        PostWeapiAsync(url, JsonSerializer.Serialize(data), ct);

    private Task<JsonDocument> PostWeapiAsync(string url, string json, CancellationToken ct)
    {
        var (parameters, encSecKey) = WeapiCrypto.Encrypt(json);
        return PostFormJsonAsync(url, new Dictionary<string, string>
        {
            ["params"] = parameters,
            ["encSecKey"] = encSecKey
        }, ct);
    }

    private Task<JsonDocument> PostEapiAsync(string eapiPath, string json, CancellationToken ct)
    {
        var apiPath = eapiPath.StartsWith("/eapi/", StringComparison.Ordinal) ? "/api/" + eapiPath[6..] : eapiPath;
        return PostFormJsonAsync(EapiUrl + eapiPath, new Dictionary<string, string>
        {
            ["params"] = EapiCrypto.Encrypt(apiPath, json)
        }, ct);
    }

    private static string RandomHex(int bytes) => Convert.ToHexString(RandomNumberGenerator.GetBytes(bytes)).ToLowerInvariant();

    private sealed class EmptyBodyException : Exception
    {
    }

    private sealed record SongInfo(string Id, string Name, string Artist, string Album, string CoverUrl,
        int DurationMs, int MaxBitrate, int Fee, bool Available);

    public void Dispose() => _http.Dispose();
}
