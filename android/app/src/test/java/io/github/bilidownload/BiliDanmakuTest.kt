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

    private fun String.dialogues(): List<String> = lineSequence().filter { it.startsWith("Dialogue: ") }.toList()
}
