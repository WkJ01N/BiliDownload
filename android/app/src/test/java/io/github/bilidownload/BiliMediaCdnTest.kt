package io.github.bilidownload

import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BiliMediaCdnTest {
    @Test
    fun standardOfficialNodesPrecedeOtherHttpsAndPeerDeliveryNodes() {
        val upos = "https://upos-sz-test.bilivideo.com/video.m4s"
        val akamai = "https://upos-example.akamaized.net/video.m4s"
        val cn = "https://cn-test.bilivideo.com:443/video.m4s"
        val otherBili = "https://edge.bilivideo.com/video.m4s"
        val hdslb = "https://edge.hdslb.com/video.m4s"
        val ordinary = "https://example.net/video.m4s"
        val risky = listOf(
            "https://node.mcdn.bilivideo.cn/video.m4s",
            "https://edge.szbdyd.com/video.m4s",
            "https://edge.pcdn.example.net/video.m4s",
            "https://upos-nonstandard.bilivideo.com:8443/video.m4s",
            "https://192.0.2.1/video.m4s",
            "https://[2001:db8::1]/video.m4s",
        )

        assertEquals(
            listOf(upos, akamai, cn, otherBili, hdslb, ordinary) + risky,
            prioritizeBiliMediaUrls(risky.first(), listOf(ordinary, " ", otherBili, upos, hdslb, akamai, cn, " $upos ") + risky.drop(1)),
        )
    }

    @Test
    fun appendsMissingOfficialMirrorsWithOriginalRawPathAndQuery() {
        val signedResource = "/upgcxcode/12%2F34/video.m4s?token=a%2Bb%2f%3D&empty=&id=12"
        val upos = "https://upos-sz-test.bilivideo.com$signedResource"
        val existingMirror = "https://upos-sz-mirrorali.bilivideo.com$signedResource&backup=1"
        val pcdn = "https://node.mcdn.bilivideo.cn/v1/resource/video.m4s?sig=original"

        assertEquals(
            listOf(
                upos,
                existingMirror,
                pcdn,
                "https://upos-sz-mirrorcos.bilivideo.com$signedResource",
                "https://upos-sz-mirrorhw.bilivideo.com$signedResource",
            ),
            prioritizeBiliMediaUrls(upos, listOf(pcdn, existingMirror, existingMirror)),
        )
    }

    @Test
    fun doesNotGenerateMirrorsForPcdnPathsOrUnofficialHosts() {
        val uposResource = "https://upos-p2p.bilivideo.com/v1/resource/video.m4s?sig=original"
        val peerResource = "https://node.mcdn.bilivideo.cn/v1/resource/video.m4s?sig=original"
        val unofficial = "https://upos-test.example.org/upgcxcode/12/video.m4s?sig=original"

        assertEquals(
            listOf(uposResource, unofficial, peerResource),
            prioritizeBiliMediaUrls(peerResource, listOf(unofficial, uposResource)),
        )
    }

    @Test
    fun upgradesOnlyStandardHttpAndPreservesEscaping() {
        val resource = "/video%2Fpart.m4s?token=a%2Bb%3D"
        val expected = URI("https://edge.example.net$resource")
        assertEquals(expected, biliMediaHttpsUri(URI("http://edge.example.net$resource")))
        assertEquals(expected, biliMediaHttpsUri(URI("http://edge.example.net:80$resource")))
        assertEquals(URI("https://[2001:db8::1]$resource"), biliMediaHttpsUri(URI("http://[2001:db8::1]:80$resource")))
        assertNull(biliMediaHttpsUri(URI("http://edge.example.net:8080$resource")))
        assertNull(biliMediaHttpsUri(URI("http://edge.example.net:443$resource")))
        assertNull(biliMediaHttpsUri(URI("https://user:pass@edge.example.net$resource")))
        assertNull(biliMediaHttpsUri(URI("ftp://edge.example.net$resource")))
        assertNull(biliMediaHttpsUri(URI("//edge.example.net$resource")))
        for (host in listOf("localhost", "10.1.2.3", "127.1", "169.254.1.2", "[::ffff:192.168.1.1]", "[fe80::1]")) {
            assertNull(biliMediaHttpsUri(URI("https://$host/a")))
        }

        assertEquals(
            listOf(expected.toString(), "https://edge.example.net:8443$resource"),
            prioritizeBiliMediaUrls(
                "http://edge.example.net:8080$resource",
                listOf("not a URL", "http://edge.example.net:80$resource", expected.toString(), "https://edge.example.net:8443$resource"),
            ),
        )
    }
}
