package io.github.bilidownload

import android.content.SharedPreferences
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class DanmakuMotion { Scroll, Reverse, Top, Bottom, Advanced, BasPath, BasText }

internal data class AdvancedDanmakuPoint(val x: Float, val y: Float)

internal data class AdvancedDanmakuSpec(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val normalizedCoords: Boolean,
    val startAlpha: Float,
    val endAlpha: Float,
    val durationMs: Int,
    val rotateZDeg: Float = 0f,
    val rotateYDeg: Float = 0f,
    val moveDurationMs: Int = 0,
    val moveDelayMs: Int = 0,
    val hasOutline: Boolean = true,
    val fontFamily: String = "",
    val linearSpeedup: Boolean = false,
    val pathPoints: List<AdvancedDanmakuPoint>? = null,
)

internal data class DanmakuComment(
    val id: Long,
    val timeMs: Int,
    val motion: DanmakuMotion,
    val fontSize: Int,
    val rgbColor: Int,
    val text: String,
    val weight: Int = 0,
    val isHighLike: Boolean = false,
    val isVipGradual: Boolean = false,
    val advanced: AdvancedDanmakuSpec? = null,
    val basPath: BasPathSpec? = null,
    val basText: BasTextSpec? = null,
)

internal data class DanmakuStyleSettings(
    val opacity: Float = 1.0f,
    val fontScale: Float = 0.9f,
    val displayAreaRatio: Float = 0.75f,
    val scrollDurationSec: Float = 8.0f,
    val outlineWidth: Float = 1.5f,
    val bold: Boolean = true,
    val mergeDuplicates: Boolean = true,
    val minWeight: Int = 0,
    val maxOnScreen: Int = 60,
    val fontFamily: String = "",
    val showSourceBvidIntro: Boolean = true,
    val includeAdvancedDanmaku: Boolean = true,
    val includeRegularDanmaku: Boolean = true,
) {
    fun normalized(): DanmakuStyleSettings = copy(
        opacity = if (opacity.isFinite()) opacity.coerceIn(0.25f, 1.0f) else DEFAULT.opacity,
        fontScale = if (fontScale.isFinite()) fontScale.coerceIn(0.6f, 1.6f) else DEFAULT.fontScale,
        displayAreaRatio = if (displayAreaRatio.isFinite()) displayAreaRatio.coerceIn(0.25f, 1.0f) else DEFAULT.displayAreaRatio,
        scrollDurationSec = if (scrollDurationSec.isFinite()) scrollDurationSec.coerceIn(4.0f, 14.0f) else DEFAULT.scrollDurationSec,
        outlineWidth = if (outlineWidth.isFinite()) outlineWidth.coerceIn(0.5f, 3.0f) else DEFAULT.outlineWidth,
        minWeight = minWeight.coerceIn(0, 10),
        maxOnScreen = if (maxOnScreen <= 0) 0 else maxOnScreen.coerceIn(15, 200),
        fontFamily = fontFamily.trim(),
    )

    companion object {
        val DEFAULT = DanmakuStyleSettings()
        private const val KEY_OPACITY = "danmakuStyleOpacity"
        private const val KEY_FONT_SCALE = "danmakuStyleFontScale"
        private const val KEY_AREA = "danmakuStyleArea"
        private const val KEY_DURATION = "danmakuStyleDuration"
        private const val KEY_OUTLINE = "danmakuStyleOutline"
        private const val KEY_BOLD = "danmakuStyleBold"
        private const val KEY_MERGE = "danmakuStyleMergeDuplicates"
        private const val KEY_MIN_WEIGHT = "danmakuStyleMinWeight"
        private const val KEY_MAX_ON_SCREEN = "danmakuStyleMaxOnScreen"
        private const val KEY_SHOW_BVID_INTRO = "danmakuStyleShowBvidIntro"
        private const val KEY_INCLUDE_ADVANCED = "danmakuStyleIncludeAdvanced"

        fun load(prefs: SharedPreferences): DanmakuStyleSettings = DanmakuStyleSettings(
            opacity = prefs.getFloat(KEY_OPACITY, DEFAULT.opacity),
            fontScale = prefs.getFloat(KEY_FONT_SCALE, DEFAULT.fontScale),
            displayAreaRatio = prefs.getFloat(KEY_AREA, DEFAULT.displayAreaRatio),
            scrollDurationSec = prefs.getFloat(KEY_DURATION, DEFAULT.scrollDurationSec),
            outlineWidth = prefs.getFloat(KEY_OUTLINE, DEFAULT.outlineWidth),
            bold = prefs.getBoolean(KEY_BOLD, DEFAULT.bold),
            mergeDuplicates = prefs.getBoolean(KEY_MERGE, DEFAULT.mergeDuplicates),
            minWeight = prefs.getInt(KEY_MIN_WEIGHT, DEFAULT.minWeight),
            maxOnScreen = prefs.getInt(KEY_MAX_ON_SCREEN, DEFAULT.maxOnScreen),
            showSourceBvidIntro = prefs.getBoolean(KEY_SHOW_BVID_INTRO, DEFAULT.showSourceBvidIntro),
            includeAdvancedDanmaku = prefs.getBoolean(KEY_INCLUDE_ADVANCED, DEFAULT.includeAdvancedDanmaku),
        ).normalized()

        fun save(prefs: SharedPreferences, value: DanmakuStyleSettings) {
            val n = value.normalized()
            prefs.edit()
                .putFloat(KEY_OPACITY, n.opacity)
                .putFloat(KEY_FONT_SCALE, n.fontScale)
                .putFloat(KEY_AREA, n.displayAreaRatio)
                .putFloat(KEY_DURATION, n.scrollDurationSec)
                .putFloat(KEY_OUTLINE, n.outlineWidth)
                .putBoolean(KEY_BOLD, n.bold)
                .putBoolean(KEY_MERGE, n.mergeDuplicates)
                .putInt(KEY_MIN_WEIGHT, n.minWeight)
                .putInt(KEY_MAX_ON_SCREEN, n.maxOnScreen)
                .putBoolean(KEY_SHOW_BVID_INTRO, n.showSourceBvidIntro)
                .putBoolean(KEY_INCLUDE_ADVANCED, n.includeAdvancedDanmaku)
                .apply()
        }
    }
}

internal data class BasSampleState(
    val x: Float,
    val y: Float,
    val alpha: Float,
    val scale: Float,
    val rotateZDeg: Float,
    val rotateYDeg: Float,
)

internal data class PlacedDanmaku(
    val startMs: Int,
    val endMs: Int,
    val startX: Float,
    val endX: Float,
    val topY: Float,
    val fontPx: Float,
    val widthPx: Float,
    val rgbColor: Int,
    val opacity: Float,
    val outlinePx: Float,
    val bold: Boolean,
    val isFixed: Boolean,
    val text: String,
    val isHighLike: Boolean = false,
    val isVipGradual: Boolean = false,
    val isAdvanced: Boolean = false,
    val endY: Float? = null,
    val endOpacity: Float = -1f,
    val rotateZDeg: Float = 0f,
    val rotateYDeg: Float = 0f,
    val moveDelayMs: Int = 0,
    val moveDurationMs: Int = -1,
    val linearSpeedup: Boolean = false,
    val hasOutline: Boolean = true,
    val fontFamily: String? = null,
    val pathPoints: List<AdvancedDanmakuPoint>? = null,
    val basPath: BasPathSpec? = null,
    val basText: BasTextSpec? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
) {
    val isBas: Boolean get() = basPath != null || basText != null

    fun sampleBasState(timeMs: Int): BasSampleState {
        val keyframes = basPath?.keyframes ?: basText?.keyframes
        if (keyframes.isNullOrEmpty()) return BasSampleState(startX, topY, opacity, 1f, rotateZDeg, rotateYDeg)
        var chosen = keyframes.last()
        for (i in keyframes.indices) {
            val kf = keyframes[i]
            if (timeMs < kf.startMs) {
                if (i == 0) return BasSampleState(0f, 0f, 0f, 1f, 0f, 0f)
                chosen = keyframes[i - 1]
                break
            }
            if (timeMs <= kf.endMs) {
                chosen = kf
                break
            }
        }
        val span = max(1, chosen.endMs - chosen.startMs)
        val t = ((timeMs - chosen.startMs).toFloat() / span.toFloat()).coerceIn(0f, 1f)
        val w = if (videoWidth > 0) videoWidth.toFloat() else 1280f
        val h = if (videoHeight > 0) videoHeight.toFloat() else 720f
        val xRaw = chosen.fromX + (chosen.toX - chosen.fromX) * t
        val yRaw = chosen.fromY + (chosen.toY - chosen.fromY) * t
        val x = if (chosen.xPercent) xRaw * w else xRaw * (w / 1280f)
        val y = if (chosen.yPercent) yRaw * h else yRaw * (h / 720f)
        val alpha = ((chosen.fromAlpha + (chosen.toAlpha - chosen.fromAlpha) * t) * opacity).coerceIn(0f, 1f)
        val scale = (chosen.fromScale + (chosen.toScale - chosen.fromScale) * t).coerceIn(0.01f, 20f)
        val rotZ = chosen.fromRotateZ + (chosen.toRotateZ - chosen.fromRotateZ) * t
        val rotY = chosen.fromRotateY + (chosen.toRotateY - chosen.fromRotateY) * t
        return BasSampleState(x, y, alpha, scale, rotZ, rotY)
    }
    fun motionProgress(timeMs: Int): Float {
        if (!isAdvanced) {
            if (isFixed || endMs <= startMs) return 0f
            return ((timeMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
        }
        val elapsed = timeMs - startMs
        if (elapsed <= moveDelayMs) return 0f
        val effectiveDur = if (moveDurationMs > 0) moveDurationMs else max(1, endMs - startMs - moveDelayMs)
        val raw = ((elapsed - moveDelayMs).toFloat() / effectiveDur.toFloat()).coerceIn(0f, 1f)
        return if (linearSpeedup) raw * raw else raw
    }

    fun currentPosition(timeMs: Int): Pair<Float, Float> {
        if (!isAdvanced) return currentX(timeMs) to topY
        val t = motionProgress(timeMs)
        val pts = pathPoints
        if (pts != null && pts.size >= 2) return interpolatePath(pts, t)
        val targetY = endY ?: topY
        return (startX + (endX - startX) * t) to (topY + (targetY - topY) * t)
    }

    fun currentX(timeMs: Int): Float {
        if (isAdvanced) return currentPosition(timeMs).first
        if (isFixed || endMs <= startMs) return startX
        val t = ((timeMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
        return startX + (endX - startX) * t
    }

    fun currentOpacity(timeMs: Int): Float {
        if (!isAdvanced || endOpacity < 0f || endMs <= startMs) return opacity
        val life = ((timeMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
        return (opacity + (endOpacity - opacity) * life).coerceIn(0f, 1f)
    }

    companion object {
        private fun interpolatePath(pts: List<AdvancedDanmakuPoint>, t: Float): Pair<Float, Float> {
            if (t <= 0f) return pts.first().x to pts.first().y
            if (t >= 1f) return pts.last().x to pts.last().y
            var totalLen = 0f
            for (i in 1 until pts.size) {
                val dx = pts[i].x - pts[i - 1].x
                val dy = pts[i].y - pts[i - 1].y
                totalLen += sqrt(dx * dx + dy * dy)
            }
            if (totalLen <= 0.001f) return pts.first().x to pts.first().y
            val target = totalLen * t
            var acc = 0f
            for (i in 1 until pts.size) {
                val dx = pts[i].x - pts[i - 1].x
                val dy = pts[i].y - pts[i - 1].y
                val seg = sqrt(dx * dx + dy * dy)
                if (acc + seg >= target && seg > 0.0001f) {
                    val local = ((target - acc) / seg).coerceIn(0f, 1f)
                    return (pts[i - 1].x + dx * local) to (pts[i - 1].y + dy * local)
                }
                acc += seg
            }
            return pts.last().x to pts.last().y
        }
    }
}

internal data class DanmakuViewMeta(
    val state: Int,
    val totalSegments: Int,
    val specialDms: List<String> = emptyList(),
)

/**
 * Zero-dependency wire reader for Bilibili's protobuf danmaku APIs:
 * - DmWebViewReply (/x/v2/dm/web/view): state=1, dmSge=4 (pageSize=1, total=2)
 * - DmSegMobileReply (/x/v2/dm/web/seg.so): elems=1 (DanmakuElem: id=1, progress=2, mode=3, fontsize=4, color=5, content=7, weight=9, attr=13[bit2=highLike], colorful=24[60001=VipGradualColor])
 */
internal object DanmakuProtobuf {
    private const val MAX_COMMENTS_PER_SEGMENT = 50_000

    private class Reader(private val data: ByteArray, private val end: Int = data.size) {
        var pos = 0

        fun hasMore(): Boolean = pos < end

        fun readVarint(): Long? {
            var value = 0L
            var shift = 0
            while (pos < end && shift < 64) {
                val b = data[pos++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return value
                shift += 7
            }
            return null
        }

        fun readBytesRange(): IntRange? {
            val len = readVarint() ?: return null
            if (len < 0L || len > (end - pos).toLong()) return null
            val start = pos
            pos += len.toInt()
            return start until pos
        }

        fun skip(wire: Int): Boolean = when (wire) {
            0 -> readVarint() != null
            1 -> if (end - pos >= 8) { pos += 8; true } else false
            2 -> readBytesRange() != null
            5 -> if (end - pos >= 4) { pos += 4; true } else false
            else -> false
        }
    }

    fun parseViewReply(data: ByteArray): DanmakuViewMeta {
        val reader = Reader(data)
        var state = 0
        var total = 0
        val specialDms = ArrayList<String>()
        while (reader.hasMore()) {
            val tag = reader.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> state = (reader.readVarint() ?: break).toInt()
                field == 4 && wire == 2 -> {
                    val range = reader.readBytesRange() ?: break
                    total = parseSegConfigTotal(data, range.first, range.last + 1)
                }
                field == 6 && wire == 2 -> {
                    val range = reader.readBytesRange() ?: break
                    val len = range.last - range.first + 1
                    if (specialDms.size < 12 && len in 1..2048) {
                        val url = String(data, range.first, len, Charsets.UTF_8).trim()
                        if (url.isNotEmpty()) specialDms += url
                    }
                }
                else -> if (!reader.skip(wire)) break
            }
        }
        return DanmakuViewMeta(state, total.coerceIn(0, 100), specialDms)
    }

    private fun parseSegConfigTotal(data: ByteArray, start: Int, end: Int): Int {
        val reader = Reader(data, end).apply { pos = start }
        var total = 0
        while (reader.hasMore()) {
            val tag = reader.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 2 && wire == 0) {
                total = (reader.readVarint() ?: break).coerceIn(0L, 100L).toInt()
            } else if (!reader.skip(wire)) {
                break
            }
        }
        return total
    }

    fun parseSegReply(data: ByteArray): List<DanmakuComment> {
        val reader = Reader(data)
        val out = ArrayList<DanmakuComment>()
        while (reader.hasMore() && out.size < MAX_COMMENTS_PER_SEGMENT) {
            val tag = reader.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 2) {
                val range = reader.readBytesRange() ?: break
                parseElemInto(data, range.first, range.last + 1, out, MAX_COMMENTS_PER_SEGMENT - out.size)
            } else if (!reader.skip(wire)) {
                break
            }
        }
        return out
    }

    private fun parseElemInto(
        data: ByteArray,
        start: Int,
        end: Int,
        destination: MutableList<DanmakuComment>,
        remainingCapacity: Int,
    ) {
        if (remainingCapacity <= 0) return
        val reader = Reader(data, end).apply { pos = start }
        var id = 0L
        var progressMs = -1
        var mode = 0
        var fontSize = 25
        var rgb = 0xFFFFFF
        var weight = 0
        var isHighLike = false
        var isVipGradual = false
        var content: String? = null

        while (reader.hasMore()) {
            val tag = reader.readVarint() ?: break
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> id = reader.readVarint() ?: return
                field == 2 && wire == 0 -> progressMs = (reader.readVarint() ?: return).coerceIn(-1L, 86_400_000L).toInt()
                field == 3 && wire == 0 -> mode = (reader.readVarint() ?: return).toInt()
                field == 4 && wire == 0 -> fontSize = (reader.readVarint() ?: return).coerceIn(8L, 256L).toInt()
                field == 5 && wire == 0 -> rgb = ((reader.readVarint() ?: return) and 0xFFFFFFL).toInt()
                field == 7 && wire == 2 -> {
                    val range = reader.readBytesRange() ?: return
                    content = String(data, range.first, range.last - range.first + 1, Charsets.UTF_8)
                }
                field == 9 && wire == 0 -> weight = (reader.readVarint() ?: return).coerceIn(0L, 11L).toInt()
                field == 13 && wire == 0 -> isHighLike = ((reader.readVarint() ?: return) and 4L) != 0L
                field == 24 && wire == 0 -> isVipGradual = (reader.readVarint() ?: return) == 60001L
                else -> if (!reader.skip(wire)) return
            }
        }

        if (progressMs < 0 || content.isNullOrBlank()) return
        if (mode == 9) {
            val basItems = BasDanmakuParser.parseScript(id, progressMs, content, min(remainingCapacity, 4096))
            if (basItems.isNotEmpty()) destination += basItems
            return
        }
        if (mode == 7) {
            val adv = parseAdvancedSpec(content) ?: return
            destination += DanmakuComment(
                id = id,
                timeMs = progressMs,
                motion = DanmakuMotion.Advanced,
                fontSize = fontSize.coerceIn(8, 256),
                rgbColor = rgb,
                text = adv.first,
                weight = weight,
                isHighLike = isHighLike,
                isVipGradual = isVipGradual,
                advanced = adv.second,
            )
            return
        }
        val motion = when (mode) {
            1, 2, 3 -> DanmakuMotion.Scroll
            4 -> DanmakuMotion.Bottom
            5 -> DanmakuMotion.Top
            6 -> DanmakuMotion.Reverse
            else -> return
        }
        val clean = cleanText(content)
        if (clean.isEmpty()) return
        destination += DanmakuComment(id, progressMs, motion, fontSize.coerceIn(12, 48), rgb, clean, weight, isHighLike, isVipGradual)
    }

    /**
     * Zero-dependency parser for Bilibili Mode 7 JSON array payloads:
     * [0:startX, 1:startY, 2:"startAlpha-endAlpha", 3:durationSec, 4:text,
     *  5:rotateZ, 6:rotateY, 7:endX, 8:endY, 9:moveDurationMs, 10:moveDelayMs,
     *  11:hasOutline, 12:fontFamily, 13:linearSpeedup, 14:svgPath]
     */
    fun parseAdvancedSpec(rawContent: String): Pair<String, AdvancedDanmakuSpec>? {
        if (rawContent.isBlank() || rawContent.length > 8192) return null
        val trimmed = rawContent.trim()
        if (!trimmed.startsWith('[')) return null
        val items = parseJsonArray(trimmed) ?: return null
        if (items.size < 5) return null

        val startX = parseJsonFloat(items[0]) ?: return null
        val startY = parseJsonFloat(items[1]) ?: return null
        val (startAlpha, endAlpha) = parseAlphaPair(items[2])
        val durationSec = parseJsonFloat(items[3]) ?: return null
        if (!durationSec.isFinite() || durationSec <= 0.02f) return null
        val durationMs = (durationSec * 1000f).roundToInt().coerceIn(100, 60_000)

        val text = cleanAdvancedText(items[4]?.toString().orEmpty())
        if (text.isEmpty()) return null

        val rotateZ = items.getOrNull(5)?.let(::parseJsonFloat)?.let(::normalizeAngle) ?: 0f
        val rotateY = items.getOrNull(6)?.let(::parseJsonFloat)?.let(::normalizeAngle) ?: 0f
        val endX = items.getOrNull(7)?.let(::parseJsonFloat) ?: startX
        val endY = items.getOrNull(8)?.let(::parseJsonFloat) ?: startY
        val moveDelayMs = items.getOrNull(10)?.let(::parseJsonFloat)?.roundToInt()?.coerceIn(0, durationMs) ?: 0
        val defaultMoveDur = max(0, durationMs - moveDelayMs)
        val moveDurationMs = items.getOrNull(9)?.let(::parseJsonFloat)
            ?.takeIf { it > 0f }?.roundToInt()?.coerceIn(1, durationMs) ?: defaultMoveDur
        val hasOutline = if (items.size > 11) parseJsonBool(items[11], true) else true
        val fontFamily = (items.getOrNull(12) as? String)?.let(::cleanFontFamily).orEmpty()
        val linearSpeedup = if (items.size > 13) parseJsonBool(items[13], false) else false
        val pathPoints = (items.getOrNull(14) as? String)?.let(::parseSvgPolyline)

        val normalized = isNormalizedCoord(startX) && isNormalizedCoord(startY) &&
            isNormalizedCoord(endX) && isNormalizedCoord(endY) &&
            (pathPoints == null || pathPoints.all { isNormalizedCoord(it.x) && isNormalizedCoord(it.y) })

        val spec = AdvancedDanmakuSpec(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            normalizedCoords = normalized,
            startAlpha = startAlpha,
            endAlpha = endAlpha,
            durationMs = durationMs,
            rotateZDeg = rotateZ,
            rotateYDeg = rotateY,
            moveDurationMs = moveDurationMs,
            moveDelayMs = moveDelayMs,
            hasOutline = hasOutline,
            fontFamily = fontFamily,
            linearSpeedup = linearSpeedup,
            pathPoints = pathPoints,
        )
        return text to spec
    }

    private fun isNormalizedCoord(v: Float): Boolean = v.isFinite() && abs(v) <= 1.001f

    private fun normalizeAngle(deg: Float): Float = if (deg.isFinite()) deg.coerceIn(-3600f, 3600f) else 0f

    private fun parseJsonFloat(value: Any?): Float? = when (value) {
        is Number -> value.toFloat().takeIf { it.isFinite() }
        is String -> value.trim().takeIf { it.isNotEmpty() }?.toFloatOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun parseJsonBool(value: Any?, default: Boolean): Boolean = when (value) {
        is Boolean -> value
        is Number -> abs(value.toDouble()) > 0.0001
        is String -> when (value.trim().lowercase(Locale.ROOT)) {
            "true", "1", "yes" -> true
            "false", "0", "no" -> false
            else -> default
        }
        else -> default
    }

    private fun parseAlphaPair(value: Any?): Pair<Float, Float> {
        if (value is Number) {
            val c = value.toFloat().let { if (it.isFinite()) it.coerceIn(0f, 1f) else 1f }
            return c to c
        }
        if (value is String) {
            val raw = value.trim()
            val dash = raw.indexOf('-', if (raw.startsWith('-')) 1 else 0)
            if (dash > 0) {
                val a1 = raw.substring(0, dash).trim().toFloatOrNull()
                val a2 = raw.substring(dash + 1).trim().toFloatOrNull()
                if (a1 != null && a2 != null && a1.isFinite() && a2.isFinite()) {
                    return a1.coerceIn(0f, 1f) to a2.coerceIn(0f, 1f)
                }
            }
            val single = raw.toFloatOrNull()
            if (single != null && single.isFinite()) {
                val c = single.coerceIn(0f, 1f)
                return c to c
            }
        }
        return 1f to 1f
    }

    private fun cleanAdvancedText(raw: String): String {
        if (raw.isEmpty()) return ""
        val normalized = raw.replace("\r\n", "\n").replace('\r', '\n').replace("/n", "\n")
        val sb = StringBuilder(min(normalized.length, 2048))
        var i = 0
        var codePoints = 0
        var lines = 1
        while (i < normalized.length && codePoints < 2048) {
            val cp = normalized.codePointAt(i)
            val charCount = Character.charCount(cp)
            when {
                cp == '\n'.code -> {
                    if (lines >= 64) break
                    sb.append('\n')
                    lines++
                }
                cp == 0x2028 || cp == 0x2029 || Character.isISOControl(cp) -> sb.append(' ')
                else -> sb.appendCodePoint(cp)
            }
            i += charCount
            codePoints++
        }
        return sb.toString().trimEnd()
    }

    internal fun cleanFontFamily(raw: String): String {
        if (raw.isBlank()) return ""
        for (part in raw.split(',')) {
            val sb = StringBuilder(min(part.length, 64))
            for (ch in part.trim()) {
                if (sb.length >= 64) break
                if (ch.isISOControl() || ch == '\\' || ch == '{' || ch == '}' || ch == ',' || ch == ';' || ch == '"' || ch == '\'') continue
                sb.append(ch)
            }
            val candidate = sb.toString().trim()
            if (candidate.isNotEmpty()) return candidate
        }
        return ""
    }

    /** Zero-dependency flat JSON array parser tolerant of literal newlines inside strings and trailing commas. */
    private fun parseJsonArray(src: String): List<Any?>? {
        var idx = 0
        val len = src.length
        fun skipWs() { while (idx < len && src[idx].isWhitespace()) idx++ }
        skipWs()
        if (idx >= len || src[idx] != '[') return null
        idx++
        val out = ArrayList<Any?>(16)

        fun skipNested(open: Char, close: Char): Boolean {
            var depth = 0
            var inStr = false
            var esc = false
            while (idx < len) {
                val c = src[idx++]
                if (inStr) {
                    if (esc) esc = false
                    else if (c == '\\') esc = true
                    else if (c == '"') inStr = false
                } else {
                    when (c) {
                        '"' -> inStr = true
                        open -> depth++
                        close -> if (--depth == 0) return true
                    }
                }
            }
            return false
        }

        fun readString(): String? {
            if (idx >= len || src[idx] != '"') return null
            idx++
            val sb = StringBuilder()
            while (idx < len) {
                val c = src[idx++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (idx >= len) return null
                        when (val esc = src[idx++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (idx + 4 > len) return null
                                val code = src.substring(idx, idx + 4).toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                idx += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null
        }

        while (idx < len && out.size < 32) {
            skipWs()
            if (idx >= len) return null
            if (src[idx] == ']') return out
            val value: Any? = when (src[idx]) {
                '"' -> readString() ?: return null
                '[' -> { if (!skipNested('[', ']')) return null; null }
                '{' -> { if (!skipNested('{', '}')) return null; null }
                else -> {
                    val start = idx
                    while (idx < len && src[idx] != ',' && src[idx] != ']' && !src[idx].isWhitespace()) idx++
                    val token = src.substring(start, idx)
                    when {
                        token.equals("true", ignoreCase = true) -> true
                        token.equals("false", ignoreCase = true) -> false
                        token.equals("null", ignoreCase = true) -> null
                        else -> token.toDoubleOrNull() ?: return null
                    }
                }
            }
            out += value
            skipWs()
            if (idx >= len) return null
            when (src[idx]) {
                ',' -> idx++
                ']' -> return out
                else -> return null
            }
        }
        return out
    }

    internal fun parseSvgPolyline(path: String): List<AdvancedDanmakuPoint>? {
        if (path.isBlank()) return null
        val points = ArrayList<AdvancedDanmakuPoint>()
        var idx = 0
        val len = path.length
        var cmd = '\u0000'
        var curX = 0f
        var curY = 0f

        fun skipSep() {
            while (idx < len && (path[idx].isWhitespace() || path[idx] == ',')) idx++
        }

        fun nextFloat(): Float? {
            skipSep()
            val start = idx
            if (idx < len && (path[idx] == '+' || path[idx] == '-')) idx++
            var hasDigit = false
            while (idx < len && path[idx] in '0'..'9') { idx++; hasDigit = true }
            if (idx < len && path[idx] == '.') {
                idx++
                while (idx < len && path[idx] in '0'..'9') { idx++; hasDigit = true }
            }
            if (hasDigit && idx < len && (path[idx] == 'e' || path[idx] == 'E')) {
                val expStart = idx++
                if (idx < len && (path[idx] == '+' || path[idx] == '-')) idx++
                var expDigits = false
                while (idx < len && path[idx] in '0'..'9') { idx++; expDigits = true }
                if (!expDigits) idx = expStart
            }
            if (!hasDigit) { idx = start; return null }
            return path.substring(start, idx).toFloatOrNull()?.takeIf { it.isFinite() }
        }

        while (idx < len && points.size < 64) {
            skipSep()
            if (idx >= len) break
            if (path[idx] in 'A'..'Z' || path[idx] in 'a'..'z') {
                cmd = path[idx++]
            } else if (cmd == '\u0000') {
                break
            }
            when (cmd) {
                'M', 'L' -> {
                    val x = nextFloat() ?: break
                    val y = nextFloat() ?: break
                    curX = x; curY = y
                    points += AdvancedDanmakuPoint(curX, curY)
                    if (cmd == 'M') cmd = 'L'
                }
                'm', 'l' -> {
                    val dx = nextFloat() ?: break
                    val dy = nextFloat() ?: break
                    curX += dx; curY += dy
                    points += AdvancedDanmakuPoint(curX, curY)
                    if (cmd == 'm') cmd = 'l'
                }
                'H' -> {
                    val hx = nextFloat() ?: break
                    curX = hx
                    points += AdvancedDanmakuPoint(curX, curY)
                }
                'h' -> {
                    val hdx = nextFloat() ?: break
                    curX += hdx
                    points += AdvancedDanmakuPoint(curX, curY)
                }
                'V' -> {
                    val vy = nextFloat() ?: break
                    curY = vy
                    points += AdvancedDanmakuPoint(curX, curY)
                }
                'v' -> {
                    val vdy = nextFloat() ?: break
                    curY += vdy
                    points += AdvancedDanmakuPoint(curX, curY)
                }
                'Q', 'q' -> {
                    var qx1 = nextFloat() ?: break
                    var qy1 = nextFloat() ?: break
                    var qx2 = nextFloat() ?: break
                    var qy2 = nextFloat() ?: break
                    if (cmd == 'q') { qx1 += curX; qy1 += curY; qx2 += curX; qy2 += curY }
                    for (s in 1..4) {
                        if (points.size >= 64) break
                        val t = s / 4f
                        val u = 1f - t
                        points += AdvancedDanmakuPoint(
                            u * u * curX + 2f * u * t * qx1 + t * t * qx2,
                            u * u * curY + 2f * u * t * qy1 + t * t * qy2,
                        )
                    }
                    curX = qx2; curY = qy2
                }
                'C', 'c' -> {
                    var cx1 = nextFloat() ?: break
                    var cy1 = nextFloat() ?: break
                    var cx2 = nextFloat() ?: break
                    var cy2 = nextFloat() ?: break
                    var cx3 = nextFloat() ?: break
                    var cy3 = nextFloat() ?: break
                    if (cmd == 'c') { cx1 += curX; cy1 += curY; cx2 += curX; cy2 += curY; cx3 += curX; cy3 += curY }
                    for (s in 1..6) {
                        if (points.size >= 64) break
                        val t = s / 6f
                        val u = 1f - t
                        points += AdvancedDanmakuPoint(
                            u * u * u * curX + 3f * u * u * t * cx1 + 3f * u * t * t * cx2 + t * t * t * cx3,
                            u * u * u * curY + 3f * u * u * t * cy1 + 3f * u * t * t * cy2 + t * t * t * cy3,
                        )
                    }
                    curX = cx3; curY = cy3
                }
                'Z', 'z' -> {
                    if (points.isNotEmpty() && points.size < 64) {
                        curX = points[0].x; curY = points[0].y
                        points += points[0]
                    }
                    cmd = '\u0000'
                }
                else -> break
            }
        }
        return points.takeIf { it.size >= 2 }
    }

    internal fun cleanText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(min(trimmed.length, 256))
        var i = 0
        var codePoints = 0
        while (i < trimmed.length && codePoints < 256) {
            val cp = trimmed.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (cp == 0x2028 || cp == 0x2029 || Character.isISOControl(cp)) {
                sb.append(' ')
            } else {
                sb.appendCodePoint(cp)
            }
            i += charCount
            codePoints++
        }
        return sb.toString().trim()
    }
}

internal object DanmakuLayoutEngine {
    const val HIGH_LIKE_GOLD_RGB = 0xFFD15C
    const val VIP_PINK_START_RGB = 0xFB7299
    const val VIP_PINK_MID_RGB = 0xFF98B9
    const val VIP_PINK_END_RGB = 0xFFB870
    const val HIGH_LIKE_ICON_ADVANCE_FACTOR = 1.16f

    fun highLikeIconAdvancePx(fontPx: Float): Float = fontPx * HIGH_LIKE_ICON_ADVANCE_FACTOR

    const val SAMPLE_PREVIEW_BVID = "BV1xx411c7mD"

    fun withSourceBvidIntro(
        comments: List<DanmakuComment>,
        bvid: String?,
        styleSettings: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    ): List<DanmakuComment> {
        val style = styleSettings.normalized()
        if (!style.showSourceBvidIntro) return comments
        val cleanBvid = bvid?.trim().orEmpty()
        if (cleanBvid.isEmpty()) return comments
        val introText = "原视频：$cleanBvid"
        if (comments.firstOrNull()?.let { it.id == -1L && it.text == introText } == true) return comments
        val intro = DanmakuComment(
            id = -1L,
            timeMs = 0,
            motion = DanmakuMotion.Top,
            fontSize = 25,
            rgbColor = 0xFFFFFF,
            text = introText,
            weight = 10,
        )
        return buildList(comments.size + 1) {
            add(intro)
            addAll(comments)
        }
    }

    private const val FIXED_DURATION_MS = 4200
    private const val DUPLICATE_WINDOW_MS = 4000

    private data class ScrollSlot(val startMs: Int, val widthPx: Float, val reverse: Boolean)

    fun layout(
        rawComments: List<DanmakuComment>,
        videoWidth: Int,
        videoHeight: Int,
        styleSettings: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    ): List<PlacedDanmaku> {
        if (rawComments.isEmpty()) return emptyList()
        val style = styleSettings.normalized()
        val width = max(320, videoWidth)
        val height = max(240, videoHeight)

        val filtered = filterAndDeduplicate(rawComments, style)
        if (filtered.isEmpty()) return emptyList()

        val shortEdge = min(width, height)
        val minBaseFont = max(10f, shortEdge * 0.02f)
        val baseFontPx = (shortEdge * 0.044f * style.fontScale).coerceIn(minBaseFont, 112f)
        val lineHeight = baseFontPx * 1.28f
        val topMargin = max(10f, height * 0.02f)
        val bottomMargin = max(14f, height * 0.03f)
        val outlinePx = (style.outlineWidth * (baseFontPx / 32f)).coerceIn(0.8f, 6.0f)
        val gapPx = max(14f, baseFontPx * 0.65f)
        val scrollDurationMs = (style.scrollDurationSec * 1000f).roundToInt()

        val usableScrollHeight = max(lineHeight, height * style.displayAreaRatio - topMargin)
        val scrollLaneCount = floor(usableScrollHeight / lineHeight).toInt().coerceIn(2, 32)
        val fixedLaneCount = floor((height * 0.45f) / lineHeight).toInt().coerceIn(2, 10)

        val scrollSlots = arrayOfNulls<ScrollSlot>(scrollLaneCount)
        val topUntil = IntArray(fixedLaneCount)
        val bottomUntil = IntArray(fixedLaneCount)
        val activeEnds = if (style.maxOnScreen > 0) PriorityQueue<Int>() else null
        val maxAdvancedPlaced = 4000
        val maxBasPlaced = 25_000
        var advancedPlacedCount = 0
        var basPlacedCount = 0

        val placed = ArrayList<PlacedDanmaku>(min(filtered.size, 8192))

        for (comment in filtered) {
            if (comment.motion == DanmakuMotion.BasPath || comment.motion == DanmakuMotion.BasText) {
                if (!style.includeAdvancedDanmaku || basPlacedCount >= maxBasPlaced) continue
                if (comment.motion == DanmakuMotion.BasPath && comment.basPath != null && comment.basPath.keyframes.isNotEmpty()) {
                    basPlacedCount++
                    val bp = comment.basPath
                    placed += PlacedDanmaku(
                        startMs = bp.keyframes.first().startMs,
                        endMs = bp.keyframes.last().endMs,
                        startX = 0f,
                        endX = 0f,
                        topY = 0f,
                        fontPx = baseFontPx,
                        widthPx = width.toFloat(),
                        rgbColor = bp.fillColorRgb,
                        opacity = style.opacity,
                        outlinePx = 0f,
                        bold = false,
                        isFixed = true,
                        text = "",
                        isAdvanced = true,
                        hasOutline = bp.borderWidth > 0f,
                        basPath = bp,
                        videoWidth = width,
                        videoHeight = height,
                    )
                } else if (comment.motion == DanmakuMotion.BasText && comment.basText != null && comment.basText.keyframes.isNotEmpty()) {
                    basPlacedCount++
                    val bt = comment.basText
                    val fsPx = if (bt.fontSizePercent) {
                        (bt.fontSizeValue * width).coerceIn(8f, 240f)
                    } else {
                        (bt.fontSizeValue * (shortEdge / 568f) * style.fontScale).coerceIn(8f, 240f)
                    }
                    val textW = estimateMultilineWidthPx(comment.text, fsPx)
                    val basOutline = if (bt.textShadow) (style.outlineWidth * (fsPx / 32f)).coerceIn(0.8f, 6.0f) else 0f
                    placed += PlacedDanmaku(
                        startMs = bt.keyframes.first().startMs,
                        endMs = bt.keyframes.last().endMs,
                        startX = 0f,
                        endX = 0f,
                        topY = 0f,
                        fontPx = fsPx,
                        widthPx = textW,
                        rgbColor = comment.rgbColor,
                        opacity = style.opacity,
                        outlinePx = basOutline,
                        bold = bt.bold,
                        isFixed = true,
                        text = comment.text,
                        isAdvanced = true,
                        hasOutline = bt.textShadow,
                        fontFamily = bt.fontFamily.ifBlank { null },
                        basText = bt,
                        videoWidth = width,
                        videoHeight = height,
                    )
                }
                continue
            }

            if (comment.motion == DanmakuMotion.Advanced) {
                val spec = comment.advanced
                if (!style.includeAdvancedDanmaku || spec == null || advancedPlacedCount >= maxAdvancedPlaced) continue
                advancedPlacedCount++
                val (stageW, stageH) = resolveMode7Stage(spec)
                val scaleX = if (spec.normalizedCoords) width.toFloat() else width / stageW
                val scaleY = if (spec.normalizedCoords) height.toFloat() else height / stageH
                var sx = spec.startX * scaleX
                var sy = spec.startY * scaleY
                var ex = spec.endX * scaleX
                var ey = spec.endY * scaleY
                val mappedPath = spec.pathPoints?.takeIf { it.size >= 2 }?.map {
                    AdvancedDanmakuPoint(it.x * scaleX, it.y * scaleY)
                }?.also {
                    sx = it.first().x
                    sy = it.first().y
                    ex = it.last().x
                    ey = it.last().y
                }
                val advFontPx = (comment.fontSize * (shortEdge / 568f) * style.fontScale).coerceIn(8f, 240f)
                val advWidthPx = estimateMultilineWidthPx(comment.text, advFontPx)
                val advStartAlpha = (spec.startAlpha * style.opacity).coerceIn(0f, 1f)
                val advEndAlpha = (spec.endAlpha * style.opacity).coerceIn(0f, 1f)
                val advOutline = if (spec.hasOutline) (style.outlineWidth * (advFontPx / 32f)).coerceIn(0.8f, 6.0f) else 0f
                val advEndMs = comment.timeMs + spec.durationMs.coerceIn(100, 60_000)
                placed += PlacedDanmaku(
                    startMs = comment.timeMs,
                    endMs = advEndMs,
                    startX = sx,
                    endX = ex,
                    topY = sy,
                    fontPx = advFontPx,
                    widthPx = advWidthPx,
                    rgbColor = comment.rgbColor,
                    opacity = advStartAlpha,
                    outlinePx = advOutline,
                    bold = style.bold,
                    isFixed = true,
                    text = comment.text,
                    isHighLike = false,
                    isVipGradual = comment.isVipGradual,
                    isAdvanced = true,
                    endY = ey,
                    endOpacity = advEndAlpha,
                    rotateZDeg = spec.rotateZDeg,
                    rotateYDeg = spec.rotateYDeg,
                    moveDelayMs = spec.moveDelayMs,
                    moveDurationMs = spec.moveDurationMs,
                    linearSpeedup = spec.linearSpeedup,
                    hasOutline = spec.hasOutline,
                    fontFamily = spec.fontFamily.ifBlank { null },
                    pathPoints = mappedPath,
                )
                continue
            }

            if (activeEnds != null) {
                while (activeEnds.isNotEmpty() && activeEnds.peek()!! <= comment.timeMs) {
                    activeEnds.poll()
                }
                if (activeEnds.size >= style.maxOnScreen) continue
            }

            val sizeRatio = (comment.fontSize / 25f).coerceIn(0.72f, 1.44f)
            val fontPx = (baseFontPx * sizeRatio).coerceIn(9f, 128f)
            val textWidthPx = estimateTextWidthPx(comment.text, fontPx) + if (comment.isHighLike) highLikeIconAdvancePx(fontPx) else 0f

            if (comment.motion == DanmakuMotion.Top || comment.motion == DanmakuMotion.Bottom) {
                val isTop = comment.motion == DanmakuMotion.Top
                val lanes = if (isTop) topUntil else bottomUntil
                val lane = lanes.indexOfFirst { it <= comment.timeMs }
                if (lane < 0) continue
                val endMs = comment.timeMs + FIXED_DURATION_MS
                lanes[lane] = endMs
                val topY = if (isTop) {
                    topMargin + lane * lineHeight
                } else {
                    max(topMargin, height - bottomMargin - (lane + 1) * lineHeight)
                }
                val x = (width - textWidthPx) * 0.5f
                placed += PlacedDanmaku(
                    startMs = comment.timeMs,
                    endMs = endMs,
                    startX = x,
                    endX = x,
                    topY = topY,
                    fontPx = fontPx,
                    widthPx = textWidthPx,
                    rgbColor = comment.rgbColor,
                    opacity = style.opacity,
                    outlinePx = outlinePx,
                    bold = style.bold,
                    isFixed = true,
                    text = comment.text,
                    isHighLike = comment.isHighLike,
                    isVipGradual = comment.isVipGradual,
                )
                activeEnds?.add(endMs)
            } else {
                val reverse = comment.motion == DanmakuMotion.Reverse
                val lane = scrollSlots.indexOfFirst { canFollow(it, comment.timeMs, textWidthPx, reverse, width, scrollDurationMs, gapPx) }
                if (lane < 0) continue
                val endMs = comment.timeMs + scrollDurationMs
                scrollSlots[lane] = ScrollSlot(comment.timeMs, textWidthPx, reverse)
                val topY = topMargin + lane * lineHeight
                val startX = if (reverse) -textWidthPx else width.toFloat()
                val endX = if (reverse) width.toFloat() else -textWidthPx
                placed += PlacedDanmaku(
                    startMs = comment.timeMs,
                    endMs = endMs,
                    startX = startX,
                    endX = endX,
                    topY = topY,
                    fontPx = fontPx,
                    widthPx = textWidthPx,
                    rgbColor = comment.rgbColor,
                    opacity = style.opacity,
                    outlinePx = outlinePx,
                    bold = style.bold,
                    isFixed = false,
                    text = comment.text,
                    isHighLike = comment.isHighLike,
                    isVipGradual = comment.isVipGradual,
                )
                activeEnds?.add(endMs)
            }
        }
        return placed
    }

    fun toStyledAss(
        placed: List<PlacedDanmaku>,
        videoWidth: Int,
        videoHeight: Int,
        styleSettings: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    ): String {
        val style = styleSettings.normalized()
        val width = max(320, videoWidth)
        val height = max(240, videoHeight)
        val fontName = style.fontFamily.ifBlank { "Microsoft YaHei UI" }
        val alphaHex = ((1f - style.opacity) * 255f).roundToInt().coerceIn(0, 255)
            .toString(16).padStart(2, '0').uppercase(Locale.ROOT)
        val boldFlag = if (style.bold) -1 else 0
        val outline = String.format(Locale.ROOT, "%.1f", style.outlineWidth)
        val baseFs = (min(width, height) * 0.044f * style.fontScale).coerceIn(16f, 112f).roundToInt()

        val sb = StringBuilder(placed.size * 110 + 512)
        sb.append(
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: $width
            PlayResY: $height
            WrapStyle: 2
            ScaledBorderAndShadow: yes

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Danmaku,$fontName,$baseFs,&H${alphaHex}FFFFFF,&H${alphaHex}FFFFFF,&H${alphaHex}000000,&H80000000,$boldFlag,0,0,0,100,100,0,0,1,$outline,0.8,7,0,0,0,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            """.trimIndent(),
        ).append('\n')

        for (item in placed) {
            if (item.basPath != null) continue
            if (item.basText != null) {
                appendBasTextAssDialogues(sb, item)
                continue
            }
            if (item.isAdvanced) {
                appendAdvancedAssDialogues(sb, item)
                continue
            }
            val start = formatAssTimestamp(item.startMs)
            val end = formatAssTimestamp(item.endMs)
            val effectiveRgb = if (item.isVipGradual) VIP_PINK_START_RGB else item.rgbColor
            val bgr = ((effectiveRgb and 0xFF) shl 16) or (effectiveRgb and 0xFF00) or ((effectiveRgb ushr 16) and 0xFF)
            val color = bgr.toString(16).padStart(6, '0').uppercase(Locale.ROOT)
            val fs = item.fontPx.roundToInt()
            val safe = escapeAssText(item.text)
            val prefix = if (item.isHighLike) {
                "{\\c&H5CD1FF&}${buildAssThumbsUpDrawing(item.fontPx)}{\\c&H$color&} "
            } else {
                ""
            }
            if (item.isFixed) {
                val cx = (width * 0.5f).roundToInt()
                val y = item.topY.roundToInt()
                sb.append("Dialogue: 1,$start,$end,Danmaku,,0,0,0,,{\\an8\\pos($cx,$y)\\fs$fs\\c&H$color&}$prefix$safe\n")
            } else {
                val x1 = item.startX.roundToInt()
                val x2 = item.endX.roundToInt()
                val y = item.topY.roundToInt()
                sb.append("Dialogue: 0,$start,$end,Danmaku,,0,0,0,,{\\an7\\move($x1,$y,$x2,$y)\\fs$fs\\c&H$color&}$prefix$safe\n")
            }
        }
        return sb.toString()
    }

    private fun appendAdvancedAssDialogues(sb: StringBuilder, item: PlacedDanmaku) {
        val effectiveRgb = if (item.isVipGradual) VIP_PINK_START_RGB else item.rgbColor
        val bgr = ((effectiveRgb and 0xFF) shl 16) or (effectiveRgb and 0xFF00) or ((effectiveRgb ushr 16) and 0xFF)
        val color = bgr.toString(16).padStart(6, '0').uppercase(Locale.ROOT)
        val fs = item.fontPx.roundToInt()
        val safe = escapeAssText(item.text).replace("\n", "\\N")
        val extra = StringBuilder()
        if (!item.fontFamily.isNullOrBlank()) extra.append("\\fn").append(item.fontFamily)
        if (!item.hasOutline) extra.append("\\bord0\\shad0")
        if (abs(item.rotateZDeg) > 0.01f) extra.append(String.format(Locale.ROOT, "\\frz%.2f", -item.rotateZDeg))
        if (abs(item.rotateYDeg) > 0.01f) extra.append(String.format(Locale.ROOT, "\\fry%.2f", -item.rotateYDeg))

        fun toAssAlpha(op: Float): Int = ((1f - op.coerceIn(0f, 1f)) * 255f).roundToInt().coerceIn(0, 255)
        fun hex2(v: Int): String = v.toString(16).padStart(2, '0').uppercase(Locale.ROOT)
        fun emitLine(segStartMs: Int, segEndMs: Int, motionTag: String, opStart: Float, opEnd: Float) {
            if (segEndMs <= segStartMs) return
            val a1 = toAssAlpha(opStart)
            val a2 = toAssAlpha(opEnd)
            val alphaTag = if (a1 != a2) {
                "\\alpha&H${hex2(a1)}&\\t(0,${segEndMs - segStartMs},\\alpha&H${hex2(a2)}&)"
            } else {
                "\\alpha&H${hex2(a1)}&"
            }
            sb.append("Dialogue: 2,${formatAssTimestamp(segStartMs)},${formatAssTimestamp(segEndMs)},Danmaku,,0,0,0,,")
                .append("{\\an7$motionTag\\fs$fs\\c&H$color&$extra$alphaTag}$safe\n")
        }

        val pts = item.pathPoints
        if (pts != null && pts.size >= 2) {
            val moveStart = min(item.endMs, item.startMs + max(0, item.moveDelayMs))
            val moveDur = if (item.moveDurationMs > 0) item.moveDurationMs else max(1, item.endMs - moveStart)
            val moveEnd = min(item.endMs, moveStart + moveDur)
            if (moveStart > item.startMs) {
                emitLine(item.startMs, moveStart, "\\pos(${pts.first().x.roundToInt()},${pts.first().y.roundToInt()})",
                    item.currentOpacity(item.startMs), item.currentOpacity(moveStart))
            }
            val segLens = FloatArray(pts.size - 1)
            var totalLen = 0f
            for (i in segLens.indices) {
                val dx = pts[i + 1].x - pts[i].x
                val dy = pts[i + 1].y - pts[i].y
                segLens[i] = sqrt(dx * dx + dy * dy)
                totalLen += segLens[i]
            }
            var curMs = moveStart
            var accLen = 0f
            val spanMs = max(1, moveEnd - moveStart)
            for (i in segLens.indices) {
                accLen += segLens[i]
                val nextMs = if (i == segLens.lastIndex) moveEnd
                    else moveStart + (spanMs * (accLen / max(0.001f, totalLen))).roundToInt()
                emitLine(curMs, nextMs,
                    "\\move(${pts[i].x.roundToInt()},${pts[i].y.roundToInt()},${pts[i + 1].x.roundToInt()},${pts[i + 1].y.roundToInt()})",
                    item.currentOpacity(curMs), item.currentOpacity(nextMs))
                curMs = nextMs
            }
            if (item.endMs > moveEnd) {
                emitLine(moveEnd, item.endMs, "\\pos(${pts.last().x.roundToInt()},${pts.last().y.roundToInt()})",
                    item.currentOpacity(moveEnd), item.currentOpacity(item.endMs))
            }
            return
        }

        val sx = item.startX.roundToInt()
        val sy = item.topY.roundToInt()
        val ex = item.endX.roundToInt()
        val ey = (item.endY ?: item.topY).roundToInt()
        val totalSpan = item.endMs - item.startMs
        val motion = when {
            sx == ex && sy == ey -> "\\pos($sx,$sy)"
            item.moveDelayMs > 0 || (item.moveDurationMs > 0 && item.moveDelayMs + item.moveDurationMs < totalSpan) -> {
                val moveEndRel = min(totalSpan, item.moveDelayMs + if (item.moveDurationMs > 0) item.moveDurationMs else totalSpan)
                "\\move($sx,$sy,$ex,$ey,${item.moveDelayMs},$moveEndRel)"
            }
            else -> "\\move($sx,$sy,$ex,$ey)"
        }
        emitLine(item.startMs, item.endMs, motion, item.opacity, if (item.endOpacity >= 0f) item.endOpacity else item.opacity)
    }

    private fun resolveMode7Stage(spec: AdvancedDanmakuSpec): Pair<Float, Float> {
        var maxX = 0f
        var maxY = 0f
        fun consider(x: Float, y: Float) {
            val ax = abs(x)
            val ay = abs(y)
            if (ax < 2500f && ax > maxX) maxX = ax
            if (ay < 2500f && ay > maxY) maxY = ay
        }
        consider(spec.startX, spec.startY)
        consider(spec.endX, spec.endY)
        spec.pathPoints?.forEach { consider(it.x, it.y) }
        return when {
            maxX <= 682f && maxY <= 440f -> 672f to 438f
            maxX <= 1380f && maxY <= 860f -> 1280f to 720f
            else -> 1920f to 1080f
        }
    }

    private fun appendBasTextAssDialogues(sb: StringBuilder, item: PlacedDanmaku) {
        val bt = item.basText ?: return
        val bgr = ((item.rgbColor and 0xFF) shl 16) or (item.rgbColor and 0xFF00) or ((item.rgbColor ushr 16) and 0xFF)
        val color = bgr.toString(16).padStart(6, '0').uppercase(Locale.ROOT)
        val fs = item.fontPx.roundToInt()
        val safe = escapeAssText(item.text).replace("\n", "\\N")
        val extra = StringBuilder()
        if (!item.fontFamily.isNullOrBlank()) extra.append("\\fn").append(item.fontFamily)
        if (!item.hasOutline) extra.append("\\bord0\\shad0")
        val w = if (item.videoWidth > 0) item.videoWidth.toFloat() else 1280f
        val h = if (item.videoHeight > 0) item.videoHeight.toFloat() else 720f
        fun hex2(v: Int): String = v.toString(16).padStart(2, '0').uppercase(Locale.ROOT)
        for (kf in bt.keyframes) {
            if (kf.endMs <= kf.startMs) continue
            val x1 = (if (kf.xPercent) kf.fromX * w else kf.fromX * (w / 1280f)).roundToInt()
            val y1 = (if (kf.yPercent) kf.fromY * h else kf.fromY * (h / 720f)).roundToInt()
            val x2 = (if (kf.xPercent) kf.toX * w else kf.toX * (w / 1280f)).roundToInt()
            val y2 = (if (kf.yPercent) kf.toY * h else kf.toY * (h / 720f)).roundToInt()
            val a1 = ((1f - (kf.fromAlpha * item.opacity).coerceIn(0f, 1f)) * 255f).roundToInt().coerceIn(0, 255)
            val a2 = ((1f - (kf.toAlpha * item.opacity).coerceIn(0f, 1f)) * 255f).roundToInt().coerceIn(0, 255)
            val motion = if (x1 == x2 && y1 == y2) "\\pos($x1,$y1)" else "\\move($x1,$y1,$x2,$y2)"
            val alphaTag = if (a1 != a2) "\\alpha&H${hex2(a1)}&\\t(0,${kf.endMs - kf.startMs},\\alpha&H${hex2(a2)}&)" else "\\alpha&H${hex2(a1)}&"
            val rotTag = if (abs(kf.fromRotateZ) > 0.01f) String.format(Locale.ROOT, "\\frz%.2f", -kf.fromRotateZ) else ""
            sb.append("Dialogue: 2,${formatAssTimestamp(kf.startMs)},${formatAssTimestamp(kf.endMs)},Danmaku,,0,0,0,,")
                .append("{\\an7$motion\\fs$fs\\c&H$color&$extra$rotTag$alphaTag}$safe\n")
        }
    }

    fun estimateMultilineWidthPx(text: String, fontPx: Float): Float {
        if (text.isEmpty()) return 0f
        var maxW = 0f
        for (line in text.split('\n')) {
            maxW = max(maxW, estimateTextWidthPx(line, fontPx))
        }
        return maxW
    }

    fun estimateTextWidthPx(text: String, fontPx: Float): Float {
        if (text.isEmpty()) return 0f
        var units = 0f
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            units += when {
                cp == ' '.code || cp == '\t'.code -> 0.34f
                cp in 0x21..0x2F || cp in 0x3A..0x40 || cp in 0x5B..0x60 || cp in 0x7B..0x7E -> 0.44f
                cp in 'A'.code..'Z'.code -> 0.66f
                cp in 'a'.code..'z'.code || cp in '0'.code..'9'.code -> 0.56f
                cp >= 0x1F000 -> 1.18f
                cp >= 0x2E80 -> 1.02f
                else -> 0.72f
            }
            i += Character.charCount(cp)
        }
        return units * fontPx + 10f
    }

    private fun filterAndDeduplicate(rawComments: List<DanmakuComment>, style: DanmakuStyleSettings): List<DanmakuComment> {
        val sorted = rawComments
            .filter {
                it.timeMs >= 0 && when (it.motion) {
                    DanmakuMotion.Advanced -> style.includeAdvancedDanmaku && it.advanced != null && it.text.isNotEmpty()
                    DanmakuMotion.BasPath -> style.includeAdvancedDanmaku && it.basPath != null
                    DanmakuMotion.BasText -> style.includeAdvancedDanmaku && it.basText != null && it.text.isNotEmpty()
                    else -> it.text.isNotEmpty() && (it.id == -1L || (style.includeRegularDanmaku && (style.minWeight <= 0 || it.weight >= style.minWeight)))
                }
            }
            .sortedWith(compareBy<DanmakuComment> { it.timeMs }.thenBy { it.id })
        if (!style.mergeDuplicates || sorted.size <= 1) return sorted

        data class MergeState(val index: Int, val lastTimeMs: Int, val count: Int)
        val merged = ArrayList<DanmakuComment>(sorted.size)
        val recent = HashMap<Pair<DanmakuMotion, String>, MergeState>()

        for (comment in sorted) {
            if (comment.motion == DanmakuMotion.Advanced ||
                comment.motion == DanmakuMotion.BasPath ||
                comment.motion == DanmakuMotion.BasText
            ) {
                merged += comment
                continue
            }
            val key = comment.motion to comment.text.lowercase(Locale.ROOT)
            val prev = recent[key]
            if (prev != null && comment.timeMs - prev.lastTimeMs <= DUPLICATE_WINDOW_MS) {
                val nextCount = prev.count + 1
                recent[key] = MergeState(prev.index, comment.timeMs, nextCount)
                val anchor = merged[prev.index]
                merged[prev.index] = anchor.copy(
                    text = "${comment.text} ×$nextCount",
                    weight = max(anchor.weight, comment.weight),
                    isHighLike = anchor.isHighLike || comment.isHighLike,
                    isVipGradual = anchor.isVipGradual || comment.isVipGradual,
                )
            } else {
                val idx = merged.size
                merged += comment
                recent[key] = MergeState(idx, comment.timeMs, 1)
            }
        }
        return merged
    }

    private fun canFollow(
        previous: ScrollSlot?,
        startMs: Int,
        widthPx: Float,
        reverse: Boolean,
        screenWidth: Int,
        durationMs: Int,
        gapPx: Float,
    ): Boolean {
        if (previous == null) return true
        val elapsed = startMs - previous.startMs
        if (elapsed >= durationMs) return true
        if (previous.reverse != reverse) return false
        val prevSpeed = (screenWidth + previous.widthPx) / durationMs
        if (prevSpeed * elapsed < previous.widthPx + gapPx) return false
        val curSpeed = (screenWidth + widthPx) / durationMs
        val remaining = durationMs - elapsed
        return curSpeed * remaining <= screenWidth - gapPx
    }

    private fun formatAssTimestamp(ms: Int): String {
        val cs = max(0, ms) / 10
        val h = cs / 360_000
        val m = (cs / 6_000 % 60).toString().padStart(2, '0')
        val s = (cs / 100 % 60).toString().padStart(2, '0')
        val f = (cs % 100).toString().padStart(2, '0')
        return "$h:$m:$s.$f"
    }

    private fun escapeAssText(text: String): String =
        text.replace('\\', '＼').replace('{', '｛').replace('}', '｝')

    private fun buildAssThumbsUpDrawing(fontPx: Float): String {
        val s = max(12f, fontPx * 0.84f) / 24f
        fun p(v: Float): Int = (v * s).roundToInt()
        return "{\\p1}m ${p(2f)} ${p(11f)} l ${p(6f)} ${p(11f)} ${p(6f)} ${p(21f)} ${p(2f)} ${p(21f)} " +
            "m ${p(8f)} ${p(11f)} l ${p(13f)} ${p(3f)} ${p(15f)} ${p(3f)} ${p(15f)} ${p(9f)} ${p(21f)} ${p(9f)} " +
            "${p(22f)} ${p(11f)} ${p(20f)} ${p(20f)} ${p(18f)} ${p(21f)} ${p(8f)} ${p(21f)}{\\p0}"
    }

    fun samplePreviewComments(): List<DanmakuComment> = listOf(
        DanmakuComment(1, 100, DanmakuMotion.Scroll, 25, 0xFFFFFF, "前方高能名场面！！🔥", weight = 10, isHighLike = true),
        DanmakuComment(2, 300, DanmakuMotion.Top, 25, 0xFB7299, "大会员高赞置顶 · 重点标记 ✨", weight = 9, isHighLike = true, isVipGradual = true),
        DanmakuComment(3, 550, DanmakuMotion.Scroll, 25, 0xFB7299, "大会员粉渐变弹幕太好看了吧", weight = 8, isVipGradual = true),
        DanmakuComment(4, 750, DanmakuMotion.Scroll, 25, 0x66CCFF, "画质拉满，这弹幕质感太爽了", weight = 7),
        DanmakuComment(5, 950, DanmakuMotion.Bottom, 25, 0xA8FF78, "底部弹幕（自动避开原生字幕）", weight = 6),
        DanmakuComment(6, 1150, DanmakuMotion.Scroll, 25, 0xFF85C0, "支持彩色 Emoji 和自适应横竖屏 🎉", weight = 5),
        DanmakuComment(7, 1350, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈 ×12", weight = 4),
        DanmakuComment(8, 1550, DanmakuMotion.Scroll, 25, 0xFFFFFF, "空降成功！感谢指路", weight = 3),
        DanmakuComment(9, 1750, DanmakuMotion.Scroll, 25, 0xFFD966, "这段反复看了十遍", weight = 2),
        DanmakuComment(10, 1950, DanmakuMotion.Scroll, 25, 0xFFFFFF, "前排围观", weight = 1),
        DanmakuComment(11, 2100, DanmakuMotion.Scroll, 25, 0xD0D4DC, "打卡打卡打卡", weight = 0),
        DanmakuComment(12, 2250, DanmakuMotion.Scroll, 25, 0xD0D4DC, "路过水一条弹幕", weight = 0),
    )

    const val SAMPLE_ADVANCED_PREVIEW_ID = -2L

    fun withSampleAdvancedPreview(
        comments: List<DanmakuComment>,
        styleSettings: DanmakuStyleSettings = DanmakuStyleSettings.DEFAULT,
    ): List<DanmakuComment> {
        val style = styleSettings.normalized()
        if (!style.includeAdvancedDanmaku) return comments
        val adv = DanmakuComment(
            id = SAMPLE_ADVANCED_PREVIEW_ID,
            timeMs = 400,
            motion = DanmakuMotion.Advanced,
            fontSize = 28,
            rgbColor = 0x7CE8FF,
            text = "✦ 高级定位弹幕 ✦",
            weight = 10,
            advanced = AdvancedDanmakuSpec(
                startX = 0.56f,
                startY = 0.58f,
                endX = 0.62f,
                endY = 0.50f,
                normalizedCoords = true,
                startAlpha = 0.96f,
                endAlpha = 0.68f,
                durationMs = 5000,
                rotateZDeg = -8f,
                rotateYDeg = 0f,
                moveDurationMs = 4000,
                moveDelayMs = 0,
                hasOutline = true,
            ),
        )
        return buildList(comments.size + 1) {
            addAll(comments)
            add(adv)
        }
    }
}
