package io.github.bilidownload

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale

@ConsistentCopyVisibility
data class BiliCollectionLink internal constructor(
    val kind: Kind,
    val owner: Long,
    val id: Long,
) {
    enum class Kind { Favorites, Season, Series, Uploads }

    internal val key: String get() = "bili-" + kind.name.lowercase(Locale.ROOT) + "-$owner-$id"

    internal val referer: String get() = when (kind) {
        Kind.Favorites -> "https://www.bilibili.com/medialist/detail/ml$id"
        Kind.Season -> "https://space.bilibili.com/$owner/lists/$id?type=season"
        Kind.Series -> "https://space.bilibili.com/$owner/lists/$id?type=series"
        Kind.Uploads -> "https://space.bilibili.com/$owner/upload/video"
    }

    companion object {
        private val positive = Regex("[0-9]{1,19}")
        private val favoritePath = Regex("(?:/([0-9]+))?/favlist")
        private val mediaListPath = Regex("/medialist/detail/ml([0-9]+)")
        private val savedKey = Regex("bili-(favorites|season|series|uploads)-([0-9]+)-([0-9]+)")

        internal fun fromSavedKey(key: String): BiliCollectionLink? {
            val match = savedKey.matchEntire(key) ?: return null
            val kind = Kind.entries.first { it.name.lowercase(Locale.ROOT) == match.groupValues[1] }
            val owner = match.groupValues[2].toLongOrNull() ?: return null
            val id = number(match.groupValues[3]) ?: return null
            if (kind != Kind.Favorites && owner <= 0L) return null
            return BiliCollectionLink(kind, owner, id)
        }

        internal fun parse(url: String): BiliCollectionLink? {
            if (!Links.allowed(url)) return null
            val uri = URI(url)
            val host = uri.host?.lowercase(Locale.ROOT) ?: return null
            if (host !in listOf("space.bilibili.com", "www.bilibili.com", "m.bilibili.com", "bilibili.com")) return null
            val path = uri.path.trimEnd('/')
            val query = uri.rawQuery.orEmpty().split('&').mapNotNull { parameter ->
                val key = parameter.substringBefore('=').takeIf(String::isNotEmpty) ?: return@mapNotNull null
                val value = runCatching { URLDecoder.decode(parameter.substringAfter('=', ""), "UTF-8") }.getOrNull()
                    ?: return@mapNotNull null
                key to value
            }.toMap()
            val favorite = favoritePath.matchEntire(path)
            if (favorite != null) {
                val rawOwner = favorite.groupValues[1]
                val owner = when {
                    rawOwner.isEmpty() -> 0L
                    host == "space.bilibili.com" -> number(rawOwner) ?: return null
                    else -> return null
                }
                val id = number(query["fid"]) ?: return null
                return BiliCollectionLink(Kind.Favorites, owner, id)
            }
            if (host != "space.bilibili.com") {
                val id = mediaListPath.matchEntire(path)?.groupValues?.get(1)?.let(::number) ?: return null
                return BiliCollectionLink(Kind.Favorites, 0, id)
            }
            val parts = path.removePrefix("/").split('/')
            val owner = number(parts.firstOrNull()) ?: return null
            return when {
                parts.size == 1 || parts.drop(1) in listOf(listOf("upload"), listOf("video"), listOf("upload", "video")) ->
                    BiliCollectionLink(Kind.Uploads, owner, owner)
                parts.size == 3 && parts[1] == "lists" -> {
                    val kind = when (query["type"]) {
                        null, "", "season" -> Kind.Season
                        "series" -> Kind.Series
                        else -> return null
                    }
                    number(parts[2])?.let { BiliCollectionLink(kind, owner, it) }
                }
                parts.size == 3 && parts[1] == "channel" -> {
                    val kind = when (parts[2]) {
                        "collectiondetail" -> Kind.Season
                        "seriesdetail" -> Kind.Series
                        else -> return null
                    }
                    number(query["sid"])?.let { BiliCollectionLink(kind, owner, it) }
                }
                else -> null
            }
        }

        private fun number(value: String?): Long? =
            value?.takeIf(positive::matches)?.toLongOrNull()?.takeIf { it > 0L }
    }
}

internal object BiliCollections {
    private const val api = "https://api.bilibili.com"
    private val videoId = Regex("BV[a-zA-Z0-9]{10}")

    suspend fun page(
        cursor: PlaylistPage,
        get: suspend (String) -> JSONObject,
        signedUrl: suspend (String, Map<String, String>) -> String,
        details: suspend (String) -> List<MediaItem>,
    ): YoutubeCatalog {
        val link = requireNotNull(cursor.bili)
        val current = cursor.start
        require(current > 0)
        val size = if (link.kind == BiliCollectionLink.Kind.Favorites) 20 else 30
        val data = when (link.kind) {
            BiliCollectionLink.Kind.Favorites -> try {
                get("$api/x/v3/fav/resource/list?media_id=${link.id}&pn=$current&ps=$size&platform=web")
            } catch (e: BiliException) {
                if (e.apiCode != -403 && e.httpStatus != 403) throw e
                throw BiliException("此收藏夹未公开，请登录有权限的 B 站账号后重试。", BiliErrorKind.LoginRequired,
                    httpStatus = e.httpStatus, apiCode = e.apiCode)
            }
            BiliCollectionLink.Kind.Season ->
                get("$api/x/polymer/web-space/seasons_archives_list?mid=${link.owner}&season_id=${link.id}&page_num=$current&page_size=$size")
            BiliCollectionLink.Kind.Series ->
                get("$api/x/series/archives?mid=${link.owner}&series_id=${link.id}&pn=$current&ps=$size")
            BiliCollectionLink.Kind.Uploads -> get(signedUrl("x/space/wbi/arc/search", linkedMapOf(
                "mid" to link.owner.toString(), "pn" to current.toString(), "ps" to size.toString(),
                "order" to "pubdate", "tid" to "0", "keyword" to "", "platform" to "web",
                "web_location" to "333.1387", "order_avoided" to "true", "special_type" to "", "index" to "0",
            )))
        }
        val rows = when (link.kind) {
            BiliCollectionLink.Kind.Favorites -> data.optJSONArray("medias")
            BiliCollectionLink.Kind.Uploads -> data.optJSONObject("list")?.optJSONArray("vlist")
            else -> data.optJSONArray("archives")
        }
        val title = cursor.collectionTitle ?: title(link, data, rows, get)
        val ids = (0 until (rows?.length() ?: 0)).mapNotNull { index ->
            val row = rows?.optJSONObject(index) ?: return@mapNotNull null
            if (link.kind == BiliCollectionLink.Kind.Favorites &&
                (row.optInt("type") !in listOf(0, 2) || row.optInt("attr") and 1 != 0)) return@mapNotNull null
            row.optString("bvid").takeIf(videoId::matches)
                ?: row.optString("bv_id").takeIf(videoId::matches)
                ?: (row.optLong("aid").takeIf { it > 0 } ?: row.optLong("id").takeIf { it > 0 })?.let { "av$it" }
        }.distinct()
        val items = ids.mapMetadata { id ->
            try {
                details(id).map { it.copy(playlistId = link.key, collectionTitle = title) }
            } catch (e: BiliException) {
                if (e.httpStatus != 404 && e.apiCode !in setOf(-404, 62002, 62004)) throw e
                emptyList()
            }
        }.flatten().distinctBy { it.id }

        val next = if (current < Int.MAX_VALUE && hasMore(link.kind, data, rows, current, size))
            PlaylistPage(link.key, current + 1, collectionTitle = title, bili = link) else null
        return YoutubeCatalog(items, more = next, collectionTitle = title)
    }

    private suspend fun title(
        link: BiliCollectionLink,
        data: JSONObject,
        rows: JSONArray?,
        get: suspend (String) -> JSONObject,
    ): String = when (link.kind) {
        BiliCollectionLink.Kind.Favorites -> data.optJSONObject("info")?.optString("title").orEmpty().ifBlank { "收藏夹 ${link.id}" }
        BiliCollectionLink.Kind.Season -> data.optJSONObject("meta")?.optString("name").orEmpty().ifBlank { "合集 ${link.id}" }
        BiliCollectionLink.Kind.Series -> data.optJSONObject("meta")?.optString("name").orEmpty().ifBlank {
            val name = try {
                get("$api/x/series/series?series_id=${link.id}").optJSONObject("meta")?.optString("name").orEmpty()
            } catch (_: BiliException) {
                ""
            } catch (_: IOException) {
                ""
            }
            name.ifBlank { "系列 ${link.id}" }
        }
        BiliCollectionLink.Kind.Uploads -> rows?.optJSONObject(0)?.optString("author").orEmpty()
            .takeIf { it.isNotBlank() }?.let { "${it}的投稿" } ?: "UP 主 ${link.owner} 的投稿"
    }

    private fun hasMore(kind: BiliCollectionLink.Kind, data: JSONObject, rows: JSONArray?, current: Int, pageSize: Int): Boolean {
        if (rows == null || rows.length() == 0) return false
        if (kind == BiliCollectionLink.Kind.Favorites && data.has("has_more") && !data.isNull("has_more")) {
            return data.optBoolean("has_more") || data.optInt("has_more") != 0
        }
        val page = data.optJSONObject("page")
        val total = when (kind) {
            BiliCollectionLink.Kind.Favorites -> data.optJSONObject("info")?.optLong("media_count", -1)
            BiliCollectionLink.Kind.Uploads -> page?.optLong("count", -1)
            BiliCollectionLink.Kind.Season -> page?.optLong("total")?.takeIf { it > 0 }
                ?: data.optJSONObject("meta")?.optLong("total")?.takeIf { it > 0 }
            else -> page?.optLong("total", -1)
        }
        val size = (page?.optInt("page_size", page.optInt("size", page.optInt("ps", pageSize))) ?: pageSize)
            .takeIf { it > 0 } ?: pageSize
        return if (total != null && total >= 0) current.toLong() * size < total else rows.length() >= size
    }
}
