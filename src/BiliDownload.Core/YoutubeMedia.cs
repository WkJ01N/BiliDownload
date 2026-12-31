using System.Diagnostics;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public sealed record YoutubeLink(string? Video, string? Playlist, bool Music = false)
{
    public string Canonical => (Music ? "https://music.youtube.com/" : "https://www.youtube.com/") +
        (Video == null ? "playlist?list=" + Playlist : "watch?v=" + Video + (Playlist == null ? "" : "&list=" + Playlist));

    public static YoutubeLink? Parse(Uri uri)
    {
        if (!uri.IsAbsoluteUri || uri.Scheme is not ("http" or "https") || !uri.IsDefaultPort || uri.UserInfo != "") return null;
        var path = uri.AbsolutePath.TrimEnd('/');
        var query = BiliClient.ParseQuery(uri);
        string? video;
        if (uri.IdnHost == "youtu.be")
            video = path.StartsWith("/shorts/", StringComparison.Ordinal) ? path[8..] : path.TrimStart('/');
        else if (uri.IdnHost is "youtube.com" or "www.youtube.com" or "m.youtube.com" or "music.youtube.com")
        {
            if (path == "/watch") video = query.GetValueOrDefault("v");
            else if (path.StartsWith("/shorts/", StringComparison.Ordinal)) video = path[8..];
            else if (path.StartsWith("/live/", StringComparison.Ordinal)) video = path[6..];
            else if (path.StartsWith("/embed/", StringComparison.Ordinal)) video = path[7..];
            else if (path.StartsWith("/v/", StringComparison.Ordinal)) video = path[3..];
            else if (path == "/playlist") video = null;
            else return null;
        }
        else return null;
        if (video != null && !Regex.IsMatch(video, @"\A[A-Za-z0-9_-]{11}\z")) return null;
        var list = query.GetValueOrDefault("list");
        if (list != null && !Regex.IsMatch(list, @"\A[A-Za-z0-9_-]{2,128}\z")) list = null;
        return video == null && list == null ? null : new(video, list, uri.IdnHost == "music.youtube.com");
    }
}

public sealed record PlaylistCursor(string Id, int Start, bool Music = false, string? CollectionTitle = null,
    BiliCollectionLink? BiliCollection = null);
public record DownloadedTracks(IReadOnlyList<string> Video, string? Audio, int Quality, string? Format,
    string? DirectFile = null, string? DirectExtension = null, bool IsUgoira = false);

public sealed class YoutubeEngine(Func<string?> executable, string script, Func<string?> cookies,
    Func<string?>? xCookies = null, Func<Uri, string?>? proxy = null,
    Func<BridgePlatform, string?>? platformCookies = null,
    Func<NetworkSettings>? network = null)
{
    public async Task<JsonElement> RunAsync(object request, CancellationToken ct, string? work = null,
        Action<double>? progress = null, DownloadTransfer? transfer = null)
    {
        var payload = JsonSerializer.SerializeToNode(request)!.AsObject();
        var platform = (string?)payload["platform"];
        var x = platform == "x";
        var external = ExternalMediaLink.FromWire(platform);
        var link = external == null ? null : ExternalMediaLink.Parse((string?)payload["url"]);
        if (external != null && link?.Platform != external) throw ExternalFailure(external.Value, "InvalidLink");
        BiliException BridgeFailure(string? code) => external is { } source ? ExternalFailure(source, code) : x ? XFailure(code) : Failure(code);
        var python = executable() ?? throw (external != null || x ? BridgeFailure("Engine") : new BiliException("请安装 YouTube 下载组件。", BiliErrorKind.YoutubeComponent));
        var directory = Path.GetDirectoryName(python)!;
        var start = new ProcessStartInfo(python) { UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardInputEncoding = new UTF8Encoding(false), StandardOutputEncoding = Encoding.UTF8, WorkingDirectory = work ?? directory };
        foreach (string arg in new[] { "-I", "-B", "-X", "utf8", script, Path.Combine(directory, "yt-dlp"), Path.Combine(directory, "qjs.exe") })
            start.ArgumentList.Add(arg);
        if (link != null)
        {
            payload["url"] = link.RequestUrl;
            payload.Remove("cookies");
            if (ExternalMediaLink.SupportsLoginSession(link.Platform) &&
                platformCookies?.Invoke(link.Platform) is { Length: > 0 } extCookies)
            {
                payload["platformCookies"] = extCookies;
            }
            else
            {
                payload.Remove("platformCookies");
            }
        }
        else payload["cookies"] = x ? xCookies?.Invoke() : cookies();
        if (proxy != null)
        {
            var target = new Uri(link?.Canonical ?? (x ? "https://x.com" : (bool?)payload["music"] == true
                ? "https://music.youtube.com" : "https://www.youtube.com"));
            var proxyAddress = await Task.Run(() => proxy(target), ct);
            if (proxyAddress != null) payload["proxy"] = proxyAddress;
        }
        if (network?.Invoke() is { } net)
        {
            if (net.PreferIpv4) payload["preferIpv4"] = true;
            payload["connectTimeout"] = net.EffectiveConnectTimeoutSeconds;
            payload["retryCount"] = net.EffectiveRetryCount;
        }
        var rateFile = work != null && transfer != null ? Path.Combine(work, ".bilidownload-rate") : null;
        var limit = transfer?.SpeedLimitKbPerSecond ?? 0;
        if (rateFile != null)
        {
            payload["taskSpeedLimitKbPerSecond"] = limit;
            await File.WriteAllTextAsync(rateFile, limit.ToString(System.Globalization.CultureInfo.InvariantCulture), ct);
        }
        var requestJson = payload.ToJsonString();
        using var process = Process.Start(start) ?? throw (external != null ? BridgeFailure("Engine") :
            new BiliException("YouTube 组件无法启动。", BiliErrorKind.YoutubeComponent));
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        if (work == null) deadline.CancelAfter(TimeSpan.FromMinutes(2));
        using var rateUpdates = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var watch = rateFile != null ? WatchRateAsync(rateFile, limit, transfer!, rateUpdates.Token) : Task.CompletedTask;
        try
        {
            return await ExchangeAsync(process, requestJson, BridgeFailure, deadline.Token, progress, transfer);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested)
        {
            throw new BiliException((external is { } source ? ExternalMediaLink.Label(source) : x ? "X" : "YouTube") + " 响应超时，请稍后重试。");
        }
        finally
        {
            rateUpdates.Cancel();
            await watch;
        }
    }

    internal static async Task<JsonElement> ExchangeAsync(Process process, string request, Func<string?, BiliException> failureFor,
        CancellationToken ct, Action<double>? progress, DownloadTransfer? transfer)
    {
        using var registration = ct.Register(() => MediaDownloader.KillProcess(process));
        var errors = process.StandardError.BaseStream.CopyToAsync(Stream.Null);
        try
        {
            await process.StandardInput.WriteLineAsync(request.AsMemory(), ct);
            process.StandardInput.Close();
            JsonElement? result = null;
            while (await process.StandardOutput.ReadLineAsync(ct) is { } line)
            {
                using var doc = JsonDocument.Parse(line);
                var data = doc.RootElement;
                if (data.TryGetProperty("error", out var failure)) throw failureFor(failure.GetString());
                if (data.TryGetProperty("progress", out var fraction)) progress?.Invoke(Math.Clamp(fraction.GetDouble(), 0, 1));
                if (transfer != null && data.TryGetProperty("transferBytes", out var bytes) && bytes.TryGetInt64(out var count))
                {
                    long? remaining = data.TryGetProperty("remainingBytes", out var length) &&
                        length.ValueKind == JsonValueKind.Number && length.TryGetInt64(out var remainingCount) ? remainingCount : null;
                    transfer.Report(count, remaining);
                }
                if (data.TryGetProperty("result", out var value)) result = value.Clone();
            }
            await process.WaitForExitAsync(ct);
            ct.ThrowIfCancellationRequested();
            return result ?? throw failureFor("Engine");
        }
        catch (IOException) when (ct.IsCancellationRequested)
        {
            // Killing the bridge may close its pipe while the request is being written.
            throw new OperationCanceledException(ct);
        }
        finally
        {
            MediaDownloader.KillProcess(process);
            // The next attempt uses the same directory. Killing is asynchronous even on Windows.
            await Task.WhenAll(process.WaitForExitAsync(), errors);
        }
    }

    private static async Task WatchRateAsync(string path, int previous, DownloadTransfer transfer, CancellationToken ct)
    {
        using var timer = new PeriodicTimer(TimeSpan.FromMilliseconds(100));
        try
        {
            while (await timer.WaitForNextTickAsync(ct))
            {
                var limit = transfer.SpeedLimitKbPerSecond;
                if (limit == previous) continue;
                try
                {
                    await File.WriteAllTextAsync(path, limit.ToString(System.Globalization.CultureInfo.InvariantCulture), ct);
                    previous = limit;
                }
                catch (IOException) { }
            }
        }
        catch (OperationCanceledException) when (ct.IsCancellationRequested) { }
    }
    internal static BiliException XFailure(string? code) => code switch {
        "SessionRequired" => new("此帖子需要登录 X，请导入自己的 X 会话后重试。", BiliErrorKind.XSession),
        "SessionExpired" => new("X 会话已失效，请更新会话后重试。", BiliErrorKind.XSession),
        "Restricted" => new("X 暂时限制了请求，请稍后重试。"),
        "Forbidden" => new("当前账号没有访问此帖子的权限。"),
        "Deleted" => new("此 X 帖子已删除。"),
        "Network" => new("无法连接 X，请检查网络后重试。"),
        "Storage" => Failure(code),
        "InvalidProxy" => new("代理地址格式无效，请检查网络与代理设置。"),
        "TrackChanged" => new("帖子附件已变更，请重新解析。", BiliErrorKind.TrackChanged),
        "NoFormat" => new("此附件没有可下载的格式。"),
        "Engine" => new("请在设置中安装或更新 YouTube / X 下载组件。", BiliErrorKind.XComponent),
        _ => new("此 X 帖子暂时不可用。")
    };
    internal static BiliException Failure(string? kind) => kind switch
    {
        "SessionRequired" => new("该视频需要 YouTube 账号。请导入会话后重试。", BiliErrorKind.YoutubeSession),
        "VerifyAccount" => new("YouTube 要求验证账号。请在 YouTube 登录并确认可以播放，再到设置中导入或更新会话。", BiliErrorKind.YoutubeSession),
        "SessionExpired" => new("YouTube 会话已失效或账号无权访问，请检查账号或替换会话。", BiliErrorKind.YoutubeSession),
        "Membership" => new("该账号没有此视频所需的频道会员资格。", BiliErrorKind.YoutubeSession),
        "Protected" => new("此视频受 DRM 保护，无法直接下载。如需保存，可使用系统录屏等方式录制。"),
        "Live" => new("回放尚未发布，请稍后重新解析。"),
        "ReplayProcessing" => new("直播已结束，YouTube 正在处理回放，请稍后重新解析。"),
        "Restricted" => new("YouTube 暂时限制了请求，请稍后重试。"),
        "Network" => new("无法连接 YouTube 媒体服务，请检查网络后重试。"),
        "Storage" => new("本地文件写入失败，请检查存储空间和目录权限。"),
        "InvalidProxy" => new("代理地址格式无效，请检查网络与代理设置。"),
        "TrackChanged" => new("所选音轨已不可用，请重新解析并选择音质。", BiliErrorKind.TrackChanged),
        "NoAudio" => new("当前没有可下载的音轨。"),
        "NoFormat" => new("没有符合画质上限的兼容视频与音频格式。"),
        "Engine" => new("YouTube 下载组件无法运行，请在设置中检查组件。", BiliErrorKind.YoutubeComponent),
        _ => new("YouTube 视频或播放列表不可用。")
    };

    internal static BiliException ExternalFailure(BridgePlatform platform, string? code)
    {
        var label = ExternalMediaLink.Label(platform);
        return code switch
        {
            "PlatformLogin" => ExternalMediaLink.SupportsLoginSession(platform)
                ? new($"{label} 要求登录或验证，请到「设置 → 账号与平台会话」登录或导入 {label} 会话后重试。")
                : new($"{label} 要求登录或验证，请在原平台确认内容可以公开播放后重试。"),
            "PlatformRestricted" => platform == BridgePlatform.Bandcamp
                ? new("Bandcamp 触发了人机验证，请手动通过验证后重试。", BiliErrorKind.BandcampVerify)
                : platform == BridgePlatform.Reddit
                    ? new("Reddit 限制了当前网络节点的访问，建议切换代理节点或更新 Reddit 会话后重试。")
                : ExternalMediaLink.SupportsLoginSession(platform)
                    ? new($"{label} 风控暂时限制了请求，建议到「设置 → 账号与平台会话」登录或更新 {label} 会话后重试。")
                    : new($"{label} 风控暂时限制了请求，请稍后重试。"),
            "Network" => new($"无法连接 {label}，请检查网络后重试。"),
            "Storage" => Failure(code),
            "InvalidProxy" => new("代理地址格式无效，请检查网络与代理设置。"),
            "InvalidLink" => new($"请提供有效的 {label} 分享链接。"),
            "TrackChanged" => new("所选格式已不可用，请重新解析。", BiliErrorKind.TrackChanged),
            "NoAudio" => new($"此 {label} 内容没有可下载的音轨。"),
            "NoFormat" => new($"此 {label} 内容没有兼容的视频格式。"),
            "Protected" => new($"此 {label} 内容受 DRM 保护，无法直接下载。如需保存，可使用系统录屏等方式录制。"),
            "Engine" => new($"请在设置中安装或更新媒体下载组件，以解析 {label} 链接。", BiliErrorKind.YoutubeComponent),
            _ => new($"此 {label} 内容暂时不可用，请检查原链接。")
        };
    }
}

public sealed class MediaRouter : IMediaService, IAudioPlanSource, INeteaseService
{
    internal delegate Task<JsonElement> RunBridge(object request, CancellationToken ct, string? work = null,
        Action<double>? progress = null, DownloadTransfer? transfer = null);

    private readonly BiliClient bili;
    private readonly RunBridge runBridge;
    private readonly Func<bool> expand;
    private readonly NeteaseClient? netease;
    private readonly Func<NetworkSettings>? network;

    public MediaRouter(BiliClient bili, YoutubeEngine youtube, Func<bool> expand,
        NeteaseClient? netease = null, Func<NetworkSettings>? network = null)
        : this(bili, expand, youtube.RunAsync, netease, network)
    {
    }

    internal MediaRouter(BiliClient bili, Func<bool> expand, RunBridge runBridge,
        NeteaseClient? netease = null, Func<NetworkSettings>? network = null)
    {
        this.bili = bili;
        this.expand = expand;
        this.runBridge = runBridge;
        this.netease = netease;
        this.network = network;
    }

    public async Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default)
    {
        var links = LinkParser.ExtractSupported(input);
        if (links.Count == 0) throw new BiliException("请粘贴支持的媒体链接。");
        var results = new List<MediaCatalog>();
        foreach (var uri in links)
        {
            if (ExternalMediaLink.Parse(uri) is { } external)
            {
                var info = await runBridge(ExternalRequest(external, "inspect", external.AudioOnly), ct);
                if (info.Str("kind") == "collection" && info.TryGetProperty("items", out var itemsElem) && itemsElem.ValueKind == JsonValueKind.Array)
                {
                    results.Add(ExternalCollection(info, itemsElem, external));
                    continue;
                }
                var item = ExternalItem(info, external);
                results.Add(new(item.Title, [item], item.Id, InitialVariants: external.AudioOnly ? null : Variants(info),
                    InitialAudio: external.AudioOnly ? AudioMedia.YoutubeTracks(info) : null));
                continue;
            }
            if (NeteaseLink.IsShort(uri) || NeteaseLink.Parse(uri) != null)
            {
                if (netease == null) throw new InvalidOperationException("网易云音乐组件尚未初始化。");
                results.AddRange(await netease.ResolveAsync(uri.AbsoluteUri, ct));
                continue;
            }
            var post = XLink.Parse(uri);
            if (XLink.IsShort(uri))
            {
                using var http = network == null ? null : new HttpClient(NetworkSettings.CreateHandler(network, allowAutoRedirect: false));
                post = await XLink.ExpandAsync(uri, ct, http);
            }
            if (post != null) {
                var info = await runBridge(new { platform = "x", op = "inspect", id = post.PostId }, ct);
                results.Add(XPost.Read(info, post)); continue;
            }
            if (YoutubeLink.Parse(uri) is not { } link) { results.AddRange(await bili.ResolveAsync(uri.AbsoluteUri, ct)); continue; }
            if (link.Playlist != null && (link.Video == null || expand()))
            {
                var page = await PageAsync(new(link.Playlist, 1, link.Music), ct);
                var items = page.Items.ToList();
                while (page.More != null && (items.Count == 0 || link.Video != null && items.All(i => i.YoutubeId != link.Video)))
                {
                    page = await PageAsync(page.More, ct);
                    items.AddRange(page.Items);
                }
                var collectionTitle = string.IsNullOrWhiteSpace(page.Title) ? null : page.Title;
                if (collectionTitle != null)
                {
                    for (var i = 0; i < items.Count; i++)
                        if (items[i].CollectionTitle == null) items[i] = items[i] with { CollectionTitle = collectionTitle };
                }
                if (link.Video != null && items.All(i => i.YoutubeId != link.Video))
                    items.Add(ToItem(await Inspect(link.Video, ct, link.Music), music: link.Music, collectionTitle: collectionTitle));
                results.Add(page with { Items = items, TargetItemId = link.Video == null ? null : (link.Music ? "ytm:" : "yt:") + link.Video });
            }
            else
            {
                var info = await Inspect(link.Video!, ct, link.Music);
                var item = ToItem(info, music: link.Music);
                results.Add(new(item.Title, [item], item.Id, InitialVariants: link.Music ? null : Variants(info), InitialAudio: link.Music ? AudioMedia.YoutubeTracks(info) : null));
            }
        }
        return results;
    }
    public async Task<MediaCatalog> PageAsync(PlaylistCursor cursor, CancellationToken ct)
    {
        if (cursor.BiliCollection != null) return await bili.PageAsync(cursor, ct);
        var info = await runBridge(new { op = "playlist", id = cursor.Id, start = cursor.Start, music = cursor.Music }, ct);
        var next = (int)info.Num("next");
        // Keep the title stable for later pages, including responses without a collection title.
        var title = string.IsNullOrWhiteSpace(cursor.CollectionTitle) ? info.Str("title") : cursor.CollectionTitle;
        var collectionTitle = string.IsNullOrWhiteSpace(title) ? null : title;
        var items = info.GetProperty("items").EnumerateArray().Select(row => ToItem(row, cursor.Id, cursor.Music, collectionTitle)).ToArray();
        return new(title, items, More: next > cursor.Start ? new(cursor.Id, next, cursor.Music, collectionTitle) : null);
    }
    private static MediaItem ToItem(JsonElement row, string? playlist = null, bool music = false, string? collectionTitle = null)
    {
        var id = row.Str("id"); var title = row.Str("title");
        var artist = row.Str("artist"); var album = row.Str("album"); var trackTitle = row.Str("trackTitle");
        var tags = artist.Length > 0 || album.Length > 0 || trackTitle.Length > 0
            ? new MusicTags(trackTitle.Length > 0 ? trackTitle : title, artist, album) : null;
        return new((music ? "ytm:" : "yt:") + id, title, title, row.Str("cover"), MediaKind.Video, 0, "", 0, 0, (int)row.Num("index"),
            new YoutubeLink(id, null, music).Canonical, 1, id, playlist, music, CollectionTitle: collectionTitle, SourceTags: tags);
    }

    internal static MediaCatalog ExternalCollection(JsonElement root, JsonElement itemsElem, ExternalMediaLink source)
    {
        var collectionTitle = root.Str("title") is { Length: > 0 } t ? t : ExternalMediaLink.Label(source.Platform);
        var rawItems = itemsElem.EnumerateArray().ToArray();
        var count = rawItems.Length;
        var list = new List<MediaItem>(count);
        for (var i = 0; i < count; i++)
        {
            var row = rawItems[i];
            var mediaKind = row.Str("mediaType") is { Length: > 0 } mk ? mk : null;
            var attachment = row.Str("attachment") is { Length: > 0 } att ? att : null;
            var ext = row.Str("extension") is { Length: > 0 } e ? e : null;
            var baseItem = ExternalItem(row, source);
            var partTitle = row.Str("partTitle");
            var idx = (int)row.Num("index") is > 0 and var parsedIdx ? parsedIdx : i + 1;
            var isAudio = mediaKind == "audio" || (mediaKind == null && source.AudioOnly);
            list.Add(baseItem with
            {
                PartTitle = partTitle.Length > 0 ? partTitle : baseItem.PartTitle,
                Index = idx,
                PartCount = count,
                Music = isAudio,
                CollectionTitle = count > 1 && source.Platform != BridgePlatform.Osu ? collectionTitle : null,
                ExternalAttachment = attachment,
                ExternalMediaKind = mediaKind,
                ExternalExtension = ext,
            });
        }
        if (list.Count == 0) throw YoutubeEngine.ExternalFailure(source.Platform, "PlatformUnavailable");
        IReadOnlyList<MediaVariant>? initVariants = null;
        IReadOnlyList<AudioTrack>? initAudio = null;
        if (list.Count == 1)
        {
            var single = list[0];
            if (single.IsExternalDirectMedia)
            {
                initVariants = [];
            }
            else if (single.IsExternalAudioItem && rawItems[0].TryGetProperty("variants", out _))
            {
                initAudio = AudioMedia.YoutubeTracks(rawItems[0]);
            }
            else if (rawItems[0].TryGetProperty("variants", out _))
            {
                initVariants = Variants(rawItems[0]);
            }
        }
        var targetId = list.Count == 1 || source.Platform == BridgePlatform.Osu ? list[0].Id : null;
        return new(collectionTitle, list, targetId,
            InitialVariants: initVariants, InitialAudio: initAudio);
    }

    internal static MediaItem ExternalItem(JsonElement row, ExternalMediaLink source)
    {
        var id = row.Str("id");
        if (string.IsNullOrWhiteSpace(id) || id.Length > 128 || id.Any(c => !char.IsAsciiLetterOrDigit(c) && c is not ('_' or '-')))
            throw YoutubeEngine.ExternalFailure(source.Platform, "PlatformUnavailable");
        var title = row.Str("title") is { Length: > 0 } value ? value : id;
        var cover = row.Str("cover", row.Str("thumbnail"));
        if (!Uri.TryCreate(cover, UriKind.Absolute, out var artwork) || artwork.Scheme != "https" || artwork.UserInfo.Length != 0)
            cover = "";
        var tags = new MusicTags(row.Str("trackTitle", title) is { Length: > 0 } trackTitle ? trackTitle : title,
            row.Str("artist"), row.Str("album"), cover);
        var resolved = ExternalMediaLink.Parse(row.Str("url"));
        var canonical = resolved?.Platform == source.Platform && !resolved.IsShort ? resolved.Canonical : source.Canonical;
        var requestUrl = source.Platform == BridgePlatform.Xiaohongshu && (source.IsShort || source.SourceUrl != null) ? source.RequestUrl : null;
        return new(source.WirePlatform + ":" + id, title, tags.Artist, cover, MediaKind.Video, 0, "", 0, 0, 1,
            canonical, Music: source.AudioOnly, SourceTags: tags, ExternalPlatform: source.Platform, ExternalSourceUrl: requestUrl);
    }

    private static ExternalMediaLink ExternalSource(MediaItem item)
    {
        var platform = item.ExternalPlatform!.Value;
        var link = ExternalMediaLink.Parse(item.ExternalSourceUrl) ?? ExternalMediaLink.Parse(item.PageUrl);
        return link?.Platform == platform ? link : throw YoutubeEngine.ExternalFailure(platform, "InvalidLink");
    }

    private static string? ExternalId(MediaItem item, ExternalMediaLink link)
    {
        var prefix = link.WirePlatform + ":";
        return item.Id.StartsWith(prefix, StringComparison.Ordinal) ? item.Id[prefix.Length..] : null;
    }

    private static object ExternalRequest(ExternalMediaLink link, string op, bool audio = false, string? format = null,
        int? height = null, bool? mixed = null, string? id = null, string? attachment = null) => new
    {
        platform = link.WirePlatform, url = link.RequestUrl, id, op, mode = audio ? "audio" : "video", format, height, mixed, attachment
    };

    private static object ExternalRequest(MediaItem item, string op, bool audio = false, string? format = null,
        int? height = null, bool? mixed = null)
    {
        var link = ExternalSource(item);
        return ExternalRequest(link, op, audio, format, height, mixed,
            item.ExternalAttachment != null ? null : ExternalId(item, link), item.ExternalAttachment);
    }

    private Task<JsonElement> Inspect(string id, CancellationToken ct, bool music, bool? audio = null) =>
        runBridge(new { op = "inspect", id, music, mode = (audio ?? music) ? "audio" : "video" }, ct);
    public async Task<IReadOnlyList<AudioTrack>> AudioAsync(MediaItem item, CancellationToken ct = default) =>
        item.Netease != null ? [] :
        item.X is {} x ? x.HasAudio && x.Kind == "video" && x.Variants?.OrderBy(v => v.Height).FirstOrDefault() is {} source
            ? [new AudioTrack(source.FormatId!, "AAC", 0, "", 0, x.Duration, true, source.EstimatedBytes, null, Container:"mp4")] : [] :
        item.ExternalPlatform != null ? AudioMedia.YoutubeTracks(await runBridge(ExternalRequest(item, "inspect", true), ct)) :
        item.YoutubeId == null ? (await bili.AudioAsync(item, ct)).Select(pair => pair.Track).ToArray() :
        AudioMedia.YoutubeTracks(await Inspect(item.YoutubeId, ct, item.Music, audio: true));
    public async Task<DownloadPlan> AudioPlanAsync(MediaItem item, AudioOutput output, CancellationToken ct)
    {
        if (item.Netease != null) throw new InvalidOperationException("网易云音乐使用音频直链下载。");
        if (item.ExternalPlatform != null) throw new InvalidOperationException("该平台使用媒体下载组件获取音轨。");
        var choice = (await bili.AudioAsync(item, ct)).FirstOrDefault(p => p.Track.Id == output.Track.Id && p.Track.Mixed == output.Track.Mixed);
        if (choice.Track == null) throw YoutubeEngine.Failure("TrackChanged");
        return new(new(0, choice.Track.Codec, 0, choice.Track.Codec), choice.Parts, null);
    }
    private static MediaVariant[] Variants(JsonElement info) => info.GetProperty("variants").EnumerateArray().Select(v =>
        new MediaVariant((int)v.Num("height"), v.Num("height") + "p", (int)v.Num("height"), "H.264",
            v.Num("bytes") is > 0 and var bytes ? bytes : null, v.Str("format"))).ToArray();
    public async Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) =>
        item.Netease != null ? NeteaseQuality.Variants(item) :
        item.IsExternalDirectMedia || item.IsExternalAudioItem || item.ExternalAttachment is not null && !item.ExternalAttachment.StartsWith("entry-", StringComparison.Ordinal) ? [] :
        item.ExternalPlatform != null ? Variants(await runBridge(ExternalRequest(item, "inspect"), ct)) :
        item.X is {} x ? x.Variants ?? [] : item.YoutubeId != null ? Variants(await Inspect(item.YoutubeId, ct, item.Music, audio: false)) : await bili.GetVariantsAsync(item, ct);
    public Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default) =>
        item.Netease != null ? throw new InvalidOperationException("网易云音乐使用音频直链下载。") :
        !item.UsesBridge ? bili.GetPlanAsync(item, quality, ct) : throw new InvalidOperationException("该平台使用媒体下载组件获取视频。");
    public async Task<string?> GetSubtitlesAsync(MediaItem item, CancellationToken ct = default)
    {
        if (item.X != null || item.Netease != null || item.ExternalPlatform != null) return null;
        if (!item.UsesBridge) return await bili.GetSubtitlesAsync(item, ct);
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(25));
        try
        {
            var request = new { op = "subtitles", id = item.YoutubeId, music = item.Music };
            var captions = await runBridge(request, budget.Token);
            return VideoSubtitles.ToSrt(captions);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return null; }
    }
    public Task<byte[]?> GetDanmakuAsync(MediaItem item, BiliDanmakuFormat format, CancellationToken ct = default) =>
        bili.GetDanmakuAsync(item, format, ct);
    public Task<IReadOnlyList<DanmakuComment>?> GetDanmakuCommentsAsync(MediaItem item, CancellationToken ct = default) =>
        bili.GetDanmakuCommentsAsync(item, ct);
    public Task<IReadOnlyList<DanmakuComment>?> GetDanmakuCommentsAsync(MediaItem item, bool includeSpecialDms, CancellationToken ct = default) =>
        bili.GetDanmakuCommentsAsync(item, includeSpecialDms, ct);

    async Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct) =>
        await (netease ?? throw new InvalidOperationException("网易云音乐组件尚未初始化。"))
            .FetchAsync(item, quality, workDirectory, progress, ct);
    Task<NeteaseDownload> INeteaseService.FetchSongAsync(MediaItem item, int quality, string workDirectory,
        Action<double>? progress, CancellationToken ct, DownloadTransfer transfer) =>
        (netease ?? throw new InvalidOperationException("网易云音乐组件尚未初始化。"))
            .FetchAsync(item, quality, workDirectory, progress, ct, transfer);
    Task<string?> INeteaseService.GetLyricsAsync(string songId, CancellationToken ct) =>
        netease?.GetLyricsAsync(songId, ct) ?? Task.FromResult<string?>(null);
    public async Task<string> FetchXAsync(DownloadTaskData task, string work, Action<double> progress, CancellationToken ct,
        DownloadTransfer? transfer = null)
    {
        var x = task.Item.X!;
        var result = await runBridge(new { platform = "x", op = "fetch", id = x.PostId, attachment = x.Key,
            format = task.FormatId, height = task.AudioOutput != null ? null : (int?)task.Quality }, ct, work, progress, transfer);
        if (result.Str("extension") != x.Extension) throw YoutubeEngine.XFailure("TrackChanged");
        return Path.Combine(work, "x.track");
    }
    public async Task<DownloadedTracks> FetchAsync(DownloadTaskData task, string work, Action<double> progress, CancellationToken ct,
        DownloadTransfer? transfer = null)
    {
        var external = task.Item.ExternalPlatform != null;
        if (task.Item.IsExternalDirectMedia)
        {
            var directResult = await runBridge(ExternalRequest(task.Item, "fetch"), ct, work, progress, transfer);
            var file = directResult.Str("file");
            var ext = directResult.Str("extension", task.Item.ExternalExtension ?? ".jpg");
            var isUgoira = directResult.TryGetProperty("ugoira", out var u) && u.ValueKind == JsonValueKind.True;
            return new([], null, 0, task.Item.ExternalAttachment, Path.Combine(work, file), ext, isUgoira);
        }
        if (task.AudioOutput is { } audio)
        {
            var request = external ? ExternalRequest(task.Item, "fetch", true, audio.Track.Id, mixed: audio.Track.Mixed) :
                new { op = "fetch", id = task.Item.YoutubeId, music = task.Item.Music, mode = "audio", format = audio.Track.Id, mixed = audio.Track.Mixed };
            await runBridge(request, ct, work, progress, transfer);
            return new([Path.Combine(work, "audio.track")], null, 0, audio.Track.Id);
        }
        var videoRequest = external ? ExternalRequest(task.Item, "fetch", format: task.FormatId, height: task.Quality) :
            new { op = "fetch", id = task.Item.YoutubeId, music = task.Item.Music, height = task.Quality, format = task.FormatId };
        var result = await runBridge(videoRequest, ct, work, progress, transfer);
        if (result.TryGetProperty("file", out var directFileProp) && directFileProp.GetString() is { Length: > 0 } directName)
        {
            var ext = result.Str("extension", task.Item.ExternalExtension ?? ".mp4");
            if (result.TryGetProperty("audio", out var audioBool) && audioBool.ValueKind == JsonValueKind.True && directName == "audio.track")
                return new([Path.Combine(work, directName)], null, 0, result.Str("format"), Path.Combine(work, directName), ext);
            if (directName == "media.track")
                return new([], null, 0, result.Str("format"), Path.Combine(work, directName), ext);
        }
        return new([Path.Combine(work, "video.track")], result.GetProperty("audio").GetBoolean() ? Path.Combine(work, "audio.track") : null,
            (int)result.Num("height"), result.Str("format"));
    }
}
