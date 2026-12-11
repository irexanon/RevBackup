package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.engine.RootShell
import com.example.data.model.BackupRequest
import com.example.data.model.RootBackend
import com.example.data.repository.BackupRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class BootSweepReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (action) {
                    Intent.ACTION_BOOT_COMPLETED -> {
                        ScheduleWorker.enqueuePeriodicHeartbeat(context)
                        val repo = BackupRepository(context)
                        if (RootShell.probeRootBackend() != RootBackend.NONE) {
                            repo.rootBridge.callJsonVerb("boot-sweep")
                            repo.rootBridge.callJsonVerb("sysrestore-sweep")
                            repo.rootBridge.callJsonVerb("sysmount-gc")
                            repo.rootBridge.callJsonVerb("sysmount-migrate")
                            repo.rootBridge.callJsonVerb("log-prune")
                        }
                    }
                    Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED -> {
                        val pkg = intent.data?.schemeSpecificPart ?: return@launch
                        val repo = BackupRepository(context)
                        val cfg = repo.loadConfig()
                        if (cfg.autoBackupOnInstall && !cfg.excludedPackages.contains(pkg)) {
                            repo.probeEnvironment(reattachOps = false)
                            val (apps, _) = repo.loadApps(0)
                            apps.firstOrNull { it.packageName == pkg }?.let { app ->
                                repo.startAppBackup(app, BackupRequest(packageName = pkg, manual = false))
                            }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}
