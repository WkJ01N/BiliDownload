package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AudioExportTest {
    @get:Rule val folder = TemporaryFolder()
    private val opus = AudioTrack("251", "Opus", 128, "", 2, 3600.0, false, null, null)
    private val url = "https://i.ytimg.com/vi/example/mqdefault.jpg"
    private val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte()) + ByteArray(12)

    private inner class Connection(val stream: InputStream) : HttpURLConnection(URL(this@AudioExportTest.url)) {
        val disconnected = CountDownLatch(1)
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun disconnect() = disconnected.countDown()
        override fun getInputStream() = stream
    }

    @Test fun onlySingleOriginalYoutubeOpusPrefersFFmpeg() {
        val source = folder.newFile("audio.track").apply { writeBytes(byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte())) }
        fun route(track: AudioTrack = opus, youtube: Boolean = true, rate: Int = 0) =
            audioExportRoute(listOf(source), AudioOutput(track, rate), youtube)
        assertEquals(AudioExportRoute.FFmpegFirst, route())
        assertEquals(AudioExportRoute.PlatformFirst, route(youtube = false))
        assertEquals(AudioExportRoute.PlatformFirst, route(opus.copy(mixed = true)))
        assertEquals(AudioExportRoute.PlatformFirst, route(opus.copy(codec = "AAC")))
        assertEquals(AudioExportRoute.PlatformFirst,
            audioExportRoute(listOf(source, source), AudioOutput(opus), youtube = true))
        assertEquals(AudioExportRoute.FFmpegOnly, route(rate = 192))
        source.writeText("OggS....")
        assertEquals(AudioExportRoute.Copy, route())
        assertEquals(AudioExportRoute.Copy, route(youtube = false))
        assertEquals(AudioExportRoute.FFmpegOnly, route(rate = 320))
        source.writeText("fLaC....")
        assertEquals(AudioExportRoute.Copy, route(opus.copy(codec = "FLAC")))
        source.writeText("ID3....")
        assertEquals(AudioExportRoute.Copy, route(opus.copy(codec = "MP3")))
    }

    @Test fun remuxStopsAtFirstSuccessAndCleansPartialBeforeFallback() = runBlocking {
        val output = folder.newFile()
        val calls = mutableListOf<String>()
        remuxAudio(output, true, { calls += "ffmpeg" }, { fail() })
        remuxAudio(output, true, {
            calls += "ffmpeg"
            output.writeText("partial")
            throw BiliException("unavailable")
        }, {
            assertFalse(output.exists())
            calls += "platform"
        })
        remuxAudio(output, false, { calls += "ffmpeg" }, {
            calls += "platform"
            throw IOException()
        })
        assertEquals(listOf("ffmpeg", "ffmpeg", "platform", "platform", "ffmpeg"), calls)
    }

    @Test fun bothFailuresDoNotStartAnotherAttempt() = runBlocking {
        val output = folder.newFile()
        var calls = 0
        val failure = runCatching {
            remuxAudio(output, true, { calls++; throw BiliException("first") }, {
                calls++
                output.writeText("incomplete")
                throw IOException("second")
            })
        }.exceptionOrNull()
        assertEquals(2, calls)
        assertEquals("second", failure?.message)
        assertEquals("first", failure?.suppressed?.single()?.message)
        assertFalse(output.exists())
    }

    @Test fun cancellationAndPauseNeverStartFallback() = runBlocking {
        val output = folder.newFile()
        val failure = runCatching {
            remuxAudio(output, true, { throw CancellationException() }, { fail() })
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        val paused = async {
            remuxAudio(output, true, { cancel(); throw IOException() }, { fail() })
        }
        paused.join()
        assertTrue(paused.isCancelled)
    }

    @Test fun coverCacheHitSkipsNetworkAndInvalidCacheFetchesOnce() = runBlocking {
        var calls = 0
        val connection = Connection(jpeg.inputStream())
        val open: (java.net.URI) -> HttpURLConnection = { calls++; connection }
        assertSame(jpeg, youtubeAudioCover(url, cached = { jpeg }, open = open))
        assertNull(youtubeAudioCover("", cached = { jpeg }, open = open))
        assertEquals(0, calls)
        assertArrayEquals(jpeg, youtubeAudioCover(url, cached = { ByteArray(10) }, open = open))
        assertEquals(1, calls)
        assertEquals(0L, connection.disconnected.count)
        assertEquals(4000, connection.readTimeout)
        assertNull(youtubeAudioCover(url, cached = { null }) { throw IOException() })
        assertNull(youtubeAudioCover(url, cached = { null }) { Connection(ByteArray(6 * 1024 * 1024 + 1).inputStream()) })
    }

    @Test fun timeoutDisconnectsEvenWhenReadDoesNotReturn() = runBlocking {
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val connection = Connection(object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                release.await(5, TimeUnit.SECONDS)
                return -1
            }
        })
        try {
            val result = withTimeout(2_000) {
                youtubeAudioCover(url, timeoutMs = 400, cached = { null }) { connection }
            }
            assertNull(result)
            assertEquals(0L, reading.count)
            assertTrue(connection.disconnected.await(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test fun parentCancellationIsNotTreatedAsAnOptionalCoverTimeout() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val connection = Connection(jpeg.inputStream())
        val request = async {
            youtubeAudioCover(url, cached = { null }) {
                started.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                connection
            }
            fail()
        }
        try {
            withTimeout(2_000) {
                started.await()
                request.cancel()
                request.join()
            }
        } finally {
            release.countDown()
        }
        assertTrue(request.isCancelled)
        assertTrue(connection.disconnected.await(1, TimeUnit.SECONDS))
        assertEquals(jpeg.size, connection.stream.available())
    }
}
