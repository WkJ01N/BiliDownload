package io.github.bilidownload
import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt

enum class DanmakuBurnProfile { None, BvidIntroOnly, RegularOnly, AdvancedOnly, RegularAndAdvanced }

@Immutable
data class BurnSizeEstimate(val nominalBytes: Long, val minBytes: Long, val maxBytes: Long)

@Immutable
data class BurnSizeSource(
    val durationSeconds: Double,
    val width: Int,
    val height: Int,
    val fps: Double,
    val videoBitrateBps: Long,
    val audioBitrateBps: Long,
    val sourceCodec: String,
) {
    fun estimate(profile: DanmakuBurnProfile): BurnSizeEstimate? =
        MediaSize.estimateBurnFromStream(durationSeconds, width, height, fps, videoBitrateBps, audioBitrateBps, sourceCodec, profile)
}

internal data class SelectionSizeEntry(
    val normalBytes: Long? = null,
    val burnEstimate: BurnSizeEstimate? = null,
    val burnProfile: DanmakuBurnProfile = DanmakuBurnProfile.None,
) {
    val isBurn: Boolean get() = burnProfile != DanmakuBurnProfile.None
}

object MediaSize {
    private const val BURN_CONTAINER_OVERHEAD = 1.015
    private const val DEFAULT_PROGRESSIVE_AUDIO_BPS = 128_000L

    internal fun selectedLabel(items: List<MediaItem>, selected: Set<String>, bytes: (MediaItem) -> Long?): String {
        var total = 0L
        var partial = false
        for (item in items) {
            if (item.id !in selected) continue
            val size = bytes(item)
            if (size == null || size <= 0) partial = true
            else if (size > Long.MAX_VALUE - total) return format(null)
            else total += size
        }
        return format(total) + if (partial && total > 0) "（部分大小未知）" else ""
    }

    internal fun burnProfileBadgePrefix(profile: DanmakuBurnProfile): String = when (profile) {
        DanmakuBurnProfile.BvidIntroOnly -> "BV号烧录"
        DanmakuBurnProfile.RegularOnly -> "弹幕烧录"
        DanmakuBurnProfile.AdvancedOnly -> "高级弹幕烧录"
        DanmakuBurnProfile.RegularAndAdvanced -> "全弹幕烧录"
        DanmakuBurnProfile.None -> "烧录"
    }

    internal fun burnProfileSummaryPrefix(profile: DanmakuBurnProfile): String = when (profile) {
        DanmakuBurnProfile.BvidIntroOnly -> "仅烧录 BV 号约 "
        DanmakuBurnProfile.RegularOnly -> "普通弹幕烧录约 "
        DanmakuBurnProfile.AdvancedOnly -> "高级弹幕烧录约 "
        DanmakuBurnProfile.RegularAndAdvanced -> "普通+高级弹幕烧录约 "
        DanmakuBurnProfile.None -> "烧录后约 "
    }

    internal fun formatSelectionSummary(entries: List<SelectionSizeEntry>): String {
        var nominalTotal = 0L
        var minTotal = 0L
        var maxTotal = 0L
        var partial = false
        var anyBurn = false
        var uniformProfile = DanmakuBurnProfile.None
        var mixedProfiles = false
        for (entry in entries) {
            if (entry.isBurn) {
                anyBurn = true
                if (uniformProfile == DanmakuBurnProfile.None) uniformProfile = entry.burnProfile
                else if (uniformProfile != entry.burnProfile) mixedProfiles = true
                val burn = entry.burnEstimate
                if (burn == null || burn.nominalBytes <= 0L) {
                    partial = true
                } else {
                    if (burn.nominalBytes > Long.MAX_VALUE - nominalTotal ||
                        burn.minBytes > Long.MAX_VALUE - minTotal ||
                        burn.maxBytes > Long.MAX_VALUE - maxTotal
                    ) return format(null)
                    nominalTotal += burn.nominalBytes
                    minTotal += burn.minBytes
                    maxTotal += burn.maxBytes
                }
            } else {
                mixedProfiles = true
                val size = entry.normalBytes
                if (size == null || size <= 0L) {
                    partial = true
                } else {
                    if (size > Long.MAX_VALUE - nominalTotal ||
                        size > Long.MAX_VALUE - minTotal ||
                        size > Long.MAX_VALUE - maxTotal
                    ) return format(null)
                    nominalTotal += size
                    minTotal += size
                    maxTotal += size
                }
            }
        }
        if (!anyBurn) {
            return format(nominalTotal) + if (partial && nominalTotal > 0L) "（部分大小未知）" else ""
        }
        if (nominalTotal <= 0L) return "烧录大小未知"
        val range = formatRange(minTotal, maxTotal)
        val prefix = if (mixedProfiles) "烧录后约 " else burnProfileSummaryPrefix(uniformProfile)
        return if (partial) {
            "$prefix${format(nominalTotal)}（$range，部分未知）"
        } else {
            "$prefix${format(nominalTotal)}（$range）"
        }
    }

    internal fun resolveBurnProfile(
        item: MediaItem,
        configuredFormat: BiliDanmakuFormat,
        includeRegularDanmaku: Boolean,
        includeAdvancedDanmaku: Boolean,
    ): DanmakuBurnProfile {
        if (item.cid <= 0L || item.usesBridge || item.netease != null || item.x != null) return DanmakuBurnProfile.None
        if (!includeRegularDanmaku && !includeAdvancedDanmaku) return DanmakuBurnProfile.None
        val resolved = if (configuredFormat == BiliDanmakuFormat.Off) {
            BiliDanmakuFormat.BurnMp4
        } else {
            configuredFormat
        }
        if (resolved != BiliDanmakuFormat.BurnMp4) return DanmakuBurnProfile.None
        return when {
            includeRegularDanmaku && includeAdvancedDanmaku -> DanmakuBurnProfile.RegularAndAdvanced
            includeRegularDanmaku -> DanmakuBurnProfile.RegularOnly
            includeAdvancedDanmaku -> DanmakuBurnProfile.AdvancedOnly
            else -> DanmakuBurnProfile.None
        }
    }

    internal fun willBurnDanmakuMp4(
        item: MediaItem,
        configuredFormat: BiliDanmakuFormat,
        includeRegularDanmaku: Boolean,
        includeAdvancedDanmaku: Boolean,
    ): Boolean = resolveBurnProfile(
        item, configuredFormat, includeRegularDanmaku, includeAdvancedDanmaku,
    ) != DanmakuBurnProfile.None

    internal fun progressive(parts: List<JSONObject>): Long? {
        var total = 0L
        for (part in parts) {
            val size = part.optLong("size")
            if (size <= 0 || size > Long.MAX_VALUE - total) return null
            total += size
        }
        return total.takeIf { it > 0 }
    }

    fun estimate(data: JSONObject, video: JSONObject): Long? {
        val dash = data.getJSONObject("dash")
        val duration = dash.optDouble("duration", data.optDouble("timelength", 0.0) / 1000.0)
        val bandwidth = video.optLong("bandwidth")
        var audioBandwidth = 0L
        if(bandwidth <= 0 || duration <= 0 || !duration.isFinite()) return null
        val audio = dash.optJSONArray("audio").objects()
        if(audio.isNotEmpty()) {
            val aac = audio.filter { it.optString("codecs").startsWith("mp4a") }.maxOfOrNull { it.optLong("bandwidth") } ?: return null
            if(aac <= 0) return null
            audioBandwidth = aac
        }
        return fromBitrates(duration, bandwidth, audioBandwidth)
    }

    fun extractDashBurnSource(data: JSONObject, video: JSONObject): BurnSizeSource? {
        val dash = data.optJSONObject("dash") ?: return null
        val duration = dash.optDouble("duration", data.optDouble("timelength", 0.0) / 1000.0)
        val videoBandwidth = video.optLong("bandwidth")
        if (videoBandwidth <= 0L || duration <= 0.0 || !duration.isFinite()) return null
        var audioBandwidth = 0L
        val audio = dash.optJSONArray("audio").objects()
        if (audio.isNotEmpty()) {
            val aac = audio.filter { it.optString("codecs").startsWith("mp4a") }.maxOfOrNull { it.optLong("bandwidth") } ?: return null
            if (aac <= 0L) return null
            audioBandwidth = aac
        }
        val quality = video.optInt("id")
        var width = video.optInt("width")
        var height = video.optInt("height")
        if (width <= 0 || height <= 0) {
            val fallback = defaultDimensionsForQuality(quality) ?: return null
            width = fallback.first
            height = fallback.second
        }
        val fpsRaw = video.optString("frameRate").ifBlank { video.optString("frame_rate") }
        val fps = parseFrameRate(fpsRaw, quality)
        val codecs = video.optString("codecs")
        val sourceCodec = codecs.ifBlank {
            when (video.optInt("codecid")) {
                12 -> "hevc"
                13 -> "av1"
                else -> "avc"
            }
        }
        return BurnSizeSource(duration, width, height, fps, videoBandwidth, audioBandwidth, sourceCodec)
    }

    internal fun extractProgressiveBurnSource(data: JSONObject, parts: List<JSONObject>, quality: Int): BurnSizeSource? {
        val progressiveBytes = progressive(parts) ?: return null
        var durationMs = data.optLong("timelength")
        if (durationMs <= 0L) {
            var sumMs = 0L
            for (part in parts) {
                val len = part.optLong("length")
                if (len <= 0L || len > Long.MAX_VALUE - sumMs) {
                    sumMs = 0L
                    break
                }
                sumMs += len
            }
            durationMs = sumMs
        }
        if (durationMs <= 0L) return null
        val dims = defaultDimensionsForQuality(quality) ?: return null
        val fps = if (quality == 74 || quality == 116) 60.0 else 30.0
        val durationUs = if (durationMs <= Long.MAX_VALUE / 1000L) durationMs * 1000L else 0L
        val videoBps = AndroidGpuDanmakuBurner.measureSourceVideoBitrateBps(
            fileSizeBytes = progressiveBytes,
            durationUs = durationUs,
            containerVideoBitrateBps = 0,
            containerAudioBitrateBps = 0,
            hasAudio = true,
        )
        return BurnSizeSource(durationMs / 1000.0, dims.first, dims.second, fps, videoBps, DEFAULT_PROGRESSIVE_AUDIO_BPS, "avc")
    }

    fun estimateBurn(
        data: JSONObject,
        video: JSONObject,
        profile: DanmakuBurnProfile = DanmakuBurnProfile.RegularOnly,
    ): BurnSizeEstimate? = extractDashBurnSource(data, video)?.estimate(profile)

    internal fun estimateProgressiveBurn(
        data: JSONObject,
        parts: List<JSONObject>,
        quality: Int,
        profile: DanmakuBurnProfile = DanmakuBurnProfile.RegularOnly,
    ): BurnSizeEstimate? = extractProgressiveBurnSource(data, parts, quality)?.estimate(profile)

    fun estimateBurnFromStream(
        durationSeconds: Double,
        width: Int,
        height: Int,
        fps: Double,
        sourceVideoBitrateBps: Long,
        audioBitrateBps: Long = 0L,
        sourceCodec: String? = null,
        profile: DanmakuBurnProfile = DanmakuBurnProfile.RegularOnly,
    ): BurnSizeEstimate? {
        if (profile == DanmakuBurnProfile.None) return null
        if (!durationSeconds.isFinite() || durationSeconds <= 0.0 || width <= 0 || height <= 0 || audioBitrateBps < 0L) return null
        val targetVideoBps = AndroidGpuDanmakuBurner.computeTargetBitrate(
            width = width,
            height = height,
            fps = fps.roundToInt(),
            sourceVideoBitrateBps = sourceVideoBitrateBps,
            sourceMime = sourceCodec,
            profile = profile,
        )
        val (lowFactor, highFactor) = when (profile) {
            DanmakuBurnProfile.BvidIntroOnly -> 0.90 to 1.08
            DanmakuBurnProfile.AdvancedOnly -> 0.85 to 1.16
            DanmakuBurnProfile.RegularAndAdvanced -> 0.88 to 1.18
            else -> 0.86 to 1.15
        }
        val totalBps = targetVideoBps.toDouble() + audioBitrateBps.toDouble()
        val rawBytes = durationSeconds * totalBps / 8.0 * BURN_CONTAINER_OVERHEAD
        val maxRaw = rawBytes * highFactor
        if (!rawBytes.isFinite() || !maxRaw.isFinite() || rawBytes <= 0.0 || maxRaw >= Long.MAX_VALUE) return null
        val nominal = ceil(rawBytes).toLong()
        val minBytes = ceil(rawBytes * lowFactor).toLong().coerceIn(1L, nominal)
        val maxBytes = max(nominal, ceil(maxRaw).toLong())
        return BurnSizeEstimate(nominalBytes = nominal, minBytes = minBytes, maxBytes = maxBytes)
    }

    internal fun parseFrameRate(raw: String?, quality: Int): Double {
        val fallback = if (quality == 74 || quality == 116) 60.0 else 30.0
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return fallback
        val slash = trimmed.indexOf('/')
        val parsed = if (slash > 0 && slash < trimmed.length - 1) {
            val num = trimmed.substring(0, slash).toDoubleOrNull() ?: return fallback
            val den = trimmed.substring(slash + 1).toDoubleOrNull() ?: return fallback
            if (!num.isFinite() || !den.isFinite() || den <= 0.0) return fallback
            num / den
        } else {
            trimmed.toDoubleOrNull() ?: return fallback
        }
        return if (parsed.isFinite() && parsed > 1.0 && parsed <= 240.0) parsed else fallback
    }

    internal fun defaultDimensionsForQuality(quality: Int): Pair<Int, Int>? = when (quality) {
        6 -> 426 to 240
        16 -> 640 to 360
        32 -> 854 to 480
        64, 74 -> 1280 to 720
        80, 112, 116 -> 1920 to 1080
        120, 125, 126 -> 3840 to 2160
        127 -> 7680 to 4320
        else -> null
    }

    fun fromBitrates(duration: Double, video: Long, audio: Long = 0): Long? {
        if(!duration.isFinite() || duration <= 0 || video <= 0 || audio < 0) return null
        val size = duration * (video.toDouble() + audio) / 8
        return if(size > 0 && size < Long.MAX_VALUE) kotlin.math.ceil(size).toLong() else null
    }

    fun format(bytes: Long?): String = when {
        bytes == null || bytes <= 0 -> "大小未知"
        bytes >= 1073741824L -> String.format(Locale.getDefault(), "%.2f GiB", bytes / 1073741824.0)
        bytes >= 1048576L -> String.format(Locale.getDefault(), "%.1f MiB", bytes / 1048576.0)
        else -> String.format(Locale.getDefault(), "%.0f KiB", (bytes / 1024.0).coerceAtLeast(1.0))
    }

    fun formatRange(minBytes: Long, maxBytes: Long): String {
        if (minBytes <= 0L || maxBytes <= 0L) return "大小未知"
        val lo = minOf(minBytes, maxBytes)
        val hi = maxOf(minBytes, maxBytes)
        val low = format(lo)
        val high = format(hi)
        if (low == high) return low
        for (unit in listOf(" GiB", " MiB", " KiB")) {
            if (low.endsWith(unit) && high.endsWith(unit)) {
                return "${low.removeSuffix(unit)}–$high"
            }
        }
        return "$low–$high"
    }
}
