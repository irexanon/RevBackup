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

    private const val PREFS_NAME = "revbackup_sms_role_prefs"
    const val KEY_DEF_SMS_PACKAGE = "def_sms_package"
    const val KEY_SMS_ROLE_RETURN_EXPECTED = "sms_role_return_expected"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun currentDefaultSmsPackage(context: Context): String? = runCatching {
        Telephony.Sms.getDefaultSmsPackage(context)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun recordPreviousDefaultSmsPackage(context: Context): String? {
        val current = currentDefaultSmsPackage(context)
        if (!current.isNullOrBlank() && current != context.packageName) {
            prefs(context).edit()
                .putString(KEY_DEF_SMS_PACKAGE, current)
                .putBoolean(KEY_SMS_ROLE_RETURN_EXPECTED, true)
                .apply()
            return current
        }
        return getSavedPreviousDefaultSmsPackage(context)
    }

    fun getSavedPreviousDefaultSmsPackage(context: Context): String? =
        prefs(context).getString(KEY_DEF_SMS_PACKAGE, null)
            ?.takeIf { it.isNotBlank() && it != context.packageName }

    fun markRoleReturnExpected(context: Context, expected: Boolean) {
        prefs(context).edit().putBoolean(KEY_SMS_ROLE_RETURN_EXPECTED, expected).apply()
    }

    fun isRoleReturnExpected(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SMS_ROLE_RETURN_EXPECTED, false)

    fun clearRoleReturnState(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SMS_ROLE_RETURN_EXPECTED, false)
            .apply()
    }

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
        recordPreviousDefaultSmsPackage(context)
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

    fun createRestorePreviousRoleIntent(context: Context, previousPackage: String? = null): Intent {
        val targetPkg = (previousPackage ?: getSavedPreviousDefaultSmsPackage(context))
            ?.takeIf { it.isNotBlank() && it != context.packageName }
        if (targetPkg != null) {
            val changeIntent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT).apply {
                putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, targetPkg)
            }
            if (changeIntent.resolveActivity(context.packageManager) != null) {
                return changeIntent
            }
        }
        val manageDefaults = Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        if (manageDefaults.resolveActivity(context.packageManager) != null) {
            return manageDefaults
        }
        return Intent(android.provider.Settings.ACTION_SETTINGS)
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
