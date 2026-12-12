package io.github.bilidownload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NeteaseTransferTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun playlistAcceptsNumbersAndObjectsWithoutLosingOrder() {
        assertEquals(listOf(123L, 456L), neteaseTrackIds(JSONObject("""{"trackIds":[123,456]}""")))
        assertEquals(listOf(6L, 5L, 6L), neteaseTrackIds(JSONObject("""
            {"trackIds":[{"id":6},null,-2,5,"bad",6,{}],"tracks":[{"id":99}]}
        """)))
        assertEquals(listOf(9L), neteaseTrackIds(JSONObject("""{"trackIds":[null],"tracks":[{"id":9}]}""")))
    }

    @Test fun cacheEvictsLeastRecentlyUsedAndIsolatesLateWrites() {
        val cache = NeteaseCache<Int, String>(2)
        val first = cache.forGeneration(1)
        first[1] = "one"
        first[2] = "two"
        assertEquals("one", cache.forGeneration(1)[1])
        first[3] = "three"
        assertNull(first[2])
        val second = cache.forGeneration(2)
        assertTrue(second.isEmpty())
        second[1] = "new"
        first[1] = "late"
        assertEquals("new", cache.forGeneration(2)[1])
        cache.clear()
        second[1] = "late again"
        assertTrue(cache.forGeneration(2).isEmpty())
    }

    private val destination get() = File(folder.root, "song.mp3")
    private val partial get() = File(folder.root, "song.mp3.part")
    private val metadata get() = File(folder.root, "song.mp3.part.json")
    private val oldCheckpoint = """{"source":{"songId":"1","level":"standard","extension":".mp3",
        "bitrate":128000,"size":0,"md5":""},"total":8,"etag":"old"}"""

    private suspend fun download(open: (URI) -> HttpURLConnection) {
        downloadWithResume("https://cdn.example/song.mp3", destination,
            NeteaseDownloadSource("1", "standard", ".mp3", 128_000, 0, ""),
            transfer = null, onProgress = { _, _ -> }, openConnection = open, maxRetries = 0)
    }

    @Test fun failedReplacementStreamDoesNotPairOldPartWithNewCheckpoint() {
        partial.writeText("OLD!")
        metadata.writeText(oldCheckpoint)
        assertThrows(BiliException::class.java) {
            runBlocking {
                download { uri ->
                    object : Connection(uri) {
                        override fun getInputStream(): InputStream {
                            assertEquals("bytes=4-", getRequestProperty("Range"))
                            throw IOException("stream rejected")
                        }
                    }
                }
            }
        }
        assertEquals(oldCheckpoint, metadata.readText())
        assertEquals("OLD!", partial.readText())
        assertFalse(destination.exists())
        // The new response's length matches the stale part's length. A mismatched checkpoint
        // would cause the next call to publish the old bytes without making any request.
        runBlocking { download(::Connection) }
        assertEquals("NEW!", destination.readText())
    }

    @Test fun replacementTruncatesBeforeAttemptingToPersistCheckpoint() {
        partial.writeText("OLD!")
        metadata.writeText(oldCheckpoint)
        Files.createDirectory(File(folder.root, metadata.name + ".tmp").toPath())
        assertThrows(BiliException::class.java) { runBlocking { download(::Connection) } }
        assertTrue(partial.isFile)
        assertEquals(0L, partial.length())
        assertEquals(oldCheckpoint, metadata.readText())
        assertFalse(destination.exists())
    }

    @Test fun cancellationDisconnectsBlockedRedirectTargetBeforeJobCompletion() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val disconnected = CountDownLatch(1)
        val job = launch {
            download { uri ->
                if (uri.path == "/song.mp3") object : Connection(uri) {
                    override fun getResponseCode() = 302
                    override fun getHeaderField(name: String?) = if (name == "Location") "/target" else null
                } else object : Connection(uri) {
                    override fun getResponseCode(): Int {
                        entered.complete(Unit)
                        check(disconnected.await(6, TimeUnit.SECONDS))
                        throw IOException("disconnected")
                    }
                    override fun disconnect() = disconnected.countDown()
                }
            }
        }
        withTimeout(3_000) { entered.await() }
        withTimeout(3_000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertEquals(0L, disconnected.count)
    }

    private open class Connection(uri: URI) : HttpURLConnection(uri.toURL()) {
        override fun getResponseCode() = 200
        override fun getHeaderField(name: String?): String? = if (name == "ETag") "new" else null
        override fun getContentLengthLong() = 4L
        override fun getInputStream(): InputStream = "NEW!".byteInputStream()
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = Unit
    }
}
