package com.revbackup.app.service

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * System-broadcast scheduler & cleanup receiver handling boot, app update, clock/timezone shifts,
 * and Android 12+ exact-alarm permission changes.
 */
class BootSweepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in ALLOWED_SYSTEM_ACTIONS) return
        val pending = goAsync()
        val appCtx = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val isBootOrUpgrade = action == Intent.ACTION_BOOT_COMPLETED ||
                    action == Intent.ACTION_MY_PACKAGE_REPLACED
                if (isBootOrUpgrade) {
                    runCatching { FgsTimeoutOverrideManager.revertIfActive(appCtx) }
                }
                ScheduleWorker.enqueuePeriodicHeartbeat(appCtx)
                runCatching { ExactScheduleAlarmScheduler.syncNextExactAlarm(appCtx) }
                if (isBootOrUpgrade) {
                    val engine = AppEngineEnvironmentFactory.getSharedEngine(appCtx)
                    engine.system.bootSweep()
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val ALLOWED_SYSTEM_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
    }
}
