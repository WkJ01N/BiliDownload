package io.github.bilidownload

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private data class BiliMediaCheckpoint(val etag: String?, val modified: String?, val total: Long?) {
    val validator: String? get() = etag ?: modified
}

private fun checkpointFile(file: File): File = File(file.path + ".json")

private fun loadCheckpoint(key: String, metadata: File): BiliMediaCheckpoint? = runCatching {
    if (!metadata.isFile || metadata.length() > 64 * 1024) return null
    val json = JSONObject(metadata.readText())
    if (json.optString("key") != key) return null
    BiliMediaCheckpoint(
        etag = parseStrongEtag(json.optString("etag")),
        modified = parseLastModified(json.optString("modified")),
        total = json.optLong("total", -1).takeIf { it > 0 },
    )
}.getOrNull()

private fun BiliMediaCheckpoint.canResume(bytes: Long): Boolean =
    bytes > 0 && (total == null || bytes < total) && validator != null

internal fun canResumeBiliMedia(key: String, file: File): Boolean =
    hasSegmentedCheckpoint(key, file) || loadCheckpoint(key, checkpointFile(file))?.canResume(file.length()) == true

internal suspend fun transferBiliMediaUrl(
    key: String,
    url: String,
    file: File,
    transfer: DownloadTransfer,
    estimatedBytes: Long?,
    lastPart: Boolean,
    progress: (Float) -> Unit,
    openConnection: (URI) -> HttpURLConnection,
    onEndpoint: (URI) -> Unit = {},
    hasAlternativeMirror: Boolean = false,
    onBytes: (Long, Long?) -> Unit = { _, _ -> },
) {
    currentCoroutineContext().ensureActive()
    val metadata = checkpointFile(file)
    val previous = loadCheckpoint(key, metadata)
    val cachedBytes = file.length()
    if (cachedBytes > 0 && previous?.total == cachedBytes) {
        onBytes(cachedBytes, cachedBytes)
        progress(1f)
        return
    }
    val resume = previous?.takeIf { it.canResume(cachedBytes) }
    val requestedOffset = if (resume != null) cachedBytes else 0L

    withBiliMediaConnection(url, openConnection, configure = { conn ->
        conn.connectTimeout = 12_000
        conn.readTimeout = 25_000
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.setRequestProperty("Origin", "https://www.bilibili.com")
        resume?.validator?.let { validator ->
            conn.setRequestProperty("Range", "bytes=$requestedOffset-")
            conn.setRequestProperty("If-Range", validator)
        }
    }, onEndpoint = onEndpoint) { conn, status, uri ->
        if (status != HttpURLConnection.HTTP_OK && status != HttpURLConnection.HTTP_PARTIAL) {
            if (status == 416 && resume != null && resume.total == null) {
                val range = conn.getHeaderField("Content-Range")?.trim().orEmpty()
                val length = range.takeIf { it.startsWith("bytes */", ignoreCase = true) }
                    ?.substring(8)?.toLongOrNull()
                // A known total outranks a contradictory range rejection from one CDN.
                if (length != null && length in 0..requestedOffset) {
                    localMediaFile { Files.deleteIfExists(metadata.toPath()) }
                }
            }
            throw MediaHttpException(status, biliMediaEndpoint(uri))
        }
        if (status == HttpURLConnection.HTTP_OK && conn.getHeaderField("Content-Range") != null)
            throw ProtocolException("Unexpected Content-Range on full response")
        val encoding = conn.contentEncoding?.trim()
        if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
            throw ProtocolException("Unexpected media Content-Encoding")
        }
        var etag = parseStrongEtag(conn.getHeaderField("ETag"))
        var modified = parseLastModified(conn.getHeaderField("Last-Modified"))
        val contentLength = conn.contentLengthLong.takeIf { it >= 0 }
        val offset: Long
        val responseLength: Long?
        val total: Long?
        if (status == HttpURLConnection.HTTP_PARTIAL) {
            val range = parseContentRangeHeader(conn.getHeaderField("Content-Range"))
                ?: throw ProtocolException("Invalid media Content-Range")
            offset = range.start
            responseLength = range.end - range.start + 1
            total = range.total
            if (offset != requestedOffset || (contentLength != null && contentLength != responseLength)) {
                throw ProtocolException("Media response does not match the requested range")
            }
            if (resume != null) {
                val modifiedChanged = (resume.etag == null || etag == null) &&
                    resume.modified != null && modified != null && resume.modified != modified
                if ((resume.total != null && resume.total != total) ||
                    (resume.etag != null && etag != null && resume.etag != etag) || modifiedChanged
                ) throw ProtocolException("Media resume validator changed")
                etag = etag ?: resume.etag
                modified = modified ?: resume.modified
            }
        } else {
            offset = 0L
            responseLength = contentLength
            total = contentLength
        }

        val next = BiliMediaCheckpoint(etag, modified, total)
        val taskBytes = if (lastPart && total != null) total else estimatedBytes?.takeIf { it > 0 && it >= (total ?: 0) }
        var count = offset
        var lastProgressMs = 0L
        val stallDetector = SlowStallDetector()
        transfer.report(0, taskBytes?.minus(count)?.takeIf { it >= 0 })
        conn.inputStream.use { input ->
            val buffer = ByteArray(MEDIA_TRANSFER_BUFFER_BYTES)
            suspend fun readNext(): Int {
                currentCoroutineContext().ensureActive()
                return input.read(buffer, 0, transfer.readSize(buffer.size))
            }
            var read = readNext()
            if (read <= 0) throw EOFException("Empty media response")
            if (responseLength != null && read > responseLength) throw ProtocolException("Media response is too long")
            currentCoroutineContext().ensureActive()

            // Keep the old checkpoint until a replacement response has actually delivered bytes.
            if (offset == 0L) localMediaFile { Files.deleteIfExists(metadata.toPath()) }
            MediaFileWriter(file, append = offset > 0).use { output ->
                if (offset == 0L || next != previous) saveCheckpoint(key, metadata, next)
                do {
                    if (responseLength != null && read > responseLength - (count - offset)) {
                        localMediaFile { Files.deleteIfExists(metadata.toPath()) }
                        throw ProtocolException("Media response is too long")
                    }
                    transfer.pace(read)
                    currentCoroutineContext().ensureActive()
                    output.write(buffer, read)
                    count += read
                    transfer.report(read.toLong(), taskBytes?.minus(count)?.takeIf { it >= 0 })
                    val now = System.currentTimeMillis()
                    if (now - lastProgressMs >= 80L) {
                        lastProgressMs = now
                        onBytes(count, total)
                        progress(if (total != null && total > 0) count.toFloat() / total else 0f)
                    }
                    if (stallDetector.recordAndCheckStalled(
                            bytesDelta = read.toLong(),
                            hasSpeedLimit = transfer.speedLimitKbPerSecond > 0,
                            hasAlternativeMirror = hasAlternativeMirror,
                        )
                    ) {
                        reportSlowBiliHost(uri)
                        throw IOException("当前视频源节点持续过慢，正在切换备用镜像。")
                    }
                    read = readNext()
                } while (read >= 0)
            }
        }
        if ((responseLength != null && count - offset != responseLength) || (total != null && count != total)) {
            throw EOFException("Incomplete media file")
        }
        onBytes(count, total ?: count)
        progress(1f)
    }
}

private fun saveCheckpoint(key: String, metadata: File, checkpoint: BiliMediaCheckpoint) = localMediaFile {
    val json = JSONObject().put("key", key).put("etag", checkpoint.etag.orEmpty())
        .put("modified", checkpoint.modified.orEmpty()).put("total", checkpoint.total ?: -1)
    val draft = File(metadata.path + ".tmp")
    try {
        draft.writeText(json.toString())
        try {
            Files.move(draft.toPath(), metadata.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(draft.toPath(), metadata.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    } finally {
        draft.delete()
    }
}

internal class BiliMediaFileException(cause: Exception) : IOException("Could not write the local media file", cause)

internal inline fun <T> localMediaFile(operation: () -> T): T = try {
    operation()
} catch (e: IOException) {
    throw BiliMediaFileException(e)
} catch (e: SecurityException) {
    throw BiliMediaFileException(e)
}

internal class MediaFileWriter(file: File, append: Boolean) : Closeable {
    private val output = localMediaFile { FileOutputStream(file, append) }

    fun write(buffer: ByteArray, count: Int) = localMediaFile { output.write(buffer, 0, count) }

    override fun close() = localMediaFile { output.close() }
}
