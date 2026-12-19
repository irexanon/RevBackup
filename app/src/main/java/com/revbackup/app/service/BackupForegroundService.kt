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
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.core.app.NotificationCompat
import com.revbackup.app.MainActivity
import com.revbackup.app.R
import com.revbackup.core.engine.DataSyncFgsRuntimeLedger
import com.revbackup.core.model.OperationProgress
import java.io.File

class BackupForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeFgsSessionId: String? = null
    private val fgsLedger by lazy { DataSyncFgsRuntimeLedger(File(applicationContext.filesDir, "revbackup")) }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RevBackup::OperationWakeLock").apply {
                setReferenceCounted(false)
                acquire(60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        }
    }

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
        if (!started || intent?.action == ACTION_STOP) {
            if (started && intent?.action == ACTION_STOP) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
                    else @Suppress("DEPRECATION") stopForeground(true)
                }
            }
            releaseWakeLock()
            val sid = activeFgsSessionId
            activeFgsSessionId = null
            val appCtx = applicationContext
            cleanupScope.launch {
                runCatching { fgsLedger.endSession(sid, outcome = "completed") }
                FgsTimeoutOverrideManager.revertIfActive(appCtx)
            }
            stopSelf(startId)
        } else {
            acquireWakeLock()
            if (activeFgsSessionId == null) {
                activeFgsSessionId = runCatching { fgsLedger.startSession() }.getOrNull()
            }
            val isAlarmScheduleTick = intent?.action == ACTION_RUN_SCHEDULE_TICK
            serviceScope.launch {
                val quota = runCatching { fgsLedger.computeQuotaStatus() }.getOrNull()
                if (quota != null && quota.nearLimit) {
                    val mins = (quota.remainingMs / 60_000L).coerceAtLeast(0L)
                    postNoticeNotification(
                        applicationContext,
                        "Background quota almost reached",
                        "Android allows 6h/24h for dataSync services (${mins}m remaining). Large batches may pause soon."
                    )
                }
                FgsTimeoutOverrideManager.applyIfNeeded(applicationContext)
                if (isAlarmScheduleTick) {
                    try {
                        ScheduleWorker.runDeviceScheduleTick(applicationContext, trigger = "alarm")
                    } finally {
                        val hasRunningOps = runCatching {
                            AppEngineEnvironmentFactory.peekSharedEngine()
                                ?.observeProgress()?.value?.any { !it.done } == true
                        }.getOrDefault(false)
                        if (!hasRunningOps) {
                            cancelOngoingNotification(applicationContext)
                            stopSelf()
                        }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        releaseWakeLock()
        val sid = activeFgsSessionId
        activeFgsSessionId = null
        val appCtx = applicationContext
        cleanupScope.launch {
            runCatching { AppEngineEnvironmentFactory.peekSharedEngine()?.cancel(null) }
            runCatching { fgsLedger.endSession(sid, outcome = "timeout") }
            FgsTimeoutOverrideManager.revertIfActive(appCtx)
        }
        runCatching {
            ensureChannel(this)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notif = buildNotification(
                context = this,
                title = "RevBackup paused",
                subtitle = "Android 6-hour background time limit reached. Open RevBackup to resume.",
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

    override fun onDestroy() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        }
        releaseWakeLock()
        val sid = activeFgsSessionId
        activeFgsSessionId = null
        val appCtx = applicationContext
        serviceScope.cancel()
        cleanupScope.launch {
            runCatching { if (sid != null) fgsLedger.endSession(sid, outcome = "stopped") }
            FgsTimeoutOverrideManager.revertIfActive(appCtx)
        }
        super.onDestroy()
    }

    companion object {
        private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val CHANNEL_ID = "revbackup_ops_channel"
        const val DONE_CHANNEL_SOUND_ID = "revbackup_done_channel_sound"
        const val DONE_CHANNEL_SILENT_ID = "revbackup_done_channel_silent"
        const val ACTION_NEEDED_CHANNEL_ID = "revbackup_action_needed_channel"
        const val NOTIFICATION_ID = 17101
        const val COMPLETION_NOTIFICATION_ID = 17102
        const val NOTICE_NOTIFICATION_ID = 17103
        const val ACTION_NEEDED_NOTIFICATION_ID = 17104
        const val INCOMPLETE_MSG_NOTIFICATION_ID = 17105
        const val ACTION_STOP = "com.revbackup.app.action.STOP_BACKUP_SERVICE"
        const val ACTION_START = "com.revbackup.app.action.START_BACKUP_SERVICE"
        const val ACTION_RUN_SCHEDULE_TICK = "com.revbackup.app.action.RUN_SCHEDULE_TICK"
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
                if (nm.getNotificationChannel(ACTION_NEEDED_CHANNEL_ID) == null) {
                    val actionNeeded = NotificationChannel(
                        ACTION_NEEDED_CHANNEL_ID,
                        "Action Needed",
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Prompts requiring your attention (e.g., default SMS role handoff)"
                    }
                    nm.createNotificationChannel(actionNeeded)
                }
            }
        }

        @Volatile
        private var lastNotificationSignature: String? = null

        @Volatile
        private var lastOngoingNotifMs: Long = 0L

        fun postNoticeNotification(context: Context, title: String, detail: String) {
            runCatching {
                ensureChannel(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notif = buildNotification(
                    context = context,
                    title = title,
                    subtitle = detail,
                    percent = 0,
                    indeterminate = false,
                    ongoing = false,
                    channelId = DONE_CHANNEL_SILENT_ID,
                    silent = true
                )
                nm.notify(NOTICE_NOTIFICATION_ID, notif)
            }
        }

        fun postActionNeededNotification(context: Context, title: String, detail: String) {
            runCatching {
                ensureChannel(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val notif = NotificationCompat.Builder(context, ACTION_NEEDED_CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(detail)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(
                        PendingIntent.getActivity(
                            context,
                            104,
                            Intent(context, MainActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                            },
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                    .build()
                nm.notify(ACTION_NEEDED_NOTIFICATION_ID, notif)
            }
        }

        fun cancelActionNeededNotification(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(ACTION_NEEDED_NOTIFICATION_ID)
            }
        }

        fun postSmsRoleHandBackNotification(context: Context, previousSmsPackage: String?) {
            runCatching {
                if (!DefaultSmsRoleHelper.isDefaultSmsApp(context)) {
                    DefaultSmsRoleHelper.clearRoleReturnState(context)
                    cancelActionNeededNotification(context)
                    return
                }
                ensureChannel(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val handBackIntent = DefaultSmsRoleHelper.createRestorePreviousRoleIntent(context, previousSmsPackage).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val label = previousSmsPackage?.takeIf { it.isNotBlank() }?.let { pkg ->
                    runCatching {
                        val ai = context.packageManager.getApplicationInfo(pkg, 0)
                        context.packageManager.getApplicationLabel(ai).toString()
                    }.getOrNull() ?: pkg
                } ?: "your messaging app"
                val detail = "SMS operation finished. Tap to switch Default SMS back to $label."
                val pi = PendingIntent.getActivity(
                    context,
                    107,
                    handBackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(context, ACTION_NEEDED_CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle("Restore Default SMS App")
                    .setContentText(detail)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .addAction(0, "Restore $label", pi)
                    .build()
                nm.notify(ACTION_NEEDED_NOTIFICATION_ID, notif)
            }
        }

        fun postIncompleteMessagesReminderNotification(context: Context, title: String, detail: String) {
            runCatching {
                ensureChannel(context)
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val suppressIntent = Intent(context, IncompleteMessagesReminderReceiver::class.java).apply {
                    action = IncompleteMessagesReminderReceiver.ACTION_SUPPRESS_REMINDER
                }
                val suppressPi = PendingIntent.getBroadcast(
                    context,
                    105,
                    suppressIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val notif = NotificationCompat.Builder(context, DONE_CHANNEL_SILENT_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(detail)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(detail))
                    .setAutoCancel(true)
                    .setSilent(true)
                    .addAction(0, "Turn off reminder", suppressPi)
                    .setContentIntent(
                        PendingIntent.getActivity(
                            context,
                            106,
                            Intent(context, MainActivity::class.java),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                        )
                    )
                    .build()
                nm.notify(INCOMPLETE_MSG_NOTIFICATION_ID, notif)
            }
        }

        fun cancelIncompleteMessagesReminder(context: Context) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(INCOMPLETE_MSG_NOTIFICATION_ID)
            }
        }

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
                        append(
                            when (progress.runStatus) {
                                com.revbackup.core.model.OperationRunStatus.COMPLETED_WITH_ISSUES -> "Completed with issues"
                                com.revbackup.core.model.OperationRunStatus.CANCELLED -> "Cancelled"
                                else -> if (progress.ok) "Completed" else "Stopped"
                            }
                        )
                    } else {
                        append(progress.phase.replaceFirstChar { it.uppercase() })
                        if (progress.of > 0) append(" (${progress.n}/${progress.of})")
                        if (progress.percent in 1..99) append(" · ${progress.percent}%")
                        if (progress.eta.isNotBlank()) append(" · ETA ${progress.eta}")
                    }
                }
                val id = if (progress.done) COMPLETION_NOTIFICATION_ID else NOTIFICATION_ID
                val now = android.os.SystemClock.elapsedRealtime()
                if (!progress.done && (now - lastOngoingNotifMs) < 1000L) return
                val sig = "$id|${progress.opid}|${progress.title}|$subtitle|${progress.percent}|${progress.done}"
                if (sig == lastNotificationSignature) return
                lastNotificationSignature = sig
                if (!progress.done) lastOngoingNotifMs = now else lastOngoingNotifMs = 0L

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

