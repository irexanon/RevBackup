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
import com.revbackup.core.store.BackupKind
import com.revbackup.core.usecase.PlanBackupUseCase
import com.revbackup.core.usecase.RunRestoreUseCase
import com.revbackup.core.usecase.VerifyBackupUseCase
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
    private val runRestoreUseCase = RunRestoreUseCase(appEngine, privilegedAppEngine, systemManager, installer, env.appContext.packageName)
    private val verifyBackupUseCase = VerifyBackupUseCase(inspector)

    private suspend fun resolvePrivilegeAndBackend(): Pair<PrivilegeProvider, RevDaemonClient.Backend?> =
        PrivilegeManager.resolveProviderAndBackend(env.appContext)

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? =
        PrivilegeManager.resolveDaemonBackend(env.appContext)

    private suspend fun shouldReplaceOldBackup(
        replaceRef: String?,
        newRec: BackupRecord,
        existingBackups: List<BackupRecord>
    ): Boolean {
        if (replaceRef.isNullOrBlank() || replaceRef == newRec.ref) return false
        if (newRec.runStatus != OperationRunStatus.SUCCESS) return false
        val oldUnified = store.unifiedStore.inspectBackupWithStoredKeys(File(replaceRef), BackupKind.APP)
        val oldRecord = existingBackups.firstOrNull { it.ref == replaceRef }
        if (oldUnified == null && oldRecord == null) return false
        if (oldUnified?.locked == true || oldUnified?.pinned == true || oldRecord?.locked == true || oldRecord?.pinned == true) {
            return false
        }
        val oldParts = (oldUnified?.succeededPartIds ?: oldRecord?.items.orEmpty()).toSet()
        val newUnified = store.unifiedStore.inspectBackupWithStoredKeys(File(newRec.ref), BackupKind.APP)
        val newParts = (newUnified?.succeededPartIds
            ?: newRec.partResults.filter { it.status == PartOutcomeStatus.SUCCESS }.map { it.partId }
                .ifEmpty { newRec.items }).toSet()
        return oldParts.all { it in newParts }
    }

    private fun launchTrackedOp(
        opid: String,
        title: String,
        opType: String,
        auditOp: String,
        auditTarget: String,
        block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit
    ) {
        val job = tracker.scope.launch {
            try {
                block()
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    val existing = tracker.activeOps.value.firstOrNull { it.opid == opid }
                    tracker.upsertOp(
                        (existing ?: OperationProgress(opid = opid, title = title, type = opType)).copy(
                            phase = "cancelled",
                            done = true,
                            ok = false,
                            runStatus = OperationRunStatus.CANCELLED,
                            errorCode = "ERR_CANCELLED",
                            errorMessage = "Cancelled by user",
                            summaryDetail = "Cancelled"
                        )
                    )
                    store.appendAudit(auditOp, auditTarget, "CANCELLED", "Cancelled by user", "ERR_CANCELLED")
                }
                throw ce
            } finally {
                withContext(NonCancellable) {
                    tracker.runningJobs.remove(opid)
                    tracker.notifyForegroundStopIfIdle()
                }
            }
        }
        tracker.runningJobs[opid] = job
    }

    fun startVerifyAllBackups(): String {
        val opid = "verify-${UUID.randomUUID().toString().take(8)}"
        val title = "Verify Vault Integrity"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "verify-all", percent = 5, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "verify-all", "verify-all", "vault") {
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
                        runStatus = if (failCount == 0) OperationRunStatus.SUCCESS else OperationRunStatus.COMPLETED_WITH_ISSUES,
                        summaryDetail = detail
                    )
                )
                tracker.emitMessage(detail)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "verify-all", percent = 100,
                        phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorMessage = err.message.orEmpty()
                    )
                )
            }
        }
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
        launchTrackedOp(opid, title, "backup", "app-backup", app.packageName) {
            val (privilege, backend) = resolvePrivilegeAndBackend()
            val needsPrivileged = request.items.any {
                it == BackupItemType.DATA || it == BackupItemType.DATA_DE ||
                    it == BackupItemType.PERMISSIONS || it == BackupItemType.SSAID ||
                    it == BackupItemType.EXTERNAL || it == BackupItemType.OBB ||
                    it == BackupItemType.PROFILES
            } || request.includeSsaid || request.includeNetpolicy || request.compression != CompressionCodec.GZIP || request.mode != BackupMode.FULL || request.dryRun
            val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
                tracker.upsertOp(
                    OperationProgress(opid = opid, title = title, type = "backup", percent = pct, phase = phase, item = item)
                )
            }
            val cfg = store.readConfig()
            val effectiveStrategy = request.multipleBackupStrategy ?: cfg.multipleBackupStrategy
            val existingBackups = browser.listLocalBackups(app.packageName).filter { it.userId == request.userId }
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
                appEngine.backupAppApk(
                    app = app,
                    request = request,
                    sealMetadata = true,
                    skipExternalParts = false,
                    privilegeProvider = privilege,
                    finalizeCommit = true,
                    onProgress = progressCb
                )
            }
            res.onSuccess { rec ->
                // If conditional/single strategy decided to update latest in-place, delete superseded previous ref ONLY if new backup is full SUCCESS and covers all old parts
                if (placement.action == com.revbackup.core.store.RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE &&
                    shouldReplaceOldBackup(placement.replaceRef, rec, existingBackups)
                ) {
                    runCatching { appEngine.deleteBackup(placement.replaceRef!!) }
                }
                if (cfg.autoBackupKeep > 0 && rec.runStatus == OperationRunStatus.SUCCESS) {
                    val retStrat = com.revbackup.core.store.RevMultipleBackupEngine.toRetentionStrategy(
                        strategy = effectiveStrategy,
                        maxBackups = cfg.autoBackupKeep,
                        maxAgeDays = cfg.maxBackupAgeDays
                    )
                    store.unifiedStore.applyRetention(com.revbackup.core.store.BackupKind.APP, app.packageName, retStrat)
                }
                val uploadTarget = cloudCoordinator.resolveUploadDestination(request.destId, autoCloudUpload, autoCloudWifiOnly)
                var cloudNote = ""
                var effectiveRunStatus = rec.runStatus
                val finalParts = rec.partResults.toMutableList()
                if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upStart = System.currentTimeMillis()
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                    if (upRes.isSuccess) {
                        cloudNote = " · Synced to ${uploadTarget.first.name}"
                    } else {
                        val upErr = upRes.exceptionOrNull()?.message ?: "Upload failed"
                        cloudNote = " · Cloud upload failed ($upErr)"
                        if (effectiveRunStatus == OperationRunStatus.SUCCESS) {
                            effectiveRunStatus = OperationRunStatus.COMPLETED_WITH_ISSUES
                        }
                        finalParts.add(
                            PartOutcome(
                                partId = "cloud_upload",
                                label = "Cloud Sync (${uploadTarget.first.name})",
                                status = PartOutcomeStatus.FAILED,
                                durationMs = System.currentTimeMillis() - upStart,
                                errorCode = "ERR_CLOUD_UPLOAD",
                                errorMessage = upErr
                            )
                        )
                    }
                }
                val finalPhase = when (effectiveRunStatus) {
                    OperationRunStatus.FAILED -> "failed"
                    OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    else -> "verified"
                }
                val detail = "Saved ${rec.items.joinToString(", ")} (${RevVaultStore.formatBytes(rec.sizeBytes)})$cloudNote"
                store.appendAudit(
                    op = "app-backup",
                    target = app.packageName,
                    status = effectiveRunStatus.name,
                    detail = detail,
                    code = if (effectiveRunStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_PARTIAL",
                    timingSpans = rec.timingSpans
                )
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup", percent = 100, phase = finalPhase,
                        done = true, ok = effectiveRunStatus != OperationRunStatus.FAILED,
                        runStatus = effectiveRunStatus,
                        partResults = finalParts,
                        timingSpans = rec.timingSpans,
                        summaryDetail = detail
                    )
                )
                tracker.emitMessage(
                    if (effectiveRunStatus == OperationRunStatus.COMPLETED_WITH_ISSUES)
                        "Backed up ${app.label} with partial issues$cloudNote"
                    else
                        "Backed up ${app.label}$cloudNote"
                )
                onRefreshVault()
            }.onFailure { err ->
                if (err is CancellationException) throw err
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
        }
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
        launchTrackedOp(opid, title, "backup-batch", "batch-backup", "${apps.size} apps") {
            val uploadTarget = cloudCoordinator.resolveUploadDestination(template.destId, autoCloudUpload, autoCloudWifiOnly)
            val (privilege, backend) = resolvePrivilegeAndBackend()
            val cfg = store.readConfig()
            val totalEstBytes = apps.sumOf { it.apkSizeBytes.coerceAtLeast(1024L) }
            val bytesDoneAtomic = AtomicLong(0L)
            val completedAppsAtomic = AtomicInteger(0)
            var okCount = 0
            var issueApps = 0
            val cloudFailCount = AtomicInteger(0)
            val fails = mutableMapOf<String, Int>()
            val failedApps = mutableListOf<AppEntry>()
            val partOutcomes = mutableListOf<PartOutcome>()
            var lastErrMsg = ""
            val stateMutex = Mutex()
            val startMs = System.currentTimeMillis()

            // Load existing backups once upfront grouped by (userId, packageName) instead of N repeated Room/disk queries
            val backupsByUserAndPkg = browser.listLocalBackups().groupBy { "${it.userId}:${it.packageName}" }
            val workerCount = RevWorkerPool.evaluateThermalAndBattery(env.appContext)
                .maxConcurrentWorkers
                .coerceIn(1, 4)
            val semaphore = Semaphore(workerCount)

            coroutineScope {
                apps.mapIndexed { idx, app ->
                    launch {
                        semaphore.withPermit {
                            ensureActive()
                            if (idx > 0) RevWorkerPool.applyThrottleIfNeeded(env.appContext)
                            val appStartMs = System.currentTimeMillis()
                            val doneSoFar = completedAppsAtomic.get()
                            val curBytes = bytesDoneAtomic.get()
                            val pct = ((doneSoFar * 100) / apps.size.coerceAtLeast(1)).coerceIn(2, 96)
                            val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(1L)
                            val etaSec = if (doneSoFar > 0) ((elapsedSec.toDouble() / doneSoFar) * (apps.size - doneSoFar)).toLong() else 0L
                            val speedBps = if (curBytes > 0L) curBytes / elapsedSec else 0L
                            tracker.upsertOp(
                                OperationProgress(
                                    opid = opid, title = title, type = "backup-batch", percent = pct,
                                    n = doneSoFar, of = apps.size, item = app.label, phase = "archiving",
                                    eta = if (etaSec > 0L) "${etaSec}s" else "",
                                    rate = if (speedBps > 0L) "${RevVaultStore.formatBytes(speedBps)}/s" else "",
                                    freeBytes = (totalEstBytes - curBytes).coerceAtLeast(0L)
                                )
                            )
                            val effectiveUserId = if (template.userId != 0) template.userId else app.userId
                            if (app.packageName in cfg.excludedPackages) {
                                completedAppsAtomic.incrementAndGet()
                                stateMutex.withLock {
                                    partOutcomes.add(
                                        PartOutcome(
                                            partId = app.packageName,
                                            label = app.label,
                                            status = PartOutcomeStatus.SKIPPED,
                                            errorCode = "ERR_EXCLUDED_PACKAGE",
                                            errorMessage = "Excluded by blacklist"
                                        )
                                    )
                                }
                                return@withPermit
                            }
                            val req = cfg.applyPerAppBatchOverrides(app.packageName, template).copy(userId = effectiveUserId)
                            val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                                val curDone = completedAppsAtomic.get()
                                val curB = bytesDoneAtomic.get()
                                val curPct = ((curDone * 100) / apps.size.coerceAtLeast(1)).coerceIn(2, 96)
                                tracker.upsertOp(
                                    OperationProgress(
                                        opid = opid, title = title, type = "backup-batch", percent = curPct,
                                        n = curDone, of = apps.size, item = app.label, phase = phase,
                                        eta = if (etaSec > 0L) "${etaSec}s" else "",
                                        rate = if (speedBps > 0L) "${RevVaultStore.formatBytes(speedBps)}/s" else "",
                                        freeBytes = (totalEstBytes - curB).coerceAtLeast(0L)
                                    )
                                )
                            }
                            val effectiveStrategy = req.multipleBackupStrategy ?: cfg.multipleBackupStrategy
                            val existingForApp = backupsByUserAndPkg["${req.userId}:${app.packageName}"].orEmpty()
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
                            val needsPrivileged = req.items.any {
                                it == BackupItemType.DATA || it == BackupItemType.DATA_DE ||
                                    it == BackupItemType.PERMISSIONS || it == BackupItemType.SSAID ||
                                    it == BackupItemType.EXTERNAL || it == BackupItemType.OBB ||
                                    it == BackupItemType.PROFILES
                            } || req.includeSsaid || req.includeNetpolicy || req.compression != CompressionCodec.GZIP || req.mode != BackupMode.FULL || req.dryRun
                            val res = if (backend != null && (isRooted || needsPrivileged)) {
                                privilegedAppEngine.backupAppWithRevCore(app, req, backend, systemManager, progressCb)
                            } else {
                                appEngine.backupAppApk(
                                    app = app,
                                    request = req,
                                    sealMetadata = true,
                                    skipExternalParts = false,
                                    privilegeProvider = privilege,
                                    finalizeCommit = true,
                                    onProgress = progressCb
                                )
                            }
                            val appElapsedMs = System.currentTimeMillis() - appStartMs
                            completedAppsAtomic.incrementAndGet()
                            res.onSuccess { rec ->
                                bytesDoneAtomic.addAndGet(rec.sizeBytes.coerceAtLeast(app.apkSizeBytes))
                                if (placement.action == com.revbackup.core.store.RevMultipleBackupEngine.BackupPlacementAction.UPDATE_LATEST_IN_PLACE &&
                                    shouldReplaceOldBackup(placement.replaceRef, rec, existingForApp)
                                ) {
                                    runCatching { appEngine.deleteBackup(placement.replaceRef!!) }
                                }
                                if (cfg.autoBackupKeep > 0 && rec.runStatus == OperationRunStatus.SUCCESS) {
                                    val retStrat = com.revbackup.core.store.RevMultipleBackupEngine.toRetentionStrategy(
                                        strategy = effectiveStrategy,
                                        maxBackups = cfg.autoBackupKeep,
                                        maxAgeDays = cfg.maxBackupAgeDays
                                    )
                                    store.unifiedStore.applyRetention(com.revbackup.core.store.BackupKind.APP, app.packageName, retStrat)
                                }
                                var cloudUploadErr: String? = null
                                if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                                    if (upRes.isFailure) {
                                        cloudFailCount.incrementAndGet()
                                        cloudUploadErr = upRes.exceptionOrNull()?.message ?: "Cloud upload failed"
                                    }
                                }
                                val effectiveAppStatus = if (cloudUploadErr != null && rec.runStatus == OperationRunStatus.SUCCESS) {
                                    OperationRunStatus.COMPLETED_WITH_ISSUES
                                } else {
                                    rec.runStatus
                                }
                                stateMutex.withLock {
                                    when (effectiveAppStatus) {
                                        OperationRunStatus.FAILED -> {
                                            failedApps.add(app)
                                            val failMsg = rec.partResults
                                                .firstOrNull { it.status == PartOutcomeStatus.FAILED }
                                                ?.errorMessage
                                                ?.ifBlank { "Backup failed" }
                                                ?: "Backup failed"
                                            lastErrMsg = FriendlyErrorTranslator.humanize("ERR_BACKUP", failMsg)
                                            fails["ERR_BACKUP"] = (fails["ERR_BACKUP"] ?: 0) + 1
                                            partOutcomes.add(
                                                PartOutcome(
                                                    partId = app.packageName,
                                                    label = app.label,
                                                    status = PartOutcomeStatus.FAILED,
                                                    bytesProcessed = rec.sizeBytes,
                                                    durationMs = appElapsedMs,
                                                    errorCode = "ERR_BACKUP",
                                                    errorMessage = lastErrMsg
                                                )
                                            )
                                        }
                                        OperationRunStatus.COMPLETED_WITH_ISSUES -> {
                                            issueApps++
                                            val partWarnings = rec.partResults
                                                .filter { it.status == PartOutcomeStatus.FAILED || (it.status == PartOutcomeStatus.SKIPPED && it.errorMessage.isNotBlank()) }
                                                .joinToString("; ") { "${it.partId}: ${it.errorMessage}" }
                                            val issueDetail = listOfNotNull(
                                                partWarnings.takeIf { it.isNotBlank() },
                                                cloudUploadErr?.let { "cloud: $it" }
                                            ).joinToString("; ").ifBlank { "Completed with part warnings" }
                                            if (lastErrMsg.isBlank()) lastErrMsg = "${app.label}: $issueDetail"
                                            if (cloudUploadErr != null) {
                                                fails["ERR_CLOUD_UPLOAD"] = (fails["ERR_CLOUD_UPLOAD"] ?: 0) + 1
                                            }
                                            partOutcomes.add(
                                                PartOutcome(
                                                    partId = app.packageName,
                                                    label = app.label,
                                                    status = PartOutcomeStatus.SKIPPED,
                                                    bytesProcessed = rec.sizeBytes,
                                                    durationMs = appElapsedMs,
                                                    errorCode = if (cloudUploadErr != null) "ERR_CLOUD_UPLOAD" else "ERR_PARTIAL",
                                                    errorMessage = issueDetail
                                                )
                                            )
                                        }
                                        else -> {
                                            okCount++
                                            partOutcomes.add(
                                                PartOutcome(
                                                    partId = app.packageName,
                                                    label = app.label,
                                                    status = PartOutcomeStatus.SUCCESS,
                                                    bytesProcessed = rec.sizeBytes,
                                                    durationMs = appElapsedMs
                                                )
                                            )
                                        }
                                    }
                                }
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                stateMutex.withLock {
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
                        }
                    }
                }.forEach { it.join() }
            }

            tracker.lastFailedBatchApps.value = failedApps
            val totalElapsedMs = System.currentTimeMillis() - startMs
            val totalBatchBytes = bytesDoneAtomic.get()
            val batchTiming = mapOf("batch_total" to totalElapsedMs)
            val batchStageTimings = listOf(StageTiming("batch_total", totalElapsedMs, totalBatchBytes))
            val failCount = fails.values.sum()
            val runStatus = when {
                failCount == 0 && issueApps == 0 && okCount > 0 -> OperationRunStatus.SUCCESS
                (okCount + issueApps) > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val finalPhase = when (runStatus) {
                OperationRunStatus.SUCCESS -> "verified"
                OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                else -> "failed"
            }
            val cloudFails = cloudFailCount.get()
            val cloudSuffix = when {
                uploadTarget == null -> ""
                cloudFails == 0 -> " & synced to ${uploadTarget.first.name}"
                else -> " (${cloudFails} cloud upload(s) to ${uploadTarget.first.name} failed)"
            }
            val summary = if (runStatus == OperationRunStatus.SUCCESS) {
                "$okCount of ${apps.size} apps backed up$cloudSuffix"
            } else {
                val parts = buildList {
                    add("$okCount succeeded")
                    if (issueApps > 0) add("$issueApps with issues")
                    if (failCount > 0) add("$failCount failed")
                }
                "${parts.joinToString(", ")} (of ${apps.size} apps)$cloudSuffix"
            }
            store.appendAudit(
                op = "batch-backup",
                target = "${apps.size} apps",
                status = runStatus.name,
                detail = summary,
                code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                timingSpans = batchTiming,
                stageTimings = batchStageTimings
            )
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "backup-batch",
                    percent = 100, phase = finalPhase,
                    done = true, ok = runStatus != OperationRunStatus.FAILED, n = okCount, of = apps.size,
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
                    OperationRunStatus.COMPLETED_WITH_ISSUES -> summary
                    else -> "Batch backup failed ($lastErrMsg)"
                }
            )
            onRefreshVault()
        }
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
        val opType = if (request.testOnly) "test-restore" else "restore"
        val auditOp = if (request.testOnly) "app-verify" else "app-restore"
        launchTrackedOp(opid, title, opType, auditOp, request.packageName) {
            val progressCb: (Int, String, String) -> Unit = { pct, phase, item ->
                tracker.upsertOp(
                    OperationProgress(opid = opid, title = title, type = opType, percent = pct, phase = phase, item = item)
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
                when (val r = runRestoreUseCase.invokeWithOutcomes(request, privilege, backend, allowInteractiveFallback = true, onProgress = progressCb)) {
                    is RevResult.Ok -> Result.success(r.value)
                    is RevResult.Err -> Result.failure(IllegalStateException("${r.error.code}: ${r.error.message}"))
                }
            }
            res.onSuccess { outcome ->
                val finalPhase = when {
                    outcome.runStatus == OperationRunStatus.FAILED -> "failed"
                    outcome.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    request.testOnly -> "verified"
                    else -> "restored"
                }
                val failErr = if (outcome.runStatus == OperationRunStatus.FAILED) {
                    FriendlyErrorTranslator.humanize(
                        "ERR_RESTORE",
                        outcome.partResults.firstOrNull { it.status == PartOutcomeStatus.FAILED }?.errorMessage?.ifBlank { outcome.summary }
                            ?: outcome.summary
                    )
                } else ""
                store.appendAudit(
                    op = auditOp,
                    target = request.packageName,
                    status = outcome.runStatus.name,
                    detail = outcome.summary,
                    code = when (outcome.runStatus) {
                        OperationRunStatus.SUCCESS -> "ERR_NONE"
                        OperationRunStatus.COMPLETED_WITH_ISSUES -> "ERR_PARTIAL"
                        else -> "ERR_RESTORE"
                    },
                    timingSpans = outcome.timingSpans,
                    stageTimings = outcome.stageTimings
                )
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = opType,
                        percent = 100, phase = finalPhase,
                        done = true, ok = outcome.runStatus != OperationRunStatus.FAILED,
                        runStatus = outcome.runStatus,
                        partResults = outcome.partResults,
                        timingSpans = outcome.timingSpans,
                        errorCode = if (outcome.runStatus == OperationRunStatus.FAILED) "ERR_RESTORE" else "",
                        errorMessage = failErr,
                        summaryDetail = outcome.summary
                    )
                )
                tracker.emitMessage(if (failErr.isNotBlank()) failErr else outcome.summary)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val friendly = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                store.appendAudit(auditOp, request.packageName, "FAILED", friendly, "ERR_RESTORE")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = opType,
                        percent = 100, phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_RESTORE", errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
        }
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
        includeMagiskDenyList: Boolean = false,
        ssaidPackages: Set<String> = emptySet()
    ): String {
        if (backups.isEmpty()) return ""
        val opid = "brest-${UUID.randomUUID().toString().take(8)}"
        val title = "Batch Restore (${backups.size} apps)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = 3, n = 0, of = backups.size, phase = "starting"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "restore-batch", "batch-restore", "${backups.size} apps") {
            val (privilege, backend) = resolvePrivilegeAndBackend()
            val needsPrivilegedRestore = items.any { it != BackupItemType.APK } ||
                includeSsaid || includeNetpolicy || deepSpoof
            val cfgForBatch = store.readConfig()
            val batchTargetUserId = if (userId >= 0) userId else -1
            val willInstallApks = items.isEmpty() || BackupItemType.APK in items
            val batchVerifierActive = backend != null && willInstallApks
            if (batchVerifierActive && backend != null) {
                runCatching { RevDaemonClient.beginBatchVerifierGuard(env.appContext, backend) }
            }
            var okCount = 0
            var issueApps = 0
            val fails = mutableMapOf<String, Int>()
            val partOutcomes = mutableListOf<PartOutcome>()
            var lastErr = ""
            val startMs = System.currentTimeMillis()
            val stateMutex = Mutex()
            val installMutex = Mutex()
            val packageLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
            val completedCount = AtomicInteger(0)
            // Phase 2 (Swift parity): overlap extraction/prep of app N+1 with APK install of app N
            // while serializing PackageInstaller/pm commits via installMutex and same-package restores via packageLocks.
            val restoreConcurrency = if (backups.size > 1) 2 else 1
            val workerSem = Semaphore(restoreConcurrency)
            try {
                coroutineScope {
                    backups.forEachIndexed { idx, rec ->
                        launch {
                            workerSem.withPermit {
                                val pkgMutex = packageLocks.computeIfAbsent(rec.packageName.ifBlank { rec.ref }) { Mutex() }
                                pkgMutex.withLock {
                                ensureActive()
                                if (idx > 0) RevWorkerPool.applyThrottleIfNeeded(env.appContext)
                                val appStartMs = System.currentTimeMillis()
                                val appLabel = rec.label.ifBlank { rec.packageName }
                                val doneBefore = completedCount.get()
                                val startPct = ((doneBefore * 100) / backups.size.coerceAtLeast(1)).coerceIn(3, 96)
                                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = startPct, n = doneBefore, of = backups.size, item = appLabel, phase = "restoring"))
                                val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                                    val doneNow = completedCount.get()
                                    val livePct = ((doneNow * 100) / backups.size.coerceAtLeast(1)).coerceIn(3, 96)
                                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = livePct, n = doneNow, of = backups.size, item = appLabel, phase = phase))
                                }
                                // Lightweight non-KDF check when backend != null && !isRooted && !needsPrivilegedRestore
                                val isRevCoreMf = if (backend != null && !isRooted && !needsPrivilegedRestore) {
                                    runCatching {
                                        val dir = File(rec.ref)
                                        val mfFile = File(dir, "manifest.json")
                                        val rawTxt = if (mfFile.exists()) mfFile.readText() else ""
                                        rawTxt.contains("\"revcore") ||
                                            rawTxt.contains("snapshot_id") ||
                                            rawTxt.contains("mirror_dir") ||
                                            dir.list()?.any { it.contains(".tar") } == true
                                    }.getOrDefault(false)
                                } else {
                                    true
                                }
                                val effIncludeSsaid = (includeSsaid || cfgForBatch.includeSsaidDefault) &&
                                    (ssaidPackages.isEmpty() || rec.packageName in ssaidPackages)
                                val effIncludeNetpolicy = includeNetpolicy || cfgForBatch.includeNetpolicyDefault
                                val effSpoofInstaller = cfgForBatch.forcePlayStoreInstaller || cfgForBatch.spoofInstallerDefault
                                val res = if (backend != null && (isRooted || needsPrivilegedRestore || isRevCoreMf)) {
                                    privilegedAppEngine.restoreAppWithOutcomes(
                                        ref = rec.ref,
                                        passphrase = password,
                                        selectedItems = items,
                                        backend = backend,
                                        installer = installer,
                                        spoofInstaller = effSpoofInstaller,
                                        systemManager = systemManager,
                                        includeSsaid = effIncludeSsaid,
                                        includeNetpolicy = effIncludeNetpolicy,
                                        deepSpoof = deepSpoof,
                                        allowDowngrade = allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                                        inPlaceDowngrade = inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                                        includeMagiskDenyList = includeMagiskDenyList || cfgForBatch.includeMagiskDenyList,
                                        allowInteractiveFallback = false,
                                        isBatchRestore = true,
                                        targetUserIdOverride = batchTargetUserId,
                                        installMutex = installMutex,
                                        onProgress = progressCb
                                    )
                                } else {
                                    val installerPkg = cfgForBatch.resolveTargetInstaller(false, "")
                                    appEngine.restoreAppLocalWithOutcomes(
                                        ref = rec.ref,
                                        passphrase = password,
                                        selectedItems = items,
                                        installer = installer,
                                        silentBackend = backend,
                                        installerPackage = installerPkg,
                                        allowDowngrade = allowDowngrade || cfgForBatch.allowBatchApkDowngrades,
                                        inPlaceDowngrade = inPlaceDowngrade || cfgForBatch.inPlaceApkDowngrades,
                                        allowInteractiveFallback = false,
                                        privilegeProvider = privilege,
                                        targetUserIdOverride = batchTargetUserId,
                                        installMutex = installMutex,
                                        onProgress = progressCb
                                    )
                                }
                                val appElapsedMs = System.currentTimeMillis() - appStartMs
                                stateMutex.withLock {
                                    res.onSuccess { outcome ->
                                        when (outcome.runStatus) {
                                            OperationRunStatus.FAILED -> {
                                                val failMsg = outcome.partResults
                                                    .firstOrNull { it.status == PartOutcomeStatus.FAILED }
                                                    ?.errorMessage
                                                    ?.ifBlank { outcome.summary }
                                                    ?: outcome.summary
                                                lastErr = FriendlyErrorTranslator.humanize("ERR_RESTORE", failMsg)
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
                                            OperationRunStatus.COMPLETED_WITH_ISSUES -> {
                                                issueApps++
                                                val issueDetail = outcome.partResults
                                                    .filter { it.status == PartOutcomeStatus.FAILED || (it.status == PartOutcomeStatus.SKIPPED && it.errorMessage.isNotBlank()) }
                                                    .joinToString("; ") { "${it.partId}: ${it.errorMessage}" }
                                                    .ifBlank { "Partial warnings" }
                                                if (lastErr.isBlank()) lastErr = "$appLabel: $issueDetail"
                                                partOutcomes.add(
                                                    PartOutcome(
                                                        partId = rec.packageName,
                                                        label = appLabel,
                                                        status = PartOutcomeStatus.SKIPPED,
                                                        bytesProcessed = rec.sizeBytes,
                                                        durationMs = appElapsedMs,
                                                        errorCode = "ERR_PARTIAL",
                                                        errorMessage = issueDetail
                                                    )
                                                )
                                            }
                                            else -> {
                                                okCount++
                                                partOutcomes.add(
                                                    PartOutcome(
                                                        partId = rec.packageName,
                                                        label = appLabel,
                                                        status = PartOutcomeStatus.SUCCESS,
                                                        bytesProcessed = rec.sizeBytes,
                                                        durationMs = appElapsedMs
                                                    )
                                                )
                                            }
                                        }
                                    }.onFailure { err ->
                                        if (err is CancellationException) throw err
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
                                val doneAfter = completedCount.incrementAndGet()
                                val pctAfter = ((doneAfter * 100) / backups.size.coerceAtLeast(1)).coerceIn(3, 96)
                                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = pctAfter, n = doneAfter, of = backups.size, item = appLabel, phase = "restoring"))
                                }
                            }
                        }
                    }
                }
            } finally {
                if (batchVerifierActive && backend != null) {
                    withContext(NonCancellable) {
                        runCatching { RevDaemonClient.endBatchVerifierGuard(env.appContext, backend) }
                    }
                }
            }
            val totalElapsedMs = System.currentTimeMillis() - startMs
            val totalRestoreBytes = partOutcomes.filter { it.status == PartOutcomeStatus.SUCCESS }.sumOf { it.bytesProcessed }
            val batchTiming = mapOf("batch_total" to totalElapsedMs)
            val batchStageTimings = listOf(StageTiming("batch_total", totalElapsedMs, totalRestoreBytes))
            val failCount = fails.values.sum()
            val runStatus = when {
                failCount == 0 && issueApps == 0 && okCount > 0 -> OperationRunStatus.SUCCESS
                (okCount + issueApps) > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val finalPhase = when (runStatus) {
                OperationRunStatus.SUCCESS -> "restored"
                OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                else -> "failed"
            }
            val summary = if (runStatus == OperationRunStatus.SUCCESS) {
                "Restored $okCount of ${backups.size} app(s)"
            } else {
                val parts = buildList {
                    add("$okCount succeeded")
                    if (issueApps > 0) add("$issueApps with issues")
                    if (failCount > 0) add("$failCount failed")
                }
                "Restore: ${parts.joinToString(", ")} (of ${backups.size} app(s))"
            }
            store.appendAudit(
                op = "batch-restore",
                target = "${backups.size} apps",
                status = runStatus.name,
                detail = summary,
                code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                timingSpans = batchTiming,
                stageTimings = batchStageTimings
            )
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "restore-batch", percent = 100,
                    phase = finalPhase, done = true, ok = runStatus != OperationRunStatus.FAILED,
                    n = okCount, of = backups.size, fails = fails,
                    runStatus = runStatus,
                    partResults = partOutcomes,
                    timingSpans = batchTiming,
                    errorCode = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                    errorMessage = if (runStatus == OperationRunStatus.SUCCESS) "" else lastErr,
                    summaryDetail = summary
                )
            )
            tracker.emitMessage(summary)
        }
        return opid
    }

}
