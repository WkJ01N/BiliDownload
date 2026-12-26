package io.github.bilidownload

import android.app.*
import android.app.job.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.SystemClock
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.net.toUri
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

internal data class DownloadNotificationSummary(
    val title: String,
    val text: String,
    val progressPercent: Int,
    val indeterminate: Boolean,
    val ongoing: Boolean,
    val singleEntry: DownloadEntry?,
)

internal fun summarizeDownloadNotification(entries: Collection<DownloadEntry>): DownloadNotificationSummary? {
    if (entries.isEmpty()) return null
    val active = entries.filter { QueueTaskStateFilter.Active.accepts(it.state) }
    val list = active.ifEmpty { entries.toList() }
    if (list.size == 1) {
        val single = list.first()
        val percent = single.progress.progressPercent()
        val indeterminate = single.state == "Queued" && percent <= 0
        return DownloadNotificationSummary(
            title = single.item.title,
            text = single.message,
            progressPercent = percent,
            indeterminate = indeterminate,
            ongoing = QueueTaskStateFilter.Active.accepts(single.state),
            singleEntry = single,
        )
    }
    val running = list.firstOrNull { it.state == "Downloading" || it.state == "Merging" } ?: list.first()
    val avgPercent = (list.sumOf { it.progress.progressPercent() }.toFloat() / list.size).roundToInt().coerceIn(0, 100)
    val detail = buildString {
        append(running.item.title)
        if (running.message.isNotBlank()) {
            append(" · ")
            append(running.message)
        }
    }
    return DownloadNotificationSummary(
        title = "正在下载 ${list.size} 个任务（$avgPercent%）",
        text = detail,
        progressPercent = avgPercent,
        indeterminate = false,
        ongoing = active.isNotEmpty(),
        singleEntry = null,
    )
}

object DownloadActions {
    internal const val PAUSE_ALL_MARKER = "__ALL__"
    internal data class BatchResult(val added: Int, val failed: Int)

    internal suspend fun enqueue(context: Context, requests: List<DownloadEntry>): BatchResult = withContext(Dispatchers.IO) {
        val group = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean(FileNaming.AUTO_COLLECTION_DIRECTORY_KEY, false)
        val admissions = BiliApplication.store.enqueue(if (group) requests.map {
            it.copy(collectionDirectory = FileNaming.collectionDirectoryName(it.item))
        } else requests)
        val failed = start(context, admissions)
        BatchResult(admissions.size - failed, failed)
    }

    suspend fun schedule(context: Context, entry: DownloadEntry, expected: DownloadEntry = entry): Boolean = withContext(Dispatchers.IO) {
        if (expected.state == "Queued") {
            val result = enqueue(context, listOf(entry))
            if (result.failed > 0) throw BiliException("系统未接受下载任务，请保持应用可见后重试。")
            return@withContext result.added > 0
        }
        val admission = BiliApplication.store.requeue(entry, expected) ?: return@withContext false
        if (start(context, listOf(admission)) != 0) throw BiliException("系统未接受下载任务，请保持应用可见后重试。")
        true
    }

    internal suspend fun redownloadCompletedBatch(context: Context, entries: List<DownloadEntry>): BatchResult = withContext(Dispatchers.IO) {
        val requests = entries.filter { it.state == "Completed" }.map { entry ->
            val request = entry.copy(
                progress = 0f,
                uri = null,
                finalFileName = null,
                outputFileName = entry.finalFileName ?: entry.outputFileName,
                outputFileNameTemplate = entry.outputFileNameTemplate.takeIf { entry.finalFileName == null },
            )
            request to entry
        }
        val admissions = BiliApplication.store.requeueBatch(requests)
        if (admissions.isEmpty()) return@withContext BatchResult(0, 0)
        val failed = start(context, admissions)
        BatchResult(admissions.size - failed, failed)
    }

    private fun start(context: Context, admissions: List<Admission>) = scheduleAdmissions(
        admissions, { startScheduledJob(context, it) }
    ) { rejected ->
        try { BiliApplication.store.restoreUnscheduled(rejected) }
        finally { rejected.forEach { BiliApplication.engine.wakeDocuments(it.queued.id) } }
    }

    private fun startScheduledJob(context: Context, entry: DownloadEntry) {
        if (entry.waitsForAttachments(BiliApplication.store.entries.value)) return
        // Prefer a genuine dataSync ForegroundService on all Android versions so switching to the
        // background keeps sockets, CPU and the progress notification alive on OEM ROMs (Android 14-16
        // JobScheduler UIDT jobs are frequently preempted with onStopJob on background switch).
        val intent = Intent(context, DownloadForegroundService::class.java)
            .putExtra("entry", entry.id)
            .putExtra("generation", entry.runGeneration)
        val startedFgs = runCatching { context.startForegroundService(intent) != null }.getOrDefault(false)
        if (startedFgs) return

        // Fallback to User-Initiated JobScheduler on API 34+ only if FGS launch was disallowed from background.
        if (Build.VERSION.SDK_INT >= 34) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val pending = scheduler.allPendingJobs.associateBy { it.id }
            var jobId = (entry.id to entry.runGeneration).hashCode() and Int.MAX_VALUE
            while (jobId == 0 || jobId in pending) jobId = (jobId + 1) and Int.MAX_VALUE
            val info = JobInfo.Builder(jobId, ComponentName(context, DownloadJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setUserInitiated(true)
                .setExtras(PersistableBundle().apply {
                    putString("entry", entry.id)
                    putLong("generation", entry.runGeneration)
                }).build()
            if (scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) return
        }
        throw BiliException("系统未接受下载任务，请保持应用可见后重试。")
    }

    private fun cancelPending(context: Context, entries: List<DownloadEntry>) {
        if (entries.isEmpty()) return
        entries.forEach { DownloadForegroundService.cancelTask(it.id, it.runGeneration) }
        if (Build.VERSION.SDK_INT < 34) return
        val generations = entries.associate { it.id to it.runGeneration }
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.allPendingJobs.filter {
            generations[it.extras.getString("entry")] == it.extras.getLong("generation")
        }.forEach { scheduler.cancel(it.id) }
    }

    internal suspend fun applyBatch(context: Context, action: QueueBatchAction, ids: Set<String>): Int = withContext(Dispatchers.IO) {
        val targets = BiliApplication.store.applyBatch(action, ids)
        when (action) {
            QueueBatchAction.Pause -> {
                targets.forEach(BiliApplication.engine::stop)
                cancelPending(context, targets)
            }
            QueueBatchAction.Continue, QueueBatchAction.Retry ->
                return@withContext start(context, targets.asReversed().map { Admission(it.queuedAgain(), it) })
            QueueBatchAction.ClearCanceled -> targets.forEach { BiliApplication.engine.discardCanceledCache(it) }
            QueueBatchAction.ClearCompleted -> Unit
        }
        0
    }

    suspend fun pause(context: Context, id: String, canceled: Boolean = false, generation: Long? = null) {
        val current = BiliApplication.store.get(id) ?: return
        if (generation != null && generation != current.runGeneration) return
        BiliApplication.engine.pause(id, canceled, current.runGeneration)
        cancelPending(context, listOf(current))
    }

    internal enum class Removal { Removed, Changed, FileRetained }

    internal suspend fun remove(
        context: Context,
        entry: DownloadEntry,
        approvedUri: String?,
        moveToRecycleBin: Boolean = true,
    ): Removal = remove(context, entry, listOfNotNull(approvedUri), moveToRecycleBin)

    internal suspend fun remove(
        context: Context,
        entry: DownloadEntry,
        approvedUris: Collection<String>,
        moveToRecycleBin: Boolean = true,
    ): Removal {
        val validUris = approvedUris.filter { it.isNotBlank() }.distinct()
        if (validUris.isNotEmpty() && (entry.state != "Completed" || validUris.any { it != entry.uri && it != entry.danmakuVideoUri })) {
            return Removal.Changed
        }
        if (entry.state != "Completed") pause(context, entry.id, true, entry.runGeneration)
        val recycle = moveToRecycleBin && entry.state == "Completed"
        if (!BiliApplication.store.delete(entry, moveToRecycleBin = recycle)) return Removal.Changed
        if (validUris.isEmpty()) return Removal.Removed
        var anyFailed = false
        for (uri in validUris) {
            if (!deleteMediaUriIfUnused(context, uri)) anyFailed = true
        }
        return if (anyFailed) Removal.FileRetained else Removal.Removed
    }

    internal fun deleteMediaUriIfUnused(
        context: Context,
        approvedUri: String,
        checkRecycleBin: Boolean = false,
        ignoreEntryId: String? = null,
    ): Boolean {
        if (BiliApplication.store.entries.value.any { it.id != ignoreEntryId && (it.uri == approvedUri || it.danmakuVideoUri == approvedUri) }) return false
        if (checkRecycleBin && BiliApplication.store.recycledEntries.value.any { it.entry.uri == approvedUri || it.entry.danmakuVideoUri == approvedUri }) return false
        val uri = approvedUri.toUri()
        val deletedViaResolver = runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        return deletedViaResolver || runCatching {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)?.delete() == true
        }.getOrDefault(false)
    }

    internal suspend fun deleteLocalFilesOnly(
        context: Context,
        entries: List<DownloadEntry>,
        approvedUrisByEntryId: Map<String, List<String>>,
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        var deletedCount = 0
        var failedCount = 0
        val attempted = HashSet<String>()
        for (entry in entries) {
            if (entry.state != "Completed") continue
            val uris = approvedUrisByEntryId[entry.id].orEmpty().filter { it.isNotBlank() }.distinct()
            if (uris.isEmpty()) continue
            var deletedOrig = false
            var deletedDm = false
            for (uri in uris) {
                val ok = if (attempted.add(uri)) {
                    deleteMediaUriIfUnused(context, uri, checkRecycleBin = true, ignoreEntryId = entry.id)
                } else {
                    true
                }
                if (ok) {
                    deletedCount++
                    if (uri == entry.uri) deletedOrig = true
                    if (uri == entry.danmakuVideoUri) deletedDm = true
                } else {
                    failedCount++
                }
            }
            if (deletedOrig || deletedDm) {
                BiliApplication.store.applyLocalFileDeletion(
                    id = entry.id,
                    deletedOriginal = deletedOrig,
                    deletedDanmaku = deletedDm,
                )
            }
        }
        deletedCount to failedCount
    }

    internal suspend fun deleteRecycled(context: Context, ids: Set<String>, approvedUris: Set<String>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val removed = BiliApplication.store.deleteFromRecycleBin(ids)
        if (removed.isEmpty()) return@withContext 0 to 0
        var failedFiles = 0
        val attempted = HashSet<String>()
        for (item in removed) {
            for (uri in listOfNotNull(item.entry.uri, item.entry.danmakuVideoUri)) {
                if (uri in approvedUris && attempted.add(uri)) {
                    if (!deleteMediaUriIfUnused(context, uri, checkRecycleBin = true)) failedFiles++
                }
            }
        }
        removed.size to failedFiles
    }

    internal suspend fun clearRecycleBin(context: Context, approvedUris: Set<String>): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val removed = BiliApplication.store.clearRecycleBin()
        if (removed.isEmpty()) return@withContext 0 to 0
        var failedFiles = 0
        val attempted = HashSet<String>()
        for (item in removed) {
            for (uri in listOfNotNull(item.entry.uri, item.entry.danmakuVideoUri)) {
                if (uri in approvedUris && attempted.add(uri)) {
                    if (!deleteMediaUriIfUnused(context, uri, checkRecycleBin = true)) failedFiles++
                }
            }
        }
        removed.size to failedFiles
    }

    internal fun placeholder(context: Context): Notification {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, "downloads")
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle("正在准备下载")
            .setContentIntent(open)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    fun notification(context: Context, entry: DownloadEntry): Notification {
        val summary = summarizeDownloadNotification(listOf(entry))!!
        return notificationFromSummary(context, summary)
    }

    internal fun notificationFromSummary(context: Context, summary: DownloadNotificationSummary): Notification {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pauseIntent = if (summary.singleEntry != null) {
            val entry = summary.singleEntry
            Intent(context, PauseReceiver::class.java)
                .setIdentifier("${entry.id}/${entry.runGeneration}")
                .putExtra("entry", entry.id)
                .putExtra("generation", entry.runGeneration)
        } else {
            Intent(context, PauseReceiver::class.java)
                .setIdentifier(PAUSE_ALL_MARKER)
                .putExtra("entry", PAUSE_ALL_MARKER)
        }
        val pauseRequestCode = summary.singleEntry?.id?.hashCode() ?: 1009
        val pausePending = PendingIntent.getBroadcast(
            context,
            pauseRequestCode,
            pauseIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val pauseLabel = if (summary.singleEntry != null) "暂停" else "全部暂停"
        return NotificationCompat.Builder(context, "downloads")
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(summary.title)
            .setContentText(summary.text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setProgress(100, summary.progressPercent, summary.indeterminate)
            .setOngoing(summary.ongoing)
            .addAction(0, pauseLabel, pausePending)
            .build()
    }
}

class PauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("entry") ?: return
        val generation = intent.getLongExtra("generation", 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (id == DownloadActions.PAUSE_ALL_MARKER) {
                    val activeIds = BiliApplication.store.entries.value
                        .filter { QueueTaskStateFilter.Active.accepts(it.state) }
                        .mapTo(HashSet()) { it.id }
                    if (activeIds.isNotEmpty()) {
                        DownloadActions.applyBatch(context, QueueBatchAction.Pause, activeIds)
                    }
                } else {
                    DownloadActions.pause(context, id, generation = generation)
                }
            } catch (e: Exception) {
                android.util.Log.e("BiliDownload", "Cannot pause download", e)
            } finally {
                pending.finish()
            }
        }
    }
}

internal data class RunKey(val id: String, val generation: Long)

private suspend fun RunKey.execute(notify: (DownloadEntry) -> Unit) {
    try {
        val entry = BiliApplication.store.get(id) ?: return
        if (entry.runGeneration != generation || entry.state != "Queued") return
        notify(entry)
        BiliApplication.engine.run(id, generation, notify)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.e("BiliDownload", "Cannot run download", e)
        runCatching { BiliApplication.store.updateProgress(id, generation, "Failed", null, "下载服务异常，请重试。") }
        BiliApplication.engine.wakeDocuments(id)
    }
}

class DownloadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString("entry") ?: return false
        val key = RunKey(id, params.extras.getLong("generation"))
        val jobId = params.jobId
        if (Build.VERSION.SDK_INT >= 34) setNotification(params, jobId, DownloadActions.placeholder(this), JOB_END_NOTIFICATION_POLICY_REMOVE)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext.job
            try {
                key.execute { entry ->
                    if (Build.VERSION.SDK_INT >= 34 && jobs[jobId] === currentJob) {
                        setNotification(params, jobId, DownloadActions.notification(this@DownloadJobService, entry), JOB_END_NOTIFICATION_POLICY_REMOVE)
                    }
                }
            } finally {
                if (jobs.remove(jobId, currentJob)) jobFinished(params, false)
            }
        }
        jobs.put(jobId, job)?.cancel()
        job.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        jobs.remove(params.jobId)?.cancel()
        params.extras.getString("entry")?.let { BiliApplication.engine.systemStopped(it, params.extras.getLong("generation")) }
        return false
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

class DownloadForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<RunKey, Job>()
    private val activeEntries = ConcurrentHashMap<RunKey, DownloadEntry>()
    private val notifyLock = Any()
    private var lastNotifyElapsedMs = 0L
    private var lastStartId = 0
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val initialNotification = buildCurrentNotification() ?: DownloadActions.placeholder(this)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            initialNotification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        val id = intent?.getStringExtra("entry")
        if (id == null) {
            if (jobs.isEmpty()) stopForegroundAndSelf(startId)
            return START_NOT_STICKY
        }
        val key = RunKey(id, intent.getLongExtra("generation", 0))
        acquireWakeLock()
        BiliApplication.store.get(id)?.takeIf { it.runGeneration == key.generation }?.let {
            activeEntries[key] = it
            publishNotification(force = true)
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext.job
            try {
                key.execute { entry ->
                    if (jobs[key] === currentJob) {
                        val previous = activeEntries.put(key, entry)
                        val stateChanged = previous == null || previous.state != entry.state
                        publishNotification(force = stateChanged)
                    }
                }
            } finally {
                activeEntries.remove(key)
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (jobs.remove(key, currentJob)) {
                        if (jobs.isEmpty()) {
                            stopForegroundAndSelf(lastStartId)
                        } else {
                            publishNotification(force = true)
                        }
                    }
                }
            }
        }
        if (jobs.putIfAbsent(key, job) == null) {
            job.start()
        } else {
            job.cancel()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        val keys = jobs.keys.toList()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        activeEntries.clear()
        keys.forEach { BiliApplication.engine.systemStopped(it.id, it.generation) }
        stopForegroundAndSelf(startId)
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun cancelInternal(key: RunKey) {
        activeEntries.remove(key)
        jobs.remove(key)?.cancel()
        if (jobs.isEmpty()) {
            scope.launch(Dispatchers.Main.immediate) {
                if (jobs.isEmpty()) stopForegroundAndSelf(lastStartId)
            }
        } else {
            publishNotification(force = true)
        }
    }

    private fun stopForegroundAndSelf(startId: Int) {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelfResult(startId)
    }

    private fun buildCurrentNotification(): Notification? {
        val summary = summarizeDownloadNotification(activeEntries.values) ?: return null
        return DownloadActions.notificationFromSummary(this, summary)
    }

    private fun publishNotification(force: Boolean) {
        val notification = synchronized(notifyLock) {
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastNotifyElapsedMs < NOTIFY_INTERVAL_MS) return
            val built = buildCurrentNotification() ?: return
            lastNotifyElapsedMs = now
            built
        }
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        synchronized(notifyLock) {
            val lock = wakeLock ?: runCatching {
                getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BiliDownload:DownloadTransfer")
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()?.also { wakeLock = it }
            runCatching {
                lock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(notifyLock) {
            runCatching {
                wakeLock?.let { if (it.isHeld) it.release() }
            }
            wakeLock = null
        }
    }

    companion object {
        private const val NOTIFICATION_ID = 100
        private const val NOTIFY_INTERVAL_MS = 250L
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L

        @Volatile
        private var activeInstance: DownloadForegroundService? = null

        internal fun cancelTask(id: String, generation: Long) {
            activeInstance?.cancelInternal(RunKey(id, generation))
        }
    }
}

class ClipboardTileService : TileService() {
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated") // API 29–33 has no PendingIntent overload; the branch below is version gated.
    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java).setAction("io.github.bilidownload.PASTE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 12, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(intent)
    }
}
