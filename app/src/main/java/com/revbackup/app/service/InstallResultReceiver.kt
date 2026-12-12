package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class InstallSessionEvent(
    val packageName: String,
    val status: Int,
    val message: String,
    val isPendingUserAction: Boolean = false
)

object InstallResultBus {
    private val _events = MutableSharedFlow<InstallSessionEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<InstallSessionEvent> = _events.asSharedFlow()

    fun post(event: InstallSessionEvent) {
        _events.tryEmit(event)
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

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
                        isPendingUserAction = true
                    )
                )
            }

            PackageInstaller.STATUS_SUCCESS -> {
                InstallResultBus.post(
                    InstallSessionEvent(
                        packageName = pkg,
                        status = status,
                        message = "Installed $pkg successfully"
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
                        message = friendly
                    )
                )
            }
        }
    }
}
