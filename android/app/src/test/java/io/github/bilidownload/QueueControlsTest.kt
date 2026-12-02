package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueControlsTest {
    @Test
    fun searchMatchesTitleArtistPartAndFileNamesAcrossTerms() {
        val song = task("song", title = "ALPHA 夜曲")
        val netease = song.copy(
            item = song.item.copy(partTitle = "现场版", netease = NeteaseSong(9, artist = "周杰伦")),
            outputFileName = "draft.flac",
            finalFileName = "LIVE 2026.flac",
            audioOutput = AudioOutput(AudioTrack("audio", "FLAC", 0, "", 2, 2.0, false, null, null,
                tags = MusicTags("补充曲名", "合唱歌手"))),
        )
        val legacy = task("legacy").copy(uri = "content://com.android.externalstorage.documents/document/primary%3AMusic%2F%E6%97%A7%E6%AD%8C.mp3")
        val rows = listOf(netease, legacy)
        val search = QueueSearch()

        assertEquals(listOf(netease), search.filter(rows, " ＡＬＰＨＡ　杰伦\t2026 ", QueuePlatform.All))
        assertEquals(listOf(netease), search.filter(rows, "现场 draft", QueuePlatform.Netease))
        assertEquals(listOf(netease), search.filter(rows, "补充 合唱", QueuePlatform.All))
        assertEquals(listOf(legacy), search.filter(rows, "旧歌.MP3", QueuePlatform.All))
        assertEquals(emptyList<DownloadEntry>(), search.filter(rows, "alpha 缺少", QueuePlatform.All))
        assertEquals(rows, search.filter(rows, "　", QueuePlatform.All))

        val renamed = netease.copy(finalFileName = "other.flac")
        assertEquals(emptyList<DownloadEntry>(), search.filter(listOf(renamed, legacy), "live", QueuePlatform.All))
    }

    @Test
    fun platformFilterIncludesYoutubeMusicAndCombinesWithSearch() {
        val bili = task("bili", title = "不同标题")
        val youtube = task("video").let { it.copy(item = it.item.copy(youtubeId = "yt")) }
        val youtubeMusic = task("music").let { it.copy(item = it.item.copy(youtubeId = "ym", music = true)) }
        val netease = task("netease").let { it.copy(item = it.item.copy(netease = NeteaseSong(1))) }
        val x = task("x").let {
            it.copy(item = it.item.copy(x = XContent("123", "handle", "a", "image", ".jpg", null, emptyList(), false, 0.0)))
        }
        val rows = listOf(bili, youtube, youtubeMusic, netease, x)
        val search = QueueSearch()
        assertEquals(listOf(bili), search.filter(rows, "", QueuePlatform.Bilibili))
        assertEquals(listOf(youtube, youtubeMusic), search.filter(rows, "", QueuePlatform.YouTube))
        assertEquals(listOf(netease), search.filter(rows, "netease", QueuePlatform.Netease))
        assertEquals(listOf(x), search.filter(rows, "x", QueuePlatform.X))
        assertEquals(emptyList<DownloadEntry>(), search.filter(rows, "netease", QueuePlatform.YouTube))
    }

    @Test
    fun batchesSelectOnlyEligibleCurrentStatesAndPreserveDownloadedFiles() {
        val rows = listOf("Queued", "Downloading", "Merging", "Paused", "Failed", "Canceled", "Completed").map { state ->
            task(state, state = state).copy(uri = "content://test/$state.mp4", finalFileName = "$state.mp4", progress = .4f)
        }
        val pause = QueueBatchAction.Pause
        assertEquals(listOf("Queued", "Downloading", "Merging"), pause.targets(rows).map { it.id })
        assertEquals("Paused", pause.replacement(rows[1])?.state)
        assertEquals(.4f, pause.replacement(rows[1])?.progress)
        assertEquals(listOf("Paused"), QueueBatchAction.Continue.targets(rows).map { it.id })
        assertEquals(listOf("Failed"), QueueBatchAction.Retry.targets(rows).map { it.id })
        val failed = rows[4].copy(failureKind = "TrackChanged")
        assertEquals(failed.copy(state = "Queued", message = "等待下载", failureKind = null),
            QueueBatchAction.Retry.replacement(failed))
        assertEquals(emptyList<DownloadEntry>(), QueueBatchAction.Retry.targets(rows, setOf("Paused", "Completed")))
        assertEquals(listOf("Canceled"), QueueBatchAction.ClearCanceled.targets(rows).map { it.id })
        val completed = QueueBatchAction.ClearCompleted.targets(rows).single()
        assertEquals("content://test/Completed.mp4", completed.uri)
        assertNull(QueueBatchAction.ClearCompleted.replacement(completed))
    }

    private fun task(id: String, title: String = id, state: String = "Queued") = DownloadEntry(
        id, MediaItem(id, title, "", "video", 1, "BV", 1, 0, 1), 80, state = state,
    )
}
