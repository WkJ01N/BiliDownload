package io.github.bilidownload

import com.google.gson.Gson
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class DownloadLifecycleTest {
    @Test fun cacheCleanupStaysInTheSelectedTask() {
        val root = Files.createTempDirectory("queue-cache").toFile()
        try {
            val keep = root.resolve("other").apply { mkdir() }.resolve("partial").apply { writeText("keep") }
            val id = java.util.UUID.randomUUID().toString()
            val task = requireNotNull(taskCacheDirectory(root, id)).apply { mkdir() }
            task.resolve("track.part").writeText("remove")
            for (bad in listOf("", ".", "..", "other", "$id/../other", "../$id")) {
                assertNull(taskCacheDirectory(root, bad))
                discardTaskCache(root, bad)
            }
            assertTrue(task.exists())
            discardTaskCache(root, id)
            discardTaskCache(root, id)
            assertFalse(task.exists())
            assertEquals("keep", keep.readText())
        } finally { root.deleteRecursively() }
    }

    private val media = MediaItem("video", "title", "", "video", 1, "", 0, 0, 1)
    private val entry = DownloadEntry("download", media, 80)

    @Test fun rejectedSingleStartRollsBackOrFailsWithoutLeavingQueued() {
        val old = entry.copy(state = "Completed", uri = "content://old", finalFileName = "movie.mp4")
        for (previous in listOf(null, old, entry.copy(state = "Paused"), entry.copy(state = "Failed"))) {
            val admission = Admission(entry.queuedAgain(), previous)
            var current = admission.queued
            val failures = scheduleAdmissions(listOf(admission), { throw SecurityException() }) {
                current = requireNotNull(it.single().rollback(current))
            }
            assertEquals(1, failures)
            assertEquals(previous?.state ?: "Failed", current.state)
            assertEquals(previous?.uri, current.uri)
            assertEquals(previous?.finalFileName, current.finalFileName)
        }
    }

    @Test fun staleCallbacksAndRollbackCannotOverwriteResumedOrCanceledTask() {
        val old = entry.queuedAgain()
        val paused = old.copy(state = "Paused")
        val resumed = paused.queuedAgain()
        val canceled = resumed.copy(state = "Canceled")
        assertTrue(old.activeRun(old.runGeneration))
        assertFalse(paused.activeRun(old.runGeneration))
        assertFalse(resumed.activeRun(old.runGeneration))
        assertFalse(canceled.activeRun(resumed.runGeneration))
        val admission = Admission(old)
        listOf(null, paused, resumed, canceled, old.copy(state = "Downloading")).forEach {
            assertNull(admission.rollback(it))
        }
    }

    @Test fun removalRequiresTheConfirmedGenerationAndUriEvenAfterStopping() {
        val active = entry.queuedAgain()
        val completed = active.copy(state = "Completed", uri = "content://first")
        assertTrue(completed.canRemoveAfterStop(completed))
        assertTrue(active.copy(state = "Canceled").canRemoveAfterStop(active))
        assertFalse(completed.canRemoveAfterStop(active))
        assertFalse(completed.copy(uri = "content://other").canRemoveAfterStop(completed))
        assertFalse(completed.queuedAgain().copy(state = "Completed").canRemoveAfterStop(completed))
        assertFalse(active.queuedAgain().copy(state = "Canceled").canRemoveAfterStop(active))
    }

    @Test fun batchCountsOnlyNewTasksAndRejectsDependentOfFailedStart() {
        val added = newAdmissions(listOf(entry), listOf(entry.copy(id = "duplicate"),
            entry.copy(id = "new", quality = 64), entry.copy(id = "duplicate2", quality = 64)))
        val parent = added.single()
        assertEquals("new", parent.queued.id)
        val child = Admission(entry.copy(id = "document", xDestination = XDestination(true, null, listOf("new"))))
        val attempted = mutableListOf<String>()
        val rejected = mutableListOf<Admission>()
        val total = scheduleAdmissions(listOf(child, parent), { attempted += it.id; error("rejected") }, { rejected += it })
        assertEquals(2, total)
        assertEquals(listOf("new"), attempted)
        assertEquals(listOf(parent, child), rejected)
    }

    @Test fun groupedDocumentFollowsRealAttachmentIdsAfterBatchDeduplication() {
        val destination = XDestination(true, null)
        val image = XContent("post", "a", "img", "image", ".jpg", null, emptyList(), false, 0.0)
        val existing = entry.copy(item = media.copy(id = "image", x = image), xDestination = destination)
        val fresh = existing.copy(id = "new", item = media.copy(id = "video", x = image.copy(attachment = "img2")))
        val body = image.copy(attachment = null, kind = "text", extension = ".md",
            document = XDocument("a", "a", "post", "", "", null, false))
        val document = entry.copy(id = "text", item = media.copy(id = "text", x = body), xDestination = destination)
        val result = newAdmissions(listOf(existing), listOf(document, existing.copy(id = "duplicate"), fresh))
        assertEquals(listOf("new", "text"), result.map { it.queued.id })
        assertEquals(listOf(existing.id, fresh.id), result.last().queued.xDestination?.dependencies)
    }

    @Test fun failedCompletionCanBeRecoveredAfterRestartWithoutRepublishing() {
        val directory = Files.createTempDirectory("publication").toFile()
        try {
            val completed = entry.copy(state = "Completed", uri = "content://media/123", finalFileName = "movie.mp4")
            val failed = PublicationJournal(directory, Gson()).record(completed) { error("SQLite full") }
            assertFalse(failed.committed)
            assertTrue(failed.entry.publicationPending)
            assertEquals(completed.uri, failed.entry.uri)
            assertTrue(failed.entry.message.contains("记录写入失败"))
            val reopened = PublicationJournal(directory, Gson())
            assertEquals(completed, reopened.pending().single())
            val saved = reopened.commit(reopened.pending().single(), true) { assertEquals(completed, it) }
            assertTrue(saved.committed)
            assertFalse(saved.entry.publicationPending)
            assertTrue(reopened.pending().isEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun unavailableJournalAndDatabaseReportBothFailuresAndKeepUri() {
        val blocked = Files.createTempFile("unavailable", ".file").toFile()
        try {
            val completed = entry.copy(state = "Completed", uri = "content://media/100")
            val failed = PublicationJournal(blocked, Gson()).record(completed) { error("SQLite full") }
            assertFalse(failed.committed)
            assertTrue(failed.entry.publicationPending)
            assertEquals(completed.uri, failed.entry.uri)
            assertTrue(failed.entry.message.contains("恢复信息写入失败"))
        } finally { blocked.delete() }
    }

    @Test fun canceledWaiterDoesNotReleaseAnotherRunsLockOrLeakSlots(): Unit = runBlocking {
        val locks = DownloadLocks()
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { locks.withLock("one") { release.await() } }
        val canceled = launch(start = CoroutineStart.UNDISPATCHED) { locks.withLock("one") { fail() } }
        canceled.cancelAndJoin()
        assertEquals(1, locks.size)
        val next = async(start = CoroutineStart.UNDISPATCHED) { locks.withLock("one") { 42 } }
        assertFalse(next.isCompleted)
        locks.withLock("other") { assertEquals(2, locks.size) }
        release.complete(Unit)
        first.join()
        assertEquals(42, next.await())
        assertEquals(0, locks.size)
    }

    @Test fun foregroundNotificationSummaryHandlesSingleAndMultiTask() {
        assertNull(summarizeDownloadNotification(emptyList()))

        val queued = entry.copy(id = "q1", state = "Queued", progress = 0f, message = "等待下载")
        val singleQueued = requireNotNull(summarizeDownloadNotification(listOf(queued)))
        assertEquals("title", singleQueued.title)
        assertTrue(singleQueued.indeterminate)
        assertTrue(singleQueued.ongoing)
        assertEquals(queued, singleQueued.singleEntry)

        val d1 = entry.copy(
            id = "d1",
            item = media.copy(title = "视频一"),
            state = "Downloading",
            progress = 0.6f,
            message = "下载中 8.5 MB/s",
        )
        val d2 = entry.copy(
            id = "d2",
            item = media.copy(title = "视频二"),
            state = "Queued",
            progress = 0.2f,
            message = "等待下载",
        )
        val multi = requireNotNull(summarizeDownloadNotification(listOf(d1, d2)))
        assertEquals("正在下载 2 个任务（40%）", multi.title)
        assertEquals(40, multi.progressPercent)
        assertFalse(multi.indeterminate)
        assertTrue(multi.ongoing)
        assertNull(multi.singleEntry)
        assertTrue(multi.text.contains("视频一"))
    }
}
