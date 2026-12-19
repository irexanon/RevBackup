package com.revbackup.core.privilege

import android.content.Context
import android.content.pm.PackageManager
import com.revbackup.core.model.ShizukuStatus
import com.revbackup.core.privilege.PrivilegeMode
import rikka.shizuku.Shizuku

/**
 * Public-API wrapper around rikka.shizuku.Shizuku to detect Shizuku manager status,
 * check binder health, observe live binder lifecycle changes, and request V23 privilege
 * permissions cleanly without calling hidden/restricted APIs.
 */
object ShizukuBridge {

    private const val SHIZUKU_MANAGER_PKG = com.revbackup.core.security.RevSecurityGuards.SHIZUKU_PACKAGE
    const val DEFAULT_PERMISSION_REQUEST_CODE = 5107

    fun isShizukuManagerInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_MANAGER_PKG, 0)
        true
    }.getOrDefault(false)

    fun probeStatus(context: Context): ShizukuStatus {
        val installed = isShizukuManagerInstalled(context)
        val binderAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!binderAlive) {
            return ShizukuStatus(
                installed = installed,
                running = false,
                permissionGranted = false,
                apiVersion = 0,
                privilegeMode = ""
            )
        }
        val permGranted = runCatching {
            if (Shizuku.isPreV11()) false
            else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        val uid = runCatching { Shizuku.getUid() }.getOrDefault(-1)
        val version = runCatching { Shizuku.getVersion() }.getOrDefault(0)
        val mode = when (uid) {
            0 -> "Root"
            2000 -> "ADB"
            else -> if (permGranted) "Binder" else ""
        }
        return ShizukuStatus(
            installed = installed,
            running = true,
            permissionGranted = permGranted,
            apiVersion = version,
            privilegeMode = mode,
            uid = uid
        )
    }

    /**
     * Maps current Shizuku state to RevBackup privilege mode.
     * Shizuku running as uid 0 counts as Mode C (ROOT); uid 2000 counts as Mode B (SHIZUKU).
     */
    fun resolvePrivilegeMode(context: Context): PrivilegeMode {
        val status = probeStatus(context)
        return when {
            !status.running || !status.permissionGranted -> PrivilegeMode.STANDARD
            status.privilegeMode == "Root" -> PrivilegeMode.ROOT
            else -> PrivilegeMode.SHIZUKU
        }
    }

    fun requestPermission(requestCode: Int = DEFAULT_PERMISSION_REQUEST_CODE): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(requestCode)
            true
        }.getOrDefault(false)
    }

    fun addBinderListeners(
        onReceived: Shizuku.OnBinderReceivedListener,
        onDead: Shizuku.OnBinderDeadListener
    ) {
        runCatching { Shizuku.addBinderReceivedListener(onReceived) }
        runCatching { Shizuku.addBinderDeadListener(onDead) }
    }

    fun removeBinderListeners(
        onReceived: Shizuku.OnBinderReceivedListener,
        onDead: Shizuku.OnBinderDeadListener
    ) {
        runCatching { Shizuku.removeBinderReceivedListener(onReceived) }
        runCatching { Shizuku.removeBinderDeadListener(onDead) }
    }
}

