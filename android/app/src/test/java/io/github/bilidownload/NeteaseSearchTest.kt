package io.github.bilidownload

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class NeteaseSearchTest {
    @Test
    fun songSearchPostsEncodedFormAndKeepsPlaybackQualityCap() = runBlocking {
        val page = NeteaseClient.requestSearch(" 夜曲 & live+ ", NeteaseSearchKind.Song, 0, 30) { url, body ->
            assertEquals("https://music.163.com/api/cloudsearch/pc", url)
            assertEquals(mapOf("s" to "夜曲 & live+", "type" to "1", "offset" to "0", "limit" to "30"), fields(body))
            JSONObject("""
                {"code":200,"result":{"songCount":3,"songs":[
                  {"id":11,"name":"夜曲","ar":[{"name":"歌手"}],"al":{"name":"专辑","picUrl":"http://p1.music.126.net/cover.jpg"},
                    "dt":150000,"hr":{"br":1900000},"privilege":{"plLevel":"exhigh","pl":999000,"maxBrLevel":"hires"}},
                  {"id":12,"name":"母带","sq":{"br":999000},"privilege":{"maxBrLevel":"jymaster"}},
                  {"id":13,"name":"旧版","privilege":{"pl":192000,"maxbr":320000}}
                ]}}
            """.trimIndent())
        }

        val first = page.songs.first()
        assertEquals("ne:11", first.id)
        assertEquals("https://music.163.com/song?id=11", first.canonicalUrl())
        assertEquals("专辑", first.netease?.album)
        assertEquals("歌手", first.netease?.artist)
        assertEquals("https://p1.music.126.net/cover.jpg?param=500y500", first.cover)
        assertEquals(listOf(320_000, 2_000_000, 192_000), page.songs.map { it.netease?.maxBitrate })
        assertEquals(listOf(128, 192, 320), NeteaseQuality.variants(first).map { it.quality })
        assertTrue(page.collections.isEmpty())
        assertNull(page.nextOffset)
    }

    @Test
    fun pagingCountsUnusableRowsAndStopsAtLastPage() = runBlocking {
        val page = NeteaseClient.requestSearch("歌", NeteaseSearchKind.Song, 0, 3) { _, body ->
            assertEquals("0", fields(body).getValue("offset"))
            JSONObject("""
                {"result":{"songCount":4,"songs":[
                  {"id":21,"name":"可选"},null,{"id":22,"name":"下架","privilege":{"st":-1}}
                ]}}
            """.trimIndent())
        }
        assertEquals(listOf("ne:21"), page.songs.map { it.id })
        assertEquals(3, page.nextOffset)

        val last = NeteaseClient.requestSearch("歌", NeteaseSearchKind.Song, requireNotNull(page.nextOffset), 3) { _, body ->
            assertEquals("3", fields(body).getValue("offset"))
            JSONObject("""{"result":{"songCount":10,"hasMore":false,"songs":[{"id":23,"name":"最后一首"}]}}""")
        }
        assertEquals(4, last.songs.single().index)
        assertNull(last.nextOffset)
    }

    @Test
    fun albumAndPlaylistSearchReturnLinksForExistingCollectionResolver() = runBlocking {
        val albums = NeteaseClient.requestSearch("民谣", NeteaseSearchKind.Album, 0, 1) { _, body ->
            assertEquals("10", fields(body).getValue("type"))
            JSONObject("""
                {"result":{"albumCount":2,"albums":[{"id":310,"name":"专辑名","size":12,
                  "artists":[{"name":"歌手"}],"picUrl":"https://example.test/album.jpg"}]}}
            """.trimIndent())
        }
        val album = albums.collections.single()
        assertEquals("https://music.163.com/album?id=310", album.url)
        assertEquals(NeteaseKind.Album, NeteaseLink.parseUrl(album.url)?.kind)
        assertEquals("歌手", album.subtitle)
        assertEquals(12, album.trackCount)
        assertEquals(1, albums.nextOffset)

        val playlists = NeteaseClient.requestSearch("民谣", NeteaseSearchKind.Playlist, 4, 20) { _, body ->
            assertEquals("1000", fields(body).getValue("type"))
            assertEquals("4", fields(body).getValue("offset"))
            JSONObject("""
                {"result":{"playlistCount":5,"playlists":[{"id":"410","name":"歌单名","trackCount":200,
                  "creator":{"nickname":"作者"},"coverImgUrl":"https://example.test/list.jpg"}]}}
            """.trimIndent())
        }
        val playlist = playlists.collections.single()
        assertEquals("https://music.163.com/playlist?id=410", playlist.url)
        assertEquals(NeteaseKind.Playlist, NeteaseLink.parseUrl(playlist.url)?.kind)
        assertEquals("作者", playlist.subtitle)
        assertEquals(200, playlist.trackCount)
        assertTrue(playlists.songs.isEmpty())
        assertNull(playlists.nextOffset)
    }

    @Test
    fun emptyAndBlankSearchHaveNoNextPage() = runBlocking {
        val blank = NeteaseClient.requestSearch("  ", NeteaseSearchKind.Song, 0, 30) { _, _ ->
            error("A blank query must not make an HTTP request")
        }
        val empty = NeteaseSearchPage(emptyList(), emptyList(), null)
        assertEquals(empty, blank)
        for (json in listOf("""{"code":200}""", """{"result":{"songs":[],"more":true}}""")) {
            val page = NeteaseClient.requestSearch("找不到", NeteaseSearchKind.Song, 0, 30) { _, _ -> JSONObject(json) }
            assertEquals(empty, page)
        }
    }

    private fun fields(body: String): Map<String, String> = body.split('&').associate { param ->
        val (key, value) = param.split('=', limit = 2)
        key to URLDecoder.decode(value, "UTF-8")
    }
}
