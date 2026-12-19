package com.revbackup.core.engine

import android.net.Uri
import android.os.ParcelFileDescriptor
import com.revbackup.core.api.EngineEnvironment
import com.revbackup.core.archive.RevFolderIncrementalEngine
import com.revbackup.core.archive.RevMirrorEngine
import com.revbackup.core.archive.RevSnapshotEngine
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.model.*
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.core.privilege.RevPathResolver
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderBackupType
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedFolderMeta
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Coordinates special phone data, local/SAF folder, and root /data/adb backups & restores
 * on top of the single unified backup store.
 */
internal class RevSpecialAndPathCoordinator(
    private val env: EngineEnvironment,
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine,
    private val phoneDataEngine: RevPhoneDataEngine,
    private val systemManager: RevSystemManager,
    private val cloudCoordinator: RevCloudCoordinator,
    private val tracker: RevOperationTracker,
    private val isRootedProvider: () -> Boolean,
    private val onRefreshVault: suspend () -> Unit
) {
    private val isRooted: Boolean get() = isRootedProvider()

    private suspend fun resolveActiveDaemonBackend(): RevDaemonClient.Backend? =
        PrivilegeManager.resolveDaemonBackend(env.appContext)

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

    fun startSpecialBackup(
        categories: List<String>,
        password: String,
        destId: String = "local",
        wallpaperPickUri: Uri? = null,
        portableJson: Boolean = true
    ): String {
        val opid = "spbk-${UUID.randomUUID().toString().take(8)}"
        val title = "Phone Data Backup"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 10, phase = "exporting"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "special-backup", "special-backup", categories.joinToString(",")) {
            val cfg = store.readConfig()
            val hostPrefs = runCatching { env.readHostPrefs() }.getOrDefault(com.revbackup.core.api.PhoneDataEnginePrefs())
            val normCats = RevPhoneDataEngine.normalizeCategories(categories)
            val shouldEncryptByPref = when {
                password.isNotBlank() -> true
                normCats == listOf("messages") -> hostPrefs.messagesEncrypt
                normCats == listOf("call_logs") -> hostPrefs.callLogsEncrypt
                else -> cfg.encryptDataDefault
            }
            val effectivePass = when {
                password.isNotBlank() -> password
                shouldEncryptByPref -> store.readGlobalPassphrase()
                else -> ""
            }
            val res = phoneDataEngine.backupSpecialLocal(
                categories = normCats,
                passphrase = effectivePass,
                wallpaperPickUri = wallpaperPickUri,
                includeMms = cfg.messagesIncludeMms && hostPrefs.messagesIncludeMms,
                messagesMaxCount = cfg.messagesMaxCount.takeIf { it > 0 } ?: hostPrefs.messagesMaxCount,
                portableJson = portableJson && cfg.messagesPortableJson && hostPrefs.messagesPortableJson,
                callLogsMaxCount = cfg.callLogsMaxCount.takeIf { it > 0 } ?: hostPrefs.callLogsMaxCount,
                callLogsIncludeBlocked = cfg.callLogsIncludeBlocked && hostPrefs.callLogsIncludeBlocked,
                systemManager = systemManager,
                isRooted = isRooted
            ) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                if (rec.runStatus == OperationRunStatus.SUCCESS) {
                    phoneDataEngine.applyPhoneDataRetention(
                        categoriesBackedUp = rec.categories,
                        messagesMaxBackups = cfg.messagesMaxBackups.takeIf { it > 0 } ?: hostPrefs.messagesMaxBackups,
                        callLogsMaxBackups = cfg.callLogsMaxBackups.takeIf { it > 0 } ?: hostPrefs.callLogsMaxBackups
                    )
                }
                val uploadTarget = cloudCoordinator.resolveUploadDestination(destId, cfg.autoCloudUpload, cfg.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null && rec.runStatus != OperationRunStatus.FAILED) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_special", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                val finalPhase = when (rec.runStatus) {
                    OperationRunStatus.FAILED -> "failed"
                    OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    else -> "verified"
                }
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "special-backup", percent = 100,
                        phase = finalPhase, done = true, ok = rec.runStatus != OperationRunStatus.FAILED,
                        runStatus = rec.runStatus,
                        partResults = rec.partResults,
                        timingSpans = rec.timingSpans,
                        summaryDetail = "Saved ${rec.categories.joinToString(", ")}$cloudNote"
                    )
                )
                tracker.emitMessage(
                    if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES)
                        "Backed up ${rec.categories.joinToString(", ")} with partial warnings$cloudNote"
                    else
                        "Backed up ${rec.categories.joinToString(", ")}$cloudNote"
                )
                onRefreshVault()
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_BACKUP", err.message.orEmpty())
                store.appendAudit("special-backup", categories.joinToString(","), "FAILED", friendly, "ERR_SPECIAL_BACKUP")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "special-backup", percent = 100,
                        phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_SPECIAL_BACKUP",
                        errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
        }
        return opid
    }

    fun startSpecialRestore(ref: String, categories: List<String>, password: String): String {
        val opid = "sprest-${UUID.randomUUID().toString().take(8)}"
        val title = "Phone Data Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = 10, phase = "restoring"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "special-restore", "special-restore", categories.joinToString(",")) {
            val res = phoneDataEngine.restoreSpecialWithOutcomes(
                ref = ref, categories = categories, passphrase = password.ifBlank { store.readGlobalPassphrase() },
                onProgress = { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "special-restore", percent = pct, phase = phase, item = item))
                },
                systemManager = systemManager, isRooted = isRooted
            )
            res.onSuccess { outcome ->
                val finalPhase = when (outcome.runStatus) {
                    OperationRunStatus.FAILED -> "failed"
                    OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    else -> "restored"
                }
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "special-restore", percent = 100,
                        phase = finalPhase, done = true, ok = outcome.runStatus != OperationRunStatus.FAILED,
                        runStatus = outcome.runStatus,
                        partResults = outcome.partResults,
                        timingSpans = outcome.timingSpans,
                        summaryDetail = outcome.summary
                    )
                )
                tracker.emitMessage(outcome.summary)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val friendly = FriendlyErrorTranslator.humanize("ERR_SPECIAL_RESTORE", err.message.orEmpty())
                store.appendAudit("special-restore", categories.joinToString(","), "FAILED", friendly, "ERR_SPECIAL_RESTORE")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "special-restore", percent = 100,
                        phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_SPECIAL_RESTORE",
                        errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
        }
        return opid
    }

    fun startPathBackup(
        sourcePath: String,
        compression: String,
        password: String,
        destId: String = "local",
        mode: String = "full",
        dryRun: Boolean = false
    ): String {
        val opid = "pbk-${UUID.randomUUID().toString().take(8)}"
        val displayName = File(sourcePath).name.ifBlank { sourcePath }
        val title = "Folder Backup: $displayName"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 10, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "path-backup", "path-backup", sourcePath) {
            val startMs = System.currentTimeMillis()
            val cfg = store.readConfig()
            val hostPrefs = runCatching { env.readHostPrefs() }.getOrDefault(com.revbackup.core.api.PhoneDataEnginePrefs())
            val effectiveCompression = compression.ifBlank { cfg.folderCompression.ifBlank { hostPrefs.folderCompression } }
            val effectivePass = if (password.isNotBlank()) {
                password
            } else if (cfg.foldersEncrypt && hostPrefs.foldersEncrypt) {
                store.readGlobalPassphrase()
            } else {
                ""
            }
            val backend = resolveActiveDaemonBackend()
            val folderId = UnifiedManifestCodec.computeFolderId(sourcePath)
            val slug = displayName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "folder" }
            val srcFile = File(sourcePath)
            val canDirectRead = srcFile.exists() && srcFile.canRead()
            val preflightErr: Throwable? = when {
                sourcePath.contains("..") ->
                    IllegalArgumentException("ERR_BAD_PATH: Path cannot contain '..'")
                !srcFile.exists() && (srcFile.parentFile?.canRead() == true || backend == null) ->
                    IllegalArgumentException("ERR_NO_PATH: Source folder does not exist: $sourcePath")
                mode.equals("incremental", ignoreCase = true) && canDirectRead && !srcFile.isDirectory ->
                    IllegalArgumentException("ERR_NOT_DIRECTORY: Incremental backup requires a directory: $sourcePath")
                !dryRun && canDirectRead -> {
                    val estBytes = if (srcFile.isDirectory) store.calculateDirectorySize(srcFile) else srcFile.length()
                    store.checkFreeSpaceBytes(estBytes).exceptionOrNull()
                }
                else -> null
            }
            var incrementalNoChanges = false

            val res: Result<PathBackupRecord> = when {
                preflightErr != null -> Result.failure(preflightErr)
                mode.equals("snapshot", ignoreCase = true) && (canDirectRead || backend != null) -> runCatching {
                    val repoDir = File(store.unifiedStore.scopeRoot(BackupKind.FOLDER, folderId), ".snapshot_repo")
                    val nowMs = System.currentTimeMillis()
                    val createdAt = UnifiedManifestCodec.formatMsToIso(nowMs)
                    if (canDirectRead) {
                        val snap = RevSnapshotEngine.createSnapshot(
                            sourceDir = File(sourcePath),
                            repoDir = repoDir,
                            passphrase = effectivePass,
                            excludeCache = cfg.foldersSkipCache,
                            dryRun = dryRun
                        )
                        if (dryRun) {
                            PathBackupRecord("dry-run://$slug", sourcePath, createdAt, snap.totalBytes, effectivePass.isNotBlank(), "snapshot")
                        } else {
                            val outDir = store.unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId, "snap")
                            val committed = store.unifiedStore.commitBackup(
                                dir = outDir,
                                manifest = UnifiedManifest(
                                    backupId = outDir.name,
                                    ref = outDir.absolutePath,
                                    kind = BackupKind.FOLDER,
                                    scopeId = folderId,
                                    title = displayName,
                                    createdAt = createdAt,
                                    createdAtMs = nowMs,
                                    mode = "snapshot",
                                    compression = "snapshot",
                                    encrypted = effectivePass.isNotBlank(),
                                    sizeBytes = snap.totalBytes,
                                    parts = listOf(
                                        UnifiedBackupPart(
                                            partId = "folder_snapshot",
                                            sizeBytes = snap.totalBytes,
                                            status = PartStatus.SUCCESS,
                                            durationMs = System.currentTimeMillis() - startMs,
                                            snapshotId = snap.snapshotId,
                                            snapshotRepo = repoDir.absolutePath,
                                            sourcePath = sourcePath
                                        )
                                    ),
                                    folderMeta = UnifiedFolderMeta(
                                        folderId = folderId,
                                        displayName = displayName,
                                        sourcePath = sourcePath,
                                        backupType = FolderBackupType.BASE,
                                        baseBackupId = outDir.name,
                                        baseRef = outDir.absolutePath,
                                        includeHidden = cfg.foldersIncludeHidden,
                                        skipCache = cfg.foldersSkipCache,
                                        preserveTimestamps = cfg.foldersPreserveTimestamps,
                                        engine = "revcore-snapshot"
                                    )
                                ),
                                passphrase = effectivePass,
                                extraRawFields = JSONObject()
                                    .put("snapshot_id", snap.snapshotId)
                                    .put("snapshot_repo", repoDir.absolutePath)
                            )
                            committed.toPathBackupRecord()
                        }
                    } else {
                        val resolvedSource = RevPathResolver.resolvePrivilegedPath(
                            sourcePath,
                            userId = 0,
                            isRooted = (backend == RevDaemonClient.Backend.ROOT)
                        )
                        val daemonRes = RevDaemonClient.createDaemonSnapshot(
                            context = env.appContext,
                            backend = backend!!,
                            sourceDir = resolvedSource,
                            repoDir = repoDir.absolutePath,
                            excludeCache = cfg.foldersSkipCache,
                            passphrase = effectivePass,
                            dryRun = dryRun
                        )
                        if (!daemonRes.optBoolean("ok", false)) error(daemonRes.optString("message", "Snapshot folder backup failed"))
                        val bytes = daemonRes.optLong("bytes", 0L)
                        val snapId = daemonRes.optString("snapshotId")
                        if (dryRun) {
                            PathBackupRecord("dry-run://$slug", sourcePath, createdAt, bytes, effectivePass.isNotBlank(), "snapshot")
                        } else {
                            val outDir = store.unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId, "snap")
                            val committed = store.unifiedStore.commitBackup(
                                dir = outDir,
                                manifest = UnifiedManifest(
                                    backupId = outDir.name,
                                    ref = outDir.absolutePath,
                                    kind = BackupKind.FOLDER,
                                    scopeId = folderId,
                                    title = displayName,
                                    createdAt = createdAt,
                                    createdAtMs = nowMs,
                                    mode = "snapshot",
                                    compression = "snapshot",
                                    encrypted = effectivePass.isNotBlank(),
                                    sizeBytes = bytes,
                                    parts = listOf(
                                        UnifiedBackupPart(
                                            partId = "folder_snapshot",
                                            sizeBytes = bytes,
                                            status = PartStatus.SUCCESS,
                                            durationMs = System.currentTimeMillis() - startMs,
                                            snapshotId = snapId,
                                            snapshotRepo = repoDir.absolutePath,
                                            sourcePath = sourcePath
                                        )
                                    ),
                                    folderMeta = UnifiedFolderMeta(
                                        folderId = folderId,
                                        displayName = displayName,
                                        sourcePath = sourcePath,
                                        backupType = FolderBackupType.BASE,
                                        baseBackupId = outDir.name,
                                        baseRef = outDir.absolutePath,
                                        includeHidden = cfg.foldersIncludeHidden,
                                        skipCache = cfg.foldersSkipCache,
                                        preserveTimestamps = cfg.foldersPreserveTimestamps,
                                        engine = "revcore-snapshot"
                                    )
                                ),
                                passphrase = effectivePass,
                                extraRawFields = JSONObject()
                                    .put("snapshot_id", snapId)
                                    .put("snapshot_repo", repoDir.absolutePath)
                            )
                            committed.toPathBackupRecord()
                        }
                    }
                }

                mode.equals("mirror", ignoreCase = true) && (canDirectRead || backend != null) -> runCatching {
                    val scopeDir = store.unifiedStore.scopeRoot(BackupKind.FOLDER, folderId)
                    val nowMs = System.currentTimeMillis()
                    val createdAt = UnifiedManifestCodec.formatMsToIso(nowMs)
                    if (dryRun) {
                        val prevMirror = scopeDir.listFiles()
                            ?.filter { it.isDirectory && !it.name.startsWith(".") }
                            ?.sortedByDescending { it.name }
                            ?.firstNotNullOfOrNull { d -> File(d, "mirror_tree").takeIf { it.isDirectory } }
                            ?: File(scopeDir, "mirror_latest")
                        val estBytes = if (canDirectRead) {
                            RevMirrorEngine.syncTree(File(sourcePath), prevMirror, excludeCache = cfg.foldersSkipCache, dryRun = true).bytesCopied
                        } else {
                            val resolvedSource = RevPathResolver.resolvePrivilegedPath(sourcePath, userId = 0, isRooted = (backend == RevDaemonClient.Backend.ROOT))
                            val daemonRes = RevDaemonClient.syncDaemonMirror(
                                context = env.appContext,
                                backend = backend!!,
                                sourceDir = resolvedSource,
                                mirrorDir = prevMirror.absolutePath,
                                excludeCache = cfg.foldersSkipCache,
                                deleteExtraneous = true,
                                dryRun = true
                            )
                            if (!daemonRes.optBoolean("ok", false)) error(daemonRes.optString("message", "Mirror folder dry-run failed"))
                            daemonRes.optLong("bytes", 0L)
                        }
                        PathBackupRecord("dry-run://$slug", sourcePath, createdAt, estBytes, false, "mirror")
                    } else {
                        val outDir = store.unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId, "mirror")
                        val payloadMirrorDir = File(outDir, "mirror_tree").apply { mkdirs() }
                        var changedCount = 0
                        var unchangedCount = 0
                        val syncOk = runCatching {
                            if (canDirectRead) {
                                val mir = RevMirrorEngine.syncTree(File(sourcePath), payloadMirrorDir, excludeCache = cfg.foldersSkipCache, dryRun = false)
                                changedCount = mir.copiedFiles
                                unchangedCount = mir.skippedUnchanged
                            } else {
                                val resolvedSource = RevPathResolver.resolvePrivilegedPath(sourcePath, userId = 0, isRooted = (backend == RevDaemonClient.Backend.ROOT))
                                val daemonRes = RevDaemonClient.syncDaemonMirror(
                                    context = env.appContext,
                                    backend = backend!!,
                                    sourceDir = resolvedSource,
                                    mirrorDir = payloadMirrorDir.absolutePath,
                                    excludeCache = cfg.foldersSkipCache,
                                    deleteExtraneous = true,
                                    dryRun = false
                                )
                                if (!daemonRes.optBoolean("ok", false)) error(daemonRes.optString("message", "Mirror folder backup failed"))
                                changedCount = daemonRes.optInt("copiedFiles", 0)
                                unchangedCount = daemonRes.optInt("skippedUnchanged", 0)
                            }
                        }
                        if (syncOk.isFailure) {
                            runCatching { outDir.deleteRecursively() }
                            throw syncOk.exceptionOrNull()!!
                        }
                        val size = store.calculateDirectorySize(payloadMirrorDir)
                        val committed = store.unifiedStore.commitBackup(
                            dir = outDir,
                            manifest = UnifiedManifest(
                                backupId = outDir.name,
                                ref = outDir.absolutePath,
                                kind = BackupKind.FOLDER,
                                scopeId = folderId,
                                title = displayName,
                                createdAt = createdAt,
                                createdAtMs = nowMs,
                                mode = "mirror",
                                compression = "mirror",
                                encrypted = false,
                                sizeBytes = size,
                                parts = listOf(
                                    UnifiedBackupPart(
                                        partId = "folder_mirror",
                                        sizeBytes = size,
                                        status = PartStatus.SUCCESS,
                                        durationMs = System.currentTimeMillis() - startMs,
                                        mirrorDir = payloadMirrorDir.absolutePath,
                                        sourcePath = sourcePath
                                    )
                                ),
                                folderMeta = UnifiedFolderMeta(
                                    folderId = folderId,
                                    displayName = displayName,
                                    sourcePath = sourcePath,
                                    backupType = FolderBackupType.BASE,
                                    baseBackupId = outDir.name,
                                    baseRef = outDir.absolutePath,
                                    changedCount = changedCount,
                                    unchangedSkipped = unchangedCount,
                                    includeHidden = cfg.foldersIncludeHidden,
                                    skipCache = cfg.foldersSkipCache,
                                    preserveTimestamps = cfg.foldersPreserveTimestamps,
                                    engine = "revcore-mirror"
                                )
                            )
                        )
                        committed.toPathBackupRecord()
                    }
                }

                mode.equals("incremental", ignoreCase = true) && canDirectRead -> runCatching {
                    val inc = RevFolderIncrementalEngine.createUnifiedIncrementalBackup(
                        sourceDir = srcFile,
                        unifiedStore = store.unifiedStore,
                        passphrase = effectivePass,
                        candidatePassphrases = store.resolveCandidatePasswords(folderId, effectivePass),
                        compression = effectiveCompression,
                        includeHidden = cfg.foldersIncludeHidden,
                        excludeCache = cfg.foldersSkipCache,
                        preserveTimestamps = cfg.foldersPreserveTimestamps
                    ) { pct, item ->
                        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = "incremental", item = item))
                    }
                    incrementalNoChanges = inc.noChanges
                    inc.manifest?.toPathBackupRecord() ?: PathBackupRecord(
                        ref = inc.outDir.absolutePath,
                        sourcePath = sourcePath,
                        createdAt = store.nowIso(),
                        sizeBytes = inc.archiveFile?.length() ?: 0L,
                        encrypted = effectivePass.isNotBlank(),
                        compression = RevArchiveEngine.resolveCodecName(effectiveCompression),
                        mode = if (inc.isDelta) "incremental" else "base",
                        chainId = inc.baseRef
                    )
                }

                backend != null && !canDirectRead -> runCatching {
                    val outDir = store.unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId)
                    val enc = effectivePass.isNotBlank()
                    val codec = RevArchiveEngine.resolveCodecName(effectiveCompression)
                    val ext = RevArchiveEngine.archiveExtensionForCodec(codec, enc)
                    val archiveFile = File(outDir, "path.$ext")
                    val resolvedSource = RevPathResolver.resolvePrivilegedPath(sourcePath, userId = 0, isRooted = (backend == RevDaemonClient.Backend.ROOT))
                    val daemonRes = RevDaemonClient.packDirectory(
                        context = env.appContext,
                        backend = backend,
                        sourceDir = resolvedSource,
                        outArchivePath = archiveFile.absolutePath,
                        excludeCache = cfg.foldersSkipCache,
                        passphrase = effectivePass,
                        codecSpec = effectiveCompression
                    )
                    if (!daemonRes.optBoolean("ok", false)) {
                        runCatching { outDir.deleteRecursively() }
                        error(daemonRes.optString("message", "RevCore folder archive failed"))
                    }
                    RevRecoveryKit.writeRecoveryKit(outDir, displayName, codec, encrypted = enc)
                    val nowMs = System.currentTimeMillis()
                    val createdAt = UnifiedManifestCodec.formatMsToIso(nowMs)
                    val sha = daemonRes.optString("sha256", "").ifBlank { store.sha256Public(archiveFile) }
                    val committed = store.unifiedStore.commitBackup(
                        dir = outDir,
                        manifest = UnifiedManifest(
                            backupId = outDir.name,
                            ref = outDir.absolutePath,
                            kind = BackupKind.FOLDER,
                            scopeId = folderId,
                            title = displayName,
                            createdAt = createdAt,
                            createdAtMs = nowMs,
                            mode = "base",
                            compression = codec,
                            encrypted = enc,
                            sizeBytes = archiveFile.length(),
                            parts = listOf(
                                UnifiedBackupPart(
                                    partId = "folder_payload",
                                    archiveFile = archiveFile.name,
                                    sha256 = sha,
                                    sizeBytes = archiveFile.length(),
                                    status = PartStatus.SUCCESS,
                                    durationMs = System.currentTimeMillis() - startMs,
                                    sourcePath = sourcePath
                                )
                            ),
                            folderMeta = UnifiedFolderMeta(
                                folderId = folderId,
                                displayName = displayName,
                                sourcePath = sourcePath,
                                backupType = FolderBackupType.BASE,
                                baseBackupId = outDir.name,
                                baseRef = outDir.absolutePath,
                                includeHidden = cfg.foldersIncludeHidden,
                                skipCache = cfg.foldersSkipCache,
                                preserveTimestamps = cfg.foldersPreserveTimestamps,
                                engine = "revcore-path"
                            )
                        ),
                        passphrase = if (enc) effectivePass else ""
                    )
                    committed.toPathBackupRecord()
                }

                else -> browser.backupPath(
                    sourcePath = sourcePath,
                    passphrase = effectivePass,
                    includeHidden = cfg.foldersIncludeHidden,
                    skipCache = cfg.foldersSkipCache,
                    preserveTimestamps = cfg.foldersPreserveTimestamps,
                    compression = effectiveCompression
                ) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
                }
            }
            res.onSuccess { rec ->
                val uploadTarget = if (incrementalNoChanges) {
                    null
                } else {
                    cloudCoordinator.resolveUploadDestination(destId, cfg.autoCloudUpload, cfg.autoCloudWifiOnly)
                }
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                val elapsedMs = System.currentTimeMillis() - startMs
                val timing = rec.timingSpans.ifEmpty { mapOf("folder_backup" to elapsedMs) }
                val parts = rec.partResults.ifEmpty {
                    listOf(
                        PartOutcome(
                            partId = "folder_payload",
                            label = displayName,
                            status = if (incrementalNoChanges) PartOutcomeStatus.SKIPPED else PartOutcomeStatus.SUCCESS,
                            bytesProcessed = if (incrementalNoChanges) 0L else rec.sizeBytes,
                            durationMs = elapsedMs
                        )
                    )
                }
                val finalPhase = when {
                    incrementalNoChanges -> "no_changes"
                    rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES -> "completed_with_issues"
                    else -> "verified"
                }
                val summaryText = if (incrementalNoChanges) {
                    "No changes detected since last backup (${rec.sourcePath})"
                } else {
                    "${rec.sourcePath}$cloudNote"
                }
                store.appendAudit("path-backup", sourcePath, rec.runStatus.name, summaryText, "ERR_NONE", timing)
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "path-backup", percent = 100,
                        phase = finalPhase, done = true, ok = rec.runStatus != OperationRunStatus.FAILED,
                        runStatus = rec.runStatus,
                        partResults = parts,
                        timingSpans = timing,
                        summaryDetail = summaryText
                    )
                )
                tracker.emitMessage(
                    if (incrementalNoChanges) "No changes detected in $displayName"
                    else "Backed up $displayName$cloudNote"
                )
                onRefreshVault()
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val friendly = FriendlyErrorTranslator.humanize("ERR_PATH_BACKUP", err.message.orEmpty())
                store.appendAudit("path-backup", sourcePath, "FAILED", friendly, "ERR_PATH_BACKUP")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "path-backup", percent = 100,
                        phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_PATH_BACKUP",
                        errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
        }
        return opid
    }

    fun startPathRestore(
        ref: String,
        password: String,
        customTargetPath: String = "",
        strategy: FolderRestoreStrategy = FolderRestoreStrategy.OVERWRITE
    ): String {
        val opid = "prest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "path-restore", "path-restore", customTargetPath.ifBlank { ref }) {
            val startMs = System.currentTimeMillis()
            val refDir = File(ref)
            val backend = resolveActiveDaemonBackend()
            val unifiedMf = store.unifiedStore.inspectBackupWithStoredKeys(refDir, BackupKind.FOLDER, password)
            val scopeKey = unifiedMf?.scopeId.orEmpty().ifBlank { "folder" }
            val candidatePasses = store.resolveCandidatePasswords(scopeKey, password)
            val primaryPass = candidatePasses.firstOrNull().orEmpty()
            val mfFile = File(ref, "manifest.json")
            val rawMfObj = runCatching { if (mfFile.exists()) JSONObject(mfFile.readText()) else null }.getOrNull()
            val unsealedPair = rawMfObj?.let { raw ->
                runCatching {
                    RevPasswordKeyring.unsealManifestWithFallback(refDir, raw, primaryPass, candidatePasses.drop(1), strict = false)
                }.getOrNull()
            }
            val mfObj = unsealedPair?.manifest ?: rawMfObj
            val matchedPass = unsealedPair?.matchedPassphrase?.ifBlank { primaryPass } ?: primaryPass
            // Never try to decrypt a backup that was saved without encryption.
            val effectivePass = if (unifiedMf != null && !unifiedMf.encrypted) "" else matchedPass
            val hasSafUri = unifiedMf?.folderMeta?.safTreeUri.orEmpty().isNotBlank() ||
                mfObj?.optString("saf_tree_uri", "").orEmpty().isNotBlank()
            val engineKind = unifiedMf?.folderMeta?.engine.orEmpty().ifBlank {
                mfObj?.optString("engine", "").orEmpty()
            }
            val origSrcPath = unifiedMf?.folderMeta?.sourcePath.orEmpty().ifBlank {
                mfObj?.optString("source_path", "").orEmpty()
            }
            val srcPath = customTargetPath.ifBlank { origSrcPath }
            val primaryPart = unifiedMf?.parts?.firstOrNull()
            val cleanSync = strategy == FolderRestoreStrategy.CLEAN_SYNC
            val skipExisting = strategy == FolderRestoreStrategy.MISSING_ONLY
            val res = when {
                hasSafUri -> phoneDataEngine.restoreSafFolderTree(ref, null, effectivePass, strategy) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                }
                engineKind == "revcore-incremental" -> runCatching {
                    val validation = RevFolderIncrementalEngine.validateChain(refDir, effectivePass, candidatePasses)
                    if (!validation.valid) {
                        error("ERR_CHAIN_INVALID: ${validation.message}")
                    }
                    val dstDir = File(srcPath)
                    val count = RevFolderIncrementalEngine.restoreIncrementalChain(
                        ref = ref,
                        targetDir = dstDir,
                        passphrase = effectivePass,
                        strategy = strategy,
                        candidatePassphrases = candidatePasses
                    ) { pct, item ->
                        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = "restoring", item = item))
                    }
                    "Restored incremental folder chain (${validation.chain.size} steps, $count entries, ${strategy.apiKey}) to $srcPath"
                }
                engineKind == "revcore-snapshot" -> runCatching {
                    val repoDir = primaryPart?.snapshotRepo.orEmpty().ifBlank { mfObj?.optString("snapshot_repo").orEmpty() }
                    val snapId = primaryPart?.snapshotId.orEmpty().ifBlank { mfObj?.optString("snapshot_id").orEmpty() }
                    val sampleChunk = File(repoDir, "chunks").listFiles()
                        ?.firstOrNull { it.isFile && RevVaultCrypto.isEncryptedContainer(it) }
                    val passForSnap = if (sampleChunk != null) {
                        RevPasswordKeyring.resolveWorkingPassphrase(sampleChunk, candidatePasses)?.first ?: effectivePass
                    } else effectivePass
                    val dstFile = File(srcPath)
                    if (dstFile.canWrite() || (dstFile.parentFile?.canWrite() == true)) {
                        val count = RevSnapshotEngine.restoreSnapshot(
                            repoDir = File(repoDir),
                            snapshotId = snapId,
                            targetDir = dstFile,
                            passphrase = passForSnap,
                            cleanRestore = cleanSync,
                            skipExisting = skipExisting
                        )
                        "Restored snapshot ($count entries, ${strategy.apiKey}) to $srcPath"
                    } else if (backend != null) {
                        val resolvedTarget = RevPathResolver.resolvePrivilegedPath(srcPath, userId = 0, isRooted = (backend == RevDaemonClient.Backend.ROOT))
                        val d = RevDaemonClient.restoreDaemonSnapshot(
                            env.appContext, backend, repoDir, snapId, resolvedTarget, -1, -1, false, cleanSync, passForSnap
                        )
                        if (!d.optBoolean("ok", false)) error(d.optString("message", "Snapshot restore failed"))
                        "Restored snapshot (${d.optInt("entries")} entries) to $srcPath"
                    } else {
                        error("Cannot write to $srcPath without Shizuku or Root")
                    }
                }
                engineKind == "revcore-mirror" -> runCatching {
                    val mirrorDir = File(primaryPart?.mirrorDir.orEmpty().ifBlank { ref })
                    val dstFile = File(srcPath)
                    if (dstFile.canWrite() || (dstFile.parentFile?.canWrite() == true)) {
                        val stats = RevMirrorEngine.syncTree(
                            sourceDir = mirrorDir,
                            mirrorDir = dstFile,
                            excludeGlobs = listOf("manifest.json"),
                            deleteExtraneous = cleanSync,
                            skipExisting = skipExisting
                        )
                        "Restored mirror (${stats.copiedFiles} copied, ${stats.skippedUnchanged} unchanged, ${strategy.apiKey}) to $srcPath"
                    } else if (backend != null) {
                        val resolvedTarget = RevPathResolver.resolvePrivilegedPath(srcPath, userId = 0, isRooted = (backend == RevDaemonClient.Backend.ROOT))
                        val d = RevDaemonClient.syncDaemonMirror(
                            env.appContext, backend, mirrorDir.absolutePath, resolvedTarget,
                            excludeGlobs = listOf("manifest.json"), deleteExtraneous = cleanSync, restoreSelinux = false
                        )
                        if (!d.optBoolean("ok", false)) error(d.optString("message", "Mirror restore failed"))
                        "Restored mirror (${d.optInt("copiedFiles")} files) to $srcPath"
                    } else {
                        error("Cannot write to $srcPath without Shizuku or Root")
                    }
                }
                engineKind == "revcore-path" && backend != null -> runCatching {
                    val archName = primaryPart?.archiveFile.orEmpty().ifBlank {
                        mfObj?.optString("archive_file", "path.tar.zst").orEmpty()
                    }
                    val enc = unifiedMf?.encrypted ?: (mfObj?.optBoolean("encrypted", false) == true)
                    val archFile = File(ref, archName)
                    val passForUnpack = if (enc || RevVaultCrypto.isEncryptedContainer(archFile)) {
                        RevPasswordKeyring.resolveWorkingPassphrase(archFile, candidatePasses)?.first ?: effectivePass
                    } else ""
                    val isRootBackend = (backend == RevDaemonClient.Backend.ROOT)
                    val resolvedTarget = RevPathResolver.resolvePrivilegedPath(srcPath, userId = 0, isRooted = isRootBackend)
                    val d = if (archFile.exists() && archFile.canRead()) {
                        val reqJson = JSONObject()
                            .put("passphrase", passForUnpack)
                            .put("cleanRestore", cleanSync)
                            .put("skipExisting", skipExisting)
                            .put(
                                "targets",
                                JSONArray().put(
                                    JSONObject()
                                        .put("archivePrefix", "")
                                        .put("targetDir", resolvedTarget)
                                        .put("targetUid", -1)
                                        .put("targetGid", -1)
                                        .put("restoreSelinux", false)
                                        .put("requireExplicitOwnership", false)
                                )
                            )
                            .toString()
                        ParcelFileDescriptor.open(archFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                            RevDaemonClient.unpackArchiveFromFd(env.appContext, backend, pfd, reqJson) { pct, phase, item, _, _ ->
                                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                            }
                        }
                    } else {
                        val resolvedArc = RevPathResolver.resolvePrivilegedPath(archFile.absolutePath, userId = 0, isRooted = isRootBackend)
                        RevDaemonClient.unpackDirectory(env.appContext, backend, resolvedArc, resolvedTarget, passForUnpack)
                    }
                    if (!d.optBoolean("ok", false)) error(d.optString("message", "RevCore folder restore failed"))
                    "Restored folder to $srcPath (${strategy.apiKey})"
                }
                else -> browser.restorePathBackup(ref, effectivePass, customTargetPath, strategy) { pct, phase, item ->
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
                }
            }
            res.onSuccess { msg ->
                val elapsedMs = System.currentTimeMillis() - startMs
                val timing = mapOf("folder_restore" to elapsedMs)
                store.appendAudit("path-restore", srcPath.ifBlank { ref }, "SUCCESS", msg, "ERR_NONE", timing)
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "path-restore", percent = 100,
                        phase = "restored", done = true, ok = true,
                        runStatus = OperationRunStatus.SUCCESS,
                        partResults = listOf(PartOutcome("folder_restore", "Folder Restore", PartOutcomeStatus.SUCCESS, durationMs = elapsedMs)),
                        timingSpans = timing,
                        summaryDetail = msg
                    )
                )
                tracker.emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                val friendly = FriendlyErrorTranslator.humanize("ERR_PATH_RESTORE", err.message.orEmpty())
                store.appendAudit("path-restore", srcPath.ifBlank { ref }, "FAILED", friendly, "ERR_PATH_RESTORE")
                tracker.upsertOp(
                    OperationProgress(
                        opid = opid, title = title, type = "path-restore", percent = 100,
                        phase = "failed", done = true, ok = false,
                        runStatus = OperationRunStatus.FAILED,
                        errorCode = "ERR_PATH_RESTORE",
                        errorMessage = friendly
                    )
                )
                tracker.emitMessage(friendly)
            }
        }
        return opid
    }

    fun startSafPathBackup(treeUri: Uri, password: String, destId: String = "local"): String {
        val opid = "safbk-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Backup"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 8, phase = "scanning"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "path-backup", "saf-backup", treeUri.toString()) {
            val cfg = store.readConfig()
            val hostPrefs = runCatching { env.readHostPrefs() }.getOrDefault(com.revbackup.core.api.PhoneDataEnginePrefs())
            val effectivePass = if (password.isNotBlank()) {
                password
            } else if (cfg.foldersEncrypt && hostPrefs.foldersEncrypt) {
                store.readGlobalPassphrase()
            } else {
                ""
            }
            val res = phoneDataEngine.backupSafFolderTree(
                treeUri = treeUri,
                passphrase = effectivePass,
                includeHidden = cfg.foldersIncludeHidden,
                skipCache = cfg.foldersSkipCache,
                preserveTimestamps = cfg.foldersPreserveTimestamps,
                compression = cfg.folderCompression
            ) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                val uploadTarget = cloudCoordinator.resolveUploadDestination(destId, cfg.autoCloudUpload, cfg.autoCloudWifiOnly)
                var cloudNote = ""
                if (uploadTarget != null) {
                    tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 92, phase = "uploading", item = uploadTarget.first.name))
                    val upRes = cloudCoordinator.uploadDirToDestination(uploadTarget.first, uploadTarget.second, "_paths", File(rec.ref))
                    if (upRes.isSuccess) cloudNote = " & synced to ${uploadTarget.first.name}"
                }
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "verified", done = true, ok = true, runStatus = OperationRunStatus.SUCCESS, summaryDetail = "${rec.sourcePath}$cloudNote"))
                tracker.emitMessage("Backed up ${rec.sourcePath}$cloudNote")
                onRefreshVault()
            }.onFailure { err ->
                if (err is CancellationException) throw err
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-backup", percent = 100, phase = "failed", done = true, ok = false, runStatus = OperationRunStatus.FAILED, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "Folder backup failed")
            }
        }
        return opid
    }

    fun startSafPathRestore(
        ref: String,
        targetTreeUri: Uri?,
        password: String,
        strategy: FolderRestoreStrategy = FolderRestoreStrategy.OVERWRITE
    ): String {
        val opid = "safrest-${UUID.randomUUID().toString().take(8)}"
        val title = "Folder Restore (SAF)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 10))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "path-restore", "saf-restore", ref) {
            val refDir = File(ref)
            val unifiedMf = store.unifiedStore.inspectBackupWithStoredKeys(refDir, BackupKind.FOLDER, password)
            val scopeKey = unifiedMf?.scopeId.orEmpty().ifBlank { "folder" }
            val candidates = store.resolveCandidatePasswords(scopeKey, password)
            val arcFile = unifiedMf?.parts?.firstOrNull { it.archiveFile.isNotBlank() }
                ?.let { File(refDir, it.archiveFile) }
                ?: File(refDir, "path.zip.rvb2")
            val resolvedPass = if (unifiedMf != null && !unifiedMf.encrypted && !RevVaultCrypto.isEncryptedContainer(arcFile)) {
                ""
            } else if (arcFile.exists() && RevVaultCrypto.isEncryptedContainer(arcFile)) {
                RevPasswordKeyring.resolveWorkingPassphrase(arcFile, candidates)?.first
                    ?: password.ifBlank { candidates.firstOrNull().orEmpty() }
            } else {
                password.ifBlank { candidates.firstOrNull().orEmpty() }
            }
            val res = phoneDataEngine.restoreSafFolderTree(ref, targetTreeUri, resolvedPass, strategy) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "restored", done = true, ok = true, runStatus = OperationRunStatus.SUCCESS, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "path-restore", percent = 100, phase = "failed", done = true, ok = false, runStatus = OperationRunStatus.FAILED, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "SAF folder restore failed")
            }
        }
        return opid
    }

    fun startAdbBackup(paths: List<String>, compression: String, encrypt: Boolean, password: String): String {
        if (!isRooted) {
            tracker.emitMessage("Backing up /data/adb requires root access.")
            return ""
        }
        val opid = "adbbk-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Backup (${paths.size} paths)"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 10, phase = "archiving"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "adb-backup", "adb-backup", "/data/adb") {
            val res = systemManager.backupAdbPaths(paths, encrypt, password) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { rec ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 100, phase = "verified", done = true, ok = true, runStatus = OperationRunStatus.SUCCESS, summaryDetail = "Saved ${rec.paths.size} paths (${RevVaultStore.formatBytes(rec.sizeBytes)})"))
                tracker.emitMessage("Backed up ${rec.paths.size} /data/adb paths")
                onRefreshVault()
            }.onFailure { err ->
                if (err is CancellationException) throw err
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-backup", percent = 100, phase = "failed", done = true, ok = false, runStatus = OperationRunStatus.FAILED, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "/data/adb backup failed")
            }
        }
        return opid
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String): String {
        if (!isRooted) {
            tracker.emitMessage("Restoring /data/adb requires root access.")
            return ""
        }
        val opid = "adbrest-${UUID.randomUUID().toString().take(8)}"
        val title = "/data/adb Restore"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 15, phase = "restoring"))
        tracker.notifyForegroundStart(title)
        launchTrackedOp(opid, title, "adb-restore", "adb-restore", ref) {
            val res = systemManager.restoreAdbPaths(ref, paths, password) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "restored", done = true, ok = true, runStatus = OperationRunStatus.SUCCESS, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "adb-restore", percent = 100, phase = "failed", done = true, ok = false, runStatus = OperationRunStatus.FAILED, errorMessage = err.message.orEmpty()))
                tracker.emitMessage(err.message ?: "/data/adb restore failed")
            }
        }
        return opid
    }
}
