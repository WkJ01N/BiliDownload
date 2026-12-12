package io.github.bilidownload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalMediaRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeProcess(response: String? = null) : Process() {
        val reading = CountDownLatch(1)
        private val stopped = CountDownLatch(1)
        var closedAlive = false
        private val output = object : ByteArrayOutputStream() {
            override fun close() { if (isAlive()) closedAlive = true }
        }
        private val input = response?.byteInputStream() ?: object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                check(stopped.await(5, TimeUnit.SECONDS)) { "Pipe was never unblocked" }
                return -1
            }
            override fun close() { if (isAlive()) closedAlive = true }
        }
        override fun isAlive() = stopped.count != 0L
        override fun getOutputStream(): OutputStream = output
        override fun getInputStream() = input
        override fun getErrorStream() = ByteArray(0).inputStream()
        override fun waitFor(): Int { stopped.await(); return 0 }
        override fun exitValue() = if (isAlive()) throw IllegalThreadStateException() else 0
        override fun destroy() = stopped.countDown()
        override fun destroyForcibly(): Process = apply { destroy() }
    }

    @Test fun successfulHandshakeKeepsTheWorkerAliveUntilClose() = runBlocking(Dispatchers.IO) {
        val process = FakeProcess("""{"ready":true}
            |{"result":{"id":"video"}}
        """.trimMargin())
        LocalMediaWorker(temp.newFile(), process).use {
            assertTrue(it.awaitReady())
            val result = it.request(JSONObject()) { code -> BiliException(code) }
            assertEquals("video", result.getString("id"))
            assertTrue(process.isAlive())
        }
        assertFalse(process.isAlive())
        assertFalse(process.closedAlive)
    }

    @Test fun workerStartupTimesOutOnSilentPipe() = runBlocking(Dispatchers.IO) {
        val process = FakeProcess()
        LocalMediaWorker(temp.newFile(), process).use {
            assertFalse(it.awaitReady(timeoutMs = 200))
            assertFalse(process.isAlive())
        }
        assertFalse(process.closedAlive)
    }

    @Test fun canceledWorkerReleasesBlockedReadBeforeClosingStreams() = runBlocking {
        val process = FakeProcess()
        val job = launch(Dispatchers.IO) {
            LocalMediaWorker(temp.newFile(), process).use {
                it.request(JSONObject()) { code -> BiliException(code) }
            }
        }
        assertTrue(process.reading.await(3, TimeUnit.SECONDS))
        withTimeout(3_000) { job.cancelAndJoin() }
        assertFalse(process.isAlive())
        assertFalse(process.closedAlive)
    }

    private fun archive(vararg entries: Pair<String, ByteArray>): File = temp.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, bytes) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    @Test fun restoresLibraryAliasesAndRuntimeFiles() {
        val elf = ByteArray(256) { it.toByte() }
        val file = archive("usr/lib/libexample.so" to "libexample.so.1".toByteArray(),
            "usr/lib/libexample.so.1" to "libexample.so.1.2".toByteArray(),
            "usr/lib/libexample.so.1.2" to elf, "usr/etc/tls/cert.pem" to "cert".toByteArray())
        val dir = temp.newFolder()
        unpackPython(file, dir)
        val alias = File(dir, "usr/lib/libexample.so")
        assertArrayEquals(elf, alias.readBytes())
        assertTrue(Files.isSameFile(alias.toPath(), File(dir, "usr/lib/libexample.so.1.2").toPath()))
        assertTrue(File(dir, "usr/etc/tls/cert.pem").isFile)
    }

    @Test fun rejectsEscapingPathsAndInvalidLibraryAliases() {
        val bad = listOf("usr/../../escape" to "x", "usr/lib/libexample.so" to "../../escape",
            "usr/lib/libexample.so" to "libexample.so")
        for ((name, content) in bad) {
            val dir = temp.newFolder()
            val file = archive(name to content.toByteArray())
            assertThrows(IllegalArgumentException::class.java) { unpackPython(file, dir) }
            assertFalse(File(temp.root, "escape").exists())
        }
    }
}
