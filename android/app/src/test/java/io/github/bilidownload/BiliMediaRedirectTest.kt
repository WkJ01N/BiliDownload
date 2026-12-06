package io.github.bilidownload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class BiliMediaRedirectTest {
    @Test
    fun preservesRequestHeadersAndFreshCookiePolicyAcrossSupportedRedirects() = runBlocking {
        val requests = listOf(
            Response("https://www.bilibili.com/start/video?signed=original", 301, "../media?id=%2F"),
            Response("https://www.bilibili.com/media?id=%2F", 302, "http://upos-hz.bilivideo.com:80/upgcxcode/video?signed=%252F"),
            Response("https://upos-hz.bilivideo.com/upgcxcode/video?signed=%252F", 303, "//edge.akamaized.net/video"),
            Response("https://edge.akamaized.net/video", 307, "/stable/chunk"),
            Response("https://edge.akamaized.net/stable/chunk", 308, "https://media.example/segment?token=end"),
            Response("https://media.example/segment?token=end", 206),
        )
        val opened = mutableListOf<TestConnection>()
        val headers = mapOf(
            "Range" to "bytes=512-",
            "If-Range" to "\"previous-etag\"",
            "Referer" to "https://www.bilibili.com/",
            "User-Agent" to "test-agent",
            "Accept-Encoding" to "identity",
            "Origin" to "https://www.bilibili.com",
        )

        val finalUri = withBiliMediaConnection(
            rawUrl = requests.first().url,
            openConnection = { uri ->
                val previous = opened.lastOrNull()
                if (previous != null) assertEquals(0L, previous.disconnected.count)
                val response = requests[opened.size]
                assertEquals(response.url, uri.toString())
                TestConnection(uri, response.status, response.location).apply {
                    if (uri.host.endsWith(".bilibili.com")) setRequestProperty("Cookie", "SESSDATA=test")
                    opened += this
                }
            },
            configure = { connection ->
                headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            },
        ) { connection, status, uri ->
            assertEquals(206, status)
            assertEquals(1L, (connection as TestConnection).disconnected.count)
            uri
        }

        assertEquals(requests.last().url, finalUri.toString())
        assertEquals(requests.size, opened.size)
        for ((index, connection) in opened.withIndex()) {
            headers.forEach { (name, value) -> assertEquals(value, connection.getRequestProperty(name)) }
            if (index < 2) {
                assertEquals("SESSDATA=test", connection.getRequestProperty("Cookie"))
            } else {
                assertNull(connection.getRequestProperty("Cookie"))
            }
            assertEquals(0L, connection.disconnected.count)
        }
    }

    @Test
    fun queryOnlyRedirectKeepsTheEncodedMediaPath() = runBlocking {
        val source = "https://cdn.example/upgcxcode/a%2Fb?token=old"
        val expected = "https://cdn.example/upgcxcode/a%2Fb?token=%2Fnew"
        val opened = mutableListOf<URI>()
        val target = withBiliMediaConnection(
            rawUrl = source,
            openConnection = { uri ->
                opened += uri
                if (opened.size == 1) TestConnection(uri, 302, "?token=%2Fnew") else TestConnection(uri, 200, null)
            },
            configure = {},
        ) { _, _, uri -> uri }
        assertEquals(expected, target.toString())
        assertEquals(listOf(source, expected), opened.map(URI::toString))
    }

    @Test
    fun redirectLimitLeavesTheSixthRedirectUnfollowedAndOmitsSignedQuery() {
        val opened = mutableListOf<TestConnection>()
        val failure = assertThrows(MediaHttpException::class.java) {
            runBlocking {
                withBiliMediaConnection<Unit>(
                    rawUrl = "https://cdn.example/upgcxcode/0?token=secret",
                    openConnection = { uri ->
                        TestConnection(uri, 302, "/upgcxcode/${opened.size + 1}?token=secret").also { opened += it }
                    },
                    configure = {},
                ) { _, _, _ -> error("A redirect must not be consumed as media") }
            }
        }
        assertEquals(302, failure.status)
        assertEquals("cdn.example/upgcxcode", failure.endpoint)
        assertFalse(failure.message.orEmpty().contains("secret"))
        assertEquals(6, opened.size)
        assertTrue(opened.all { it.disconnected.count == 0L })
    }

    @Test
    fun rejectsBlankMalformedAndUnsafeRedirectLocations() {
        for (location in listOf(null, " ", "https://bad host/track", "http://cdn.example:8080/video", "file:///storage/video")) {
            val opened = mutableListOf<TestConnection>()
            val failure = assertThrows(MediaHttpException::class.java) {
                runBlocking {
                    withBiliMediaConnection<Unit>(
                        rawUrl = "https://cdn.example/media/video?token=secret",
                        openConnection = { uri -> TestConnection(uri, 302, location).also { opened += it } },
                        configure = {},
                    ) { _, _, _ -> error("A redirect must not be consumed as media") }
                }
            }
            assertEquals(302, failure.status)
            assertEquals("cdn.example/media", failure.endpoint)
            assertEquals(0L, opened.single().disconnected.count)
        }
    }

    @Test
    fun doesNotFollowOther3xxAndExposesRestrictedResponse() = runBlocking {
        for (status in listOf(304, 412)) {
            val opened = mutableListOf<TestConnection>()
            assertEquals(
                status,
                withBiliMediaConnection(
                    rawUrl = "https://cdn.example/video",
                    openConnection = { uri -> TestConnection(uri, status, "/unexpected").also { opened += it } },
                    configure = {},
                ) { _, terminalStatus, _ -> terminalStatus },
            )
            assertEquals(0L, opened.single().disconnected.count)
        }
    }

    @Test
    fun cancellingDuringResponseHeadersDisconnectsTheRedirectTarget() = runBlocking {
        val enteredTarget = CompletableDeferred<Unit>()
        val opened = mutableListOf<TestConnection>()
        val worker = launch(Dispatchers.IO) {
            withBiliMediaConnection<Unit>(
                rawUrl = "https://cdn.example/video",
                openConnection = { uri ->
                    val connection = if (opened.isEmpty()) {
                        TestConnection(uri, 302, "/target")
                    } else {
                        TestConnection(uri, 206, beforeResponse = {
                            enteredTarget.complete(Unit)
                            check(disconnected.await(5, TimeUnit.SECONDS)) { "Redirect target was not disconnected" }
                            throw SocketException("Closed during cancellation")
                        })
                    }
                    opened += connection
                    connection
                },
                configure = {},
            ) { _, _, _ -> error("Cancelled connection must not reach the reader") }
        }
        withTimeout(3_000) { enteredTarget.await() }
        worker.cancel()
        withTimeout(3_000) { worker.join() }
        assertTrue(worker.isCancelled)
        assertEquals(2, opened.size)
        assertTrue(opened.all { it.disconnected.count == 0L })
    }

    private data class Response(val url: String, val status: Int, val location: String? = null)

    private class TestConnection(
        uri: URI,
        private val status: Int,
        private val location: String? = null,
        private val beforeResponse: TestConnection.() -> Unit = {},
    ) : HttpURLConnection(uri.toURL()) {
        val disconnected = CountDownLatch(1)

        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            beforeResponse()
            return status
        }

        override fun getHeaderField(name: String?): String? = if (name == "Location") location else null
        override fun connect() = Unit
        override fun usingProxy(): Boolean = false
        override fun disconnect() = disconnected.countDown()
    }
}
