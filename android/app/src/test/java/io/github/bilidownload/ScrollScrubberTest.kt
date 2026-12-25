package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollScrubberTest {
    @Test
    fun scrubberStyleDefaultsToLinear() {
        assertEquals(QuickScrubberStyle.Linear, QuickScrubberStyle.fromPref(null))
        assertEquals(QuickScrubberStyle.Linear, QuickScrubberStyle.fromPref("unknown"))
        assertEquals(QuickScrubberStyle.FocusDial, QuickScrubberStyle.fromPref("FocusDial"))
        assertEquals(QuickScrubberStyle.Linear, QuickScrubberStyle.fromPref("Arc"))
        assertEquals(QuickScrubberStyle.Radial, QuickScrubberStyle.fromPref("Radial"))
        assertTrue(QuickScrubberStyle.DEFAULT_KEEP_OPEN)
    }

    @Test
    fun outsideTouchSignalDismissesOnlyWhenTouchWasOutsideScrubber() {
        val signal = io.github.bilidownload.ui.components.ScrubberOutsideTouchSignal()
        var dismissed = 0
        val unregister = signal.register { dismissed++ }

        // Touch inside scrubber: markInsideScrubberDown runs before root Main pass -> must NOT dismiss
        signal.markInsideScrubberDown()
        signal.onRootDown()
        assertEquals(0, dismissed)

        // Touch outside scrubber: root Main pass runs without markInsideScrubberDown -> MUST dismiss
        signal.onRootDown()
        assertEquals(1, dismissed)

        unregister()
        signal.onRootDown()
        assertEquals(1, dismissed)
    }

    @Test
    fun progressAndCoordinateMappings() {
        assertEquals(0f, ScrollScrubberMath.computeListProgress(0, 0, 100, 5, 20), 0.001f)
        assertEquals(1f, ScrollScrubberMath.computeListProgress(15, 0, 100, 5, 20), 0.001f)
        assertEquals(0, ScrollScrubberMath.progressToDataIndex(0f, 30))
        assertEquals(29, ScrollScrubberMath.progressToDataIndex(1f, 30))

        assertEquals(0.25f, ScrollScrubberMath.linearDragProgress(50f, 200f), 0.001f)
        assertEquals(0.75f, ScrollScrubberMath.linearDragProgress(150f, 200f), 0.001f)

        assertEquals(0.25f, ScrollScrubberMath.radialAngleProgress(100f, 0f, 0.2f), 0.02f)
        // Clamps near 12 o'clock instead of wrapping 0.95 -> 0.05
        assertEquals(1f, ScrollScrubberMath.radialAngleProgress(10f, -100f, 0.95f), 0.001f)

        // Option A horizontal camera dial: right-side FAB slides LEFT to advance 0 -> 1 (mirrored on Left)
        val rightSlideLeftSlow = ScrollScrubberMath.focusDialHorizontalStep(0.5f, -65f, 260f, 120f, isRightAnchored = true)
        val rightSlideLeftFast = ScrollScrubberMath.focusDialHorizontalStep(0.5f, -65f, 260f, 1600f, isRightAnchored = true)
        val rightSlideRight = ScrollScrubberMath.focusDialHorizontalStep(0.5f, 65f, 260f, 300f, isRightAnchored = true)
        assertTrue(rightSlideLeftSlow > 0.5f)
        assertTrue(rightSlideLeftFast > rightSlideLeftSlow)
        assertTrue(rightSlideRight < 0.5f)
        val leftSlideRight = ScrollScrubberMath.focusDialHorizontalStep(0.5f, 65f, 260f, 300f, isRightAnchored = false)
        assertTrue(leftSlideRight > 0.5f)

        // Ultra-slow 120Hz finger drag (1px per frame) must accumulate smoothly with zero deadband
        var microProgress = 0.2f
        repeat(60) {
            microProgress = ScrollScrubberMath.focusDialHorizontalStep(microProgress, -1f, 300f, 30f, isRightAnchored = true)
        }
        assertTrue("Expected smooth accumulation for 1px slow drags, got $microProgress", microProgress > 0.35f)

        // Monotonic zero-jitter progress tracker: even when visible item count oscillates 5 <-> 6
        val tracker = LazyListScrollProgressTracker()
        var prev = -1f
        for (px in 0..2400 step 40) {
            val firstIdx = px / 200
            val firstOff = px % 200
            val visCount = if (firstOff in 1..199) 6 else 5
            val visPairs = (firstIdx until (firstIdx + visCount).coerceAtMost(20)).map { it to 190 }
            val p = tracker.update(
                firstVisibleIndex = firstIdx,
                firstVisibleOffsetPx = firstOff,
                visibleItemSizes = visPairs,
                itemSpacingPx = 10,
                totalItemCount = 20,
                viewportMainAxisPx = 1000,
                beforeContentPaddingPx = 0,
                afterContentPaddingPx = 0,
                canScrollBackward = px > 0,
                canScrollForward = px < 2400,
                headerCount = 2,
            )
            assertTrue("Progress regressed at px=$px: $prev -> $p", p >= prev - 0.0001f)
            prev = p
        }

        // Default segmented threads = 4
        assertEquals(4, DownloadPerformanceSettings().downloadThreadsPerTask)
    }

    @Test
    fun titleInitialAndSizeBubbleFormatting() {
        assertEquals("A", ScrollScrubberMath.formatTitleInitial("  apple"))
        assertEquals("#", ScrollScrubberMath.formatTitleInitial("2026"))
        assertEquals("B", ScrollScrubberMath.formatTitleInitial("北京欢迎你"))
        assertEquals("Z", ScrollScrubberMath.formatTitleInitial("周杰伦"))
        assertEquals("未知大小", ScrollScrubberMath.formatSizeBubble(null))
        val formattedTenMb = ScrollScrubberMath.formatSizeBubble(10L * 1024 * 1024)
        assertTrue(formattedTenMb.contains("MiB"))
        assertFalse(formattedTenMb.contains("约"))
        assertEquals("512 KiB", MediaSize.format(512L * 1024))
    }

    @Test
    fun pageFootersHaveNoMiddleDotsAndCorrectCheers() {
        assertEquals("哔哩哔哩 ( ゜- ゜)つロ 干杯~", PageFooters.HOME_CHEERS_TEXT)
        assertFalse(PageFooters.queueKaomojis.any { it.contains("干杯") })
        assertFalse(PageFooters.completedKaomojis.any { it.contains("干杯") })
        val all = PageFooters.queueKaomojis + PageFooters.completedKaomojis + PageFooters.queueTips
        for (text in all) {
            assertFalse("Unexpected middle dot in: $text", text.contains('·') || text.contains('・') || text.contains('･'))
        }
    }
}
