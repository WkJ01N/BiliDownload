using System.Net;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public sealed partial class BiliClient : IMediaService, IDisposable
{
    internal sealed class RequestTimeoutException() : BiliException("连接超时，请重试。");

    public const string UserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36";
    public CookieContainer Cookies { get; } = new();
    private readonly object sessionSync = new();
    private SessionState sessionState = SessionState.Guest;
    private long sessionGeneration;
    public SessionState SessionState { get { lock (sessionSync) return sessionState; } }
    public long SessionGeneration { get { lock (sessionSync) return sessionGeneration; } }
    public void RestoreSession() => ReplaceSession(SessionState.Saved);
    public void ConfirmLogin() => ReplaceSession(SessionState.Authenticated);
    public void ClearSession() => ReplaceSession(SessionState.Guest);

    private void ReplaceSession(SessionState state)
    {
        lock (sessionSync)
        {
            // A different account can have the same state as the previous one.
            sessionGeneration++;
            sessionState = state;
        }
    }

    private void ApplySessionResponse(long generation, SessionState state, bool preserveGuest = false)
    {
        lock (sessionSync)
        {
            if (generation != sessionGeneration || preserveGuest && sessionState == SessionState.Guest) return;
            sessionState = state;
        }
    }

    private readonly HttpClient http;
    private readonly HttpClient danmakuHttp;
    public BiliClient(HttpMessageHandler? handler = null, Func<NetworkSettings>? network = null)
        : this(handler, network, null) { }

    internal BiliClient(HttpMessageHandler? handler, Func<NetworkSettings>? network, HttpMessageHandler? danmakuHandler)
    {
        http = new HttpClient(handler ?? NetworkSettings.CreateHandler(network, useCookies: true, cookies: Cookies,
            allowAutoRedirect: false, decompression: DecompressionMethods.All)) { Timeout = TimeSpan.FromSeconds(30) };
        http.DefaultRequestHeaders.UserAgent.ParseAdd(UserAgent);
        http.DefaultRequestHeaders.Referrer = new Uri("https://www.bilibili.com/");
        danmakuHttp = new HttpClient(danmakuHandler ?? NetworkSettings.CreateHandler(network, useCookies: false,
            allowAutoRedirect: false, decompression: DecompressionMethods.All)) { Timeout = TimeSpan.FromSeconds(30) };
        danmakuHttp.DefaultRequestHeaders.UserAgent.ParseAdd(UserAgent);
        danmakuHttp.DefaultRequestHeaders.Referrer = new Uri("https://www.bilibili.com/");
    }

    public Task<JsonElement> ApiAsync(string url, CancellationToken ct = default) => ApiAsync(url, null, ct);
    private async Task<JsonElement> ApiAsync(string url, Uri? referer, CancellationToken ct) {
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct); budget.CancelAfter(TimeSpan.FromSeconds(12));
        try { return await ApiRequestAsync(url, referer, budget.Token); }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { throw new RequestTimeoutException(); }
    }
    private async Task<JsonElement> ApiRequestAsync(string url, Uri? referer, CancellationToken ct) {
        using var request = new HttpRequestMessage(HttpMethod.Get, url);
        if (referer != null)
        {
            request.Headers.Referrer = referer;
            request.Headers.TryAddWithoutValidation("Origin", referer.GetLeftPart(UriPartial.Authority));
        }
        var generation = SessionGeneration;
        using var response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct);
        if (!response.IsSuccessStatusCode)
        {
            var status = (int)response.StatusCode;
            var kind = status == 412 ? BiliErrorKind.RequestRestricted : status == 401 ? BiliErrorKind.LoginRequired : BiliErrorKind.Unknown;
            if (kind == BiliErrorKind.LoginRequired) ApplySessionResponse(generation, SessionState.Expired);
            throw new BiliException(kind == BiliErrorKind.Unknown ? $"B 站请求失败（HTTP {status}），请稍后重试。" : AuthRecovery.Message(kind, SessionState), kind, status);
        }
        await response.Content.LoadIntoBufferAsync(16 * 1024 * 1024, ct);
        using var doc = JsonDocument.Parse(await response.Content.ReadAsStringAsync(ct));
        var root = doc.RootElement;
        if (root.ValueKind != JsonValueKind.Object) throw new BiliException("B 站接口响应格式发生变化。");
        var code = root.Num("code");
        if (code == -403) signingKeys = null;
        if (url.StartsWith("https://api.bilibili.com/x/web-interface/nav", StringComparison.Ordinal) && root.TryGetProperty("data", out var account) && account.ValueKind == JsonValueKind.Object)
        {
            var loggedIn = account.Num("isLogin") != 0;
            ApplySessionResponse(generation, loggedIn ? SessionState.Authenticated : SessionState.Expired, preserveGuest: !loggedIn);
        }
        var anonymousNav = url.StartsWith("https://api.bilibili.com/x/web-interface/nav", StringComparison.Ordinal) &&
            code == -101 && root.TryGetProperty("data", out var navData) && navData.ValueKind == JsonValueKind.Object && navData.TryGetProperty("wbi_img", out _);
        if (code != 0 && !anonymousNav)
        {
            var kind = code == -101 ? BiliErrorKind.LoginRequired : code is -412 or -352 or -509 ? BiliErrorKind.RequestRestricted : BiliErrorKind.Unknown;
            if (kind == BiliErrorKind.LoginRequired) ApplySessionResponse(generation, SessionState.Expired);
            var rawMessage = root.Str("message", "暂时无法获取内容");
            throw new BiliException(code switch
            {
                -101 => AuthRecovery.Message(kind, SessionState),
                -404 => "无法获取内容：啥都木有（链接不正确或视频已下架）",
                62002 => "视频不可见或已下架，请检查链接是否正确。",
                62004 => "视频正在审核中，暂时无法获取。",
                -412 or -352 or -509 => AuthRecovery.Message(kind, SessionState),
                _ when rawMessage.Contains("啥都木有", StringComparison.Ordinal) => "无法获取内容：啥都木有（链接不正确或视频已下架）",
                _ => $"B 站返回错误 {code}：{rawMessage}"
            }, kind, apiCode: code);
        }
        if (root.TryGetProperty("data", out var data) && data.ValueKind == JsonValueKind.Object) return data.Clone();
        if (root.TryGetProperty("result", out var result) && result.ValueKind == JsonValueKind.Object) return result.Clone();
        throw new BiliException("B 站接口响应格式发生变化。");
    }

    public async Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default)
    {
        var links = LinkParser.Extract(input);
        if (links.Count == 0) throw new BiliException("没有找到 B 站链接，请粘贴链接、BV 号或分享文案。");
        var catalogs = new List<MediaCatalog>();
        var seen = new HashSet<string>();
        foreach (var original in links)
        {
            var uri = await ExpandAsync(original, ct);
            var path = uri.AbsolutePath;
            var course = path.Contains("/cheese/", StringComparison.OrdinalIgnoreCase);
            MediaCatalog catalog;
            var video = VideoPath().Match(path);
            if (video.Success)
            {
                var id = video.Groups[1].Value;
                var selectedPage = ParseQuery(uri).GetValueOrDefault("p");
                var page = selectedPage == null ? 1 : int.TryParse(selectedPage, out var parsedPage) ? parsedPage : 0;
                catalog = ReadVideoCatalog(await FetchVideoAsync(id, ct), page);
            }
            else if (LinkParser.ParseBiliCollection(uri) is { } collection)
            {
                catalog = await PageAsync(new(collection.Key, 1, BiliCollection: collection), ct);
                for (var skipped = 0; skipped < 2 && catalog.Items.Count == 0 && catalog.More is { } next; skipped++)
                    catalog = await PageAsync(next, ct);
            }
            else if (course || path.Contains("/bangumi/", StringComparison.OrdinalIgnoreCase))
            {
                var match = EpisodePath().Match(path);
                if (!match.Success) throw new BiliException("请使用包含 ep、ss 或 md 编号的剧集或课程链接。");
                var kind = course ? MediaKind.Course : MediaKind.Bangumi;
                var prefix = match.Groups[1].Value.ToLowerInvariant(); var id = match.Groups[2].Value;
                if (prefix == "md")
                {
                    var media = await ApiAsync("https://api.bilibili.com/pgc/review/user?media_id=" + id, ct);
                    if (!media.TryGetProperty("media", out var detail) || detail.Num("season_id") <= 0)
                        throw new BiliException("没有找到对应的番剧。");
                    id = detail.Num("season_id").ToString(); prefix = "ss";
                }
                var endpoint = kind == MediaKind.Course ? "pugv/view/web/season" : "pgc/view/web/season";
                var data = await ApiAsync($"https://api.bilibili.com/{endpoint}?{(prefix == "ep" ? "ep_id" : "season_id")}={id}", ct);
                var title = data.Str("title"); var cover = data.Str("cover");
                var episodes = new List<JsonElement>();
                if (data.TryGetProperty("episodes", out var main) && main.ValueKind == JsonValueKind.Array) episodes.AddRange(main.EnumerateArray());
                if (data.TryGetProperty("section", out var sections) && sections.ValueKind == JsonValueKind.Array)
                    foreach (var section in sections.EnumerateArray())
                        if (section.ValueKind == JsonValueKind.Object && section.TryGetProperty("episodes", out var eps) &&
                            eps.ValueKind == JsonValueKind.Array) episodes.AddRange(eps.EnumerateArray());
                catalog = new(title, episodes.Where(e => e.Num("id") > 0).DistinctBy(e => e.Num("id")).Select((e, i) =>
                {
                    var ep = e.Num("id");
                    return new MediaItem($"{kind}:{ep}", title,
                        string.Join(" ", new[] { e.Str("title"), e.Str("long_title") }.Where(s => s.Length > 0)),
                        e.Str("cover", cover), kind, e.Num("aid"), e.Str("bvid"), e.Num("cid"), ep, i + 1,
                        $"https://www.bilibili.com/{(kind == MediaKind.Course ? "cheese" : "bangumi")}/play/ep{ep}", CollectionTitle: title);
                }).ToArray());
                catalog = catalog with { Items = catalog.Items.Select(i => i with { PartCount = catalog.Items.Count }).ToArray() };
                if (prefix == "ep") catalog = catalog with { TargetItemId = catalog.Items.FirstOrDefault(e => e.EpisodeId.ToString() == id)?.Id };
            }
            else if (uri.Host.StartsWith("live."))
                throw new BiliException("这是直播间链接。请提供已发布回放的视频链接；首版不录制正在直播的内容。");
            else throw new BiliException("暂不识别此链接。请提供视频、收藏夹、合集、UP 主投稿、番剧分集或课程链接。");
            // Retain each explicitly linked target even when another link already exposed its catalog.
            var items = catalog.Items.Where(i => seen.Add(i.Id) || i.Id == catalog.TargetItemId).ToArray();
            if (items.Length > 0) catalogs.Add(catalog with { Items = items });
        }
        if (catalogs.Count == 0) throw new BiliException("没有找到可下载条目。");
        return catalogs;
    }

    private readonly Dictionary<string, (Uri Target, DateTimeOffset Until)> shortCache = new();
    private readonly SemaphoreSlim shortGate = new(1);
    private readonly SemaphoreSlim signingGate = new(1);
    private sealed record SigningCache(JsonElement Keys, DateTimeOffset Until);
    private SigningCache? signingKeys;
    private async Task<Uri> ExpandAsync(Uri uri, CancellationToken ct)
    {
        if (!LinkParser.IsBiliShortHost(uri.Host)) return uri;
        await shortGate.WaitAsync(ct);
        try {
            var original = uri.GetLeftPart(UriPartial.Query);
            if (shortCache.TryGetValue(original, out var hit) && hit.Until > DateTimeOffset.UtcNow) return hit.Target;
            using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct); budget.CancelAfter(TimeSpan.FromSeconds(10));
            var visited = new HashSet<string>();
            for (var i = 0; i < 6; i++) {
                if (!LinkParser.IsAllowed(uri)) throw new BiliException("链接跳转到了不支持的网站。");
                if (!LinkParser.IsBiliShortHost(uri.Host)) break;
                if (!visited.Add(uri.AbsoluteUri)) throw new BiliException("短链接发生循环跳转。");
                if (uri.Scheme == "http") uri = new UriBuilder(uri) { Scheme = "https", Port = -1 }.Uri;
                using var hop = CancellationTokenSource.CreateLinkedTokenSource(budget.Token); hop.CancelAfter(TimeSpan.FromSeconds(4));
                using var request = new HttpRequestMessage(HttpMethod.Get, uri);
                var generation = SessionGeneration;
                using var response = await http.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, hop.Token);
                if (response.StatusCode is HttpStatusCode.PreconditionFailed or HttpStatusCode.Unauthorized) {
                    var kind = response.StatusCode == HttpStatusCode.PreconditionFailed ? BiliErrorKind.RequestRestricted : BiliErrorKind.LoginRequired;
                    if (kind == BiliErrorKind.LoginRequired) ApplySessionResponse(generation, SessionState.Expired);
                    throw new BiliException(AuthRecovery.Message(kind, SessionState), kind, (int)response.StatusCode);
                }
                if (BiliMediaCdn.IsRedirect(response.StatusCode) && response.Headers.Location is { } location &&
                    Uri.TryCreate(uri, location, out var target))
                    uri = target;
                else throw new BiliException("短链接无法跳转，请使用完整视频链接。");
            }
            if (!LinkParser.IsAllowed(uri)) throw new BiliException("链接跳转到了不支持的网站。");
            if (LinkParser.IsBiliShortHost(uri.Host)) throw new BiliException("短链接跳转次数过多。");
            if (shortCache.Count >= 128) shortCache.Remove(shortCache.Keys.First());
            shortCache[original] = (uri, DateTimeOffset.UtcNow.AddMinutes(10));
            return uri;
        } catch (OperationCanceledException) when (!ct.IsCancellationRequested) { throw new BiliException("短链接连接超时，请重试或使用完整链接。"); }
        finally { shortGate.Release(); }
    }
    private async Task<JsonElement> SigningKeysAsync(CancellationToken ct) {
        await signingGate.WaitAsync(ct);
        try {
            if (signingKeys is { } cached && cached.Until > DateTimeOffset.UtcNow) return cached.Keys;
            var keys = (await ApiAsync("https://api.bilibili.com/x/web-interface/nav", ct)).GetProperty("wbi_img").Clone();
            signingKeys = new(keys, DateTimeOffset.UtcNow.AddHours(1)); return keys;
        } finally { signingGate.Release(); }
    }

    private async Task<JsonElement> PlayInfoAsync(MediaItem item, int quality, CancellationToken ct)
    {
        var parameters = new Dictionary<string, string> { ["cid"] = item.Cid.ToString(), ["qn"] = quality.ToString(),
            ["fnval"] = "4048", ["fnver"] = "0", ["fourk"] = "1" };
        string url;
        if (item.Kind == MediaKind.Video)
        {
            parameters["bvid"] = item.Bvid;
            url = await SignedPlayerUrlAsync("playurl", parameters, ct);
        }
        else
        {
            parameters["ep_id"] = item.EpisodeId.ToString();
            if (item.Kind == MediaKind.Bangumi) parameters["avid"] = item.Aid.ToString();
            url = "https://api.bilibili.com/" + (item.Kind == MediaKind.Course ? "pugv/player/web/playurl" : "pgc/player/web/playurl") + "?" +
                string.Join("&", parameters.Select(p => $"{p.Key}={Uri.EscapeDataString(p.Value)}"));
        }
        var data = await ApiAsync(url, ct);
        if (data.Num("is_drm") != 0 || data.Num("drm_tech_type") != 0)
            throw new BiliException("此内容的视频源受保护，无法导出为普通视频文件。");
        if (data.Num("is_preview") != 0) throw new BiliException("当前仅能获取试看内容，请登录有完整观看权限的账号。");
        return data;
    }

    private Task<JsonElement> FetchVideoAsync(string id, CancellationToken ct) =>
        ApiAsync("https://api.bilibili.com/x/web-interface/view?" +
            (id.StartsWith("av", StringComparison.OrdinalIgnoreCase) ? "aid=" + id[2..] : "bvid=" + id), ct);

    private static MediaCatalog ReadVideoCatalog(JsonElement data, int page)
    {
        var title = data.Str("title");
        var bvid = data.Str("bvid");
        if (!data.TryGetProperty("pages", out var list) || list.ValueKind != JsonValueKind.Array)
            throw new BiliException("没有找到可下载的分 P。");
        var pages = list.EnumerateArray().ToArray();
        var items = pages.Select((part, i) => (part, i)).Where(row => row.part.Num("cid") > 0).Select(row =>
        {
            var (part, i) = row;
            return new MediaItem($"video:{part.Num("cid")}", title, part.Str("part"),
            data.Str("pic"), MediaKind.Video, data.Num("aid"), bvid, part.Num("cid"), 0, i + 1,
            $"https://www.bilibili.com/video/{bvid}?p={i + 1}", pages.Length,
            CollectionTitle: pages.Length > 1 ? title : null);
        }).ToArray();
        return new(title, items, items.FirstOrDefault(item => item.Index == page)?.Id);
    }

    private Task<string> SignedPlayerUrlAsync(string endpoint, Dictionary<string, string> parameters, CancellationToken ct) =>
        SignedApiUrlAsync("x/player/wbi/" + endpoint, parameters, ct);

    private async Task<string> SignedApiUrlAsync(string endpoint, Dictionary<string, string> parameters, CancellationToken ct)
    {
        var wbi = await SigningKeysAsync(ct);
        static string Key(string url) => Path.GetFileNameWithoutExtension(new Uri(url).AbsolutePath);
        return "https://api.bilibili.com/" + endpoint + "?" + WbiSigner.Sign(parameters,
            Key(wbi.Str("img_url")), Key(wbi.Str("sub_url")), DateTimeOffset.UtcNow.ToUnixTimeSeconds());
    }

    public async Task<string?> GetSubtitlesAsync(MediaItem item, CancellationToken ct = default)
    {
        if (item.Cid <= 0 || (item.Aid <= 0 && string.IsNullOrWhiteSpace(item.Bvid))) return null;
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(15));
        try
        {
            var parameters = new Dictionary<string, string> { ["cid"] = item.Cid.ToString(System.Globalization.CultureInfo.InvariantCulture) };
            if (!string.IsNullOrWhiteSpace(item.Bvid)) parameters["bvid"] = item.Bvid;
            else parameters["aid"] = item.Aid.ToString(System.Globalization.CultureInfo.InvariantCulture);
            if (item.EpisodeId > 0) parameters["ep_id"] = item.EpisodeId.ToString(System.Globalization.CultureInfo.InvariantCulture);
            var url = await SignedPlayerUrlAsync("v2", parameters, budget.Token);
            var data = await ApiAsync(url, budget.Token);
            if (data.ValueKind != JsonValueKind.Object || !data.TryGetProperty("subtitle", out var subtitle) ||
                subtitle.ValueKind != JsonValueKind.Object || !subtitle.TryGetProperty("subtitles", out var tracks) ||
                tracks.ValueKind != JsonValueKind.Array) return null;

            var original = subtitle.Str("lan");
            var candidates = tracks.EnumerateArray()
                .OrderBy(t => VideoSubtitles.LanguageRank(t.Str("lan"), original,
                    t.Num("ai_type") != 0 || t.Str("lan").StartsWith("ai-", StringComparison.OrdinalIgnoreCase)))
                .Select(t => VideoSubtitles.BiliCaptionUri(t.Str("subtitle_url"))).OfType<Uri>().Distinct();
            foreach (var candidate in candidates)
            {
                try
                {
                    using var response = await http.GetAsync(candidate, HttpCompletionOption.ResponseHeadersRead, budget.Token);
                    if (!response.IsSuccessStatusCode) continue;
                    await using var body = await response.Content.ReadAsStreamAsync(budget.Token);
                    var bytes = await PortableLinkImport.ReadBoundedAsync(body, 4 * 1024 * 1024, "字幕文件过大。", budget.Token);
                    using var document = JsonDocument.Parse(bytes);
                    if (VideoSubtitles.ToSrt(document.RootElement) is { } srt) return srt;
                }
                catch (Exception ex) when (ex is JsonException or HttpRequestException or IOException or InvalidDataException) { }
            }
            return null;
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return null; }
    }

    public async Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default)
    {
        var data = await PlayInfoAsync(item, 127, ct);
        return Variants(data);
    }

    public async Task<IReadOnlyList<(AudioTrack Track, StreamPart[] Parts)>> AudioAsync(MediaItem item, CancellationToken ct) =>
        AudioMedia.BiliTracks(await PlayInfoAsync(item, 127, ct), item.Cid);

    private static bool CompatibleVideo(JsonElement v) => v.Num("id") is > 0 and <= int.MaxValue &&
        v.Num("drm_tech_type") == 0 && (v.Num("codecid") == 7 || v.Str("codecs").StartsWith("avc"));

    private static bool HasSource(StreamPart part) =>
        part.Backups.Prepend(part.Url).Any(url => Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri) && BiliMediaCdn.SecureUri(uri) != null);

    public static IReadOnlyList<MediaVariant> Variants(JsonElement data, bool requireSource = false)
    {
        bool Eligible(JsonElement v) => CompatibleVideo(v) && (!requireSource || HasSource(Part(v, "")));
        if (data.ValueKind != JsonValueKind.Object) throw new BiliException("B 站接口响应格式发生变化。");
        if (data.TryGetProperty("dash", out var dash) && dash.ValueKind == JsonValueKind.Object &&
            dash.TryGetProperty("video", out var videos) && videos.ValueKind == JsonValueKind.Array &&
            videos.EnumerateArray().Any(Eligible))
            return videos.EnumerateArray().Where(Eligible)
                .Select(v => new MediaVariant((int)v.Num("id"), QualityLabel((int)v.Num("id")), (int)v.Num("height"), "H.264", MediaSize.Estimate(data, v), BurnSource: MediaSize.ExtractDashBurnSource(data, v)))
                .DistinctBy(v => v.Quality).OrderBy(v => v.Quality).ToArray();
        if (data.TryGetProperty("durl", out var durl) && durl.ValueKind == JsonValueKind.Array && durl.GetArrayLength() > 0 &&
            durl.EnumerateArray().All(row => row.ValueKind == JsonValueKind.Object &&
                (!requireSource || HasSource(ProgressivePart(row, "")))) && data.Num("quality") is > 0 and <= int.MaxValue)
            return [new((int)data.Num("quality"), QualityLabel((int)data.Num("quality")), 0, "H.264", MediaSize.Progressive(durl), BurnSource: MediaSize.ExtractProgressiveBurnSource(data, durl, (int)data.Num("quality")))];
        throw new BiliException("没有可导出的兼容视频流，请检查登录状态和观看权限。");
    }

    public async Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default)
    {
        var data = await PlayInfoAsync(item, quality, ct);
        var variants = Variants(data, requireSource: true);
        var selected = variants.Where(v => v.Quality <= quality).MaxBy(v => v.Quality)
            ?? throw new BiliException("没有符合所选画质上限的 H.264 视频，请重新选择画质。");
        if (data.TryGetProperty("dash", out var dash) && dash.ValueKind == JsonValueKind.Object &&
            dash.TryGetProperty("video", out var videos) && videos.ValueKind == JsonValueKind.Array &&
            videos.EnumerateArray().FirstOrDefault(v => v.Num("id") == selected.Quality && CompatibleVideo(v) && HasSource(Part(v, ""))) is
                { ValueKind: JsonValueKind.Object } video)
        {
            StreamPart? audio = null;
            if (dash.TryGetProperty("audio", out var audioArray) && audioArray.ValueKind == JsonValueKind.Array && audioArray.GetArrayLength() > 0)
            {
                var aac = audioArray.EnumerateArray().Where(a => a.Str("codecs").StartsWith("mp4a") &&
                    a.Num("drm_tech_type") == 0 && HasSource(Part(a, "")));
                if (!aac.Any()) throw new BiliException("没有兼容的 AAC 音频，无法生成默认格式。");
                var a = aac.MaxBy(a => a.Num("bandwidth"));
                audio = Part(a, $"audio-{a.Num("id")}");
            }
            return new(selected, [Part(video, $"video-{item.Cid}-{selected.Quality}-avc")], audio);
        }
        return new(selected, data.GetProperty("durl").EnumerateArray()
            .Select((v, i) => ProgressivePart(v, $"progressive-{item.Cid}-{selected.Quality}-{i}")).ToArray(), null);
    }

    private static StreamPart ProgressivePart(JsonElement value, string key) => new(key,
        value.Str("url"), value.StringArray("backup_url").Concat(value.StringArray("backupUrl")).Distinct().ToArray());

    private static StreamPart Part(JsonElement value, string key) => new(key,
        value.Str("baseUrl", value.Str("base_url")), value.StringArray("backupUrl").Concat(value.StringArray("backup_url")).Distinct().ToArray());
    public static string QualityLabel(int q) => q switch { 6 => "240p", 16 => "360p", 32 => "480p", 64 => "720p", 74 => "720p 60帧", 80 => "1080p", 112 => "1080p 高码率", 116 => "1080p 60帧", 120 => "4K", 125 => "HDR", 126 => "杜比视界", 127 => "8K", _ => $"画质 {q}" };
    public static Dictionary<string, string> ParseQuery(Uri uri) => uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries)
        .Select(x => x.Split('=', 2)).GroupBy(x => Uri.UnescapeDataString(x[0]))
        .ToDictionary(g => g.Key, g => Uri.UnescapeDataString(g.Last().ElementAtOrDefault(1) ?? ""));
    [GeneratedRegex(@"/video/(BV[0-9a-zA-Z]{10}|av\d+)", RegexOptions.IgnoreCase)] private static partial Regex VideoPath();
    [GeneratedRegex(@"/(ep|ss|md)(\d+)", RegexOptions.IgnoreCase)] private static partial Regex EpisodePath();
    public void Dispose()
    {
        http.Dispose();
        danmakuHttp.Dispose();
    }
}

public static class JsonFields
{
    public static string Str(this JsonElement element, string name, string fallback = "") =>
        element.ValueKind == JsonValueKind.Object && element.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() ?? fallback : fallback;
    public static long Num(this JsonElement element, string name) => element.ValueKind == JsonValueKind.Object && element.TryGetProperty(name, out var value) ?
        value.ValueKind == JsonValueKind.Number && value.TryGetInt64(out var n) ? n : value.ValueKind == JsonValueKind.True ? 1 : 0 : 0;
    public static string[] StringArray(this JsonElement e, string name) => e.ValueKind == JsonValueKind.Object && e.TryGetProperty(name, out var array) && array.ValueKind == JsonValueKind.Array ?
        array.EnumerateArray().Where(x => x.ValueKind == JsonValueKind.String).Select(x => x.GetString()!).ToArray() : [];
}
