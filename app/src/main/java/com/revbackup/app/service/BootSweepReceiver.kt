package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.revbackup.core.api.RevEngineFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Runs cleanup sweep and ensures periodic scheduling heartbeat on device boot.
 */
class BootSweepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ScheduleWorker.enqueuePeriodicHeartbeat(context)
                val engine = RevEngineFactory.create(AppEngineEnvironmentFactory.create(context))
                engine.system.bootSweep()
            } finally {
                pending.finish()
            }
        }
    }
}
