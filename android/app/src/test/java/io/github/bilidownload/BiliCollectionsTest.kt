package io.github.bilidownload

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiliCollectionsTest {
    @Test
    fun recognizesSupportedSpaceAndFavoritesLinks() {
        val cases = listOf(
            Triple("https://space.bilibili.com/123/favlist?ftype=create&fid=456", BiliCollectionLink.Kind.Favorites, 456L),
            Triple("https://www.bilibili.com/medialist/detail/ml456", BiliCollectionLink.Kind.Favorites, 456L),
            Triple("https://m.bilibili.com/favlist?fid=456", BiliCollectionLink.Kind.Favorites, 456L),
            Triple("https://space.bilibili.com/123/lists/457?type=season", BiliCollectionLink.Kind.Season, 457L),
            Triple("https://space.bilibili.com/123/channel/collectiondetail/?sid=457", BiliCollectionLink.Kind.Season, 457L),
            Triple("https://space.bilibili.com/123/lists/458?spm_id_from=tag&type=series", BiliCollectionLink.Kind.Series, 458L),
            Triple("https://space.bilibili.com/123/channel/seriesdetail?sid=458", BiliCollectionLink.Kind.Series, 458L),
            Triple("https://space.bilibili.com/123/", BiliCollectionLink.Kind.Uploads, 123L),
            Triple("https://space.bilibili.com/123/video?from=share", BiliCollectionLink.Kind.Uploads, 123L),
            Triple("https://space.bilibili.com/123/upload/video", BiliCollectionLink.Kind.Uploads, 123L),
            Triple("https://space.bilibili.com:443/123/upload", BiliCollectionLink.Kind.Uploads, 123L),
        )
        for ((url, kind, id) in cases) {
            val extracted = Links.supported("分享链接：$url。").single()
            val link = requireNotNull(Links.biliCollection(extracted))
            assertEquals(kind, link.kind)
            assertEquals(id, link.id)
            assertEquals(link, BiliCollectionLink.fromSavedKey(link.key))
        }

        listOf(
            "https://space.bilibili.com/123/lists/457?type=unknown",
            "https://space.bilibili.com/123/favlist?fid=-1",
            "https://space.bilibili.com/0/favlist?fid=456",
            "https://space.bilibili.com:8443/123/video",
            "https://space.bilibili.com/123/upload/audio",
            "https://space.bilibili.com.example.test/123/video",
            "https://someone@space.bilibili.com/123/video",
            "https://www.bilibili.com/video/BV1xx411c7mD",
        ).forEach { assertNull(it, Links.biliCollection(it)) }
    }

    @Test
    fun favoritesPagesResolveOnlyVideoRowsAndPreserveMultipartDetails() = runBlocking {
        val cursor = cursor("https://space.bilibili.com/123/favlist?fid=456")
        val expected = listOf(video("课题", 1, 2, 1001), video("课题", 2, 2, 1002))
        val first = BiliCollections.page(cursor, { url ->
            assertEquals("https://api.bilibili.com/x/v3/fav/resource/list?media_id=456&pn=1&ps=20&platform=web", url)
            JSONObject("""
                {"info":{"title":"学习收藏","media_count":21},"medias":[
                  {"type":2,"attr":0,"bv_id":"BV1xx411c7mD"},
                  {"type":2,"attr":9,"bvid":"BV1ab411c7mD"},
                  {"type":12,"id":25},null],"has_more":true}
            """.trimIndent())
        }, { _, _ -> error("Favorites request is unsigned") }, { id ->
            assertEquals("BV1xx411c7mD", id)
            expected
        })
        assertEquals(listOf(1001L, 1002L), first.items.map { it.cid })
        assertEquals(expected.map { it.sourceUrl }, first.items.map { it.sourceUrl })
        assertEquals("学习收藏", first.collectionTitle)
        assertTrue(first.items.all { it.playlistId == cursor.id && it.collectionTitle == "学习收藏" })
        assertEquals("课题 P2 第二部分.mp4", FileNaming.render(first.items.last()))

        val next = requireNotNull(first.more)
        assertEquals(2, next.start)
        val last = BiliCollections.page(next, { url ->
            assertEquals("https://api.bilibili.com/x/v3/fav/resource/list?media_id=456&pn=2&ps=20&platform=web", url)
            JSONObject("""{"medias":[{"type":2,"id":9900}],"has_more":0}""")
        }, { _, _ -> error("Favorites request is unsigned") }, { id ->
            assertEquals("av9900", id)
            listOf(video("其他", 1, 1, 1003))
        })
        assertEquals("学习收藏", last.items.single().collectionTitle)
        assertNull(last.more)
    }

    @Test
    fun seasonSeriesAndUploaderUseTheirOwnPageShape() = runBlocking {
        val season = cursor("https://space.bilibili.com/123/lists/457?type=season")
        val entry = video("合集视频", 1, 1, 5001)
        val seasonPage = BiliCollections.page(season, { url ->
            assertEquals("https://api.bilibili.com/x/polymer/web-space/seasons_archives_list?mid=123&season_id=457&page_num=1&page_size=30", url)
            JSONObject("""{"archives":[{"bvid":"BV1xx411c7mD"}],"meta":{"name":"合集名"},"page":{"page_size":30,"total":45}}""")
        }, { _, _ -> error("Season request is unsigned") }, { listOf(entry) })
        assertEquals("合集名", seasonPage.collectionTitle)
        assertEquals(2, seasonPage.more?.start)

        val series = cursor("https://space.bilibili.com/123/channel/seriesdetail?sid=458")
        val seriesPage = BiliCollections.page(series, { url ->
            when (url) {
                "https://api.bilibili.com/x/series/archives?mid=123&series_id=458&pn=1&ps=30" ->
                    JSONObject("""{"archives":[{"bvid":"BV1xx411c7mD"}],"page":{"size":30,"total":1}}""")
                "https://api.bilibili.com/x/series/series?series_id=458" -> JSONObject("""{"meta":{"name":"系列名"}}""")
                else -> error("Unexpected endpoint $url")
            }
        }, { _, _ -> error("Series request is unsigned") }, { listOf(entry) })
        assertEquals("系列名", seriesPage.items.single().collectionTitle)
        assertNull(seriesPage.more)

        val uploader = cursor("https://space.bilibili.com/123/upload/video")
        val signed = "https://api.bilibili.com/x/space/wbi/arc/search?mock-signature"
        val uploadPage = BiliCollections.page(uploader, { url ->
            assertEquals(signed, url)
            JSONObject("""{"list":{"vlist":[{"bvid":"BV1xx411c7mD","author":"作者"}]},"page":{"ps":30,"count":51}}""")
        }, { path, arguments ->
            assertEquals("x/space/wbi/arc/search", path)
            assertEquals("123", arguments["mid"])
            assertEquals("1", arguments["pn"])
            assertEquals("30", arguments["ps"])
            assertEquals("pubdate", arguments["order"])
            signed
        }, { listOf(entry) })
        assertEquals("作者的投稿", uploadPage.items.single().collectionTitle)
        assertEquals(2, uploadPage.more?.start)
    }

    @Test
    fun inlineSeriesNameAvoidsAnExtraRequest() = runBlocking {
        val series = cursor("https://space.bilibili.com/123/channel/seriesdetail?sid=458")
        val page = BiliCollections.page(series, { url ->
            assertTrue(url.contains("/x/series/archives?"))
            JSONObject("""{"archives":[{"bvid":"BV1xx411c7mD"}],"meta":{"name":"系列名"}}""")
        }, { _, _ -> error("Series request is unsigned") }, { listOf(video("条目", 1, 1, 5001)) })

        assertEquals("系列名", page.items.single().collectionTitle)
    }

    @Test
    fun seasonUsesMetaTotalWhenPageTotalIsMissing() = runBlocking {
        val season = cursor("https://space.bilibili.com/123/lists/457?type=season")
        val page = BiliCollections.page(season, { url ->
            assertTrue(url.contains("/seasons_archives_list?"))
            JSONObject("""{"archives":[{"bvid":"BV1xx411c7mD"}],"meta":{"name":"合集名","total":31},"page":{"page_size":30}}""")
        }, { _, _ -> error("Season request is unsigned") }, { listOf(video("条目", 1, 1, 5001)) })

        assertEquals(2, page.more?.start)
    }

    @Test
    fun bangumiAndCourseCarrySeriesTitleIntoFilenamesAndDirectories() {
        val response = JSONObject("""{"title":"课程/系列","episodes":[{"id":1,"title":"第一集"}],
            "section":[{"episodes":[{"id":1},{"id":2,"title":"第二集"}]}]}""")

        for ((kind, route) in listOf("bangumi" to "bangumi", "course" to "cheese")) {
            val episodes = BiliApi.episodeItems(response, kind)
            assertEquals(listOf(1L, 2L), episodes.map { it.episodeId })
            val second = episodes.last()
            assertEquals("https://www.bilibili.com/$route/play/ep2", second.sourceUrl)
            assertEquals("课程/系列", second.collectionTitle)
            assertEquals("课程_系列", FileNaming.collectionDirectoryName(second))
            assertEquals("课程_系列-第二集.mp4", FileNaming.render(second, "{collection}-{part}"))
        }
    }

    private fun cursor(url: String): PlaylistPage {
        val link = requireNotNull(Links.biliCollection(url))
        return PlaylistPage(link.key, 1, bili = link)
    }

    private fun video(title: String, part: Int, partCount: Int, cid: Long): MediaItem =
        MediaItem("video:$cid", title, if (part == 2) "第二部分" else "", "video", 234L,
            "BV1xx411c7mD", cid, 0L, part, partCount = partCount,
            sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD?p=$part")
}
