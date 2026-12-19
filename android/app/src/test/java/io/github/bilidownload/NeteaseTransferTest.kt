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

    @Test fun onlyQuotedStrongEtagsCanBeSentAsValidators() {
        assertEquals("\"ok\"", parseStrongEtag(" \"ok\" "))
        listOf("*", "raw", "W/\"v\"", "\"a\", \"b\"", "\"a\r\nb\"").forEach {
            assertNull(parseStrongEtag(it))
        }
    }

    @Test fun malformedLastModifiedDoesNotAuthorizeRangeRequests() {
        val date = "Mon, 01 Dec 2025 00:00:00 GMT"
        assertEquals(date, parseLastModified(date))
        assertNull(parseLastModified("unknown"))
        assertNull(parseLastModified("Mon, 99 Dec 2025 00:00:00 GMT"))
        assertNull(parseLastModified("Mon, 01 Dec 2025\r\n00:00:00 GMT"))
    }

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
        "bitrate":128000,"size":0,"md5":""},"total":8,"etag":"\"old\""}"""

    private suspend fun download(open: (URI) -> HttpURLConnection) {
        downloadWithResume("https://m701.music.126.net/song.mp3", destination,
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

    @Test fun rejectsCrossSiteRedirectBeforeSecondRequest() {
        var calls = 0
        assertThrows(BiliException::class.java) {
            runBlocking {
                download { uri ->
                    calls++
                    object : Connection(uri) {
                        override fun getResponseCode() = 302
                        override fun getHeaderField(name: String?) = "https://other.163.com/song.mp3"
                    }
                }
            }
        }
        assertEquals(1, calls)
        assertFalse(partial.exists())
        for (bad in listOf("https://user@163cn.tv/a", "ftp://163cn.tv/a", "https://163cn.tv:123/a")) {
            assertFalse(NeteaseLink.isShort(bad))
        }
    }

    @Test fun emptyReplacementPreservesPrefixAndUnvalidatedPartRestarts() {
        partial.writeText("OLD!")
        metadata.writeText(oldCheckpoint)
        assertThrows(BiliException::class.java) {
            runBlocking {
                download { uri -> object : Connection(uri) {
                    override fun getInputStream(): InputStream = "".byteInputStream()
                } }
            }
        }
        assertEquals("OLD!", partial.readText())
        assertEquals(oldCheckpoint, metadata.readText())
        metadata.writeText(JSONObject(oldCheckpoint).apply { remove("etag") }.toString())
        runBlocking { download { uri -> Connection(uri).also { assertNull(it.getRequestProperty("Range")) } } }
        assertEquals("NEW!", destination.readText())
    }

    @Test fun refusesSizeMismatchAndStopsOnLocalWriteFailure() {
        var calls = 0
        fun fetch(size: Long) = runBlocking {
            downloadWithResume("https://m701.music.126.net/song.mp3", destination,
                NeteaseDownloadSource("1", "standard", ".mp3", 128_000, size, ""),
                null, { _, _ -> }, { uri -> calls++; Connection(uri) })
        }
        assertThrows(BiliException::class.java) { fetch(8L) }
        assertFalse(destination.exists())
        assertTrue(partial.mkdir())
        val failure = assertThrows(BiliException::class.java) { fetch(4L) }
        assertTrue(failure.message.orEmpty().contains("存储空间"))
        assertEquals(2, calls)
        assertFalse(destination.exists())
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
        override fun getHeaderField(name: String?): String? = if (name == "ETag") "\"new\"" else null
        override fun getContentLengthLong() = 4L
        override fun getInputStream(): InputStream = "NEW!".byteInputStream()
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() = Unit
    }
}
