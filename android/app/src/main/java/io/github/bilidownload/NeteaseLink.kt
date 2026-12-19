package io.github.bilidownload

import androidx.compose.runtime.Immutable
import java.net.URI
import java.util.Locale

/** Kind of a NetEase Cloud Music entity that a link can point at. */
enum class NeteaseKind(val path: String, val title: String) {
    Song("song", "歌曲"),
    Album("album", "专辑"),
    Playlist("playlist", "歌单"),
    Artist("artist", "歌手")
}

/**
 * Parsed NetEase Cloud Music link (research §C.4).
 *
 * Mirrors the C# `NeteaseLink` record: exactly one of the id fields is non-null for a full link,
 * while a short link (`https://163cn.tv/...`) only sets [short] and needs expansion first.
 */
@Immutable
data class NeteaseLink(
    val songId: Long? = null,
    val albumId: Long? = null,
    val playlistId: Long? = null,
    val artistId: Long? = null,
    val short: Boolean = false
) {
    val kind: NeteaseKind?
        get() = when {
            songId != null -> NeteaseKind.Song
            albumId != null -> NeteaseKind.Album
            playlistId != null -> NeteaseKind.Playlist
            artistId != null -> NeteaseKind.Artist
            else -> null
        }

    val id: Long
        get() = songId ?: albumId ?: playlistId ?: artistId ?: 0L

    /** Canonical desktop URL used by [MediaItem.canonicalUrl] and the “回到解析” actions. */
    fun canonicalUrl(): String? = kind?.let { canonical(it, id) }

    companion object {
        private val SHARE_PATTERN = Regex("https?://[^\\s\"'<>（）()【】\\[\\]】「」『』，。；！？、]+", RegexOption.IGNORE_CASE)
        private val TRAILING = charArrayOf('.', ',', ')', ']', '，', '。', '；', '、', '）', '】', '！', '？')

        fun song(id: Long) = NeteaseLink(songId = id)
        fun album(id: Long) = NeteaseLink(albumId = id)
        fun playlist(id: Long) = NeteaseLink(playlistId = id)
        fun artist(id: Long) = NeteaseLink(artistId = id)

        fun canonical(kind: NeteaseKind, id: Long): String = "https://music.163.com/${kind.path}?id=$id"

        /** True when [url] points at a NetEase Cloud Music page or share short link. */
        fun isAllowed(url: String): Boolean = runCatching {
            val uri = URI(url.trim())
            val host = uri.host.orEmpty().lowercase(Locale.ROOT)
            val defaultPort = when (uri.scheme.orEmpty().lowercase(Locale.ROOT)) {
                "https" -> 443
                "http" -> 80
                else -> return@runCatching false
            }
            (uri.port == -1 || uri.port == defaultPort) &&
                uri.rawUserInfo == null && !uri.rawAuthority.orEmpty().endsWith(':') &&
                (host == "163cn.tv" || host.endsWith(".163cn.tv") || host == "music.163.com" || host.endsWith(".music.163.com"))
        }.getOrDefault(false)

        fun isShort(url: String): Boolean = runCatching {
            val host = URI(url.trim()).host.orEmpty().lowercase(Locale.ROOT)
            isAllowed(url) && (host == "163cn.tv" || host.endsWith(".163cn.tv"))
        }.getOrDefault(false)

        /** First NetEase URL found inside pasted share text, if any. */
        fun extractUrl(text: String): String? = SHARE_PATTERN.findAll(text)
            .map { it.value.trimEnd(*TRAILING) }
            .firstOrNull(::isAllowed)

        /** Parse a link from arbitrary pasted text (share text, bare URL, …). */
        fun parse(text: String): NeteaseLink? = extractUrl(text)?.let(::parseUrl)

        /** Parse an already-extracted URL. Returns a [short] placeholder for 163cn.tv links. */
        fun parseUrl(url: String): NeteaseLink? {
            if (!isAllowed(url)) return null
            if (isShort(url)) return NeteaseLink(short = true)
            val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
            val candidates = buildList {
                add(uri.path.orEmpty() + uri.rawQuery?.let { "?$it" }.orEmpty())
                val fragment = uri.fragment.orEmpty()
                if (fragment.isNotBlank()) add(fragment.removePrefix("!").let { if (it.startsWith("/")) it else "/$it" })
            }
            for (candidate in candidates) parsePathQuery(candidate)?.let { return it }
            return null
        }

        private fun kindOf(segment: String): NeteaseKind? = when (segment.lowercase(Locale.ROOT)) {
            "song" -> NeteaseKind.Song
            "album" -> NeteaseKind.Album
            "playlist" -> NeteaseKind.Playlist
            "artist" -> NeteaseKind.Artist
            else -> null
        }

        private fun build(kind: NeteaseKind, id: Long): NeteaseLink = when (kind) {
            NeteaseKind.Song -> song(id)
            NeteaseKind.Album -> album(id)
            NeteaseKind.Playlist -> playlist(id)
            NeteaseKind.Artist -> artist(id)
        }

        private fun parsePathQuery(pathAndQuery: String): NeteaseLink? {
            val path = pathAndQuery.substringBefore('?').substringBefore('#')
            val query = pathAndQuery.substringAfter('?', "").substringBefore('#')
            val segments = path.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            val queryIds = query.split('&').mapNotNull { part ->
                val name = part.substringBefore('=').trim().lowercase(Locale.ROOT)
                val value = part.substringAfter('=', "").trim()
                if (name == "id") value.toLongOrNull()?.takeIf { it > 0L } else null
            }
            if (segments.isEmpty()) return null
            val last = segments.last()
            // /song?id=123 or /#/song?id=123
            kindOf(last)?.let { kind ->
                val id = queryIds.firstOrNull() ?: return@let
                return build(kind, id)
            }
            // /song/123
            if (segments.size >= 2) {
                val digits = last.toLongOrNull()
                val kind = kindOf(segments[segments.size - 2])
                if (digits != null && digits > 0 && kind != null) {
                    return build(kind, digits)
                }
            }
            return null
        }
    }
}
