using System.Text.RegularExpressions;

namespace BiliDownload.Core;

public enum BridgePlatform
{
    SoundCloud,
    Douyin,
    Xiaohongshu,
    TikTok,
    Instagram,
    Twitch,
    NicoNico,
    Reddit,
    Vimeo,
    Facebook,
    Bandcamp,
    Pixiv,
    Osu,
}

public sealed partial record ExternalMediaLink(BridgePlatform Platform, string Canonical, bool IsShort = false, string? SourceUrl = null)
{
    public bool AudioOnly => IsAudioOnly(Platform);
    public string WirePlatform => WireName(Platform);
    public string RequestUrl => SourceUrl ?? Canonical;

    public static bool IsAudioOnly(BridgePlatform platform) =>
        platform is BridgePlatform.SoundCloud or BridgePlatform.Bandcamp;

    public static bool SupportsLoginSession(BridgePlatform platform) =>
        platform is BridgePlatform.Douyin or BridgePlatform.Xiaohongshu or BridgePlatform.Instagram
            or BridgePlatform.Pixiv or BridgePlatform.Osu or BridgePlatform.NicoNico
            or BridgePlatform.Facebook or BridgePlatform.TikTok or BridgePlatform.Twitch
            or BridgePlatform.Reddit or BridgePlatform.Bandcamp;

    public static string Label(BridgePlatform platform) => platform switch
    {
        BridgePlatform.SoundCloud => "SoundCloud",
        BridgePlatform.Douyin => "抖音",
        BridgePlatform.Xiaohongshu => "小红书",
        BridgePlatform.TikTok => "TikTok",
        BridgePlatform.Instagram => "Instagram",
        BridgePlatform.Twitch => "Twitch",
        BridgePlatform.NicoNico => "NicoNico",
        BridgePlatform.Reddit => "Reddit",
        BridgePlatform.Vimeo => "Vimeo",
        BridgePlatform.Facebook => "Facebook",
        BridgePlatform.Bandcamp => "Bandcamp",
        BridgePlatform.Pixiv => "Pixiv",
        BridgePlatform.Osu => "osu!",
        _ => "媒体"
    };

    internal static string WireName(BridgePlatform platform) => platform switch
    {
        BridgePlatform.SoundCloud => "soundcloud",
        BridgePlatform.Douyin => "douyin",
        BridgePlatform.Xiaohongshu => "xiaohongshu",
        BridgePlatform.TikTok => "tiktok",
        BridgePlatform.Instagram => "instagram",
        BridgePlatform.Twitch => "twitch",
        BridgePlatform.NicoNico => "niconico",
        BridgePlatform.Reddit => "reddit",
        BridgePlatform.Vimeo => "vimeo",
        BridgePlatform.Facebook => "facebook",
        BridgePlatform.Bandcamp => "bandcamp",
        BridgePlatform.Pixiv => "pixiv",
        BridgePlatform.Osu => "osu",
        _ => throw new ArgumentOutOfRangeException(nameof(platform))
    };

    internal static BridgePlatform? FromWire(string? platform) => platform switch
    {
        "soundcloud" => BridgePlatform.SoundCloud,
        "douyin" => BridgePlatform.Douyin,
        "xiaohongshu" => BridgePlatform.Xiaohongshu,
        "tiktok" => BridgePlatform.TikTok,
        "instagram" => BridgePlatform.Instagram,
        "twitch" => BridgePlatform.Twitch,
        "niconico" => BridgePlatform.NicoNico,
        "reddit" => BridgePlatform.Reddit,
        "vimeo" => BridgePlatform.Vimeo,
        "facebook" => BridgePlatform.Facebook,
        "bandcamp" => BridgePlatform.Bandcamp,
        "pixiv" => BridgePlatform.Pixiv,
        "osu" => BridgePlatform.Osu,
        _ => null
    };

    public static ExternalMediaLink? Parse(string? value) =>
        value is { Length: > 0 and <= 2048 } && Uri.TryCreate(value, UriKind.Absolute, out var uri) ? Parse(uri) : null;

    public static ExternalMediaLink? Parse(Uri uri)
    {
        if (!uri.IsAbsoluteUri || uri.Scheme is not ("http" or "https") || !uri.IsDefaultPort || uri.UserInfo.Length > 0 ||
            uri.OriginalString.Length > 2048 || uri.OriginalString.Any(c => char.IsWhiteSpace(c) || char.IsControl(c) || c == '\\')) return null;

        var host = uri.IdnHost.ToLowerInvariant();
        var path = uri.AbsolutePath.TrimEnd('/');
        if (host.EndsWith(".bandcamp.com", StringComparison.Ordinal))
        {
            var sub = host[..^".bandcamp.com".Length];
            if (BandcampSubdomain().IsMatch(sub) && BandcampMedia().Match(path) is { Success: true } bc)
                return new(BridgePlatform.Bandcamp, $"https://{sub}.bandcamp.com/{bc.Groups[1].Value}/{bc.Groups[2].Value}");
            return null;
        }

        return host switch
        {
            "soundcloud.com" or "www.soundcloud.com" or "m.soundcloud.com" when SoundCloudSet().IsMatch(path) || SoundCloudTrack().IsMatch(path) =>
                new(BridgePlatform.SoundCloud, "https://soundcloud.com" + path),
            "on.soundcloud.com" when ShortToken().IsMatch(path) =>
                new(BridgePlatform.SoundCloud, "https://on.soundcloud.com" + path, true),
            "www.douyin.com" or "douyin.com" => ParseDouyin(uri, path),
            "iesdouyin.com" or "www.iesdouyin.com" or "m.douyin.com" => ParseDouyinShare(path),
            "v.douyin.com" when ShortToken().IsMatch(path) =>
                new(BridgePlatform.Douyin, "https://v.douyin.com" + path, true),
            "www.xiaohongshu.com" or "xiaohongshu.com" when ParseXiaohongshuNoteId(path) is { } xhsId =>
                Xiaohongshu(uri, xhsId),
            "xhslink.com" or "www.xhslink.com" when XiaohongshuShort().IsMatch(path) =>
                new(BridgePlatform.Xiaohongshu, "https://xhslink.com" + path, true),
            "vm.tiktok.com" or "vt.tiktok.com" when ShortToken().IsMatch(path) =>
                new(BridgePlatform.TikTok, $"https://{host}{path}", true),
            "tiktok.com" or "www.tiktok.com" or "m.tiktok.com" => ParseTikTok(path),
            "instagram.com" or "www.instagram.com" or "m.instagram.com" or "instagr.am" => ParseInstagram(path),
            "clips.twitch.tv" when TwitchClipSlug().Match(path) is { Success: true } clip =>
                new(BridgePlatform.Twitch, "https://clips.twitch.tv/" + clip.Groups[1].Value),
            "twitch.tv" or "www.twitch.tv" or "m.twitch.tv" => ParseTwitch(path),
            "nicovideo.jp" or "www.nicovideo.jp" or "sp.nicovideo.jp" or "m.nicovideo.jp" => ParseNicoNico(path),
            "nico.ms" when NicoShort().Match(path) is { Success: true } nicoMs =>
                new(BridgePlatform.NicoNico, "https://www.nicovideo.jp/watch/" + nicoMs.Groups[1].Value),
            "v.redd.it" when RedditVideoShort().Match(path) is { Success: true } vRedd =>
                new(BridgePlatform.Reddit, "https://v.redd.it/" + vRedd.Groups[1].Value, true),
            "i.redd.it" when RedditImageDirect().Match(path) is { Success: true } iRedd =>
                new(BridgePlatform.Reddit, "https://i.redd.it/" + iRedd.Groups[1].Value),
            "redd.it" when ReddIt().Match(path) is { Success: true } redditShort =>
                new(BridgePlatform.Reddit, "https://www.reddit.com/comments/" + redditShort.Groups[1].Value),
            "reddit.com" or "www.reddit.com" or "old.reddit.com" or "m.reddit.com" or "np.reddit.com" or "sh.reddit.com" => ParseReddit(path),
            "vimeo.com" or "www.vimeo.com" when VimeoVideo().Match(path) is { Success: true } vimeo =>
                new(BridgePlatform.Vimeo, "https://vimeo.com/" + vimeo.Groups[1].Value),
            "player.vimeo.com" when VimeoPlayer().Match(path) is { Success: true } vimeoPlayer =>
                new(BridgePlatform.Vimeo, "https://vimeo.com/" + vimeoPlayer.Groups[1].Value),
            "fb.watch" when FacebookWatchShort().Match(path) is { Success: true } fbShort =>
                new(BridgePlatform.Facebook, "https://fb.watch/" + fbShort.Groups[1].Value, true),
            "facebook.com" or "www.facebook.com" or "m.facebook.com" or "web.facebook.com" => ParseFacebook(uri, path),
            "pixiv.net" or "www.pixiv.net" or "touch.pixiv.net" => ParsePixiv(uri, path),
            "osu.ppy.sh" or "old.ppy.sh" => ParseOsu(path),
            _ => null
        };
    }

    private static ExternalMediaLink? ParseTikTok(string path)
    {
        if (TikTokShortPath().Match(path) is { Success: true } t)
            return new(BridgePlatform.TikTok, "https://www.tiktok.com/t/" + t.Groups[1].Value, true);
        if (TikTokUserMedia().Match(path) is { Success: true } uv)
            return new(BridgePlatform.TikTok, $"https://www.tiktok.com/@{uv.Groups[1].Value}/{uv.Groups[2].Value}/{uv.Groups[3].Value}");
        if (TikTokBareMedia().Match(path) is { Success: true } bv)
        {
            var kind = bv.Groups[1].Value == "photo" ? "photo" : "video";
            return new(BridgePlatform.TikTok, $"https://www.tiktok.com/{kind}/{bv.Groups[2].Value}");
        }
        return null;
    }

    private static ExternalMediaLink? ParseDouyin(Uri uri, string path)
    {
        if (DouyinMedia().Match(path) is { Success: true } m)
        {
            var kind = m.Groups[1].Value == "video" ? "video" : "note";
            return new(BridgePlatform.Douyin, $"https://www.douyin.com/{kind}/{m.Groups[2].Value}");
        }
        string? modalId = null;
        foreach (var pair in uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var parts = pair.Split('=', 2);
            if (Uri.UnescapeDataString(parts[0]) != "modal_id") continue;
            if (modalId != null || parts.Length != 2) return null;
            modalId = Uri.UnescapeDataString(parts[1]);
        }
        if (modalId != null && DouyinId().IsMatch(modalId))
            return new(BridgePlatform.Douyin, "https://www.douyin.com/video/" + modalId);
        return null;
    }

    private static ExternalMediaLink? ParseDouyinShare(string path)
    {
        if (DouyinShareMedia().Match(path) is { Success: true } m)
        {
            var kind = m.Groups[1].Value == "video" ? "video" : "note";
            return new(BridgePlatform.Douyin, $"https://www.douyin.com/{kind}/{m.Groups[2].Value}");
        }
        return null;
    }

    private static ExternalMediaLink? ParseNicoNico(string path)
    {
        if (NicoWatch().Match(path) is { Success: true } nico)
            return new(BridgePlatform.NicoNico, "https://www.nicovideo.jp/watch/" + nico.Groups[1].Value);
        if (NicoMylist().Match(path) is { Success: true } mylist)
            return new(BridgePlatform.NicoNico, "https://www.nicovideo.jp/mylist/" + mylist.Groups[1].Value);
        if (NicoSeries().Match(path) is { Success: true } series)
            return new(BridgePlatform.NicoNico, "https://www.nicovideo.jp/series/" + series.Groups[1].Value);
        return null;
    }

    private static string? ParseXiaohongshuNoteId(string path)
    {
        if (XiaohongshuNote().Match(path) is { Success: true } note)
            return note.Groups[1].Value.ToLowerInvariant();
        if (XiaohongshuProfileNote().Match(path) is { Success: true } pnote)
            return pnote.Groups[1].Value.ToLowerInvariant();
        return null;
    }

    private static ExternalMediaLink? ParsePixiv(Uri uri, string path)
    {
        if (PixivArtwork().Match(path) is { Success: true } art)
            return new(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/" + art.Groups[1].Value);
        if (PixivShort().Match(path) is { Success: true } shortArt)
            return new(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/" + shortArt.Groups[1].Value);
        if (path == "/member_illust.php")
        {
            string? id = null;
            foreach (var pair in uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = pair.Split('=', 2);
                if (Uri.UnescapeDataString(parts[0]) != "illust_id") continue;
                if (id != null || parts.Length != 2) return null;
                id = Uri.UnescapeDataString(parts[1]);
            }
            if (id != null && PixivId().IsMatch(id))
                return new(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/" + id);
        }
        return null;
    }

    private static ExternalMediaLink? ParseOsu(string path)
    {
        if (OsuBeatmapset().Match(path) is { Success: true } setMatch)
            return new(BridgePlatform.Osu, "https://osu.ppy.sh/beatmapsets/" + setMatch.Groups[1].Value);
        if (OsuBeatmap().Match(path) is { Success: true } mapMatch)
            return new(BridgePlatform.Osu, "https://osu.ppy.sh/beatmaps/" + mapMatch.Groups[1].Value);
        return null;
    }

    private static ExternalMediaLink? ParseInstagram(string path)
    {
        if (InstagramMedia().Match(path) is not { Success: true } m) return null;
        var kind = m.Groups[1].Value == "reels" ? "reel" : m.Groups[1].Value;
        return new(BridgePlatform.Instagram, $"https://www.instagram.com/{kind}/{m.Groups[2].Value}");
    }

    private static ExternalMediaLink? ParseTwitch(string path)
    {
        if (TwitchVideo().Match(path) is { Success: true } v)
            return new(BridgePlatform.Twitch, "https://www.twitch.tv/videos/" + v.Groups[1].Value);
        if (TwitchChannelClip().Match(path) is { Success: true } c)
            return new(BridgePlatform.Twitch, $"https://www.twitch.tv/{c.Groups[1].Value}/clip/{c.Groups[2].Value}");
        return null;
    }

    private static ExternalMediaLink? ParseReddit(string path)
    {
        if (RedditShare().Match(path) is { Success: true } s)
            return new(BridgePlatform.Reddit, $"https://www.reddit.com/r/{s.Groups[1].Value}/s/{s.Groups[2].Value}", true);
        if (RedditSubComments().Match(path) is { Success: true } r)
            return new(BridgePlatform.Reddit, $"https://www.reddit.com/r/{r.Groups[1].Value}/comments/{r.Groups[2].Value}");
        if (RedditUserComments().Match(path) is { Success: true } u)
            return new(BridgePlatform.Reddit, $"https://www.reddit.com/user/{u.Groups[1].Value}/comments/{u.Groups[2].Value}");
        if (RedditBareComments().Match(path) is { Success: true } c)
            return new(BridgePlatform.Reddit, "https://www.reddit.com/comments/" + c.Groups[1].Value);
        return null;
    }

    private static ExternalMediaLink? ParseFacebook(Uri uri, string path)
    {
        if (FacebookShare().Match(path) is { Success: true } s)
            return new(BridgePlatform.Facebook, $"https://www.facebook.com/share/{s.Groups[1].Value}/{s.Groups[2].Value}", true);
        if (FacebookReel().Match(path) is { Success: true } reel)
            return new(BridgePlatform.Facebook, "https://www.facebook.com/reel/" + reel.Groups[1].Value);
        if (FacebookVideos().Match(path) is { Success: true } vid)
            return new(BridgePlatform.Facebook, "https://www.facebook.com/watch/?v=" + vid.Groups[1].Value);
        if (path == "/watch")
        {
            string? id = null;
            foreach (var pair in uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
            {
                var parts = pair.Split('=', 2);
                if (Uri.UnescapeDataString(parts[0]) != "v") continue;
                if (id != null || parts.Length != 2) return null;
                id = Uri.UnescapeDataString(parts[1]);
            }
            if (id != null && FacebookId().IsMatch(id))
                return new(BridgePlatform.Facebook, "https://www.facebook.com/watch/?v=" + id);
        }
        return null;
    }

    private static ExternalMediaLink Xiaohongshu(Uri uri, string id)
    {
        var canonical = "https://www.xiaohongshu.com/explore/" + id;
        string? token = null;
        string? xsecSource = null;
        foreach (var pair in uri.Query.TrimStart('?').Split('&', StringSplitOptions.RemoveEmptyEntries))
        {
            var parts = pair.Split('=', 2);
            var key = Uri.UnescapeDataString(parts[0]);
            if (key == "xsec_token")
            {
                if (token != null || parts.Length != 2) return new(BridgePlatform.Xiaohongshu, canonical);
                token = Uri.UnescapeDataString(parts[1]);
                if (!XsecToken().IsMatch(token)) return new(BridgePlatform.Xiaohongshu, canonical);
            }
            else if (key == "xsec_source")
            {
                if (xsecSource != null || parts.Length != 2) continue;
                var candidate = Uri.UnescapeDataString(parts[1]);
                if (XsecSource().IsMatch(candidate)) xsecSource = candidate;
            }
        }
        // XsecToken and XsecSource permit only URL-safe characters. Keep the same request spelling
        // as Android and the bridge while the public URL stays token-free.
        var sourceUrl = token == null ? null
            : xsecSource == null ? canonical + "?xsec_token=" + token
            : canonical + "?xsec_token=" + token + "&xsec_source=" + xsecSource;
        return new(BridgePlatform.Xiaohongshu, canonical, SourceUrl: sourceUrl);
    }

    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}\z", RegexOptions.CultureInvariant)]
    private static partial Regex SoundCloudTrack();
    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,128}/sets/[A-Za-z0-9_-]{1,128}\z", RegexOptions.CultureInvariant)]
    private static partial Regex SoundCloudSet();
    [GeneratedRegex(@"\A/[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex ShortToken();
    [GeneratedRegex(@"\A/(video|note|slides)/([1-9][0-9]{0,19})\z", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinMedia();
    [GeneratedRegex(@"\A/(?:share/)?(video|note|slides)/([1-9][0-9]{0,19})\z", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinShareMedia();
    [GeneratedRegex(@"\A[1-9][0-9]{0,19}\z", RegexOptions.CultureInvariant)]
    private static partial Regex DouyinId();
    [GeneratedRegex(@"\A/(?:explore|discovery/item)/([A-Fa-f0-9]{24})\z", RegexOptions.CultureInvariant)]
    private static partial Regex XiaohongshuNote();
    [GeneratedRegex(@"\A/user/profile/[A-Za-z0-9]{12,64}/([A-Fa-f0-9]{24})\z", RegexOptions.CultureInvariant)]
    private static partial Regex XiaohongshuProfileNote();
    [GeneratedRegex(@"\A/(?:[aomne]/)?[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XiaohongshuShort();
    [GeneratedRegex(@"\A[A-Za-z0-9_-]{1,512}={0,2}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XsecToken();
    [GeneratedRegex(@"\A[A-Za-z0-9_-]{1,64}\z", RegexOptions.CultureInvariant)]
    private static partial Regex XsecSource();
    [GeneratedRegex(@"\A/t/([A-Za-z0-9_-]{1,64})\z", RegexOptions.CultureInvariant)]
    private static partial Regex TikTokShortPath();
    [GeneratedRegex(@"\A/@([A-Za-z0-9_.-]{1,64})/(video|photo)/([1-9][0-9]{0,19})\z", RegexOptions.CultureInvariant)]
    private static partial Regex TikTokUserMedia();
    [GeneratedRegex(@"\A/(video|v|photo)/([1-9][0-9]{0,19})(?:\.html)?\z", RegexOptions.CultureInvariant)]
    private static partial Regex TikTokBareMedia();
    [GeneratedRegex(@"\A(?:/[A-Za-z0-9_.]{1,64})?/(reel|reels|p|tv)/([A-Za-z0-9_-]{5,64})\z", RegexOptions.CultureInvariant)]
    private static partial Regex InstagramMedia();
    [GeneratedRegex(@"\A/([A-Za-z0-9_-]{5,128})\z", RegexOptions.CultureInvariant)]
    private static partial Regex TwitchClipSlug();
    [GeneratedRegex(@"\A/videos/([1-9][0-9]{0,19})\z", RegexOptions.CultureInvariant)]
    private static partial Regex TwitchVideo();
    [GeneratedRegex(@"\A/([A-Za-z0-9_]{1,64})/clip/([A-Za-z0-9_-]{5,128})\z", RegexOptions.CultureInvariant)]
    private static partial Regex TwitchChannelClip();
    [GeneratedRegex(@"\A/watch/((?:sm|nm|so)?[1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex NicoWatch();
    [GeneratedRegex(@"\A(?:/user/[1-9][0-9]{0,15})?/mylist/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex NicoMylist();
    [GeneratedRegex(@"\A/series/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex NicoSeries();
    [GeneratedRegex(@"\A/((?:sm|nm|so)[1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex NicoShort();
    [GeneratedRegex(@"\A/([A-Za-z0-9]{6,20})\z", RegexOptions.CultureInvariant)]
    private static partial Regex RedditVideoShort();
    [GeneratedRegex(@"\A/([A-Za-z0-9_-]{4,32}\.(?:jpg|jpeg|png|gif|webp))\z", RegexOptions.CultureInvariant | RegexOptions.IgnoreCase)]
    private static partial Regex RedditImageDirect();
    [GeneratedRegex(@"\A/([A-Za-z0-9]{4,16})\z", RegexOptions.CultureInvariant)]
    private static partial Regex ReddIt();
    [GeneratedRegex(@"\A/(?:beatmapsets|s)/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex OsuBeatmapset();
    [GeneratedRegex(@"\A/(?:beatmaps|b)/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex OsuBeatmap();
    [GeneratedRegex(@"\A/r/([A-Za-z0-9_]{1,64})/s/([A-Za-z0-9_-]{4,64})\z", RegexOptions.CultureInvariant)]
    private static partial Regex RedditShare();
    [GeneratedRegex(@"\A/r/([A-Za-z0-9_]{1,64})/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?\z", RegexOptions.CultureInvariant)]
    private static partial Regex RedditSubComments();
    [GeneratedRegex(@"\A/(?:user|u)/([A-Za-z0-9_-]{1,64})/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?\z", RegexOptions.CultureInvariant)]
    private static partial Regex RedditUserComments();
    [GeneratedRegex(@"\A/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?\z", RegexOptions.CultureInvariant)]
    private static partial Regex RedditBareComments();
    [GeneratedRegex(@"\A/(?:channels/[A-Za-z0-9_-]{1,64}/)?([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex VimeoVideo();
    [GeneratedRegex(@"\A/video/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex VimeoPlayer();
    [GeneratedRegex(@"\A/([A-Za-z0-9_-]{4,64})\z", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookWatchShort();
    [GeneratedRegex(@"\A/share/([vr])/([A-Za-z0-9_-]{4,64})\z", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookShare();
    [GeneratedRegex(@"\A/reel/([1-9][0-9]{4,24})\z", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookReel();
    [GeneratedRegex(@"\A(?:/[A-Za-z0-9_.-]{1,100})?/videos/([1-9][0-9]{4,24})\z", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookVideos();
    [GeneratedRegex(@"\A[1-9][0-9]{4,24}\z", RegexOptions.CultureInvariant)]
    private static partial Regex FacebookId();
    [GeneratedRegex(@"\A[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\z", RegexOptions.CultureInvariant)]
    private static partial Regex BandcampSubdomain();
    [GeneratedRegex(@"\A/(track|album)/([A-Za-z0-9_-]{1,128})\z", RegexOptions.CultureInvariant)]
    private static partial Regex BandcampMedia();
    [GeneratedRegex(@"\A(?:/[a-z]{2}(?:-[a-z]{2})?)?/artworks/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant | RegexOptions.IgnoreCase)]
    private static partial Regex PixivArtwork();
    [GeneratedRegex(@"\A/i/([1-9][0-9]{0,15})\z", RegexOptions.CultureInvariant)]
    private static partial Regex PixivShort();
    [GeneratedRegex(@"\A[1-9][0-9]{0,15}\z", RegexOptions.CultureInvariant)]
    private static partial Regex PixivId();
}
