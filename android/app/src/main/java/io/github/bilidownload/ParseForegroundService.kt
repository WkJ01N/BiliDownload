package io.github.bilidownload

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class ParseForegroundService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            isRunning = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        isRunning = true
        val autoDownload = intent?.getBooleanExtra(EXTRA_AUTO_DOWNLOAD, false) == true
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(this, autoDownload),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 101
        private const val FINISHED_NOTIFICATION_ID = 102
        private const val ACTION_STOP = "io.github.bilidownload.action.STOP_PARSE_SERVICE"
        private const val EXTRA_AUTO_DOWNLOAD = "auto_download"

        @Volatile
        internal var isRunning: Boolean = false
            private set

        @Volatile
        private var cancelCallback: (() -> Unit)? = null

        internal fun startIfNeeded(context: Context, autoDownload: Boolean, onCancel: () -> Unit) {
            cancelCallback = onCancel
            runCatching {
                val intent = Intent(context, ParseForegroundService::class.java)
                    .putExtra(EXTRA_AUTO_DOWNLOAD, autoDownload)
                context.startForegroundService(intent)
            }
        }

        internal fun stop(context: Context) {
            cancelCallback = null
            if (!isRunning) return
            isRunning = false
            runCatching {
                context.stopService(Intent(context, ParseForegroundService::class.java))
            }
        }

        internal fun requestCancel() {
            cancelCallback?.invoke()
        }

        internal fun notifyFinishedInBackground(context: Context, title: String, text: String) {
            runCatching {
                val open = PendingIntent.getActivity(
                    context,
                    102,
                    Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val notification = NotificationCompat.Builder(context, "downloads")
                    .setSmallIcon(R.drawable.ic_link)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .build()
                context.getSystemService(NotificationManager::class.java)
                    .notify(FINISHED_NOTIFICATION_ID, notification)
            }
        }

        internal fun clearFinishedNotification(context: Context) {
            runCatching {
                context.getSystemService(NotificationManager::class.java)
                    .cancel(FINISHED_NOTIFICATION_ID)
            }
        }

        private fun buildNotification(context: Context, autoDownload: Boolean): Notification {
            val open = PendingIntent.getActivity(
                context,
                101,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val cancel = PendingIntent.getBroadcast(
                context,
                103,
                Intent(context, ParseCancelReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val detail = if (autoDownload) "解析完成后将自动开始下载" else "解析完成后会自动更新结果"
            return NotificationCompat.Builder(context, "downloads")
                .setSmallIcon(R.drawable.ic_link)
                .setContentTitle("正在后台解析链接")
                .setContentText(detail)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(0, 0, true)
                .addAction(0, "取消解析", cancel)
                .build()
        }
    }
}

class ParseCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        ParseForegroundService.requestCancel()
        ParseForegroundService.stop(context)
    }
}
