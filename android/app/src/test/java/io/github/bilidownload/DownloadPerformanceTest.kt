package io.github.bilidownload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadPerformanceTest {
    @Test
    fun speedAndEtaUseBinaryUnitsAndOnlyAvailableEstimates() {
        assertEquals("4.2 MB/s · 剩余 12s", DownloadTelemetry(4.2 * 1_048_576, 12).format())
        assertEquals("1.0 KB/s · 剩余 2m 5s", DownloadTelemetry(1024.0, 125).format())
        assertEquals("1.0 GB/s · 剩余 1h 2m", DownloadTelemetry(1_073_741_824.0, 3720).format())
        assertEquals("512 B/s", DownloadTelemetry(512.0, null).format())
        assertEquals("0 B/s", DownloadTelemetry(0.0, 42).format())
    }

    @Test
    fun speedSmoothsDeltasDropsStaleRateAndClearsOnFinish() {
        var now = 0L
        val emitted = mutableListOf<DownloadTelemetry?>()
        val transfer = DownloadTransfer({ 0 }, { emitted.add(it) }, { now })
        transfer.report(0, 6144)
        now = 500
        transfer.report(1024, 5120)
        now = 1000
        transfer.report(1024, 4096)
        assertEquals(DownloadTelemetry(2048.0, 2), emitted.last())

        now = 1100
        transfer.report(1024, null)
        assertEquals(2, emitted.size)
        now = 1500
        transfer.refresh()
        assertEquals(DownloadTelemetry(2048.0, null), emitted.last())
        repeat(5) { now += 1000; transfer.refresh() }
        assertEquals(DownloadTelemetry(0.0, null), emitted.last())

        transfer.finish()
        assertNull(emitted.last())
    }

    @Test
    fun loweringTheLimitDiscardsCreditEarnedAtTheHigherRate() = runBlocking {
        var now = 0L
        var limit = 4
        val throttle = DownloadThrottle({ limit }, { now }, { now += it })
        now += 250
        throttle.pace(1)
        limit = 1
        throttle.pace(256)
        assertEquals(500L, now)
    }

    @Test
    fun throttlePacesSmallReadsAndAppliesLiveLimitChanges() = runBlocking {
        var now = 0L
        var limit = 2
        val throttle = DownloadThrottle({ limit }, { now }, { now += it })
        assertEquals(512, throttle.readSize(65_536))
        throttle.pace(1024)
        assertEquals(500L, now)

        limit = 0
        assertEquals(65_536, throttle.readSize(65_536))
        throttle.pace(65_536)
        assertEquals(500L, now)

        limit = 1
        assertEquals(256, throttle.readSize(65_536))
        throttle.pace(1024)
        assertEquals(1500L, now)
    }

    @Test
    fun settingsReloadFromNamedValuesAndOldSettingsUseDefaults() {
        val saved = mutableMapOf("unrelated-setting" to 7)
        fun read() = DownloadPerformanceSettings.load { key, fallback -> saved[key] ?: fallback }

        assertEquals(DownloadPerformanceSettings(2, 0), read())
        DownloadPerformanceSettings(4, 1536).save { key, value -> saved[key] = value }
        assertEquals(DownloadPerformanceSettings(4, 1536), read())
        assertEquals(7, saved["unrelated-setting"])
        saved["concurrentDownloads"] = 9
        saved["taskSpeedLimitKbPerSecond"] = -11
        assertEquals(DownloadPerformanceSettings(4, 0), read())
    }

    @Test
    fun concurrencyChangesAdmitWaitingJobsAndDrainOnShrink() = runBlocking {
        val limit = DownloadSlots(1)
        val runOrder = mutableListOf<Int>()
        val ends = List(4) { CompletableDeferred<Unit>() }
        val jobs = ends.mapIndexed { index, end ->
            launch(start = CoroutineStart.UNDISPATCHED) {
                limit.withPermit {
                    runOrder.add(index)
                    end.await()
                }
            }
        }
        assertEquals(listOf(0), runOrder)
        jobs[1].cancelAndJoin()
        limit.resize(2)
        yield()
        assertEquals(listOf(0, 2), runOrder)

        limit.resize(1)
        ends[0].complete(Unit)
        jobs[0].join()
        assertEquals(listOf(0, 2), runOrder)

        ends[2].complete(Unit)
        jobs[2].join()
        yield()
        assertEquals(listOf(0, 2, 3), runOrder)
        ends[3].complete(Unit)
        jobs[3].join()
    }
}
