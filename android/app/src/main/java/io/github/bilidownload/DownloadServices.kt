package io.github.bilidownload

import android.app.*
import android.app.job.*
import android.content.*
import android.os.Build
import android.os.PersistableBundle
import android.service.quicksettings.TileService
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

object DownloadActions {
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

    private fun start(context: Context, admissions: List<Admission>) = scheduleAdmissions(
        admissions, { startScheduledJob(context, it) }
    ) { rejected ->
        try { BiliApplication.store.restoreUnscheduled(rejected) }
        finally { rejected.forEach { BiliApplication.engine.wakeDocuments(it.queued.id) } }
    }

    private fun startScheduledJob(context: Context, entry: DownloadEntry) {
        if (entry.waitsForAttachments(BiliApplication.store.entries.value)) return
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
            if (scheduler.schedule(info) != JobScheduler.RESULT_SUCCESS) throw BiliException("系统未接受下载任务，请保持应用可见后重试。")
        } else {
            val intent = Intent(context, DownloadForegroundService::class.java)
                .putExtra("entry", entry.id).putExtra("generation", entry.runGeneration)
            if (context.startForegroundService(intent) == null) throw BiliException("无法启动下载服务，请重试。")
        }
    }

    private fun cancelPending(context: Context, entries: List<DownloadEntry>) {
        if (Build.VERSION.SDK_INT < 34 || entries.isEmpty()) return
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

    internal suspend fun remove(context: Context, entry: DownloadEntry, approvedUri: String?): Removal {
        if (approvedUri != null && (entry.state != "Completed" || entry.uri != approvedUri)) return Removal.Changed
        if (entry.state != "Completed") pause(context, entry.id, true, entry.runGeneration)
        if (!BiliApplication.store.delete(entry)) return Removal.Changed
        if (approvedUri == null) return Removal.Removed
        if (BiliApplication.store.entries.value.any { it.uri == approvedUri }) return Removal.FileRetained
        val uri = approvedUri.toUri()
        val deletedViaResolver = runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
        val deleted = deletedViaResolver || runCatching {
            androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)?.delete() == true
        }.getOrDefault(false)
        return if (deleted) Removal.Removed else Removal.FileRetained
    }
    internal fun placeholder(context: Context): Notification =
        NotificationCompat.Builder(context, "downloads").setSmallIcon(R.drawable.ic_download)
            .setContentTitle("正在准备下载").setOngoing(true).setOnlyAlertOnce(true).build()

    fun notification(context: Context, entry: DownloadEntry): Notification {
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pause = PendingIntent.getBroadcast(context, entry.id.hashCode(), Intent(context, PauseReceiver::class.java)
            .setIdentifier("${entry.id}/${entry.runGeneration}")
            .putExtra("entry", entry.id).putExtra("generation", entry.runGeneration),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(context, "downloads").setSmallIcon(io.github.bilidownload.R.drawable.ic_download)
            .setContentTitle(entry.item.title).setContentText(entry.message).setContentIntent(open).setOnlyAlertOnce(true)
            .setProgress(100, entry.progress.progressPercent(), false).setOngoing(QueueTaskStateFilter.Active.accepts(entry.state))
            .addAction(0, "暂停", pause).build()
    }
}
class PauseReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("entry") ?: return
        val generation = intent.getLongExtra("generation", 0)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { DownloadActions.pause(context, id, generation = generation) }
            catch (e: Exception) { android.util.Log.e("BiliDownload", "Cannot pause download", e) }
            finally { pending.finish() }
        }
    }
}

private data class RunKey(val id: String, val generation: Long)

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
    private var lastStartId = 0
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(100, DownloadActions.placeholder(this))
        lastStartId = startId
        val id = intent?.getStringExtra("entry")
        if (id == null) {
            if (jobs.isEmpty()) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        val key = RunKey(id, intent.getLongExtra("generation", 0))
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext.job
            try {
                key.execute { entry ->
                    if (jobs[key] === currentJob) getSystemService(NotificationManager::class.java)
                        .notify(100, DownloadActions.notification(this@DownloadForegroundService, entry))
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    if (jobs.remove(key, currentJob) && jobs.isEmpty()) stopSelfResult(lastStartId)
                }
            }
        }
        if (jobs.putIfAbsent(key, job) == null) job.start() else job.cancel()
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
class ClipboardTileService : TileService() {
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated") // API 29–33 has no PendingIntent overload; the branch below is version gated.
    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java).setAction("io.github.bilidownload.PASTE").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if(Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 12, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        else @Suppress("DEPRECATION") startActivityAndCollapse(intent)
    }
}
