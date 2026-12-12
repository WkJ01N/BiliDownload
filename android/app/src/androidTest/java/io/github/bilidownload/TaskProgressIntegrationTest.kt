package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.UUID

class TaskProgressIntegrationTest {
    @Test fun progressReusesTheQueueAndBatchPauseKeepsTheLatestValue() {
        val store = BiliApplication.store
        val id = UUID.randomUUID().toString()
        val item = MediaItem(id, "进度测试", "", "video", 0, "", 0, 0, 1)
        val queued = DownloadEntry(id, item, 80, runGeneration = 1)
        store.put(queued)
        try {
            val running = requireNotNull(store.updateProgress(id, 1, "Downloading", 0f, "下载视频"))
            val queue = store.entries.value
            val row = requireNotNull(store.progressFor(running))
            repeat(750) { tick ->
                store.updateProgress(id, 1, "Downloading", tick / 1000f, "下载视频")
            }
            assertSame(queue, store.entries.value)
            assertSame(row.value, store.get(id))
            assertEquals(74, row.value.progress.progressPercent())
            assertNull(store.updateProgress(id, 1, "Downloading", .7499f, "下载视频"))
            store.updateProgress(id, 1, "Downloading", null, "下载音频")
            assertSame(queue, store.entries.value)
            assertEquals("下载音频", row.value.message)

            store.applyBatch(QueueBatchAction.Pause, setOf(id))
            val paused = store.entries.value.single { it.id == id }
            assertEquals("Paused", paused.state)
            assertEquals(row.value.progress, paused.progress)
            assertNull(store.progressFor(running))
            store.applyBatch(QueueBatchAction.Continue, setOf(id))
            assertNull(store.updateProgress(id, 1, "Downloading", .95f, "旧任务"))
            assertEquals("Queued", store.get(id)?.state)
        } finally {
            store.pause(id, canceled = true, generation = null)?.let { store.delete(it) }
        }
    }
}
