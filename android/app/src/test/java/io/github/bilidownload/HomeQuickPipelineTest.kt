package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class HomeQuickPipelineTest {
    @Test fun rapidTripleTapDuringAsyncPasteBuffersParseThenDownload() {
        val base = HomeQuickTapContext(
            inputBlank = true,
            pasting = false,
            preparingParse = false,
            parsing = false,
            estimating = false,
            canDownload = false,
            inputMatchesParsed = false,
            pendingIntent = HomeQuickPendingIntent.None,
        )
        assertEquals(HomeQuickTapDecision.StartPaste, HomeQuickPipeline.decideTap(base))

        val duringPasteTap2 = base.copy(pasting = true, pendingIntent = HomeQuickPendingIntent.None)
        assertEquals(HomeQuickTapDecision.BufferAutoParse, HomeQuickPipeline.decideTap(duringPasteTap2))

        val duringPasteTap3 = base.copy(pasting = true, pendingIntent = HomeQuickPendingIntent.AutoParse)
        assertEquals(HomeQuickTapDecision.ArmAutoDownload, HomeQuickPipeline.decideTap(duringPasteTap3))

        val duringPasteTap4 = base.copy(pasting = true, pendingIntent = HomeQuickPendingIntent.AutoDownload)
        assertEquals(HomeQuickTapDecision.AlreadyArmedFeedback, HomeQuickPipeline.decideTap(duringPasteTap4))
    }

    @Test fun stalledParseOrEstimationAllowsThirdTapToArmAutoDownloadIdempotently() {
        val parsingCtx = HomeQuickTapContext(
            inputBlank = false,
            pasting = false,
            preparingParse = false,
            parsing = true,
            estimating = false,
            canDownload = false,
            inputMatchesParsed = false,
            pendingIntent = HomeQuickPendingIntent.None,
        )
        assertEquals(HomeQuickTapDecision.ArmAutoDownload, HomeQuickPipeline.decideTap(parsingCtx))
        assertEquals(
            HomeQuickTapDecision.AlreadyArmedFeedback,
            HomeQuickPipeline.decideTap(parsingCtx.copy(pendingIntent = HomeQuickPendingIntent.AutoDownload)),
        )

        val estimatingCtx = parsingCtx.copy(parsing = false, estimating = true, inputMatchesParsed = true)
        assertEquals(HomeQuickTapDecision.ArmAutoDownload, HomeQuickPipeline.decideTap(estimatingCtx))
    }

    @Test fun cachedOrFinishedParseTriggersImmediateDownloadOnThirdTap() {
        val readyCtx = HomeQuickTapContext(
            inputBlank = false,
            pasting = false,
            preparingParse = false,
            parsing = false,
            estimating = false,
            canDownload = true,
            inputMatchesParsed = true,
            pendingIntent = HomeQuickPendingIntent.None,
        )
        assertEquals(HomeQuickTapDecision.StartDownload, HomeQuickPipeline.decideTap(readyCtx))
        assertEquals(HomeQuickTapDecision.StartParse, HomeQuickPipeline.decideTap(readyCtx.copy(inputMatchesParsed = false)))
    }

    @Test fun secondaryFabModeDistinguishesCancelQueuedFromCloseResults() {
        assertEquals(
            HomeSecondaryFabMode.CancelQueuedDownload,
            HomeQuickPipeline.resolveSecondaryFabMode(
                autoDownloadArmed = true,
                showAutoDownloadCancelVisual = true,
                showQuickClose = false,
                isBusy = true,
            ),
        )
        assertEquals(
            HomeSecondaryFabMode.None,
            HomeQuickPipeline.resolveSecondaryFabMode(
                autoDownloadArmed = true,
                showAutoDownloadCancelVisual = false,
                showQuickClose = true,
                isBusy = true,
            ),
        )
        assertEquals(
            HomeSecondaryFabMode.CloseResults,
            HomeQuickPipeline.resolveSecondaryFabMode(
                autoDownloadArmed = false,
                showAutoDownloadCancelVisual = false,
                showQuickClose = true,
                isBusy = false,
            ),
        )
    }

    @Test fun autoDownloadTriggerWaitsForParseAndEstimationAndMatchingKey() {
        assertFalse(
            HomeQuickPipeline.shouldTriggerAutoDownload(
                autoDownloadArmed = true,
                armedKey = "false|url1",
                activeParsedKey = "false|url1",
                loading = false,
                sizeLoading = true,
                canDownload = true,
                searchMode = false,
            ),
        )
        assertFalse(
            HomeQuickPipeline.shouldTriggerAutoDownload(
                autoDownloadArmed = true,
                armedKey = "false|url1",
                activeParsedKey = "false|url2",
                loading = false,
                sizeLoading = false,
                canDownload = true,
                searchMode = false,
            ),
        )
        assertTrue(
            HomeQuickPipeline.shouldTriggerAutoDownload(
                autoDownloadArmed = true,
                armedKey = "false|url1",
                activeParsedKey = "false|url1",
                loading = false,
                sizeLoading = false,
                canDownload = true,
                searchMode = false,
            ),
        )
        assertTrue(
            HomeQuickPipeline.shouldTriggerAutoDownload(
                autoDownloadArmed = true,
                armedKey = null,
                activeParsedKey = "false|url1",
                loading = false,
                sizeLoading = false,
                canDownload = true,
                searchMode = false,
            ),
        )
    }

    @Test fun footersHonorHomeCheersDistinctCyclingAndContainNoMiddleDot() {
        assertEquals("哔哩哔哩(  °-  °)つロ干杯~", PageFooters.HOME_CHEERS_TEXT)
        assertFalse(PageFooters.HOME_CHEERS_TEXT.contains('·'))

        val rng = Random(7)
        for (current in PageFooters.queueTips.indices) {
            assertNotEquals(current, PageFooters.nextDistinctIndex(current, PageFooters.queueTips.size, rng))
        }
        for (current in PageFooters.queueKaomojis.indices) {
            assertNotEquals(current, PageFooters.nextDistinctIndex(current, PageFooters.queueKaomojis.size, rng))
        }
        for (tip in PageFooters.queueTips) {
            assertFalse("Queue tip should not contain middle dot: $tip", tip.contains('·'))
        }
        for (face in PageFooters.queueKaomojis) {
            assertFalse("Queue kaomoji should not contain middle dot: $face", face.contains('·'))
            assertFalse("Queue kaomoji should not contain 干杯: $face", face.contains("干杯"))
        }
        for (face in PageFooters.completedKaomojis) {
            assertFalse("Completed kaomoji should not contain middle dot: $face", face.contains('·'))
        }
        val companion = PageFooters.completedCompanionLabel(12)
        assertEquals("已帮你保存 12 个文件", companion)
        assertFalse(companion.contains('·'))
    }
}
