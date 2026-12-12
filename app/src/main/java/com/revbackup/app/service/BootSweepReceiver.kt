package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.revbackup.app.data.repository.BackupRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles only ACTION_BOOT_COMPLETED.
 * Note: Android 8+ blocks implicit PACKAGE_ADDED broadcasts to manifest receivers,
 * so auto-backup-on-install runs via installed-package diffing in [ScheduleWorker].
 */
class BootSweepReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ScheduleWorker.enqueuePeriodicHeartbeat(context)
                val repo = BackupRepository(context)
                repo.systemManager.bootSweep()
            } finally {
                pending.finish()
            }
        }
    }
}
