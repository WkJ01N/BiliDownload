package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeQuickCloseTest {
    private val batch = HomeResultBatch("false|https://b23.tv/first", revision = 1)

    @Test fun successfulAndAlreadyQueuedDownloadsMarkTheCurrentBatch() {
        for (added in listOf(0, 2)) {
            val result = DownloadActions.BatchResult(added, failed = 0)
            assertEquals(batch.key, batch.acceptedKey(batch.copy(), result))
        }
    }

    @Test fun partialAndCompleteFailuresDoNotUnlockQuickClose() {
        for (added in listOf(0, 1)) {
            assertNull(batch.acceptedKey(batch, DownloadActions.BatchResult(added, failed = 1)))
        }
    }

    @Test fun lateCompletionCannotMarkClearedReplacedOrRefreshedResults() {
        val success = DownloadActions.BatchResult(added = 1, failed = 0)
        assertNull(batch.acceptedKey(null, success))
        assertNull(batch.acceptedKey(batch.copy(key = "false|https://b23.tv/other"), success))
        assertNull(batch.acceptedKey(batch.copy(revision = 2), success))
    }
}
