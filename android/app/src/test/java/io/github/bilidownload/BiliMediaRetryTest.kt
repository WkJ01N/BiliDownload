package io.github.bilidownload

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

class BiliMediaRetryTest {
    @Test
    fun interruptedDownloadResumesAtTheNewOffsetOnTheSameCdn() = runBlocking {
        var bytes = 16L
        val offsets = mutableListOf<Pair<String, Long>>()
        val waits = mutableListOf<Long>()
        val bytesOnFailure = mutableListOf<Long>()
        transferBiliMediaCandidates(
            urls = listOf("primary", "backup"),
            downloadedBytes = { bytes },
            onFailure = { _, _, size -> bytesOnFailure += size },
            shouldResume = ::isBiliMediaInterruption,
            backoff = { waits += it },
        ) { url ->
            offsets += url to bytes
            if (offsets.size == 1) {
                bytes += 10
                throw EOFException()
            }
        }

        assertEquals(listOf("primary" to 16L, "primary" to 26L), offsets)
        assertEquals(listOf(26L), bytesOnFailure)
        assertEquals(listOf(250L), waits)
    }

    @Test
    fun connectionFailureWithoutProgressSkipsToBackupEvenWithAnExistingPartial() = runBlocking {
        val attempts = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        transferBiliMediaCandidates(
            urls = listOf("primary", "backup"),
            downloadedBytes = { 1024L },
            onFailure = { _, _, _ -> },
            shouldResume = ::isBiliMediaInterruption,
            backoff = { waits += it },
        ) { url ->
            attempts += url
            if (url == "primary") throw SocketTimeoutException()
        }

        assertEquals(listOf("primary", "backup"), attempts)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun retriesAreBoundedAndTheNextCdnGetsItsOwnBudget() = runBlocking {
        var bytes = 0L
        val attempts = mutableListOf<String>()
        val waits = mutableListOf<Long>()
        transferBiliMediaCandidates(
            urls = listOf("primary", "backup"),
            downloadedBytes = { bytes },
            onFailure = { _, _, _ -> },
            shouldResume = ::isBiliMediaInterruption,
            backoff = { waits += it },
        ) { url ->
            attempts += url
            if (attempts.size < 6) {
                bytes++
                throw SocketException("Connection reset")
            }
        }

        assertEquals(listOf("primary", "primary", "primary", "primary", "backup", "backup"), attempts)
        assertEquals(listOf(250L, 500L, 1_000L, 250L), waits)
    }

    @Test
    fun progressWithoutAUsableCheckpointSkipsToBackup() = runBlocking {
        var bytes = 0L
        val attempts = mutableListOf<String>()
        transferBiliMediaCandidates(
            urls = listOf("primary", "backup"),
            downloadedBytes = { bytes },
            onFailure = { _, _, _ -> },
            shouldResume = { false },
            backoff = { error("Unexpected delay") },
        ) { url ->
            attempts += url
            if (url == "primary") {
                bytes = 64L
                throw EOFException()
            }
        }

        assertEquals(listOf("primary", "backup"), attempts)
    }

    @Test
    fun requestRestrictionStopsBeforeTryingAnyOtherCdn() = runBlocking {
        val attempts = mutableListOf<String>()
        val restriction = BiliException("请求受限", BiliErrorKind.RequestRestricted, httpStatus = 412)
        val failure = runCatching {
            transferBiliMediaCandidates(
                urls = listOf("primary", "backup"),
                downloadedBytes = { 0L },
                onFailure = { _, _, _ -> throw restriction },
                shouldResume = ::isBiliMediaInterruption,
                backoff = { error("Unexpected delay") },
            ) { url ->
                attempts += url
                throw IOException("HTTP 412")
            }
        }.exceptionOrNull()

        assertSame(restriction, failure)
        assertEquals(listOf("primary"), attempts)
    }

    @Test
    fun cancellationDuringAnAttemptStopsBeforeFailureReportingAndRetry() = runBlocking {
        val attempts = mutableListOf<String>()
        val reported = mutableListOf<IOException>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            transferBiliMediaCandidates(
                urls = listOf("primary", "backup"),
                downloadedBytes = { 0L },
                onFailure = { _, failure, _ -> reported += failure },
                shouldResume = ::isBiliMediaInterruption,
                backoff = { error("Unexpected delay") },
            ) { url ->
                attempts += url
                currentCoroutineContext().cancel()
                throw EOFException()
            }
        }
        job.join()

        assertTrue(job.isCancelled)
        assertEquals(listOf("primary"), attempts)
        assertTrue(reported.isEmpty())
    }

    @Test
    fun classifiesTransportTruncationAsResumable() {
        assertTrue(isBiliMediaInterruption(EOFException()))
        assertTrue(isBiliMediaInterruption(SocketTimeoutException()))
        assertTrue(isBiliMediaInterruption(SocketException()))
        assertTrue(isBiliMediaInterruption(ProtocolException("unexpected end of stream")))
        assertFalse(isBiliMediaInterruption(ConnectException()))
        assertFalse(isBiliMediaInterruption(NoRouteToHostException()))
        assertFalse(isBiliMediaInterruption(ProtocolException("Invalid HTTP status")))
        assertFalse(isBiliMediaInterruption(SSLHandshakeException("Certificate mismatch")))
        assertFalse(isBiliMediaInterruption(IOException("HTTP 403")))
    }
}
