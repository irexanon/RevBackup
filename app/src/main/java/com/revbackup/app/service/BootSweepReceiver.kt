package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.revbackup.core.api.RevEngineFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Boot-surviving scheduler & cleanup receiver protected by RECEIVE_BOOT_COMPLETED.
 * Re-enqueues WorkManager periodic heartbeat, restores exact wake alarms (where permitted),
 * and runs orphaned temp-file cleanup.
 */
class BootSweepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { FgsTimeoutOverrideManager.revertIfActive(context) }
                ScheduleWorker.enqueuePeriodicHeartbeat(context)
                runCatching { ExactScheduleAlarmScheduler.syncNextExactAlarm(context) }
                val engine = RevEngineFactory.create(AppEngineEnvironmentFactory.create(context))
                engine.system.bootSweep()
            } finally {
                pending.finish()
            }
        }
    }
}
