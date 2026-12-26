package io.github.bilidownload

import android.content.SharedPreferences
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal enum class DanmakuMotion { Scroll, Reverse, Top, Bottom }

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
                .apply()
        }
    }
}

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
) {
    fun currentX(timeMs: Int): Float {
        if (isFixed || endMs <= startMs) return startX
        val t = ((timeMs - startMs).toFloat() / (endMs - startMs).toFloat()).coerceIn(0f, 1f)
        return startX + (endX - startX) * t
    }
}

internal data class DanmakuViewMeta(val state: Int, val totalSegments: Int)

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
                else -> if (!reader.skip(wire)) break
            }
        }
        return DanmakuViewMeta(state, total.coerceIn(0, 100))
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
                parseElem(data, range.first, range.last + 1)?.let(out::add)
            } else if (!reader.skip(wire)) {
                break
            }
        }
        return out
    }

    private fun parseElem(data: ByteArray, start: Int, end: Int): DanmakuComment? {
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
                field == 1 && wire == 0 -> id = reader.readVarint() ?: return null
                field == 2 && wire == 0 -> progressMs = (reader.readVarint() ?: return null).coerceIn(-1L, 86_400_000L).toInt()
                field == 3 && wire == 0 -> mode = (reader.readVarint() ?: return null).toInt()
                field == 4 && wire == 0 -> fontSize = (reader.readVarint() ?: return null).coerceIn(12L, 48L).toInt()
                field == 5 && wire == 0 -> rgb = ((reader.readVarint() ?: return null) and 0xFFFFFFL).toInt()
                field == 7 && wire == 2 -> {
                    val range = reader.readBytesRange() ?: return null
                    content = String(data, range.first, range.last - range.first + 1, Charsets.UTF_8)
                }
                field == 9 && wire == 0 -> weight = (reader.readVarint() ?: return null).coerceIn(0L, 11L).toInt()
                field == 13 && wire == 0 -> isHighLike = ((reader.readVarint() ?: return null) and 4L) != 0L
                field == 24 && wire == 0 -> isVipGradual = (reader.readVarint() ?: return null) == 60001L
                else -> if (!reader.skip(wire)) return null
            }
        }

        if (progressMs < 0 || content.isNullOrBlank()) return null
        val motion = when (mode) {
            1, 2, 3 -> DanmakuMotion.Scroll
            4 -> DanmakuMotion.Bottom
            5 -> DanmakuMotion.Top
            6 -> DanmakuMotion.Reverse
            else -> return null
        }
        val clean = cleanText(content)
        if (clean.isEmpty()) return null
        return DanmakuComment(id, progressMs, motion, fontSize, rgb, clean, weight, isHighLike, isVipGradual)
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

        val placed = ArrayList<PlacedDanmaku>(min(filtered.size, 4096))

        for (comment in filtered) {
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
            .filter { it.timeMs >= 0 && it.text.isNotEmpty() && (style.minWeight <= 0 || it.weight >= style.minWeight) }
            .sortedWith(compareBy<DanmakuComment> { it.timeMs }.thenBy { it.id })
        if (!style.mergeDuplicates || sorted.size <= 1) return sorted

        data class MergeState(val index: Int, val lastTimeMs: Int, val count: Int)
        val merged = ArrayList<DanmakuComment>(sorted.size)
        val recent = HashMap<Pair<DanmakuMotion, String>, MergeState>()

        for (comment in sorted) {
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
}
