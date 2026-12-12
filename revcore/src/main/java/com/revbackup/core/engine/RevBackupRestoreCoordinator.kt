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
import com.revbackup.core.privilege.RootPrivilegeProvider
import com.revbackup.core.privilege.ShizukuBridge
import com.revbackup.core.privilege.ShizukuPrivilegeProvider
import com.revbackup.core.privilege.StandardPrivilegeProvider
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

    private suspend fun resolvePrivilegeAndBackend(): Pair<PrivilegeProvider, RevDaemonClient.Backend?> {
        val backend = resolveActiveDaemonBackend()
        val provider: PrivilegeProvider = when (backend) {
            RevDaemonClient.Backend.ROOT -> RootPrivilegeProvider(env.appContext)
            RevDaemonClient.Backend.SHIZUKU -> ShizukuPrivilegeProvider(env.appContext)
            null -> if (isRooted) RootPrivilegeProvider(env.appContext) else StandardPrivilegeProvider()
        }
        return provider to backend
    }

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? {
        if (isRooted) {
            if (RevDaemonClient.ping(env.appContext, RevDaemonClient.Backend.ROOT) != null) {
                return RevDaemonClient.Backend.ROOT
            }
        }
        val shizuku = ShizukuBridge.probeStatus(env.appContext)
        if (shizuku.running && shizuku.permissionGranted) {
            val sb = if (shizuku.privilegeMode == "Root") RevDaemonClient.Backend.ROOT else RevDaemonClient.Backend.SHIZUKU
            if (RevDaemonClient.ping(env.appContext, sb) != null) return sb
        }
        return null
    }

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
            val res = if (backend != null && (isRooted || needsPrivileged)) {
                privilegedAppEngine.backupAppWithRevCore(app, request, backend, systemManager, progressCb)
            } else {
                appEngine.backupAppApk(app, request, progressCb)
            }
            res.onSuccess { rec ->
                val cfg = store.readConfig()
                if (!request.manual && cfg.autoBackupKeep > 0) {
                    appEngine.prunePackageBackups(app.packageName, cfg.autoBackupKeep)
                }
                val uploadTarget = cloudCoordinator.resolveUploadDestination(request.destId, autoCloudUpload, autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                    cloudNote = if (upRes.isSuccess) " · Synced to ${uploadTarget.first.name}"
                    else " · Cloud upload failed (${upRes.exceptionOrNull()?.message})"
                }
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup", percent = 100, phase = "verified",
                        done = true, ok = true,
                        summaryDetail = "Saved ${rec.items.joinToString(", ")} (${RevVaultStore.formatBytes(rec.sizeBytes)})$cloudNote"
                    )
                )
                tracker.emitMessage("Backed up ${app.label}$cloudNote")
                onRefreshVault()
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "backup", percent = 100, phase = "failed",
                        done = true, ok = false, errorCode = "ERR_BACKUP", errorMessage = friendly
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
            val fails = mutableMapOf<String, Int>()
            val failedApps = mutableListOf<AppEntry>()
            var lastErrMsg = ""
            val startMs = System.currentTimeMillis()

            apps.forEachIndexed { idx, app ->
                if (!isActive) return@forEachIndexed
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
                val res = if (backend != null && isRooted) {
                    privilegedAppEngine.backupAppWithRevCore(app, req, backend, systemManager, progressCb)
                } else {
                    appEngine.backupAppApk(app, req, progressCb)
                }
                res.onSuccess { rec ->
                    bytesDone += rec.sizeBytes.coerceAtLeast(app.apkSizeBytes)
                    if (!req.manual && cfg.autoBackupKeep > 0) {
                        appEngine.prunePackageBackups(app.packageName, cfg.autoBackupKeep)
                    }
                    if (uploadTarget != null) {
                        cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, app.packageName, File(rec.ref))
                    }
                    okCount++
                }.onFailure { err ->
                    failedApps.add(app)
                    lastErrMsg = FriendlyErrorTranslator.humanize("ERR_BACKUP", err.message.orEmpty())
                    fails["ERR_BACKUP"] = (fails["ERR_BACKUP"] ?: 0) + 1
                }
            }

            tracker.lastFailedBatchApps.value = failedApps
            val allOk = fails.isEmpty()
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "backup-batch",
                    percent = 100, phase = if (allOk) "verified" else "partial",
                    done = true, ok = allOk, n = okCount, of = apps.size,
                    fails = fails,
                    errorCode = if (allOk) "ERR_NONE" else "ERR_BATCH_PARTIAL",
                    errorMessage = if (allOk) "" else lastErrMsg,
                    summaryDetail = "$okCount of ${apps.size} apps backed up${uploadTarget?.let { " & synced to ${it.first.name}" }.orEmpty()}"
                )
            )
            tracker.emitMessage(if (allOk) "Backed up $okCount apps safely" else "Backed up $okCount of ${apps.size} apps")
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
                when (val v = verifyBackupUseCase(request.ref, request.passphrase, progressCb)) {
                    is RevResult.Ok -> Result.success(v.value)
                    is RevResult.Err -> Result.failure(IllegalStateException("${v.error.code}: ${v.error.message}"))
                }
            } else {
                val (privilege, backend) = resolvePrivilegeAndBackend()
                when (val r = runRestoreUseCase(request, privilege, backend, progressCb)) {
                    is RevResult.Ok -> Result.success(r.value)
                    is RevResult.Err -> Result.failure(IllegalStateException("${r.error.code}: ${r.error.message}"))
                }
            }
            res.onSuccess { msg ->
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore",
                        percent = 100, phase = if (request.testOnly) "verified" else "restored",
                        done = true, ok = true, summaryDetail = msg
                    )
                )
                tracker.emitMessage(msg)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = if (request.testOnly) "test-restore" else "restore",
                        percent = 100, phase = "failed", done = true, ok = false,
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
        deepSpoof: Boolean = false
    ): String {
        if (backups.isEmpty()) return ""
        val opid = "brest-${UUID.randomUUID().toString().take(8)}"
        val title = "Batch Restore (${backups.size} apps)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = 3, n = 0, of = backups.size, phase = "starting"))
        tracker.notifyForegroundStart(title)
        val job = tracker.scope.launch {
            val backend = resolveActiveDaemonBackend()
            var okCount = 0
            val fails = mutableMapOf<String, Int>()
            var lastErr = ""
            backups.forEachIndexed { idx, rec ->
                if (!isActive) return@forEachIndexed
                val pct = ((idx * 100) / backups.size.coerceAtLeast(1)).coerceIn(3, 96)
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = pct, n = idx, of = backups.size, item = rec.label.ifBlank { rec.packageName }, phase = "restoring"))
                val progressCb: (Int, String, String) -> Unit = { _, phase, _ ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "restore-batch", percent = pct, n = idx, of = backups.size, item = rec.label.ifBlank { rec.packageName }, phase = phase))
                }
                val res = if (backend != null && isRooted) {
                    privilegedAppEngine.restoreAppWithRevCore(
                        ref = rec.ref,
                        passphrase = password,
                        selectedItems = items,
                        backend = backend,
                        installer = installer,
                        systemManager = systemManager,
                        includeSsaid = includeSsaid,
                        includeNetpolicy = includeNetpolicy,
                        deepSpoof = deepSpoof,
                        onProgress = progressCb
                    )
                } else {
                    appEngine.restoreAppLocal(
                        ref = rec.ref,
                        passphrase = password,
                        selectedItems = items,
                        installer = installer,
                        onProgress = progressCb
                    )
                }
                res.onSuccess { okCount++ }.onFailure { err ->
                    lastErr = FriendlyErrorTranslator.humanize("ERR_RESTORE", err.message.orEmpty())
                    fails["ERR_RESTORE"] = (fails["ERR_RESTORE"] ?: 0) + 1
                }
            }
            val allOk = fails.isEmpty()
            tracker.upsertOp(
                OperationProgress(
                    opid = opid, title = title, type = "restore-batch", percent = 100,
                    phase = if (allOk) "restored" else "partial", done = true, ok = allOk,
                    n = okCount, of = backups.size, fails = fails,
                    errorMessage = if (allOk) "" else lastErr,
                    summaryDetail = "Restored $okCount of ${backups.size} app(s)"
                )
            )
            tracker.emitMessage("Restored $okCount of ${backups.size} app(s)")
            tracker.runningJobs.remove(opid)
            tracker.notifyForegroundStopIfIdle()
        }
        tracker.runningJobs[opid] = job
        return opid
    }

}
