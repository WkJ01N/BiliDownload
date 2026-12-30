package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class DownloadProgressTest {
    private val row = DownloadEntry(
        "task", MediaItem("video", "视频", "", "video", 1, "", 1, 0, 1), 80,
        state = "Downloading", progress = .121f, message = "下载视频", runGeneration = 3,
    )

    @Test fun onlyVisibleChangesAdvanceTheCurrentRun() {
        assertNull(row.progressUpdate(3, "Downloading", .129f, "下载视频"))
        assertNull(row.progressUpdate(3, "Downloading", null, "下载视频"))
        assertNull(row.progressUpdate(2, "Downloading", .50f, "旧进度"))
        assertNull(row.copy(state = "Paused").progressUpdate(3, "Downloading", .5f, "下载视频"))
        assertEquals(.14f, row.progressUpdate(3, "Downloading", .14f, "下载视频")?.progress)
        val audio = requireNotNull(row.progressUpdate(3, "Downloading", null, "下载音频"))
        assertEquals(row.progress, audio.progress)
        assertEquals("下载音频", audio.message)
        assertEquals("Merging", row.progressUpdate(3, "Merging", .121f, "下载视频")?.state)
        val failed = row.progressUpdate(3, "Failed", null, "附件已更改", "TrackChanged")
        assertEquals("TrackChanged", failed?.failureKind)
        assertEquals(100, 1.25f.progressPercent())
        assertEquals(0, (-.11f).progressPercent())
    }

    @Test fun progressOnlyChangesTheRunningRowAndBatchPauseUsesItsLatestValue() {
        val live = TaskProgress()
        val other = row.copy(id = "other")
        val rows = listOf(row, other)
        assertSame(rows, live.snapshot(rows))
        live.replace(row)
        live.replace(other)
        val stream = requireNotNull(live.observe(row))
        repeat(50) { live.replace(row.copy(progress = (it + 25) / 100f)) }
        assertSame(stream, live.observe(row))
        assertEquals(.74f, stream.value.progress)
        assertSame(other, live[other.id])
        assertEquals(.121f, rows.first().progress)
        val paused = QueueBatchAction.Pause.replacement(live.snapshot(rows).first())
        assertEquals(.74f, paused?.progress)
        live.replace(requireNotNull(paused))
        assertNull(live.observe(row))
        assertNull(live[row.id])
        val restarted = row.copy(runGeneration = 4, progress = 0f)
        live.replace(restarted)
        assertNull(live.observe(row))
        assertSame(restarted, live.observe(restarted)?.value)
        live.replace(restarted.copy(state = "Merging"))
        assertNull(live.observe(restarted))
        live.remove(row.id)
        live.remove(other.id)
        assertSame(rows, live.snapshot(rows))
    }

    @Test fun notificationsCoalesceToTheLatestPercentAndFlushEvenIfTheTransferStalls() {
        var now = 0L
        val emitted = mutableListOf<DownloadEntry>()
        val notifications = DownloadNotifications({ emitted.add(it) }, { now })
        notifications.offer(row)
        for (percent in 13..21) {
            now += 100
            notifications.offer(row.copy(progress = percent / 100f))
        }
        now = 999
        notifications.flush()
        assertEquals(listOf(row), emitted)
        now = 1000
        notifications.flush()
        assertEquals(listOf(12, 21), emitted.map { it.progress.progressPercent() })
        now = 2100
        notifications.offer(row.copy(progress = .219f))
        notifications.flush()
        assertEquals(2, emitted.size)
    }

    @Test fun phaseChangesAndFailuresAreImmediateAndDiscardStaleNotifications() {
        for (state in listOf("Merging", "Completed", "Failed", "Paused", "Canceled")) {
            val emitted = mutableListOf<DownloadEntry>()
            var now = 0L
            val notifications = DownloadNotifications({ emitted.add(it) }, { now })
            notifications.offer(row)
            notifications.offer(row.copy(progress = .24f))
            val audio = row.copy(message = "下载音频")
            notifications.offer(audio)
            notifications.offer(audio.copy(progress = .50f))
            val terminal = audio.copy(state = state)
            notifications.offer(terminal)
            assertEquals(listOf(row, audio, terminal), emitted)
            now = 2000
            notifications.flush()
            assertEquals(3, emitted.size)
        }
    }

    @Test fun compositeDashProgressWeightsVideoAndNeverJumpsBackwards() {
        // Video probing, small 5 MB audio already done -> ~4.8% with 105 MB estimate, ~8.3% without estimate (never 50%).
        val withEst = computeCompositeDownloadProgress(
            received = longArrayOf(0L, 5_000_000L),
            total = longArrayOf(0L, 5_000_000L),
            fraction = floatArrayOf(0f, 1f),
            videoPartCount = 1,
            estimatedTotalBytes = 105_000_000L,
        )
        assertEquals(5f / 105f, withEst, 0.005f)

        val noEst = computeCompositeDownloadProgress(
            received = longArrayOf(0L, 5_000_000L),
            total = longArrayOf(0L, 5_000_000L),
            fraction = floatArrayOf(0f, 1f),
            videoPartCount = 1,
            estimatedTotalBytes = null,
        )
        assertEquals(1f / 12f, noEst, 0.005f)

        // Monotonicity when real video total exceeds an underestimate.
        val p1 = computeCompositeDownloadProgress(
            received = longArrayOf(0L, 5_000_000L),
            total = longArrayOf(0L, 5_000_000L),
            fraction = floatArrayOf(0f, 1f),
            videoPartCount = 1,
            estimatedTotalBytes = 50_000_000L,
            previousProgress = 0f,
        )
        val p2 = computeCompositeDownloadProgress(
            received = longArrayOf(0L, 5_000_000L),
            total = longArrayOf(100_000_000L, 5_000_000L),
            fraction = floatArrayOf(0f, 1f),
            videoPartCount = 1,
            estimatedTotalBytes = 50_000_000L,
            previousProgress = p1,
        )
        assertEquals(p1, p2, 0.0001f)

        val p3 = computeCompositeDownloadProgress(
            received = longArrayOf(50_000_000L, 5_000_000L),
            total = longArrayOf(100_000_000L, 5_000_000L),
            fraction = floatArrayOf(0.5f, 1f),
            videoPartCount = 1,
            estimatedTotalBytes = 50_000_000L,
            previousProgress = p2,
        )
        assertEquals(55f / 105f, p3, 0.001f)
    }

    @Test fun ffmpegProgressParserTracksDurationOutTimeAndProgressEnd() {
        val values = mutableListOf<Float>()
        val parser = FfmpegProgressParser { values += it }
        parser.onLine("  Duration: 00:02:00.00, start: 0.000000, bitrate: 1000 kb/s")
        parser.onLine("out_time_us=N/A")
        parser.onLine("out_time_us=30000000")
        parser.onLine("out_time_us=15000000")
        parser.onLine("out_time=00:01:00.000000")
        parser.onLine("size=     256kB time=00:01:30.00 bitrate= 128.0kbits/s speed=42.0x")
        parser.onLine("progress=end")
        parser.onLine("progress=end")
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1.0f), values)
        assertEquals(25 * 3600.0 + 30 * 60.0 + 10.5, requireNotNull(FfmpegProgressParser.parseClockSeconds("25:30:10.50")), 0.001)
    }
}
