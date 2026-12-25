package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun platformMultiSelectMatchesAnySelectedPlatformAndAllClearsRestriction() {
        val bili = task("bili")
        val youtube = task("youtube").let { it.copy(item = it.item.copy(youtubeId = "yt")) }
        val netease = task("netease").let { it.copy(item = it.item.copy(netease = NeteaseSong(1))) }
        val rows = listOf(bili, youtube, netease)
        val search = QueueSearch()
        val filter = QueueFilterState(platforms = setOf(QueuePlatform.Bilibili, QueuePlatform.Netease))

        assertEquals(listOf(bili, netease), search.filter(rows, "", filter))
        assertEquals(1, filter.activeFilterCount)
        assertFalse(filter.isDefault)
        val all = filter.copy(platforms = filter.platforms + QueuePlatform.All)
        assertEquals(rows, search.filter(rows, "", all))
        assertTrue(all.isDefault)
        assertEquals(rows, search.filter(rows, "", QueueFilterState()))
    }

    @Test
    fun mediaFilterRecognizesAudioMetadataExtensionsAndXArtifacts() {
        val audioExport = task("export").copy(
            audioOutput = AudioOutput(AudioTrack("audio", "AAC", 0, "", 2, 2.0, false, null, null)),
        )
        val netease = task("netease").let { it.copy(item = it.item.copy(netease = NeteaseSong(1))) }
        val youtubeMusic = task("music").let { it.copy(item = it.item.copy(music = true)) }
        val namedAudio = listOf("MP3", "m4a", "flac", "opus", "ogg", "wav").map { extension ->
            task(extension).copy(outputFileName = "track.$extension")
        }
        val legacyAudio = task("legacy").copy(uri = "content://media/audio/older.wav")
        val finalAudio = task("final").copy(finalFileName = "stored.M4A")
        val image = task("image").let {
            it.copy(item = it.item.copy(x = XContent("123", "handle", "photo", "image", ".jpg", null, emptyList(), false, 0.0)))
        }
        val document = task("document").let {
            it.copy(item = it.item.copy(x = XContent("456", "handle", null, "text", ".md", null, emptyList(), false, 0.0,
                document = XDocument("author", "handle", "text", "date", "url", null, false))))
        }
        val video = task("video").copy(finalFileName = "video.mp4")
        val gif = task("gif").let {
            it.copy(item = it.item.copy(x = XContent("789", "handle", "gif", "gif", ".gif", null, emptyList(), false, 1.0)))
        }
        val audio = listOf(audioExport, netease, youtubeMusic, legacyAudio, finalAudio) + namedAudio
        val rows = audio + listOf(image, document, video, gif)
        val search = QueueSearch()

        assertEquals(audio, search.filter(rows, "", QueueFilterState(mediaType = QueueMediaType.Audio)))
        assertEquals(listOf(image, document), search.filter(rows, "", QueueFilterState(mediaType = QueueMediaType.ImageAndDoc)))
        assertEquals(listOf(video, gif), search.filter(rows, "", QueueFilterState(mediaType = QueueMediaType.Video)))
    }

    @Test
    fun taskStateFilterGroupsActiveStatesAndKeepsInactiveStatesSeparate() {
        val active = listOf("Queued", "Downloading", "Merging").map { task(it, state = it) }
        val paused = task("paused", state = "Paused")
        val failed = task("failed", state = "Failed")
        val canceled = task("canceled", state = "Canceled")
        val rows = active + listOf(paused, failed, canceled)
        val search = QueueSearch()

        assertEquals(active, search.filter(rows, "", QueueFilterState(taskState = QueueTaskStateFilter.Active)))
        assertEquals(listOf(paused), search.filter(rows, "", QueueFilterState(taskState = QueueTaskStateFilter.Paused)))
        assertEquals(listOf(failed), search.filter(rows, "", QueueFilterState(taskState = QueueTaskStateFilter.Failed)))
        assertEquals(listOf(canceled), search.filter(rows, "", QueueFilterState(taskState = QueueTaskStateFilter.Canceled)))
    }

    @Test
    fun completedFileFilterUsesProbeAndMarksMissingLocations() {
        val available = task("available", state = "Completed").copy(uri = "content://test/available")
        val unknown = task("unknown", state = "Completed").copy(uri = "content://test/unknown")
        val unchecked = task("unchecked", state = "Completed").copy(uri = "content://test/unchecked")
        val moved = task("moved", state = "Completed").copy(uri = "content://test/moved")
        val noUri = task("noUri", state = "Completed")
        val blankUri = task("blankUri", state = "Completed").copy(uri = "  ")
        val rows = listOf(available, unknown, unchecked, moved, noUri, blankUri)
        val states = mapOf(
            available.uri to CompletedFileState.Available,
            unknown.uri to CompletedFileState.Unknown,
            moved.uri to CompletedFileState.Missing,
        )
        val search = QueueSearch()

        assertEquals(listOf(moved, noUri, blankUri), search.filter(rows, "", QueueFilterState(fileFilter = CompletedFileFilter.Missing), states))
        assertEquals(listOf(available, unknown, unchecked), search.filter(rows, "", QueueFilterState(fileFilter = CompletedFileFilter.Available), states))
    }

    @Test
    fun sortUsesStoreOrderOrNormalizedTitleWithStableTies() {
        val zulu = task("1", title = "Zulu")
        val firstAlpha = task("2", title = "ＡLPHA")
        val beta = task("3", title = "beta")
        val secondAlpha = task("4", title = "alpha")
        val rows = listOf(zulu, firstAlpha, beta, secondAlpha)
        val search = QueueSearch()

        assertEquals(rows, search.filter(rows, "", QueueFilterState(sortOrder = QueueSortOrder.Newest)))
        assertEquals(rows.reversed(), search.filter(rows, "", QueueFilterState(sortOrder = QueueSortOrder.Oldest)))
        assertEquals(listOf(firstAlpha, secondAlpha, beta, zulu), search.filter(rows, "", QueueFilterState(sortOrder = QueueSortOrder.TitleAsc)))
    }

    @Test
    fun newestAndOldestSortByTimestampEvenWhenStoreOrderWasScrambled() {
        val oldest = task("oldest", state = "Completed").copy(completedAtMs = 1_000L)
        val middle = task("middle", state = "Completed").copy(completedAtMs = 2_000L)
        val newest = task("newest", state = "Completed").copy(completedAtMs = 3_000L)
        val scrambled = listOf(middle, oldest, newest)
        val search = QueueSearch()

        assertEquals(listOf(newest, middle, oldest), search.filter(scrambled, "", QueueFilterState(sortOrder = QueueSortOrder.Newest)))
        assertEquals(listOf(oldest, middle, newest), search.filter(scrambled, "", QueueFilterState(sortOrder = QueueSortOrder.Oldest)))
    }

    @Test
    fun searchCombinesTermsPlatformsMediaStateAndSorting() {
        val bili = task("bili", title = "ＡLPHA", state = "Paused").copy(outputFileName = "live.m4a")
        val netease = bili.copy(id = "netease", item = bili.item.copy(netease = NeteaseSong(1)))
        val youtube = bili.copy(id = "youtube", item = bili.item.copy(youtubeId = "yt"))
        val video = bili.copy(id = "video", outputFileName = "live.mp4")
        val queued = bili.copy(id = "queued", state = "Queued")
        val otherFilename = bili.copy(id = "other", outputFileName = "studio.m4a")
        val filter = QueueFilterState(
            platforms = setOf(QueuePlatform.Bilibili, QueuePlatform.Netease),
            mediaType = QueueMediaType.Audio,
            taskState = QueueTaskStateFilter.Paused,
            sortOrder = QueueSortOrder.Oldest,
        )

        assertEquals(3, filter.activeFilterCount)
        assertTrue(filter.hasActiveFilters)
        assertFalse(filter.isDefault)
        val sortOnly = QueueFilterState(sortOrder = QueueSortOrder.SizeDesc)
        assertEquals(0, sortOnly.activeFilterCount)
        assertFalse(sortOnly.hasActiveFilters)
        assertFalse(sortOnly.isDefault)
        assertEquals(listOf(netease, bili), QueueSearch().filter(
            listOf(bili, netease, youtube, video, queued, otherFilename), "alpha　LIVE", filter,
        ))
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
        assertEquals(failed.copy(state = "Queued", message = "等待下载", failureKind = null, runGeneration = 1),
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
