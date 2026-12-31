package io.github.bilidownload

import androidx.compose.runtime.Immutable

/** One NetEase Cloud Music song (research §C.6), flattened for display and download planning. */
@Immutable
data class NeteaseSong(
    val songId: Long,
    val artist: String = "",
    val album: String = "",
    val coverUrl: String = "",
    val durationMs: Long = 0L,
    val maxBitrate: Int = 0,
    val fee: Int = 0
)

@Immutable
data class MediaItem(val id: String, val title: String, val partTitle: String, val kind: String,
    val aid: Long, val bvid: String, val cid: Long, val episodeId: Long, val index: Int, val cover: String = "", val partCount: Int = 1, val youtubeId: String? = null, val playlistId: String? = null, val music: Boolean = false, val x: XContent? = null, val sourceUrl: String? = null, val netease: NeteaseSong? = null,
    val collectionTitle: String? = null, val sourceTags: MusicTags? = null,
    val externalPlatform: BridgePlatform? = null, val externalSourceUrl: String? = null,
    val externalAttachment: String? = null, val externalMediaKind: String? = null, val externalExtension: String? = null) {
    internal val usesBridge: Boolean get() = youtubeId != null || externalPlatform != null || x != null
    internal val requiresMediaComponent: Boolean get() = usesBridge && x?.document == null
    internal val isExternalImage: Boolean get() = externalPlatform != null && externalMediaKind == "image"
    internal val isExternalUgoira: Boolean get() = externalPlatform != null && externalMediaKind == "ugoira"
    internal val isExternalFile: Boolean get() = externalPlatform != null && externalMediaKind == "file"
    internal val isExternalDirectAttachment: Boolean get() = externalPlatform != null &&
        externalAttachment != null && !externalAttachment.startsWith("entry-")
    internal val isExternalDirectMedia: Boolean get() = isExternalImage || isExternalUgoira || isExternalFile || isExternalDirectAttachment
    internal val isExternalAudioItem: Boolean get() = externalPlatform != null && !isExternalDirectAttachment &&
        (externalMediaKind == "audio" || (externalMediaKind == null && externalPlatform.audioOnly))
    fun canonicalUrl(): String =
        sourceUrl?.takeIf { it.isNotBlank() }
            ?: x?.let { XLink(it.postId).url }
            ?: netease?.let { "https://music.163.com/song?id=" + it.songId }
            ?: youtubeId?.let { (if (music) "https://music.youtube.com" else "https://www.youtube.com") + "/watch?v=" + it }
            ?: if (episodeId > 0) "https://www.bilibili.com/" + (if (kind == "course") "cheese/play/ep" else "bangumi/play/ep") + episodeId
            else "https://www.bilibili.com/video/$bvid?p=$index"
}
@Immutable
data class Variant(
    val quality: Int,
    val label: String,
    val estimatedBytes: Long? = null,
    val formatId: String? = null,
    val burnSource: BurnSizeSource? = null,
) {
    fun estimateBurn(profile: DanmakuBurnProfile): BurnSizeEstimate? = burnSource?.estimate(profile)
}
@Immutable
data class StreamPart(val key: String, val url: String, val backups: List<String>)
@Immutable
data class DownloadPlan(val variant: Variant, val video: List<StreamPart>, val audio: StreamPart?)
@Immutable
data class DownloadEntry(val id: String, val item: MediaItem, val quality: Int,
    val state: String = "Queued", val progress: Float = 0f, val message: String = "等待下载", val uri: String? = null, val failureKind: String? = null, val outputFileName: String? = null, val finalFileName: String? = null, val formatId: String? = null, val audioOutput: AudioOutput? = null, val xDestination: XDestination? = null,
    val collectionDirectory: String? = null, val outputFileNameTemplate: String? = null,
    val runGeneration: Long = 0, @Transient val publicationPending: Boolean = false,
    val createdAtMs: Long = 0L, val completedAtMs: Long = 0L, val fileSizeBytes: Long? = null,
    val danmakuFormatOverride: String? = null,
    val danmakuShowBvidIntroOverride: Boolean? = null,
    val danmakuVideoUri: String? = null,
    val danmakuVideoFileSizeBytes: Long? = null,
    val danmakuIncludeRegularOverride: Boolean? = null,
    val danmakuIncludeAdvancedOverride: Boolean? = null,
    val videoCompression: String? = null)
enum class BiliErrorKind { Unknown, LoginRequired, RequestRestricted, YoutubeSession, YoutubeComponent, YoutubeConnect, AudioComponent, AudioConnect, TrackChanged, XSession, XComponent, GifComponent, NeteaseSession, NeteaseVip, BandcampVerify }
enum class SessionState { Guest, Saved, Authenticated, Expired }
enum class LoginOutcome { Success, Canceled, Failed }
data class LoginResult(val outcome: LoginOutcome, val message: String? = null)
class BiliException(message: String, val kind: BiliErrorKind = BiliErrorKind.Unknown, val httpStatus: Int? = null, val apiCode: Int? = null) : Exception(message)
object AuthRecovery {
    fun loginMessage(result: LoginResult, forTask: Boolean = false): String? = when(result.outcome) {
        LoginOutcome.Success -> if(forTask) "已登录，请点击“继续 / 重试”。" else "已登录，请重新解析。"
        LoginOutcome.Failed -> result.message ?: "登录失败，请重试。"
        LoginOutcome.Canceled -> null
    }
    fun needsLogin(kind: String?, state: SessionState) = kind == BiliErrorKind.LoginRequired.name || kind == BiliErrorKind.RequestRestricted.name && state != SessionState.Authenticated
    fun message(kind: BiliErrorKind, state: SessionState) = when {
        kind == BiliErrorKind.LoginRequired -> "登录信息已失效或此操作需要登录，请登录 B 站后重试。"
        kind == BiliErrorKind.RequestRestricted && state == SessionState.Authenticated -> "B 站暂时限制了当前请求，请稍后重试。重新登录不一定能解除限制。"
        kind == BiliErrorKind.RequestRestricted -> "B 站暂时限制了当前请求。你可以先登录 B 站再重试，登录不保证解除所有请求限制。"
        kind == BiliErrorKind.NeteaseSession -> "该歌曲需要登录网易云音乐账号，请登录后重试。"
        kind == BiliErrorKind.NeteaseVip -> "该歌曲或音质需要网易云音乐 VIP，请登录有会员的账号或选择更低音质。"
        else -> "请求失败，请稍后重试。"
    }
}

object Links {
    private val biliShortHosts = setOf("b23.tv", "bili2233.cn", "bili22.cn", "bili23.cn", "bili33.cn", "acg.tv")
    private val pattern = Regex("https?://(?:[a-zA-Z0-9-]+\\.)*(?:bilibili\\.com|b23\\.tv|bili2233\\.cn|bili22\\.cn|bili23\\.cn|bili33\\.cn|acg\\.tv|youtube\\.com|youtu\\.be|x\\.com|twitter\\.com|fxtwitter\\.com|vxtwitter\\.com|fixupx\\.com|fixvx\\.com|twittervx\\.com|t\\.co|music\\.163\\.com|163cn\\.tv|soundcloud\\.com|douyin\\.com|iesdouyin\\.com|xiaohongshu\\.com|xhslink\\.com|tiktok\\.com|instagram\\.com|instagr\\.am|twitch\\.tv|nicovideo\\.jp|nico\\.ms|reddit\\.com|redd\\.it|vimeo\\.com|facebook\\.com|fb\\.watch|bandcamp\\.com|pixiv\\.net|osu\\.ppy\\.sh|old\\.ppy\\.sh)(?::[0-9]{1,5})?(?=[/?#\\s，。；！？、）】]|$)[^\\s<>\"，。；！？、）】]*", RegexOption.IGNORE_CASE)
    fun isBiliShortHost(host: String?): Boolean = host?.lowercase() in biliShortHosts
    private val videoIds = Regex("(?<![a-zA-Z0-9])(?:BV[a-zA-Z0-9]{10}|av[0-9]+)(?![a-zA-Z0-9])", RegexOption.IGNORE_CASE)
    internal fun urlCandidates(text: String): Sequence<String> =
        pattern.findAll(text).map { it.value.trimEnd('.', ',', ';', ')', ']', '!', '?') }
    internal fun videoIdCandidates(text: String): Sequence<String> =
        videoIds.findAll(text).map {
            val prefix = if (it.value.startsWith("bv", ignoreCase = true)) "BV" else "av"
            "https://www.bilibili.com/video/$prefix${it.value.drop(2)}"
        }
    fun allowed(url: String): Boolean = runCatching {
        val uri = java.net.URI(url); val host = uri.host.orEmpty().lowercase()
        val defaultPort = when (uri.scheme?.lowercase()) {
            "http" -> 80
            "https" -> 443
            else -> return@runCatching false
        }
        uri.userInfo == null && !uri.rawAuthority.orEmpty().endsWith(':') && (uri.port == -1 || uri.port == defaultPort) &&
            (isBiliShortHost(host) || host == "bilibili.com" || host.endsWith(".bilibili.com"))
    }.getOrDefault(false)
    fun extract(text: String): List<String> = supported(text).filter(::allowed)
    // Clipboard detection accepts supported content, never a site homepage or an arbitrary path.
    internal fun clipboardLinks(text: String): List<String> = supported(text).mapNotNull { url ->
        val favorites = biliCollection(url)?.takeIf { it.kind == BiliCollectionLink.Kind.Favorites && it.owner > 0 }
        if (favorites != null) "https://space.bilibili.com/${favorites.owner}/favlist?fid=${favorites.id}"
        else BridgeLink.parse(url)?.requestUrl ?: PortableLinks.canonical(url)
    }.distinct()
    internal fun biliCollection(url: String): BiliCollectionLink? = BiliCollectionLink.parse(url)
    fun supported(text: String): List<String> {
        val links = linkedMapOf<String, String>()
        for (url in urlCandidates(text)) {
            val bridge = BridgeLink.parse(url)
            if (bridge != null) {
                if (bridge.accessToken != null || bridge.url !in links) links[bridge.url] = bridge.requestUrl
            } else if (allowed(url) || YoutubeLink.parse(url) != null || XLink.parse(url) != null || XLink.short(url) || NeteaseLink.isAllowed(url)) {
                links[url] = url
            }
        }
        if (links.isNotEmpty() || text.contains("://")) return links.values.toList()
        return videoIdCandidates(text).distinct().toList()
    }
    fun safeName(name: String) = name.replace(Regex("[\\p{Cntrl}<>:\"/\\\\|?*]"), "_").trim().trimEnd('.').take(100).ifBlank { "video" }
}

@Immutable
data class AccountInfo(val state: SessionState, val username: String? = null) {
    val loggedIn: Boolean get() = state == SessionState.Saved || state == SessionState.Authenticated
    val label: String get() = if(loggedIn) username?.takeIf { it.isNotBlank() } ?: "已登录" else if(state == SessionState.Expired) "登录已过期" else "登录后可下载高画质与大会员视频"
}

fun preferredQuality(variants: List<Variant>, previous: Int?): Int =
    variants.firstOrNull { it.quality == previous }?.quality ?:
    variants.filter { it.quality <= if (it.formatId != null) 1080 else 80 }.maxOfOrNull { it.quality } ?:
    variants.minOfOrNull { it.quality } ?: 80

fun atMost(variants: List<Variant>, limit: Variant, item: MediaItem): Variant? {
    if (item.usesBridge == (limit.formatId != null))
        return variants.filter { it.quality <= limit.quality }.maxByOrNull { it.quality }
    fun height(v: Variant) = if (v.formatId != null) v.quality else when (v.quality) {
        in 0..6 -> 240
        in 7..16 -> 360
        in 17..32 -> 480
        in 33..74 -> 720
        in 75..116 -> 1080
        in 117..126 -> 2160
        else -> 4320
    }
    return variants.filter { height(it) <= height(limit) }.maxByOrNull(::height)
}
