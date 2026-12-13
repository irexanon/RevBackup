package com.revbackup.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.revbackup.app.MainActivity
import com.revbackup.app.R
import com.revbackup.core.model.OperationProgress

class BackupForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "RevBackup Operation"
        val notification = buildNotification(
            context = this,
            title = title,
            subtitle = "Running in background…",
            percent = 0,
            indeterminate = true,
            ongoing = true
        )
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.isSuccess
        // If the OS refuses a foreground service (background-start limits, missing permission),
        // the operation still runs in-process; just don't crash the app.
        if (!started || intent?.action == ACTION_STOP) {
            // Stop is delivered as a start command (after startForeground above) so Android never
            // sees a startForegroundService() that was cancelled before it could call startForeground().
            if (started && intent?.action == ACTION_STOP) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                }
            }
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ enforces a time limit on dataSync foreground services:
        // stop cleanly and inform the user so remaining work can resume.
        runCatching {
            ensureChannel(this)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = buildNotification(
                context = this,
                title = "RevBackup paused",
                subtitle = "Background time limit reached. Open RevBackup to resume.",
                percent = 0,
                indeterminate = false,
                ongoing = false,
                channelId = DONE_CHANNEL_SILENT_ID,
                silent = true
            )
            nm.cancel(NOTIFICATION_ID)
            nm.notify(COMPLETION_NOTIFICATION_ID, notif)
        }
        stopSelf(startId)
    }

    companion object {
        const val CHANNEL_ID = "revbackup_ops_channel"
        const val DONE_CHANNEL_SOUND_ID = "revbackup_done_channel_sound"
        const val DONE_CHANNEL_SILENT_ID = "revbackup_done_channel_silent"
        const val NOTIFICATION_ID = 17101
        const val COMPLETION_NOTIFICATION_ID = 17102
        const val ACTION_STOP = "com.revbackup.app.action.STOP_BACKUP_SERVICE"
        const val ACTION_START = "com.revbackup.app.action.START_BACKUP_SERVICE"
        const val EXTRA_TITLE = "extra_title"

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        context.getString(R.string.notification_channel_backup_name),
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = context.getString(R.string.notification_channel_backup_desc)
                        setSound(null, null)
                    }
                    nm.createNotificationChannel(channel)
                }
                if (nm.getNotificationChannel(DONE_CHANNEL_SOUND_ID) == null) {
                    val doneSound = NotificationChannel(
                        DONE_CHANNEL_SOUND_ID,
                        "Completed Backups (With Sound)",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Alerts with sound when backups or restores finish"
                    }
                    nm.createNotificationChannel(doneSound)
                }
                if (nm.getNotificationChannel(DONE_CHANNEL_SILENT_ID) == null) {
                    val doneSilent = NotificationChannel(
                        DONE_CHANNEL_SILENT_ID,
                        "Completed Backups (Silent)",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Silent alerts when backups or restores finish"
                        setSound(null, null)
                    }
                    nm.createNotificationChannel(doneSilent)
                }
            }
        }

        @Volatile
        private var lastNotificationSignature: String? = null

        fun cancelOngoingNotification(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIFICATION_ID)
                lastNotificationSignature = null
            }
        }

        fun updateNotification(context: Context, progress: OperationProgress, playSound: Boolean = true) {
            runCatching {
                ensureChannel(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val subtitle = buildString {
                    if (progress.done && progress.summaryDetail.isNotBlank()) {
                        append(progress.summaryDetail)
                    } else if (progress.done && !progress.ok && progress.errorMessage.isNotBlank()) {
                        append(progress.errorMessage)
                    } else if (progress.done) {
                        append(if (progress.ok) "Completed" else "Stopped")
                    } else {
                        append(progress.phase.replaceFirstChar { it.uppercase() })
                        if (progress.of > 0) append(" (${progress.n}/${progress.of})")
                        if (progress.percent in 1..99) append(" · ${progress.percent}%")
                        if (progress.eta.isNotBlank()) append(" · ETA ${progress.eta}")
                    }
                }
                val id = if (progress.done) COMPLETION_NOTIFICATION_ID else NOTIFICATION_ID
                val sig = "$id|${progress.opid}|${progress.title}|$subtitle|${progress.percent}|${progress.done}"
                if (sig == lastNotificationSignature) return
                lastNotificationSignature = sig

                if (progress.done) {
                    nm.cancel(NOTIFICATION_ID)
                }
                val channelId = when {
                    !progress.done -> CHANNEL_ID
                    playSound -> DONE_CHANNEL_SOUND_ID
                    else -> DONE_CHANNEL_SILENT_ID
                }
                val notif = buildNotification(
                    context = context,
                    title = progress.title,
                    subtitle = subtitle,
                    percent = progress.percent,
                    indeterminate = !progress.done && progress.percent <= 0,
                    ongoing = !progress.done,
                    channelId = channelId,
                    silent = !progress.done || !playSound
                )
                nm.notify(id, notif)
            }
        }

        private fun buildNotification(
            context: Context,
            title: String,
            subtitle: String,
            percent: Int,
            indeterminate: Boolean,
            ongoing: Boolean,
            channelId: String = CHANNEL_ID,
            silent: Boolean = ongoing
        ) = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setSilent(silent)
            .setAutoCancel(!ongoing)
            .apply {
                if (ongoing) setProgress(100, percent.coerceIn(0, 100), indeterminate)
            }
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }
}
