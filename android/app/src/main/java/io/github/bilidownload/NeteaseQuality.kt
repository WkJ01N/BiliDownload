package io.github.bilidownload

import androidx.compose.runtime.Immutable

/**
 * NetEase Cloud Music quality levels (research §C.7 / design §2.1).
 *
 * The [Level.code] mirrors the app-side numeric quality used by `MediaItem`/`DownloadEntry`
 * (`quality`), while [Level.level] is the string understood by the weapi/eapi endpoints.
 */
object NeteaseQuality {
    @Immutable
    data class Level(
        val level: String,
        val label: String,
        val code: Int,
        val bitrate: Int,
        val container: String,
        val codec: String
    )

    val standard = Level("standard", "标准", 128, 128_000, "audio/mpeg", "MP3")
    val higher = Level("higher", "高品", 192, 192_000, "audio/mpeg", "MP3")
    val exhigh = Level("exhigh", "极高", 320, 320_000, "audio/mpeg", "MP3")
    val lossless = Level("lossless", "无损", 999, 999_000, "audio/flac", "FLAC")
    val hires = Level("hires", "Hi-Res", 1900, 1_900_000, "audio/flac", "FLAC")
    val jymaster = Level("jymaster", "母带", 2000, 2_000_000, "audio/flac", "FLAC")

    /** Ordered from lowest to highest quality. */
    val levels: List<Level> = listOf(standard, higher, exhigh, lossless, hires, jymaster)

    fun levelFor(code: Int): Level? = levels.firstOrNull { it.code == code }

    fun levelForLevel(level: String): Level? = when (level.trim().lowercase(java.util.Locale.ROOT)) {
        "standard" -> standard
        "higher" -> higher
        "exhigh" -> exhigh
        "lossless" -> lossless
        "hires" -> hires
        "jymaster", "sky", "jyeffect", "dolby", "vivid" -> jymaster
        else -> null
    }

    fun codeForLevel(level: String): Int? = levelForLevel(level)?.code

    internal fun downloadedLevel(responseLevel: String?, bitrate: Int, extension: String, attempted: Level): Level {
        responseLevel?.let(::levelForLevel)?.let { return it }
        // Older URL APIs can provide only the bitrate and format of the returned track.
        if (bitrate > 0 && extension in setOf(".mp3", ".m4a", ".aac")) {
            return when {
                bitrate >= exhigh.bitrate -> exhigh
                bitrate >= higher.bitrate -> higher
                else -> standard
            }
        }
        return attempted
    }

    fun label(code: Int): String = levelFor(code)?.label ?: "极高"

    fun requestLevel(code: Int): String = (levelFor(code) ?: exhigh).level

    fun encodeType(code: Int): String = if ((levelFor(code) ?: exhigh).container == "audio/flac") "flac" else "mp3"

    /** File extension used for a chosen quality (defaults to MP3 when unknown). */
    fun extension(code: Int): String = when (levelFor(code)?.container) {
        "audio/flac" -> ".flac"
        "audio/wav" -> ".wav"
        else -> ".mp3"
    }

    /** Quality levels the current account can actually request, honouring `privilege.pl`. */
    fun availableLevels(item: MediaItem): List<Level> {
        val max = item.netease?.maxBitrate ?: 0
        if (max <= 0) return levels
        val allowed = levels.filter { it.bitrate <= max }
        return if (allowed.isEmpty()) listOf(standard) else allowed
    }

    /** UI option list (ascending quality). Values double as the chosen quality code. */
    fun variants(item: MediaItem): List<Variant> = availableLevels(item).map { level ->
        Variant(level.code, level.label, estimatedBytes(level, item.netease?.durationMs ?: 0))
    }

    fun variantFor(item: MediaItem, code: Int): Variant? = (levelFor(code) ?: levelFor(defaultCode(item)))?.let { level ->
        Variant(level.code, level.label, estimatedBytes(level, item.netease?.durationMs ?: 0))
    }

    /** Default selection: the best of 标准/高品/极高 that the account can play, else 极高. */
    fun defaultCode(item: MediaItem): Int {
        val max = item.netease?.maxBitrate ?: 0
        if (max <= 0) return exhigh.code
        val allowed = availableLevels(item)
        val capped = allowed.filter { it.code <= exhigh.code }
        return capped.maxOfOrNull { it.code } ?: allowed.maxOf { it.code }
    }

    internal fun selectedCode(item: MediaItem, requested: Int): Int {
        if (requested <= 0) return defaultCode(item)
        val allowed = availableLevels(item)
        return allowed.lastOrNull { it.code <= requested }?.code ?: allowed.first().code
    }

    /** The source quality is capped per song, independently of the MP3 encoder bitrate. */
    internal fun homeOutput(item: MediaItem, requested: Int, mp3Kbps: Int): AudioOutput =
        AudioOutput(trackFor(item, selectedCode(item, requested)), mp3Kbps)

    /** Downgrade chain for a chosen quality: highest first (research §C.7 order). */
    fun downgradeChain(code: Int): List<Level> {
        val cap = if (code > 0) code else defaultCodeForChain
        val chain = levels.filter { it.code <= cap }.sortedByDescending { it.code }
        return chain.ifEmpty { listOf(standard) }
    }

    private val defaultCodeForChain: Int = exhigh.code

    /** Estimated final-file size in bytes for a quality level. */
    fun estimatedBytes(level: Level, durationMs: Long): Long? =
        if (durationMs > 0) durationMs * level.bitrate / 8_000 else null

    fun estimatedBytes(code: Int, durationMs: Long): Long? = levelFor(code)?.let { estimatedBytes(it, durationMs) }

    /**
     * Provisional track used before the actual URL response arrives (contains the extension/mime
     * and tags DownloadEngine needs for pre-flight checks).
     */
    fun trackFor(item: MediaItem, code: Int): AudioTrack {
        val level = levelFor(code) ?: levelFor(defaultCode(item)) ?: exhigh
        val song = item.netease
        val duration = (song?.durationMs ?: 0L) / 1000.0
        val bytes = estimatedBytes(level, song?.durationMs ?: 0)
        return AudioTrack(
            id = "netease-${level.code}",
            codec = level.codec,
            bitrate = level.bitrate / 1000,
            language = "",
            channels = 2,
            duration = duration,
            mixed = false,
            bytes = bytes,
            audioBytes = bytes,
            tags = tagsFor(item),
            container = level.container
        )
    }

    fun tagsFor(item: MediaItem): MusicTags {
        val song = item.netease
        return MusicTags(
            title = item.title,
            artist = song?.artist?.takeIf { it.isNotBlank() } ?: item.partTitle,
            album = song?.album.orEmpty(),
            cover = song?.coverUrl.orEmpty()
        )
    }
}
