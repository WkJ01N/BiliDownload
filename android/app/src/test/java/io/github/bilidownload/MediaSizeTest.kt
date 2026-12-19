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
}
