package io.github.bilidownload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import kotlinx.coroutines.withTimeoutOrNull

class BiliApi(private val session: Session) {
    private data class PreviewKey(val item: String, val generation: Long, val network: NetworkSettings)
    private data class Preview(val video: Result<List<Variant>>, val audio: Result<List<AudioTrack>>)
    private val previews = MetadataCache<PreviewKey, Preview>()
    private val catalogs = MetadataCache<PreviewKey, JSONObject>()
    private val videoDetailSlots = Semaphore(3)

    internal fun clearCaches() {
        catalogs.clear()
        previews.clear()
    }

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
        private val order = intArrayOf(46,47,18,2,53,8,23,32,15,50,10,31,58,3,45,35,27,43,5,49,33,9,42,19,29,28,14,39,12,38,41,13,37,48,7,16,24,55,40,61,26,17,0,1,60,51,30,4,22,25,54,21,56,59,6,63,57,62,11,36,20,34,44,52)
        fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20").replace("*", "%2A")
        fun sign(values: Map<String, String>, img: String, sub: String, time: Long): String {
            val key = img + sub; require(key.length == 64)
            val mixed = order.take(32).map { key[it] }.joinToString("")
            val query = (values + ("wts" to time.toString())).toSortedMap().entries.joinToString("&") { (k,v) ->
                "${encode(k)}=${encode(v.filterNot { it in "!'()*" })}" }
            val hash = MessageDigest.getInstance("MD5").digest((query + mixed).toByteArray()).joinToString("") { "%02x".format(it) }
            return "$query&w_rid=$hash"
        }
        fun label(q: Int) = when (q) {
            6 -> "240p"; 16 -> "360p"; 32 -> "480p"; 64 -> "720p"; 74 -> "720p 60帧"; 80 -> "1080p"
            112 -> "1080p 高码率"; 116 -> "1080p 60帧"; 120 -> "4K"; 125 -> "HDR"; 126 -> "杜比视界"; 127 -> "8K"
            else -> "画质 $q"
        }

        internal fun resolvedUri(url: String): URI {
            if (!Links.allowed(url)) throw BiliException("不支持的跳转地址。")
            val uri = URI(url)
            val host = uri.host.lowercase()
            if (host == "live.bilibili.com" || host.endsWith(".live.bilibili.com")) {
                throw BiliException("B 站直播间暂不支持下载，请使用已发布回放的视频链接。")
            }
            return uri
        }

        internal fun episodeItems(data: JSONObject, kind: String): List<MediaItem> {
            val episodes = (data.optJSONArray("episodes").objects() +
                data.optJSONArray("section").objects().flatMap { it.optJSONArray("episodes").objects() })
                .filter { it.optLong("id") > 0 }.distinctBy { it.optLong("id") }
            if (episodes.isEmpty()) return emptyList()
            val title = data.getString("title")
            val route = if (kind == "course") "cheese/play/ep" else "bangumi/play/ep"
            return episodes.mapIndexed { index, episode ->
                val id = episode.getLong("id")
                val part = "${episode.optString("title")} ${episode.optString("long_title")}".trim()
                MediaItem("$kind:$id", title, part, kind, episode.optLong("aid"), episode.optString("bvid"),
                    episode.optLong("cid"), id, index + 1, episode.optString("cover", data.optString("cover")),
                    partCount = episodes.size, sourceUrl = "https://www.bilibili.com/$route$id", collectionTitle = title)
            }
        }
    }
    private val shortLinks = ShortLinks(request = { url -> withContext(Dispatchers.IO) {
        val generation = session.generation
        val conn = connection(url).apply { connectTimeout = 4_000; readTimeout = 4_000 }
        val monitor = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { conn.disconnect() } }
        try {
            val status = conn.responseCode
            if(status == 401 || status == 412) {
                val kind = if(status == 401) BiliErrorKind.LoginRequired else BiliErrorKind.RequestRestricted
                if(status == 401) session.expire(generation)
                throw BiliException(AuthRecovery.message(kind, session.state), kind, httpStatus = status)
            }
            RedirectResponse(status, conn.getHeaderField("Location"))
        } catch(e: java.net.SocketTimeoutException) { throw BiliException("短链接连接超时，请重试或使用完整链接。") }
        finally { monitor.cancel(); conn.disconnect() }
    } })
    private val signingGate = Mutex()
    @Volatile private var signingKeys: Pair<JSONObject, Long>? = null
    private suspend fun signingKeys(): JSONObject = signingGate.withLock {
        signingKeys?.takeIf { it.second > System.nanoTime() }?.let { return@withLock it.first }
        val keys = api("https://api.bilibili.com/x/web-interface/nav").getJSONObject("wbi_img")
        signingKeys = keys to System.nanoTime() + 3_600_000_000_000L
        keys
    }
    fun connection(url: String, cookieOverride: String? = null, referer: String = "https://www.bilibili.com/"): HttpURLConnection = BiliApplication.networkSettings.current.openConnection(URI(url)).apply {
        connectTimeout = 30_000; readTimeout = 60_000; instanceFollowRedirects = false
        setRequestProperty("User-Agent", UA); setRequestProperty("Referer", referer)
        if (referer.startsWith("https://space.bilibili.com/")) setRequestProperty("Origin", "https://space.bilibili.com")
        val host = URI(url).host.orEmpty().lowercase()
        if (host == "bilibili.com" || host.endsWith(".bilibili.com")) (cookieOverride ?: session.get()).takeIf { it.isNotBlank() }?.let { setRequestProperty("Cookie", it) }
    }
    suspend fun api(url: String, cookieOverride: String? = null, referer: String = "https://www.bilibili.com/"): JSONObject = withContext(Dispatchers.IO) {
        val sessionGeneration = session.generation
        val conn = connection(url, cookieOverride, referer).apply { connectTimeout = 6_000; readTimeout = 6_000 }
        val cancelMonitor = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { conn.disconnect() }
        }
        try {
            if (conn.responseCode != 200) {
                val status = conn.responseCode
                val kind = when(status) { 412 -> BiliErrorKind.RequestRestricted; 401 -> BiliErrorKind.LoginRequired; else -> BiliErrorKind.Unknown }
                if(kind == BiliErrorKind.LoginRequired && cookieOverride == null) session.expire(sessionGeneration)
                throw BiliException(if(kind == BiliErrorKind.Unknown) "B 站请求失败（HTTP $status），请稍后重试。" else AuthRecovery.message(kind, session.state), kind, httpStatus = status)
            }
            val root = try {
                JSONObject(conn.inputStream.use { it.readApiText() })
            } catch (_: JSONException) {
                throw BiliException("B 站接口响应格式发生变化。")
            }
            val code = root.optInt("code")
            if(code == -403) signingKeys = null
            if(cookieOverride == null && sessionGeneration == session.generation && url.startsWith("https://api.bilibili.com/x/web-interface/nav") && root.optJSONObject("data") != null) {
                session.acceptNavigation(sessionGeneration, root.getJSONObject("data").optBoolean("isLogin"), root.getJSONObject("data").optString("uname"))
            }
            if (code != 0 && !(url.contains("/x/web-interface/nav") && code == -101 && root.optJSONObject("data")?.has("wbi_img") == true))
            {
                val kind = when(code) { -101 -> BiliErrorKind.LoginRequired; -412, -352, -509 -> BiliErrorKind.RequestRestricted; else -> BiliErrorKind.Unknown }
                if(kind == BiliErrorKind.LoginRequired && cookieOverride == null) session.expire(sessionGeneration)
                val rawMessage = root.optString("message", code.toString()).trim()
                val friendly = when {
                    kind != BiliErrorKind.Unknown -> AuthRecovery.message(kind, session.state)
                    code == -404 || "啥都木有" in rawMessage -> "无法获取内容：啥都木有（链接不正确或视频已下架）"
                    code == 62002 -> "视频不可见或已下架，请检查链接是否正确。"
                    code == 62004 -> "视频正在审核中，暂时无法获取。"
                    else -> "无法获取内容：${rawMessage.ifEmpty { code.toString() }}"
                }
                throw BiliException(friendly, kind, apiCode = code)
            }
            root.optJSONObject("data") ?: root.optJSONObject("result") ?: throw BiliException("B 站接口响应格式发生变化。")
        } finally { cancelMonitor.cancel(); conn.disconnect() }
    }
    suspend fun resolve(input: String, target: (String?) -> Unit = {}): List<MediaItem> =
        resolve(input, target) { }

    internal suspend fun resolve(input: String, target: (String?) -> Unit, more: (PlaylistPage) -> Unit): List<MediaItem> {
        val links = Links.extract(input); if (links.isEmpty()) throw BiliException("没有找到 B 站链接或 BV 号。")
        val items = mutableListOf<MediaItem>()
        var hasMore = false
        for (original in links) {
            val url = try { shortLinks.expand(original) } catch(e: TimeoutCancellationException) { kotlinx.coroutines.currentCoroutineContext().ensureActive(); throw BiliException("短链接连接超时，请重试或使用完整链接。") }
            val uri = resolvedUri(url)
            val collection = Links.biliCollection(url)
            if (collection != null) {
                var catalog = page(PlaylistPage(collection.key, 1, bili = collection))
                repeat(2) {
                    if (catalog.items.isEmpty()) catalog.more?.let { catalog = page(it) }
                }
                target(null)
                catalog.more?.let {
                    more(it)
                    hasMore = true
                }
                items += catalog.items
                continue
            }
            val start = items.size
            val path = uri.path
            val video = Regex("/video/(BV[a-zA-Z0-9]{10}|av[0-9]+)").find(path)
            if (video != null) {
                val id = video.groupValues[1]
                items += videoItems(id)
            } else if (path.contains("/bangumi/") || path.contains("/cheese/")) {
                val match = Regex("/(ep|ss|md)([0-9]+)").find(path) ?: throw BiliException("请提供分集或系列播放链接。")
                var prefix = match.groupValues[1]; var id = match.groupValues[2]
                val kind = if (path.contains("/cheese/")) "course" else "bangumi"
                if (prefix == "md") { id = api("https://api.bilibili.com/pgc/review/user?media_id=$id").getJSONObject("media").getLong("season_id").toString(); prefix = "ss" }
                val endpoint = if (kind == "course") "pugv/view/web/season" else "pgc/view/web/season"
                val data = api("https://api.bilibili.com/$endpoint?${if(prefix == "ep") "ep_id" else "season_id"}=$id")
                items += episodeItems(data, kind)
            } else throw BiliException("请提供 B 站视频、番剧、课程、收藏夹、合集、系列或 UP 主投稿链接。")
            val rows = items.drop(start)
            if(video != null) {
                val index = Regex("(?:^|&)p=(\\d+)(?:&|$)").find(uri.rawQuery.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 1
                target(rows.firstOrNull { it.index == index }?.id)
            } else {
                val ep = Regex("/ep([0-9]+)").find(path)?.groupValues?.get(1)?.toLongOrNull()
                target(rows.firstOrNull { it.episodeId == ep }?.id)
            }
        }
        return items.distinctBy { it.id }.ifEmpty {
            if (hasMore) emptyList() else throw BiliException("没有找到可下载条目。")
        }
    }

    internal suspend fun page(cursor: PlaylistPage): YoutubeCatalog =
        BiliCollections.page(cursor, { url -> api(url, referer = requireNotNull(cursor.bili).referer) },
            ::signedUrl, ::videoItems)

    private suspend fun videoItems(id: String): List<MediaItem> {
        val data = catalogs.load(PreviewKey(id, session.generation, BiliApplication.networkSettings.current)) {
            videoDetailSlots.withPermit {
                api("https://api.bilibili.com/x/web-interface/view?" + if (id.startsWith("av")) "aid=${id.drop(2)}" else "bvid=$id")
            }
        }
        val pages = data.optJSONArray("pages") ?: throw BiliException("没有找到可下载的分 P。")
        val bvid = data.getString("bvid")
        val title = data.getString("title")
        val collectionTitle = title.takeIf { pages.length() > 1 }
        return (0 until pages.length()).mapNotNull { index ->
            val part = pages.optJSONObject(index) ?: return@mapNotNull null
            val cid = part.optLong("cid").takeIf { it > 0 } ?: return@mapNotNull null
            MediaItem("video:$cid", title, part.optString("part"), "video", data.getLong("aid"), bvid, cid, 0, index + 1,
                data.optString("pic"), pages.length(), sourceUrl = "https://www.bilibili.com/video/$bvid?p=${index + 1}", collectionTitle = collectionTitle)
        }
    }
    private suspend fun info(item: MediaItem, quality: Int): JSONObject {
        val values = mutableMapOf("cid" to item.cid.toString(), "qn" to quality.toString(), "fnval" to "4048", "fnver" to "0", "fourk" to "1")
        val url: String
        if (item.kind == "video") {
            values["bvid"] = item.bvid
            url = signedPlayerUrl("playurl", values)
        } else {
            values["ep_id"] = item.episodeId.toString(); if(item.kind == "bangumi") values["avid"] = item.aid.toString()
            url = "https://api.bilibili.com/${if(item.kind == "course") "pugv/player/web/playurl" else "pgc/player/web/playurl"}?" + values.entries.joinToString("&") { "${it.key}=${encode(it.value)}" }
        }
        val data = api(url)
        if (data.optInt("is_drm") != 0 || data.optInt("drm_tech_type") != 0) throw BiliException("视频源受保护，无法导出为普通文件。")
        if (data.optBoolean("is_preview") || data.optInt("is_preview") != 0) throw BiliException("当前只能获取试看内容，请登录有完整观看权限的账号。")
        return data
    }

    private suspend fun signedPlayerUrl(endpoint: String, values: Map<String, String>): String =
        signedUrl("x/player/wbi/$endpoint", values)

    private suspend fun signedUrl(path: String, values: Map<String, String>): String {
        val wbi = signingKeys()
        fun key(name: String) = URI(wbi.getString(name)).path.substringAfterLast('/').substringBefore('.')
        return "https://api.bilibili.com/$path?" +
            sign(values, key("img_url"), key("sub_url"), System.currentTimeMillis() / 1000)
    }

    suspend fun getSubtitles(item: MediaItem): String? = withTimeoutOrNull(15_000) {
        if (item.cid <= 0 || item.aid <= 0 && item.bvid.isBlank()) return@withTimeoutOrNull null
        val values = mutableMapOf("cid" to item.cid.toString())
        if (item.bvid.isNotBlank()) values["bvid"] = item.bvid else values["aid"] = item.aid.toString()
        if (item.episodeId > 0) values["ep_id"] = item.episodeId.toString()
        val subtitle = api(signedPlayerUrl("v2", values)).optJSONObject("subtitle") ?: return@withTimeoutOrNull null
        val tracks = subtitle.optJSONArray("subtitles") ?: return@withTimeoutOrNull null
        val original = subtitle.optString("lan")
        val candidates = (0 until tracks.length()).mapNotNull(tracks::optJSONObject).sortedBy { track ->
            val language = track.optString("lan")
            VideoSubtitles.languageRank(language, original, track.optInt("ai_type") != 0 || language.startsWith("ai-", true))
        }.mapNotNull { VideoSubtitles.biliCaptionUri(it.optString("subtitle_url")) }.distinct()
        for (candidate in candidates) {
            val srt = readCaption(candidate)
            if (srt != null) return@withTimeoutOrNull srt
        }
        null
    }

    private suspend fun readCaption(url: URI): String? = withContext(Dispatchers.IO) {
        val conn = connection(url.toString()).apply { connectTimeout = 6_000; readTimeout = 6_000 }
        val monitor = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { conn.disconnect() }
        }
        try {
            if (conn.responseCode != 200) return@withContext null
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buf)
                    if (count < 0) break
                    total += count
                    if (total > 4 * 1024 * 1024) return@withContext null
                    out.write(buf, 0, count)
                }
                out.toByteArray()
            }
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            VideoSubtitles.toSrt(json)
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            null
        } catch (_: JSONException) {
            null
        } finally {
            monitor.cancel()
            conn.disconnect()
        }
    }
    private suspend fun preview(item: MediaItem): Preview =
        previews.load(PreviewKey(item.id, session.generation, BiliApplication.networkSettings.current)) {
            val data = info(item, 127)
            Preview(runCatching { data.biliVariants() }, runCatching { AudioMedia.bili(data, item.cid).map { it.first } })
        }

    suspend fun previewAudio(item: MediaItem): List<AudioTrack> = preview(item).audio.getOrThrow()
    suspend fun previewVariants(item: MediaItem): List<Variant> = preview(item).video.getOrThrow()

    suspend fun audioPlan(item: MediaItem, output: AudioOutput): DownloadPlan {
        val (track, parts) = AudioMedia.bili(info(item, 127), item.cid).firstOrNull { it.first.id == output.track.id && it.first.mixed == output.track.mixed }
            ?: throw BiliException("所选音轨已不可用，请重新解析并选择音质。", BiliErrorKind.TrackChanged)
        return DownloadPlan(Variant(0, track.codec), parts, null)
    }
    suspend fun plan(item: MediaItem, quality: Int): DownloadPlan {
        val data = info(item, quality)
        val selected = data.biliVariants(requireSource = true).filter { it.quality <= quality }.maxByOrNull { it.quality } ?: throw BiliException("没有符合画质上限的 H.264 视频。")
        fun part(v: JSONObject, key: String) = StreamPart(key, v.biliBaseUrl(), v.biliBackupUrls())
        val dash = data.optJSONObject("dash")
        val video = data.biliVideos(requireSource = true).firstOrNull { it.optInt("id") == selected.quality }
        if (dash != null && video != null) {
            val audios = dash.optJSONArray("audio").objects()
            val audio = audios.filter {
                it.optString("codecs").startsWith("mp4a") && it.optInt("drm_tech_type") == 0 &&
                    it.hasMediaUrl(it.biliBaseUrl())
            }.maxByOrNull { it.optLong("bandwidth") }
            if ((dash.optJSONArray("audio")?.length() ?: 0) > 0 && audio == null) throw BiliException("没有可用的 AAC 兼容音频。")
            return DownloadPlan(selected, listOf(part(video, "video-${item.cid}-${selected.quality}")), audio?.let { part(it, "audio-${it.optInt("id")}") })
        }
        return DownloadPlan(selected, data.getJSONArray("durl").objects().mapIndexed { i, v -> StreamPart("progressive-${item.cid}-${selected.quality}-$i", v.getString("url"), v.biliBackupUrls()) }, null)
    }
}
fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONObject.biliBaseUrl() = (opt("baseUrl") as? String)?.takeIf { it.isNotBlank() }
    ?: (opt("base_url") as? String).orEmpty()

private fun JSONObject.hasMediaUrl(primary: String): Boolean =
    prioritizeBiliMediaUrls(primary, biliBackupUrls()).isNotEmpty()

private fun JSONObject.biliVideos(requireSource: Boolean) = optJSONObject("dash")?.optJSONArray("video").objects().filter {
    it.optLong("id") in 1..Int.MAX_VALUE.toLong() && it.optInt("drm_tech_type") == 0 &&
        (it.optInt("codecid") == 7 || it.optString("codecs").startsWith("avc")) &&
        (!requireSource || it.hasMediaUrl(it.biliBaseUrl()))
}

internal fun JSONObject.biliVariants(requireSource: Boolean = false): List<Variant> {
    val videos = biliVideos(requireSource)
    if (videos.isNotEmpty()) return videos.map {
        val id = it.optInt("id")
        Variant(id, BiliApi.label(id), MediaSize.estimate(this, it), burnSource = MediaSize.extractDashBurnSource(this, it))
    }.distinctBy { it.quality }.sortedBy { it.quality }
    val quality = optLong("quality")
    val parts = progressiveParts()
    if (quality in 1..Int.MAX_VALUE.toLong() && parts.isNotEmpty() &&
        (!requireSource || parts.all { it.hasMediaUrl(it.getString("url")) }))
        return listOf(Variant(quality.toInt(), BiliApi.label(quality.toInt()), MediaSize.progressive(parts), burnSource = MediaSize.extractProgressiveBurnSource(this, parts, quality.toInt())))
    throw BiliException("没有可下载的兼容视频源，请检查账号权限。")
}

// Progressive entries are consecutive segments. Skipping a malformed row would remove part of the media.
internal fun JSONObject.progressiveParts(): List<JSONObject> {
    val array = optJSONArray("durl") ?: return emptyList()
    val parts = array.objects()
    if (parts.size != array.length() || parts.any { (it.opt("url") as? String).isNullOrBlank() }) return emptyList()
    return parts
}

internal fun InputStream.readApiText(limit: Int = 16 * 1024 * 1024): String {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val read = read(buffer)
        if (read < 0) return output.toString("UTF-8")
        if (read == 0 || read > limit - output.size()) throw BiliException("接口响应过大或不完整。")
        output.write(buffer, 0, read)
    }
}
fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

internal fun JSONObject.biliBackupUrls(): List<String> = buildSet {
    for (key in listOf("backupUrl", "backup_url")) {
        val urls = optJSONArray(key) ?: continue
        for (index in 0 until urls.length()) {
            val value = (urls.opt(index) as? String)?.trim() ?: continue
            if (value.isNotEmpty()) add(value)
        }
    }
}.toList()
