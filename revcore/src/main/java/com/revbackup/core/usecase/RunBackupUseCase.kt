package com.revbackup.core.usecase

import com.revbackup.core.api.RevError
import com.revbackup.core.api.RevResult
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevAppBackupEngine
import com.revbackup.core.engine.RevPrivilegedAppEngine
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.system.RevSystemManager

/**
 * Use-case for executing a single app backup behind [PrivilegeProvider].
 * Dispatches cleanly between Root/Shizuku privileged daemon backup and Standard local backup,
 * enforcing package skip rules before touching any files.
 */
class RunBackupUseCase(
    private val appEngine: RevAppBackupEngine,
    private val privilegedAppEngine: RevPrivilegedAppEngine,
    private val systemManager: RevSystemManager,
    private val selfPackageName: String = RevSecurityGuards.SELF_PACKAGE
) {
    suspend operator fun invoke(
        app: AppEntry,
        request: BackupRequest,
        privilege: PrivilegeProvider,
        daemonBackend: RevDaemonClient.Backend?,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): RevResult<BackupRecord> {
        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = app.packageName,
            activeMode = privilege.mode,
            selfPackage = selfPackageName,
            shizukuBackendActive = daemonBackend == RevDaemonClient.Backend.SHIZUKU
        )
        if (skipReason != null) {
            return RevResult.Err(RevError.InvalidInput(skipReason, "ERR_SKIPPED_PACKAGE"))
        }

        val res = if (privilege.mode != PrivilegeMode.STANDARD && daemonBackend != null) {
            privilegedAppEngine.backupAppWithRevCore(
                app = app,
                request = request,
                backend = daemonBackend,
                systemManager = systemManager,
                onProgress = onProgress
            )
        } else {
            appEngine.backupAppApk(
                app = app,
                request = request,
                sealMetadata = true,
                skipExternalParts = false,
                privilegeProvider = privilege,
                finalizeCommit = true,
                onProgress = onProgress
            )
        }

        return res.fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_BACKUP")) }
        )
    }
}
