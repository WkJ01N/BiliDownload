package io.github.bilidownload

import com.google.gson.Gson
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BridgeLinkTest {
    private val noteId = "675aba98240000000601dede"
    private val noteUrl = "https://www.xiaohongshu.com/explore/$noteId"

    @Test fun shareLinksUseOnlyVerifiedHostsAndMediaPaths() {
        val mappings = listOf(
            "https://m.soundcloud.com/example-user/test-track?utm_source=copy" to "https://soundcloud.com/example-user/test-track",
            "https://on.soundcloud.com/Ab_CD-0/" to "https://on.soundcloud.com/Ab_CD-0",
            "https://v.douyin.com/abc12/?region=CN" to "https://v.douyin.com/abc12",
            "http://douyin.com/video/7359099606373231907" to "https://www.douyin.com/video/7359099606373231907",
            "https://www.xiaohongshu.com/discovery/item/${noteId.uppercase()}" to noteUrl,
            "https://www.xhslink.com/a/bCdEfG?token=private" to "https://xhslink.com/a/bCdEfG",
        )
        for ((input, canonical) in mappings) {
            assertEquals(canonical, BridgeLink.parse(input)?.url)
            assertEquals(listOf(canonical), Links.supported("分享 $input"))
        }
        for (unsupported in listOf(
            "https://soundcloud.com.example.org/user/track", "https://soundcloud.com/only-user",
            "https://bad.soundcloud.com/user/track", "https://user:pass@www.douyin.com/video/123",
            "https://www.douyin.com:444/video/123", "https://www.douyin.com/user/123",
            "https://www.xiaohongshu.com/explore/123", "https://soundcloud.com/user/%2e%2e",
        )) {
            assertNull(BridgeLink.parse(unsupported))
            assertEquals(emptyList<String>(), Links.supported(unsupported))
        }
    }

    @Test fun noteAccessContextStaysLocalAndIsRetainedForFetch() {
        val signed = "$noteUrl?xsec_token=good_token%3D%3D&tracking=hidden"
        val link = requireNotNull(BridgeLink.parse(signed))
        assertEquals(noteUrl, link.url)
        val requestUrl = "$noteUrl?xsec_token=good_token=="
        assertEquals(listOf(requestUrl), Links.supported("$signed $noteUrl"))
        assertEquals(listOf(requestUrl), PortableBackup.readText("$noteUrl\n$signed".byteInputStream()))
        assertEquals(noteUrl, BridgeLink.parse("$signed&xsec_token=alternate")?.requestUrl)
        assertEquals(noteUrl, BridgeLink.parse("$noteUrl?xsec_token=bad%20token")?.requestUrl)
        val info = JSONObject().put("id", noteId).put("title", "笔记").put("url", "$noteUrl?tracking=off")
        val item = bridgeItem(info, link)
        val request = BridgeLink.requestFor(item, "fetch")
        assertEquals(noteId, request.getString("id"))
        assertEquals("xiaohongshu", request.getString("platform"))
        assertEquals(requestUrl, request.getString("url"))
        assertFalse(request.has("cookies"))
        assertEquals(noteUrl, item.canonicalUrl())
        assertEquals(noteUrl, PortableLinks.fromItem(item))
        assertEquals(noteUrl, PortableLinks.canonical(signed))

        val short = requireNotNull(BridgeLink.parse("https://xhslink.com/a/abc"))
        assertEquals(short.url, BridgeLink.requestFor(bridgeItem(info, short), "fetch").getString("url"))
    }

    @Test fun soundCloudInspectFixtureProvidesAudioTagsAndFileNaming() {
        val link = requireNotNull(BridgeLink.parse("https://on.soundcloud.com/abc"))
        val info = JSONObject("""
            {"id":"42","title":"Demo: Track","trackTitle":"Demo: Track","artist":"Singer","album":"Album",
             "cover":"https://i1.sndcdn.com/artworks-test.jpg","url":"https://soundcloud.com/singer/demo",
             "variants":[{"format":"http_mp3","codec":"MP3","bitrate":128,"mixed":false,"bytes":4096,"container":"mp3"}]}
        """.trimIndent())
        val item = bridgeItem(info, link)
        val audio = AudioOutput(AudioMedia.youtube(info).single())
        assertEquals(QueuePlatform.SoundCloud, QueuePlatform.of(item))
        assertTrue(item.music && item.usesBridge && item.requiresMediaComponent)
        assertEquals(MusicTags("Demo: Track", "Singer", "Album", "https://i1.sndcdn.com/artworks-test.jpg"), audio.track.tags)
        assertEquals(".mp3", audio.extension)
        assertFalse(audio.needsProcessor)
        assertEquals("Singer - Demo_ Track.mp3", FileNaming.render(item, extension = audio.extension, audio = audio))
        assertEquals("SoundCloud - Singer - Album.mp3", FileNaming.render(item, "{platform} - {artist} - {album}", extension = audio.extension, audio = audio))
        assertEquals("https://soundcloud.com/singer/demo", BridgeLink.requestFor(item, "fetch").getString("url"))
    }

    @Test fun bridgeErrorsAndLegacyTasksRemainPlatformSpecific() {
        assertTrue(bridgeError(BridgePlatform.Douyin, "PlatformLogin").message.orEmpty().contains("抖音 要求登录或验证"))
        assertTrue(bridgeError(BridgePlatform.Xiaohongshu, "PlatformRestricted").message.orEmpty().contains("小红书 风控暂时限制"))
        val old = Gson().fromJson("""{"id":"task","quality":80,"item":{"id":"video:1"}}""", DownloadEntry::class.java)
        assertNull(old.item.externalPlatform)
        assertNull(old.item.externalSourceUrl)
        assertFalse(old.item.usesBridge)
        assertEquals(QueuePlatform.Bilibili, QueuePlatform.of(old.item))
    }
}
