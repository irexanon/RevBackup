package com.revbackup.core.usecase

import com.revbackup.core.api.RevError
import com.revbackup.core.api.RevResult
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevAppBackupEngine
import com.revbackup.core.engine.RevPrivilegedAppEngine
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.model.RestoreRequest
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.system.RevSystemManager
import org.json.JSONObject
import java.io.File

/**
 * Use-case for executing an app restore behind [PrivilegeProvider].
 * Enforces self/root-manager/active-Shizuku skip rules, merge-over vs clean restore policy,
 * and maps wrong-password / missing-UID / hidden-package failures cleanly to [RevError].
 */
class RunRestoreUseCase(
    private val appEngine: RevAppBackupEngine,
    private val privilegedAppEngine: RevPrivilegedAppEngine,
    private val systemManager: RevSystemManager,
    private val installer: LocalPackageInstaller,
    private val selfPackageName: String = RevSecurityGuards.SELF_PACKAGE
) {
    suspend operator fun invoke(
        request: RestoreRequest,
        privilege: PrivilegeProvider,
        daemonBackend: RevDaemonClient.Backend?,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): RevResult<String> {
        return when (val out = invokeWithOutcomes(request, privilege, daemonBackend, onProgress)) {
            is RevResult.Ok -> RevResult.Ok(out.value.summary)
            is RevResult.Err -> out
        }
    }

    suspend fun invokeWithOutcomes(
        request: RestoreRequest,
        privilege: PrivilegeProvider,
        daemonBackend: RevDaemonClient.Backend?,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): RevResult<RevPrivilegedAppEngine.RestoreExecutionOutcome> {
        val manifestFile = File(request.ref, "manifest.json")
        val resolvedPkg = request.packageName.ifBlank {
            runCatching { JSONObject(manifestFile.readText()).optString("package", "") }.getOrDefault("")
        }
        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = resolvedPkg,
            activeMode = privilege.mode,
            selfPackage = selfPackageName
        )
        if (skipReason != null) {
            return RevResult.Err(RevError.InvalidInput(skipReason, "ERR_SKIPPED_PACKAGE"))
        }

        val isRevCoreManifest = runCatching {
            manifestFile.exists() && JSONObject(manifestFile.readText()).optString("engine", "").startsWith("revcore")
        }.getOrDefault(false)

        val res = if (privilege.mode != PrivilegeMode.STANDARD &&
            daemonBackend != null &&
            (isRevCoreManifest || privilege.mode == PrivilegeMode.ROOT)
        ) {
            privilegedAppEngine.restoreAppWithOutcomes(
                ref = request.ref,
                passphrase = request.passphrase,
                selectedItems = request.items,
                backend = daemonBackend,
                installer = installer,
                spoofInstaller = request.spoofInstaller,
                systemManager = systemManager,
                includeSsaid = request.includeSsaid,
                includeNetpolicy = request.includeNetpolicy,
                deepSpoof = request.deepSpoof,
                asSystem = request.asSystem,
                cleanRestore = request.cleanRestore,
                allowDowngrade = request.allowDowngrade,
                inPlaceDowngrade = request.inPlaceDowngrade,
                includeMagiskDenyList = request.includeMagiskDenyList,
                onProgress = onProgress
            )
        } else {
            val t0 = System.currentTimeMillis()
            appEngine.restoreAppLocal(
                ref = request.ref,
                passphrase = request.passphrase,
                selectedItems = request.items,
                installer = installer,
                silentBackend = daemonBackend,
                allowDowngrade = request.allowDowngrade,
                inPlaceDowngrade = request.inPlaceDowngrade,
                onProgress = onProgress
            ).map { msg ->
                val dt = System.currentTimeMillis() - t0
                RevPrivilegedAppEngine.RestoreExecutionOutcome(
                    summary = msg,
                    partResults = listOf(
                        PartOutcome(
                            partId = "apk",
                            label = "APK",
                            status = PartOutcomeStatus.SUCCESS,
                            durationMs = dt
                        )
                    ),
                    runStatus = OperationRunStatus.SUCCESS,
                    timingSpans = mapOf("apk_restore" to dt)
                )
            }
        }

        return res.fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_RESTORE")) }
        )
    }
}
