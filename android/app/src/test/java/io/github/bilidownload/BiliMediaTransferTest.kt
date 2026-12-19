package io.github.bilidownload

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI

class BiliMediaTransferTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun resumesProgressingBodyAtSameUrlThroughRedirectsAndKeepsMissingValidator() = runBlocking {
        val source = "https://edge.bilivideo.com/start?token=private"
        val target = "https://upos-example.bilivideo.com/upgcxcode/video?token=%2Fprivate"
        val destination = File(temp.root, "video.part")
        val attempts = mutableListOf<String>()
        val requests = mutableListOf<MediaConnection>()
        val backoffs = mutableListOf<Long>()
        val transfer = DownloadTransfer({ 0 }, { })
        val expectedRanges = listOf(null, "bytes=3-", "bytes=5-")

        transferBiliMediaCandidates(
            urls = listOf(source, "https://backup.example/video"),
            downloadedBytes = destination::length,
            shouldResume = { isBiliMediaInterruption(it) && canResumeBiliMedia("video", destination) },
            onFailure = { url, error, _ ->
                assertEquals(source, url)
                assertEquals(EOFException::class.java, error.javaClass)
            },
            backoff = { backoffs += it },
        ) { url ->
            val attempt = attempts.size
            attempts += url
            transferBiliMediaUrl("video", url, destination, transfer, 8, true, {}, openConnection = { uri ->
                val response = if (uri.toString() == source) {
                    assertEquals(0, requests.size % 2)
                    MediaConnection(uri, 302, mapOf("Location" to "http://upos-example.bilivideo.com:80/upgcxcode/video?token=%2Fprivate"))
                } else {
                    assertEquals(target, uri.toString())
                    when (attempt) {
                        0 -> MediaConnection(uri, 200, mapOf("Content-Length" to "8", "ETag" to "\"etag\""), "abc")
                        1 -> MediaConnection(uri, 206, mapOf("Content-Length" to "5", "Content-Range" to "bytes 3-7/8"), "de")
                        else -> MediaConnection(uri, 206, mapOf("Content-Length" to "3", "Content-Range" to "bytes 5-7/8"), "fgh")
                    }
                }
                requests += response
                response
            })
        }

        assertEquals(listOf(source, source, source), attempts)
        assertEquals(listOf(250L, 500L), backoffs)
        assertEquals("abcdefgh", destination.readText())
        assertEquals("\"etag\"", JSONObject(File(destination.path + ".json").readText()).getString("etag"))
        requests.forEachIndexed { index, connection ->
            val range = expectedRanges[index / 2]
            assertEquals(range, connection.getRequestProperty("Range"))
            assertEquals("identity", connection.getRequestProperty("Accept-Encoding"))
            assertEquals("https://www.bilibili.com", connection.getRequestProperty("Origin"))
            if (range == null) assertNull(connection.getRequestProperty("If-Range"))
            else assertEquals("\"etag\"", connection.getRequestProperty("If-Range"))
        }
        transferBiliMediaUrl("video", "$source&refreshed=1", destination, transfer, 8, true, {},
            openConnection = { error("A complete checkpoint should not fetch the part again") })
    }

    @Test
    fun rejectsIncompatibleRangeAndEncodingWithoutDiscardingPriorBytes() {
        val destination = File(temp.root, "video.part").apply { writeText("abc") }
        val checkpoint = File(destination.path + ".json").apply {
            writeText("""{"key":"video","etag":"\"etag\"","modified":"Mon, 01 Dec 2025 00:00:00 GMT","total":6}""")
        }
        val originalCheckpoint = checkpoint.readText()
        val uri = URI("https://cdn.example/video")
        val invalidResponses = listOf(
            MediaConnection(uri, 206, mapOf("Content-Range" to "bytes 3-5/6", "ETag" to "\"different\""), "xyz"),
            MediaConnection(uri, 206, mapOf("Content-Range" to "bytes 3-5/6", "Last-Modified" to "Tue, 02 Dec 2025 00:00:00 GMT"), "xyz"),
            MediaConnection(uri, 206, mapOf("Content-Range" to "bytes 2-5/6"), "wxyz"),
            MediaConnection(uri, 200, mapOf("Content-Encoding" to "gzip"), "encoded"),
            MediaConnection(uri, 200, mapOf("Content-Range" to "bytes 3-5/6"), "xyz"),
        )
        for (response in invalidResponses) {
            assertThrows(ProtocolException::class.java) {
                runBlocking {
                    transferBiliMediaUrl("video", uri.toString(), destination, DownloadTransfer({ 0 }, { }),
                        null, true, {}, openConnection = { response })
                }
            }
            assertEquals("abc", destination.readText())
            assertEquals(originalCheckpoint, checkpoint.readText())
        }
    }

    @Test
    fun contradictoryRangeRejectionDoesNotDiscardCheckpointForBackup() {
        val destination = File(temp.root, "video.part").apply { writeText("abc") }
        File(destination.path + ".json").writeText("""{"key":"video","etag":"\"etag\"","total":6}""")
        val source = "https://cdn.example/video"
        val backup = "https://backup.example/video"
        val requests = mutableListOf<MediaConnection>()
        val transfer = DownloadTransfer({ 0 }, { })
        runBlocking {
            transferBiliMediaCandidates(
                urls = listOf(source, backup),
                downloadedBytes = destination::length,
                onFailure = { _, error, bytes ->
                    assertEquals(416, (error as MediaHttpException).status)
                    assertEquals(3L, bytes)
                },
                shouldResume = ::isBiliMediaInterruption,
                backoff = { error("An HTTP 416 should immediately skip to the backup") },
            ) { url ->
                transferBiliMediaUrl("video", url, destination, transfer, null, true, {}, openConnection = { uri ->
                    if (url == source) MediaConnection(uri, 416, mapOf("Content-Range" to "bytes */2"))
                        .also { requests += it }
                    else MediaConnection(uri, 206, mapOf("Content-Range" to "bytes 3-5/6"), "def")
                        .also { requests += it }
                })
            }
        }
        assertEquals(listOf("bytes=3-", "bytes=3-"), requests.map { it.getRequestProperty("Range") })
        assertEquals("abcdef", destination.readText())
    }

    @Test
    fun emptyReplacementResponseKeepsExistingCheckpoint() {
        val destination = File(temp.root, "video.part").apply { writeText("abc") }
        val checkpoint = File(destination.path + ".json").apply {
            writeText("""{"key":"video","etag":"\"etag\"","total":6}""")
        }
        val originalCheckpoint = checkpoint.readText()
        val uri = URI("https://cdn.example/video")
        assertThrows(EOFException::class.java) {
            runBlocking {
                transferBiliMediaUrl("video", uri.toString(), destination, DownloadTransfer({ 0 }, { }),
                    null, true, {}, openConnection = { MediaConnection(it, 200) })
            }
        }
        assertEquals("abc", destination.readText())
        assertEquals(originalCheckpoint, checkpoint.readText())
    }

    private class MediaConnection(
        uri: URI,
        private val status: Int,
        private val headers: Map<String, String> = emptyMap(),
        private val body: String = "",
    ) : HttpURLConnection(uri.toURL()) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode(): Int = status
        override fun getHeaderField(name: String?): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
        override fun getInputStream(): ByteArrayInputStream = ByteArrayInputStream(body.encodeToByteArray())
    }
}
