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
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class BiliApplication : Application() {
    override fun onCreate() {
        super.onCreate(); app = this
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

class TaskStore(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 1) {
    private val gson = BiliApplication.gson
    private val journal = PublicationJournal(File(context.filesDir, "download-recovery"), gson)
    private val downloadCache = File(context.cacheDir, "downloads")
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<List<DownloadEntry>>(emptyList())
    // List observers (filters, counts and completion detection) only need structural and state changes.
    val entries = mutable.asStateFlow()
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
    val completedEntries: StateFlow<List<DownloadEntry>> = mutable
        .map { list -> list.filter { it.state == "Completed" } }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, emptyList())
    val completedIds: StateFlow<Set<String>> = completedEntries
        .map { list -> list.mapTo(mutableSetOf()) { it.id } as Set<String> }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, emptySet())
    private var loaded = false
    private val lastPersistedAt = HashMap<String, Long>()

    init {
        storeScope.launch {
            synchronized(this@TaskStore) {
                ensureLoadedLocked()
            }
        }
    }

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
                list += if (entry.state in listOf("Queued", "Downloading", "Merging")) entry.copy(state = "Paused", message = "上次下载已暂停，可继续") else entry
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
            if (restored.committed && runCatching { UUID.fromString(saved.id).toString() == saved.id }.getOrDefault(false)) {
                File(downloadCache, saved.id).deleteRecursively()
            }
        }
        mutable.value = list
        loaded = true
    }

    override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL)") }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun persistLocked(entry: DownloadEntry) {
        val values = ContentValues().apply { put("id", entry.id); put("data", gson.toJson(entry)) }
        if (writableDatabase.insertWithOnConflict("tasks", null, values, SQLiteDatabase.CONFLICT_REPLACE) == -1L)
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
    @Synchronized internal fun delete(expected: DownloadEntry): Boolean {
        val id = expected.id
        val current = get(id) ?: return false
        if (!current.canRemoveAfterStop(expected)) return false
        lastPersistedAt.remove(id)
        writableDatabase.delete("tasks", "id = ?", arrayOf(id))
        journal.forget(id)
        progressRows.remove(id)
        mutable.value = mutable.value.filter { it.id != id }
        return true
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

    @Synchronized internal fun complete(entry: DownloadEntry, uri: String, name: String, output: AudioOutput?): Publication {
        val current = get(entry.id)
        // A provider may finish publishing just as a newer run starts. Keep its URI separately.
        val source = current?.takeIf { it.activeRun(entry.runGeneration) } ?: entry.copy(id = UUID.randomUUID().toString())
        val completed = source.copy(state = "Completed", progress = 1f, message = "下载完成", uri = uri,
            audioOutput = output, finalFileName = name, failureKind = null)
        val result = journal.record(completed, ::persistLocked)
        replaceInMemory(result.entry)
        return result
    }

    @Synchronized internal fun pause(id: String, canceled: Boolean, generation: Long?): DownloadEntry? {
        val current = get(id) ?: return null
        if (generation != null && current.runGeneration != generation) return null
        if (current.state in setOf("Completed", "Canceled") || !canceled && !QueueBatchAction.Pause.accepts(current.state)) return null
        val next = if (canceled) current.copy(state = "Canceled", message = "已取消")
            else current.copy(state = "Paused", message = "已暂停")
        put(next)
        return next
    }

    @Synchronized internal fun enqueue(requests: List<DownloadEntry>): List<Admission> {
        ensureLoadedLocked()
        val admissions = newAdmissions(mutable.value, requests)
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
        applyBatchLocked(targets.associate { it.id to when (action) {
            QueueBatchAction.Continue, QueueBatchAction.Retry -> it.queuedAgain()
            else -> action.replacement(it)
        } })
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
