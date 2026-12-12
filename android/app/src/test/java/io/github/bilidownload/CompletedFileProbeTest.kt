package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException

class CompletedFileProbeTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun detectsFileRemovedAfterDownload() = runBlocking {
        val file = files.newFile("lossless.flac")
        val location = file.toURI().toString()
        val probe = CompletedFileProbe { error("not a content URI") }

        assertEquals(CompletedFileState.Available, probe.check(location))
        assertTrue(file.delete())
        assertEquals(CompletedFileState.Missing, probe.check(location))
    }

    @Test
    fun detectsMissingProviderEntriesAndStaleMediaStoreRows() = runBlocking {
        val media = "content://media/external/audio/media/12"
        val document = "content://com.android.externalstorage.documents/document/primary%3AMusic%2Fsong.flac"
        var exists = true
        val probe = CompletedFileProbe { location ->
            when (location) {
                media -> if (exists) true else throw FileNotFoundException()
                document -> exists
                else -> error("unexpected content URI")
            }
        }

        assertEquals(CompletedFileState.Available, probe.check(media))
        assertEquals(CompletedFileState.Available, probe.check(document))
        exists = false
        assertEquals(CompletedFileState.Missing, probe.check(media))
        assertEquals(CompletedFileState.Missing, probe.check(document))
    }

    @Test
    fun passesUnescapedContentLocationToTheProvider() = runBlocking {
        val uri = "CONTENT://com.android.externalstorage.documents/document/primary:Music/双 声道 [原声].flac"
        val probe = CompletedFileProbe { location ->
            assertEquals(uri, location)
            true
        }

        assertEquals(CompletedFileState.Available, probe.check(uri))
    }

    @Test
    fun unsupportedProviderIsUnknownButCoroutineCancellationPropagates() {
        val location = "content://provider/document/42"
        val unsupported = CompletedFileProbe { throw UnsupportedOperationException() }
        val canceled = CompletedFileProbe { throw CancellationException("probe canceled") }

        assertEquals(CompletedFileState.Unknown, runBlocking { unsupported.check(location) })
        assertThrows(CancellationException::class.java) { runBlocking { canceled.check(location) } }
    }

    @Test
    fun distinguishesUnavailableProviderFromMissingOutput() = runBlocking {
        val probe = CompletedFileProbe { location ->
            if (location.endsWith("/denied")) throw SecurityException()
            null
        }

        assertEquals(CompletedFileState.Missing, probe.check(null))
        assertEquals(CompletedFileState.Unknown, probe.check("content://provider/denied"))
        assertEquals(CompletedFileState.Unknown, probe.check("content://provider/unavailable"))
        assertEquals(CompletedFileState.Unknown, probe.check("https://example.org/file.flac"))
    }
}
