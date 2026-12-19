package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Non-exported receiver triggered by [ExactScheduleAlarmScheduler].
 * Matches Swift Backup v5.1.1 `AlarmReceiver`:
 * 1. Acquires a 60-second `PARTIAL_WAKE_LOCK` so CPU cannot sleep during handoff.
 * 2. Immediately re-arms the next exact alarm.
 * 3. Starts [BackupForegroundService] (`dataSync`) directly to execute due schedules,
 *    falling back to expedited [ScheduleWorker] only if starting FGS is restricted.
 */
class ScheduleAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SCHEDULE_ALARM) return
        val appCtx = context.applicationContext
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RevBackup::AlarmHandoffWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(ALARM_WAKELOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { ExactScheduleAlarmScheduler.syncNextExactAlarm(appCtx) }
                val startedFgs = runCatching {
                    val fgsIntent = Intent(appCtx, BackupForegroundService::class.java).apply {
                        action = BackupForegroundService.ACTION_RUN_SCHEDULE_TICK
                        putExtra(BackupForegroundService.EXTRA_TITLE, "Scheduled Backup")
                    }
                    ContextCompat.startForegroundService(appCtx, fgsIntent)
                }.isSuccess
                if (!startedFgs) {
                    ScheduleWorker.enqueueImmediateTick(appCtx)
                }
            } finally {
                // Keep the 60s wakelock alive until FGS onStartCommand acquires its own wakelock
                // if FGS started, or let the 60s timeout guard the expedited worker launch.
                pending.finish()
                if (wakeLock != null && false) {
                    // Intentionally rely on acquire(60_000L) auto-release matching Swift's wl.acquire(60_000L)
                }
            }
        }
    }

    companion object {
        const val ACTION_SCHEDULE_ALARM = "com.revbackup.app.action.SCHEDULE_ALARM"
        private const val ALARM_WAKELOCK_TIMEOUT_MS = 60_000L
    }
}
