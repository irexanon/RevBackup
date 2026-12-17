package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.revbackup.core.installer.InstallResultBus
import com.revbackup.core.installer.InstallSessionEvent

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val sessionId = intent.getIntExtra(
            "rev_session_id",
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        ).let { id ->
            if (id >= 0) id else intent.action?.substringAfterLast('.')?.toIntOrNull() ?: -1
        }

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(confirmIntent) }
                }
                InstallResultBus.post(
                    InstallSessionEvent(
                        packageName = pkg,
                        status = status,
                        message = "Confirm installation on screen",
                        isPendingUserAction = true,
                        sessionId = sessionId
                    )
                )
            }
            PackageInstaller.STATUS_SUCCESS -> {
                InstallResultBus.post(
                    InstallSessionEvent(
                        packageName = pkg,
                        status = status,
                        message = "Installed $pkg successfully",
                        sessionId = sessionId
                    )
                )
            }
            else -> {
                val friendly = when (status) {
                    PackageInstaller.STATUS_FAILURE_ABORTED -> "Install cancelled"
                    PackageInstaller.STATUS_FAILURE_CONFLICT -> "Conflicting version or signature already installed"
                    PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "APK is incompatible with this device"
                    PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid APK archive"
                    PackageInstaller.STATUS_FAILURE_STORAGE -> "Not enough storage space"
                    else -> msg.ifBlank { "Install failed ($status)" }
                }
                InstallResultBus.post(
                    InstallSessionEvent(
                        packageName = pkg,
                        status = status,
                        message = friendly,
                        sessionId = sessionId
                    )
                )
            }
        }
    }
}
