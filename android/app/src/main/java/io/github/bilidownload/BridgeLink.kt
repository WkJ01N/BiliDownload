package io.github.bilidownload

import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

enum class BridgePlatform(val wire: String, val label: String) {
    SoundCloud("soundcloud", "SoundCloud"),
    Douyin("douyin", "抖音"),
    Xiaohongshu("xiaohongshu", "小红书");

    val audioOnly: Boolean get() = this == SoundCloud

    internal companion object {
        fun fromWire(wire: String): BridgePlatform? = entries.firstOrNull { it.wire == wire }
    }
}

internal data class BridgeLink(val platform: BridgePlatform, val url: String, val short: Boolean = false, val accessToken: String? = null) {
    val requestUrl: String get() = if (accessToken == null) url else "$url?xsec_token=$accessToken"

    fun request(operation: String): JSONObject = JSONObject()
        .put("platform", platform.wire).put("op", operation).put("url", requestUrl)

    companion object {
        private val soundCloudTrack = Regex("/[A-Za-z0-9_-]{1,128}/[A-Za-z0-9_-]{1,128}")
        private val shortPath = Regex("/[A-Za-z0-9_-]{1,64}")
        private val douyinVideo = Regex("/video/([1-9][0-9]{0,19})")
        private val redNote = Regex("/(?:explore|discovery/item)/([a-fA-F0-9]{24})")
        private val redShort = Regex("/(?:[aomn]/)?[A-Za-z0-9_-]{1,64}")
        private val redToken = Regex("[A-Za-z0-9_-]{1,512}={0,2}")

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
            when (host) {
                "soundcloud.com", "www.soundcloud.com", "m.soundcloud.com" -> if (soundCloudTrack.matches(path))
                    BridgeLink(BridgePlatform.SoundCloud, "https://soundcloud.com$path") else null
                "on.soundcloud.com" -> if (shortPath.matches(path))
                    BridgeLink(BridgePlatform.SoundCloud, "https://on.soundcloud.com$path", short = true) else null
                "douyin.com", "www.douyin.com" -> douyinVideo.matchEntire(path)?.let {
                    BridgeLink(BridgePlatform.Douyin, "https://www.douyin.com/video/${it.groupValues[1]}")
                }
                "v.douyin.com" -> if (shortPath.matches(path))
                    BridgeLink(BridgePlatform.Douyin, "https://v.douyin.com$path", short = true) else null
                "xiaohongshu.com", "www.xiaohongshu.com" -> redNote.matchEntire(path)?.let {
                    val tokens = uri.rawQuery.orEmpty().split('&').filter {
                        URLDecoder.decode(it.substringBefore('='), "UTF-8") == "xsec_token"
                    }
                    val token = tokens.singleOrNull()?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                        ?.takeIf(redToken::matches)
                    BridgeLink(BridgePlatform.Xiaohongshu, "https://www.xiaohongshu.com/explore/${it.groupValues[1].lowercase(Locale.ROOT)}",
                        accessToken = token)
                }
                "xhslink.com", "www.xhslink.com" -> if (redShort.matches(path))
                    BridgeLink(BridgePlatform.Xiaohongshu, "https://xhslink.com$path", short = true) else null
                else -> null
            }
        }.getOrNull()

        fun sourceOf(item: MediaItem): BridgeLink = (item.externalSourceUrl ?: item.sourceUrl)?.let(::parse)
            ?.takeIf { it.platform == item.externalPlatform } ?: throw BiliException("媒体来源链接无效，请重新解析。")

        fun requestFor(item: MediaItem, operation: String): JSONObject {
            val link = sourceOf(item)
            val id = item.id.removePrefix("${link.platform.wire}:")
            if (id == item.id || id.isBlank()) throw BiliException("媒体标识无效，请重新解析。")
            return link.request(operation).put("id", id)
        }
    }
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
        "PlatformLogin" -> BiliException("$label 要求登录或验证，请在原平台确认内容可以公开播放后重试。")
        "PlatformRestricted" -> BiliException("$label 风控暂时限制了请求，请稍后重试。")
        "Protected" -> BiliException("此 $label 内容受 DRM 保护。")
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
