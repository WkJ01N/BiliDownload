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
        if (uri.IdnHost == "youtu.be") video = path.TrimStart('/');
        else if (uri.IdnHost is "youtube.com" or "www.youtube.com" or "m.youtube.com" or "music.youtube.com")
        {
            if (path == "/watch") video = query.GetValueOrDefault("v");
            else if (path.StartsWith("/shorts/", StringComparison.Ordinal)) video = path[8..];
            else if (path.StartsWith("/live/", StringComparison.Ordinal)) video = path[6..];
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
public record DownloadedTracks(IReadOnlyList<string> Video, string? Audio, int Quality, string? Format);

public sealed class YoutubeEngine(Func<string?> executable, string script, Func<string?> cookies,
    Func<string?>? xCookies = null, Func<Uri, string?>? proxy = null)
{
    public async Task<JsonElement> RunAsync(object request, CancellationToken ct, string? work = null,
        Action<double>? progress = null, DownloadTransfer? transfer = null)
    {
        var payload = JsonSerializer.SerializeToNode(request)!.AsObject();
        bool x = (string?)payload["platform"] == "x";
        var python = executable() ?? throw (x ? XFailure("Engine") : new BiliException("请安装 YouTube 下载组件。", BiliErrorKind.YoutubeComponent));
        var directory = Path.GetDirectoryName(python)!;
        var start = new ProcessStartInfo(python) { UseShellExecute = false, CreateNoWindow = true,
            RedirectStandardInput = true, RedirectStandardOutput = true, RedirectStandardError = true,
            StandardInputEncoding = new UTF8Encoding(false), StandardOutputEncoding = Encoding.UTF8, WorkingDirectory = work ?? directory };
        foreach (string arg in new[] { "-I", "-B", "-X", "utf8", script, Path.Combine(directory, "yt-dlp"), Path.Combine(directory, "qjs.exe") })
            start.ArgumentList.Add(arg);
        payload["cookies"] = x ? xCookies?.Invoke() : cookies();
        if (proxy != null)
        {
            var target = new Uri(x ? "https://x.com" : (bool?)payload["music"] == true
                ? "https://music.youtube.com" : "https://www.youtube.com");
            var proxyAddress = await Task.Run(() => proxy(target), ct);
            if (proxyAddress != null) payload["proxy"] = proxyAddress;
        }
        var rateFile = work != null && transfer != null ? Path.Combine(work, ".bilidownload-rate") : null;
        var limit = transfer?.SpeedLimitKbPerSecond ?? 0;
        if (rateFile != null)
        {
            payload["taskSpeedLimitKbPerSecond"] = limit;
            await File.WriteAllTextAsync(rateFile, limit.ToString(System.Globalization.CultureInfo.InvariantCulture), ct);
        }
        using var process = Process.Start(start) ?? throw new BiliException("YouTube 组件无法启动。", BiliErrorKind.YoutubeComponent);
        using var deadline = CancellationTokenSource.CreateLinkedTokenSource(ct);
        if (work == null) deadline.CancelAfter(TimeSpan.FromMinutes(2));
        using var registration = deadline.Token.Register(() => { try { process.Kill(true); } catch (InvalidOperationException) { } });
        using var rateUpdates = CancellationTokenSource.CreateLinkedTokenSource(ct);
        var watch = rateFile != null ? WatchRateAsync(rateFile, limit, transfer!, rateUpdates.Token) : Task.CompletedTask;
        try
        {
            var errors = process.StandardError.BaseStream.CopyToAsync(Stream.Null);
            await process.StandardInput.WriteLineAsync(payload.ToJsonString().AsMemory(), deadline.Token);
            process.StandardInput.Close();
            JsonElement? result = null;
            while (await process.StandardOutput.ReadLineAsync(deadline.Token) is { } line)
            {
                using var doc = JsonDocument.Parse(line);
                var data = doc.RootElement;
                if (data.TryGetProperty("error", out var failure)) throw (x ? XFailure(failure.GetString()) : Failure(failure.GetString()));
                if (data.TryGetProperty("progress", out var fraction)) progress?.Invoke(Math.Clamp(fraction.GetDouble(), 0, 1));
                if (transfer != null && data.TryGetProperty("transferBytes", out var bytes) && bytes.TryGetInt64(out var count))
                {
                    long? remaining = data.TryGetProperty("remainingBytes", out var length) &&
                        length.ValueKind == JsonValueKind.Number && length.TryGetInt64(out var remainingCount) ? remainingCount : null;
                    transfer.Report(count, remaining);
                }
                if (data.TryGetProperty("result", out var value)) result = value.Clone();
            }
            await process.WaitForExitAsync(deadline.Token); await errors;
            deadline.Token.ThrowIfCancellationRequested();
            return result ?? throw (x ? XFailure("Engine") : Failure("Engine"));
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { throw new BiliException((x ? "X" : "YouTube") + " 响应超时，请稍后重试。"); }
        finally
        {
            try { if (!process.HasExited) process.Kill(true); } catch (InvalidOperationException) { }
            rateUpdates.Cancel();
            await watch;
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
        "InvalidProxy" => new("代理地址格式无效，请检查网络与代理设置。"),
        "TrackChanged" => new("帖子附件已变更，请重新解析。"),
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
        "Protected" => new("此视频受 DRM 保护，无法保存为 MP4。"),
        "Live" => new("回放尚未发布，请稍后重新解析。"),
        "ReplayProcessing" => new("直播已结束，YouTube 正在处理回放，请稍后重新解析。"),
        "Restricted" => new("YouTube 暂时限制了请求，请稍后重试。"),
        "Network" => new("无法连接 YouTube 媒体服务，请检查网络后重试。"),
        "InvalidProxy" => new("代理地址格式无效，请检查网络与代理设置。"),
        "TrackChanged" => new("所选音轨已不可用，请重新解析并选择音质。", BiliErrorKind.TrackChanged),
        "NoAudio" => new("当前没有可下载的音轨。"),
        "NoFormat" => new("没有符合画质上限的 H.264 和 AAC 格式。"),
        "Engine" => new("YouTube 下载组件无法运行，请在设置中检查组件。", BiliErrorKind.YoutubeComponent),
        _ => new("YouTube 视频或播放列表不可用。")
    };
}

public sealed class MediaRouter(BiliClient bili, YoutubeEngine youtube, Func<bool> expand,
    NeteaseClient? netease = null, Func<NetworkSettings>? network = null)
    : IMediaService, IAudioPlanSource, INeteaseService
{
    public async Task<IReadOnlyList<MediaCatalog>> ResolveAsync(string input, CancellationToken ct = default)
    {
        var links = LinkParser.ExtractSupported(input);
        if (links.Count == 0) throw new BiliException("请粘贴 B 站、YouTube、X 或网易云音乐链接。");
        var results = new List<MediaCatalog>();
        foreach (var uri in links)
        {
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
                var info = await youtube.RunAsync(new { platform = "x", op = "inspect", id = post.PostId }, ct);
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
        var info = await youtube.RunAsync(new { op = "playlist", id = cursor.Id, start = cursor.Start, music = cursor.Music }, ct);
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
    private Task<JsonElement> Inspect(string id, CancellationToken ct, bool music = false) => youtube.RunAsync(new { op = "inspect", id, music, mode = music ? "audio" : "video" }, ct);
    public async Task<IReadOnlyList<AudioTrack>> AudioAsync(MediaItem item, CancellationToken ct = default) =>
        item.Netease != null ? [] :
        item.X is {} x ? x.HasAudio && x.Kind == "video" && x.Variants?.OrderBy(v => v.Height).FirstOrDefault() is {} source
            ? [new AudioTrack(source.FormatId!, "AAC", 0, "", 0, x.Duration, true, source.EstimatedBytes, null, Container:"mp4")] : [] :
        item.YoutubeId == null ? (await bili.AudioAsync(item, ct)).Select(pair => pair.Track).ToArray() :
        AudioMedia.YoutubeTracks(await youtube.RunAsync(new { op = "inspect", id = item.YoutubeId, music = item.Music, mode = "audio" }, ct));
    public async Task<DownloadPlan> AudioPlanAsync(MediaItem item, AudioOutput output, CancellationToken ct)
    {
        if (item.Netease != null) throw new InvalidOperationException("网易云音乐使用音频直链下载。");
        var choice = (await bili.AudioAsync(item, ct)).FirstOrDefault(p => p.Track.Id == output.Track.Id && p.Track.Mixed == output.Track.Mixed);
        if (choice.Track == null) throw YoutubeEngine.Failure("TrackChanged");
        return new(new(0, choice.Track.Codec, 0, choice.Track.Codec), choice.Parts, null);
    }
    private static MediaVariant[] Variants(JsonElement info) => info.GetProperty("variants").EnumerateArray().Select(v =>
        new MediaVariant((int)v.Num("height"), v.Num("height") + "p", (int)v.Num("height"), "H.264",
            v.Num("bytes") is > 0 and var bytes ? bytes : null, v.Str("format"))).ToArray();
    public async Task<IReadOnlyList<MediaVariant>> GetVariantsAsync(MediaItem item, CancellationToken ct = default) =>
        item.Netease != null ? NeteaseQuality.Variants(item) :
        item.X is {} x ? x.Variants ?? [] : item.YoutubeId != null ? Variants(await Inspect(item.YoutubeId, ct)) : await bili.GetVariantsAsync(item, ct);
    public Task<DownloadPlan> GetPlanAsync(MediaItem item, int quality, CancellationToken ct = default) =>
        item.Netease != null ? throw new InvalidOperationException("网易云音乐使用音频直链下载。") :
        item.YoutubeId == null ? bili.GetPlanAsync(item, quality, ct) : throw new InvalidOperationException("YouTube uses the component transfer engine.");
    public async Task<string?> GetSubtitlesAsync(MediaItem item, CancellationToken ct = default)
    {
        if (item.X != null || item.Netease != null) return null;
        if (item.YoutubeId is not { } id) return await bili.GetSubtitlesAsync(item, ct);
        using var budget = CancellationTokenSource.CreateLinkedTokenSource(ct);
        budget.CancelAfter(TimeSpan.FromSeconds(25));
        try
        {
            var captions = await youtube.RunAsync(new { op = "subtitles", id, music = item.Music }, budget.Token);
            return VideoSubtitles.ToSrt(captions);
        }
        catch (OperationCanceledException) when (!ct.IsCancellationRequested) { return null; }
    }
    public Task<byte[]?> GetDanmakuAsync(MediaItem item, BiliDanmakuFormat format, CancellationToken ct = default) =>
        bili.GetDanmakuAsync(item, format, ct);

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
        var result = await youtube.RunAsync(new { platform = "x", op = "fetch", id = x.PostId, attachment = x.Key,
            format = task.FormatId, height = task.AudioOutput != null ? null : (int?)task.Quality }, ct, work, progress, transfer);
        if (result.Str("extension") != x.Extension) throw YoutubeEngine.XFailure("TrackChanged");
        return Path.Combine(work, "x.track");
    }
    public async Task<DownloadedTracks> FetchAsync(DownloadTaskData task, string work, Action<double> progress, CancellationToken ct,
        DownloadTransfer? transfer = null)
    {
        if (task.AudioOutput is { } audio)
        {
            await youtube.RunAsync(new { op = "fetch", id = task.Item.YoutubeId, music = task.Item.Music, mode = "audio", format = audio.Track.Id, mixed = audio.Track.Mixed }, ct, work, progress, transfer);
            return new([Path.Combine(work, "audio.track")], null, 0, audio.Track.Id);
        }
        var result = await youtube.RunAsync(new { op = "fetch", id = task.Item.YoutubeId, height = task.Quality, format = task.FormatId }, ct, work, progress, transfer);
        return new([Path.Combine(work, "video.track")], result.GetProperty("audio").GetBoolean() ? Path.Combine(work, "audio.track") : null,
            (int)result.Num("height"), result.Str("format"));
    }
}
