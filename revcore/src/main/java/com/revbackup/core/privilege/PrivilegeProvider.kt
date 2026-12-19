package com.revbackup.core.privilege

import android.content.Context
import android.os.Build
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.ShizukuBridge
import com.revbackup.core.model.RootBackend
import com.revbackup.core.model.ShizukuStatus
import com.revbackup.core.daemon.RevDaemonClient

/**
 * Three-tier privilege model for RevBackup:
 * - STANDARD (Mode A): Normal Android app, no root, no Shizuku.
 * - SHIZUKU  (Mode B): Shizuku shell (uid 2000 over ADB).
 * - ROOT     (Mode C): Root (uid 0 via su OR Shizuku started by root).
 */
enum class PrivilegeMode(val code: String, val displayName: String) {
    STANDARD("standard", "Standard (Mode A)"),
    SHIZUKU("shizuku", "Shizuku (Mode B)"),
    ROOT("root", "Root (Mode C)")
}

enum class Capability(val unavailableReason: String) {
    BACKUP_APK("APK backup requires package visibility permission."),
    INSTALL_PROMPT("Installing APKs requires 'Install unknown apps' permission."),
    INSTALL_SILENT("Silent APK install requires Shizuku or Root."),
    UNINSTALL_SILENT("Silent uninstall requires Shizuku or Root."),
    FORCE_STOP("Force-stopping apps requires Shizuku or Root."),
    GRANT_PERMISSIONS("Restoring runtime permissions requires Shizuku or Root."),
    SET_APP_OP("Restoring AppOps requires Shizuku or Root."),
    READ_EXT_DATA("Reading Android/data or Android/obb on Android 11+ requires Shizuku or Root."),
    WRITE_EXT_DATA("Writing Android/data or Android/obb on Android 11+ requires Shizuku or Root."),
    READ_MEDIA_STORAGE("Reading Android/media requires storage access."),
    WRITE_SECURE_SETTINGS("Restoring accessibility & notification listeners requires Shizuku or Root."),
    READ_APP_DATA("Backing up private /data/data requires Root (or Shizuku started by root)."),
    WRITE_APP_DATA("Restoring private /data/data requires Root (or Shizuku started by root)."),
    READ_SSAID("Reading or restoring SSAID requires Root."),
    READ_WIFI("Reading saved Wi-Fi networks with passwords requires Root."),
    READ_PHONE_DATA("Backing up SMS, calls, contacts, or calendar requires the matching Android permission."),
    RESTORE_SMS_DEFAULT_APP("Restoring SMS requires holding the default SMS app role temporarily.")
}

data class PrivilegeResult<out T>(
    val ok: Boolean,
    val value: T? = null,
    val errorCode: String = if (ok) "ERR_NONE" else "ERR_PRIVILEGE",
    val message: String = ""
) {
    companion object {
        fun <T> success(value: T): PrivilegeResult<T> = PrivilegeResult(ok = true, value = value)
        fun <T> failure(code: String, message: String): PrivilegeResult<T> =
            PrivilegeResult(ok = false, value = null, errorCode = code, message = message)
    }
}

interface PrivilegeProvider {
    val mode: PrivilegeMode
    fun capabilities(): Set<Capability>
    fun has(capability: Capability): Boolean = capability in capabilities()
    fun missingReason(capability: Capability): String? =
        if (has(capability)) null else capability.unavailableReason
    suspend fun forceStop(packageName: String): PrivilegeResult<Unit>
}

class StandardPrivilegeProvider(
    private val sdkInt: Int = Build.VERSION.SDK_INT
) : PrivilegeProvider {
    override val mode: PrivilegeMode = PrivilegeMode.STANDARD

    override fun capabilities(): Set<Capability> = buildSet {
        add(Capability.BACKUP_APK)
        add(Capability.INSTALL_PROMPT)
        add(Capability.READ_MEDIA_STORAGE)
        add(Capability.READ_PHONE_DATA)
        add(Capability.RESTORE_SMS_DEFAULT_APP)
        if (sdkInt <= Build.VERSION_CODES.Q) {
            add(Capability.READ_EXT_DATA)
            add(Capability.WRITE_EXT_DATA)
        }
    }

    override suspend fun forceStop(packageName: String): PrivilegeResult<Unit> =
        PrivilegeResult.failure("ERR_MODE_UNSUPPORTED", Capability.FORCE_STOP.unavailableReason)
}

class ShizukuPrivilegeProvider(
    private val context: Context? = null
) : PrivilegeProvider {
    override val mode: PrivilegeMode = PrivilegeMode.SHIZUKU

    override fun capabilities(): Set<Capability> = setOf(
        Capability.BACKUP_APK,
        Capability.INSTALL_PROMPT,
        Capability.INSTALL_SILENT,
        Capability.UNINSTALL_SILENT,
        Capability.FORCE_STOP,
        Capability.GRANT_PERMISSIONS,
        Capability.SET_APP_OP,
        Capability.READ_EXT_DATA,
        Capability.WRITE_EXT_DATA,
        Capability.READ_MEDIA_STORAGE,
        Capability.WRITE_SECURE_SETTINGS,
        Capability.READ_PHONE_DATA,
        Capability.RESTORE_SMS_DEFAULT_APP
    )

    override suspend fun forceStop(packageName: String): PrivilegeResult<Unit> {
        if (!SecurityValidators.isValidPackageName(packageName)) {
            return PrivilegeResult.failure("ERR_INVALID_PACKAGE", "Invalid package name")
        }
        val ctx = context ?: return PrivilegeResult.failure(
            "ERR_CONTEXT_REQUIRED",
            "Shizuku daemon binding requires an Android Context."
        )
        val res = RevDaemonClient.forceStop(ctx, RevDaemonClient.Backend.SHIZUKU, packageName)
        return if (res.isSuccess) {
            PrivilegeResult.success(Unit)
        } else {
            PrivilegeResult.failure(
                "ERR_SHIZUKU_FORCE_STOP",
                res.exceptionOrNull()?.message ?: "Shizuku force-stop failed"
            )
        }
    }
}

class RootPrivilegeProvider(
    private val context: Context? = null
) : PrivilegeProvider {
    override val mode: PrivilegeMode = PrivilegeMode.ROOT

    override fun capabilities(): Set<Capability> = Capability.entries.toSet()

    override suspend fun forceStop(packageName: String): PrivilegeResult<Unit> {
        if (!SecurityValidators.isValidPackageName(packageName)) {
            return PrivilegeResult.failure("ERR_INVALID_PACKAGE", "Invalid package name")
        }
        if (context != null) {
            val daemonRes = RevDaemonClient.forceStop(context, RevDaemonClient.Backend.ROOT, packageName)
            if (daemonRes.isSuccess) {
                return PrivilegeResult.success(Unit)
            }
        }
        val res = RootShell.execRootArgs(
            "am force-stop \"\$1\"",
            listOf(packageName),
            timeoutSec = 10
        )
        return if (res.exitCode == 0) {
            PrivilegeResult.success(Unit)
        } else {
            PrivilegeResult.failure("ERR_FORCE_STOP", res.stderr.ifBlank { "am force-stop failed" })
        }
    }
}

data class ResolvedPrivilege(
    val provider: PrivilegeProvider,
    val rootBackend: RootBackend,
    val shizukuStatus: ShizukuStatus,
    val forcedStandard: Boolean
)

object PrivilegeResolver {
    fun resolveFromProbe(
        rootBackend: RootBackend,
        shizukuStatus: ShizukuStatus,
        forceStandard: Boolean = false,
        context: Context? = null,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): ResolvedPrivilege {
        if (forceStandard) {
            return ResolvedPrivilege(
                provider = StandardPrivilegeProvider(sdkInt),
                rootBackend = RootBackend.NONE,
                shizukuStatus = shizukuStatus,
                forcedStandard = true
            )
        }
        if (rootBackend != RootBackend.NONE) {
            return ResolvedPrivilege(
                provider = RootPrivilegeProvider(context),
                rootBackend = rootBackend,
                shizukuStatus = shizukuStatus,
                forcedStandard = false
            )
        }
        // Shizuku started by root (uid 0) is promoted to full ROOT mode.
        if (shizukuStatus.running && shizukuStatus.permissionGranted) {
            val isShizukuRoot = shizukuStatus.uid == 0 ||
                shizukuStatus.privilegeMode.equals("Root", ignoreCase = true)
            val provider: PrivilegeProvider = if (isShizukuRoot) {
                RootPrivilegeProvider(context)
            } else {
                ShizukuPrivilegeProvider(context)
            }
            return ResolvedPrivilege(
                provider = provider,
                rootBackend = RootBackend.NONE,
                shizukuStatus = shizukuStatus,
                forcedStandard = false
            )
        }
        return ResolvedPrivilege(
            provider = StandardPrivilegeProvider(sdkInt),
            rootBackend = RootBackend.NONE,
            shizukuStatus = shizukuStatus,
            forcedStandard = false
        )
    }

    suspend fun resolve(
        context: Context,
        forceStandard: Boolean = false
    ): ResolvedPrivilege {
        if (forceStandard) {
            val shizukuStatus = ShizukuBridge.probeStatus(context)
            return resolveFromProbe(
                rootBackend = RootBackend.NONE,
                shizukuStatus = shizukuStatus,
                forceStandard = true,
                context = context
            )
        }
        val state = PrivilegeManager.resolveState(context, forceRefresh = false, verifyDaemonPing = false)
        return ResolvedPrivilege(
            provider = PrivilegeManager.providerForState(context, state),
            rootBackend = state.rootBackend,
            shizukuStatus = state.shizukuStatus,
            forcedStandard = state.preferredMode == PrivilegeAccessPreference.LOCAL
        )
    }
}
