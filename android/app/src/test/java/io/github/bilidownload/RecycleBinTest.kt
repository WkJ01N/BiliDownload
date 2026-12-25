package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecycleBinTest {
    private fun item(id: String, title: String, netease: Boolean = false) = MediaItem(
        id = id,
        title = title,
        partTitle = "",
        kind = "video",
        aid = 1L,
        bvid = "BV1xx411c7mD",
        cid = 1L,
        episodeId = 0L,
        index = 1,
        netease = if (netease) NeteaseSong(123L, "歌手", "专辑") else null,
    )

    private fun entry(id: String, title: String, uri: String?, netease: Boolean = false) = DownloadEntry(
        id = id,
        item = item(id, title, netease),
        quality = 80,
        state = "Completed",
        progress = 1f,
        message = "下载完成",
        uri = uri,
    )

    @Test
    fun normalizeAndExpirationRespectDisabledAndCustomBounds() {
        assertEquals(0, RecycleBinPolicy.normalizeDays(-10))
        assertEquals(0, RecycleBinPolicy.normalizeDays(0))
        assertEquals(1, RecycleBinPolicy.normalizeDays(1))
        assertEquals(3650, RecycleBinPolicy.normalizeDays(9999))

        val now = 1_700_000_000_000L
        assertFalse(RecycleBinPolicy.isExpired(now - 90L * RecycleBinPolicy.DAY_MS, 0, now))
        assertNull(RecycleBinPolicy.remainingDays(now - RecycleBinPolicy.DAY_MS, 0, now))

        assertFalse(RecycleBinPolicy.isExpired(now - 6L * RecycleBinPolicy.DAY_MS, 7, now))
        assertEquals(1, RecycleBinPolicy.remainingDays(now - 6L * RecycleBinPolicy.DAY_MS, 7, now))
        assertTrue(RecycleBinPolicy.isExpired(now - 7L * RecycleBinPolicy.DAY_MS, 7, now))
        assertEquals(0, RecycleBinPolicy.remainingDays(now - 8L * RecycleBinPolicy.DAY_MS, 7, now))
    }

    @Test
    fun batchActionSwitchesToRedownloadMissingWheneverAnySelectedEntryIsDeleted() {
        val ok = entry("1", "正常视频", "content://media/1")
        val missing = entry("2", "缺失视频", "content://media/2")
        val states = mapOf(
            "content://media/1" to CompletedFileState.Available,
            "content://media/2" to CompletedFileState.Missing,
        )

        assertEquals(CompletedBatchPrimaryAction.Share, RecycleBinPolicy.resolveCompletedBatchAction(listOf(ok), states))
        assertEquals(CompletedBatchPrimaryAction.RedownloadMissing, RecycleBinPolicy.resolveCompletedBatchAction(listOf(missing), states))
        assertEquals(CompletedBatchPrimaryAction.RedownloadMissing, RecycleBinPolicy.resolveCompletedBatchAction(listOf(ok, missing), states))
    }

    @Test
    fun recycleBinSearchSupportsQueryPlatformFileStatusAndSorting() {
        val search = RecycleBinSearch()
        val older = RecycledEntry(entry("a", "B 站教程", "content://media/a"), deletedAtMs = 1_000L)
        val newer = RecycledEntry(entry("b", "网易云单曲", "content://media/b", netease = true), deletedAtMs = 2_000L)
        val states = mapOf(
            "content://media/a" to CompletedFileState.Available,
            "content://media/b" to CompletedFileState.Missing,
        )

        val defaultSorted = search.filter(listOf(older, newer), "", RecycleBinFilterState(), states)
        assertEquals(listOf("b", "a"), defaultSorted.map { it.entry.id })

        val oldestFirst = search.filter(
            listOf(older, newer),
            "",
            RecycleBinFilterState(sortOrder = RecycleBinSortOrder.DeletedOldest),
            states,
        )
        assertEquals(listOf("a", "b"), oldestFirst.map { it.entry.id })

        val missingOnly = search.filter(
            listOf(older, newer),
            "",
            RecycleBinFilterState(fileFilter = CompletedFileFilter.Missing),
            states,
        )
        assertEquals(listOf("b"), missingOnly.map { it.entry.id })

        val byQuery = search.filter(listOf(older, newer), "教程", RecycleBinFilterState(), states)
        assertEquals(listOf("a"), byQuery.map { it.entry.id })
    }
}
