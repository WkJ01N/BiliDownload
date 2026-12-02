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
class TaskStore(context: Context) : SQLiteOpenHelper(context, "tasks.db", null, 1) {
    private val gson = BiliApplication.gson
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutable = MutableStateFlow<List<DownloadEntry>>(emptyList())
    val entries = mutable.asStateFlow()
    val entriesSize: StateFlow<Int> = mutable
        .map { it.size }
        .distinctUntilChanged()
        .stateIn(storeScope, SharingStarted.Eagerly, 0)
    val activeDownloadCount: StateFlow<Int> = mutable
        .map { list -> list.count { it.state == "Queued" || it.state == "Downloading" || it.state == "Merging" } }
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
        readableDatabase.rawQuery("SELECT data FROM tasks ORDER BY rowid DESC", null).use { cursor ->
            while (cursor.moveToNext()) {
                val entry = gson.fromJson(cursor.getString(0), DownloadEntry::class.java)
                list += if (entry.state in listOf("Queued", "Downloading", "Merging")) entry.copy(state = "Paused", message = "上次下载已暂停，可继续") else entry
            }
        }
        mutable.value = list
        loaded = true
    }

    override fun onCreate(db: SQLiteDatabase) { db.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, data TEXT NOT NULL)") }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    private fun persistLocked(entry: DownloadEntry) {
        val values = ContentValues().apply { put("id", entry.id); put("data", gson.toJson(entry)) }
        writableDatabase.insertWithOnConflict("tasks", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        lastPersistedAt[entry.id] = android.os.SystemClock.uptimeMillis()
    }

    @Synchronized fun put(entry: DownloadEntry) {
        ensureLoadedLocked()
        persistLocked(entry)
        val previous = mutable.value
        mutable.value = if(previous.any { it.id == entry.id }) previous.map { if(it.id == entry.id) entry else it } else listOf(entry) + previous
    }
    @Synchronized fun delete(id: String) {
        ensureLoadedLocked()
        lastPersistedAt.remove(id)
        writableDatabase.delete("tasks", "id = ?", arrayOf(id))
        mutable.value = mutable.value.filter { it.id != id }
    }
    @Synchronized fun get(id: String): DownloadEntry? {
        ensureLoadedLocked()
        return mutable.value.firstOrNull { it.id == id }
    }
    @Synchronized internal fun snapshot(): List<DownloadEntry> {
        ensureLoadedLocked()
        return mutable.value
    }
    @Synchronized fun update(id: String, change: (DownloadEntry) -> DownloadEntry) { get(id)?.let { put(change(it)) } }

    @Synchronized internal fun applyBatch(action: QueueBatchAction, ids: Set<String>? = null): List<DownloadEntry> {
        ensureLoadedLocked()
        val targets = action.targets(mutable.value, ids)
        applyBatchLocked(targets.associate { it.id to action.replacement(it) })
        return targets
    }

    @Synchronized internal fun restoreUnscheduled(entries: List<DownloadEntry>) {
        ensureLoadedLocked()
        val queued = mutable.value.filter { it.state == "Queued" }.mapTo(HashSet()) { it.id }
        applyBatchLocked(entries.filter { it.id in queued }.associateBy { it.id })
    }

    private fun applyBatchLocked(updates: Map<String, DownloadEntry?>) {
        if (updates.isEmpty()) return
        writableDatabase.transaction {
            for ((id, entry) in updates) {
                if (entry != null) persistLocked(entry)
                else delete("tasks", "id = ?", arrayOf(id))
            }
        }
        for ((id, entry) in updates) if (entry == null) lastPersistedAt.remove(id)
        mutable.value = mutable.value.mapNotNull { if (it.id in updates) updates[it.id] else it }
    }

    @Synchronized fun updateProgress(id: String, state: String, progress: Float?, message: String): DownloadEntry? {
        ensureLoadedLocked()
        val current = mutable.value.firstOrNull { it.id == id } ?: return null
        if (!QueueBatchAction.Pause.accepts(current.state)) return null
        val updated = current.copy(state = state, progress = progress ?: current.progress, message = message)
        if (updated == current) return updated
        val now = android.os.SystemClock.uptimeMillis()
        val stateChanged = current.state != updated.state
        val shouldPersist = stateChanged || (now - (lastPersistedAt[id] ?: 0L) >= 3000L)
        if (shouldPersist) {
            persistLocked(updated)
        }
        mutable.value = mutable.value.map { if (it.id == id) updated else it }
        return updated
    }
}
