package io.github.bilidownload

import java.net.URI
import java.net.URLDecoder
import java.util.Locale

internal object PortableLinks {
    private val biliVideoPath = Regex("/video/(BV[a-zA-Z0-9]{10}|av[0-9]+)(?:\\.html)?", RegexOption.IGNORE_CASE)
    private val biliEpisodePath = Regex("/(bangumi|cheese)/play/(ep|ss)([0-9]+)(?:\\.html)?", RegexOption.IGNORE_CASE)
    private val biliMediaPath = Regex("/bangumi/(?:media|play)/md([0-9]+)(?:\\.html)?", RegexOption.IGNORE_CASE)
    private val shortToken = Regex("/[A-Za-z0-9_-]{1,64}")
    private val bvid = Regex("BV[a-zA-Z0-9]{10}", RegexOption.IGNORE_CASE)
    private val positiveDigits = Regex("[0-9]{1,19}")
    private val youtubeVideo = Regex("[A-Za-z0-9_-]{11}")
    private val xPost = Regex("[1-9][0-9]{0,19}")
    private val videoPage = Regex("[0-9]{1,10}")

    fun fromItem(item: MediaItem?): String? {
        if (item == null) return null
        item.netease?.songId?.takeIf { it > 0 }?.let { return NeteaseLink.canonical(NeteaseKind.Song, it) }
        item.x?.let { media ->
            val postId = media.postId.orEmpty()
            if (!xPost.matches(postId)) return@let
            val selector = when (media.kind) {
                "image" -> "photo"
                "video", "gif" -> "video"
                else -> null
            }
            val index = item.index.takeIf { it in 1..4 && selector != null }
            return xCanonical(XLink(postId, index, selector))
        }
        item.youtubeId?.takeIf(youtubeVideo::matches)?.let { return youtubeCanonical(YoutubeLink(it, null, item.music)) }
        if (item.episodeId > 0) {
            val platform = if (item.kind == "course") "cheese" else "bangumi"
            return "https://www.bilibili.com/$platform/play/ep${item.episodeId}"
        }
        val id = videoId(item.bvid.orEmpty()) ?: item.aid.takeIf { it > 0 }?.let { "av$it" }
        return id?.let { videoCanonical(it, item.index) }
            ?: item.sourceUrl?.let { canonical(it, allowShort = false) }
    }

    fun canonical(value: String, allowShort: Boolean = true): String? = runCatching {
        if (value.length > 2048) return null
        val uri = URI(value)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val defaultPort = when (scheme) {
            "http" -> 80
            "https" -> 443
            else -> return null
        }
        if (uri.rawUserInfo != null || (uri.port != -1 && uri.port != defaultPort)) return null
        BridgeLink.parse(value)?.let { return it.url.takeIf { _ -> allowShort || !it.short } }
        val path = uri.rawPath.removeSuffix("/")
        val url = buildString {
            append("https://").append(if (host == "m.x.com") "x.com" else host).append(uri.rawPath)
            uri.rawQuery?.let { append('?').append(it) }
            uri.rawFragment?.let { append('#').append(it) }
        }

        if (host in setOf("b23.tv", "163cn.tv", "t.co")) {
            if (!allowShort || !shortToken.matches(path) || (host == "t.co" && !XLink.short(url))) return null
            return "https://$host$path"
        }
        YoutubeLink.parse(url)?.let { return youtubeCanonical(it) }
        XLink.parse(url)?.let { link ->
            return if (link.index != null && link.index !in 1..4) null else xCanonical(link)
        }
        NeteaseLink.parseUrl(url)?.canonicalUrl()?.let { return it }
        if (!Links.allowed(url)) return null
        Links.biliCollection(url)?.let { collection ->
            return when (collection.kind) {
                BiliCollectionLink.Kind.Favorites -> "https://www.bilibili.com/medialist/detail/ml${collection.id}"
                BiliCollectionLink.Kind.Uploads -> "https://space.bilibili.com/${collection.owner}/video"
                BiliCollectionLink.Kind.Season, BiliCollectionLink.Kind.Series -> collection.referer
            }
        }
        biliVideoPath.matchEntire(path)?.groupValues?.get(1)?.let { rawId ->
            val id = videoId(rawId) ?: return null
            val page = uri.rawQuery.orEmpty().split('&').lastOrNull {
                URLDecoder.decode(it.substringBefore('='), "UTF-8").equals("p", ignoreCase = true)
            }
                ?.substringAfter('=', "")?.let { URLDecoder.decode(it, "UTF-8") }
                ?.takeIf(videoPage::matches)?.toIntOrNull()
            return videoCanonical(id, page)
        }
        biliEpisodePath.matchEntire(path)?.destructured?.let { (platform, type, rawId) ->
            val section = platform.lowercase(Locale.ROOT)
            val prefix = type.lowercase(Locale.ROOT)
            return positiveId(rawId)?.let { "https://www.bilibili.com/$section/play/$prefix$it" }
        }
        biliMediaPath.matchEntire(path)?.groupValues?.get(1)?.let { rawId ->
            return positiveId(rawId)?.let { "https://www.bilibili.com/bangumi/media/md$it" }
        }
        null
    }.getOrNull()

    private fun positiveId(value: String): Long? =
        value.takeIf(positiveDigits::matches)?.toLongOrNull()?.takeIf { it > 0 }

    private fun videoId(rawId: String): String? = when {
        bvid.matches(rawId) -> "BV" + rawId.drop(2)
        rawId.startsWith("av", ignoreCase = true) -> positiveId(rawId.drop(2))?.let { "av$it" }
        else -> null
    }

    private fun youtubeCanonical(link: YoutubeLink): String {
        val domain = if (link.music) "music.youtube.com" else "www.youtube.com"
        val path = if (link.video == null) "playlist?list=${link.playlist}"
            else "watch?v=${link.video}" + (link.playlist?.let { "&list=$it" } ?: "")
        return "https://$domain/$path"
    }

    private fun xCanonical(link: XLink): String = link.url + (link.index?.let { "/${link.selector}/$it" } ?: "")

    private fun videoCanonical(id: String, page: Int?): String =
        "https://www.bilibili.com/video/$id" + (page?.takeIf { it > 1 }?.let { "?p=$it" } ?: "")
}
