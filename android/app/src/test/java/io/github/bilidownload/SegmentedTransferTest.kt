package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentedTransferTest {
    @Test
    fun segmentCoordinatorSplitsUniformlyAndWorkSteals() {
        val total = 10L * 1024L * 1024L
        val coord = SegmentCoordinator.createUniform(total, 2)
        assertEquals(0L, coord.completedBytes())
        assertFalse(coord.isAllCompleted())

        val s1 = coord.claimOrSteal()
        val s2 = coord.claimOrSteal()
        assertNotNull(s1)
        assertNotNull(s2)
        assertEquals(0L, s1!!.start)
        assertEquals(total - 1L, s2!!.end)
        assertEquals(s1.end + 1L, s2.start)

        // Work-stealing splits largest remaining segment (>= 2 MiB)
        val s3 = coord.claimOrSteal()
        assertNotNull(s3)
        assertTrue(s3!!.remaining >= 2L * 1024L * 1024L)

        for (seg in listOf(s1, s2, s3)) {
            while (true) {
                val (cur, end) = coord.snapshotBounds(seg)
                if (cur > end) break
                val step = minOf(512L * 1024L, end - cur + 1L).toInt()
                coord.advance(seg, step)
            }
            coord.release(seg)
        }

        assertEquals(total, coord.completedBytes())
        assertTrue(coord.isAllCompleted())
        assertNull(coord.claimOrSteal())
    }

    @Test
    fun segmentCoordinatorSkipsStealBelowThreshold() {
        val total = 3L * 1024L * 1024L
        val coord = SegmentCoordinator.createUniform(total, 2)
        assertNotNull(coord.claimOrSteal())
        assertNotNull(coord.claimOrSteal())
        assertNull(coord.claimOrSteal())
    }

    @Test
    fun slowStallDetectorTripsOnlyWhenSustainedSlowAndUnthrottled() {
        var now = 1_000L
        val detector = SlowStallDetector(clockMs = { now }, minBytesPerSecond = 150L * 1024L, windowMs = 10_000L)

        now += 15_000L
        assertFalse(detector.recordAndCheckStalled(10_000L, hasSpeedLimit = true, hasAlternativeMirror = true))

        now += 15_000L
        assertFalse(detector.recordAndCheckStalled(10_000L, hasSpeedLimit = false, hasAlternativeMirror = false))

        now += 10_000L
        assertFalse(detector.recordAndCheckStalled(5L * 1024L * 1024L, hasSpeedLimit = false, hasAlternativeMirror = true))

        now += 10_500L
        assertTrue(detector.recordAndCheckStalled(100L * 1024L, hasSpeedLimit = false, hasAlternativeMirror = true))
    }

    @Test
    fun slowBiliHostDemotedBehindHealthyMirror() {
        clearSlowBiliHosts()
        val slow = "https://upos-sz-mirrorcos.bilivideo.com/upgcxcode/a.m4s"
        val healthy = "https://upos-sz-mirrorali.bilivideo.com/upgcxcode/a.m4s"
        try {
            reportSlowBiliHost(java.net.URI(slow))
            assertTrue(isSlowBiliHost("upos-sz-mirrorcos.bilivideo.com"))
            assertFalse(isSlowBiliHost("upos-sz-mirrorali.bilivideo.com"))

            val ordered = prioritizeBiliMediaUrls(slow, listOf(healthy))
            assertEquals(healthy, ordered.first())
            assertTrue(ordered.indexOf(slow) > 0)
        } finally {
            clearSlowBiliHosts()
        }
    }

    @Test
    fun queueAndRecycleBinSortByFileSize() {
        val item1 = MediaItem("v1", "小", "", "video", 1L, "BV1", 1L, 0L, 1)
        val item2 = MediaItem("v2", "大", "", "video", 2L, "BV2", 2L, 0L, 1)
        val item3 = MediaItem("v3", "未知", "", "video", 3L, "BV3", 3L, 0L, 1)
        val e1 = DownloadEntry("1", item1, 80, state = "Completed", progress = 1f, uri = "u1", fileSizeBytes = 5_000_000L)
        val e2 = DownloadEntry("2", item2, 80, state = "Completed", progress = 1f, uri = "u2", fileSizeBytes = 50_000_000L)
        val e3 = DownloadEntry("3", item3, 80, state = "Completed", progress = 1f, uri = "u3", fileSizeBytes = null)

        val search = QueueSearch()
        val desc = search.filter(listOf(e1, e2, e3), "", QueueFilterState(sortOrder = QueueSortOrder.SizeDesc))
        assertEquals(listOf("2", "1", "3"), desc.map { it.id })

        val asc = search.filter(listOf(e1, e2, e3), "", QueueFilterState(sortOrder = QueueSortOrder.SizeAsc))
        assertEquals(listOf("1", "2", "3"), asc.map { it.id })

        val binSearch = RecycleBinSearch()
        val bin = listOf(RecycledEntry(e1, 100L), RecycledEntry(e2, 200L), RecycledEntry(e3, 300L))
        assertEquals(
            listOf("2", "1", "3"),
            binSearch.filter(bin, "", RecycleBinFilterState(sortOrder = RecycleBinSortOrder.SizeDesc)).map { it.entry.id },
        )
        assertEquals(
            listOf("1", "2", "3"),
            binSearch.filter(bin, "", RecycleBinFilterState(sortOrder = RecycleBinSortOrder.SizeAsc)).map { it.entry.id },
        )
    }
}
