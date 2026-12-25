package io.github.bilidownload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.ProtocolException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicBoolean

internal data class SegmentedRangeState(
    val start: Long,
    var current: Long,
    var end: Long,
    var active: Boolean = false,
) {
    val completed: Boolean get() = current > end
    val remaining: Long get() = (end - current + 1L).coerceAtLeast(0L)
}

internal class SegmentCoordinator(
    val totalBytes: Long,
    initial: List<SegmentedRangeState>,
) {
    private val segments = mutableListOf<SegmentedRangeState>()

    init {
        for (range in initial) {
            if (range.start < 0L || range.end < range.start || range.end >= totalBytes || range.current < range.start) continue
            segments += range.copy(current = range.current.coerceAtMost(range.end + 1L), active = false)
        }
    }

    @Synchronized fun completedBytes(): Long =
        segments.sumOf { (it.current.coerceAtMost(it.end + 1L) - it.start).coerceAtLeast(0L) }

    @Synchronized fun isAllCompleted(): Boolean = segments.isNotEmpty() && segments.all { it.completed }

    @Synchronized fun claimOrSteal(): SegmentedRangeState? {
        segments.firstOrNull { !it.active && !it.completed }?.let {
            it.active = true
            return it
        }
        val donor = segments
            .filter { it.active && it.remaining >= MIN_STEAL_REMAINING_BYTES }
            .maxByOrNull { it.remaining }
            ?: return null
        val splitStart = donor.current + (donor.remaining / 2L)
        if (splitStart <= donor.current || splitStart > donor.end) return null
        val stolen = SegmentedRangeState(
            start = splitStart,
            current = splitStart,
            end = donor.end,
            active = true,
        )
        donor.end = splitStart - 1L
        segments += stolen
        return stolen
    }

    @Synchronized fun advance(segment: SegmentedRangeState, bytes: Int) {
        segment.current += bytes
    }

    @Synchronized fun snapshotBounds(segment: SegmentedRangeState): Pair<Long, Long> = segment.current to segment.end

    @Synchronized fun release(segment: SegmentedRangeState) {
        segment.active = false
    }

    @Synchronized fun snapshotRanges(): List<SegmentedRangeState> =
        segments.map { it.copy(active = false) }

    companion object {
        const val MIN_SEGMENTED_BYTES = 4L * 1024 * 1024
        const val MIN_STEAL_REMAINING_BYTES = 2L * 1024 * 1024

        fun createUniform(totalBytes: Long, threadCount: Int): SegmentCoordinator {
            val count = threadCount.coerceIn(1, 6)
            val chunk = totalBytes / count
            val list = (0 until count).map { i ->
                val start = i * chunk
                val end = if (i == count - 1) totalBytes - 1 else (i + 1) * chunk - 1
                SegmentedRangeState(start, start, end)
            }
            return SegmentCoordinator(totalBytes, list)
        }
    }
}

internal class SlowStallDetector(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val minBytesPerSecond: Long = MIN_BYTES_PER_SECOND,
    private val windowMs: Long = WINDOW_MS,
) {
    private var windowStartMs = clockMs()
    private var windowBytes = 0L

    @Synchronized fun recordAndCheckStalled(
        bytesDelta: Long,
        hasSpeedLimit: Boolean,
        hasAlternativeMirror: Boolean,
    ): Boolean {
        if (hasSpeedLimit || !hasAlternativeMirror) {
            reset()
            return false
        }
        val now = clockMs()
        windowBytes += bytesDelta.coerceAtLeast(0L)
        val elapsed = now - windowStartMs
        if (elapsed < windowMs) return false
        val bps = windowBytes * 1000L / elapsed.coerceAtLeast(1L)
        if (bps < minBytesPerSecond) return true
        windowStartMs = now
        windowBytes = 0L
        return false
    }

    @Synchronized fun reset() {
        windowStartMs = clockMs()
        windowBytes = 0L
    }

    companion object {
        const val MIN_BYTES_PER_SECOND = 150L * 1024L
        const val WINDOW_MS = 10_000L
    }
}

private data class SegmentedCheckpointData(
    val key: String,
    val etag: String?,
    val modified: String?,
    val total: Long,
    val segments: List<SegmentedRangeState>,
)

internal const val MEDIA_TRANSFER_BUFFER_BYTES = 256 * 1024
private const val SEGMENT_CHECKPOINT_INTERVAL_MS = 1500L
private const val MEDIA_PROGRESS_INTERVAL_MS = 180L

private fun segmentMetadataFile(file: File): File = File(file.path + ".seg.json")

internal fun hasSegmentedCheckpoint(key: String, file: File): Boolean =
    loadSegmentedCheckpoint(key, segmentMetadataFile(file)) != null

private fun loadSegmentedCheckpoint(key: String, metadata: File): SegmentedCheckpointData? = runCatching {
    if (!metadata.isFile || metadata.length() > 128 * 1024) return null
    val json = JSONObject(metadata.readText())
    if (json.optString("key") != key) return null
    val total = json.optLong("total", -1L)
    if (total <= 0L) return null
    val arr = json.optJSONArray("segments") ?: return null
    val ranges = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            add(SegmentedRangeState(obj.getLong("start"), obj.getLong("current"), obj.getLong("end")))
        }
    }
    if (ranges.isEmpty()) return null
    SegmentedCheckpointData(
        key = key,
        etag = parseStrongEtag(json.optString("etag")),
        modified = parseLastModified(json.optString("modified")),
        total = total,
        segments = ranges,
    )
}.getOrNull()

private fun saveSegmentedCheckpoint(metadata: File, data: SegmentedCheckpointData) = localMediaFile {
    val arr = JSONArray()
    for (seg in data.segments) {
        arr.put(JSONObject().put("start", seg.start).put("current", seg.current).put("end", seg.end))
    }
    val json = JSONObject()
        .put("key", data.key)
        .put("etag", data.etag.orEmpty())
        .put("modified", data.modified.orEmpty())
        .put("total", data.total)
        .put("segments", arr)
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

internal suspend fun transferBiliMediaSegmented(
    key: String,
    url: String,
    file: File,
    threads: Int,
    transfer: DownloadTransfer,
    estimatedBytes: Long?,
    lastPart: Boolean,
    hasAlternativeMirror: Boolean,
    progress: (Float) -> Unit,
    onBytes: (Long, Long?) -> Unit,
    openConnection: (URI) -> HttpURLConnection,
    onEndpoint: (URI) -> Unit = {},
): Boolean {
    if (threads <= 1) return false
    currentCoroutineContext().ensureActive()
    val segMeta = segmentMetadataFile(file)
    val saved = loadSegmentedCheckpoint(key, segMeta)
    if (saved != null && file.isFile && file.length() == saved.total) {
        val existing = SegmentCoordinator(saved.total, saved.segments)
        if (existing.isAllCompleted()) {
            onBytes(saved.total, saved.total)
            progress(1f)
            return true
        }
    }

    // Probe range capability with a 1-byte Range GET (safer than HEAD on Bilibili CDNs).
    var probeTotal = -1L
    var probeEtag: String? = null
    var probeModified: String? = null
    var probeUri: URI? = null
    val eligible = withBiliMediaConnection(url, openConnection, configure = { conn ->
        conn.connectTimeout = 12_000
        conn.readTimeout = 25_000
        conn.setRequestProperty("Accept-Encoding", "identity")
        conn.setRequestProperty("Origin", "https://www.bilibili.com")
        conn.setRequestProperty("Range", "bytes=0-0")
    }, onEndpoint = onEndpoint) { conn, status, uri ->
        probeUri = uri
        if (status != HttpURLConnection.HTTP_PARTIAL) return@withBiliMediaConnection false
        val encoding = conn.contentEncoding?.trim()
        if (!encoding.isNullOrEmpty() && !encoding.equals("identity", ignoreCase = true)) {
            return@withBiliMediaConnection false
        }
        val range = parseContentRangeHeader(conn.getHeaderField("Content-Range"))
            ?: return@withBiliMediaConnection false
        val total = range.total ?: return@withBiliMediaConnection false
        if (range.start != 0L || range.end != 0L || total < SegmentCoordinator.MIN_SEGMENTED_BYTES) {
            return@withBiliMediaConnection false
        }
        probeEtag = parseStrongEtag(conn.getHeaderField("ETag"))
        probeModified = parseLastModified(conn.getHeaderField("Last-Modified"))
        if (probeEtag == null && probeModified == null) return@withBiliMediaConnection false
        probeTotal = total
        true
    }
    if (!eligible || probeTotal <= 0L) return false

    val validator = probeEtag ?: probeModified ?: return false
    val total = probeTotal
    val canResume = saved != null &&
        saved.total == total &&
        file.isFile &&
        file.length() == total &&
        (saved.etag == null || probeEtag == null || saved.etag == probeEtag) &&
        (saved.modified == null || probeModified == null || saved.modified == probeModified)

    val coordinator = if (canResume) {
        SegmentCoordinator(total, saved!!.segments)
    } else {
        localMediaFile {
            Files.deleteIfExists(segMeta.toPath())
            Files.deleteIfExists(File(file.path + ".json").toPath())
            RandomAccessFile(file, "rw").use { raf -> raf.setLength(total) }
        }
        SegmentCoordinator.createUniform(total, threads).also { coord ->
            saveSegmentedCheckpoint(segMeta, SegmentedCheckpointData(key, probeEtag, probeModified, total, coord.snapshotRanges()))
        }
    }

    val stallDetector = SlowStallDetector()
    val stalled = AtomicBoolean(false)
    val checkpointLock = Any()
    var lastCheckpointMs = System.currentTimeMillis()
    var lastProgressMs = 0L

    fun emitProgress(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressMs < MEDIA_PROGRESS_INTERVAL_MS) return
        lastProgressMs = now
        val done = coordinator.completedBytes()
        onBytes(done, total)
        progress((done.toFloat() / total).coerceIn(0f, 1f))
    }

    fun persistCheckpoint(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastCheckpointMs < SEGMENT_CHECKPOINT_INTERVAL_MS) return
        synchronized(checkpointLock) {
            if (!force && now - lastCheckpointMs < SEGMENT_CHECKPOINT_INTERVAL_MS) return
            lastCheckpointMs = now
            runCatching {
                saveSegmentedCheckpoint(segMeta, SegmentedCheckpointData(key, probeEtag, probeModified, total, coordinator.snapshotRanges()))
            }
        }
    }

    val taskBytes = if (lastPart) total else estimatedBytes?.takeIf { it > 0 && it >= total } ?: total
    emitProgress(force = true)

    localMediaFile { RandomAccessFile(file, "rw") }.use { raf ->
        val channel = raf.channel
        try {
            coroutineScope {
                val workers = (0 until threads.coerceIn(1, 6)).map {
                    async(Dispatchers.IO) {
                        val buffer = ByteArray(MEDIA_TRANSFER_BUFFER_BYTES)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val segment = coordinator.claimOrSteal() ?: break
                            try {
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val (startPos, endPos) = coordinator.snapshotBounds(segment)
                                    if (startPos > endPos) break
                                    withBiliMediaConnection(url, openConnection, configure = { conn ->
                                        conn.connectTimeout = 12_000
                                        conn.readTimeout = 25_000
                                        conn.setRequestProperty("Accept-Encoding", "identity")
                                        conn.setRequestProperty("Origin", "https://www.bilibili.com")
                                        conn.setRequestProperty("Range", "bytes=$startPos-$endPos")
                                        conn.setRequestProperty("If-Range", validator)
                                    }, onEndpoint = onEndpoint) { conn, status, uri ->
                                        if (status != HttpURLConnection.HTTP_PARTIAL) {
                                            throw MediaHttpException(status, biliMediaEndpoint(uri))
                                        }
                                        val cr = parseContentRangeHeader(conn.getHeaderField("Content-Range"))
                                            ?: throw ProtocolException("Invalid media Content-Range")
                                        if (cr.start != startPos) {
                                            throw ProtocolException("Media response range start mismatch")
                                        }
                                        conn.inputStream.use { input ->
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val (pos, boundEnd) = coordinator.snapshotBounds(segment)
                                                if (pos > boundEnd) break
                                                val want = minOf(
                                                    transfer.readSize(buffer.size).toLong(),
                                                    boundEnd - pos + 1L,
                                                ).toInt()
                                                val read = input.read(buffer, 0, want)
                                                if (read <= 0) break
                                                transfer.pace(read)
                                                currentCoroutineContext().ensureActive()
                                                localMediaFile {
                                                    val bb = ByteBuffer.wrap(buffer, 0, read)
                                                    var writePos = pos
                                                    while (bb.hasRemaining()) {
                                                        writePos += channel.write(bb, writePos)
                                                    }
                                                }
                                                coordinator.advance(segment, read)
                                                val doneNow = coordinator.completedBytes()
                                                transfer.report(read.toLong(), (taskBytes - doneNow).coerceAtLeast(0L))
                                                emitProgress(force = false)
                                                persistCheckpoint(force = false)
                                                if (stallDetector.recordAndCheckStalled(
                                                        bytesDelta = read.toLong(),
                                                        hasSpeedLimit = transfer.speedLimitKbPerSecond > 0,
                                                        hasAlternativeMirror = hasAlternativeMirror,
                                                    )
                                                ) {
                                                    stalled.set(true)
                                                    probeUri?.let(::reportSlowBiliHost)
                                                    this@coroutineScope.cancel("Slow CDN mirror stall")
                                                    return@withBiliMediaConnection
                                                }
                                            }
                                        }
                                        val (afterPos, afterEnd) = coordinator.snapshotBounds(segment)
                                        if (afterPos <= afterEnd) {
                                            throw EOFException("Incomplete media segment")
                                        }
                                    }
                                }
                            } finally {
                                coordinator.release(segment)
                            }
                        }
                    }
                }
                workers.awaitAll()
            }
        } catch (e: CancellationException) {
            persistCheckpoint(force = true)
            if (stalled.get()) {
                currentCoroutineContext().ensureActive()
                throw IOException("当前视频源节点持续过慢，正在切换备用镜像。")
            }
            throw e
        } catch (e: Exception) {
            persistCheckpoint(force = true)
            throw e
        }
    }

    if (stalled.get()) {
        persistCheckpoint(force = true)
        throw IOException("当前视频源节点持续过慢，正在切换备用镜像。")
    }
    if (!coordinator.isAllCompleted()) {
        persistCheckpoint(force = true)
        throw EOFException("Incomplete segmented media file")
    }
    localMediaFile { Files.deleteIfExists(segMeta.toPath()) }
    onBytes(total, total)
    progress(1f)
    return true
}
