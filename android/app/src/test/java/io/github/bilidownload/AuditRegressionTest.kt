package io.github.bilidownload

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class AuditRegressionTest {

    @Test
    fun neteaseDownloadResumesValidatesRangeAndRecoversFrom416() {
        val payload = ByteArray(16_384) { (it * 37 + 11).toByte() }
        val requests = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/song.flac") { exchange ->
            val count = requests.incrementAndGet()
            val range = exchange.requestHeaders.getFirst("Range")
            exchange.responseHeaders.add("ETag", "\"track-v1\"")
            when (count) {
                1 -> {
                    // Simulate premature truncation mid-transfer.
                    exchange.responseHeaders.add("Content-Type", "audio/flac")
                    exchange.sendResponseHeaders(200, payload.size.toLong())
                    exchange.responseBody.use { it.write(payload, 0, 4096) }
                }
                2 -> {
                    assertEquals("bytes=4096-", range)
                    assertEquals("\"track-v1\"", exchange.requestHeaders.getFirst("If-Range"))
                    // Simulate 416 range error to verify clean reset and full retry.
                    exchange.sendResponseHeaders(416, -1)
                    exchange.responseBody.close()
                }
                else -> {
                    assertNull(range)
                    exchange.sendResponseHeaders(200, payload.size.toLong())
                    exchange.responseBody.use { it.write(payload) }
                }
            }
        }
        server.start()
        val dir = Files.createTempDirectory("netease-resume-test").toFile()
        try {
            val dest = File(dir, "netease-1.flac")
            val source = NeteaseDownloadSource("1", "lossless", ".flac", 999_000, payload.size.toLong(), "")
            runBlocking {
                downloadWithResume(
                    url = "http://127.0.0.1:${server.address.port}/song.flac",
                    destination = dest,
                    source = source,
                    transfer = null,
                    onProgress = { _, _ -> },
                    openConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
                    upgradeToHttps = false,
                )
            }
            assertArrayEquals(payload, dest.readBytes())
            assertFalse(File(dir, "netease-1.flac.part").exists())
            assertFalse(File(dir, "netease-1.flac.part.json").exists())
            assertEquals(3, requests.get())
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun neteaseDownloadResumesCleanlyVia206ContentRange() {
        val payload = ByteArray(12_000) { (it * 13 + 5).toByte() }
        val requests = AtomicInteger(0)
        val seenRanges = mutableListOf<String?>()
        val seenIfRanges = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/resume.mp3") { exchange ->
            val count = requests.incrementAndGet()
            val range = exchange.requestHeaders.getFirst("Range")
            val ifRange = exchange.requestHeaders.getFirst("If-Range")
            seenRanges += range
            seenIfRanges += ifRange
            exchange.responseHeaders.add("ETag", "\"etag-1\"")
            if (count == 1) {
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use {
                    it.write(payload, 0, 5000)
                    it.flush()
                }
            } else {
                val start = range?.removePrefix("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                val rest = payload.size - start
                exchange.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                exchange.sendResponseHeaders(206, rest.toLong())
                exchange.responseBody.use { it.write(payload, start, rest) }
            }
        }
        server.start()
        val dir = Files.createTempDirectory("netease-resume-206").toFile()
        try {
            val dest = File(dir, "netease-2.mp3")
            val source = NeteaseDownloadSource("2", "exhigh", ".mp3", 320_000, payload.size.toLong(), "")
            runBlocking {
                downloadWithResume(
                    url = "http://127.0.0.1:${server.address.port}/resume.mp3",
                    destination = dest,
                    source = source,
                    transfer = null,
                    onProgress = { _, _ -> },
                    openConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
                    upgradeToHttps = false,
                )
            }
            assertArrayEquals(payload, dest.readBytes())
            assertEquals(2, requests.get())
            assertNull(seenRanges[0])
            assertTrue(seenRanges[1]?.startsWith("bytes=") == true && seenRanges[1] != "bytes=0-")
            assertEquals("\"etag-1\"", seenIfRanges[1])
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun neteaseDownloadFailsOnRepeatedTruncationInsteadOfPublishingCorruptFile() {
        val payload = ByteArray(8192) { it.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/trunc.mp3") { exchange ->
            exchange.sendResponseHeaders(200, payload.size.toLong())
            exchange.responseBody.use { it.write(payload, 0, 1024) }
        }
        server.start()
        val dir = Files.createTempDirectory("netease-trunc").toFile()
        try {
            val dest = File(dir, "netease-3.mp3")
            val source = NeteaseDownloadSource("3", "exhigh", ".mp3", 320_000, payload.size.toLong(), "")
            assertThrows(BiliException::class.java) {
                runBlocking {
                    downloadWithResume(
                        url = "http://127.0.0.1:${server.address.port}/trunc.mp3",
                        destination = dest,
                        source = source,
                        transfer = null,
                        onProgress = { _, _ -> },
                        openConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
                        upgradeToHttps = false,
                        maxRetries = 1,
                    )
                }
            }
            assertFalse(dest.exists())
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun networkSettingsHandlesSocks5hAndMalformedSystemProxy() {
        val socks5h = NetworkSettings.validate(ProxyMode.Custom, "socks5h://127.0.0.1:7891", "")
        assertEquals("socks5h://127.0.0.1:7891", socks5h.proxyAddress)

        val system = NetworkSettings.validate(ProxyMode.System, "", "")
        val badPortSelector = object : ProxySelector() {
            override fun select(uri: URI?) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("fe80::1%wlan0", 0)))
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: java.io.IOException?) {}
        }
        assertEquals("", system.bridgeProxy(URI("https://www.youtube.com"), badPortSelector))
    }

    @Test
    fun biliCollectionIgnoresMalformedPercentQueryParam() {
        assertNull(BiliCollectionLink.parse("https://space.bilibili.com/12345/favlist?fid=6789&bad=%ZZ"))
        val link = BiliCollectionLink.parse("https://space.bilibili.com/12345/favlist?fid=6789&ok=%25")
        assertNotNull(link)
        assertEquals(6789L, link!!.id)
    }

    @Test
    fun localAudioTagsSplitsMultipleArtists() {
        val map = hashMapOf("ARTIST" to arrayOf("Old"))
        LocalAudioTags("Title", "Artist A / Artist B", "Album").applyTo(map)
        assertArrayEquals(arrayOf("Artist A", "Artist B"), map["ARTIST"])
    }

    @Test
    fun linksStripTrailingBangAndNeteaseQualityMapsAliases() {
        val found = Links.supported("快看这个 https://v.douyin.com/AbCd123! 和 https://xhslink.com/o/XyZ987?")
        assertTrue(found.contains("https://v.douyin.com/AbCd123"))
        assertTrue(found.contains("https://xhslink.com/o/XyZ987"))
        assertEquals(NeteaseQuality.jymaster, NeteaseQuality.levelForLevel("sky"))
        assertEquals(NeteaseQuality.jymaster, NeteaseQuality.levelForLevel("dolby"))
    }
}
