package io.github.bilidownload

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

internal enum class QuickScrubberStyle(val key: String, val label: String, val description: String) {
    Linear("Linear", "直型滑轨", "长按按钮直接变形为纵向滑轨，单手上下拖动精准定位"),
    Radial("Radial", "360° 环盘", "长按将外圈进度环放大为环形刻度盘，绕圆心旋转定位"),
    FocusDial("FocusDial", "准焦螺旋", "底部圆弧相机焦段拨盘，左右旋转刻度盘丝滑定位");

    companion object {
        const val PREF_KEY = "quickScrubberStyle"
        const val KEEP_OPEN_PREF_KEY = "quickScrubberKeepOpen"
        const val DEFAULT_KEEP_OPEN = true

        fun fromPref(value: String?): QuickScrubberStyle =
            entries.firstOrNull { it.key == value } ?: Linear
    }
}

internal data class ScrollScrubIndicator(
    val primary: String,
    val secondary: String,
    val groupKey: String = primary,
)

internal data class DialLandmark(
    val progress: Float,
    val primary: String,
    val secondary: String = "",
)

private val GentleTopEasing = CubicBezierEasing(0.18f, 0.92f, 0.24f, 1.0f)

/**
 * Silky two-phase scroll-to-top:
 * - Short/medium lists: gentle Expo-Out deceleration (300–440 ms) all the way to top.
 * - Long lists (> 16 items): quietly jumps close first, then lands smoothly in ~450 ms
 *   so returning from item #500+ stays both gentle and snappy.
 */
internal suspend fun smoothScrollToTop(listState: LazyListState) {
    if (listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0) return
    val layout = listState.layoutInfo
    val visible = layout.visibleItemsInfo
    val avgStepPx = if (visible.isNotEmpty()) {
        (visible.sumOf { it.size }.toFloat() / visible.size) + layout.mainAxisItemSpacing
    } else {
        220f
    }.coerceAtLeast(80f)

    if (listState.firstVisibleItemIndex > 16) {
        listState.scrollToItem(14, 0)
    }

    val remainingPx = listState.firstVisibleItemIndex * avgStepPx + listState.firstVisibleItemScrollOffset
    if (remainingPx > 4f) {
        val durationMs = (300 + (remainingPx / 20f).roundToInt()).coerceIn(300, 460)
        listState.animateScrollBy(
            value = -remainingPx,
            animationSpec = tween(durationMillis = durationMs, easing = GentleTopEasing),
        )
    }
    if (listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0) {
        listState.scrollToItem(0, 0)
    }
}

/**
 * Pixel-accurate monotonic scroll progress estimator for LazyColumn.
 * Avoids the classic jitter caused by integer visibleItemsInfo.size fluctuating +/-1 at card boundaries.
 */
internal class LazyListScrollProgressTracker {
    private val measuredSteps = HashMap<Int, Int>(64)
    private var lastTotalCount = -1
    private var lastHeaderCount = -1

    fun reset() {
        measuredSteps.clear()
        lastTotalCount = -1
        lastHeaderCount = -1
    }

    fun update(
        firstVisibleIndex: Int,
        firstVisibleOffsetPx: Int,
        visibleItemSizes: List<Pair<Int, Int>>,
        itemSpacingPx: Int,
        totalItemCount: Int,
        viewportMainAxisPx: Int,
        beforeContentPaddingPx: Int,
        afterContentPaddingPx: Int,
        canScrollBackward: Boolean,
        canScrollForward: Boolean,
        headerCount: Int = 0,
    ): Float {
        if (totalItemCount <= 1 || viewportMainAxisPx <= 0) return 0f
        if (!canScrollBackward) return 0f
        if (!canScrollForward) return 1f

        if (lastTotalCount != totalItemCount || lastHeaderCount != headerCount) {
            if (lastTotalCount > 0 && abs(totalItemCount - lastTotalCount) > 4) {
                measuredSteps.clear()
            } else {
                measuredSteps.keys.retainAll { it in 0 until totalItemCount }
            }
            lastTotalCount = totalItemCount
            lastHeaderCount = headerCount
        }

        val spacing = itemSpacingPx.coerceAtLeast(0)
        for ((index, size) in visibleItemSizes) {
            if (index in 0 until totalItemCount && size > 0) {
                measuredSteps[index] = size + spacing
            }
        }

        var dataSum = 0L
        var dataCount = 0
        var allSum = 0L
        var allCount = 0
        for ((index, step) in measuredSteps) {
            allSum += step
            allCount++
            if (index >= headerCount) {
                dataSum += step
                dataCount++
            }
        }
        val avgStep = when {
            dataCount > 0 -> dataSum.toFloat() / dataCount
            allCount > 0 -> allSum.toFloat() / allCount
            else -> 180f
        }.coerceAtLeast(16f)

        val clampedFirst = firstVisibleIndex.coerceIn(0, totalItemCount - 1)
        var scrolledPx = beforeContentPaddingPx.coerceAtLeast(0).toFloat()
        for (i in 0 until clampedFirst) {
            scrolledPx += measuredSteps[i]?.toFloat() ?: avgStep
        }
        scrolledPx += firstVisibleOffsetPx.coerceAtLeast(0)

        var totalContentPx = (beforeContentPaddingPx.coerceAtLeast(0) + afterContentPaddingPx.coerceAtLeast(0)).toFloat()
        for (i in 0 until totalItemCount) {
            totalContentPx += measuredSteps[i]?.toFloat() ?: avgStep
        }
        totalContentPx = (totalContentPx - spacing).coerceAtLeast(1f)

        val maxScrollPx = (totalContentPx - viewportMainAxisPx).coerceAtLeast(1f)
        return (scrolledPx / maxScrollPx).coerceIn(0f, 1f)
    }
}

@Composable
internal fun rememberScrollAwayFromTop(
    listState: LazyListState,
    thresholdIndex: Int,
    showOffsetPx: Int = 140,
    hideOffsetPx: Int = 48,
): State<Boolean> {
    val shown = remember(listState, thresholdIndex) { mutableStateOf(false) }
    LaunchedEffect(listState, thresholdIndex, showOffsetPx, hideOffsetPx) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (index, offset) ->
                shown.value = when {
                    index > thresholdIndex -> true
                    index == thresholdIndex && offset >= showOffsetPx -> true
                    index < thresholdIndex -> false
                    index == thresholdIndex && offset <= hideOffsetPx -> false
                    else -> shown.value
                }
            }
    }
    return shown
}

@Composable
internal fun rememberLazyListScrollProgress(
    listState: LazyListState,
    headerCount: Int,
    resetKey: Any? = Unit,
): State<Float> {
    val tracker = remember(listState, headerCount, resetKey) { LazyListScrollProgressTracker() }
    return remember(listState, tracker, headerCount) {
        derivedStateOf {
            val layout = listState.layoutInfo
            val visible = layout.visibleItemsInfo
            val pairs = ArrayList<Pair<Int, Int>>(visible.size)
            for (i in visible.indices) {
                val info = visible[i]
                pairs.add(info.index to info.size)
            }
            val viewportHeight = (layout.viewportEndOffset - layout.viewportStartOffset).coerceAtLeast(0)
            tracker.update(
                firstVisibleIndex = listState.firstVisibleItemIndex,
                firstVisibleOffsetPx = listState.firstVisibleItemScrollOffset,
                visibleItemSizes = pairs,
                itemSpacingPx = layout.mainAxisItemSpacing,
                totalItemCount = layout.totalItemsCount,
                viewportMainAxisPx = viewportHeight,
                beforeContentPaddingPx = layout.beforeContentPadding,
                afterContentPaddingPx = layout.afterContentPadding,
                canScrollBackward = listState.canScrollBackward,
                canScrollForward = listState.canScrollForward,
                headerCount = headerCount,
            )
        }
    }
}

internal object ScrollScrubberMath {
    private val icuZhCollator: Any? = runCatching {
        val cls = Class.forName("android.icu.text.Collator")
        cls.getMethod("getInstance", Locale::class.java).invoke(null, Locale.CHINA)
    }.getOrNull()
    private val icuCompareMethod = runCatching {
        Class.forName("android.icu.text.Collator").getMethod("compare", String::class.java, String::class.java)
    }.getOrNull()
    private val pinyinBoundaries = arrayOf(
        'A' to "啊", 'B' to "芭", 'C' to "擦", 'D' to "搭", 'E' to "蛾",
        'F' to "发", 'G' to "噶", 'H' to "哈", 'J' to "击", 'K' to "喀",
        'L' to "拉", 'M' to "妈", 'N' to "拿", 'O' to "哦", 'P' to "啪",
        'Q' to "期", 'R' to "然", 'S' to "撒", 'T' to "塌", 'W' to "挖",
        'X' to "昔", 'Y' to "压", 'Z' to "匝",
    )
    private val gbkCharset: Charset? = runCatching { Charset.forName("GB2312") }.getOrNull()
    private val pinyinBounds = intArrayOf(
        1601, 1637, 1833, 2078, 2274, 2302, 2433, 2594, 2787, 3106,
        3212, 3472, 3635, 3722, 3730, 3858, 4027, 4086, 4390, 4558,
        4684, 4925, 5249, 5590,
    )
    private val pinyinLetters = charArrayOf(
        'A', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'J', 'K',
        'L', 'M', 'N', 'O', 'P', 'Q', 'R', 'S', 'T', 'W',
        'X', 'Y', 'Z',
    )

    fun computeListProgress(
        firstVisibleIndex: Int,
        firstVisibleOffsetPx: Int,
        firstItemSizePx: Int,
        visibleItemCount: Int,
        totalItemCount: Int,
        headerCount: Int = 0,
    ): Float {
        val dataCount = (totalItemCount - headerCount).coerceAtLeast(0)
        if (dataCount <= 1) return 0f
        val maxScrollableItems = (totalItemCount - visibleItemCount.coerceAtLeast(1)).coerceAtLeast(1)
        val fractional = if (firstItemSizePx > 0) {
            firstVisibleIndex + (firstVisibleOffsetPx.toFloat() / firstItemSizePx).coerceIn(0f, 1f)
        } else {
            firstVisibleIndex.toFloat()
        }
        val adjusted = (fractional - headerCount.coerceAtLeast(0)).coerceAtLeast(0f)
        val denom = (maxScrollableItems - headerCount.coerceAtLeast(0)).coerceAtLeast(1).toFloat()
        return (adjusted / denom).coerceIn(0f, 1f)
    }

    fun progressToDataIndex(progress: Float, dataCount: Int): Int {
        if (dataCount <= 1) return 0
        return (progress.coerceIn(0f, 1f) * (dataCount - 1)).roundToInt().coerceIn(0, dataCount - 1)
    }

    fun linearDragProgress(
        touchYFromTrackTopPx: Float,
        trackHeightPx: Float,
    ): Float {
        if (trackHeightPx <= 1f) return 0f
        return (touchYFromTrackTopPx / trackHeightPx).coerceIn(0f, 1f)
    }

    /**
     * Maps pointer angle around center (12 o'clock = 0.0, clockwise to 1.0) with endpoint clamping
     * so crossing the 12 o'clock boundary never accidentally wraps from 98% to 2%.
     */
    fun radialAngleProgress(dxPx: Float, dyPx: Float, previousProgress: Float): Float {
        if (dxPx * dxPx + dyPx * dyPx < 25f) return previousProgress.coerceIn(0f, 1f)
        var angleRad = atan2(dyPx.toDouble(), dxPx.toDouble()) + PI / 2.0
        if (angleRad < 0.0) angleRad += 2.0 * PI
        val raw = (angleRad / (2.0 * PI)).toFloat().coerceIn(0f, 1f)
        val prev = previousProgress.coerceIn(0f, 1f)
        if (prev > 0.78f && raw < 0.22f) return 1f
        if (prev < 0.22f && raw > 0.78f) return 0f
        return raw
    }

    /**
     * Camera zoom wheel horizontal spin (Option A, zero deadband, silky slow-to-fast response):
     * - Right/Center FAB: dragging LEFT (deltaX < 0) spins forward (0 -> 1, down the list).
     * - Left FAB: mirrored so dragging RIGHT (deltaX > 0) spins forward (0 -> 1).
     */
    fun focusDialHorizontalStep(
        currentProgress: Float,
        deltaXPx: Float,
        wheelSpanPx: Float,
        speedPxPerSec: Float,
        isRightAnchored: Boolean,
    ): Float {
        if (wheelSpanPx <= 1f) return currentProgress.coerceIn(0f, 1f)
        val gain = when {
            abs(speedPxPerSec) >= 1300f -> 1.85f
            abs(speedPxPerSec) >= 600f -> 1.25f
            abs(speedPxPerSec) <= 180f -> 0.85f
            else -> 1.0f
        }
        val signedDelta = if (isRightAnchored) -deltaXPx else deltaXPx
        return (currentProgress + (signedDelta / wheelSpanPx) * gain).coerceIn(0f, 1f)
    }

    fun sampleDialLandmarks(
        dataCount: Int,
        labelAt: (Int) -> Pair<String, String>,
    ): List<DialLandmark> {
        if (dataCount <= 0) return emptyList()
        val stops = when {
            dataCount <= 4 -> dataCount
            dataCount <= 12 -> 5
            else -> 7
        }
        if (stops == 1) {
            val (p, s) = labelAt(0)
            return listOf(DialLandmark(0f, p, s))
        }
        val out = ArrayList<DialLandmark>(stops)
        for (i in 0 until stops) {
            val progress = i.toFloat() / (stops - 1).toFloat()
            val idx = progressToDataIndex(progress, dataCount)
            val (primary, secondary) = labelAt(idx)
            out.add(DialLandmark(progress, primary, secondary))
        }
        return out
    }

    fun formatTitleInitial(title: String): String {
        val trimmed = title.trimStart { it.isWhitespace() || it in "【[（「《\"'“‘(" }
        val ch = trimmed.firstOrNull() ?: return "#"
        if (ch in 'a'..'z') return ch.uppercaseChar().toString()
        if (ch in 'A'..'Z') return ch.toString()
        if (ch in '0'..'9') return "#"
        val single = ch.toString()
        val charset = gbkCharset
        if (charset != null) {
            val bytes = single.toByteArray(charset)
            if (bytes.size == 2) {
                val area = (bytes[0].toInt() and 0xFF) - 160
                val pos = (bytes[1].toInt() and 0xFF) - 160
                val code = area * 100 + pos
                if (code in 1601..5589) {
                    for (i in pinyinLetters.indices) {
                        if (code >= pinyinBounds[i] && code < pinyinBounds[i + 1]) {
                            return pinyinLetters[i].toString()
                        }
                    }
                }
            }
        }
        if (ch in '\u4E00'..'\u9FFF') {
            val collator = icuZhCollator
            val compare = icuCompareMethod
            if (collator != null && compare != null) {
                val cmp0 = (compare.invoke(collator, single, pinyinBoundaries[0].second) as? Int) ?: -1
                if (cmp0 >= 0) {
                    for (i in pinyinBoundaries.lastIndex downTo 0) {
                        val cmp = (compare.invoke(collator, single, pinyinBoundaries[i].second) as? Int) ?: -1
                        if (cmp >= 0) return pinyinBoundaries[i].first.toString()
                    }
                }
            }
        }
        return single
    }

    fun formatTimeBubble(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (timestampMs <= 0L) return "较早记录"
        val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        val sameYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val dayDiff = now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> SimpleDateFormat("今天 HH:mm", Locale.getDefault()).format(Date(timestampMs))
            sameYear && dayDiff == 1 -> SimpleDateFormat("昨天 HH:mm", Locale.getDefault()).format(Date(timestampMs))
            sameYear -> SimpleDateFormat("M月d日", Locale.getDefault()).format(Date(timestampMs))
            else -> SimpleDateFormat("yyyy年M月", Locale.getDefault()).format(Date(timestampMs))
        }
    }

    fun formatTimeShort(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (timestampMs <= 0L) return "较早"
        val target = Calendar.getInstance().apply { timeInMillis = timestampMs }
        val now = Calendar.getInstance().apply { timeInMillis = nowMs }
        val sameYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        val dayDiff = now.get(Calendar.DAY_OF_YEAR) - target.get(Calendar.DAY_OF_YEAR)
        return when {
            sameYear && dayDiff == 0 -> "今天"
            sameYear && dayDiff == 1 -> "昨天"
            sameYear -> SimpleDateFormat("M/d", Locale.getDefault()).format(Date(timestampMs))
            else -> SimpleDateFormat("yy/M", Locale.getDefault()).format(Date(timestampMs))
        }
    }

    fun formatSizeBubble(bytes: Long?): String =
        bytes?.takeIf { it > 0L }?.let(MediaSize::format) ?: "未知大小"
}
