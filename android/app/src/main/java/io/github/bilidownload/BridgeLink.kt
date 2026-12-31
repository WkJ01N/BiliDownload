package io.github.bilidownload

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

enum class BridgePlatform(val wire: String, val label: String) {
    SoundCloud("soundcloud", "SoundCloud"),
    Douyin("douyin", "抖音"),
    Xiaohongshu("xiaohongshu", "小红书"),
    TikTok("tiktok", "TikTok"),
    Instagram("instagram", "Instagram"),
    Twitch("twitch", "Twitch"),
    NicoNico("niconico", "NicoNico"),
    Reddit("reddit", "Reddit"),
    Vimeo("vimeo", "Vimeo"),
    Facebook("facebook", "Facebook"),
    Bandcamp("bandcamp", "Bandcamp"),
    Pixiv("pixiv", "Pixiv"),
    Osu("osu", "osu!");

    val audioOnly: Boolean get() = this == SoundCloud || this == Bandcamp
    val supportsLoginSession: Boolean get() = this == Douyin || this == Xiaohongshu || this == Instagram ||
        this == Pixiv || this == Osu || this == NicoNico || this == Facebook || this == TikTok || this == Twitch ||
        this == Reddit || this == Bandcamp

    internal companion object {
        fun fromWire(wire: String): BridgePlatform? = entries.firstOrNull { it.wire == wire }
    }
}

internal data class BridgeLink(
    val platform: BridgePlatform,
    val url: String,
    val short: Boolean = false,
    val accessToken: String? = null,
    val accessSource: String? = null,
) {
    val requestUrl: String
        get() = when {
            accessToken == null -> url
            accessSource == null -> "$url?xsec_token=$accessToken"
            else -> "$url?xsec_token=$accessToken&xsec_source=$accessSource"
        }

    fun request(operation: String): JSONObject = JSONObject()
        .put("platform", platform.wire).put("op", operation).put("url", requestUrl)

    companion object {
        private val soundCloudTrack = Regex("/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}")
        private val soundCloudSet = Regex("/[A-Za-z0-9_-]{1,128}/sets/[A-Za-z0-9_-]{1,128}")
        private val shortPath = Regex("/[A-Za-z0-9_-]{1,64}")
        private val douyinMedia = Regex("/(video|note|slides)/([1-9][0-9]{0,19})")
        private val douyinShareMedia = Regex("/(?:share/)?(video|note|slides)/([1-9][0-9]{0,19})")
        private val douyinId = Regex("[1-9][0-9]{0,19}")
        private val redNote = Regex("/(?:explore|discovery/item)/([a-fA-F0-9]{24})")
        private val redProfileNote = Regex("/user/profile/[A-Za-z0-9]{12,64}/([a-fA-F0-9]{24})")
        private val redShort = Regex("/(?:[aomne]/)?[A-Za-z0-9_-]{1,64}")
        private val redToken = Regex("[A-Za-z0-9_-]{1,512}={0,2}")
        private val redSource = Regex("[A-Za-z0-9_-]{1,64}")
        private val tiktokShort = Regex("/t/([A-Za-z0-9_-]{1,64})")
        private val tiktokUserMedia = Regex("/@([A-Za-z0-9_.-]{1,64})/(video|photo)/([1-9][0-9]{0,19})")
        private val tiktokBareMedia = Regex("/(video|v|photo)/([1-9][0-9]{0,19})(?:\\.html)?")
        private val instagramMedia = Regex("(?:/[A-Za-z0-9_.]{1,64})?/(reel|reels|p|tv)/([A-Za-z0-9_-]{5,64})")
        private val twitchClipSlug = Regex("/([A-Za-z0-9_-]{5,128})")
        private val twitchVideo = Regex("/videos/([1-9][0-9]{0,19})")
        private val twitchChannelClip = Regex("/([A-Za-z0-9_]{1,64})/clip/([A-Za-z0-9_-]{5,128})")
        private val nicoWatch = Regex("/watch/((?:sm|nm|so)?[1-9][0-9]{0,15})")
        private val nicoMylist = Regex("(?:/user/[1-9][0-9]{0,15})?/mylist/([1-9][0-9]{0,15})")
        private val nicoSeries = Regex("/series/([1-9][0-9]{0,15})")
        private val nicoShort = Regex("/((?:sm|nm|so)[1-9][0-9]{0,15})")
        private val redditVideoShort = Regex("/([A-Za-z0-9]{6,20})")
        private val redditImageDirect = Regex("/([A-Za-z0-9_-]{4,32}\\.(?:jpg|jpeg|png|gif|webp))", RegexOption.IGNORE_CASE)
        private val reddIt = Regex("/([A-Za-z0-9]{4,16})")
        private val redditShare = Regex("/r/([A-Za-z0-9_]{1,64})/s/([A-Za-z0-9_-]{4,64})")
        private val redditSubComments = Regex("/r/([A-Za-z0-9_]{1,64})/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?")
        private val redditUserComments = Regex("/(?:user|u)/([A-Za-z0-9_-]{1,64})/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?")
        private val redditBareComments = Regex("/comments/([A-Za-z0-9]{4,16})(?:/[^/]{1,128})?")
        private val vimeoVideo = Regex("/(?:channels/[A-Za-z0-9_-]{1,64}/)?([1-9][0-9]{0,15})")
        private val vimeoPlayer = Regex("/video/([1-9][0-9]{0,15})")
        private val fbWatchShort = Regex("/([A-Za-z0-9_-]{4,64})")
        private val fbShare = Regex("/share/([vr])/([A-Za-z0-9_-]{4,64})")
        private val fbReel = Regex("/reel/([1-9][0-9]{4,24})")
        private val fbVideos = Regex("(?:/[A-Za-z0-9_.-]{1,100})?/videos/([1-9][0-9]{4,24})")
        private val fbId = Regex("[1-9][0-9]{4,24}")
        private val bandcampSubdomain = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
        private val bandcampMedia = Regex("/(track|album)/([A-Za-z0-9_-]{1,128})")
        private val pixivArtwork = Regex("(?:/[a-z]{2}(?:-[a-z]{2})?)?/artworks/([1-9][0-9]{0,15})", RegexOption.IGNORE_CASE)
        private val pixivShort = Regex("/i/([1-9][0-9]{0,15})")
        private val pixivId = Regex("[1-9][0-9]{0,15}")
        private val osuBeatmapset = Regex("/(?:beatmapsets|s)/([1-9][0-9]{0,15})")
        private val osuBeatmap = Regex("/(?:beatmaps|b)/([1-9][0-9]{0,15})")

        fun parse(value: String): BridgeLink? = runCatching {
            if (value.length > 2048 || value.any { it.isWhitespace() || it.isISOControl() }) return null
            val uri = URI(value)
            val port = when (uri.scheme?.lowercase(Locale.ROOT)) {
                "http" -> 80
                "https" -> 443
                else -> return null
            }
            if (uri.rawUserInfo != null || uri.port != -1 && uri.port != port) return null
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            val path = uri.rawPath.removeSuffix("/")
            if (host.endsWith(".bandcamp.com")) {
                val sub = host.removeSuffix(".bandcamp.com")
                if (bandcampSubdomain.matches(sub)) {
                    bandcampMedia.matchEntire(path)?.let {
                        return BridgeLink(BridgePlatform.Bandcamp, "https://$sub.bandcamp.com/${it.groupValues[1]}/${it.groupValues[2]}")
                    }
                }
                return null
            }
            when (host) {
                "soundcloud.com", "www.soundcloud.com", "m.soundcloud.com" -> if (soundCloudSet.matches(path) || soundCloudTrack.matches(path))
                    BridgeLink(BridgePlatform.SoundCloud, "https://soundcloud.com$path") else null
                "on.soundcloud.com" -> if (shortPath.matches(path))
                    BridgeLink(BridgePlatform.SoundCloud, "https://on.soundcloud.com$path", short = true) else null
                "douyin.com", "www.douyin.com" -> douyinMedia.matchEntire(path)?.let {
                    val kind = if (it.groupValues[1] == "video") "video" else "note"
                    BridgeLink(BridgePlatform.Douyin, "https://www.douyin.com/$kind/${it.groupValues[2]}")
                } ?: run {
                    val modals = uri.rawQuery.orEmpty().split('&').filter {
                        URLDecoder.decode(it.substringBefore('='), "UTF-8") == "modal_id"
                    }
                    val modalId = modals.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.takeIf(douyinId::matches)
                    modalId?.let { BridgeLink(BridgePlatform.Douyin, "https://www.douyin.com/video/$it") }
                }
                "iesdouyin.com", "www.iesdouyin.com", "m.douyin.com" -> douyinShareMedia.matchEntire(path)?.let {
                    val kind = if (it.groupValues[1] == "video") "video" else "note"
                    BridgeLink(BridgePlatform.Douyin, "https://www.douyin.com/$kind/${it.groupValues[2]}")
                }
                "v.douyin.com" -> if (shortPath.matches(path))
                    BridgeLink(BridgePlatform.Douyin, "https://v.douyin.com$path", short = true) else null
                "xiaohongshu.com", "www.xiaohongshu.com" -> (redNote.matchEntire(path) ?: redProfileNote.matchEntire(path))?.let {
                    val queryParts = uri.rawQuery.orEmpty().split('&')
                    val tokens = queryParts.filter { URLDecoder.decode(it.substringBefore('='), "UTF-8") == "xsec_token" }
                    val token = tokens.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.takeIf(redToken::matches)
                    val sources = queryParts.filter { URLDecoder.decode(it.substringBefore('='), "UTF-8") == "xsec_source" }
                    val source = sources.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.takeIf(redSource::matches)
                    BridgeLink(
                        BridgePlatform.Xiaohongshu,
                        "https://www.xiaohongshu.com/explore/${it.groupValues[1].lowercase(Locale.ROOT)}",
                        accessToken = token,
                        accessSource = if (token != null) source else null,
                    )
                }
                "xhslink.com", "www.xhslink.com" -> if (redShort.matches(path))
                    BridgeLink(BridgePlatform.Xiaohongshu, "https://xhslink.com$path", short = true) else null
                "vm.tiktok.com", "vt.tiktok.com" -> if (shortPath.matches(path))
                    BridgeLink(BridgePlatform.TikTok, "https://$host$path", short = true) else null
                "tiktok.com", "www.tiktok.com", "m.tiktok.com" ->
                    tiktokShort.matchEntire(path)?.let { BridgeLink(BridgePlatform.TikTok, "https://www.tiktok.com/t/${it.groupValues[1]}", short = true) }
                        ?: tiktokUserMedia.matchEntire(path)?.let { BridgeLink(BridgePlatform.TikTok, "https://www.tiktok.com/@${it.groupValues[1]}/${it.groupValues[2]}/${it.groupValues[3]}") }
                        ?: tiktokBareMedia.matchEntire(path)?.let {
                            val kind = if (it.groupValues[1] == "photo") "photo" else "video"
                            BridgeLink(BridgePlatform.TikTok, "https://www.tiktok.com/$kind/${it.groupValues[2]}")
                        }
                "instagram.com", "www.instagram.com", "m.instagram.com", "instagr.am" -> instagramMedia.matchEntire(path)?.let {
                    val kind = if (it.groupValues[1] == "reels") "reel" else it.groupValues[1]
                    BridgeLink(BridgePlatform.Instagram, "https://www.instagram.com/$kind/${it.groupValues[2]}")
                }
                "clips.twitch.tv" -> twitchClipSlug.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Twitch, "https://clips.twitch.tv/${it.groupValues[1]}")
                }
                "twitch.tv", "www.twitch.tv", "m.twitch.tv" ->
                    twitchVideo.matchEntire(path)?.let { BridgeLink(BridgePlatform.Twitch, "https://www.twitch.tv/videos/${it.groupValues[1]}") }
                        ?: twitchChannelClip.matchEntire(path)?.let { BridgeLink(BridgePlatform.Twitch, "https://www.twitch.tv/${it.groupValues[1]}/clip/${it.groupValues[2]}") }
                "nicovideo.jp", "www.nicovideo.jp", "sp.nicovideo.jp", "m.nicovideo.jp" ->
                    nicoWatch.matchEntire(path)?.let { BridgeLink(BridgePlatform.NicoNico, "https://www.nicovideo.jp/watch/${it.groupValues[1]}") }
                        ?: nicoMylist.matchEntire(path)?.let { BridgeLink(BridgePlatform.NicoNico, "https://www.nicovideo.jp/mylist/${it.groupValues[1]}") }
                        ?: nicoSeries.matchEntire(path)?.let { BridgeLink(BridgePlatform.NicoNico, "https://www.nicovideo.jp/series/${it.groupValues[1]}") }
                "nico.ms" -> nicoShort.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.NicoNico, "https://www.nicovideo.jp/watch/${it.groupValues[1]}")
                }
                "v.redd.it" -> redditVideoShort.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Reddit, "https://v.redd.it/${it.groupValues[1]}", short = true)
                }
                "i.redd.it" -> redditImageDirect.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Reddit, "https://i.redd.it/${it.groupValues[1]}")
                }
                "redd.it" -> reddIt.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Reddit, "https://www.reddit.com/comments/${it.groupValues[1]}")
                }
                "reddit.com", "www.reddit.com", "old.reddit.com", "m.reddit.com", "np.reddit.com", "sh.reddit.com" ->
                    redditShare.matchEntire(path)?.let { BridgeLink(BridgePlatform.Reddit, "https://www.reddit.com/r/${it.groupValues[1]}/s/${it.groupValues[2]}", short = true) }
                        ?: redditSubComments.matchEntire(path)?.let { BridgeLink(BridgePlatform.Reddit, "https://www.reddit.com/r/${it.groupValues[1]}/comments/${it.groupValues[2]}") }
                        ?: redditUserComments.matchEntire(path)?.let { BridgeLink(BridgePlatform.Reddit, "https://www.reddit.com/user/${it.groupValues[1]}/comments/${it.groupValues[2]}") }
                        ?: redditBareComments.matchEntire(path)?.let { BridgeLink(BridgePlatform.Reddit, "https://www.reddit.com/comments/${it.groupValues[1]}") }
                "vimeo.com", "www.vimeo.com" -> vimeoVideo.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Vimeo, "https://vimeo.com/${it.groupValues[1]}")
                }
                "player.vimeo.com" -> vimeoPlayer.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Vimeo, "https://vimeo.com/${it.groupValues[1]}")
                }
                "fb.watch" -> fbWatchShort.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Facebook, "https://fb.watch/${it.groupValues[1]}", short = true)
                }
                "facebook.com", "www.facebook.com", "m.facebook.com", "web.facebook.com" ->
                    fbShare.matchEntire(path)?.let { BridgeLink(BridgePlatform.Facebook, "https://www.facebook.com/share/${it.groupValues[1]}/${it.groupValues[2]}", short = true) }
                        ?: fbReel.matchEntire(path)?.let { BridgeLink(BridgePlatform.Facebook, "https://www.facebook.com/reel/${it.groupValues[1]}") }
                        ?: fbVideos.matchEntire(path)?.let { BridgeLink(BridgePlatform.Facebook, "https://www.facebook.com/watch/?v=${it.groupValues[1]}") }
                        ?: if (path == "/watch") {
                            val ids = uri.rawQuery.orEmpty().split('&').filter {
                                URLDecoder.decode(it.substringBefore('='), "UTF-8") == "v"
                            }
                            val id = ids.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                                ?.takeIf(fbId::matches)
                            id?.let { BridgeLink(BridgePlatform.Facebook, "https://www.facebook.com/watch/?v=$it") }
                        } else null
                "pixiv.net", "www.pixiv.net", "touch.pixiv.net" ->
                    pixivArtwork.matchEntire(path)?.let { BridgeLink(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/${it.groupValues[1]}") }
                        ?: pixivShort.matchEntire(path)?.let { BridgeLink(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/${it.groupValues[1]}") }
                        ?: if (path == "/member_illust.php") {
                            val ids = uri.rawQuery.orEmpty().split('&').filter {
                                URLDecoder.decode(it.substringBefore('='), "UTF-8") == "illust_id"
                            }
                            val id = ids.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                                ?.takeIf(pixivId::matches)
                            id?.let { BridgeLink(BridgePlatform.Pixiv, "https://www.pixiv.net/artworks/$it") }
                        } else null
                "osu.ppy.sh", "old.ppy.sh" ->
                    osuBeatmapset.matchEntire(path)?.let { BridgeLink(BridgePlatform.Osu, "https://osu.ppy.sh/beatmapsets/${it.groupValues[1]}") }
                        ?: osuBeatmap.matchEntire(path)?.let { BridgeLink(BridgePlatform.Osu, "https://osu.ppy.sh/beatmaps/${it.groupValues[1]}") }
                else -> null
            }
        }.getOrNull()

        fun sourceOf(item: MediaItem): BridgeLink = (item.externalSourceUrl ?: item.sourceUrl)?.let(::parse)
            ?.takeIf { it.platform == item.externalPlatform } ?: throw BiliException("媒体来源链接无效，请重新解析。")

        fun requestFor(item: MediaItem, operation: String): JSONObject {
            val link = sourceOf(item)
            val id = item.id.removePrefix("${link.platform.wire}:")
            if (id == item.id || id.isBlank()) throw BiliException("媒体标识无效，请重新解析。")
            val req = link.request(operation)
            if (item.externalAttachment != null) {
                req.put("attachment", item.externalAttachment)
            } else {
                req.put("id", id)
            }
            return req
        }
    }
}

internal fun bridgeCollection(root: JSONObject, link: BridgeLink): List<MediaItem> {
    val arr = root.optJSONArray("items") ?: return emptyList()
    val collectionTitle = root.optString("title").ifBlank { link.platform.label }
    val count = arr.length()
    val result = ArrayList<MediaItem>(count)
    for (i in 0 until count) {
        val row = arr.optJSONObject(i) ?: continue
        val base = bridgeItem(row, link)
        val mediaKind = row.optString("mediaType").takeIf { it.isNotBlank() }
        val attachment = row.optString("attachment").takeIf { it.isNotBlank() }
        val ext = row.optString("extension").takeIf { it.isNotBlank() }
        val partTitle = row.optString("partTitle").ifBlank { base.partTitle }
        val idx = row.optInt("index", i + 1).coerceAtLeast(1)
        val isAudio = mediaKind == "audio" || (mediaKind == null && link.platform.audioOnly)
        result += base.copy(
            partTitle = partTitle,
            index = idx,
            partCount = count,
            music = isAudio,
            collectionTitle = if (count > 1) collectionTitle else null,
            externalAttachment = attachment,
            externalMediaKind = mediaKind,
            externalExtension = ext,
        )
    }
    return result
}

internal fun bridgeItem(info: JSONObject, link: BridgeLink): MediaItem {
    val id = info.getString("id")
    val title = info.getString("title")
    val cover = info.optString("cover").ifBlank { info.optString("thumbnail") }
    val artist = info.optString("artist")
    val album = info.optString("album")
    val tags = MusicTags(info.optString("trackTitle").ifBlank { title }, artist, album, cover)
    val source = BridgeLink.parse(info.optString("url"))?.takeIf { it.platform == link.platform && !it.short } ?: link
    val externalSource = link.requestUrl.takeIf { link.platform == BridgePlatform.Xiaohongshu && (link.short || link.accessToken != null) }
    return MediaItem("${link.platform.wire}:$id", title, artist, "video", 0, "", 0, 0, 1,
        cover = cover, music = link.platform.audioOnly, sourceUrl = source.url, sourceTags = tags,
        externalPlatform = link.platform, externalSourceUrl = externalSource)
}

internal fun xBridgeError(code: String): BiliException = when (code) {
    "SessionRequired", "SessionExpired", "VerifyAccount" -> BiliException("X 需要验证账号，请导入或更新自己的 X 会话后重试。", BiliErrorKind.XSession)
    "Forbidden", "Protected" -> BiliException("当前账号无法访问此帖子。")
    "Restricted" -> BiliException("X 暂时限制了请求，请稍后重试。")
    "Deleted" -> BiliException("帖子已删除。")
    "TrackChanged" -> BiliException("帖子附件已更改，请重新解析。", BiliErrorKind.TrackChanged)
    "Network" -> BiliException("无法连接 X，请检查网络后重试。")
    "Storage" -> BiliException("本地文件写入失败，请检查存储空间和目录权限。")
    "InvalidProxy" -> BiliException("代理地址格式无效，请检查网络与代理设置。")
    "NoFormat" -> BiliException("此附件没有可下载的格式。")
    "Engine" -> BiliException("下载组件无法运行，请在设置中检查组件。", BiliErrorKind.XComponent)
    else -> BiliException("X 帖子或附件不可用。")
}

internal fun bridgeError(platform: BridgePlatform, code: String): BiliException {
    val label = platform.label
    return when (code) {
        "PlatformLogin" -> if (platform.supportsLoginSession) {
            BiliException("$label 要求登录或验证，请到「设置 → 账号与平台会话」登录或导入 $label 会话后重试。")
        } else {
            BiliException("$label 要求登录或验证，请在原平台确认内容可以公开播放后重试。")
        }
        "PlatformRestricted" -> if (platform == BridgePlatform.Bandcamp) {
            BiliException("Bandcamp 触发了人机验证，请手动通过验证后重试。", BiliErrorKind.BandcampVerify)
        } else if (platform == BridgePlatform.Reddit) {
            BiliException("Reddit 限制了当前网络节点的访问，建议切换代理节点或更新 Reddit 会话后重试。")
        } else if (platform.supportsLoginSession) {
            BiliException("$label 风控暂时限制了请求，建议到「设置 → 账号与平台会话」登录或更新 $label 会话后重试。")
        } else {
            BiliException("$label 风控暂时限制了请求，请稍后重试。")
        }
        "Protected" -> BiliException("此 $label 内容受 DRM 保护，无法直接下载。如需保存，可使用系统录屏等方式录制。")
        "TrackChanged" -> BiliException("所选格式已不可用，请重新解析。", BiliErrorKind.TrackChanged)
        "NoAudio" -> BiliException("此 $label 内容没有可下载的音轨。")
        "NoFormat" -> BiliException("此 $label 内容没有兼容的视频格式。")
        "Engine" -> BiliException("请在设置中安装或更新媒体下载组件，以解析 $label 链接。", BiliErrorKind.YoutubeComponent)
        "Network" -> BiliException("无法连接 $label，请检查网络后重试。")
        "Storage" -> BiliException("本地文件写入失败，请检查存储空间和目录权限。")
        "InvalidProxy" -> BiliException("代理地址格式无效，请检查网络与代理设置。")
        "InvalidLink" -> BiliException("请提供有效的 $label 分享链接。")
        else -> BiliException("此 $label 内容暂时不可用，请检查原链接。")
    }
}
