package com.revbackup.app.service

import android.app.Activity
import android.app.Service
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.provider.Telephony

/**
 * Helper for checking and requesting the temporary Default SMS App role required on
 * Android 4.4+ to write restored SMS rows directly into Telephony.Sms without root.
 */
object DefaultSmsRoleHelper {

    fun isDefaultSmsApp(context: Context): Boolean {
        val byPackage = runCatching {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        }.getOrDefault(false)
        if (byPackage) return true
        // Android 10+: the SMS role is the source of truth; some OEM builds report a stale
        // default package while the role is already held by this app.
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val rm = context.getSystemService(RoleManager::class.java)
                rm != null && rm.isRoleAvailable(RoleManager.ROLE_SMS) && rm.isRoleHeld(RoleManager.ROLE_SMS)
            }.getOrDefault(false)
        } else false
    }

    fun createRequestRoleIntent(context: Context): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val roleManager = context.getSystemService(RoleManager::class.java) ?: return null
            if (!roleManager.isRoleAvailable(RoleManager.ROLE_SMS)) return null
            roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)
        } else {
            Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, context.packageName)
            }
        }
    }
}

/**
 * Minimal components required by Android for an app to qualify for RoleManager.ROLE_SMS
 * during non-root SMS restore. RevBackup only requests the role temporarily and asks
 * the user to restore their normal messaging app immediately afterwards.
 */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Stub receiver required for ROLE_SMS eligibility.
    }
}

class WapPushDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // Stub receiver required for ROLE_SMS eligibility.
    }
}

class RespondViaMessageService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
}

class ComposeSmsActivity : Activity() {
    override fun onStart() {
        super.onStart()
        finish()
    }
}
