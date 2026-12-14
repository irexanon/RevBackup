package com.revbackup.app

import android.app.Application
import android.os.Build
import android.util.Log
import com.topjohnwu.superuser.Shell
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application entry point ensuring:
 * 1. libsu Shell & RootService bind with [Shell.FLAG_MOUNT_MASTER] so Android 11+ / KernelSU
 *    mount-namespace isolation never hides /data/user/0/<pkg> or /data/media/0.
 * 2. An idempotent process-wide uncaught exception recorder writes the latest stack trace to
 *    `filesDir/last_crash.txt` so [MainActivity] can show a non-looping crash recovery screen.
 */
class RevBackupApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        installCrashRecorderIfNeeded()
    }

    private fun installCrashRecorderIfNeeded() {
        if (!crashHandlerInstalled.compareAndSet(false, true)) return
        val appCtx = applicationContext
        val crashFile = File(appCtx.filesDir, CRASH_FILE_NAME)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val version = runCatching {
                    appCtx.packageManager.getPackageInfo(appCtx.packageName, 0).versionName
                }.getOrNull() ?: "unknown"
                crashFile.writeText(
                    "RevBackup $version Android ${Build.VERSION.SDK_INT} " +
                        "${Build.MANUFACTURER} ${Build.MODEL}\n" +
                        "thread=${thread.name}\n" +
                        Log.getStackTraceString(throwable)
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        const val CRASH_FILE_NAME = "last_crash.txt"
        private val crashHandlerInstalled = AtomicBoolean(false)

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
