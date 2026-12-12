package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.engine.RootShell
import com.example.data.model.RootBackend
import com.example.data.repository.BackupRepository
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
                if (RootShell.probeRootBackend() != RootBackend.NONE) {
                    repo.rootBridge.callJsonVerb("boot-sweep")
                    repo.rootBridge.callJsonVerb("sysrestore-sweep")
                    repo.rootBridge.callJsonVerb("sysmount-gc")
                    repo.rootBridge.callJsonVerb("sysmount-migrate")
                    repo.rootBridge.callJsonVerb("log-prune")
                }
            } finally {
                pending.finish()
            }
        }
    }
}

