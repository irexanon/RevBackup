package com.revbackup.app

import android.app.Application
import com.topjohnwu.superuser.Shell

/**
 * Application entry point ensuring libsu Shell & RootService bind with
 * [Shell.FLAG_MOUNT_MASTER] so Android 11+ / KernelSU mount-namespace isolation
 * never hides /data/user/0/<pkg> or /data/media/0 from the root daemon.
 */
class RevBackupApplication : Application() {
    companion object {
        init {
            runCatching {
                Shell.enableVerboseLogging = false
                Shell.setDefaultBuilder(
                    Shell.Builder.create()
                        .setFlags(Shell.FLAG_MOUNT_MASTER)
                        .setTimeout(15)
                )
            }
        }
    }
}
