package com.revbackup.core.engine

import android.net.Uri
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.*
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.api.RevResult
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.core.usecase.PlanBackupUseCase
import com.revbackup.core.usecase.RunBackupUseCase
import com.revbackup.core.usecase.RunRestoreUseCase
import com.revbackup.core.usecase.VerifyBackupUseCase
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Coordinates single/batch app backups & restores, verify-all, phone data,
 * local/SAF folder backups, and root ADB tree backups with progress tracking.
 */
internal class RevBackupRestoreCoordinator(
    private val env: EngineEnvironment,
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine,
    private val inspector: RevAppInspectorEngine,
    private val appEngine: RevAppBackupEngine,
    private val privilegedAppEngine: RevPrivilegedAppEngine,
    private val phoneDataEngine: RevPhoneDataEngine,
    private val systemManager: RevSystemManager,
    private val installer: LocalPackageInstaller,
    private val cloudCoordinator: RevCloudCoordinator,
    private val tracker: RevOperationTracker,
    private val isRootedProvider: () -> Boolean,
    private val onRefreshVault: suspend () -> Unit
) {
    private val isRooted: Boolean get() = isRootedProvider()
    private val planBackupUseCase = PlanBackupUseCase()
    private val runBackupUseCase = RunBackupUseCase(appEngine, privilegedAppEngine, systemManager, env.appContext.packageName)
    private val runRestoreUseCase = RunRestoreUseCase(appEngine, privilegedAppEngine, systemManager, installer, env.appContext.packageName)
    private val verifyBackupUseCase = VerifyBackupUseCase(inspector)

    private suspend fun resolvePrivilegeAndBackend(): Pair<PrivilegeProvider, RevDaemonClient.Backend?> =
        PrivilegeManager.resolveProviderAndBackend(env.appContext)

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? =
        PrivilegeManager.resolveDaemonBackend(env.appContext)

    fun startVerifyAllBackups(): String {
        val opid = "verify-${UUID.randomUUID().toString().take(8)}"
        val title = "Verify Vault Integrity"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "verify-all", percent = 5, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            runCatching {
                inspector.verifyAllLocalBackups { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "verify-all", percent = pct, phase = phase, item = item))
                }
            }.onSuccess { (okCount, failCount, issues) ->
                val detail = if (failCount == 0) "All $okCount backup(s) verified cleanly."
                else "Verified $okCount ok, $failCount failed: ${issues.take(3).joinToString("; ")}"
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "verify-all", percent = 100,
                        phase = if (failCount == 0) "verified" else "warnings",
                        done = true, ok = failCount == 0, n = okCount, of = okCount + failCount,
                        summaryDetail = detail
                    )
                )
                tracker.emitMessage(detail)
            }.onFailure { err ->
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "verify-all", percent = 100,
                        phase = "failed", done = true, ok = false, errorMessage = err.message.orEmpty()
                    )
                )
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startAppBackup(
        app: AppEntry,
        request: BackupRequest,
        autoCloudUpload: Boolean = false,
        autoCloudWifiOnly: Boolean = true
    ): String {
        val opid = "bk-${UUID.randomUUID().toString().take(8)}"
        val title = "Backup: ${app.label}"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 5, phase = "preparing"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val backend = resolveActiveDaemonBackend()
            val needsPrivileged = request.items.any {
                it == BackupItemType.DATA || it == BackupItemType.DATA_DE ||
                    it == BackupItemType.PERMISSIONS || it == BackupItemType.SSAID
            } || request.compression == CompressionCodec.ZSTD || request.mode != BackupMode.FULL || request.dryRun
            val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
                tracker.upsertOp(
                    OperationProgress(opid = opid, title = title, type = "backup", percent = pct, phase = phase, item = item)
                )
            }
            val cfg = store.readConfig()
            val effectiveStrategy = request.multipleBackupStrategy ?: cfg.multipleBackupStrategy
            val existingBackups = browser.listLocalBackups(app.packageName)
            val dataChanged = if (effectiveStrategy == MultipleBackupStrategy.CONDITIONAL_DATA ||
                effectiveStrategy == MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA
            ) {
                privilegedAppEngine.hasAppChangedSinceBackup(app, existingBackups.maxByOrNull { it.createdAt }, request.userId, backend)
            } else false
            val placement = com.revbackup.core.store.RevMultipleBackupEngine.decidePlacement(
                strategy = effectiveStrategy,
                app = app,
                existingBackups = existingBackups,
                dataChangedSinceLatest = dataChanged
            )

            val res = if (backend != null && (isRooted || needsPrivileged)) {
                privilegedAppEngine.backupAppWithRevCore(app, request, backend, systemManager, progressCb)
            } else {
                appEngine.backupAppApk(app, request, progressCb)
            }
            res.onSuccess { rec ->
                // If conditional/single strategy decided to update latest in-place, delete superseded previous ref after new one succeeds atomically
                if (placement.action == com.revbackup.core.store.RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE &&
                    !placement.replaceRef.isNullOrBlank() && placement.replaceRef != rec.ref
                ) {
                    runCatching { appEngine.deleteBackup(placement.replaceRef) }
                }
                if (!request.manual && cfg.autoBackupKeep > 0) {
                    val retStrat = com.revbackup.core.store.RevMultipleBackupEngine.toRetentionStrategy(
                        strategy = effectiveStrategy,
                        maxBackups = cfg.autoBackupKeep,
                        maxAgeDays = cfg.maxBackupAgeDays
                    )
                    store.unifiedStore.applyRetention(com.revbackup.core.store.BackupKind.APP, app.packageName, retStrat)
                }
                val uploadTarget = cloudCoordinator.resolveUploadDestination(request.destId, autoCloudUpload, autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                    cloudNote = if (upRes.isSuccess) " · Synced to ${uploadTarget.first.name}"
                    else " · Cloud upload failed (${upRes.exceptionOrNull()?.message})"
                }
                val finalPhase = if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) "completed_with_issues" else "verified"
                val detail = "Saved ${rec.items.joinToString(", ")} (${RevVaultStore.formatBytes(rec.sizeBytes)})$cloudNote"
                store.appendAudit(
                    op = "app-backup",
                    target = app.packageName,
                    status = rec.runStatus.name,
                    detail = detail,
                    code = if (rec.runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_PARTIAL",
                    timingSpans = rec.timingSpans
                )
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup", percent = 100, phase = finalPhase,
                        done = true, ok = rec.runStatus != OperationRunStatus.FAILED,
                        runStatus = rec.runStatus,
                        partResults = rec.partResults,
                        timingSpans = rec.timingSpans,
                        summaryDetail = detail
                    )
                )
                tracker.emitMessage(
                    if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES)
                        "Backed up ${app.label} with partial issues$cloudNote"
                    else
                        "Backed up ${app.label}$cloudNote"
                )
                onRefreshVault()
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                store.appendAudit("app-backup", app.packageName, "FAILED", friendly, "ERR_BACKUP")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup", percent = 100, phase = "failed",
                        done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_BACKUP", errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startBatchBackup(
        apps: List<AppEntry>,
        template: BackupRequest,
        autoCloudUpload: Boolean = false,
        autoCloudWifiOnly: Boolean = true
    ): String {
        if (apps.isEmpty()) return ""
        tracker.lastBatchTemplate = template
        tracker.lastBatchAutoCloud = autoCloudUpload to autoCloudWifiOnly
        val opid = "batch-${UUID.randomUUID().toString().take(8)}"
        val title = "Batch Backup (${apps.size} apps)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "backup-batch", percent = 2, n = 0, of = apps.size, phase = "starting"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val uploadTarget = cloudCoordinator.resolveUploadDestination(template.destId, autoCloudUpload, autoCloudWifiOnly)
            val backend = resolveActiveDaemonBackend()
            val cfg = store.readConfig()
            val totalEstBytes = apps.sumOf { it.apkSizeBytes.coerceAtLeast(1024L) }
            var bytesDone = 0L
            var okCount = 0
            var issueApps = 0
            val fails = mutableMapOf<String, Int>()
            val failedApps = mutableListOf<AppEntry>()
            val partOutcomes = mutableListOf<PartOutcome>()
            var lastErrMsg = ""
            val startMs = System.currentTimeMillis()

            apps.forEachIndexed { idx, app ->
                if (!isActive) return@forEachIndexed
                if (idx > 0) RevWorkerPool.applyThrottleIfNeeded(env.appContext)
                val appStartMs = System.currentTimeMillis()
                val pct = ((idx * 100) / apps.size.coerceAtLeast(1)).coerceIn(2, 96)
                val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                val etaSec = if (idx > 0) ((elapsedSec.toDouble() / idx) * (apps.size - idx)).toLong() else 0L
                val speedBps = if (bytesDone > 0L) bytesDone / elapsedSec else 0L
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup-batch", percent = pct,
                        n = idx, of = apps.size, item = app.label, phase = "archiving",
                        eta = if (etaSec > 0L) "${etaSec}s" else "",
                        rate = if (speedBps > 0L) "${RevVaultStore.formatBytes(speedBps)}/s" else "",
                        freeBytes = (totalEstBytes - bytesDone).coerceAtLeast(0L)
                    )
                )
                val req = template.copy(packageName = app.packageName)
                val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                    tracker.upsertOp(
                        OperationProgress(
                            opid = opid, title = title, type = "backup-batch", percent = pct,
                            n = idx, of = apps.size, item = app.label, phase = phase,
                            eta = if (etaSec > 0L) "${etaSec}s" else "",
                            rate = if (speedBps > 0L) "${RevVaultStore.formatBytes(speedBps)}/s" else "",
                            freeBytes = (totalEstBytes - bytesDone).coerceAtLeast(0L)
                        )
                    )
                }
                val effectiveStrategy = req.multipleBackupStrategy ?: cfg.multipleBackupStrategy
                val existingForApp = browser.listLocalBackups(app.packageName)
                val dataChangedForApp = if (effectiveStrategy == MultipleBackupStrategy.CONDITIONAL_DATA ||
                    effectiveStrategy == MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA
                ) {
                    privilegedAppEngine.hasAppChangedSinceBackup(app, existingForApp.maxByOrNull { it.createdAt }, req.userId, backend)
                } else false
                val placement = com.revbackup.core.store.RevMultipleBackupEngine.decidePlacement(
                    strategy = effectiveStrategy,
                    app = app,
                    existingBackups = existingForApp,
                    dataChangedSinceLatest = dataChangedForApp
                )
                val res = if (backend != null && isRooted) {
                    privilegedAppEngine.backupAppWithRevCore(app, req, backend, systemManager, progressCb)
                } else {
                    appEngine.backupAppApk(app, req, progressCb)
                }
                val appElapsedMs = System.currentTimeMillis() - appStartMs
                res.onSuccess { rec ->
                    bytesDone += rec.sizeBytes.coerceAtLeast(app.apkSizeBytes)
                    if (placement.action == com.revbackup.core.store.RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE &&
                        !placement.replaceRef.isNullOrBlank() && placement.replaceRef != rec.ref
                    ) {
                        runCatching { appEngine.deleteBackup(placement.replaceRef) }
                    }
                    if (!req.manual && cfg.autoBackupKeep > 0) {
                        val retStrat = com.revbackup.core.store.RevMultipleBackupEngine.toRetentionStrategy(
                            strategy = effectiveStrategy,
                            maxBackups = cfg.autoBackupKeep,
                            maxAgeDays = cfg.maxBackupAgeDays
                        )
                        store.unifiedStore.applyRetention(com.revbackup.core.store.BackupKind.APP, app.packageName, retStrat)
                    }
                    if (uploadTarget != null) {
                        cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                    }
                    if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) issueApps++
                    partOutcomes.add(
                        PartOutcome(
                            partId = app.packageName,
                            label = app.label,
                            status = PartOutcomeStatus.SUCCESS,
                            bytesProcessed = rec.sizeBytes,
                            durationMs = appElapsedMs,
                            errorMessage = if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) "Completed with part warnings" else ""
                        )
                    )
                    okCount++
                }.onFailure { err ->
                    failedApps.add(app)
                    lastErrMsg = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                    fails["ERR_BACKUP"] = (fails["ERR_BACKUP"] ?: 0) + 1
                    partOutcomes.add(
                        PartOutcome(
                            partId = app.packageName,
                            label = app.label,
                            status = PartOutcomeStatus.FAILED,
                            durationMs = appElapsedMs,
                            errorCode = "ERR_BACKUP",
                            errorMessage = lastErrMsg
                        )
                    )
                }
            }

            tracker.lastFailedBatchApps.value = failedApps
            val totalElapsedMs = System.currentTimeMillis() - startMs
            val batchTiming = mapOf("batch_total" to totalElapsedMs)
            val runStatus = when {
                fails.isEmpty() && issueApps == 0 -> OperationRunStatus.SUCCESS
                okCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val finalPhase = when (runStatus) {
                OperationRunStatus.SUCCESS -> "verified"
                OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                else -> "failed"
            }
            val summary = "$okCount of ${apps.size} apps backed up${uploadTarget?.let { " & synced to ${it.first.name}" }.orEmpty()}"
            store.appendAudit(
                op = "batch-backup",
                target = "${apps.size} apps",
                status = runStatus.name,
                detail = summary,
                code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                timingSpans = batchTiming
            )
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "backup-batch",
                    percent = 100, phase = finalPhase,
                    done = true, ok = okCount > 0, n = okCount, of = apps.size,
                    fails = fails,
                    runStatus = runStatus,
                    partResults = partOutcomes,
                    timingSpans = batchTiming,
                    errorCode = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                    errorMessage = if (runStatus == OperationRunStatus.SUCCESS) "" else lastErrMsg,
                    summaryDetail = summary
                )
            )
            tracker.emitMessage(
                when (runStatus) {
                    OperationRunStatus.SUCCESS -> "Backed up $okCount apps safely"
                    OperationRunStatus.COMPLETED_WITH_ISSUES -> "Backed up $okCount of ${apps.size} apps with issues"
                    else -> "Batch backup failed ($lastErrMsg)"
                }
            )
            onRefreshVault()
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun retryLastFailedBatch() {
        val failed = tracker.lastFailedBatchApps.value
        val template = tracker.lastBatchTemplate ?: return
        if (failed.isEmpty()) return
        val (autoCloud, wifiOnly) = tracker.lastBatchAutoCloud
        startBatchBackup(failed, template, autoCloud, wifiOnly)
    }

    fun startAppRestore(request: RestoreRequest): String {
        val opid = "rest-${UUID.randomUUID().toString().take(8)}"
        val title = if (request.testOnly) "Verify: ${request.packageName}" else "Restore: ${request.packageName}"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore", percent = 10, phase = "reading"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
                tracker.upsertOp(
                    OperationProgress(opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore", percent = pct, phase = phase, item = item)
                )
            }
            val res = if (request.testOnly) {
                val t0 = System.currentTimeMillis()
                when (val v = verifyBackupUseCase(request.ref, request.passphrase, progressCb)) {
                    is RevResult.Ok -> Result.success(
                        RevPrivilegedAppEngine.RestoreExecutionOutcome(
                            summary = v.value,
                            partResults = listOf(PartOutcome("verify", "Verify Integrity", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0)),
                            runStatus = OperationRunStatus.SUCCESS,
                            timingSpans = mapOf("verify" to (System.currentTimeMillis() - t0))
                        )
                    )
                    is RevResult.Err -> Result.failure(IllegalStateException("${v.error.code}: ${v.error.message}"))
                }
            } else {
                val (privilege, backend) = resolvePrivilegeAndBackend()
                when (val r = runRestoreUseCase.invokeWithOutcomes(request, privilege, backend, progressCb)) {
                    is RevResult.Ok -> Result.success(r.value)
                    is RevResult.Err -> Result.failure(IllegalStateException("${r.error.code}: ${r.error.message}"))
                }
            }
            res.onSuccess { outcome ->
                val finalPhase = when {
                    outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    request.testOnly -> "verified"
                    else -> "restored"
                }
                store.appendAudit(
                    op = if (request.testOnly) "app-verify" else "app-restore",
                    target = request.packageName,
                    status = outcome.runStatus.name,
                    detail = outcome.summary,
                    code = if (outcome.runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_PARTIAL",
                    timingSpans = outcome.timingSpans
                )
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore",
                        percent = 100, phase = finalPhase,
                        done = true, ok = outcome.runStatus != OperationRunStatus.FAILED,
                        runStatus = outcome.runStatus,
                        partResults = outcome.partResults,
                        timingSpans = outcome.timingSpans,
                        summaryDetail = outcome.summary
                    )
                )
                tracker.emitMessage(outcome.summary)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                store.appendAudit(if (request.testOnly) "app-verify" else "app-restore", request.packageName, "FAILED", friendly, "ERR_RESTORE")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore",
                        percent = 100, phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_RESTORE", errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    fun startBatchRestore(
        backups: List<BackupRecord>,
        items: Set<BackupItemType>,
        password: String = "",
        userId: Int = 0,
        includeSsaid: Boolean = false,
        includeNetpolicy: Boolean = false,
        deepSpoof: Boolean = false,
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        includeMagiskDenyList: Boolean = false
    ): String {
        if (backups.isEmpty()) return ""
        val opid = "brest-${UUID.randomUUID().toString().take(8)}"
        val title = "Batch Restore (${backups.size} apps)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = 3, n = 0, of = backups.size, phase = "starting"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val (_, backend) = resolvePrivilegeAndBackend()
            var okCount = 0
            var issueApps = 0
            val fails = mutableMapOf<String, Int>()
            val partOutcomes = mutableListOf<PartOutcome>()
            var lastErr = ""
            val startMs = System.currentTimeMillis()
            backups.forEachIndexed { idx, rec ->
                if (!isActive) return@forEachIndexed
                if (idx > 0) RevWorkerPool.applyThrottleIfNeeded(env.appContext)
                val appStartMs = System.currentTimeMillis()
                val pct = ((idx * 100) / backups.size.coerceAtLeast(1)).coerceIn(3, 96)
                val appLabel = rec.label.ifBlank { rec.packageName }
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = pct, n = idx, of = backups.size, item = appLabel, phase = "restoring"))
                val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = pct, n = idx, of = backups.size, item = appLabel, phase = phase))
                }
                val cfgForBatch = store.readConfig()
                val res = if (backend != null && isRooted) {
                    privilegedAppEngine.restoreAppWithOutcomes(
                        ref = rec.ref,
                        passphrase = password,
                        selectedItems = items,
                        backend = backend,
                        installer = installer,
                        spoofInstaller = cfgForBatch.forcePlayStoreInstaller,
                        systemManager = systemManager,
                        includeSsaid = includeSsaid,
                        includeNetpolicy = includeNetpolicy,
                        deepSpoof = deepSpoof,
                        allowDowngrade = allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                        inPlaceDowngrade = inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                        includeMagiskDenyList = includeMagiskDenyList || cfgForBatch.includeMagiskDenyList,
                        onProgress = progressCb
                    )
                } else {
                    val t0 = System.currentTimeMillis()
                    appEngine.restoreAppLocal(
                        ref = rec.ref,
                        passphrase = password,
                        selectedItems = items,
                        installer = installer,
                        silentBackend = backend,
                        allowDowngrade = allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                        inPlaceDowngrade = inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                        onProgress = progressCb
                    ).map { msg ->
                        val dt = System.currentTimeMillis() - t0
                        RevPrivilegedAppEngine.RestoreExecutionOutcome(
                            summary = msg,
                            partResults = listOf(PartOutcome("apk", "APK", PartOutcomeStatus.SUCCESS, durationMs = dt)),
                            runStatus = OperationRunStatus.SUCCESS,
                            timingSpans = mapOf("apk_restore" to dt)
                        )
                    }
                }
                val appElapsedMs = System.currentTimeMillis() - appStartMs
                res.onSuccess { outcome ->
                    if (outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) issueApps++
                    partOutcomes.add(
                        PartOutcome(
                            partId = rec.packageName,
                            label = appLabel,
                            status = PartOutcomeStatus.SUCCESS,
                            bytesProcessed = rec.sizeBytes,
                            durationMs = appElapsedMs,
                            errorMessage = if (outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) "Partial warnings" else ""
                        )
                    )
                    okCount++
                }.onFailure { err ->
                    lastErr = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                    fails["ERR_RESTORE"] = (fails["ERR_RESTORE"] ?: 0) + 1
                    partOutcomes.add(
                        PartOutcome(
                            partId = rec.packageName,
                            label = appLabel,
                            status = PartOutcomeStatus.FAILED,
                            durationMs = appElapsedMs,
                            errorCode = "ERR_RESTORE",
                            errorMessage = lastErr
                        )
                    )
                }
            }
            val totalElapsedMs = System.currentTimeMillis() - startMs
            val batchTiming = mapOf("batch_total" to totalElapsedMs)
            val runStatus = when {
                fails.isEmpty() && issueApps == 0 -> OperationRunStatus.SUCCESS
                okCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val finalPhase = when (runStatus) {
                OperationRunStatus.SUCCESS -> "restored"
                OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                else -> "failed"
            }
            val summary = "Restored $okCount of ${backups.size} app(s)"
            store.appendAudit(
                op = "batch-restore",
                target = "${backups.size} apps",
                status = runStatus.name,
                detail = summary,
                code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                timingSpans = batchTiming
            )
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "restore-batch", percent = 100,
                    phase = finalPhase, done = true, ok = okCount > 0,
                    n = okCount, of = backups.size, fails = fails,
                    runStatus = runStatus,
                    partResults = partOutcomes,
                    timingSpans = batchTiming,
                    errorMessage = if (runStatus == OperationRunStatus.SUCCESS) "" else lastErr,
                    summaryDetail = summary
                )
            )
            tracker.emitMessage(summary)
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    /**
     * Swift-parity Cloud Batch Restore:
     * Processes apps sequentially one-by-one:
     *  1. Downloads only the user's selected parts ([CloudRestoreOptions.items]) into an isolated
     *     temp staging folder (or directly into local vault when [CloudRestoreOptions.keepLocalCopy] is true).
     *  2. Runs the full local/privileged restore pipeline with decryption & root flags.
     *  3. Immediately deletes the temporary staging folder in `finally` before downloading the next app
     *     so device storage is never exhausted during multi-app cloud restores.
     *  4. Isolates failures per app, logs them to persistent TaskErrors, and continues to the next app.
     */
    fun startBatchCloudRestore(
        entries: List<CloudAppBackupEntry>,
        options: CloudRestoreOptions = CloudRestoreOptions()
    ): String {
        if (entries.isEmpty()) return ""
        val opid = "crest-${UUID.randomUUID().toString().take(8)}"
        val title = if (entries.size == 1) {
            "Cloud Restore: ${entries.first().appLabel.ifBlank { entries.first().packageName }}"
        } else {
            "Cloud Restore (${entries.size} apps)"
        }
        tracker.upsertOp(
            OperationProgress(
                opid = opid,
                title = title,
                type = "cloud-restore-batch",
                percent = 2,
                n = 0,
                of = entries.size,
                phase = "starting"
            )
        )
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val (_, backend) = resolvePrivilegeAndBackend()
            var okCount = 0
            var issueApps = 0
            val fails = mutableMapOf<String, Int>()
            val partOutcomes = mutableListOf<PartOutcome>()
            var lastErr = ""
            val startMs = System.currentTimeMillis()
            val stageBatchRoot = File(env.appContext.cacheDir, "cloud_restore_stage/$opid")

            try {
                entries.forEachIndexed { idx, entry ->
                    if (!isActive) return@forEachIndexed
                    if (idx > 0) RevWorkerPool.applyThrottleIfNeeded(env.appContext)
                    val appStartMs = System.currentTimeMillis()
                    val basePct = ((idx * 100) / entries.size.coerceAtLeast(1)).coerceIn(3, 94)
                    val restorePct = (((idx * 2 + 1) * 100) / (entries.size * 2).coerceAtLeast(1)).coerceIn(5, 96)
                    val appLabel = entry.appLabel.ifBlank { entry.packageName }
                    val safePkg = CloudPathParser.sanitizeFolderSlug(entry.packageName).ifBlank { "app_$idx" }
                    val perAppStageRoot = if (options.keepLocalCopy) {
                        store.backupsRoot
                    } else {
                        File(stageBatchRoot, "${idx}_$safePkg").apply { mkdirs() }
                    }

                    try {
                        tracker.upsertOp(
                            OperationProgress(
                                opid = opid,
                                title = title,
                                type = "cloud-restore-batch",
                                percent = basePct,
                                n = idx,
                                of = entries.size,
                                item = appLabel,
                                phase = "downloading (${idx + 1}/${entries.size})"
                            )
                        )
                        val downloadRes = cloudCoordinator.downloadCloudEntryToRoot(
                            destId = entry.destId,
                            rref = entry.rref,
                            targetRoot = perAppStageRoot,
                            selectedItems = options.items
                        )
                        val downloadedDir = downloadRes.getOrElse { err ->
                            val friendly = FriendlyErrorTranslator.humanize("ERR_CLOUD_PULL", err.message.orEmpty())
                            lastErr = friendly
                            fails["ERR_CLOUD_PULL"] = (fails["ERR_CLOUD_PULL"] ?: 0) + 1
                            partOutcomes.add(
                                PartOutcome(
                                    partId = entry.packageName,
                                    label = appLabel,
                                    status = PartOutcomeStatus.FAILED,
                                    durationMs = System.currentTimeMillis() - appStartMs,
                                    errorCode = "ERR_CLOUD_PULL",
                                    errorMessage = friendly
                                )
                            )
                            tracker.recordPersistedError(
                                opTitle = title,
                                opType = "cloud-restore",
                                item = appLabel,
                                errorMessage = friendly,
                                summaryDetail = "Download failed from ${entry.destName} (${entry.rref})"
                            )
                            return@forEachIndexed
                        }

                        val snapshotDir = findDownloadedManifestDir(downloadedDir)
                        if (snapshotDir == null) {
                            val errMsg = "Downloaded cloud backup is missing manifest.json"
                            lastErr = errMsg
                            fails["ERR_BAD_REF"] = (fails["ERR_BAD_REF"] ?: 0) + 1
                            partOutcomes.add(
                                PartOutcome(
                                    partId = entry.packageName,
                                    label = appLabel,
                                    status = PartOutcomeStatus.FAILED,
                                    durationMs = System.currentTimeMillis() - appStartMs,
                                    errorCode = "ERR_BAD_REF",
                                    errorMessage = errMsg
                                )
                            )
                            tracker.recordPersistedError(title, "cloud-restore", appLabel, errMsg)
                            return@forEachIndexed
                        }

                        val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                            tracker.upsertOp(
                                OperationProgress(
                                    opid = opid,
                                    title = title,
                                    type = "cloud-restore-batch",
                                    percent = restorePct,
                                    n = idx,
                                    of = entries.size,
                                    item = appLabel,
                                    phase = phase
                                )
                            )
                        }
                        tracker.upsertOp(
                            OperationProgress(
                                opid = opid,
                                title = title,
                                type = "cloud-restore-batch",
                                percent = restorePct,
                                n = idx,
                                of = entries.size,
                                item = appLabel,
                                phase = "restoring (${idx + 1}/${entries.size})"
                            )
                        )
                        val cfgForBatch = store.readConfig()
                        val restoreRes = if (backend != null && isRooted) {
                            privilegedAppEngine.restoreAppWithOutcomes(
                                ref = snapshotDir.absolutePath,
                                passphrase = options.passphrase,
                                selectedItems = options.items,
                                backend = backend,
                                installer = installer,
                                spoofInstaller = cfgForBatch.forcePlayStoreInstaller,
                                systemManager = systemManager,
                                includeSsaid = options.includeSsaid,
                                includeNetpolicy = options.includeNetpolicy,
                                deepSpoof = options.deepSpoof,
                                allowDowngrade = options.allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                                inPlaceDowngrade = options.inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                                includeMagiskDenyList = options.includeMagiskDenyList || cfgForBatch.includeMagiskDenyList,
                                onProgress = progressCb
                            )
                        } else {
                            val t0 = System.currentTimeMillis()
                            appEngine.restoreAppLocal(
                                ref = snapshotDir.absolutePath,
                                passphrase = options.passphrase,
                                selectedItems = options.items,
                                installer = installer,
                                silentBackend = backend,
                                allowDowngrade = options.allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                                inPlaceDowngrade = options.inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                                onProgress = progressCb
                            ).map { msg ->
                                val dt = System.currentTimeMillis() - t0
                                RevPrivilegedAppEngine.RestoreExecutionOutcome(
                                    summary = msg,
                                    partResults = listOf(PartOutcome("apk", "APK", PartOutcomeStatus.SUCCESS, durationMs = dt)),
                                    runStatus = OperationRunStatus.SUCCESS,
                                    timingSpans = mapOf("apk_restore" to dt)
                                )
                            }
                        }

                        val appElapsedMs = System.currentTimeMillis() - appStartMs
                        restoreRes.onSuccess { outcome ->
                            if (outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) issueApps++
                            partOutcomes.add(
                                PartOutcome(
                                    partId = entry.packageName,
                                    label = appLabel,
                                    status = PartOutcomeStatus.SUCCESS,
                                    bytesProcessed = entry.sizeBytes,
                                    durationMs = appElapsedMs,
                                    errorMessage = if (outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) "Partial warnings" else ""
                                )
                            )
                            okCount++
                        }.onFailure { err ->
                            lastErr = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                            fails["ERR_RESTORE"] = (fails["ERR_RESTORE"] ?: 0) + 1
                            partOutcomes.add(
                                PartOutcome(
                                    partId = entry.packageName,
                                    label = appLabel,
                                    status = PartOutcomeStatus.FAILED,
                                    durationMs = appElapsedMs,
                                    errorCode = "ERR_RESTORE",
                                    errorMessage = lastErr
                                )
                            )
                            tracker.recordPersistedError(
                                opTitle = title,
                                opType = "cloud-restore",
                                item = appLabel,
                                errorMessage = lastErr,
                                summaryDetail = "Restore failed for ${entry.packageName} from ${entry.destName}"
                            )
                        }
                    } finally {
                        if (!options.keepLocalCopy) {
                            runCatching { perAppStageRoot.deleteRecursively() }
                        }
                    }
                }
            } finally {
                if (!options.keepLocalCopy) {
                    runCatching { stageBatchRoot.deleteRecursively() }
                }
            }

            val totalElapsedMs = System.currentTimeMillis() - startMs
            val batchTiming = mapOf("cloud_batch_total" to totalElapsedMs)
            val runStatus = when {
                fails.isEmpty() && issueApps == 0 -> OperationRunStatus.SUCCESS
                okCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val finalPhase = when (runStatus) {
                OperationRunStatus.SUCCESS -> "restored"
                OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                else -> "failed"
            }
            val keptNote = if (options.keepLocalCopy) " (local copy kept)" else " (temp cache cleaned)"
            val summary = "Restored $okCount of ${entries.size} app(s) from cloud$keptNote"
            store.appendAudit(
                op = "cloud-batch-restore",
                target = "${entries.size} apps",
                status = runStatus.name,
                detail = summary,
                code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                timingSpans = batchTiming
            )
            tracker.upsertOp(
                OperationProgress(
                    opid = opid,
                    title = title,
                    type = "cloud-restore-batch",
                    percent = 100,
                    phase = finalPhase,
                    done = true,
                    ok = okCount > 0,
                    n = okCount,
                    of = entries.size,
                    fails = fails,
                    runStatus = runStatus,
                    partResults = partOutcomes,
                    timingSpans = batchTiming,
                    errorMessage = if (runStatus == OperationRunStatus.SUCCESS) "" else lastErr,
                    summaryDetail = summary
                )
            )
            tracker.emitMessage(summary)
            onRefreshVault()
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

    companion object {
        fun findDownloadedManifestDir(root: File): File? {
            if (!root.exists()) return null
            if (File(root, "manifest.json").exists()) return root
            return root.walkTopDown().maxDepth(4).firstOrNull { it.isFile && it.name == "manifest.json" }?.parentFile
        }
    }

}
