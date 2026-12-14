package com.revbackup.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.revbackup.app.data.preferences.AppPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Handles the one-tap "Turn off reminder" action on incomplete scheduled-messages notifications.
 */
class IncompleteMessagesReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_SUPPRESS_REMINDER) return
        val pending = goAsync()
        val appCtx = context.applicationContext
        BackupForegroundService.cancelIncompleteMessagesReminder(appCtx)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                AppPreferencesRepository(appCtx).setSuppressIncompleteMessagesReminder(true)
            } finally {
                CoroutineScope(Dispatchers.Main).launch {
                    runCatching {
                        Toast.makeText(
                            appCtx,
                            "Incomplete messages reminders turned off",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_SUPPRESS_REMINDER = "com.revbackup.app.action.SUPPRESS_INCOMPLETE_MSG_REMINDER"
    }
}
