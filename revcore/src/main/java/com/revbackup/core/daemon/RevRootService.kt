package com.revbackup.core.daemon

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService

/**
 * Persistent libsu RootService hosting RevDaemonImpl inside uid 0.
 */
class RevRootService : RootService() {
    override fun onBind(intent: Intent): IBinder = RevDaemonImpl("root")
}
