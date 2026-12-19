package io.github.bilidownload

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class AudioTagRecoveryTest {
    @Test fun failedOptionalTagsDoNotReplaceDecodedAudio() = runBlocking {
        val audio = storage.newFile("decoded.mp3").apply { writeBytes(original) }
        assertTrue(!tagDecodedCopy(audio) { it.writeText("truncated"); throw IOException() })
        assertArrayEquals(original, audio.readBytes())
        assertTrue(!tagDecodedCopy(audio) { it.writeBytes(byteArrayOf()) })
        assertArrayEquals(original, audio.readBytes())
        assertTrue(tagDecodedCopy(audio) { it.writeBytes(edited) })
        assertArrayEquals(edited, audio.readBytes())
        assertEquals(listOf(audio), storage.root.listFiles()?.toList())
    }

    @get:Rule val storage = TemporaryFolder()
    private val original = ByteArray(65_551) { (it * 37).toByte() }
    private val edited = original + byteArrayOf(1, 2, 3)
    private val snapshot = AudioFileSnapshot(original.size.toLong(), 500L)
    private var document = original
    private var reads = 0
    private var writes = 0
    private val backups get() = File(storage.root, "audio-tag-recovery").walkTopDown().filter { it.isFile }.toList()

    private fun save(
        current: AudioFileSnapshot = snapshot,
        onWrite: (ByteArray) -> Unit = { document = it },
        onRead: () -> ByteArray = { document },
    ) = runBlocking {
        saveAudioTagDocument(storage.root, "flac", snapshot,
            prepare = { backup, replacement ->
                backup.writeBytes(original)
                replacement.writeBytes(edited)
            },
            write = { source, beforeWrite ->
                beforeWrite(current)
                writes++
                onWrite(source.readBytes())
            },
            read = {
                reads++
                onRead().inputStream()
            },
        )
    }

    @Test
    fun removesBackupAfterVerifiedWrite() {
        save()
        assertEquals(1, reads)
        assertArrayEquals(edited, document)
        assertTrue(backups.isEmpty())
    }

    @Test
    fun failedWriteAndRestoreLeaveTheCompleteOriginalAtReportedPath() {
        val error = assertThrows(BiliException::class.java) {
            save(onWrite = {
                document = it.copyOf(100)
                throw IOException("short write")
            })
        }
        assertEquals(2, writes)
        val backup = backups.single()
        assertTrue(error.message.orEmpty().contains(backup.absolutePath))
        assertArrayEquals(original, backup.readBytes())
    }

    @Test
    fun corruptLastChunkTriggersRollbackAndVerifiedRestore() {
        val error = assertThrows(BiliException::class.java) {
            save(onWrite = {
                document = it
                if (writes == 1) document[document.lastIndex] = 0
            })
        }
        assertTrue(error.message.orEmpty().contains("已恢复原文件"))
        assertEquals(2, reads)
        assertArrayEquals(original, document)
        assertTrue(backups.isEmpty())
    }

    @Test
    fun shortReadAndTrailingBytesOnRestorePreserveBackup() {
        val error = assertThrows(BiliException::class.java) {
            save(onRead = { if (reads == 1) document.copyOf(123) else document + 0.toByte() })
        }
        assertEquals(2, reads)
        val backup = backups.single()
        assertTrue(error.message.orEmpty().contains(backup.absolutePath))
        assertArrayEquals(original, backup.readBytes())
    }

    @Test
    fun staleDocumentIsNeverOverwrittenByRollback() {
        assertThrows(BiliException::class.java) { save(current = snapshot.copy(lastModified = 501L)) }
        assertEquals(0, writes)
        assertEquals(0, reads)
        assertTrue(backups.isEmpty())
    }
}
