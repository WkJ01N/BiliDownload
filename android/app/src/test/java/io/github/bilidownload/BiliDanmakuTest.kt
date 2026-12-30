package io.github.bilidownload

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream

class BiliDanmakuTest {
    @Test
    fun convertsSortedModesTimesSizesColorsAndEscapesAssText() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <i>
              <d p="1.239,1,28,1193046,0,0,0,0">  滚动 &amp; {标签}\N  </d>
              <d p="0.25,5,9,255,0,0,0,0">顶部</d>
              <d p="0.25,4,invalid,not-a-color">底部</d>
              <d p="0.25,4,100,0">另一条底部</d>
              <d p="2.5,6,25,16777215">反向</d>
            </i>
        """.trimIndent()
        val ass = requireNotNull(BiliDanmaku.toAss(xml.toByteArray()))
        assertTrue(ass.startsWith("[Script Info]\n"))
        assertTrue(ass.contains("PlayResX: 1280\nPlayResY: 720"))
        assertTrue(ass.contains("Style: Danmaku,Microsoft YaHei,25,"))
        val lines = ass.dialogues()
        assertEquals(5, lines.size)
        assertTrue(lines[0].endsWith("{\\an8\\pos(640,16)\\fs12\\c&HFF0000&}顶部"))
        assertTrue(lines[1].endsWith("{\\an2\\pos(640,704)\\fs25\\c&HFFFFFF&}底部"))
        assertTrue(lines[2].endsWith("{\\an2\\pos(640,656)\\fs40\\c&H000000&}另一条底部"))
        assertTrue(lines[3].startsWith("Dialogue: 0,0:00:01.23,0:00:09.23,"))
        assertTrue(lines[3].contains("\\an7\\move(1280,160,"))
        assertTrue(lines[3].endsWith("\\fs28\\c&H563412&}滚动 & ｛标签｝＼N"))
        assertTrue(lines[4].endsWith("{\\an7\\move(-56,208,1280,208)\\fs25\\c&HFFFFFF&}反向"))
    }

    @Test
    fun scrollingUsesFreeLanesAndPreventsAFasterCommentFromCatchingUp() {
        val xml = """
            <i>
              <d p="0,1,25,0">甲</d>
              <d p="0,2,25,0">乙</d>
              <d p="0.2,3,40,0">比前一条弹幕长很多的快速弹幕</d>
              <d p="1,1,25,0">丙</d>
              <d p="1,6,25,0">丁</d>
            </i>
        """.trimIndent()
        val lines = requireNotNull(BiliDanmaku.toAss(xml.toByteArray())).dialogues()
        assertEquals(5, lines.size)
        assertTrue(lines[0].contains("\\move(1280,160,-31,160)"))
        assertTrue(lines[1].contains("\\move(1280,208,-31,208)"))
        assertTrue(lines[2].contains("\\move(1280,256,"))
        assertTrue(lines[3].contains("\\move(1280,160,-31,160)"))
        assertTrue(lines[4].contains("\\move(-31,304,1280,304)"))
    }

    @Test
    fun fixedLanesDropOverlappingRowsAndReuseExpiredLanes() {
        val xml = """
            <i>
              <d p="0,5,25,0">顶部一</d>
              <d p="0,5,25,0">顶部二</d>
              <d p="0,5,25,0">顶部三</d>
              <d p="0.1,5,25,0">被省略</d>
              <d p="4,5,25,0">空闲后复用</d>
            </i>
        """.trimIndent()
        val lines = requireNotNull(BiliDanmaku.toAss(xml.toByteArray())).dialogues()
        assertEquals(4, lines.size)
        assertTrue(lines[0].contains("\\pos(640,16)"))
        assertTrue(lines[1].contains("\\pos(640,64)"))
        assertTrue(lines[2].contains("\\pos(640,112)"))
        assertTrue(lines[3].contains("\\pos(640,16)"))
        assertTrue(lines.none { it.contains("被省略") })
    }

    @Test
    fun rejectsMalformedDocumentsAndIgnoresUnsupportedComments() {
        val deep = ("<i><d p=\"0,1,25,0\">first</d><d p=\"1,1,25,0\">" +
            "<x>".repeat(40) + "</x>".repeat(40) + "</d></i>").toByteArray()
        assertFalse(BiliDanmaku.isXml(deep))
        assertNull(BiliDanmaku.toAss(deep))
        assertFalse(BiliDanmaku.isXml("<html/>".toByteArray()))
        assertFalse(BiliDanmaku.isXml("<i><d></i>".toByteArray()))
        assertFalse(BiliDanmaku.isXml("<!DOCTYPE i [<!ENTITY x 'test'>]><i>&x;</i>".toByteArray()))
        val xml = """
            <i><d p="invalid,1,25,0">错误时间</d><d p="-1,1,25,0">负值</d>
            <d p="-0.5,1,25,0">负的小数</d><d p="0,1">字段不足</d>
            <d p="86400.1,1,25,0">超过范围</d><d p="0,7,25,0">高级弹幕</d>
            <d p="0,1,25,0"> </d><d>没有字段</d></i>
        """.trimIndent().toByteArray()
        assertTrue(BiliDanmaku.isXml(xml))
        assertNull(BiliDanmaku.toAss(xml))
    }

    @Test
    fun preservesTheOriginalXmlBytesAcrossSupportedContentEncodings() {
        val xml = "<?xml version='1.0'?>\r\n<i><d p='0,1,25,0'>原文件</d></i>\r\n".toByteArray()
        assertArrayEquals(xml, BiliDanmaku.decode(xml, null))
        val gzip = ByteArrayOutputStream()
        GZIPOutputStream(gzip).use { it.write(xml) }
        assertArrayEquals(xml, BiliDanmaku.decode(gzip.toByteArray(), "gzip"))
        for (raw in listOf(false, true)) {
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, raw)
            val output = ByteArrayOutputStream()
            try {
                DeflaterOutputStream(output, deflater).use { it.write(xml) }
                assertArrayEquals(xml, BiliDanmaku.decode(output.toByteArray(), "deflate"))
            } finally {
                deflater.end()
            }
        }
        assertNull(BiliDanmaku.decode(xml, "br"))
    }

    @Test
    fun keepsOlderSettingsOffAndUsesTheSameVideoBasenameForEachSidecar() {
        assertEquals(BiliDanmakuFormat.Off, BiliDanmakuFormat.fromSetting(null))
        assertEquals(BiliDanmakuFormat.Off, BiliDanmakuFormat.fromSetting("unknown"))
        assertEquals(BiliDanmakuFormat.Xml, BiliDanmakuFormat.fromSetting("xml"))
        assertEquals(BiliDanmakuFormat.Ass, BiliDanmakuFormat.fromSetting("ass"))
        assertEquals("embed_mkv", BiliDanmakuFormat.EmbedMkv.setting)
        assertEquals(BiliDanmakuFormat.EmbedMkv, BiliDanmakuFormat.fromSetting(BiliDanmakuFormat.EmbedMkv.setting))
        val video = "视频.剪辑 (2).mp4"
        assertEquals("视频.剪辑 (2).xml", SidecarFormat.DanmakuXml.filename(video))
        assertEquals("视频.剪辑 (2).ass", SidecarFormat.DanmakuAss.filename(video))
        assertEquals("视频.剪辑 (2).srt", SidecarFormat.Subtitles.filename(video))
    }

    @Test
    fun usesThePublishedContainerForNamesAndPlaybackMime() {
        val item = MediaItem("video:1", "视频", "", "video", 1, "", 1, 0, 1)
        val pending = DownloadEntry("id", item, 80, outputFileName = "视频.剪辑.MP4")
        val mkv = videoContainerFilename(requireNotNull(pending.outputFileName), ".mkv")
        assertEquals("视频.剪辑.mkv", mkv)
        assertEquals("video/mp4", pending.mime)
        assertEquals(MKV_VIDEO_MIME, pending.copy(finalFileName = mkv).mime)
        assertEquals("视频.剪辑.mp4", videoContainerFilename(mkv, ".mp4"))
        assertEquals("video/mp4", pending.copy(outputFileName = mkv, finalFileName = "视频.剪辑.mp4").mime)

        val attachment = XContent("42", "example", "photo", "image", ".jpg", null, emptyList(), false, 0.0)
        val legacy = pending.copy(item = item.copy(x = attachment), outputFileName = "image.jpg", finalFileName = "provider renamed")
        assertEquals("image/jpeg", legacy.mime)
    }

    @Test
    fun protobufParsesViewAndSegAndLayoutMergesDuplicatesAndFiltersWeight() {
        val segCfg = byteArrayOf(0x08, 0xA0.toByte(), 0xFC.toByte(), 0x15, 0x10, 0x05)
        val viewReply = byteArrayOf(0x08, 0x00, 0x22, segCfg.size.toByte()) + segCfg
        val meta = DanmakuProtobuf.parseViewReply(viewReply)
        assertEquals(0, meta.state)
        assertEquals(5, meta.totalSegments)

        val textBytes = "前方高能🔥".toByteArray(Charsets.UTF_8)
        val elem = byteArrayOf(
            0x08, 101,
            0x10, 0xC4.toByte(), 0x13,
            0x18, 0x01,
            0x20, 25,
            0x28, 0xFF.toByte(), 0x99.toByte(), 0x9B.toByte(), 0x03,
            0x3A, textBytes.size.toByte(),
        ) + textBytes + byteArrayOf(0x48, 8)
        val segReply = byteArrayOf(0x0A, elem.size.toByte()) + elem
        val parsed = DanmakuProtobuf.parseSegReply(segReply)
        assertEquals(1, parsed.size)
        assertEquals(101L, parsed[0].id)
        assertEquals(2500, parsed[0].timeMs)
        assertEquals(0x66CCFF, parsed[0].rgbColor)
        assertEquals("前方高能🔥", parsed[0].text)
        assertEquals(8, parsed[0].weight)

        val comments = listOf(
            DanmakuComment(1, 1000, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", weight = 9),
            DanmakuComment(2, 1800, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", weight = 8),
            DanmakuComment(3, 2500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "哈哈哈", weight = 7),
            DanmakuComment(4, 3000, DanmakuMotion.Scroll, 25, 0xFFFFFF, "低权重刷屏", weight = 2),
            DanmakuComment(5, 3200, DanmakuMotion.Top, 25, 0xFFD966, "高能预警", weight = 10),
        )
        val style = DanmakuStyleSettings(opacity = 0.75f, displayAreaRatio = 0.5f, mergeDuplicates = true, minWeight = 5)
        val placed = DanmakuLayoutEngine.layout(comments, 1920, 1080, style)
        assertEquals(2, placed.size)
        assertEquals("哈哈哈 ×3", placed[0].text)
        assertEquals("高能预警", placed[1].text)
        assertTrue(placed.filterNot { it.isFixed }.all { it.topY < 1080 * 0.5f })
        assertEquals(BiliDanmakuFormat.BurnMp4, BiliDanmakuFormat.BurnMp4.androidFormat)
    }

    @Test
    fun protobufParsesHighLikeAttrVipColorfulAndPreviewWeightCurve() {
        val textBytes = "高赞大会员🔥".toByteArray(Charsets.UTF_8)
        val elem = byteArrayOf(
            0x08, 0xCA.toByte(), 0x01,
            0x10, 0xE8.toByte(), 0x07,
            0x18, 0x01,
            0x20, 25,
            0x28, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x07,
            0x3A, textBytes.size.toByte(),
        ) + textBytes + byteArrayOf(
            0x48, 10,
            0x68, 0x04,
            0xC0.toByte(), 0x01, 0xE1.toByte(), 0xD4.toByte(), 0x03,
        )
        val segReply = byteArrayOf(0x0A, elem.size.toByte()) + elem
        val parsed = DanmakuProtobuf.parseSegReply(segReply)
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].isHighLike)
        assertTrue(parsed[0].isVipGradual)

        val ass = DanmakuLayoutEngine.toStyledAss(
            DanmakuLayoutEngine.layout(parsed, 1280, 720),
            1280,
            720,
        )
        assertTrue(ass.contains("\\c&H5CD1FF&"))
        assertTrue(ass.contains("\\p1"))
        assertTrue(ass.contains("9972FB"))

        val samples = DanmakuLayoutEngine.samplePreviewComments()
        assertEquals(12, samples.size)
        var prevCount = Int.MAX_VALUE
        for (w in 0..10) {
            val placed = DanmakuLayoutEngine.layout(samples, 640, 360, DanmakuStyleSettings(minWeight = w, displayAreaRatio = 1.0f))
            assertTrue("Expected strict decrease at weight=$w", placed.size < prevCount)
            assertTrue("Preview must stay non-empty at weight=$w", placed.isNotEmpty())
            prevCount = placed.size
        }
        val top = DanmakuLayoutEngine.layout(samples, 640, 360, DanmakuStyleSettings(minWeight = 10, displayAreaRatio = 1.0f))
        assertEquals(1, top.size)
        assertTrue(top[0].isHighLike)
    }

    @Test
    fun hapticPolicyAndSliderSnapPrecisionBehaveAsConfigured() {
        for (kind in AppHapticKind.entries) {
            assertFalse(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Off, kind))
            assertTrue(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Full, kind))
        }
        assertTrue(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Light, AppHapticKind.Toggle))
        assertTrue(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Light, AppHapticKind.NavSwitch))
        assertTrue(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Light, AppHapticKind.QuickFab))
        assertFalse(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Light, AppHapticKind.SliderTick))
        assertFalse(AppHapticPolicy.shouldFire(HapticFeedbackLevel.Light, AppHapticKind.ButtonClick))

        assertEquals(0.85f, io.github.bilidownload.ui.components.snapSliderValue(0.83f, 0.25f..1.0f, 0.05f), 0.0001f)
        assertEquals(0.83f, io.github.bilidownload.ui.components.snapSliderValue(0.83f, 0.25f..1.0f, 0.01f), 0.0001f)
        assertEquals(237f, io.github.bilidownload.ui.components.snapSliderValue(237.2f, 200f..520f, 1f), 0.0001f)
        assertEquals(240f, io.github.bilidownload.ui.components.snapSliderValue(237.2f, 200f..520f, 20f), 0.0001f)
    }

    @Test
    fun sourceBvidIntroAndPlatformBrandPaletteBehaveCorrectly() {
        val base = listOf(DanmakuComment(10, 500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "普通弹幕", weight = 5))
        val enabled = DanmakuStyleSettings(opacity = 0.72f, minWeight = 10, showSourceBvidIntro = true)
        val withIntro = DanmakuLayoutEngine.withSourceBvidIntro(base, "BV1xx411c7mD", enabled)
        assertEquals(2, withIntro.size)
        assertEquals("原视频：BV1xx411c7mD", withIntro[0].text)
        assertEquals(0, withIntro[0].timeMs)
        val placed = DanmakuLayoutEngine.layout(withIntro, 1280, 720, enabled)
        assertEquals(1, placed.size)
        assertEquals("原视频：BV1xx411c7mD", placed[0].text)
        assertEquals(0.72f, placed[0].opacity, 0.001f)

        val disabled = enabled.copy(showSourceBvidIntro = false)
        assertEquals(1, DanmakuLayoutEngine.withSourceBvidIntro(base, "BV1xx411c7mD", disabled).size)

        val fallback = androidx.compose.ui.graphics.Color.Gray
        val douyin = io.github.bilidownload.ui.components.PlatformBrandPalette.resolve("抖音", isDark = true, fallback, fallback)
        assertEquals(2, douyin.gradientBorderColors?.size)
        val xDark = io.github.bilidownload.ui.components.PlatformBrandPalette.resolve("X", isDark = true, fallback, fallback)
        assertTrue(xDark.borderColor != null)
        val xLight = io.github.bilidownload.ui.components.PlatformBrandPalette.resolve("X", isDark = false, fallback, fallback)
        assertTrue(xLight.borderColor == null)

        // Abbreviated badges for compact/multi-select modes
        assertEquals("B站", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("Bilibili"))
        assertEquals("YT", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("YouTube"))
        assertEquals("YT音乐", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("YT Music"))
        assertEquals("SC", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("SoundCloud"))
        assertEquals("网易云", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("网易云音乐"))
        assertEquals("抖音", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("抖音"))
        assertEquals("X", io.github.bilidownload.ui.components.PlatformBrandPalette.shortLabel("X"))
    }

    @Test
    fun customAccentGeneratorPerformancePresetsAndTipsCatalogWork() {
        assertEquals(31, PageFooters.queueTips.size)
        assertTrue(PageFooters.queueTips.all { it.isNotBlank() && '·' !in it })
        assertEquals("这里是可以点的哟", PageFooters.queueTips[PageFooters.clickableHintTipIndex])
        assertTrue(PageFooters.isClickableHintTip(PageFooters.clickableHintTipIndex))
        assertFalse(PageFooters.isClickableHintTip(0))
        assertEquals(1.0, PageFooters.queueTipWeight(PageFooters.clickableHintTipIndex, 0), 0.001)
        assertEquals(0.20, PageFooters.queueTipWeight(PageFooters.clickableHintTipIndex, 1), 0.001)
        assertEquals(0.10, PageFooters.queueTipWeight(PageFooters.clickableHintTipIndex, 5), 0.001)
        assertEquals(1.0, PageFooters.queueTipWeight(0, 5), 0.001)

        val rng0 = kotlin.random.Random(42)
        val rng1 = kotlin.random.Random(42)
        var hitsBefore = 0
        var hitsAfter = 0
        repeat(4000) {
            val next0 = PageFooters.nextQueueTipIndex(0, 0, rng0)
            assertTrue(next0 != 0)
            if (PageFooters.isClickableHintTip(next0)) hitsBefore++
            val next1 = PageFooters.nextQueueTipIndex(0, 2, rng1)
            assertTrue(next1 != 0)
            if (PageFooters.isClickableHintTip(next1)) hitsAfter++
        }
        assertTrue("Expected clickable hint hits to drop sharply: before=$hitsBefore, after=$hitsAfter", hitsAfter < hitsBefore / 3)

        val netscape = """
            # Netscape HTTP Cookie File
            #HttpOnly_.youtube.com	TRUE	/	TRUE	0	SAPISID	abc123/xyz
            .youtube.com	TRUE	/	TRUE	100	EXPIRED	old
            .x.com	TRUE	/	TRUE	0	auth_token	tok999
            .x.com	TRUE	/	TRUE	0	ct0	csrf888
        """.trimIndent()
        val parsedCookies = PlatformProfileProbe.parseNetscapeCookies(netscape, nowSeconds = 1_700_000_000L)
        assertEquals("abc123/xyz", parsedCookies["SAPISID"])
        assertFalse(parsedCookies.containsKey("EXPIRED"))
        assertEquals("tok999", parsedCookies["auth_token"])
        assertEquals("csrf888", parsedCookies["ct0"])

        val sapisidHash = PlatformProfileProbe.buildYoutubeSapisidHash("abc123/xyz", 1_700_000_000L)
        assertTrue(sapisidHash.startsWith("SAPISIDHASH 1700000000_"))
        assertEquals("SAPISIDHASH 1700000000_".length + 40, sapisidHash.length)

        val ytJson = """{"actions":[{"openPopupAction":{"popup":{"multiPageMenuRenderer":{"header":{"activeAccountHeaderRenderer":{"accountName":{"simpleText":"Rain Forest"},"channelHandle":{"simpleText":"@rainforest"}}}}}}}]}"""
        assertEquals("Rain Forest", PlatformProfileProbe.parseYoutubeAccountMenuUsername(ytJson))
        assertEquals("@rain_x", PlatformProfileProbe.parseXAccountUsername("""{"name":"Rain","screen_name":"rain_x"}"""))
        assertEquals("@rain_x", PlatformProfileProbe.parseXAccountUsername("""{"name":"rain_x","screen_name":"rain_x"}"""))
        assertEquals("@only_handle", PlatformProfileProbe.parseXAccountUsername("""{"screen_name":"only_handle"}"""))
        assertEquals(null, PlatformProfileProbe.cleanUsername("Sign in"))
        assertEquals(null, PlatformProfileProbe.cleanUsername("登录"))

        // Official Bilibili Pink #FB7299
        assertEquals(androidx.compose.ui.graphics.Color(0xFFFB7299), AccentPreset.Pink.swatchColor)
        assertEquals(0x33AACC, AccentPreset.parseCustomRgb("Custom:#33aacc"))
        assertEquals(null, AccentPreset.parseCustomRgb("Custom:#ZZZZZZ"))
        assertEquals("Custom:#FB7299", AccentPreset.formatCustomKey(0xFB7299))
        val hsl = CustomAccentGenerator.rgbToHsl(0xFB7299)
        val roundTrip = CustomAccentGenerator.hslToRgb(hsl[0], hsl[1], hsl[2])
        assertTrue(kotlin.math.abs(((roundTrip shr 16) and 0xFF) - 0xFB) <= 2)

        assertEquals(PerformancePreset.Low, VisualPerformanceSettings.forPreset(PerformancePreset.Low).matchingPreset())
        assertEquals(PerformancePreset.Balanced, VisualPerformanceSettings.forPreset(PerformancePreset.Balanced).matchingPreset())
        assertEquals(PerformancePreset.High, VisualPerformanceSettings.forPreset(PerformancePreset.High).matchingPreset())
        val customPerf = VisualPerformanceSettings(
            navRealtimeBlur = false,
            scrubberSoftBlur = true,
            richListAnimations = false,
            coverQuality = CoverQualityPreset.High,
        )
        assertEquals(PerformancePreset.Custom, customPerf.matchingPreset())

        // Luminous Amber swatch #F5A623 (not dark brown #AB6400)
        assertEquals(androidx.compose.ui.graphics.Color(0xFFF5A623), AccentPreset.Amber.swatchColor)
        assertTrue(CustomAccentGenerator.relativeLuminance(0xF5A623) > 0.40f)

        // Selection floating top bar collapse math: monotonic & continuous across header->filters boundary
        val range = 300f
        val headerH = 150
        assertEquals(0f, io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(0, 0, headerH, range), 0.0001f)
        val atMidHeader = io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(0, 75, headerH, range)
        assertEquals(0.25f, atMidHeader, 0.0001f)
        val beforeBoundary = io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(0, headerH - 1, headerH, range)
        val atBoundary = io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(1, 0, headerH, range)
        assertTrue(atBoundary > beforeBoundary)
        assertEquals(0.50f, atBoundary, 0.0001f)
        assertEquals(1f, io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(1, 150, headerH, range), 0.0001f)
        assertEquals(1f, io.github.bilidownload.ui.components.computeSelectionHeaderCollapse(5, 0, headerH, range), 0.0001f)
    }

    @Test
    fun gpuDanmakuBurnBitrateTracksMeasuredSourceWithoutBloating() {
        // 1080p30 AVC 10-minute video at ~1.8 Mbps + 128 kbps audio (~144.6 MB total)
        val measured = AndroidGpuDanmakuBurner.measureSourceVideoBitrateBps(
            fileSizeBytes = 144_600_000L,
            durationUs = 600_000_000L,
            containerVideoBitrateBps = 0,
            containerAudioBitrateBps = 0,
            hasAudio = true,
        )
        assertTrue("Measured bitrate should be ~1.8 Mbps, was $measured", measured in 1_750_000L..1_850_000L)
        val targetAvc = AndroidGpuDanmakuBurner.computeTargetBitrate(1920, 1080, 30, measured, "video/avc")
        assertTrue("AVC target should stay near 1.05x source (~1.9 Mbps), was $targetAvc", targetAvc in 1_800_000..2_100_000)

        // 1080p60 HEVC source at 3.2 Mbps should target ~1.18x (~3.78 Mbps), not old 16.2 Mbps bloat
        val targetHevc = AndroidGpuDanmakuBurner.computeTargetBitrate(1920, 1080, 60, 3_200_000L, "video/hevc")
        assertTrue("HEVC 1080p60 target should be ~3.78 Mbps, was $targetHevc", targetHevc in 3_500_000..4_200_000)

        // Ultra-low bitrate static video respects crisp danmaku floor without exploding
        val targetStatic = AndroidGpuDanmakuBurner.computeTargetBitrate(1920, 1080, 30, 350_000L, "video/avc")
        assertTrue("Low-bitrate floor should stay ~1.2 Mbps, was $targetStatic", targetStatic in 1_000_000..1_500_000)

        // Missing metadata fallback uses compact sublinear heuristic (~3.4 Mbps for 1080p30)
        val targetFallback = AndroidGpuDanmakuBurner.computeTargetBitrate(1920, 1080, 30, 0L, null)
        assertTrue("1080p30 fallback should be ~3.4 Mbps, was $targetFallback", targetFallback in 3_000_000..4_000_000)
    }

    @Test
    fun danmakuDefaultsPreviewFontScaleAndDualVideoFilePolicyWork() {
        assertEquals(1.0f, DanmakuStyleSettings.DEFAULT.opacity, 0.0001f)
        assertEquals(0.9f, DanmakuStyleSettings.DEFAULT.fontScale, 0.0001f)

        val sample = DanmakuLayoutEngine.samplePreviewComments()
        val px06 = DanmakuLayoutEngine.layout(sample, 1920, 1080, DanmakuStyleSettings(fontScale = 0.6f)).first().fontPx
        val px09 = DanmakuLayoutEngine.layout(sample, 1920, 1080, DanmakuStyleSettings(fontScale = 0.9f)).first().fontPx
        val px15 = DanmakuLayoutEngine.layout(sample, 1920, 1080, DanmakuStyleSettings(fontScale = 1.5f)).first().fontPx
        assertTrue("Font scale must increase smoothly from 0.6x ($px06) -> 0.9x ($px09) -> 1.5x ($px15)", px06 < px09 && px09 < px15)

        val item = MediaItem(id = "v1", title = "测试视频", partTitle = "", kind = "video", aid = 1, bvid = "BV1xx411c7mD", cid = 1, episodeId = 0, index = 1)
        val bothEntry = DownloadEntry(
            id = "e1", item = item, quality = 80, state = "Completed",
            uri = "content://media/orig", fileSizeBytes = 40_000_000L,
            danmakuVideoUri = "content://media/dm", danmakuVideoFileSizeBytes = 45_000_000L,
        )
        val states = mapOf<String?, CompletedFileState>(
            "content://media/orig" to CompletedFileState.Available,
            "content://media/dm" to CompletedFileState.Available,
        )
        val sizes = mapOf<String?, Long?>(
            "content://media/orig" to 40_000_000L,
            "content://media/dm" to 45_000_000L,
        )
        assertEquals(85_000_000L, CompletedVideoFiles.totalDisplaySizeBytes(bothEntry, states, sizes))

        val bothSummaries = CompletedVideoFiles.summarizeDeletable(listOf(bothEntry), states, sizes)
        assertTrue(CompletedVideoFiles.needsVariantChoice(bothSummaries))
        assertEquals(listOf("content://media/orig", "content://media/dm"), CompletedVideoFiles.resolveUrisToDelete(bothSummaries, DeleteVideoFileScope.Both)["e1"])
        assertEquals(listOf("content://media/orig"), CompletedVideoFiles.resolveUrisToDelete(bothSummaries, DeleteVideoFileScope.OriginalOnly)["e1"])
        assertEquals(listOf("content://media/dm"), CompletedVideoFiles.resolveUrisToDelete(bothSummaries, DeleteVideoFileScope.DanmakuOnly)["e1"])

        val origOnlyEntry = bothEntry.copy(danmakuVideoUri = null, danmakuVideoFileSizeBytes = null)
        val origOnlySummaries = CompletedVideoFiles.summarizeDeletable(listOf(origOnlyEntry), states, sizes)
        assertFalse(CompletedVideoFiles.needsVariantChoice(origOnlySummaries))

        // Keeping record when deleting ONLY original promotes danmaku video to primary
        val promoted = CompletedVideoFiles.applyKeptEntryFileDeletion(
            entry = bothEntry.copy(finalFileName = "测试视频.mp4"),
            deletedOriginal = true,
            deletedDanmaku = false,
        )
        assertEquals("content://media/dm", promoted.uri)
        assertEquals(45_000_000L, promoted.fileSizeBytes)
        assertEquals("测试视频 [弹幕].mp4", promoted.finalFileName)
        assertNull(promoted.danmakuVideoUri)
        assertNull(promoted.danmakuVideoFileSizeBytes)

        // Keeping record when deleting ONLY danmaku preserves original cleanly
        val origKept = CompletedVideoFiles.applyKeptEntryFileDeletion(
            entry = bothEntry.copy(finalFileName = "测试视频.mp4"),
            deletedOriginal = false,
            deletedDanmaku = true,
        )
        assertEquals("content://media/orig", origKept.uri)
        assertEquals(40_000_000L, origKept.fileSizeBytes)
        assertNull(origKept.danmakuVideoUri)
        assertNull(origKept.danmakuVideoFileSizeBytes)
    }

    @Test
    fun mode7AdvancedDanmakuParsesProtobufSpecialDmsXmlMotionAndAss() {
        // 1) DmWebViewReply field 6 (specialDms)
        val specialUrl = "https://i0.hdslb.com/bfs/dm/special-sample.so"
        val urlBytes = specialUrl.toByteArray(Charsets.UTF_8)
        val viewReply = byteArrayOf(0x08, 0x00, 0x22, 0x02, 0x10, 0x03, 0x32, urlBytes.size.toByte()) + urlBytes
        val meta = DanmakuProtobuf.parseViewReply(viewReply)
        assertEquals(0, meta.state)
        assertEquals(3, meta.totalSegments)
        assertEquals(listOf(specialUrl), meta.specialDms)

        // 2) Mode 7 DanmakuElem with normalized coords, fade, rotateZ/Y, move delay, outline=false, font, SVG path, literal newline
        val jsonPayload = "[\"0.1\",\"0.2\",\"1-0\",4.0,\"第一行\n第二行\",-15,30,\"0.8\",\"0.6\",2000,500,false,\"SimHei\",false,\"M0.1,0.2L0.5,0.2L0.5,0.6\"]"
        val contentBytes = jsonPayload.toByteArray(Charsets.UTF_8)
        fun varint(v: Int): ByteArray {
            val out = ArrayList<Byte>()
            var u = v
            while (u >= 0x80) { out += ((u and 0x7F) or 0x80).toByte(); u = u ushr 7 }
            out += u.toByte()
            return out.toByteArray()
        }
        val elem = byteArrayOf(
            0x08, 0xE7.toByte(), 0x07, // id = 999
            0x10, 0xE8.toByte(), 0x07, // progress = 1000ms
            0x18, 0x07,                // mode = 7
            0x20, 40,                  // fontsize = 40
            0x28, 0xFF.toByte(), 0x99.toByte(), 0x99.toByte(), 0x03,
            0x3A,
        ) + varint(contentBytes.size) + contentBytes + byteArrayOf(0x48, 0)
        val segReply = byteArrayOf(0x0A) + varint(elem.size) + elem
        val parsed = DanmakuProtobuf.parseSegReply(segReply).single()
        assertEquals(DanmakuMotion.Advanced, parsed.motion)
        assertEquals("第一行\n第二行", parsed.text)
        val spec = parsed.advanced!!
        assertTrue(spec.normalizedCoords)
        assertEquals(-15f, spec.rotateZDeg, 0.01f)
        assertEquals(30f, spec.rotateYDeg, 0.01f)
        assertFalse(spec.hasOutline)
        assertEquals("SimHei", spec.fontFamily)
        assertEquals(3, spec.pathPoints!!.size)

        // 3) Toggle OFF excludes advanced danmaku
        assertTrue(DanmakuLayoutEngine.layout(listOf(parsed), 1920, 1080, DanmakuStyleSettings(includeAdvancedDanmaku = false)).isEmpty())

        // 4) Toggle ON lays out advanced danmaku even at minWeight=10, and interpolates path & opacity
        val onStyle = DanmakuStyleSettings(opacity = 0.8f, minWeight = 10, includeAdvancedDanmaku = true)
        val placed = DanmakuLayoutEngine.layout(listOf(parsed), 1000, 1000, onStyle).single()
        assertTrue(placed.isAdvanced)
        assertEquals(1000, placed.startMs)
        assertEquals(5000, placed.endMs)
        val (xBefore, yBefore) = placed.currentPosition(1200)
        assertEquals(100f, xBefore, 0.5f)
        assertEquals(200f, yBefore, 0.5f)
        val (xMid, yMid) = placed.currentPosition(2500)
        assertEquals(500f, xMid, 0.5f)
        assertEquals(200f, yMid, 0.5f)
        assertEquals(0.4f, placed.currentOpacity(3000), 0.02f)

        // 5) ASS export emits layer 2, \frz, \fry, \bord0, \fnSimHei, \N, and multi-segment \move
        val ass = DanmakuLayoutEngine.toStyledAss(listOf(placed), 1000, 1000, onStyle)
        assertTrue(ass.contains("Dialogue: 2,"))
        assertTrue(ass.contains("\\frz15"))
        assertTrue(ass.contains("\\fry-30"))
        assertTrue(ass.contains("\\bord0"))
        assertTrue(ass.contains("\\fnSimHei"))
        assertTrue(ass.contains("第一行\\N第二行"))
        assertTrue(ass.contains("\\move(100,200,500,200)"))
        assertTrue(ass.contains("\\move(500,200,500,600)"))

        // 6) XML Mode 7 parsing
        val xml = "<i><d p=\"2.5,7,36,16777215,0,0,0,0\">[100,150,\"0.9-0.3\",3.0,\"XML高级/n换行\",12]</d></i>"
        val xmlParsed = BiliDanmaku.parseXmlComments(xml.toByteArray(Charsets.UTF_8))!!.single()
        assertEquals(DanmakuMotion.Advanced, xmlParsed.motion)
        assertEquals("XML高级\n换行", xmlParsed.text)
        assertFalse(xmlParsed.advanced!!.normalizedCoords)

        // 7) Comma-separated font list & 3-tier Mode 7 stage inference
        val multiFont = DanmakuProtobuf.parseAdvancedSpec("[1,765,\"1-1\",1.7,\"初音ミク\",0,0,850,1,1400,0,1,\"SimHei, \\\"Microsoft JhengHei\\\"\",0]")!!
        assertEquals("SimHei", multiFont.second.fontFamily)
        val staged = DanmakuLayoutEngine.layout(
            listOf(DanmakuComment(77, 500, DanmakuMotion.Advanced, 110, 0x019899, multiFont.first, advanced = multiFont.second)),
            1920,
            1080,
        ).single()
        assertTrue(staged.endX in 1270f..1280f)
    }

    @Test
    fun mode9BasPathAndTextParseTimelineSvgCommandsAndRespectToggle() {
        val basScript = """
            // Bad Apple style BAS path + text
            let empty0 = path {
                d = ""
                viewBox = "0 0 4800 3600"
                width = 100%
                alpha = 0
            }
            set empty0 {} 0ms
            then set empty0 { alpha = 0.95 } 0ms
            then set empty0 {} 66ms

            let p44 = path {
                d = "M 0 1800 l 0 1800 859 0 c 14 -53 28 -137 32 -187 12 -180 53 -335 120 -459 z"
                viewBox = "0 0 4800 3600"
                width = 100%
                alpha = 0
            }
            set p44 {} 1000ms
            then set p44 { alpha = 0.95 } 0ms
            then set p44 {} 66ms
            then set p44 { alpha = 0 } 34ms

            def text title1 {
                content = "Bad Apple!!"
                x = 50%
                y = 10%
                fontSize = 36
                color = 0xFF6699
                alpha = 0
            }
            set title1 { alpha = 1 } 500ms
            then set title1 { x = 60%, alpha = 0 } 500ms
        """.trimIndent()

        val parsed = BasDanmakuParser.parseScript(12345L, 3000, basScript)
        assertEquals(2, parsed.size)
        val pathComment = parsed.single { it.motion == DanmakuMotion.BasPath }
        assertEquals(4000, pathComment.timeMs)
        assertEquals(4800f, pathComment.basPath!!.viewBoxWidth, 0.01f)
        assertEquals(3600f, pathComment.basPath!!.viewBoxHeight, 0.01f)

        val segs = SvgPathParser.parse(pathComment.basPath!!.svgPathData)
        assertEquals(6, segs.size)
        assertEquals(SvgPathParser.CMD_MOVE, segs[0].command)
        assertEquals(SvgPathParser.CMD_LINE, segs[1].command)
        assertEquals(SvgPathParser.CMD_LINE, segs[2].command)
        assertEquals(SvgPathParser.CMD_CUBIC, segs[3].command)
        assertEquals(SvgPathParser.CMD_CUBIC, segs[4].command)
        assertEquals(SvgPathParser.CMD_CLOSE, segs[5].command)

        assertTrue(DanmakuLayoutEngine.layout(parsed, 1440, 1080, DanmakuStyleSettings(includeAdvancedDanmaku = false)).isEmpty())

        val placed = DanmakuLayoutEngine.layout(parsed, 1440, 1080, DanmakuStyleSettings(opacity = 1.0f, includeAdvancedDanmaku = true))
        assertEquals(2, placed.size)
        val placedPath = placed.single { it.basPath != null }
        assertEquals(4000, placedPath.startMs)
        assertEquals(4100, placedPath.endMs)
        assertEquals(0.95f, placedPath.sampleBasState(4030).alpha, 0.02f)
        assertTrue(placedPath.sampleBasState(4083).alpha in 0.40f..0.55f)

        val ass = DanmakuLayoutEngine.toStyledAss(placed, 1440, 1080)
        assertTrue(ass.contains("Bad Apple!!"))

        // Regular-only vs Advanced-only split selection (with BV intro preserved)
        val mixed = DanmakuLayoutEngine.withSourceBvidIntro(
            listOf(
                DanmakuComment(1, 500, DanmakuMotion.Scroll, 25, 0xFFFFFF, "普通弹幕", weight = 8),
                pathComment,
            ),
            "BV1ZxtSzdEPn",
            DanmakuStyleSettings(showSourceBvidIntro = true),
        )
        val advOnly = DanmakuLayoutEngine.layout(
            mixed, 1440, 1080,
            DanmakuStyleSettings(showSourceBvidIntro = true, includeRegularDanmaku = false, includeAdvancedDanmaku = true),
        )
        assertEquals(2, advOnly.size)
        assertTrue(advOnly.any { it.text == "原视频：BV1ZxtSzdEPn" })
        assertTrue(advOnly.any { it.basPath != null })
        assertFalse(advOnly.any { it.text == "普通弹幕" })

        val regOnly = DanmakuLayoutEngine.layout(
            mixed, 1440, 1080,
            DanmakuStyleSettings(showSourceBvidIntro = false, includeRegularDanmaku = true, includeAdvancedDanmaku = false),
        )
        assertTrue(regOnly.any { it.text == "普通弹幕" })
        assertFalse(regOnly.any { it.basPath != null })
    }

    @Test
    fun externalCookieDetectionRejectsGuestCookiesAndParsesAllPlatformProfiles() {
        val douyinGuest = listOf("passport_csrf_token=abc1234567890; ttwid=1%7Cguest_token; s_v_web_id=verify_12345")
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Douyin, douyinGuest))
        assertTrue(runCatching {
            YoutubeCookies.fromExternalWebViewCookies(BridgePlatform.Douyin, listOf("douyin.com" to douyinGuest.first()))
        }.isFailure)

        val douyinAuthed = listOf("passport_csrf_token=abc1234567890; sessionid=a1b2c3d4e5f67890")
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Douyin, douyinAuthed))

        val pixivGuest = listOf("PHPSESSID=9f8e7d6c5b4a3210fedcba9876543210")
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Pixiv, pixivGuest))
        assertNull(PlatformProfileProbe.extractPixivUserId("9f8e7d6c5b4a3210fedcba9876543210"))

        val pixivAuthed = listOf("PHPSESSID=12345678_aBcDeFgHiJkLmNoPqR")
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Pixiv, pixivAuthed))
        assertEquals("12345678", PlatformProfileProbe.extractPixivUserId("12345678_aBcDeFgHiJkLmNoPqR"))

        val xhsGuest = listOf("a1=guest_a1_1234567890; webId=guest_webid_1234567890; web_session=030037a1234567890abcdef1234567890")
        assertFalse(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Xiaohongshu, xhsGuest))
        val xhsAuthed = listOf("web_session=040069a1234567890abcdef1234567890")
        assertTrue(YoutubeCookies.hasExternalAuthCookies(BridgePlatform.Xiaohongshu, xhsAuthed))

        val ytAuth = requireNotNull(
            PlatformProfileProbe.buildYoutubeAuthorizationHeader(
                mapOf("SAPISID" to "s1", "__Secure-1PAPISID" to "s2", "__Secure-3PAPISID" to "s3"),
                1_700_000_000L,
            ),
        )
        assertTrue(ytAuth.contains("SAPISIDHASH "))
        assertTrue(ytAuth.contains("SAPISID1PHASH "))
        assertTrue(ytAuth.contains("SAPISID3PHASH "))
        assertEquals("@creator_handle", PlatformProfileProbe.parseYoutubeHtmlUsername("""{"channelHandle":{"simpleText":"@creator_handle"}}"""))
        assertEquals(
            "@alice_x",
            PlatformProfileProbe.parseXHomeHtmlUsername(
                """window.__INITIAL_STATE__={"entities":{"users":{"entities":{"987654":{"name":"Alice","screen_name":"alice_x"}}}}}""",
                "u%3D987654",
            ),
        )
        assertEquals("抖音达人", PlatformProfileProbe.parseDouyinAccountUsername("""{"message":"success","data":{"screen_name":"抖音达人","error_code":0}}"""))
        assertNull(PlatformProfileProbe.parseDouyinAccountUsername("""{"message":"error","data":{"error_code":8,"screen_name":"ignored"}}"""))
        assertEquals("小红书薯队长", PlatformProfileProbe.parseXiaohongshuAccountUsername("""{"success":true,"data":{"guest":false,"nickname":"小红书薯队长"}}"""))
        assertNull(PlatformProfileProbe.parseXiaohongshuAccountUsername("""{"success":true,"data":{"guest":true,"nickname":"游客"}}"""))
        assertEquals("Jane Doe (@janedoe)", PlatformProfileProbe.parseInstagramAccountUsername("""{"user":{"full_name":"Jane Doe","username":"janedoe"}}"""))
        assertEquals("PixivArtist", PlatformProfileProbe.parsePixivAccountUsername("""{"error":false,"body":{"user_status":{"is_logged_in":true,"user_name":"PixivArtist"}}}"""))
        assertNull(PlatformProfileProbe.parsePixivAccountUsername("""{"error":false,"body":{"user_status":{"is_logged_in":false,"user_name":"Ghost"}}}"""))
        assertEquals("PixivProfileName", PlatformProfileProbe.parsePixivAccountUsername("""{"error":false,"body":{"userId":"12345678","name":"PixivProfileName"}}"""))
        assertNull(PlatformProfileProbe.cleanUsername("Avatar image"))
    }

    private fun String.dialogues(): List<String> = lineSequence().filter { it.startsWith("Dialogue: ") }.toList()
}
