package io.github.bilidownload

import com.google.gson.Gson
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal fun taskCacheDirectory(root: File, id: String): File? {
    if (id.length != 36 || runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
    val task = File(root, id)
    if (Files.isSymbolicLink(root.toPath()) || Files.isSymbolicLink(task.toPath())) return null
    return task
}

internal fun discardTaskCache(root: File, id: String) {
    val task = taskCacheDirectory(root, id) ?: return
    try {
        // walkFileTree does not follow links inside the task directory.
        Files.walkFileTree(task.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(dir: Path, error: java.io.IOException?): FileVisitResult {
                if (error != null) throw error
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    } catch (_: java.io.IOException) {
        // The cache can have been evicted. Cleanup cannot change a committed publication.
    }
}

/** A waiter owns a reference too, so a third run cannot slip past it on a new mutex. */
internal class DownloadLocks {
    private class Slot(val mutex: Mutex = Mutex(), var users: Int = 0)
    private val slots = mutableMapOf<String, Slot>()
    internal val size get() = synchronized(slots) { slots.size }

    suspend fun <T> withLock(id: String, block: suspend () -> T): T {
        val slot = synchronized(slots) { slots.getOrPut(id) { Slot() }.also { it.users++ } }
        try {
            return slot.mutex.withLock { block() }
        } finally {
            synchronized(slots) { if (--slot.users == 0) slots.remove(id) }
        }
    }
}

internal fun DownloadEntry.activeRun(generation: Long) =
    runGeneration == generation && QueueTaskStateFilter.Active.accepts(state)

internal fun DownloadEntry.canRemoveAfterStop(expected: DownloadEntry): Boolean {
    val requiredState = if (expected.state == "Completed") "Completed" else "Canceled"
    return id == expected.id && runGeneration == expected.runGeneration && uri == expected.uri && state == requiredState
}

internal fun DownloadEntry.restoredAfterRestart(): DownloadEntry =
    if (QueueTaskStateFilter.Active.accepts(state)) copy(state = "Paused", message = "上次下载已暂停，可继续") else this

internal fun DownloadEntry.stopped(canceled: Boolean): DownloadEntry? = when {
    state == "Completed" || state == "Canceled" -> null
    canceled -> copy(state = "Canceled", message = "已取消")
    QueueBatchAction.Pause.accepts(state) -> QueueBatchAction.Pause.replacement(this)
    else -> null
}

internal fun DownloadEntry.queuedAgain() = copy(
    state = "Queued", message = "等待下载", failureKind = null, runGeneration = runGeneration + 1,
    publicationPending = false
)

internal data class Admission(val queued: DownloadEntry, val previous: DownloadEntry? = null) {
    fun rollback(current: DownloadEntry?): DownloadEntry? {
        if (current?.id != queued.id || current.state != "Queued" || current.runGeneration != queued.runGeneration) return null
        // Never reuse the generation of a rejected start, even if the OS delivers a late callback.
        return previous?.copy(runGeneration = queued.runGeneration)
            ?: queued.copy(state = "Failed", message = "系统未接受下载任务，请保持应用可见后重试。")
    }
}

internal fun scheduleAdmissions(
    admissions: List<Admission>,
    start: (DownloadEntry) -> Unit,
    restore: (List<Admission>) -> Unit,
): Int {
    val rejected = mutableListOf<Admission>()
    val failedIds = HashSet<String>()
    for (entry in admissions.sortedBy { !it.queued.xDestination?.dependencies.isNullOrEmpty() }) {
        val queued = entry.queued
        if (queued.xDestination?.dependencies.orEmpty().any { it in failedIds } ||
            runCatching { start(queued) }.isFailure) {
            rejected += entry
            failedIds += queued.id
        }
    }
    if (rejected.isNotEmpty()) restore(rejected)
    return rejected.size
}

private data class DownloadKey(
    val mediaId: String, val quality: Int, val track: String?, val mp3: Int?,
    val destination: XDestination?, val extension: String?
)

private fun DownloadEntry.key() = DownloadKey(
    item.youtubeId ?: item.id, quality, audioOutput?.track?.id, audioOutput?.mp3Kbps,
    xDestination, if (item.x != null) outputFileName?.substringAfterLast('.') else null,
)

/** Resolve X references against both pre-existing and newly accepted attachments in this transaction. */
internal fun newAdmissions(existing: List<DownloadEntry>, requests: List<DownloadEntry>): List<Admission> {
    val active = existing.filter { QueueTaskStateFilter.Active.accepts(it.state) || it.state == "Paused" }
        .associateByTo(HashMap()) { it.key() }
    val related = mutableMapOf<String, MutableList<String>>()
    val added = mutableListOf<Admission>()
    for (request in requests.sortedBy { it.item.x?.document != null }) {
        val x = request.item.x
        val target = request.xDestination
        val entry = if (x?.document != null && target?.grouped == true)
            request.copy(xDestination = target.copy(dependencies = related[x.postId].orEmpty().toList()))
        else request
        val accepted = active.getOrPut(entry.key()) {
            entry.queuedAgain().also { added += Admission(it) }
        }
        if (x != null && x.document == null) related.getOrPut(x.postId) { mutableListOf() } += accepted.id
    }
    return added
}

internal data class Publication(val entry: DownloadEntry, val committed: Boolean)

/** A published URI is independent of SQLite and must survive process restart if the update fails. */
internal class PublicationJournal(private val directory: File, private val gson: Gson) {
    private fun receipt(id: String) = File(directory, UUID.nameUUIDFromBytes(id.toByteArray()).toString() + ".json")

    private fun write(entry: DownloadEntry) {
        directory.mkdirs()
        val target = receipt(entry.id)
        val temp = File(directory, target.name + ".tmp")
        temp.outputStream().use {
            it.write(gson.toJson(entry).toByteArray())
            it.fd.sync()
        }
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    fun forget(id: String) { receipt(id).delete() }

    fun pending(): List<DownloadEntry> = directory.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { file ->
        runCatching { gson.fromJson(file.readText(), DownloadEntry::class.java).takeIf {
            it.state == "Completed" && !it.uri.isNullOrBlank() && receipt(it.id) == file
        } }.getOrNull()
    }

    fun record(entry: DownloadEntry, persist: (DownloadEntry) -> Unit): Publication {
        val journaled = runCatching { write(entry) }.isSuccess
        return commit(entry, journaled, persist)
    }

    fun commit(entry: DownloadEntry, journaled: Boolean, persist: (DownloadEntry) -> Unit): Publication {
        try {
            persist(entry)
        } catch (_: Exception) {
            val message = if (journaled) "文件已保存，下载记录写入失败，重启后将重试。"
                else "文件已保存，记录和恢复信息写入失败，请保留文件并检查存储空间。"
            return Publication(entry.copy(message = message, publicationPending = true), false)
        }
        forget(entry.id)
        return Publication(entry, true)
    }
}
