package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaItemUrlTest {
    @Test
    fun canonicalUrlPrefersCachedSourceUrlAndReconstructsLegacyRecords() {
        val cached = MediaItem(
            id = "video:1",
            title = "t",
            partTitle = "p",
            kind = "video",
            aid = 1,
            bvid = "BV1xx411c7mD",
            cid = 1,
            episodeId = 0,
            index = 2,
            sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD?p=2",
        )
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2", cached.canonicalUrl())

        val legacyBili = cached.copy(sourceUrl = null)
        assertEquals("https://www.bilibili.com/video/BV1xx411c7mD?p=2", legacyBili.canonicalUrl())

        val legacyBangumi = MediaItem("bangumi:123", "t", "p", "bangumi", 1, "", 1, 123, 1)
        assertEquals("https://www.bilibili.com/bangumi/play/ep123", legacyBangumi.canonicalUrl())

        val legacyYtMusic = MediaItem("ytm:abc12345678", "t", "t", "video", 0, "", 0, 0, 1, youtubeId = "abc12345678", music = true)
        assertEquals("https://music.youtube.com/watch?v=abc12345678", legacyYtMusic.canonicalUrl())

        val legacyX = MediaItem(
            id = "x:999:1",
            title = "t",
            partTitle = "p",
            kind = "x",
            aid = 0,
            bvid = "",
            cid = 0,
            episodeId = 0,
            index = 1,
            x = XContent("999", "user", "1", "video", ".mp4", null, emptyList(), true, 1.0),
        )
        assertEquals("https://x.com/i/status/999", legacyX.canonicalUrl())
    }
}
