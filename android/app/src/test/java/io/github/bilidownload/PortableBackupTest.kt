package io.github.bilidownload

import com.google.gson.Gson
import io.github.bilidownload.ui.screens.importPreview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PortableBackupTest {
    private val crossPlatformJson = """
        {
          "schemaVersion": 1,
          "settings": {
            "theme": "Dark", "accentColor": "Jade", "listDensity": "Compact",
            "fileNameTemplate": "{artist} - {name}",
            "network": {"mode": "Custom", "proxyAddress": "http://proxy.example:8080", "neteaseRealIp": "114.114.114.114"},
            "downloads": {
              "expandRelatedItems": true, "autoCollectionDirectory": true, "xSortByType": true,
              "saveNeteaseLyrics": true, "embedNeteaseLyrics": true, "downloadVideoSubtitles": true,
              "biliDanmaku": "Ass", "concurrentDownloads": 3, "taskSpeedLimitKbPerSecond": 512
            }
          },
          "links": {
            "pending": ["https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://music.163.com/song?id=42"],
            "completed": ["https://x.com/i/status/123/photo/2", "https://music.youtube.com/watch?v=dQw4w9WgXcQ"]
          }
        }
    """.trimIndent()

    private val v2Json = crossPlatformJson.replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")
        .replace("\"settings\": {", """
            "settings": {
              "ui": {
                "autoJumpToQueueOnDownload": false, "autoJumpToCompletedOnFinish": true,
                "showSettingDescriptions": true, "showHomeQuickFab": false
              },
        """.trimIndent())

    @Test fun windowsFixtureRoundTripsWithAllFields() {
        val any = read(crossPlatformJson)
        assertEquals(1, any.schemaVersion)
        assertNull(any.settings.ui)
        with(any.settings) {
            assertEquals("Dark", theme)
            assertEquals("Jade", accentColor)
            assertEquals("Compact", listDensity)
            assertEquals("{artist} - {name}", fileNameTemplate)
            assertEquals(ProxyMode.Custom, network.mode)
            assertEquals("http://proxy.example:8080", network.proxyAddress)
            assertEquals("114.114.114.114", network.neteaseRealIp)
            assertTrue(expandRelatedItems && autoCollectionDirectory && xSortByType && saveNeteaseLyrics &&
                embedNeteaseLyrics && downloadVideoSubtitles)
            assertEquals(BiliDanmakuFormat.Ass, biliDanmaku)
            assertEquals(3, concurrentDownloads)
            assertEquals(512, taskSpeedLimitKbPerSecond)
        }
        assertEquals(listOf("https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://music.163.com/song?id=42"), any.pending)
        assertEquals(listOf("https://x.com/i/status/123/photo/2", "https://music.youtube.com/watch?v=dQw4w9WgXcQ"), any.completed)
        val encoded = encode(any)
        assertEquals(encoded, encode(read("\ufeff$encoded")))
    }

    @Test fun v2ExportsAllUiPreferencesAndExplicitV1OmitsOnlyUi() {
        val backup = read(v2Json)
        assertEquals(2, backup.schemaVersion)
        assertEquals(PortableUiSettings(false, true, true, false), backup.settings.ui)
        val encoded = encode(backup)
        assertTrue(encoded.contains("\"schemaVersion\":2"))
        assertTrue(encoded.contains("\"autoJumpToQueueOnDownload\":false"))
        assertTrue(encoded.contains("\"autoJumpToCompletedOnFinish\":true"))
        assertTrue(encoded.contains("\"showSettingDescriptions\":true"))
        assertTrue(encoded.contains("\"showHomeQuickFab\":false"))
        assertEquals(backup.settings.ui, read(encoded).settings.ui)
        assertEquals(encoded, encode(read(encoded)))

        val v1 = encode(backup, 1)
        assertFalse(v1.contains("\"ui\""))
        assertEquals(encode(read(crossPlatformJson)), v1)
        assertNull(read(v1).settings.ui)
        val restored = read(v1).settings.copy(ui = PortableUiSettings(true, false, false, true))
        val fromDevice = PortableBackup.create(restored, emptyList())
        assertEquals(restored.ui, read(encode(fromDevice)).settings.ui)
        assertEquals(2, fromDevice.schemaVersion)
    }

    @Test fun uiIsStrictlyVersionedAndRequiresFourBooleans() {
        for (bad in listOf(
            v2Json.replace("\"schemaVersion\": 2", "\"schemaVersion\": 1"),
            v2Json.replace("\"schemaVersion\": 2", "\"schemaVersion\": 3"),
            v2Json.replace("\"autoJumpToQueueOnDownload\": false,", ""),
            v2Json.replace("\"ui\": {", "\"ui\": {\"unknown\": false,"),
            v2Json.replace("\"ui\": {", "\"ui\": {\"showHomeQuickFab\": false,"),
            v2Json.replace("\"showHomeQuickFab\": false", "\"showHomeQuickFab\": 0"),
            v2Json.replace("\"showSettingDescriptions\": true", "\"showSettingDescriptions\": \"true\""),
        )) assertThrows(IllegalArgumentException::class.java) { read(bad) }
        assertThrows(IllegalArgumentException::class.java) { encode(read(crossPlatformJson), 2) }
        assertThrows(IllegalArgumentException::class.java) { encode(read(v2Json), 3) }
    }

    @Test fun importPreviewShowsNormalizedNetworkChangesOnly() {
        val current = NetworkSettings.validate(ProxyMode.System, "", "")
        val changed = read(v2Json.replace("http://proxy.example:8080", "  SOCKS5H://Proxy.Example/ ")).settings.network
        val text = requireNotNull(changed.importPreview(current))
        assertTrue(text.contains("自定义代理"))
        assertTrue(text.contains("socks5h://proxy.example:1080"))
        assertTrue(text.contains("114.114.114.114"))
        val same = NetworkSettings.validate(ProxyMode.Custom, "socks5h://proxy.example:1080", "114.114.114.114")
        assertNull(changed.importPreview(same))
        assertTrue(requireNotNull(current.importPreview(changed)).contains("跟随系统"))
    }

    @Test fun windowsBurnInSurvivesStorageAndBothBackupVersionsButDownloadsUseMkv() {
        val mkv = read(crossPlatformJson.replace("\"Ass\"", "\"EmbedMkv\""))
        assertEquals(BiliDanmakuFormat.EmbedMkv, mkv.settings.biliDanmaku)
        val reexported = encode(mkv)
        assertTrue(reexported.contains("\"biliDanmaku\":\"EmbedMkv\""))
        assertEquals(BiliDanmakuFormat.EmbedMkv, read(reexported).settings.biliDanmaku)

        for (json in listOf(crossPlatformJson, v2Json)) {
            val burnIn = read(json.replace("\"Ass\"", "\"BurnMp4\""))
            val saved = BiliDanmakuFormat.fromSetting(burnIn.settings.biliDanmaku.setting)
            assertEquals(BiliDanmakuFormat.BurnMp4, saved)
            assertEquals(BiliDanmakuFormat.EmbedMkv, saved.androidFormat)
            assertEquals(mkv.pending, burnIn.pending)
            val exported = encode(PortableBackup.create(burnIn.settings.copy(biliDanmaku = saved), emptyList()))
            assertTrue(exported.contains("\"biliDanmaku\":\"BurnMp4\""))
            assertEquals(saved, read(exported).settings.biliDanmaku)
            assertEquals(saved, read(encode(burnIn, 1)).settings.biliDanmaku)
        }
    }

    @Test fun exportOmitsTaskMetadataTrackingAndCanceledEntries() {
        val settings = read(crossPlatformJson).settings
        val normal = MediaItem("task-secret", "title-secret", "part-secret", "video", 1, "BV1xx411c7mD", 1, 0, 2,
            cover = "cover-secret", sourceUrl = "https://www.bilibili.com/video/BV1xx411c7mD?p=2&SESSDATA=bili-secret")
        val legacy = Gson().fromJson("""{"sourceUrl":"https://music.163.com/#/song?id=42&MUSIC_U=netease-secret"}""",
            MediaItem::class.java)
        val credential = Gson().fromJson("""{"sourceUrl":"https://name:password-secret@x.com/i/status/123"}""",
            MediaItem::class.java)
        val publicX = normal.copy(x = XContent("123", "handle-secret", "key-secret", "image", ".jpg", null,
            emptyList(), false, 0.0))
        val data = PortableBackup.create(settings, listOf(
            DownloadEntry("id-secret", normal, 80, uri = "content://local-key-secret"),
            DownloadEntry("duplicate", normal, 80, state = "Paused"),
            DownloadEntry("legacy", legacy, 80, state = "Failed"),
            DownloadEntry("credential", credential, 80, state = "Failed"),
            DownloadEntry("publicX", publicX, 80, state = "Completed"),
            DownloadEntry("canceled", normal.copy(bvid = "BV2xx411c7mD"), 80, state = "Canceled"),
        ))
        assertEquals(listOf("https://www.bilibili.com/video/BV1xx411c7mD?p=2", "https://music.163.com/song?id=42"), data.pending)
        assertEquals(listOf("https://x.com/i/status/123/photo/2"), data.completed)
        val json = encode(data)
        for (nonPortable in listOf("secret", "cookie", "SESSDATA", "MUSIC_U", "BV2xx411c7mD", "content://", "outputFileName")) {
            assertFalse(nonPortable, json.contains(nonPortable, ignoreCase = true))
        }
    }

    @Test fun exportStripsTemplatePathsAndCredentialsFromBothVersions() {
        val settings = read(v2Json).settings
        for (template in listOf("C:\\Users\\canary\\{title}", "/home/canary/{name}", "SESSDATA=canary {name}",
                "MUSIC_A=canary {name}", "SAPISID=canary {name}", "ct0=canary {name}",
                "{artist} xsec_token=canary", "Authorization: Bearer canary")) {
            val backup = PortableBackup.create(settings.copy(fileNameTemplate = template), emptyList())
                .copy(pending = listOf("https://www.xiaohongshu.com/explore/6411cf99000000001300b6d9?xsec_token=canary"))
            for (version in 1..2) {
                val text = encode(backup, version)
                assertFalse(text.contains("canary"))
                assertEquals(FileNaming.DEFAULT, read(text).settings.fileNameTemplate)
            }
        }
    }

    @Test fun rejectsCorruptCredentialsAndUnsupportedVersions() {
        for (bad in listOf(
            "{", crossPlatformJson + "{}", crossPlatformJson.dropLast(2) + ",}\n}",
            crossPlatformJson.replace("1,", "1.0,"),
            crossPlatformJson.replace("1,", "1, \"schemaVersion\": 1,"),
            crossPlatformJson.replace("1,", "2,"),
            crossPlatformJson.replace("\"Jade\"", "\"Invalid\""),
            crossPlatformJson.replace("\"Dark\"", "\"Dark\", \"cookie\": \"private\""),
            crossPlatformJson.replace("512", "-1"),
            crossPlatformJson.replace("true", "\"true\""),
            crossPlatformJson.replace("http://proxy.example", "http://username:password@proxy.example"),
            crossPlatformJson.replace("114.114.114.114", "999.114.114.114"),
            crossPlatformJson.replace("www.bilibili.com", "other.example"),
            crossPlatformJson.replace("www.bilibili.com", "name:password@www.bilibili.com"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { read(bad) }
        }
        val duplicateLinks = List(1001) { "\"https://www.bilibili.com/video/av1\"" }.joinToString(",")
        assertThrows(IllegalArgumentException::class.java) {
            read(crossPlatformJson.replace(Regex("\\\"pending\\\": \\[.*?]"), "\"pending\": [$duplicateLinks]"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PortableBackup.read(ByteArray(5 * 1024 * 1024 + 1).inputStream())
        }
    }

    @Test fun exportRetainsRecentUniqueLinksInEachGroup() {
        fun entry(id: Int, state: String) = DownloadEntry("$state:$id",
            MediaItem("ne:$id", "歌曲 $id", "", "video", 0, "", 0, 0, 1, netease = NeteaseSong(id.toLong())), 128, state)
        val pending = (1200 downTo 1).map { entry(it, "Queued") }
        val completed = (2400 downTo 1201).map { entry(it, "Completed") }
        val data = PortableBackup.create(read(crossPlatformJson).settings,
            listOf(pending.first(), completed.first()) + pending.zip(completed).flatMap { (p, c) -> listOf(p, c) })
        val roundTrip = read(encode(data))

        assertEquals((1200 downTo 201).map { "https://music.163.com/song?id=$it" }, roundTrip.pending)
        assertEquals((2400 downTo 1401).map { "https://music.163.com/song?id=$it" }, roundTrip.completed)
    }

    @Test fun textTrimsCommentsCanonicalizesLinksAndDeduplicates() {
        val lines = """
            # https://www.bilibili.com/video/av2

            BV1xx411c7mD
            https://m.bilibili.com/video/BV1xx411c7mD?p=1&tracking=gone
            分享 https://youtu.be/dQw4w9WgXcQ?si=tracking https://music.163.com/#/song?id=42&userid=12。
            https://space.bilibili.com/123/favlist?fid=4 https://www.bilibili.com/medialist/detail/ml4
            https://twitter.com/alice/statuses/123/video/2?s=24
            https://www.bilibili.com/bangumi/play/md0012
            https://b23.tv/shortToken?tracking=gone https://163cn.tv/netToken https://t.co/other
            https://name:password@music.163.com/song?id=43
            https://live.bilibili.com/1337 https://bilibili.com.other.example/video/av5
        """.trimIndent()
        val expected = listOf(
            "https://www.bilibili.com/video/BV1xx411c7mD", "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "https://music.163.com/song?id=42", "https://www.bilibili.com/medialist/detail/ml4",
            "https://x.com/i/status/123/video/2", "https://www.bilibili.com/bangumi/media/md12",
            "https://b23.tv/shortToken", "https://163cn.tv/netToken", "https://t.co/other",
        )
        assertEquals(expected, PortableBackup.readText("\ufeff$lines".byteInputStream()))
        assertEquals(expected, PortableBackup.readText("\ufeff$lines".byteInputStream(Charsets.UTF_16LE)))
        assertEquals(expected, PortableBackup.readText("\ufeff$lines".byteInputStream(Charsets.UTF_16BE)))
        assertEquals(emptyList<String>(), PortableBackup.readText("# comment\n  \n".byteInputStream()))
    }

    @Test fun textGuardsFileSizeEncodingAndDistinctLinkCount() {
        val distinct = (1..101).joinToString("\n") { "https://www.bilibili.com/video/av$it" }
        assertThrows(IllegalArgumentException::class.java) { PortableBackup.readText(distinct.byteInputStream()) }
        val repeated = "https://www.bilibili.com/video/av1\n".repeat(101)
        assertEquals(1, PortableBackup.readText(repeated.byteInputStream()).size)
        assertThrows(IllegalArgumentException::class.java) {
            PortableBackup.readText(ByteArray(1024 * 1024 + 1).inputStream())
        }
        assertThrows(IllegalArgumentException::class.java) { PortableBackup.readText(byteArrayOf(0xc0.toByte()).inputStream()) }
    }

    private fun read(text: String): PortableBackupData = PortableBackup.read(text.byteInputStream())

    private fun encode(data: PortableBackupData, version: Int = data.schemaVersion): String = ByteArrayOutputStream().apply {
        PortableBackup.write(this, data, version)
    }.toString("UTF-8")
}
