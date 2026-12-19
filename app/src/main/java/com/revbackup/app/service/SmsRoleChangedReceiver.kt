package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.widget.Toast

/**
 * Listens for Android's default SMS app role change (`DEFAULT_SMS_PACKAGE_CHANGED`).
 * When RevBackup becomes the temporary default SMS handler during non-root SMS restore,
 * posts a clear notification prompting the user to return to RevBackup. When the user
 * switches back to their normal messaging app, clears the alert and confirms.
 */
class SmsRoleChangedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_DEFAULT_SMS_PACKAGE_CHANGED) return
        val isNowDefault = runCatching {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName ||
                DefaultSmsRoleHelper.isDefaultSmsApp(context)
        }.getOrDefault(false)

        if (isNowDefault) {
            DefaultSmsRoleHelper.markRoleReturnExpected(context, true)
            BackupForegroundService.postActionNeededNotification(
                context = context,
                title = "Return to RevBackup to finish SMS operation",
                detail = "RevBackup is temporarily your default SMS app. Tap here to continue, then restore your normal SMS app."
            )
        } else {
            val wasReturnExpected = DefaultSmsRoleHelper.isRoleReturnExpected(context)
            DefaultSmsRoleHelper.clearRoleReturnState(context)
            BackupForegroundService.cancelActionNeededNotification(context)
            if (wasReturnExpected) {
                runCatching {
                    Toast.makeText(
                        context.applicationContext,
                        "Default SMS app restored",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    companion object {
        const val ACTION_DEFAULT_SMS_PACKAGE_CHANGED = "android.provider.action.DEFAULT_SMS_PACKAGE_CHANGED"
    }
}
