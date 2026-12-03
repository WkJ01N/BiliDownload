package io.github.bilidownload
import org.junit.Assert.*
import org.junit.Test
import com.google.gson.Gson
class FileNamingTest {
    private fun item(count: Int = 1, index: Int = 1, part: String = "标题") = MediaItem("video:123", "标题", part, "video", 1, "BV1xx411c7mD", 123, 0, index, partCount = count)
    @Test fun defaults() {
        assertEquals("标题.mp4", FileNaming.render(item()))
        assertEquals("标题 P2 第二部分.mp4", FileNaming.render(item(3,2,"第二部分")))
        assertEquals("标题 P1.mp4", FileNaming.render(item(3)))
        assertEquals("标题 P4 第四集.mp4", FileNaming.render(item(12,4,"第四集").copy(kind="bangumi")))
    }
    @Test fun templatesAndOverrides() {
        assertEquals("BV1xx411c7mD-2-第二部分.mp4", FileNaming.render(item(3,2,"第二部分"), "{bvid}-{index}-{part}"))
        assertEquals("我的视频.mp4", FileNaming.render(item(), "{title}", "我的视频.MP4"))
    }
    @Test fun qualityAndPlatformFollowTheSelectedRepresentation() {
        assertEquals("B 站-1080p.mp4", FileNaming.render(item(), "{platform}-{quality}", quality = 80))
        val youtube = item().copy(youtubeId = "dQw4w9WgXcQ", music = true, sourceTags = MusicTags("歌名", "Artist", "Album"))
        assertEquals("YouTube-Artist-Album-720p.mp4",
            FileNaming.render(youtube, "{platform}-{artist}-{album}-{quality}", quality = 720))

        val track = AudioTrack("track", "AAC", 192, "", 2, 0.0, false, null, null,
            tags = MusicTags("歌名", artist = "合唱/嘉宾"))
        val audio = AudioOutput(track)
        assertEquals("合唱_嘉宾-Album-AAC 192k.m4a",
            FileNaming.render(youtube, "{artist}-{album}-{quality}", extension = audio.extension, audio = audio))
        assertEquals("MP3 320k.mp3", FileNaming.render(youtube, "{quality}", extension = ".mp3",
            audio = audio.copy(mp3Kbps = 320)))
    }

    @Test fun neteaseMetadataAndOldPlaylistTemplateRemainCompatible() {
        val song = item(3, 2, "周杰伦").copy(id = "ne:12", title = "夜曲", bvid = "", playlistId = "ne:album:1",
            netease = NeteaseSong(12, "周杰伦", "十一月的萧邦"))
        assertEquals("周杰伦-夜曲-2-ne_12.mp3", FileNaming.renderNetease(song, "{part}-{title}-{index}-{id}"))
        assertEquals("02 周杰伦 - 夜曲.mp3", FileNaming.renderNetease(song))
        assertEquals("网易云-周杰伦-十一月的萧邦-无损.flac",
            FileNaming.render(song, "{platform}-{artist}-{album}-{quality}", extension = ".flac", quality = 999))
    }

    @Test fun neteaseDownloadNameUsesDownloadedLevelAndRetainsExplicitName() {
        val song = item().copy(id = "ne:12", title = "夜曲", netease = NeteaseSong(12, "周杰伦"))
        val template = "{title}-{quality}"
        val requested = NeteaseQuality.hires
        val automatic = DownloadEntry("id", song, requested.code, outputFileName = "夜曲-Hi-Res.flac",
            outputFileNameTemplate = template)
        val actual = NeteaseQuality.downloadedLevel("higher", 128_000, ".mp3", requested)
        val track = AudioOutput(NeteaseQuality.trackFor(song, actual.code))

        assertEquals(NeteaseQuality.higher, actual)
        assertEquals("夜曲-高品.mp3", FileNaming.neteaseDownloadName(automatic, ".mp3", actual.code, track))
        assertEquals("我的歌.mp3", FileNaming.neteaseDownloadName(
            automatic.copy(outputFileName = "我的歌.flac", outputFileNameTemplate = null), ".mp3", actual.code, track))
        assertEquals("夜曲-MP3 192k.mp3", FileNaming.neteaseDownloadName(automatic, ".mp3", actual.code, track.copy(mp3Kbps = 192)))
        assertEquals(NeteaseQuality.standard, NeteaseQuality.downloadedLevel(null, 128_000, ".mp3", requested))
        assertEquals(requested, NeteaseQuality.downloadedLevel(null, 620_000, ".flac", requested))
    }

    @Test fun collectionDirectoryIsBoundedAndAlwaysOneSafeComponent() {
        assertEquals("合集_第一辑_现场版", FileNaming.collectionDirectoryName(item().copy(
            youtubeId = "dQw4w9WgXcQ", collectionTitle = "合集/第一辑:现场版.  ")))
        assertEquals("标题", FileNaming.collectionDirectoryName(item(2)))
        val album = item().copy(playlistId = "ne:album:1", netease = NeteaseSong(12, album = "CON .album"))
        assertEquals("_CON .album", FileNaming.collectionDirectoryName(album))
        assertNull(FileNaming.collectionDirectoryName(album.copy(playlistId = "ne:artist:1", collectionTitle = "歌手")))
        assertNull(FileNaming.collectionDirectoryName(item(2).copy(title = "...")))
        assertNull(FileNaming.collectionDirectoryName(item()))
        assertEquals("合集", FileNaming.safeDirectoryName(" .合集"))
        val longName = requireNotNull(FileNaming.safeDirectoryName("😀".repeat(100)))
        assertEquals(240, longName.toByteArray(Charsets.UTF_8).size)
        assertEquals(60, longName.codePointCount(0, longName.length))
    }
    @Test fun invalidTemplates() { listOf("", "{unknown}", "{title", "title}").forEach { assertTrue(runCatching { FileNaming.validate(it) }.isFailure) } }
    @Test fun sanitizesAndBounds() {
        assertEquals("_CON.mp4", FileNaming.normalize("CON"))
        assertEquals("a_b_c_.mp4", FileNaming.normalize("a/b:c?. "))
        assertEquals("video.mp4", FileNaming.normalize("..."))
        val value = FileNaming.normalize("中😀".repeat(80)).removeSuffix(".mp4")
        assertEquals(100, value.codePointCount(0,value.length))
    }
    @Test fun collisions() { assertEquals("视频 (2).mp4", FileNaming.candidate("视频.mp4", 2)) }
    @Test fun oldAndNewTaskSnapshots() {
        val gson = Gson()
        val entry = DownloadEntry("task", item().copy(collectionTitle = "合集", sourceTags = MusicTags("标题", "示例歌手")),
            80, outputFileName="自定义.mp4", collectionDirectory = "合集", outputFileNameTemplate = "{title}-{quality}")
        assertEquals(entry, gson.fromJson(gson.toJson(entry), DownloadEntry::class.java))
        val old = gson.toJsonTree(entry).asJsonObject.apply {
            remove("outputFileName"); remove("finalFileName"); remove("collectionDirectory"); remove("outputFileNameTemplate")
            getAsJsonObject("item").apply { remove("collectionTitle"); remove("sourceTags") }
        }
        val restored = gson.fromJson(old, DownloadEntry::class.java)
        assertNull(restored.outputFileName)
        assertNull(restored.collectionDirectory)
        assertNull(restored.outputFileNameTemplate)
        assertNull(restored.item.collectionTitle)
        assertNull(restored.item.sourceTags)
    }
}
