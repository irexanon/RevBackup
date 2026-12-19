package com.revbackup.app.service

import android.content.Context
import android.os.Build
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.core.privilege.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Temporarily extends `activity_manager/data_sync_fgs_timeout_duration` to 24h (86400000 ms)
 * on Android 15+ (API 35+) when Root or Shizuku is active during long foreground backup/restore
 * operations, and guarantees clean reversion on finish, service timeout, app startup, or boot.
 */
object FgsTimeoutOverrideManager {
    private const val PREFS_NAME = "rev_fgs_override"
    private const val KEY_ACTIVE = "data_sync_fgs_timeout_override_active"
    private const val KEY_ORIG_EXISTS = "data_sync_fgs_timeout_override_original_exists"
    private const val KEY_ORIG_VALUE = "data_sync_fgs_timeout_override_original_value"
    private const val KEY_APPLIED_AT = "data_sync_fgs_timeout_override_applied_at"

    private const val NS_ACTIVITY_MANAGER = "activity_manager"
    private const val KEY_FGS_TIMEOUT = "data_sync_fgs_timeout_duration"
    private const val EXTENDED_TIMEOUT_MS = "86400000"

    private val mutex = Mutex()

    fun isOverrideActive(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ACTIVE, false)

    private fun isExtendTimeoutEnabled(context: Context): Boolean = runCatching {
        val cfgFile = java.io.File(java.io.File(context.filesDir, "revbackup"), "config.json")
        if (!cfgFile.exists()) return@runCatching false
        val o = org.json.JSONObject(cfgFile.readText())
        o.optBoolean(
            "extend_datasync_timeout",
            o.optBoolean(
                "extend_schedule_data_sync_timeout",
                o.optBoolean("extend_data_sync_fgs_timeout_for_schedules", false)
            )
        )
    }.getOrDefault(false)

    private fun isValidNumericTimeout(raw: String): Boolean =
        raw.isNotEmpty() && raw.length <= 12 && raw.all { it.isDigit() }

    suspend fun applyIfNeeded(context: Context): Boolean = mutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return@withLock false
        val appCtx = context.applicationContext
        if (!isExtendTimeoutEnabled(appCtx)) return@withLock false
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_ACTIVE, false)) return@withLock true

        val backend = PrivilegeManager.resolveDaemonBackend(appCtx) ?: return@withLock false
        return@withLock withContext(Dispatchers.IO) {
            val existingRes = RevDaemonClient.getDeviceConfig(appCtx, backend, NS_ACTIVITY_MANAGER, KEY_FGS_TIMEOUT)
            val rawVal = existingRes.optString("value", "").trim()
            val origExists = isValidNumericTimeout(rawVal) && rawVal != EXTENDED_TIMEOUT_MS

            prefs.edit()
                .putBoolean(KEY_ACTIVE, true)
                .putBoolean(KEY_ORIG_EXISTS, origExists)
                .putString(KEY_ORIG_VALUE, if (origExists) rawVal else "")
                .putLong(KEY_APPLIED_AT, System.currentTimeMillis())
                .commit()

            val applied = RevDaemonClient.putDeviceConfig(
                appCtx, backend, NS_ACTIVITY_MANAGER, KEY_FGS_TIMEOUT, EXTENDED_TIMEOUT_MS
            )
            if (!applied) {
                prefs.edit().putBoolean(KEY_ACTIVE, false).commit()
            }
            applied
        }
    }

    suspend fun revertIfActive(context: Context): Boolean = mutex.withLock {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_ACTIVE, false)) return@withLock true

        val origExists = prefs.getBoolean(KEY_ORIG_EXISTS, false)
        val origValue = prefs.getString(KEY_ORIG_VALUE, "").orEmpty().trim()
        val hasValidOrig = origExists && isValidNumericTimeout(origValue)

        return@withLock withContext(Dispatchers.IO) {
            val backend = PrivilegeManager.resolveDaemonBackend(appCtx)
            val ok = when {
                backend != null && hasValidOrig ->
                    RevDaemonClient.putDeviceConfig(appCtx, backend, NS_ACTIVITY_MANAGER, KEY_FGS_TIMEOUT, origValue)
                backend != null ->
                    RevDaemonClient.deleteDeviceConfig(appCtx, backend, NS_ACTIVITY_MANAGER, KEY_FGS_TIMEOUT)
                else -> {
                    // Fallback direct root revert if daemon isn't bound yet on boot/startup.
                    // Never clear KEY_ACTIVE if this fails (e.g., Shizuku device before Shizuku starts)
                    // so the override is still reverted once Shizuku or the app becomes available.
                    val shellRes = if (hasValidOrig) {
                        RootShell.execRoot(
                            "device_config put $NS_ACTIVITY_MANAGER $KEY_FGS_TIMEOUT $origValue",
                            timeoutSec = 6
                        )
                    } else {
                        RootShell.execRoot(
                            "device_config delete $NS_ACTIVITY_MANAGER $KEY_FGS_TIMEOUT",
                            timeoutSec = 6
                        )
                    }
                    shellRes.exitCode == 0
                }
            }
            if (ok) {
                prefs.edit()
                    .putBoolean(KEY_ACTIVE, false)
                    .remove(KEY_ORIG_VALUE)
                    .commit()
            }
            ok
        }
    }
}
