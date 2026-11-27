package com.lrcstudio.app.domain.autosync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.lrcstudio.app.MainActivity

/**
 * Keeps the process in a foreground state while auto-sync runs, so minimising
 * the app (or locking the screen) does not let Android kill the alignment. The
 * ongoing notification is also the "sync is running in the background" notice;
 * a separate notification reports the result.
 */
class AutoSyncService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    private val manager get() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                ensureChannels(manager)
                startForeground(PROGRESS_ID, progress(intent.getStringExtra(EXTRA_TEXT), null))
            }

            ACTION_UPDATE -> updateNotification(
                intent.getStringExtra(EXTRA_TEXT),
                if (intent.hasExtra(EXTRA_PERCENT)) intent.getIntExtra(EXTRA_PERCENT, 0) else null
            )

            ACTION_FINISH -> finishNow(
                intent.getStringExtra(EXTRA_TITLE) ?: "Auto-sync finished",
                intent.getStringExtra(EXTRA_TEXT).orEmpty()
            )

            ACTION_CANCEL -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                manager.cancel(PROGRESS_ID)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Progress ticks arrive from a background thread, not through an Intent. */
    private fun updateNotification(text: String?, percent: Int?) {
        if (text == null) return
        manager.notify(PROGRESS_ID, progress(text, percent))
    }

    private fun finishNow(title: String, text: String) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        manager.notify(RESULT_ID, result(title, text))
        stopSelf()
    }

    private fun progress(text: String?, percent: Int?): Notification {
        val line = text ?: "Working…"
        val builder = NotificationCompat.Builder(this, PROGRESS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Auto-sync")
            .setContentText(line)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText("$line\n\nKeeps running in the background — you can leave the app.")
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp())
        if (percent == null) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(100, percent.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    private fun result(title: String, text: String): Notification =
        NotificationCompat.Builder(this, RESULT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()

    private fun openApp(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        @Volatile
        private var instance: AutoSyncService? = null

        private const val PROGRESS_ID = 4101
        private const val RESULT_ID = 4102
        private const val PROGRESS_CHANNEL = "auto_sync_progress"
        private const val RESULT_CHANNEL = "auto_sync_result"

        private const val ACTION_START = "com.lrcstudio.app.AUTO_SYNC_START"
        private const val ACTION_UPDATE = "com.lrcstudio.app.AUTO_SYNC_UPDATE"
        private const val ACTION_FINISH = "com.lrcstudio.app.AUTO_SYNC_FINISH"
        private const val ACTION_CANCEL = "com.lrcstudio.app.AUTO_SYNC_CANCEL"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PERCENT = "percent"

        fun start(context: Context, text: String) {
            send(context, Intent(context, AutoSyncService::class.java).setAction(ACTION_START).putExtra(EXTRA_TEXT, text))
        }

        /**
         * Called straight on the running service: a background app is not allowed
         * to `startService` on Android 8+, which is exactly the case when the run
         * finishes while the user is elsewhere.
         */
        fun update(context: Context, text: String, fraction: Float?) {
            val running = instance
            if (running != null) {
                running.updateNotification(text, fraction?.let { (it * 100).toInt() })
                return
            }
            val intent = Intent(context, AutoSyncService::class.java)
                .setAction(ACTION_UPDATE)
                .putExtra(EXTRA_TEXT, text)
            if (fraction != null) intent.putExtra(EXTRA_PERCENT, (fraction * 100).toInt())
            runCatching { context.startService(intent) }
        }

        fun finish(context: Context, title: String, text: String) {
            val running = instance
            if (running != null) {
                running.finishNow(title, text)
                return
            }
            send(
                context,
                Intent(context, AutoSyncService::class.java)
                    .setAction(ACTION_FINISH)
                    .putExtra(EXTRA_TITLE, title)
                    .putExtra(EXTRA_TEXT, text)
            )
        }

        fun cancel(context: Context) {
            val running = instance
            if (running != null) {
                running.stopForeground(STOP_FOREGROUND_REMOVE)
                running.manager.cancel(PROGRESS_ID)
                running.stopSelf()
                return
            }
            send(context, Intent(context, AutoSyncService::class.java).setAction(ACTION_CANCEL))
        }

        fun ensureChannels(manager: NotificationManager) {
            manager.createNotificationChannel(
                NotificationChannel(PROGRESS_CHANNEL, "Auto-sync progress", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while a song is being synchronised"
                    setShowBadge(false)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(RESULT_CHANNEL, "Auto-sync results", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "Tells you when a synchronisation has finished"
                }
            )
        }

        private fun send(context: Context, intent: Intent) {
            if (intent.action == ACTION_START) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
