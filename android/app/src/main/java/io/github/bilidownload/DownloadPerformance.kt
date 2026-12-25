package io.github.bilidownload

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import kotlin.math.ceil

/** Settings stored as independent SharedPreferences integers. */
internal data class DownloadPerformanceSettings(
    val concurrentDownloads: Int = 2,
    val taskSpeedLimitKbPerSecond: Int = 0,
    val downloadThreadsPerTask: Int = 4,
) {
    fun normalized() = DownloadPerformanceSettings(
        concurrentDownloads.coerceIn(1, 4),
        taskSpeedLimitKbPerSecond.coerceAtLeast(0),
        downloadThreadsPerTask.coerceIn(1, 6),
    )

    fun save(putInt: (String, Int) -> Unit) {
        val settings = normalized()
        putInt(CONCURRENT, settings.concurrentDownloads)
        putInt(SPEED_LIMIT, settings.taskSpeedLimitKbPerSecond)
        putInt(THREADS_PER_TASK, settings.downloadThreadsPerTask)
    }

    companion object {
        private const val CONCURRENT = "concurrentDownloads"
        private const val SPEED_LIMIT = "taskSpeedLimitKbPerSecond"
        private const val THREADS_PER_TASK = "downloadThreadsPerTask"

        fun load(getInt: (String, Int) -> Int) = DownloadPerformanceSettings(
            getInt(CONCURRENT, 2),
            getInt(SPEED_LIMIT, 0),
            getInt(THREADS_PER_TASK, 4),
        ).normalized()
    }
}

/** FIFO download admission. Lowering the limit lets the currently active jobs finish. */
internal class DownloadSlots(initialLimit: Int) {
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()
    private var limit = initialLimit.coerceIn(1, 4)
    private var active = 0

    @Synchronized fun resize(value: Int) {
        limit = value.coerceIn(1, 4)
        admitWaiters()
    }

    suspend fun <T> withPermit(action: suspend () -> T): T {
        val turn = CompletableDeferred<Unit>()
        synchronized(this) {
            waiters.addLast(turn)
            admitWaiters()
        }
        try {
            turn.await()
            return action()
        } finally {
            synchronized(this) {
                if (!waiters.remove(turn)) active--
                admitWaiters()
            }
        }
    }

    private fun admitWaiters() {
        while (active < limit && waiters.isNotEmpty()) {
            active++
            waiters.removeFirst().complete(Unit)
        }
    }
}

internal fun Float.progressPercent(): Int = (this * 100f).toInt().coerceIn(0, 100)

internal fun DownloadEntry.progressUpdate(generation: Long, state: String, progress: Float?,
                                          message: String, failureKind: String? = null): DownloadEntry? {
    if (!activeRun(generation)) return null
    val fraction = progress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: this.progress
    if (state == this.state && message == this.message && failureKind == this.failureKind &&
        fraction.progressPercent() == this.progress.progressPercent()) return null
    return copy(state = state, progress = fraction, message = message, failureKind = failureKind)
}

/** One per run. Coalesce ordinary progress but show new phases and terminal states immediately. */
internal class DownloadNotifications(
    private val publish: (DownloadEntry) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private var last: DownloadEntry? = null
    private var sentAt = 0L
    private var pending: DownloadEntry? = null

    @Synchronized fun offer(entry: DownloadEntry) {
        val now = clock()
        val previous = last
        pending = null
        if (previous != null && previous.state == entry.state && previous.message == entry.message &&
            previous.failureKind == entry.failureKind) {
            if (previous.progress.progressPercent() == entry.progress.progressPercent()) return
            if (entry.state == "Downloading" && now - sentAt < 1_000L) {
                pending = entry
                return
            }
        }
        last = entry
        sentAt = now
        publish(entry)
    }

    @Synchronized fun flush() {
        pending?.let(::offer)
    }
}

internal data class DownloadTelemetry(val bytesPerSecond: Double, val remainingSeconds: Long?) {
    fun format(): String {
        val rate = when {
            bytesPerSecond >= 1_073_741_824 -> String.format(Locale.ROOT, "%.1f GB/s", bytesPerSecond / 1_073_741_824)
            bytesPerSecond >= 1_048_576 -> String.format(Locale.ROOT, "%.1f MB/s", bytesPerSecond / 1_048_576)
            bytesPerSecond >= 1024 -> String.format(Locale.ROOT, "%.1f KB/s", bytesPerSecond / 1024)
            else -> String.format(Locale.ROOT, "%.0f B/s", bytesPerSecond)
        }
        val seconds = remainingSeconds?.takeIf { it > 0 && bytesPerSecond > 0 } ?: return rate
        val time = when {
            seconds >= 3600 -> "${seconds / 3600}h ${seconds / 60 % 60}m"
            seconds >= 60 -> "${seconds / 60}m ${seconds % 60}s"
            else -> "${seconds}s"
        }
        return "$rate · 剩余 $time"
    }
}

/** A per-download byte budget. Idle time accrues up to one short burst of credit. */
internal class DownloadThrottle(
    private val limitKbPerSecond: () -> Int,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val burstMillis = 250L
    private val gate = Mutex()
    // Credit is kept in thousandths of a byte so millisecond accounting remains exact.
    private var credit = 0L
    private var lastTick = clock()
    private var previousRate = limitKbPerSecond().toLong() * 1024

    fun readSize(bufferSize: Int): Int {
        val limit = limitKbPerSecond()
        return if (limit <= 0) bufferSize else
            minOf(bufferSize.toLong(), limit.toLong() * 1024 * burstMillis / 1000).toInt()
    }

    suspend fun pace(bytes: Int) {
        if (limitKbPerSecond() <= 0) return
        gate.withLock {
            var pending = bytes.toLong() * 1000
            while (pending > 0) {
                val now = clock()
                val rate = limitKbPerSecond().toLong() * 1024
                if (rate != previousRate) {
                    previousRate = rate
                    credit = 0
                    lastTick = now
                }
                if (rate <= 0) return
                credit = minOf(rate * burstMillis, credit + (now - lastTick).coerceIn(0, burstMillis) * rate)
                lastTick = now
                val available = minOf(credit, pending)
                credit -= available
                pending -= available
                if (pending > 0) sleep(((pending + rate - 1) / rate).coerceIn(1, 100))
            }
        }
    }
}

/** Receives network byte deltas and publishes a five-second rolling estimate in memory. */
internal class DownloadTransfer(
    private val limitKbPerSecond: () -> Int,
    private val publish: (DownloadTelemetry?) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Sample(val at: Long, val bytes: Long)
    private val samples = ArrayDeque<Sample>()
    private val throttle = DownloadThrottle(limitKbPerSecond, clock)
    private var received = 0L
    private var remaining: Long? = null
    private var lastTelemetry: DownloadTelemetry? = null
    private var finished = false

    val speedLimitKbPerSecond: Int get() = limitKbPerSecond()
    fun readSize(bufferSize: Int): Int = throttle.readSize(bufferSize)
    suspend fun pace(bytes: Int) = throttle.pace(bytes)

    @Synchronized fun report(bytesRead: Long, remainingBytes: Long?) {
        if (finished || bytesRead < 0) return
        val now = clock()
        if (samples.isEmpty()) samples.addLast(Sample(now, received))
        received += bytesRead
        remaining = remainingBytes
        sample(now)
    }

    @Synchronized fun refresh() {
        if (!finished && samples.isNotEmpty()) sample(clock())
    }

    @Synchronized fun finish() {
        if (finished) return
        finished = true
        samples.clear()
        if (lastTelemetry != null) publish(null)
    }

    private fun sample(now: Long) {
        if (now - samples.last().at < 250) return
        while (samples.size > 1 && samples[1].at <= now - 5000) samples.removeFirst()
        val first = samples.first()
        val rate = (received - first.bytes) * 1000.0 / (now - first.at)
        val eta = remaining?.takeIf { it > 0 && rate > 0 }?.let { ceil(it / rate).toLong() }
        val telemetry = DownloadTelemetry(rate, eta)
        samples.addLast(Sample(now, received))
        if (telemetry != lastTelemetry) {
            lastTelemetry = telemetry
            publish(telemetry)
        }
    }
}
