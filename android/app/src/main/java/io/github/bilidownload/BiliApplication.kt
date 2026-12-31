package io.github.bilidownload

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import com.google.gson.Gson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.onStart
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BiliApplication : Application() {
    override fun onCreate() {
        super.onCreate(); app = this
        AppDiagnosticsLog.recordLaunch()
        networkSettings = NetworkSettingsStore(getSharedPreferences("settings", MODE_PRIVATE))
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("downloads", "媒体下载", NotificationManager.IMPORTANCE_LOW))
        components = MediaComponents(this)
        audio = AudioProcessor(this)
        youtube = YoutubeClient(this, Session(this, "youtube-session", "BiliDownloadYoutubeSession")); session = Session(this); api = BiliApi(session); store = TaskStore(this); engine = DownloadEngine(this)
        netease = NeteaseClient(this, Session(this, "netease-session", "BiliDownloadNeteaseSession"))
    }
    companion object {
        val gson = Gson()
        lateinit var app: BiliApplication; private set
        lateinit var session: Session; private set
        lateinit var audio: AudioProcessor; private set
        lateinit var components: MediaComponents; private set
        lateinit var youtube: YoutubeClient; private set
        lateinit var api: BiliApi; private set
        lateinit var store: TaskStore; private set
        lateinit var engine: DownloadEngine; private set
        lateinit var netease: NeteaseClient; private set
        internal lateinit var networkSettings: NetworkSettingsStore; private set
    }
}

/** Only running rows need a live stream. Writes are serialized by TaskStore, reads by Compose are lock-free. */
internal class TaskProgress {
    private val running = ConcurrentHashMap<String, MutableStateFlow<DownloadEntry>>()

    fun observe(row: DownloadEntry): StateFlow<DownloadEntry>? = running[row.id]?.takeIf {
        it.value.runGeneration == row.runGeneration && it.value.state == row.state
    }

    operator fun get(id: String): DownloadEntry? = running[id]?.value

    fun replace(row: DownloadEntry) {
        if (row.state != "Downloading" && row.state != "Merging") {
            running.remove(row.id)
            return
        }
        val stream = running[row.id]
        if (stream == null || stream.value.runGeneration != row.runGeneration || stream.value.state != row.state) {
            running[row.id] = MutableStateFlow(row)
        } else {
            stream.value = row
        }
    }

    fun remove(id: String) { running.remove(id) }

    fun snapshot(rows: List<DownloadEntry>): List<DownloadEntry> =
        if (running.isEmpty()) rows else rows.map { observe(it)?.value ?: it }
}

class TaskStore(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 2) {
    private val gson = BiliApplication.gson
    private val journal = PublicationJournal(File(context.filesDir, "download-recovery"), gson)
    private val downloadCache = File(context.cacheDir, "downloads")
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<List<DownloadEntry>>(emptyList())
    private val recycledMutable = MutableStateFlow<List<RecycledEntry>>(emptyList())
    // List observers (filters, counts and completion detection) only need structural and state changes.
    val entries = mutable.asStateFlow()
    internal val recycledEntries = recycledMutable.asStateFlow()
    val recycledCount: StateFlow<Int> = recycledMutable
        .map { it.size }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, 0)
    private val progressRows = TaskProgress()
    internal fun progressFor(row: DownloadEntry): StateFlow<DownloadEntry>? = progressRows.observe(row)
    val entriesSize: StateFlow<Int> = mutable
        .map { it.size }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, 0)
    val activeDownloadCount: StateFlow<Int> = mutable
        .map { list -> list.count { QueueTaskStateFilter.Active.accepts(it.state) } }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, 0)
    val queueEntries: StateFlow<List<DownloadEntry>> = mutable
        .map { list -> list.filter { it.state != "Completed" } }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, emptyList())
    private var loaded = false
    private val lastPersistedAt = HashMap<String, Long>()

    // null means SQLite has not been loaded. An empty list is a confirmed empty history.
    val completedEntries: StateFlow<List<DownloadEntry>?> = mutable
        .onStart { ensureLoadedLocked() }
        .map { list ->
            val completed = list.filter { it.state == "Completed" }
            if (completed.any { it.completedAtMs > 0L || it.createdAtMs > 0L }) {
                completed.withIndex()
                    .sortedWith(
                        compareByDescending<IndexedValue<DownloadEntry>> {
                            it.value.completedAtMs.takeIf { ts -> ts > 0L } ?: it.value.createdAtMs.takeIf { ts -> ts > 0L } ?: 0L
                        }.thenBy { it.index },
                    )
                    .map { it.value }
            } else {
                completed
            }
        }
        .stateIn(storeScope, SharingStarted.Eagerly, null)

    @Synchronized private fun ensureLoadedLocked() {
        if (loaded) return
        val list = mutableListOf<DownloadEntry>()
        readableDatabase.rawQuery("SELECT id, data FROM tasks ORDER BY rowid DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                val entry = runCatching {
                    gson.fromJson(cursor.getString(1), DownloadEntry::class.java)?.takeIf {
                        it.id == cursor.getString(0) && it.item.id.isNotBlank() && it.state.isNotBlank()
                    }
                }.getOrNull() ?: continue
                list += entry.restoredAfterRestart()
            }
        }
        for (saved in journal.pending()) {
            val index = list.indexOfFirst { it.id == saved.id }
            val current = list.getOrNull(index)
            if (current != null && (current.runGeneration != saved.runGeneration || current.state == "Completed")) {
                journal.forget(saved.id)
                continue
            }
            val restored = journal.commit(saved, journaled = true, ::persistLocked)
            if (index >= 0) list[index] = restored.entry else list.add(0, restored.entry)
            if (restored.committed) discardTaskCache(downloadCache, saved.id)
        }
        mutable.value = list
        val recycled = mutableListOf<RecycledEntry>()
        readableDatabase.rawQuery("SELECT id, deleted_at, data FROM recycle_bin ORDER BY deleted_at DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val deletedAtMs = cursor.getLong(1)
                val entry = runCatching {
                    gson.fromJson(cursor.getString(2), DownloadEntry::class.java)?.takeIf {
                        it.id == id && it.item.id.isNotBlank() && it.state.isNotBlank()
                    }
                }.getOrNull() ?: continue
                recycled += RecycledEntry(entry.copy(state = "Completed", publicationPending = false), deletedAtMs)
            }
        }
        recycledMutable.value = recycled
        loaded = true
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS recycle_bin (id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL, data TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS recycle_bin (id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL, data TEXT NOT NULL)")
        }
    }

    private fun persistLocked(entry: DownloadEntry) {
        val json = gson.toJson(entry)
        val updateValues = ContentValues().apply { put("data", json) }
        val updated = writableDatabase.update("tasks", updateValues, "id = ?", arrayOf(entry.id))
        if (updated > 0) return
        val insertValues = ContentValues().apply {
            put("id", entry.id)
            put("data", json)
        }
        if (writableDatabase.insert("tasks", null, insertValues) == -1L)
            throw BiliException("下载记录写入失败，请检查存储空间。")
    }

    @Synchronized fun put(entry: DownloadEntry) {
        ensureLoadedLocked()
        persistLocked(entry)
        replaceInMemory(entry)
    }

    private fun replaceInMemory(entry: DownloadEntry) {
        progressRows.replace(entry)
        if (!QueueTaskStateFilter.Active.accepts(entry.state)) lastPersistedAt.remove(entry.id)
        val previous = mutable.value
        val index = previous.indexOfFirst { it.id == entry.id }
        mutable.value = if (index < 0) listOf(entry) + previous else previous.toMutableList().apply { set(index, entry) }
    }
    @Synchronized internal fun delete(expected: DownloadEntry, moveToRecycleBin: Boolean = false, deletedAtMs: Long = System.currentTimeMillis()): Boolean {
        val id = expected.id
        val current = get(id) ?: return false
        if (!current.canRemoveAfterStop(expected)) return false
        lastPersistedAt.remove(id)
        val recycled = if (moveToRecycleBin && current.state == "Completed") {
            RecycledEntry(current.copy(state = "Completed", publicationPending = false), deletedAtMs)
        } else null
        writableDatabase.transaction {
            delete("tasks", "id = ?", arrayOf(id))
            if (recycled != null) {
                val values = ContentValues().apply {
                    put("id", recycled.entry.id)
                    put("deleted_at", recycled.deletedAtMs)
                    put("data", gson.toJson(recycled.entry))
                }
                if (insertWithOnConflict("recycle_bin", null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L) {
                    throw BiliException("回收站记录写入失败，请检查存储空间。")
                }
            }
        }
        journal.forget(id)
        progressRows.remove(id)
        mutable.value = mutable.value.filter { it.id != id }
        if (recycled != null) {
            recycledMutable.value = listOf(recycled) + recycledMutable.value.filter { it.entry.id != id }
        }
        return true
    }

    @Synchronized internal fun moveCompletedToRecycleBin(
        expected: List<DownloadEntry>,
        deletedAtMs: Long = System.currentTimeMillis(),
    ): List<DownloadEntry> {
        ensureLoadedLocked()
        val matched = expected.mapNotNull { candidate ->
            val current = get(candidate.id) ?: return@mapNotNull null
            current.takeIf { it.state == "Completed" && it.canRemoveAfterStop(candidate) }
        }
        if (matched.isEmpty()) return emptyList()
        val added = matched.mapIndexed { index, entry ->
            RecycledEntry(entry.copy(state = "Completed", publicationPending = false), deletedAtMs + index)
        }
        writableDatabase.transaction {
            for (item in added) {
                delete("tasks", "id = ?", arrayOf(item.entry.id))
                val values = ContentValues().apply {
                    put("id", item.entry.id)
                    put("deleted_at", item.deletedAtMs)
                    put("data", gson.toJson(item.entry))
                }
                if (insertWithOnConflict("recycle_bin", null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L) {
                    throw BiliException("回收站记录写入失败，请检查存储空间。")
                }
            }
        }
        val removedIds = matched.mapTo(HashSet()) { it.id }
        for (id in removedIds) {
            progressRows.remove(id)
            lastPersistedAt.remove(id)
            journal.forget(id)
        }
        mutable.value = mutable.value.filter { it.id !in removedIds }
        recycledMutable.value = added.asReversed() + recycledMutable.value.filter { it.entry.id !in removedIds }
        return matched
    }

    @Synchronized internal fun restoreFromRecycleBin(ids: Set<String>): Int {
        ensureLoadedLocked()
        if (ids.isEmpty()) return 0
        val targets = recycledMutable.value.filter { it.entry.id in ids }
        if (targets.isEmpty()) return 0
        val usedIds = mutable.value.mapTo(HashSet()) { it.id }
        val pairs = targets.map { recycled ->
            val restoredId = if (usedIds.add(recycled.entry.id)) recycled.entry.id else {
                var next = UUID.randomUUID().toString()
                while (!usedIds.add(next)) next = UUID.randomUUID().toString()
                next
            }
            recycled.entry.id to recycled.entry.copy(id = restoredId, state = "Completed", publicationPending = false)
        }
        writableDatabase.transaction {
            for ((recycledId, restored) in pairs) {
                delete("recycle_bin", "id = ?", arrayOf(recycledId))
                persistLocked(restored)
            }
        }
        val removedRecycledIds = pairs.mapTo(HashSet()) { it.first }
        recycledMutable.value = recycledMutable.value.filter { it.entry.id !in removedRecycledIds }
        mutable.value = pairs.map { it.second } + mutable.value
        return pairs.size
    }

    @Synchronized internal fun deleteFromRecycleBin(ids: Set<String>): List<RecycledEntry> {
        ensureLoadedLocked()
        if (ids.isEmpty()) return emptyList()
        val found = recycledMutable.value.filter { it.entry.id in ids }
        if (found.isEmpty()) return emptyList()
        writableDatabase.transaction {
            for (item in found) {
                delete("recycle_bin", "id = ?", arrayOf(item.entry.id))
            }
        }
        val removedIds = found.mapTo(HashSet()) { it.entry.id }
        recycledMutable.value = recycledMutable.value.filter { it.entry.id !in removedIds }
        return found
    }

    @Synchronized internal fun clearRecycleBin(): List<RecycledEntry> {
        ensureLoadedLocked()
        val all = recycledMutable.value
        if (all.isEmpty()) return emptyList()
        writableDatabase.delete("recycle_bin", null, null)
        recycledMutable.value = emptyList()
        return all
    }

    @Synchronized internal fun purgeExpiredRecycleBin(retentionDays: Int, nowMs: Long = System.currentTimeMillis()): Int {
        ensureLoadedLocked()
        val days = RecycleBinPolicy.normalizeDays(retentionDays)
        if (days <= 0) return 0
        val expired = recycledMutable.value.filter { RecycleBinPolicy.isExpired(it.deletedAtMs, days, nowMs) }
        if (expired.isEmpty()) return 0
        writableDatabase.transaction {
            for (item in expired) {
                delete("recycle_bin", "id = ?", arrayOf(item.entry.id))
            }
        }
        val expiredIds = expired.mapTo(HashSet()) { it.entry.id }
        recycledMutable.value = recycledMutable.value.filter { it.entry.id !in expiredIds }
        return expired.size
    }

    @Synchronized internal fun requeueBatch(requests: List<Pair<DownloadEntry, DownloadEntry>>): List<Admission> {
        ensureLoadedLocked()
        val admissions = mutableListOf<Admission>()
        val updated = LinkedHashMap<String, DownloadEntry>()
        for ((nextEntry, expected) in requests) {
            val previous = get(nextEntry.id) ?: continue
            if (previous.state != "Completed" || previous.state != expected.state ||
                previous.uri != expected.uri || previous.runGeneration != expected.runGeneration) continue
            val original = if (previous.publicationPending) previous.copy(message = "下载完成", publicationPending = false) else previous
            val queued = nextEntry.queuedAgain()
            admissions += Admission(queued, original)
            updated[queued.id] = queued
        }
        if (admissions.isEmpty()) return emptyList()
        applyBatchLocked(updated)
        return admissions
    }
    @Synchronized fun get(id: String): DownloadEntry? {
        ensureLoadedLocked()
        return progressRows[id] ?: mutable.value.firstOrNull { it.id == id }
    }
    @Synchronized internal fun snapshot(): List<DownloadEntry> {
        ensureLoadedLocked()
        return progressRows.snapshot(mutable.value)
    }
    @Synchronized internal fun updateRun(entry: DownloadEntry, change: (DownloadEntry) -> DownloadEntry) {
        get(entry.id)?.takeIf { it.activeRun(entry.runGeneration) }?.let { put(change(it)) }
    }

    @Synchronized internal fun complete(
        entry: DownloadEntry,
        uri: String,
        name: String,
        output: AudioOutput?,
        fileSizeBytes: Long? = null,
        message: String = "下载完成",
    ): Publication {
        val current = get(entry.id)
        // A provider may finish publishing just as a newer run starts. Keep its URI separately.
        val source = current?.takeIf { it.activeRun(entry.runGeneration) } ?: entry.copy(id = UUID.randomUUID().toString())
        val now = System.currentTimeMillis()
        val completed = source.copy(
            state = "Completed",
            progress = 1f,
            message = message,
            uri = uri,
            audioOutput = output,
            finalFileName = name,
            failureKind = null,
            createdAtMs = source.createdAtMs.takeIf { it > 0L } ?: now,
            completedAtMs = now,
            fileSizeBytes = fileSizeBytes?.takeIf { it > 0L } ?: source.fileSizeBytes,
        )
        val result = journal.record(completed, ::persistLocked)
        replaceInMemory(result.entry)
        return result
    }

    @Synchronized internal fun backfillCompletedMetadata(
        id: String,
        fileSizeBytes: Long?,
        completedAtMs: Long?,
        danmakuVideoFileSizeBytes: Long? = null,
    ) {
        ensureLoadedLocked()
        val current = mutable.value.firstOrNull { it.id == id } ?: return
        if (current.state != "Completed") return
        val nextSize = current.fileSizeBytes ?: fileSizeBytes?.takeIf { it > 0L }
        val nextCompleted = if (current.completedAtMs > 0L) current.completedAtMs else (completedAtMs?.takeIf { it > 0L } ?: 0L)
        val nextDmSize = current.danmakuVideoFileSizeBytes ?: danmakuVideoFileSizeBytes?.takeIf { it > 0L }
        if (nextSize == current.fileSizeBytes && nextCompleted == current.completedAtMs && nextDmSize == current.danmakuVideoFileSizeBytes) return
        val updated = current.copy(
            fileSizeBytes = nextSize,
            completedAtMs = nextCompleted,
            danmakuVideoFileSizeBytes = nextDmSize,
        )
        persistLocked(updated)
        replaceInMemory(updated)
    }

    @Synchronized internal fun updatePostBurnResult(
        id: String,
        overwriteOriginal: Boolean,
        savedUri: String,
        sizeBytes: Long?,
    ) {
        ensureLoadedLocked()
        val current = mutable.value.firstOrNull { it.id == id } ?: return
        if (current.state != "Completed") return
        val validSize = sizeBytes?.takeIf { it > 0L }
        val updated = if (overwriteOriginal) {
            current.copy(
                uri = savedUri,
                fileSizeBytes = validSize ?: current.fileSizeBytes,
            )
        } else {
            current.copy(
                danmakuVideoUri = savedUri,
                danmakuVideoFileSizeBytes = validSize,
            )
        }
        persistLocked(updated)
        replaceInMemory(updated)
    }

    @Synchronized internal fun updateCompressedVideoEntry(
        id: String,
        savedUri: String,
        finalName: String,
        sizeBytes: Long?,
        summary: String,
    ) {
        ensureLoadedLocked()
        val current = mutable.value.firstOrNull { it.id == id } ?: return
        if (current.state != "Completed") return
        val validSize = sizeBytes?.takeIf { it > 0L }
        val updated = current.copy(
            uri = savedUri,
            finalFileName = finalName,
            fileSizeBytes = validSize ?: current.fileSizeBytes,
            completedAtMs = System.currentTimeMillis(),
            message = summary.ifBlank { "已完成压缩" },
        )
        persistLocked(updated)
        replaceInMemory(updated)
    }

    @Synchronized internal fun recordCompressedVideoEntry(
        sourceEntry: DownloadEntry?,
        savedUri: String,
        finalName: String,
        sizeBytes: Long?,
        summary: String,
    ) {
        ensureLoadedLocked()
        val now = System.currentTimeMillis()
        val stem = finalName.substringBeforeLast('.').ifBlank { finalName }
        val baseItem = sourceEntry?.item?.copy(
            id = "compressed:${UUID.randomUUID()}",
            title = stem,
        ) ?: MediaItem(
            id = "local-video:${UUID.randomUUID()}",
            title = stem,
            partTitle = "",
            kind = "video",
            aid = 0L,
            bvid = "",
            cid = 0L,
            episodeId = 0L,
            index = 0,
        )
        val entry = DownloadEntry(
            id = UUID.randomUUID().toString(),
            item = baseItem,
            quality = sourceEntry?.quality ?: 0,
            state = "Completed",
            progress = 1f,
            message = summary.ifBlank { "已完成压缩" },
            uri = savedUri,
            outputFileName = finalName,
            finalFileName = finalName,
            collectionDirectory = sourceEntry?.collectionDirectory,
            createdAtMs = now,
            completedAtMs = now,
            fileSizeBytes = sizeBytes?.takeIf { it > 0L },
        )
        val result = journal.record(entry, ::persistLocked)
        replaceInMemory(result.entry)
    }

    @Synchronized internal fun applyLocalFileDeletion(
        id: String,
        deletedOriginal: Boolean,
        deletedDanmaku: Boolean,
    ) {
        ensureLoadedLocked()
        val current = mutable.value.firstOrNull { it.id == id } ?: return
        if (current.state != "Completed") return
        val updated = CompletedVideoFiles.applyKeptEntryFileDeletion(current, deletedOriginal, deletedDanmaku)
        if (updated == current) return
        persistLocked(updated)
        replaceInMemory(updated)
    }

    @Synchronized internal fun pause(id: String, canceled: Boolean, generation: Long?): DownloadEntry? {
        val current = get(id) ?: return null
        if (generation != null && current.runGeneration != generation) return null
        val next = current.stopped(canceled) ?: return null
        put(next)
        return next
    }

    @Synchronized internal fun enqueue(requests: List<DownloadEntry>): List<Admission> {
        ensureLoadedLocked()
        val now = System.currentTimeMillis()
        val stamped = requests.map { if (it.createdAtMs > 0L) it else it.copy(createdAtMs = now) }
        val admissions = newAdmissions(mutable.value, stamped)
        if (admissions.isNotEmpty()) {
            writableDatabase.transaction { admissions.forEach { persistLocked(it.queued) } }
            mutable.value = admissions.asReversed().map { it.queued } + mutable.value
        }
        return admissions
    }

    @Synchronized internal fun requeue(entry: DownloadEntry, expected: DownloadEntry): Admission? {
        val previous = get(entry.id) ?: return null
        if (previous.state !in setOf("Paused", "Failed", "Completed") || previous.state != expected.state ||
            previous.uri != expected.uri || previous.runGeneration != expected.runGeneration) return null
        // Before reusing this id, make sure a rejected restart can restore the published URI.
        val original = if (previous.publicationPending) {
            val recovered = previous.copy(message = "下载完成", publicationPending = false)
            put(recovered)
            journal.forget(recovered.id)
            recovered
        } else previous
        val admission = Admission(entry.queuedAgain(), original)
        put(admission.queued)
        return admission
    }

    @Synchronized internal fun applyBatch(action: QueueBatchAction, ids: Set<String>? = null): List<DownloadEntry> {
        ensureLoadedLocked()
        val targets = action.targets(snapshot(), ids)
        applyBatchLocked(targets.associate { it.id to action.replacement(it) })
        return targets
    }

    @Synchronized internal fun restoreUnscheduled(entries: List<Admission>) {
        ensureLoadedLocked()
        val current = mutable.value.associateBy { it.id }
        val rollback = entries.mapNotNull { it.rollback(current[it.queued.id]) }.associateBy { it.id }
        try {
            applyBatchLocked(rollback)
        } catch (e: Exception) {
            mutable.value = mutable.value.map { rollback[it.id] ?: it }
            throw e
        }
    }

    private fun applyBatchLocked(updates: Map<String, DownloadEntry?>) {
        if (updates.isEmpty()) return
        writableDatabase.transaction {
            for ((id, entry) in updates) {
                if (entry != null) persistLocked(entry)
                else delete("tasks", "id = ?", arrayOf(id))
            }
        }
        for ((id, entry) in updates) {
            progressRows.remove(id)
            lastPersistedAt.remove(id)
            if (entry == null) journal.forget(id)
        }
        mutable.value = mutable.value.mapNotNull { if (it.id in updates) updates[it.id] else it }
    }

    @Synchronized internal fun updateProgress(id: String, generation: Long, state: String, progress: Float?,
                                              message: String, failureKind: String? = null): DownloadEntry? {
        val current = get(id) ?: return null
        val updated = current.progressUpdate(generation, state, progress, message, failureKind) ?: return null
        val now = android.os.SystemClock.uptimeMillis()
        val stateChanged = current.state != updated.state
        val shouldPersist = stateChanged || (now - (lastPersistedAt[id] ?: 0L) >= 3000L)
        if (shouldPersist) {
            try {
                persistLocked(updated)
                lastPersistedAt[id] = now
            } catch (e: Exception) {
                if (state != "Failed" && state != "Paused") throw e
                val fallback = updated.copy(message = "下载记录保存失败，请检查存储空间。")
                replaceInMemory(fallback)
                return fallback
            }
        }
        if (stateChanged || progressRows[id] == null) replaceInMemory(updated)
        else progressRows.replace(updated)
        return updated
    }
}
