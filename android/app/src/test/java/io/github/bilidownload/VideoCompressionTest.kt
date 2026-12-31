package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCompressionTest {
    @Test
    fun planCompressesHighBitrateH264Monotonically() {
        val light = VideoCompressionPolicy.plan(1920, 1080, 30.0, 8_000_000L, "video/avc", VideoCompressionPreset.Light, preferHevc = true, hevcEncoderAvailable = true)
        val balanced = VideoCompressionPolicy.plan(1920, 1080, 30.0, 8_000_000L, "video/avc", VideoCompressionPreset.Balanced, preferHevc = true, hevcEncoderAvailable = true)
        val compact = VideoCompressionPolicy.plan(1920, 1080, 30.0, 8_000_000L, "video/avc", VideoCompressionPreset.Compact, preferHevc = true, hevcEncoderAvailable = true)

        assertTrue(light.shouldCompress)
        assertTrue(balanced.shouldCompress)
        assertTrue(compact.shouldCompress)
        assertEquals(VideoCompressionCodec.Hevc, balanced.targetCodec)
        assertTrue(light.targetVideoBitrateBps > balanced.targetVideoBitrateBps)
        assertTrue(balanced.targetVideoBitrateBps > compact.targetVideoBitrateBps)
        assertTrue(light.targetVideoBitrateBps < 8_000_000)
    }

    @Test
    fun planSkipsAlreadyCompactVideoToPreserveQuality() {
        val plan = VideoCompressionPolicy.plan(1920, 1080, 30.0, 700_000L, "video/hevc", VideoCompressionPreset.Balanced, preferHevc = true, hevcEncoderAvailable = true)
        assertFalse(plan.shouldCompress)
        assertTrue(plan.skipReason.isNotBlank())
    }

    @Test
    fun shouldKeepCompressedOutputRejectsInflation() {
        assertTrue(VideoCompressionPolicy.shouldKeepCompressedOutput(100_000_000L, 62_000_000L))
        assertFalse(VideoCompressionPolicy.shouldKeepCompressedOutput(100_000_000L, 99_500_000L))
        assertFalse(VideoCompressionPolicy.shouldKeepCompressedOutput(100_000_000L, 105_000_000L))
        assertFalse(VideoCompressionPolicy.shouldKeepCompressedOutput(100_000_000L, 0L))
    }

    @Test
    fun formatSavingsAndCompressedName() {
        val text = VideoCompressionPolicy.formatSavings(100L * 1024 * 1024, 60L * 1024 * 1024)
        assertTrue(text.contains("40.0%"))
        assertTrue(VideoCompressionPolicy.compressedFileName("clip.mkv").endsWith("[已压缩].mp4"))

        val range = VideoCompressionPolicy.estimateCompressedRange(100L * 1024 * 1024, VideoCompressionPreset.Balanced, true)
        assertNotNull(range)
        assertTrue(range!!.first < range.second)
    }
}
