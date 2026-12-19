package io.github.bilidownload

import com.google.gson.Gson
import org.junit.Assert.*
import org.junit.Test

class HomeUiStateTest {
    private val item = MediaItem("video:1", "示例", "第一集", "video", 1, "BV1xx411c7mD", 11, 0, 1)
    private val gson = Gson()

    @Test fun restoreUsesOnlyTheCurrentBatchAndHonorsPendingRead() {
        val items = listOf(item)
        val state = HomeUiState().apply {
            this.items = items
            encodedFor = items
            encoded = HomeMediaCodec.encode(gson, items)
        }
        assertEquals(items, HomeMediaCodec.decode(gson, state.savedMedia()))
        state.items = listOf(item.copy(title = "已刷新"))
        assertEquals("", state.savedMedia())
        state.pendingRestore = state.encoded
        assertEquals(state.encoded, state.savedMedia())
    }

    @Test fun malformedDuplicateAndOversizedResultsAreNotRestored() {
        for (text in listOf("", "[", "null", "[null]", "[{}]", gson.toJson(listOf(item, item))))
            assertNull(text, HomeMediaCodec.decode(gson, text))
        val large = "x".repeat(MAX_SAVED_TEXT_LENGTH)
        assertEquals("", HomeMediaCodec.encode(gson, listOf(item.copy(title = large))))
        assertEquals("", HomeMediaCodec.encode(gson, List(MAX_SAVED_PARSE_ITEMS + 1) { item }))
        assertNull(HomeMediaCodec.decode(gson, gson.toJson(listOf(item.copy(title = large)))))
    }

    @Test fun renameDraftsPreserveUnicodeAndExcludeIncompletePairs() {
        val names = mapOf("video:1" to "专辑 🎧", "video:2" to "第二集")
        assertEquals(names, restoredNames(savedNames(names)))
        assertTrue(restoredNames(listOf("video:1")).isEmpty())
        assertTrue(savedNames(mapOf("id" to "x".repeat(MAX_SAVED_TEXT_LENGTH))).isEmpty())
    }

    @Test fun selectedSizeVisitsOnlySelectedItemsAndHandlesOverflow() {
        val items = listOf(item, item.copy(id = "2"), item.copy(id = "3"))
        val selected = setOf(item.id, "3")
        val visited = mutableListOf<String>()
        val label = MediaSize.selectedLabel(items, selected) {
            visited += it.id
            if (it.id == item.id) 1048576L else null
        }
        assertEquals(listOf(item.id, "3"), visited)
        assertEquals(MediaSize.format(1048576L) + "（部分大小未知）", label)
        assertEquals(MediaSize.format(null), MediaSize.selectedLabel(items, selected) { Long.MAX_VALUE })
    }

    @Test fun largeQueueSearchReusesNormalizedTitlesAndKeepsOnlyVisibleSelections() {
        val entries = List(2000) { index ->
            val title = if (index % 100 == 0) "Ａ集 $index" else "其他"
            DownloadEntry(index.toString(), item.copy(title = title), 80, state = "Completed")
        }
        val search = QueueSearch()
        val filter = QueueFilterState(sortOrder = QueueSortOrder.TitleAsc)
        val hits = search.filter(entries, "a集", filter)
        assertEquals(20, hits.size)
        assertEquals(listOf("0", "100", "1000"), hits.take(3).map { it.id })
        assertEquals(setOf("0", "100"), retainVisibleSelection(setOf("0", "1", "100", "missing"), hits))
        val renamed = entries.toMutableList().apply { this[0] = first().copy(item = item) }
        assertEquals(19, search.filter(renamed, "a集", filter).size)
    }

    @Test fun clipboardDeduplicatesShortSharesAndRejectsUnplayablePaths() {
        assertEquals(listOf("https://bili2233.cn/abc"), Links.clipboardLinks(
            "https://bili2233.cn/abc?share=one https://bili2233.cn/abc?share=two"))
        assertEquals(listOf("https://music.163.com/song?id=123"), Links.clipboardLinks(
            "https://music.163.com:443/song?id=123&from=copy https://music.163.com/song?id=123"))
        assertTrue(Links.clipboardLinks("https://b23.tv/ https://www.bilibili.com/video/junk https://music.163.com/").isEmpty())
        assertEquals(listOf("https://www.bilibili.com/video/BV1xx411c7mD"), Links.clipboardLinks("bv1xx411c7mD"))
        val favorites = "https://space.bilibili.com/100/favlist?fid=501"
        assertEquals(listOf(favorites), Links.clipboardLinks(favorites))
    }

    @Test fun clipboardNormalizesSupportedShortLinksInShareOrder() {
        val text = "https://b23.tv/Abc?from=copy https://youtu.be/dQw4w9WgXcQ?si=test https://163cn.tv/xyz " +
            "https://t.co/ABC https://on.soundcloud.com/Ab_CD-0/ https://v.douyin.com/abc12/?region=CN https://www.xhslink.com/a/bCdEfG?share=1"
        assertEquals(listOf("https://b23.tv/Abc", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://163cn.tv/xyz",
            "https://t.co/ABC", "https://on.soundcloud.com/Ab_CD-0", "https://v.douyin.com/abc12", "https://xhslink.com/a/bCdEfG"),
            Links.clipboardLinks(text))
    }

    @Test fun preparedInputPreservesVideoCaseAndDistinguishesPlaylistExpansion() {
        val video = "https://www.bilibili.com/video/BV1xx411c7mD"
        val raw = HomeParseInput("分享 bv1xx411c7mD", false)
        assertEquals(listOf(video), raw.links)
        assertFalse(raw.needsComponent)
        assertEquals(raw.key, HomeParseInput(video, false).key)
        assertNotEquals(raw.key, HomeParseInput(video, true).key)
        assertTrue(HomeParseInput("https://youtu.be/dQw4w9WgXcQ", false).needsComponent)
    }
}
