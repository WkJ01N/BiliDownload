package io.github.bilidownload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverSamplingTest {
    @Test
    fun downsamplesFullHdToThumbAndBannerBuckets() {
        assertEquals(4, computeCoverSampleSize(1920, 1080, CoverDecodeSize.Thumb.maxWidthPx, CoverDecodeSize.Thumb.maxHeightPx))
        assertEquals(2, computeCoverSampleSize(1920, 1080, CoverDecodeSize.Banner.maxWidthPx, CoverDecodeSize.Banner.maxHeightPx))
    }

    @Test
    fun keepsSampleSizeOneForSmallOrInvalidDimensions() {
        assertEquals(1, computeCoverSampleSize(320, 180, CoverDecodeSize.Thumb.maxWidthPx, CoverDecodeSize.Thumb.maxHeightPx))
        assertEquals(1, computeCoverSampleSize(0, 0, CoverDecodeSize.Banner.maxWidthPx, CoverDecodeSize.Banner.maxHeightPx))
        assertEquals(1, computeCoverSampleSize(-10, 500, CoverDecodeSize.Thumb.maxWidthPx, CoverDecodeSize.Thumb.maxHeightPx))
    }

    @Test
    fun capsDecodedPixelsForExtremeAspectRatiosWithoutOverflow() {
        for ((width, height) in listOf(16_000 to 800, 800 to 16_000, Int.MAX_VALUE to 1, Int.MAX_VALUE to Int.MAX_VALUE)) {
            for (bucket in CoverDecodeSize.entries) {
                val sample = computeCoverSampleSize(width, height, bucket.maxWidthPx, bucket.maxHeightPx)
                assertTrue(sample > 0 && sample.countOneBits() == 1)
                val pixels = ((width + sample.toLong() - 1) / sample) * ((height + sample.toLong() - 1) / sample)
                assertTrue(pixels in 1L..1_048_576L)
            }
        }
    }

    @Test
    fun separatesThumbAndBannerCacheKeys() {
        val url = "https://i0.hdslb.com/bfs/archive/sample.jpg"
        assertNotEquals(
            coverCacheKey(url, CoverDecodeSize.Thumb),
            coverCacheKey(url, CoverDecodeSize.Banner),
        )
    }
}
