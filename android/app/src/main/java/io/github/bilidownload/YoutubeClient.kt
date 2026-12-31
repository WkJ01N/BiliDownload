package io.github.bilidownload

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.URI

@Immutable
data class PlaylistPage(
    val id: String,
    val start: Int,
    val music: Boolean = false,
    val collectionTitle: String? = null,
    val bili: BiliCollectionLink? = null,
)
@Immutable
data class YoutubeCatalog(val items: List<MediaItem>, val target: String? = null, val more: PlaylistPage? = null, val variants: List<Variant>? = null, val audio: List<AudioTrack>? = null, val defaults: List<String> = target?.let(::listOf).orEmpty(),
    val collectionTitle: String? = null)

internal object BandcampVerifiedCache {
    private const val TTL_MS = 10L * 60L * 1000L
    private const val MAX_ENTRIES = 16
    private data class Entry(val tralbumJson: String, val expiresAtMs: Long)
    private val lock = Any()
    private val map = LinkedHashMap<String, Entry>(16, 0.75f, true)

    private fun normalize(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching {
            val uri = URI(url.trim())
            val host = uri.host?.lowercase() ?: return@runCatching null
            val path = (uri.path ?: "").trimEnd('/')
            if (path.isEmpty()) null else "$host$path"
        }.getOrNull()
    }

    fun put(url: String?, tralbumJson: String?) {
        val key = normalize(url) ?: return
        val clean = tralbumJson?.trim()?.takeIf { it.startsWith("{") && it.endsWith("}") && it.length <= 2_000_000 } ?: return
        synchronized(lock) {
            map[key] = Entry(clean, SystemClock.elapsedRealtime() + TTL_MS)
            while (map.size > MAX_ENTRIES) {
                val eldest = map.entries.firstOrNull()?.key ?: break
                map.remove(eldest)
            }
        }
    }

    fun get(url: String?): String? {
        val key = normalize(url) ?: return null
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val entry = map[key] ?: return null
            if (entry.expiresAtMs <= now) {
                map.remove(key)
                return null
            }
            return entry.tralbumJson
        }
    }
}

class YoutubeClient(context: Context, val session: Session) {
    private val engine = LocalMediaEngine(context.applicationContext)
    private val contentResolver = context.applicationContext.contentResolver
    val xSession = Session(context,"x-session","BiliDownloadXSession")
    val douyinSession = Session(context, "douyin-session", "BiliDownloadDouyinSession")
    val xiaohongshuSession = Session(context, "xiaohongshu-session", "BiliDownloadXhsSession")
    val instagramSession = Session(context, "instagram-session", "BiliDownloadInstagramSession")
    val pixivSession = Session(context, "pixiv-session", "BiliDownloadPixivSession")
    val osuSession = Session(context, "osu-session", "BiliDownloadOsuSession")
    val niconicoSession = Session(context, "niconico-session", "BiliDownloadNicoNicoSession")
    val facebookSession = Session(context, "facebook-session", "BiliDownloadFacebookSession")
    val tiktokSession = Session(context, "tiktok-session", "BiliDownloadTikTokSession")
    val twitchSession = Session(context, "twitch-session", "BiliDownloadTwitchSession")
    val redditSession = Session(context, "reddit-session", "BiliDownloadRedditSession")
    val bandcampSession = Session(context, "bandcamp-session", "BiliDownloadBandcampSession")

    fun externalSession(platform: BridgePlatform): Session? = when (platform) {
        BridgePlatform.Douyin -> douyinSession
        BridgePlatform.Xiaohongshu -> xiaohongshuSession
        BridgePlatform.Instagram -> instagramSession
        BridgePlatform.Pixiv -> pixivSession
        BridgePlatform.Osu -> osuSession
        BridgePlatform.NicoNico -> niconicoSession
        BridgePlatform.Facebook -> facebookSession
        BridgePlatform.TikTok -> tiktokSession
        BridgePlatform.Twitch -> twitchSession
        BridgePlatform.Reddit -> redditSession
        BridgePlatform.Bandcamp -> bandcampSession
        else -> null
    }
    private data class MetadataKey(val request: String, val generation: Long, val proxy: String)
    private val previews = MetadataCache<MetadataKey, JSONObject>()
    internal fun clearCaches() = previews.clear()

    suspend fun import(uri: Uri, x: Boolean = false) = withContext(Dispatchers.IO) {
        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer); if (n < 0) break
                if (out.size() + n > YoutubeCookies.MAX_BYTES) throw BiliException("会话文件超过 128 KiB，请仅导出对应网站的记录。")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: throw BiliException("无法读取会话文件。")
        (if(x) xSession else session).save(YoutubeCookies.filter(bytes.toString(Charsets.UTF_8), x=x))
    }

    suspend fun importExternal(uri: Uri, platform: BridgePlatform) = withContext(Dispatchers.IO) {
        val target = externalSession(platform) ?: throw BiliException("${platform.label} 暂不支持会话导入。")
        val bytes = contentResolver.openInputStream(uri)?.use { stream ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer); if (n < 0) break
                if (out.size() + n > YoutubeCookies.MAX_BYTES) throw BiliException("会话文件超过 128 KiB，请仅导出对应网站的记录。")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: throw BiliException("无法读取会话文件。")
        target.save(YoutubeCookies.filterExternal(platform, bytes.toString(Charsets.UTF_8)))
    }
    private fun error(code: String): BiliException = when (code) {
        "SessionRequired" -> BiliException("该视频需要 YouTube 账号，请导入会话后重试。", BiliErrorKind.YoutubeSession)
        "VerifyAccount" -> BiliException("YouTube 要求验证账号。请在 YouTube 登录并确认可以播放，再到设置中导入或更新会话。", BiliErrorKind.YoutubeSession)
        "SessionExpired" -> BiliException("YouTube 会话已失效或账号无权访问，请检查账号或替换会话。", BiliErrorKind.YoutubeSession)
        "Membership" -> BiliException("该账号没有此视频所需的频道会员资格。", BiliErrorKind.YoutubeSession)
        "Restricted" -> BiliException("YouTube 暂时限制了请求，请稍后重试。")
        "Protected" -> BiliException("此视频受 DRM 保护，无法直接下载。如需保存，可使用系统录屏等方式录制。")
        "Live" -> BiliException("回放尚未发布，请稍后重新解析。")
        "ReplayProcessing" -> BiliException("直播已结束，YouTube 正在处理回放，请稍后重新解析。")
        "TrackChanged" -> BiliException("所选音轨已不可用，请重新解析并选择音质。", BiliErrorKind.TrackChanged)
        "NoAudio" -> BiliException("当前没有可下载的音轨。")
        "NoFormat" -> BiliException("没有符合画质上限的 H.264 和 AAC 格式。")
        "Engine" -> BiliException("下载组件无法运行，请在设置中检查组件。", BiliErrorKind.YoutubeComponent)
        "Network" -> BiliException("无法连接 YouTube 媒体服务，请检查网络后重试。")
        "Storage" -> BiliException("本地文件写入失败，请检查存储空间和目录权限。")
        "InvalidProxy" -> BiliException("代理地址格式无效，请检查网络与代理设置。")
        else -> BiliException("YouTube 视频或播放列表不可用。")
    }
    private fun proxyFor(request: JSONObject): String {
        val target = when {
            request.optString("platform") == "x" -> "https://x.com"
            BridgePlatform.fromWire(request.optString("platform")) != null -> request.getString("url")
            request.optBoolean("music") -> "https://music.youtube.com"
            else -> "https://www.youtube.com"
        }
        return BiliApplication.networkSettings.current.bridgeProxy(URI(target))
    }

    private suspend fun execute(request: JSONObject, directory: File? = null, progress: (Float) -> Unit = {},
                                transfer: DownloadTransfer? = null,
                                proxy: String? = null): JSONObject = withContext(Dispatchers.IO) {
        val platform = request.optString("platform")
        val external = BridgePlatform.fromWire(platform)
        val cookies = when (platform) {
            "x" -> xSession.get()
            "", "youtube" -> session.get()
            else -> ""
        }
        if (cookies.isNotEmpty()) request.put("cookies", cookies)
        if (external != null && external.supportsLoginSession) {
            val extCookies = externalSession(external)?.get().orEmpty()
            if (extCookies.isNotEmpty()) request.put("platformCookies", extCookies)
        }
        if (platform == "bandcamp") {
            BandcampVerifiedCache.get(request.optString("url"))?.let {
                request.put("verifiedTralbum", it)
            }
        }
        val net = BiliApplication.networkSettings.current
        val resolvedProxy = proxy ?: proxyFor(request)
        request.put("proxy", resolvedProxy)
        if (net.preferIpv4) request.put("preferIpv4", true)
        request.put("connectTimeout", net.connectTimeoutSeconds)
        request.put("retryCount", net.retryCount)
        val op = request.optString("op")
        val hasCookies = request.has("cookies") || request.has("platformCookies")
        val t0 = System.currentTimeMillis()
        AppDiagnosticsLog.info("Bridge", "start op=$op platform=${platform.ifEmpty { "youtube" }} hasCookies=$hasCookies proxyMode=${net.mode}")
        return@withContext try {
            engine.run(request, directory, progress, transfer) { code ->
                AppDiagnosticsLog.warn("Bridge", "error op=$op platform=${platform.ifEmpty { "youtube" }} code=$code ms=${System.currentTimeMillis() - t0}")
                if (external != null) bridgeError(external, code) else if (platform == "x") xBridgeError(code) else error(code)
            }.also {
                AppDiagnosticsLog.info("Bridge", "ok op=$op platform=${platform.ifEmpty { "youtube" }} ms=${System.currentTimeMillis() - t0}")
            }
        } catch (e: Exception) {
            if (e !is BiliException) {
                AppDiagnosticsLog.error("Bridge", "exception op=$op platform=${platform.ifEmpty { "youtube" }}", e)
            }
            throw e
        }
    }
    suspend fun xPost(link: XLink): YoutubeCatalog {
        val info = metadata(JSONObject().put("platform","x").put("op","inspect").put("id",link.id))
        return XContent.catalog(info,link)
    }
    private suspend fun metadata(request: JSONObject): JSONObject {
        val platform = request.optString("platform")
        val external = BridgePlatform.fromWire(platform)
        val generation = when {
            platform == "x" -> xSession.generation
            platform.isEmpty() || platform == "youtube" -> session.generation
            external != null -> externalSession(external)?.generation ?: 0L
            else -> 0L
        }
        val proxy = withContext(Dispatchers.IO) { proxyFor(request) }
        val key = MetadataKey(request.toString(), generation, proxy)
        return previews.load(key) {
            withTimeoutOrNull(40_000) { execute(request, proxy = proxy) }
                ?: throw BiliException("解析超时，请检查网络后重试。")
        }
    }
    private fun item(json: JSONObject, playlist: String? = null, music: Boolean = false): MediaItem {
        val id = json.getString("id"); val title = json.getString("title")
        val url = (if (music) "https://music.youtube.com" else "https://www.youtube.com") + "/watch?v=$id"
        val cover = json.getString("cover")
        val artist = json.optString("artist")
        val album = json.optString("album")
        val trackTitle = json.optString("trackTitle")
        val tags = if (artist.isNotBlank() || album.isNotBlank() || trackTitle.isNotBlank())
            MusicTags(trackTitle.ifBlank { title }, artist, album, cover) else null
        return MediaItem(if(music) "ytm:$id" else "yt:$id", title, title, "video", 0, "", 0, 0, json.getInt("index"), cover, 1, id, playlist, music, sourceUrl = url, sourceTags = tags)
    }
    private suspend fun inspect(id: String, music: Boolean = false, audio: Boolean = music) = metadata(JSONObject().put("op", "inspect").put("id", id).put("music", music).put("mode", if(audio) "audio" else "video"))
    private suspend fun inspect(link: BridgeLink, audio: Boolean) = metadata(link.request("inspect").put("mode", if (audio) "audio" else "video"))
    private fun mediaRequest(item: MediaItem, operation: String): JSONObject =
        if (item.externalPlatform != null) BridgeLink.requestFor(item, operation)
        else JSONObject().put("op", operation).put("id", item.youtubeId).put("music", item.music)

    private suspend fun inspectExternal(item: MediaItem, audio: Boolean): JSONObject =
        metadata(mediaRequest(item, "inspect").put("mode", if (audio) "audio" else "video"))

    suspend fun getSubtitles(item: MediaItem): String? {
        if (item.youtubeId == null) return null
        return withTimeoutOrNull(25_000) {
            VideoSubtitles.toSrt(execute(mediaRequest(item, "subtitles")))
        }
    }
    suspend fun audio(item: MediaItem): List<AudioTrack> = if(item.x != null) {
        val source = item.x
        val v = source.variants.maxByOrNull { it.quality }
        if(source.audio && v != null) listOf(AudioTrack(requireNotNull(v.formatId),"AAC",0,"",0,source.duration,true,v.estimatedBytes,null,MusicTags(item.title,source.handle),container="mp4")) else emptyList()
    } else if (item.externalPlatform != null) AudioMedia.youtube(inspectExternal(item, audio = true))
    else if (item.youtubeId == null) BiliApplication.api.previewAudio(item) else AudioMedia.youtube(inspect(item.youtubeId, item.music, true))
    suspend fun warmUp() = engine.warmUp()

    private fun choices(info: JSONObject, key: String = "variants") = info.optJSONArray(key).objects().map {
        Variant(it.getInt("height"), "${it.getInt("height")}p", it.optLong("bytes").takeIf { bytes -> bytes > 0 }, it.getString("format"))
    }
    suspend fun variants(item: MediaItem): List<Variant> = when {
        item.x != null -> item.x.variants
        item.isExternalDirectMedia || item.isExternalAudioItem || (item.externalAttachment != null && !item.externalAttachment.startsWith("entry-")) -> emptyList()
        item.externalPlatform != null -> choices(inspectExternal(item, audio = false))
        item.youtubeId != null -> choices(inspect(item.youtubeId, item.music, false))
        else -> BiliApplication.api.previewVariants(item)
    }

    internal suspend fun resolve(link: BridgeLink): YoutubeCatalog {
        val audioOnly = link.platform.audioOnly
        val info = inspect(link, audio = audioOnly)
        if (info.optString("kind") == "collection" && info.has("items")) {
            val items = bridgeCollection(info, link)
            if (items.isEmpty()) throw bridgeError(link.platform, "PlatformUnavailable")
            val firstObj = info.optJSONArray("items")?.optJSONObject(0)
            val single = items.singleOrNull()
            val video = if (single != null && !single.isExternalDirectMedia && !single.isExternalAudioItem && firstObj != null)
                choices(firstObj, "variants").takeIf { it.isNotEmpty() } else if (single?.isExternalDirectMedia == true) emptyList() else null
            val audio = if (single != null && single.isExternalAudioItem && firstObj != null)
                AudioMedia.youtube(firstObj, "variants").takeIf { it.isNotEmpty() } else null
            val title = info.optString("title").takeIf { it.isNotBlank() }
            return YoutubeCatalog(
                items = items,
                target = single?.id ?: items.first().id.takeIf { link.platform == BridgePlatform.Osu },
                variants = video,
                audio = audio,
                defaults = if (link.platform == BridgePlatform.Osu) listOf(items.first().id) else items.map { it.id },
                collectionTitle = if (items.size > 1 && link.platform != BridgePlatform.Osu) title else null,
            )
        }
        val item = bridgeItem(info, link)
        val video = choices(info, if (audioOnly) "videoVariants" else "variants").takeIf { it.isNotEmpty() }
        val audio = AudioMedia.youtube(info, if (audioOnly) "variants" else "audioVariants").takeIf { it.isNotEmpty() }
        return YoutubeCatalog(listOf(item), item.id, variants = video, audio = audio)
    }
    suspend fun page(cursor: PlaylistPage): YoutubeCatalog {
        val info = metadata(JSONObject().put("op", "playlist").put("id", cursor.id).put("start", cursor.start).put("music", cursor.music))
        val title = cursor.collectionTitle ?: (info.opt("title") as? String)?.takeIf { it.isNotBlank() }
        return YoutubeCatalog(info.getJSONArray("items").objects().map { item(it, cursor.id, cursor.music).copy(collectionTitle = title) },
            more = info.getInt("next").takeIf { it > cursor.start }?.let { PlaylistPage(cursor.id, it, cursor.music, title) },
            collectionTitle = title)
    }
    suspend fun resolve(link: YoutubeLink, expand: Boolean): YoutubeCatalog {
        if (link.playlist != null && (link.video == null || expand)) {
            var first = page(PlaylistPage(link.playlist, 1, link.music))
            // Empty pages can occur when all entries were removed or private.
            while (first.items.isEmpty() && first.more != null) first = page(first.more!!)
            val target = link.video ?: return first
            val existing = first.items.firstOrNull { it.youtubeId == target }
            if (existing != null) return first.copy(target = existing.id, defaults = listOf(existing.id))

            // A shared playlist link already contains the video ID. Looking up
            // that video directly avoids paging through the entire playlist.
            val clip = resolve(YoutubeLink(target, null, link.music), expand = false)
            return clip.copy(items = first.items + clip.items.map { it.copy(collectionTitle = first.collectionTitle) },
                more = first.more, collectionTitle = first.collectionTitle)
        }
        val info = inspect(requireNotNull(link.video), link.music); val item = item(info, music = link.music)
        val videoChoices = (if (link.music) choices(info, "videoVariants") else choices(info, "variants")).takeIf { it.isNotEmpty() }
        val audioChoices = (if (link.music) AudioMedia.youtube(info, "variants") else AudioMedia.youtube(info, "audioVariants")).takeIf { it.isNotEmpty() }
        return YoutubeCatalog(listOf(item), item.id, variants = videoChoices, audio = audioChoices)
    }
    internal data class ExternalDirectDownload(val file: File, val extension: String, val isUgoira: Boolean)

    internal suspend fun fetchExternalDirect(
        entry: DownloadEntry,
        dir: File,
        transfer: DownloadTransfer? = null,
        progress: (Float) -> Unit,
    ): ExternalDirectDownload = withContext(Dispatchers.IO) {
        require(dir.canonicalFile == engine.taskDirectory(entry.id).canonicalFile)
        val request = mediaRequest(entry.item, "fetch")
        val result = execute(request, dir, progress, transfer)
        val name = result.optString("file").ifBlank { throw BiliException("下载文件不完整，请重试。") }
        val file = File(dir, name).takeIf { it.isFile && it.length() > 0 }
            ?: throw BiliException("下载文件不完整，请重试。")
        val ext = result.optString("extension").ifBlank { entry.item.externalExtension ?: ".jpg" }
        ExternalDirectDownload(file, ext, result.optBoolean("ugoira", false))
    }

    internal suspend fun fetch(entry: DownloadEntry, dir: File, transfer: DownloadTransfer? = null,
                               progress: (Float) -> Unit): Pair<File, File?> = withContext(Dispatchers.IO) {
        require(dir.canonicalFile == engine.taskDirectory(entry.id).canonicalFile)
        val x = entry.item.x
        val request = if(x != null) JSONObject().put("platform","x").put("op","fetch").put("id",x.postId)
            .put("attachment",x.attachment).put("height",if(entry.audioOutput != null) x.variants.maxOfOrNull { it.quality } ?: throw xBridgeError("NoFormat") else entry.quality)
            .put("format",entry.audioOutput?.track?.id ?: entry.formatId) else mediaRequest(entry.item, "fetch")
            .put("height", entry.quality).put("format", entry.audioOutput?.track?.id ?: entry.formatId)
            .put("mode", if(entry.audioOutput != null) "audio" else "video")
            .put("mixed", entry.audioOutput?.track?.mixed ?: false)
        val result = execute(request, dir, progress, transfer)
        fun track(name: String): File = File(dir, name).takeIf { it.isFile && it.length() > 0 }
            ?: throw BiliException("下载文件不完整，请重试。")
        if (x != null) {
            if (result.optString("extension") != x.extension) throw xBridgeError("TrackChanged")
            val file = track("x.track")
            if (file.length() != result.getLong("bytes")) throw BiliException("下载文件不完整，请重试。")
            return@withContext file to null
        }
        val tracks = if (entry.audioOutput != null) track("audio.track") to null
            else track("video.track") to if (result.getBoolean("audio")) track("audio.track") else null
        BiliApplication.store.updateRun(entry) { it.copy(formatId = result.getString("format")) }
        tracks
    }
}
