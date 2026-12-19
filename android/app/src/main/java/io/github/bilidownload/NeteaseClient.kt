package io.github.bilidownload

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** One resolved NetEase Cloud Music catalog (song / album / playlist / artist). */
@Immutable
data class NeteaseCatalog(
    val items: List<MediaItem>,
    val title: String = "",
    val target: String? = null,
    val variants: List<Variant>? = null,
    val audio: List<AudioTrack>? = null
) {
    val defaults: List<String> get() = target?.let { listOf(it) } ?: emptyList()
}

enum class NeteaseSearchKind(internal val code: Int, internal val resultKey: String, internal val countKey: String) {
    Song(1, "songs", "songCount"),
    Album(10, "albums", "albumCount"),
    Playlist(1000, "playlists", "playlistCount"),
    Artist(100, "artists", "artistCount"),
}

@Immutable
data class NeteaseSearchCollection(
    val id: String,
    val title: String,
    val subtitle: String,
    val cover: String,
    val url: String,
    val trackCount: Int,
)

@Immutable
data class NeteaseSearchPage(
    val songs: List<MediaItem>,
    val collections: List<NeteaseSearchCollection>,
    val nextOffset: Int?,
)

/** Downloaded NetEase audio plus the real (URL-response based) track metadata. */
@Immutable
data class NeteaseDownload(val audio: File, val output: AudioOutput, val extension: String, val quality: Int)

/** Each request keeps its own generation's map. A late response can only update that detached map. */
internal class NeteaseCache<K, V>(private val capacity: Int) {
    private var owner: Long? = null
    private var entries = newEntries()

    private fun newEntries(): MutableMap<K, V> = Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > capacity
        }
    )

    @Synchronized fun forGeneration(generation: Long): MutableMap<K, V> {
        if (owner != null && owner != generation) entries = newEntries()
        owner = generation
        return entries
    }

    @Synchronized fun clear() {
        owner = null
        entries = newEntries()
    }
}

internal fun neteaseTrackIds(playlist: JSONObject): List<Long> {
    fun ids(key: String): List<Long> {
        val rows = playlist.optJSONArray(key) ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val row = rows.opt(index)
            val id = if (row is JSONObject) row.opt("id") else row
            id?.toString()?.toLongOrNull()?.takeIf { it > 0 }
        }
    }
    return ids("trackIds").ifEmpty { ids("tracks") }
}

/**
 * NetEase Cloud Music HTTP client (research §C).
 *
 * Mirrors `BiliApi` / `YoutubeClient` conventions: `HttpURLConnection`, manual cookie handling,
 * `StateFlow` sessions and Chinese error messages. Pure protocol logic (crypto, decoders, quality
 * table) lives in separate JVM-only files so [NeteaseTest] can run without Android.
 */
class NeteaseClient(@Suppress("unused") private val context: Context, val session: Session) {
    private val anonymousCookie: String by lazy { NeteaseCookies.anonymous() }
    private val songCache = NeteaseCache<Long, SongInfo>(1_024)
    private val urlCache = NeteaseCache<UrlCacheKey, CachedUrl>(128)

    private fun <K, V> requestContext(cache: NeteaseCache<K, V>) = synchronized(session) {
        cache.forGeneration(session.generation) to cookieHeader()
    }

    private data class UrlCacheKey(val songId: Long, val code: Int, val network: NetworkSettings)

    private data class CachedUrl(val result: UrlResult, val expiresAt: Long)

    private data class UrlResult(
        val url: String?,
        val size: Long,
        val br: Int,
        val type: String?,
        val level: String?,
        val expi: Long,
        val fee: Int,
        val freeTrial: Boolean,
        val code: Int,
        val md5: String = ""
    )

    private data class ProbeResult(val result: UrlResult?, val error: BiliException?, val answered: Boolean)

    private data class HttpResponse(val status: Int, val body: String, val contentType: String?, val location: String?)

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        const val REFERER = "https://music.163.com/"
        const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        const val LOGIN_URL = "https://y.music.163.com/m/login"
        const val EAPI_HOST = "https://interface3.music.163.com"

        private const val CONNECT_TIMEOUT = 30_000
        private const val READ_TIMEOUT = 60_000
        private const val MAX_DETAIL_BATCH = 500
        private const val URL_CACHE_MS = 10 * 60 * 1000L
        private const val FORM = "application/x-www-form-urlencoded"
        private const val SEARCH_URL = "https://music.163.com/api/cloudsearch/pc"

        private const val NEED_LOGIN = "该歌曲需要登录网易云音乐账号，请登录后重试。"
        private const val NEED_VIP = "该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。"
        private const val TRIAL = "会员专享，当前仅可试听。"
        private const val RESTRICTED = "网易云音乐请求受限，请稍后重试。"
        private const val URL_FAILED = "音频直链请求失败，请检查登录状态或稍后重试。"
        private const val NO_SONG = "没有找到可下载的歌曲。"
        private const val UNAVAILABLE = "该歌曲暂时无法下载（可能因版权限制或下架）。"
        private const val QUALITY_UNAVAILABLE = "当前音质不可用，请选择更低音质。"
        private const val LOGIN_MISSING = "还没有获取到登录信息，请先完成网页登录。"
        private const val LOGIN_FAILED = "登录验证未通过，请重试。"
        private const val BAD_LINK = "无法解析这个网易云音乐短链接，请换用完整链接。"
        private const val BAD_DATA = "网易云音乐接口返回了无法解析的数据。"

        /** UI quality menu for a NetEase item ("音质上限"). */
        fun qualityOptions(item: MediaItem): List<Variant> = NeteaseQuality.variants(item)

        internal suspend fun requestLyrics(songId: String, getJson: suspend (String) -> JSONObject): String? {
            if (songId.isEmpty() || songId.any { it !in '0'..'9' }) return null

            val json = getJson("https://music.163.com/api/song/lyric?id=$songId&lv=1&tv=-1")
            if (json.optBoolean("nolyric") || json.optBoolean("uncollected")) return null
            val original = json.optJSONObject("lrc")?.opt("lyric") as? String
            if (original.isNullOrBlank()) return null
            val translation = json.optJSONObject("tlyric")?.opt("lyric") as? String
            return NeteaseLyrics.merge(original, translation)
        }

        internal suspend fun requestSearch(
            query: String,
            kind: NeteaseSearchKind,
            offset: Int,
            limit: Int,
            post: suspend (String, String) -> JSONObject,
        ): NeteaseSearchPage {
            require(offset >= 0 && limit in 1..100)
            val keyword = query.trim()
            if (keyword.isEmpty()) return NeteaseSearchPage(emptyList(), emptyList(), null)
            val form = "s=" + WeapiCrypto.encode(keyword) + "&type=" + kind.code + "&offset=" + offset + "&limit=" + limit
            val result = post(SEARCH_URL, form).optJSONObject("result")
                ?: return NeteaseSearchPage(emptyList(), emptyList(), null)
            val rows = result.optJSONArray(kind.resultKey)
                ?: return NeteaseSearchPage(emptyList(), emptyList(), null)
            val songs = mutableListOf<MediaItem>()
            val collections = mutableListOf<NeteaseSearchCollection>()
            for (index in 0 until rows.length()) {
                val row = rows.optJSONObject(index) ?: continue
                if (kind == NeteaseSearchKind.Song) {
                    val song = parseSong(row, respectPlayableCap = true)?.takeIf { it.available } ?: continue
                    val rowIndex = (offset.toLong() + index).coerceAtMost(Int.MAX_VALUE - 1L).toInt()
                    songs += itemOf(song, rowIndex, 1, null)
                } else {
                    parseSearchCollection(row, kind)?.let(collections::add)
                }
            }

            val end = offset.toLong() + rows.length()
            val count = result.optLong(kind.countKey, -1L)
            val more = when {
                result.opt("hasMore") is Boolean -> result.optBoolean("hasMore")
                result.opt("more") is Boolean -> result.optBoolean("more")
                count >= 0L -> end < count
                else -> rows.length() >= limit
            }
            val nextOffset = end.takeIf { more && rows.length() > 0 && it <= Int.MAX_VALUE }?.toInt()
            return NeteaseSearchPage(songs, collections, nextOffset)
        }

        private fun parseSearchCollection(row: JSONObject, kind: NeteaseSearchKind): NeteaseSearchCollection? {
            val id = row.str("id").toLongOrNull()?.takeIf { it > 0 } ?: return null
            val title = row.str("name").trim().ifBlank { return null }
            if (kind == NeteaseSearchKind.Artist) {
                val aliases = row.optJSONArray("alias")
                val subtitle = (0 until (aliases?.length() ?: 0)).mapNotNull { index ->
                    (aliases?.opt(index) as? String)?.trim()?.takeIf(String::isNotEmpty)
                }.joinToString(" / ")
                val cover = normalizeCover(row.str("picUrl").ifBlank { row.str("img1v1Url") })
                val count = row.optLong("musicSize").takeIf { it > 0 } ?: row.optLong("trackCount")
                return NeteaseSearchCollection(id.toString(), title, subtitle, cover,
                    NeteaseLink.canonical(NeteaseKind.Artist, id), count.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            }
            val isAlbum = kind == NeteaseSearchKind.Album
            val subtitle = if (isAlbum) {
                artistNames(row.optJSONArray("artists")).joinToString("、")
                    .ifBlank { row.optJSONObject("artist")?.str("name").orEmpty() }
            } else row.optJSONObject("creator")?.str("nickname").orEmpty()
            val cover = normalizeCover(row.str(if (isAlbum) "picUrl" else "coverImgUrl"))
            val trackCount = (if (isAlbum) row.optInt("size", row.optInt("trackCount")) else row.optInt("trackCount"))
                .coerceAtLeast(0)
            val type = if (isAlbum) NeteaseKind.Album else NeteaseKind.Playlist
            return NeteaseSearchCollection(id.toString(), title, subtitle, cover, NeteaseLink.canonical(type, id), trackCount)
        }
    }

    // ------------------------------------------------------------------------------------------
    // Session / cookies
    // ------------------------------------------------------------------------------------------

    fun savedCookieHeader(): String = runCatching { session.get() }.getOrNull().orEmpty()

    /** Cookie header used for every request: anonymous defaults merged with the saved session. */
    fun cookieHeader(): String {
        val saved = savedCookieHeader()
        return if (saved.isBlank()) anonymousCookie else NeteaseCookies.merge(anonymousCookie, saved)
    }

    val hasSession: Boolean get() = NeteaseCookies.hasAuth(savedCookieHeader())

    /**
     * Validate a raw cookie header captured from the login WebView and persist it in [session].
     * Throws [BiliException] with [BiliErrorKind.NeteaseSession] when the cookie is unusable.
     */
    suspend fun validateAndSave(header: String): AccountInfo {
        val generation = session.generation
        val filtered = NeteaseCookies.header(header)
        val info = validate(filtered)
        withContext(Dispatchers.IO) {
            synchronized(session) {
                if (session.generation != generation) throw BiliException("登录状态已变化，请重试。")
                session.save(filtered, info.username.orEmpty())
                session.state = SessionState.Authenticated
                clearCaches()
            }
        }
        return info
    }

    /** Check a raw cookie header without saving it (used by [validateAndSave]). */
    suspend fun validate(header: String): AccountInfo = withContext(Dispatchers.IO) {
        val filtered = NeteaseCookies.header(header)
        if (!NeteaseCookies.hasAuth(filtered)) throw BiliException(LOGIN_MISSING, BiliErrorKind.NeteaseSession)
        val json = accountJson(filtered)
        val account = json.optJSONObject("account") ?: throw BiliException(LOGIN_FAILED, BiliErrorKind.NeteaseSession)
        val profile = json.optJSONObject("profile")
        val nickname = profile?.str("nickname").orEmpty().ifBlank { account.str("nickname") }
        return@withContext AccountInfo(SessionState.Authenticated, nickname.ifBlank { null })
    }

    /** Refresh the account state from the server (research §C.5 account endpoint). */
    suspend fun account(): AccountInfo = withContext(Dispatchers.IO) {
        val (generation, cookie) = synchronized(session) { session.generation to cookieHeader() }
        if (!NeteaseCookies.hasAuth(cookie)) return@withContext AccountInfo(SessionState.Guest)
        val json = runCatching { accountJson(cookie) }.getOrElse {
            if (it is BiliException && it.kind == BiliErrorKind.NeteaseSession) session.expire(generation)
            throw it
        }
        val account = json.optJSONObject("account")
        if (account == null) {
            session.expire(generation)
            return@withContext AccountInfo(SessionState.Expired)
        }
        val profile = json.optJSONObject("profile")
        val nickname = profile?.str("nickname").orEmpty().ifBlank { account.str("nickname") }
        session.acceptNavigation(generation, true, nickname)
        AccountInfo(SessionState.Authenticated, nickname.takeIf { it.isNotBlank() })
    }

    fun logout() {
        session.clear()
        clearCaches()
    }

    fun clearCaches() {
        songCache.clear()
        urlCache.clear()
    }

    // ------------------------------------------------------------------------------------------
    // Resolution
    // ------------------------------------------------------------------------------------------

    suspend fun search(query: String, kind: NeteaseSearchKind, offset: Int = 0, limit: Int = 30): NeteaseSearchPage =
        requestSearch(query, kind, offset, limit) { url, body -> plainPost(url, body) }

    /** Resolve one NetEase URL / share text into a catalog of downloadable songs. */
    suspend fun resolve(input: String): NeteaseCatalog = withContext(Dispatchers.IO) {
        val raw = NeteaseLink.extractUrl(input) ?: throw BiliException(NO_SONG)
        var link = NeteaseLink.parseUrl(raw) ?: throw BiliException(NO_SONG)
        if (link.short) {
            val expanded = expandShortLink(raw) ?: throw BiliException(BAD_LINK)
            link = NeteaseLink.parseUrl(expanded) ?: throw BiliException(BAD_LINK)
        }
        when (link.kind) {
            NeteaseKind.Song -> resolveSong(link.id)
            NeteaseKind.Album -> resolveAlbum(link.id)
            NeteaseKind.Playlist -> resolvePlaylist(link.id)
            NeteaseKind.Artist -> resolveArtist(link.id)
            null -> throw BiliException(NO_SONG)
        }
    }

    /** Quality options for the HomeScreen "音质上限" menu (ascending quality). */
    suspend fun variants(item: MediaItem): List<Variant> = withContext(Dispatchers.Default) {
        NeteaseQuality.variants(item)
    }

    /** Selectable qualities for one song (HomeScreen per-item 音质 menu). */
    suspend fun audio(item: MediaItem): List<AudioTrack> = withContext(Dispatchers.Default) {
        NeteaseQuality.availableLevels(item).map { NeteaseQuality.trackFor(item, it.code) }
    }

    private suspend fun resolveSong(id: Long): NeteaseCatalog {
        val info = songDetails(listOf(id)).firstOrNull() ?: throw BiliException(UNAVAILABLE)
        if (!info.available) throw BiliException(UNAVAILABLE)
        val item = itemOf(info, 0, 1, null)
        return NeteaseCatalog(listOf(item), info.name, item.id, NeteaseQuality.variants(item), NeteaseQuality.availableLevels(item).map { NeteaseQuality.trackFor(item, it.code) })
    }

    private suspend fun resolveAlbum(id: Long): NeteaseCatalog {
        val json = runCatching { weapi("v1/album/$id", emptyMap()) }
            .getOrElse { plainGet("https://music.163.com/api/album/$id") }
        val album = json.optJSONObject("album") ?: json
        val songsJson = album.optJSONArray("songs") ?: json.optJSONArray("songs")
            ?: album.optJSONArray("tracks") ?: json.optJSONArray("tracks")
        val infos = songsJson.objects().mapNotNull(::parseSong).filter { it.available }
        if (infos.isEmpty()) throw BiliException(NO_SONG)
        val collectionTitle = album.str("name").takeIf { it.isNotBlank() }
            ?: infos.firstNotNullOfOrNull { info -> info.song.album.takeIf { it.isNotBlank() } }
        val cover = normalizeCover(album.str("picUrl"))
        val playlistKey = "ne:album:$id"
        val items = infos.mapIndexed { index, info -> itemOf(info, index, infos.size, playlistKey, cover, collectionTitle) }
        return NeteaseCatalog(items, collectionTitle ?: "专辑")
    }

    private suspend fun resolvePlaylist(id: Long): NeteaseCatalog {
        val json = runCatching { plainPost("https://music.163.com/api/v6/playlist/detail", "id=$id&n=100000&s=8") }
            .recoverCatching { weapi("v6/playlist/detail", linkedMapOf("id" to id.toString(), "n" to "100000", "s" to "8")) }
            .getOrElse { plainGet("https://music.163.com/api/v6/playlist/detail?id=$id&n=100000&s=8") }
        val playlist = json.optJSONObject("playlist") ?: throw BiliException(UNAVAILABLE)
        val collectionTitle = playlist.str("name").takeIf { it.isNotBlank() }
        val cover = normalizeCover(playlist.str("coverImgUrl"))
        val ids = neteaseTrackIds(playlist)
        if (ids.isEmpty()) throw BiliException(NO_SONG)
        val byId = songDetails(ids).associateBy { it.song.songId }
        val infos = ids.mapNotNull { byId[it] }.filter { it.available }
        if (infos.isEmpty()) throw BiliException(NO_SONG)
        val playlistKey = "ne:playlist:$id"
        val items = infos.mapIndexed { index, info -> itemOf(info, index, infos.size, playlistKey, cover, collectionTitle) }
        return NeteaseCatalog(items, collectionTitle ?: "歌单")
    }

    private suspend fun resolveArtist(id: Long): NeteaseCatalog {
        val json = plainGet("https://music.163.com/api/artist/top/song?id=$id")
        val songsJson = json.optJSONArray("songs") ?: json.optJSONArray("hotSongs")
        val infos = songsJson.objects().mapNotNull(::parseSong).filter { it.available }
        if (infos.isEmpty()) throw BiliException(NO_SONG)
        val artistName = json.optJSONObject("artist")?.str("name").orEmpty()
            .ifBlank { infos.firstOrNull()?.song?.artist.orEmpty() }
        val playlistKey = "ne:artist:$id"
        val items = infos.mapIndexed { index, info -> itemOf(info, index, infos.size, playlistKey) }
        return NeteaseCatalog(items, artistName.ifBlank { "歌手热门歌曲" })
    }

    /** Follow 163cn.tv redirects (research §C.4: never parse the SPA HTML, only the Location). */
    private suspend fun expandShortLink(url: String): String? {
        var current = upgradeToHttps(url)
        val seen = mutableSetOf<String>()
        repeat(6) {
            if (!NeteaseLink.isShort(current) || !seen.add(current)) return null
            val response = fetch("GET", current, null, "")
            if (response.status !in setOf(301, 302, 303, 307, 308)) return null
            val location = response.location ?: return null
            val resolved = runCatching { URI(current).resolve(location).toString() }.getOrNull() ?: return null
            if (NeteaseLink.isShort(resolved)) {
                current = upgradeToHttps(resolved)
                return@repeat
            }
            return resolved.takeIf(NeteaseLink::isAllowed)
        }
        return null
    }

    // ------------------------------------------------------------------------------------------
    // Song detail
    // ------------------------------------------------------------------------------------------

    private suspend fun songDetails(ids: List<Long>): List<SongInfo> {
        if (ids.isEmpty()) return emptyList()
        val (cache, cookie) = requestContext(songCache)
        // Playlists may be larger than the LRU. Keep this request's complete result separately.
        val results = HashMap<Long, SongInfo>()
        val missing = ids.distinct().filter { id ->
            val cached = cache[id]
            if (cached != null) results[id] = cached
            cached == null
        }
        for (chunk in missing.chunked(MAX_DETAIL_BATCH)) {
            val c = JSONArray()
            for (id in chunk) c.put(JSONObject().put("id", id))
            val json = runCatching { weapi("v3/song/detail", linkedMapOf("c" to c.toString()), cookie) }
                .getOrElse {
                    plainGet("https://music.163.com/api/v3/song/detail?c=" + BiliApi.encode(c.toString()), cookie)
                }
            val songs = json.optJSONArray("songs") ?: json.optJSONArray("data")
            for (song in songs.objects()) parseSong(song)?.let {
                results[it.song.songId] = it
                cache[it.song.songId] = it
            }
        }
        return ids.mapNotNull(results::get)
    }

    // ------------------------------------------------------------------------------------------
    // Fetch (URL chain + downgrade + download)
    // ------------------------------------------------------------------------------------------

    /** Fetch the original lyrics and translation as one LRC string. */
    suspend fun getLyrics(songId: String): String? = requestLyrics(songId) { url -> plainGet(url) }

    /**
     * Fetch one song: resolve a direct URL (eapi → weapi → plain GET with quality downgrade),
     * download the plain audio file and build the real [AudioTrack]. Never returns `.ncm` bytes:
     * online downloads are plain mp3/flac/wav; encrypted payloads only come from local files.
     */
    internal suspend fun fetchSong(
        entry: DownloadEntry,
        quality: Int,
        directory: File,
        transfer: DownloadTransfer? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> }
    ): NeteaseDownload = withContext(Dispatchers.IO) {
        val item = entry.item
        val song = item.netease ?: throw BiliException(NO_SONG)
        directory.mkdirs()
        val requested = if (NeteaseQuality.levelFor(quality) != null) quality else NeteaseQuality.defaultCode(item)
        var sessionError: BiliException? = null
        var vipError: BiliException? = null
        var otherError: BiliException? = null
        var chosenLevel: NeteaseQuality.Level? = null
        var chosen: UrlResult? = null
        val (cache, cookie) = requestContext(urlCache)
        for (level in NeteaseQuality.downgradeChain(requested)) {
            val cacheKey = UrlCacheKey(song.songId, level.code, BiliApplication.networkSettings.current)
            cache[cacheKey]?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let { cached ->
                chosenLevel = level
                chosen = cached.result
            }
            if (chosen != null) break
            onProgress(0.01f, "正在获取音频直链（${level.label}）…")
            val probeResult = probe(song.songId, level, cookie)
            val result = probeResult.result
            if (result != null && !result.url.isNullOrBlank()) {
                chosenLevel = level
                chosen = result
                if (cacheKey.network === BiliApplication.networkSettings.current) {
                    val ttl = if (result.expi > 0) result.expi.coerceAtMost(URL_CACHE_MS / 1000) * 1000 else URL_CACHE_MS
                    cache[cacheKey] = CachedUrl(result, System.currentTimeMillis() + ttl)
                }
                break
            }
            val error = probeResult.error
            when (error?.kind) {
                BiliErrorKind.NeteaseSession -> sessionError = sessionError ?: error
                BiliErrorKind.NeteaseVip -> vipError = vipError ?: error
                else -> otherError = otherError ?: error
            }
        }
        val level = chosenLevel ?: throw (sessionError ?: vipError ?: otherError ?: BiliException(QUALITY_UNAVAILABLE))
        val urlResult = chosen ?: throw BiliException(URL_FAILED)
        val url = urlResult.url ?: throw BiliException(URL_FAILED)
        onProgress(0.05f, "正在下载（${level.label}）…")
        val reportedLevel = urlResult.level?.let(NeteaseQuality::levelForLevel)
        var extension = extensionOf(urlResult.type, reportedLevel ?: level)
        val target = File(directory, "netease-${song.songId}$extension")
        val source = NeteaseDownloadSource(
            songId = song.songId.toString(),
            level = urlResult.level?.ifBlank { level.level } ?: level.level,
            extension = extension,
            bitrate = urlResult.br,
            size = urlResult.size,
            md5 = urlResult.md5
        )
        downloadToFile(url, target, source, transfer, onProgress, cookie)
        transfer?.finish()
        onProgress(0.9f, "正在校验音频…")
        var file = target
        var decoded: DecodedAudioMeta? = null
        if (EncryptedAudio.isEncrypted(file.name, readHead(file, 16))) {
            val coroutine = currentCoroutineContext()
            val (decodedFile, meta) = EncryptedAudio.decodeToFile(file, file.name, directory, "netease-${song.songId}-dec") {
                coroutine.ensureActive()
            }
            if (file.absolutePath != decodedFile.absolutePath) file.delete()
            file = decodedFile
            extension = meta.extension
            decoded = meta
        }
        val tags = decoded?.tags?.takeIf { it.title.isNotBlank() } ?: NeteaseQuality.tagsFor(item)
        val actualLevel = NeteaseQuality.downloadedLevel(urlResult.level, urlResult.br, extension, level)
        val bitrate = if (urlResult.br > 0) urlResult.br / 1000 else actualLevel.bitrate / 1000
        val track = AudioTrack(
            id = "netease-${actualLevel.code}",
            codec = decoded?.codec ?: AudioSniff.codec(extension),
            bitrate = bitrate,
            language = "",
            channels = 2,
            duration = (song.durationMs / 1000.0),
            mixed = false,
            bytes = file.length(),
            audioBytes = file.length(),
            tags = tags,
            container = AudioSniff.mime(extension)
        )
        onProgress(1f, "下载完成")
        NeteaseDownload(file, AudioOutput(track, entry.audioOutput?.mp3Kbps ?: 0), extension, actualLevel.code)
    }

    /** eapi → weapi → plain GET chain for one quality level (short-circuits on first playable URL). */
    private suspend fun probe(songId: Long, level: NeteaseQuality.Level, cookie: String): ProbeResult {
        val ids = "[$songId]"
        val results = ArrayList<UrlResult>(3)
        val errors = ArrayList<Exception>(3)

        suspend fun attempt(call: suspend () -> JSONObject): UrlResult? {
            val payload = try {
                call()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += e
                return null
            }
            val parsed = parseUrlResult(payload) ?: return null
            results += parsed
            return parsed.takeIf { !it.url.isNullOrBlank() && !it.freeTrial }
        }

        if (NeteaseCookies.hasAuth(cookie)) {
            attempt {
                eapi(
                    "/song/enhance/player/url/v1",
                    linkedMapOf("ids" to ids, "level" to level.level, "encodeType" to encodeType(level)), cookie
                )
            }?.let { return ProbeResult(it, null, true) }
        }
        attempt {
            weapi("song/enhance/player/url", linkedMapOf("ids" to ids, "br" to level.bitrate.toString()), cookie)
        }?.let { return ProbeResult(it, null, true) }
        attempt {
            plainGet(
                "https://music.163.com/api/song/enhance/player/url/v1?ids=" + BiliApi.encode(ids) +
                    "&level=" + level.level + "&encodeType=" + encodeType(level), cookie
            )
        }?.let { return ProbeResult(it, null, true) }

        if (results.isNotEmpty()) {
            val first = results.firstOrNull { it.freeTrial } ?: results.first()
            val error = when {
                first.freeTrial -> BiliException(TRIAL, BiliErrorKind.NeteaseVip)
                !NeteaseCookies.hasAuth(cookie) -> BiliException(NEED_LOGIN, BiliErrorKind.NeteaseSession)
                first.fee == 1 || first.fee == 4 || first.fee == 8 -> BiliException(NEED_VIP, BiliErrorKind.NeteaseVip)
                else -> BiliException(UNAVAILABLE)
            }
            return ProbeResult(null, error, true)
        }
        val first = errors.firstOrNull()
        val error = when (first) {
            is BiliException -> first
            is IOException -> BiliException(URL_FAILED)
            else -> if (first != null) BiliException(URL_FAILED) else null
        }
        return ProbeResult(null, error, false)
    }

    private fun encodeType(level: NeteaseQuality.Level): String = if (level.container == "audio/flac") "flac" else "mp3"

    private fun extensionOf(type: String?, level: NeteaseQuality.Level): String = when (type?.lowercase(Locale.ROOT)) {
        "mp3" -> ".mp3"
        "flac" -> ".flac"
        "m4a", "mp4", "aac" -> ".m4a"
        "wav" -> ".wav"
        "ogg", "opus" -> ".ogg"
        else -> if (level.container == "audio/flac") ".flac" else ".mp3"
    }

    private fun readHead(file: File, count: Int): ByteArray = runCatching {
        file.inputStream().use { input ->
            val buffer = ByteArray(count)
            val read = input.read(buffer)
            if (read <= 0) ByteArray(0) else buffer.copyOf(read)
        }
    }.getOrDefault(ByteArray(0))

    private suspend fun downloadToFile(
        url: String,
        destination: File,
        source: NeteaseDownloadSource,
        transfer: DownloadTransfer?,
        onProgress: (Float, String) -> Unit,
        cookie: String
    ) = downloadWithResume(
        url = url,
        destination = destination,
        source = source,
        transfer = transfer,
        onProgress = onProgress,
        openConnection = { uri ->
            val network = BiliApplication.networkSettings.current
            network.openConnection(uri).also { conn ->
                conn.connectTimeout = CONNECT_TIMEOUT
                conn.readTimeout = READ_TIMEOUT
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", UA)
                conn.setRequestProperty("Referer", REFERER)
                if (isNeteaseHost(uri.host)) {
                    if (cookie.isNotBlank()) conn.setRequestProperty("Cookie", cookie)
                }
                conn.applyRealIp(network, uri)
            }
        }
    )

    private fun upgradeToHttps(url: String): String = upgradeMediaUrlToHttps(url)

    private fun isNeteaseHost(host: String?): Boolean {
        val value = host.orEmpty().lowercase(Locale.ROOT)
        return value == "music.163.com" || value.endsWith(".music.163.com")
    }

    private fun HttpURLConnection.applyRealIp(network: NetworkSettings, uri: URI) {
        val ip = network.neteaseHeaderIp(uri) ?: return
        setRequestProperty("X-Real-IP", ip)
        setRequestProperty("X-Forwarded-For", ip)
    }

    internal fun clearNetworkCache() = clearCaches()

    // ------------------------------------------------------------------------------------------
    // HTTP plumbing (HttpURLConnection; research §C.1 headers)
    // ------------------------------------------------------------------------------------------

    private suspend fun fetch(
        method: String,
        url: String,
        body: String?,
        cookie: String,
        referer: String = REFERER,
    ): HttpResponse = withContext(Dispatchers.IO) {
        val uri = URI(url)
        val network = BiliApplication.networkSettings.current
        useNeteaseConnection(network.openConnection(uri)) { connection ->
            connection.requestMethod = method
            connection.connectTimeout = CONNECT_TIMEOUT
            connection.readTimeout = READ_TIMEOUT
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", UA)
            connection.setRequestProperty("Referer", referer)
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            if (cookie.isNotBlank() && isNeteaseHost(uri.host) && uri.scheme == "https") connection.setRequestProperty("Cookie", cookie)
            connection.applyRealIp(network, uri)
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", FORM)
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readApiText() }.orEmpty()
            HttpResponse(status, text, connection.contentType, connection.getHeaderField("Location"))
        }
    }

    /** Retries 460/429/503 and the NetEase “HTTP 200 + empty body” anti-bot response. */
    private suspend fun requestJson(method: String, url: String, body: String? = null, cookie: String = cookieHeader()): HttpResponse {
        var attempt = 0
        while (true) {
            val response = fetch(method, url, body, cookie)
            val emptyBody = response.status in 200..299 && response.body.isBlank()
            val retryable = emptyBody || response.status == 460 || response.status == 429 || response.status == 503 || response.status == 408
            if (!retryable || attempt >= 2) return response
            attempt++
            delay(500L * attempt)
        }
    }

    private fun jsonOf(response: HttpResponse, cookie: String): JSONObject {
        if (response.status == 200 && response.body.isBlank()) {
            throw BiliException(RESTRICTED, BiliErrorKind.RequestRestricted, httpStatus = 200)
        }
        if (response.status !in 200..299) throw httpError(response.status)
        val json = runCatching { JSONObject(response.body) }
            .getOrElse { throw BiliException(BAD_DATA, httpStatus = response.status) }
        val code = json.optInt("code", 200)
        if (code != 200) throw apiError(code, cookie)
        return json
    }

    private fun httpError(status: Int): BiliException = when (status) {
        401 -> BiliException(NEED_LOGIN, BiliErrorKind.NeteaseSession, httpStatus = status)
        403, 429, 460, 503, 301, 302 -> BiliException(RESTRICTED, BiliErrorKind.RequestRestricted, httpStatus = status)
        else -> BiliException("网易云音乐请求失败（HTTP $status），请检查网络后重试。", httpStatus = status)
    }

    private fun apiError(code: Int, cookie: String): BiliException = when {
        code == 301 -> BiliException(NEED_LOGIN, BiliErrorKind.NeteaseSession, apiCode = code)
        code == 401 || code == 403 -> if (NeteaseCookies.hasAuth(cookie)) BiliException(NEED_VIP, BiliErrorKind.NeteaseVip, apiCode = code)
            else BiliException(NEED_LOGIN, BiliErrorKind.NeteaseSession, apiCode = code)
        code == -462 || code == 460 || code == 429 || code == 503 -> BiliException(RESTRICTED, BiliErrorKind.RequestRestricted, apiCode = code)
        else -> BiliException("网易云音乐请求失败（code $code），请稍后重试。", apiCode = code)
    }

    // ------------------------------------------------------------------------------------------
    // API calls
    // ------------------------------------------------------------------------------------------

    private suspend fun weapi(path: String, values: Map<String, String>, cookie: String = cookieHeader()): JSONObject {
        val payload = LinkedHashMap(values)
        payload["csrf_token"] = NeteaseCookies.csrf(cookie)
        val encrypted = WeapiCrypto.encrypt(payload, WeapiCrypto.randomSecret())
        val response = requestJson("POST", "https://music.163.com/weapi/$path", encrypted.body(), cookie)
        return jsonOf(response, cookie)
    }

    private suspend fun eapi(path: String, values: Map<String, Any?>, cookie: String): JSONObject {
        val data = JSONObject()
        for ((key, value) in values) data.put(key, value ?: JSONObject.NULL)
        data.put("header", JSONObject().apply {
            put("os", "pc")
            put("appver", "")
            put("osver", "")
            put("deviceId", "pyncm!")
            put("requestId", "12345678")
        })
        val body = EapiCrypto.body("/api$path", data.toString())
        val response = requestJson("POST", "$EAPI_HOST/eapi$path", body, cookie)
        return jsonOf(response, cookie)
    }

    private suspend fun plainGet(url: String, cookie: String = cookieHeader()): JSONObject {
        val response = requestJson("GET", url, null, cookie)
        return jsonOf(response, cookie)
    }

    private suspend fun plainPost(url: String, body: String, cookie: String = cookieHeader()): JSONObject {
        val response = requestJson("POST", url, body, cookie)
        return jsonOf(response, cookie)
    }

    private suspend fun accountJson(cookie: String): JSONObject {
        val direct = runCatching { weapi("w/nuser/account/get", emptyMap(), cookie) }
        direct.getOrNull()?.let { return it }
        return plainGet("https://music.163.com/api/nuser/account/get", cookie)
    }

    private fun parseUrlResult(json: JSONObject): UrlResult? {
        val obj = firstPayload(json) ?: return null
        val trial = obj.opt("freeTrialInfo")
        val freeTrial = trial != null && trial != JSONObject.NULL
        val rawMd5 = obj.str("md5")
        val md5 = if (rawMd5.length == 32 && rawMd5.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            rawMd5.lowercase(Locale.ROOT)
        } else ""
        return UrlResult(
            url = obj.str("url").takeIf { it.isNotBlank() },
            size = obj.optLong("size", 0L),
            br = obj.optInt("br", 0),
            type = obj.str("type").takeIf { it.isNotBlank() },
            level = obj.str("level").takeIf { it.isNotBlank() },
            expi = obj.optLong("expi", 0L),
            fee = obj.optInt("fee", 0),
            freeTrial = freeTrial,
            code = obj.optInt("code", 200),
            md5 = md5
        )
    }

    private fun firstPayload(json: JSONObject): JSONObject? {
        val data = json.opt("data")
        return when (data) {
            is JSONObject -> data
            is JSONArray -> data.objects().firstOrNull()
            else -> {
                if (json.has("url") || json.has("br")) return json
                val result = json.optJSONObject("result") ?: return null
                when (val inner = result.opt("data")) {
                    is JSONObject -> inner
                    is JSONArray -> inner.objects().firstOrNull()
                    else -> result
                }
            }
        }
    }

    private fun Throwable.asException(): Exception = this as? Exception ?: RuntimeException(this)
}

private data class SongInfo(val name: String, val song: NeteaseSong, val available: Boolean = true)

private fun itemOf(info: SongInfo, index: Int, total: Int, playlistId: String?, fallbackCover: String = "",
                   collectionTitle: String? = null): MediaItem {
    val song = info.song
    return MediaItem(
        id = "ne:${song.songId}",
        title = info.name,
        partTitle = song.artist.ifBlank { "网易云音乐" },
        kind = "netease",
        aid = 0L,
        bvid = "",
        cid = 0L,
        episodeId = 0L,
        index = index + 1,
        cover = song.coverUrl.ifBlank { fallbackCover },
        partCount = total,
        music = true,
        playlistId = playlistId,
        sourceUrl = "https://music.163.com/song?id=${song.songId}",
        netease = song,
        collectionTitle = collectionTitle,
    )
}

private fun parseSong(obj: JSONObject, respectPlayableCap: Boolean = false): SongInfo? {
    val id = obj.optLong("id", 0L).takeIf { it > 0 } ?: return null
    val name = obj.str("name").ifBlank { return null }
    val artists = artistNames(obj.optJSONArray("ar") ?: obj.optJSONArray("artists"))
    val album = obj.optJSONObject("al") ?: obj.optJSONObject("album")
    val albumName = album?.str("name").orEmpty()
    val cover = normalizeCover(album?.str("picUrl").orEmpty())
    val duration = obj.optLong("dt", obj.optLong("duration", 0L))
    val fee = obj.optInt("fee", 0)
    val privilege = obj.optJSONObject("privilege")
    val available = obj.optInt("st", 0) >= 0 && (!respectPlayableCap || (privilege?.optInt("st") ?: 0) >= 0)
    val maxBitrate = (if (respectPlayableCap) playableCap(privilege) else legacyBitrate(privilege))
        ?: availableBitrate(obj)
    val song = NeteaseSong(id, artists.joinToString("、"), albumName, cover, duration, maxBitrate, fee)
    return SongInfo(name, song, available)
}

private fun playableCap(privilege: JSONObject?): Int? {
    if (privilege == null) return null
    return NeteaseQuality.levelForLevel(privilege.str("plLevel"))?.bitrate
        ?: privilege.optInt("pl").takeIf { it > 0 }
        ?: NeteaseQuality.levelForLevel(privilege.str("maxBrLevel"))?.bitrate
        ?: privilege.optInt("maxbr").takeIf { it > 0 }
}

private fun legacyBitrate(privilege: JSONObject?): Int? =
    privilege?.optInt("maxbr")?.takeIf { it > 0 } ?: privilege?.optInt("pl")?.takeIf { it > 0 }

private fun availableBitrate(obj: JSONObject): Int {
    var best = 0
    for (key in listOf("hr", "sq", "h", "m", "l", "hMusic", "mMusic", "lMusic", "sqMusic")) {
        val music = obj.optJSONObject(key) ?: continue
        val br = if (music.has("br")) music.optInt("br", 0) else music.optInt("bitrate", 0)
        if (br > best) best = br
    }
    return best
}

private fun normalizeCover(url: String): String {
    var value = url.trim()
    if (value.isEmpty()) return ""
    if (value.startsWith("http://")) value = "https://" + value.removePrefix("http://")
    if (!value.startsWith("https://")) return value
    if (value.contains("param=")) return value
    return value + (if (value.contains('?')) "&" else "?") + "param=500y500"
}

private fun artistNames(artists: JSONArray?): List<String> {
    if (artists == null) return emptyList()
    return (0 until artists.length()).mapNotNull { index ->
        artists.optJSONObject(index)?.str("name")?.takeIf(String::isNotBlank)
    }
}

private fun JSONObject.str(key: String): String =
    if (isNull(key)) "" else optString(key, "").takeUnless { it == "null" }.orEmpty()

internal data class NeteaseDownloadSource(
    val songId: String,
    val level: String,
    val extension: String,
    val bitrate: Int,
    val size: Long,
    val md5: String
)

internal data class NeteaseDownloadCheckpoint(
    val source: NeteaseDownloadSource,
    val etag: String?,
    val modified: String?,
    val total: Long?
)

private enum class NeteasePartResult { Complete, Continue, Reset }

internal data class ParsedContentRange(val start: Long, val end: Long, val total: Long)

private fun upgradeMediaUrlToHttps(url: String): String =
    if (url.startsWith("http://", ignoreCase = true)) "https://" + url.substring(7) else url

internal fun parseStrongEtag(value: String?): String? {
    val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (trimmed.length < 2 || trimmed.first() != '"' || trimmed.last() != '"') return null
    for (i in 1 until trimmed.lastIndex) {
        val c = trimmed[i]
        if (c != '!' && c !in '#'..'~' && c.code !in 0x80..0xff) return null
    }
    return trimmed
}

internal fun parseLastModified(value: String?): String? {
    val trimmed = value?.trim() ?: return null
    if (trimmed.length !in 20..40 || trimmed.any { it !in ' '..'~' } || !trimmed.endsWith(" GMT")) return null
    return try {
        ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
        trimmed
    } catch (_: DateTimeParseException) {
        null
    }
}

internal fun parseContentRangeHeader(value: String?): ParsedContentRange? {
    val trimmed = value?.trim() ?: return null
    if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
    val spec = trimmed.substring(6).trim()
    val slash = spec.indexOf('/')
    if (slash <= 0 || slash == spec.lastIndex) return null
    val rangePart = spec.substring(0, slash).trim()
    val totalPart = spec.substring(slash + 1).trim()
    val dash = rangePart.indexOf('-')
    if (dash <= 0 || dash == rangePart.lastIndex) return null
    fun decimal(s: String) = s.takeIf { it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    val start = decimal(rangePart.substring(0, dash).trim()) ?: return null
    val end = decimal(rangePart.substring(dash + 1).trim()) ?: return null
    val total = decimal(totalPart) ?: return null
    if (start < 0 || end < start || end >= total) return null
    return ParsedContentRange(start, end, total)
}

private fun loadDownloadCheckpoint(metadata: File): NeteaseDownloadCheckpoint? = runCatching {
    if (!metadata.isFile || metadata.length() > 64 * 1024) return null
    val root = JSONObject(metadata.readText(Charsets.UTF_8))
    val src = root.optJSONObject("source") ?: return null
    NeteaseDownloadCheckpoint(
        source = NeteaseDownloadSource(
            songId = src.str("songId"),
            level = src.str("level"),
            extension = src.str("extension"),
            bitrate = src.optInt("bitrate", 0),
            size = src.optLong("size", 0L),
            md5 = src.str("md5")
        ),
        etag = parseStrongEtag(root.str("etag")),
        modified = parseLastModified(root.str("modified")),
        total = if (root.has("total") && !root.isNull("total")) root.optLong("total", -1L).takeIf { it > 0 } else null
    )
}.getOrNull()

private fun saveDownloadCheckpoint(metadata: File, checkpoint: NeteaseDownloadCheckpoint) {
    val src = JSONObject().apply {
        put("songId", checkpoint.source.songId)
        put("level", checkpoint.source.level)
        put("extension", checkpoint.source.extension)
        put("bitrate", checkpoint.source.bitrate)
        put("size", checkpoint.source.size)
        put("md5", checkpoint.source.md5)
    }
    val root = JSONObject().apply {
        put("source", src)
        if (checkpoint.etag != null) put("etag", checkpoint.etag)
        if (checkpoint.modified != null) put("modified", checkpoint.modified)
        if (checkpoint.total != null) put("total", checkpoint.total)
    }
    val temp = File(metadata.parentFile, metadata.name + ".tmp")
    try {
        temp.writeText(root.toString(), Charsets.UTF_8)
        moveReplacing(temp, metadata)
    } finally {
        temp.delete()
    }
}

private fun moveReplacing(source: File, target: File) {
    try {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

internal suspend fun downloadWithResume(
    url: String,
    destination: File,
    source: NeteaseDownloadSource,
    transfer: DownloadTransfer?,
    onProgress: (Float, String) -> Unit,
    openConnection: (URI) -> HttpURLConnection,
    upgradeToHttps: Boolean = true,
    maxRetries: Int = 2
) = withContext(Dispatchers.IO) {
    val partial = File(destination.parentFile, destination.name + ".part")
    val metadata = File(destination.parentFile, partial.name + ".json")
    var reset = false
    var attempt = 0
    while (true) {
        try {
            while (true) {
                when (downloadPart(url, partial, metadata, source, transfer, onProgress, openConnection, upgradeToHttps)) {
                    NeteasePartResult.Complete -> break
                    NeteasePartResult.Continue -> continue
                    NeteasePartResult.Reset -> {
                        localMediaFile {
                            Files.deleteIfExists(metadata.toPath())
                            Files.deleteIfExists(partial.toPath())
                        }
                        if (reset) {
                            throw BiliException("音频服务器返回了无效的断点位置。", BiliErrorKind.RequestRestricted)
                        }
                        reset = true
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            localMediaFile { moveReplacing(partial, destination) }
            metadata.delete()
            return@withContext
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: BiliException) {
            currentCoroutineContext().ensureActive()
            val retryable = e.httpStatus == 408 || e.httpStatus == 429 || (e.httpStatus != null && e.httpStatus in 500..599)
            if (attempt >= maxRetries || !retryable) throw e
        } catch (e: BiliMediaFileException) {
            currentCoroutineContext().ensureActive()
            throw BiliException("本地文件写入失败，请检查存储空间和目录权限。")
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            if (attempt >= maxRetries) {
                throw BiliException("音频下载失败，请检查网络后重试。", BiliErrorKind.RequestRestricted)
            }
        }
        delay(500L shl attempt)
        attempt++
    }
}

private suspend fun <T> useNeteaseConnection(
    connection: HttpURLConnection,
    consume: suspend (HttpURLConnection) -> T
): T {
    val coroutine = currentCoroutineContext()
    val closed = AtomicBoolean()
    fun disconnect() {
        if (closed.compareAndSet(false, true)) runCatching { connection.disconnect() }
    }
    // A completion handler runs too late when this coroutine is blocked in responseCode or read().
    val monitor = CoroutineScope(coroutine).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() } finally { disconnect() }
    }
    try {
        coroutine.ensureActive()
        val result = consume(connection)
        coroutine.ensureActive()
        return result
    } catch (e: IOException) {
        coroutine.ensureActive()
        throw e
    } finally {
        disconnect()
        monitor.cancel()
    }
}

private suspend fun downloadPart(
    url: String,
    partial: File,
    metadata: File,
    source: NeteaseDownloadSource,
    transfer: DownloadTransfer?,
    onProgress: (Float, String) -> Unit,
    openConnection: (URI) -> HttpURLConnection,
    upgradeToHttps: Boolean
): NeteasePartResult {
    var checkpoint: NeteaseDownloadCheckpoint? = null
    var offset = 0L
    if (partial.isFile && metadata.isFile) {
        val loaded = loadDownloadCheckpoint(metadata)
        if (loaded?.source == source && (source.size <= 0 || loaded.total == null || loaded.total == source.size)) {
            checkpoint = loaded
            offset = partial.length()
            val knownTotal = loaded.total
            if (knownTotal != null) {
                if (offset == knownTotal && offset > 0) return NeteasePartResult.Complete
                if (offset > knownTotal) offset = 0L
            }
            if (loaded.etag == null && loaded.modified == null && source.md5.isBlank()) offset = 0L
        }
    }
    if (offset == 0L) checkpoint = null

    var currentUrl = if (upgradeToHttps) upgradeMediaUrlToHttps(url) else url
    for (hop in 0 until 5) {
        currentCoroutineContext().ensureActive()
        val uri = runCatching { URI(currentUrl) }.getOrNull()
            ?: throw BiliException("音频下载地址无效。", BiliErrorKind.RequestRestricted)
        if (upgradeToHttps) {
            val host = uri.host.orEmpty().lowercase(Locale.ROOT)
            if (!uri.scheme.equals("https", true) || uri.rawUserInfo != null || uri.port !in listOf(-1, 443) ||
                uri.rawAuthority.orEmpty().endsWith(':') ||
                !(host == "music.163.com" || host.endsWith(".music.163.com") || host.endsWith(".music.126.net"))
            ) throw BiliException("音频下载地址不受支持。", BiliErrorKind.RequestRestricted)
        }
        val result = useNeteaseConnection(openConnection(uri)) { conn ->
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (offset > 0) {
                conn.setRequestProperty("Range", "bytes=$offset-")
                val ifRange = checkpoint?.etag ?: checkpoint?.modified
                if (!ifRange.isNullOrBlank()) conn.setRequestProperty("If-Range", ifRange)
            }
            val status = conn.responseCode
            currentCoroutineContext().ensureActive()
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val location = conn.getHeaderField("Location")
                if (location.isNullOrBlank()) {
                    throw BiliException("音频下载失败（HTTP $status），请稍后重试。", BiliErrorKind.RequestRestricted, status)
                }
                val resolved = runCatching { uri.resolve(location) }.getOrNull()
                    ?: throw BiliException("音频下载跳转地址无效。", BiliErrorKind.RequestRestricted)
                val scheme = resolved.scheme?.lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") {
                    throw BiliException("音频下载跳转到不支持的地址。", BiliErrorKind.RequestRestricted)
                }
                currentUrl = if (upgradeToHttps) upgradeMediaUrlToHttps(resolved.toString()) else resolved.toString()
                null
            } else receivePart(conn, status, offset, checkpoint, partial, metadata, source, transfer, onProgress)
        }
        if (result != null) return result
    }
    throw BiliException("音频下载重定向次数过多，请稍后重试。", BiliErrorKind.RequestRestricted)
}

private suspend fun receivePart(
    active: HttpURLConnection,
    status: Int,
    requestedOffset: Long,
    checkpoint: NeteaseDownloadCheckpoint?,
    partial: File,
    metadata: File,
    source: NeteaseDownloadSource,
    transfer: DownloadTransfer?,
    onProgress: (Float, String) -> Unit
): NeteasePartResult {
    val offset = if (status == 200) 0L else requestedOffset
    if (status == 416 && offset > 0) return NeteasePartResult.Reset
    if (status != 200 && status != 206) {
        throw BiliException("音频下载失败（HTTP $status），请稍后重试。", BiliErrorKind.RequestRestricted, status)
    }
    if (status == 200 && active.getHeaderField("Content-Range") != null)
        throw BiliException("音频服务器返回了无效的断点位置。", BiliErrorKind.RequestRestricted)
    val encoding = active.contentEncoding?.trim()
    if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
        throw BiliException("音频下载格式异常，请稍后重试。", BiliErrorKind.RequestRestricted)
    }

    var tag = parseStrongEtag(active.getHeaderField("ETag"))
    var modified = parseLastModified(active.getHeaderField("Last-Modified"))
    var expectedLength = active.contentLengthLong.takeIf { it >= 0 }
    var total = expectedLength
    if (status == 206) {
        val range = parseContentRangeHeader(active.getHeaderField("Content-Range"))
            ?: return NeteasePartResult.Reset
        if (range.start != offset || (expectedLength != null && expectedLength != range.end - range.start + 1)) {
            return NeteasePartResult.Reset
        }
        val prevTotal = checkpoint?.total
        val prevTag = checkpoint?.etag
        val prevModified = checkpoint?.modified
        if ((prevTotal != null && prevTotal != range.total) ||
            (prevTag != null && tag != null && prevTag != tag) ||
            ((prevTag == null || tag == null) && prevModified != null && modified != null && prevModified != modified)
        ) {
            return NeteasePartResult.Reset
        }
        expectedLength = range.end - range.start + 1
        total = range.total
        if (tag == null) tag = prevTag
        if (modified == null) modified = prevModified
    }

    if (source.size > 0) {
        if (total != null && total != source.size) throw BiliException("音频长度与歌曲信息不符，请重新解析。")
        total = source.size
        if (expectedLength == null) expectedLength = total
    }
    if (expectedLength != null && total != null && offset + expectedLength < total &&
        tag == null && modified == null && source.md5.isBlank())
        throw BiliException("音频服务器未提供可验证的续传信息。")
    val updated = NeteaseDownloadCheckpoint(source, tag, modified, total)

    val etaSize = total ?: source.size.takeIf { it > 0 } ?: -1L
    var received = 0L
    var lastEmit = 0L
    transfer?.report(0, (etaSize - offset).takeIf { etaSize > 0 && it >= 0 })
    active.inputStream.use { input ->
        val buffer = ByteArray(64 * 1024)
        fun readNext() = input.read(buffer, 0, transfer?.readSize(buffer.size) ?: buffer.size)
        var count = readNext()
        if (count <= 0 || expectedLength != null && count > expectedLength) throw IOException("音频下载意外中断。")
        currentCoroutineContext().ensureActive()
        MediaFileWriter(partial, offset > 0).use { output ->
            // A rejected Range request can return a different file. Never pair its metadata
            // with the old bytes if opening the replacement stream or truncation fails.
            if (offset == 0L || updated != checkpoint) localMediaFile { saveDownloadCheckpoint(metadata, updated) }
            while (count > 0) {
                currentCoroutineContext().ensureActive()
                if (expectedLength != null && count > expectedLength - received) {
                    localMediaFile { Files.deleteIfExists(metadata.toPath()) }
                    throw IOException("收到的音频长度与服务器声明不符。")
                }
                received += count
                transfer?.pace(count)
                currentCoroutineContext().ensureActive()
                output.write(buffer, count)
                val copied = offset + received
                transfer?.report(count.toLong(), (etaSize - copied).takeIf { etaSize > 0 && it >= 0 })
                val now = System.currentTimeMillis()
                if (now - lastEmit >= 200L && total != null && total > 0 && copied < total) {
                    lastEmit = now
                    val fraction = (copied.toFloat() / total).coerceIn(0f, 1f)
                    onProgress(0.05f + 0.8f * fraction, "正在下载…")
                }
                currentCoroutineContext().ensureActive()
                count = readNext()
            }
        }
    }
    if (expectedLength != null && received != expectedLength) {
        throw IOException("音频下载意外中断。")
    }
    return if (total != null && offset + received < total) NeteasePartResult.Continue else NeteasePartResult.Complete
}
