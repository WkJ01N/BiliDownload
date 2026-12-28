package io.github.bilidownload
import org.junit.Assert.*
import org.junit.Test
class MediaSizeTest {
    @Test fun plansUseReachableSourcesAndRequireEveryProgressiveSegment() {
        val data = org.json.JSONObject("""{"dash":{"video":[
            {"id":80,"codecid":7,"baseUrl":"https://127.0.0.1/video"},
            {"id":64,"codecid":7,"backup_url":["https://cdn.example/video"]},
            {"id":32,"codecid":7}]}}""")
        assertEquals(64, data.biliVariants(requireSource = true).single().quality)
        val broken = org.json.JSONObject("""{"quality":64,"durl":[{"url":"https://cdn.example/1"},{"url":"file:///invalid"}]}""")
        assertThrows(BiliException::class.java) { broken.biliVariants(requireSource = true) }
    }

    @Test fun badDashRowsFallBackAndBrokenProgressiveSegmentsAreNotDropped() {
        val data = org.json.JSONObject("""{"quality":64,"dash":{"video":null},"durl":[{"url":"a","size":9223372036854775807},{"url":"b","size":1}]}""")
        assertEquals(64, data.biliVariants().single().quality)
        assertNull(data.biliVariants().single().estimatedBytes)
        val broken = org.json.JSONObject("""{"quality":64,"durl":[{"url":"a"},null,{"url":"b"}]}""")
        assertThrows(BiliException::class.java) { broken.biliVariants() }
        assertTrue(AudioMedia.bili(broken, 1).isEmpty())
        val dash = org.json.JSONObject("""{"dash":{"duration":null,"video":[null,{"codecid":7},{"id":64,"codecid":7},{"id":80,"codecid":7,"drm_tech_type":1}]}}""")
        assertEquals(64, dash.biliVariants().single().quality)
        assertEquals("1234", "1234".byteInputStream().readApiText(4))
        assertThrows(BiliException::class.java) { "12345".byteInputStream().readApiText(4) }
    }
    @Test fun computesVideoAndAudioAndRejectsMissingMetadata() {
        assertEquals(12400000L, MediaSize.fromBitrates(100.0,800000,192000))
        assertEquals(7400000L, MediaSize.fromBitrates(100.0,400000,192000))
        assertNull(MediaSize.fromBitrates(0.0,800000))
        assertNull(MediaSize.fromBitrates(100.0,0))
        assertNull(MediaSize.fromBitrates(Double.NaN,800000))
    }
    @Test fun formatsMissingAndKnownSizes() {
        assertEquals("大小未知", MediaSize.format(null))
        assertEquals("大小未知", MediaSize.format(0))
        assertTrue(MediaSize.format(1048576).contains("MiB"))
        assertTrue(MediaSize.format(1073741824).contains("GiB"))
    }

    @Test fun estimatesBurnSizeFromDashAndProgressiveAndFormatsSummary() {
        val dash = org.json.JSONObject(
            """
            {
              "dash": {
                "duration": 600,
                "video": [
                  {"id":80,"codecid":7,"codecs":"avc1.640028","width":1920,"height":1080,"frameRate":"30.000","bandwidth":2000000,"baseUrl":"https://cdn.example/v1080.m4s"},
                  {"id":64,"codecid":7,"codecs":"avc1.64001F","width":1280,"height":720,"frameRate":"16000/672","bandwidth":400000,"baseUrl":"https://cdn.example/v720.m4s"}
                ],
                "audio": [
                  {"id":30280,"codecs":"mp4a.40.2","bandwidth":128000,"baseUrl":"https://cdn.example/a.m4s"}
                ]
              }
            }
            """.trimIndent(),
        )
        val variants = dash.biliVariants()
        val v1080 = variants.single { it.quality == 80 }
        val raw1080 = requireNotNull(v1080.estimatedBytes)
        val burnBvid = requireNotNull(v1080.estimateBurn(DanmakuBurnProfile.BvidIntroOnly))
        val burnAdv = requireNotNull(v1080.estimateBurn(DanmakuBurnProfile.AdvancedOnly))
        val burnReg = requireNotNull(v1080.estimateBurn(DanmakuBurnProfile.RegularOnly))
        val burnBoth = requireNotNull(v1080.estimateBurn(DanmakuBurnProfile.RegularAndAdvanced))

        assertTrue(burnBvid.nominalBytes in raw1080..(raw1080 * 1.03).toLong())
        assertTrue(burnBvid.nominalBytes < burnAdv.nominalBytes)
        assertTrue(burnAdv.nominalBytes < burnReg.nominalBytes)
        assertTrue(burnReg.nominalBytes < burnBoth.nominalBytes)
        assertTrue("Expected ~170 MB nominal, was ${burnReg.nominalBytes}", burnReg.nominalBytes in 165_000_000L..175_000_000L)
        assertTrue(burnReg.minBytes < burnReg.nominalBytes && burnReg.nominalBytes < burnReg.maxBytes)

        val v720 = variants.single { it.quality == 64 }
        val v720Bvid = requireNotNull(v720.estimateBurn(DanmakuBurnProfile.BvidIntroOnly))
        val v720Reg = requireNotNull(v720.estimateBurn(DanmakuBurnProfile.RegularOnly))
        val v720Both = requireNotNull(v720.estimateBurn(DanmakuBurnProfile.RegularAndAdvanced))
        assertTrue(v720Bvid.nominalBytes < v720Reg.nominalBytes && v720Reg.nominalBytes < v720Both.nominalBytes)
        assertTrue(v720Reg.nominalBytes > requireNotNull(v720.estimatedBytes))
        assertTrue(MediaSize.parseFrameRate("16000/672", 64) in 23.8..23.9)
        assertEquals(60.0, MediaSize.parseFrameRate("invalid", 116), 0.001)

        val durl = org.json.JSONObject(
            """{"quality":80,"timelength":120000,"durl":[{"url":"https://cdn.example/p1.flv","size":30000000,"length":120000}]}""",
        )
        val durlVariant = durl.biliVariants().single()
        val durlBvid = requireNotNull(durlVariant.estimateBurn(DanmakuBurnProfile.BvidIntroOnly))
        val durlReg = requireNotNull(durlVariant.estimateBurn(DanmakuBurnProfile.RegularOnly))
        assertTrue("Expected ~30-38 MB nominal, was ${durlReg.nominalBytes}", durlReg.nominalBytes in 28_000_000L..38_000_000L)
        assertTrue(durlBvid.nominalBytes < durlReg.nominalBytes)

        val biliItem = MediaItem("video:1", "Demo", "", "video", 1, "BV1xx411c7mD", 100, 0, 1)
        val ytItem = MediaItem("yt:1", "YT", "", "video", 0, "", 0, 0, 1, youtubeId = "abc")
        assertEquals(DanmakuBurnProfile.None, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.Off, false, false))
        assertEquals(DanmakuBurnProfile.None, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, false, false))
        assertEquals(DanmakuBurnProfile.RegularOnly, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.Off, true, false))
        assertEquals(DanmakuBurnProfile.AdvancedOnly, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, false, true))
        assertEquals(DanmakuBurnProfile.RegularAndAdvanced, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.BurnMp4, true, true))
        assertEquals(DanmakuBurnProfile.None, MediaSize.resolveBurnProfile(biliItem, BiliDanmakuFormat.EmbedMkv, true, true))
        assertEquals(DanmakuBurnProfile.None, MediaSize.resolveBurnProfile(ytItem, BiliDanmakuFormat.BurnMp4, true, true))

        val introOnlyPlaced = DanmakuLayoutEngine.layout(
            DanmakuLayoutEngine.withSourceBvidIntro(emptyList(), "BV1xx411c7mD"), 1920, 1080,
        )
        assertEquals(DanmakuBurnProfile.BvidIntroOnly, AndroidGpuDanmakuBurner.detectBurnProfile(introOnlyPlaced))

        val advWithIntroPlaced = DanmakuLayoutEngine.layout(
            DanmakuLayoutEngine.withSourceBvidIntro(
                listOf(
                    DanmakuComment(
                        2, 500, DanmakuMotion.Advanced, 28, 0xFFFFFF, "高级",
                        advanced = AdvancedDanmakuSpec(0.5f, 0.5f, 0.5f, 0.5f, true, 1f, 1f, 3000),
                    ),
                ),
                "BV1xx411c7mD",
            ),
            1920, 1080,
        )
        assertEquals(DanmakuBurnProfile.AdvancedOnly, AndroidGpuDanmakuBurner.detectBurnProfile(advWithIntroPlaced))

        assertEquals("100.0–120.0 MiB", MediaSize.formatRange(100L * 1048576, 120L * 1048576))
        assertEquals("920 KiB–1.2 MiB", MediaSize.formatRange(920L * 1024, (1.2 * 1048576).toLong()))
        val bvidSummary = MediaSize.formatSelectionSummary(
            listOf(SelectionSizeEntry(normalBytes = v1080.estimatedBytes, burnEstimate = burnBvid, burnProfile = DanmakuBurnProfile.BvidIntroOnly)),
        )
        assertTrue(bvidSummary.startsWith("仅烧录 BV 号约 "))
        assertTrue(bvidSummary.contains("–"))
        val bothSummary = MediaSize.formatSelectionSummary(
            listOf(SelectionSizeEntry(normalBytes = v1080.estimatedBytes, burnEstimate = burnBoth, burnProfile = DanmakuBurnProfile.RegularAndAdvanced)),
        )
        assertTrue(bothSummary.startsWith("普通+高级弹幕烧录约 "))
    }
}
