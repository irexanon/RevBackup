package com.revbackup.core.engine

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupMode
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.RevPathResolver
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.*
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Privileged Root & Shizuku backup/restore pipeline powered by RevCore daemon + [UnifiedBackupStore].
 *
 * Features:
 * - Full archives (TAR + Zstd + Argon2id/AES-256-GCM), deduplicated Snapshots,
 *   and 1:1 delta Mirrors across private CE/DE data and External/OBB/Media folders.
 * - Per-part failure isolation: keeps APK-only backups (`RunStatus.COMPLETED_WITH_ISSUES`) if DATA fails.
 * - Change detection (`hasAppChangedSinceBackup`) using APK versionCode/mtime + `.scan_marker` `find -newer`.
 * - Pre-restore installed + hidden-package verification and current UID/GID lookup + SELinux restorecon.
 */
class RevPrivilegedAppEngine(
    private val store: RevVaultStore,
    private val appEngine: RevAppBackupEngine
) {
    private val context: Context get() = store.context
    private val unified: UnifiedBackupStore get() = store.unifiedStore
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)

    data class RestoreExecutionOutcome(
        val summary: String,
        val partResults: List<PartOutcome>,
        val runStatus: OperationRunStatus,
        val timingSpans: Map<String, Long> = emptyMap()
    )

    private fun privilegeModeForBackend(backend: RevDaemonClient.Backend): PrivilegeMode =
        if (backend == RevDaemonClient.Backend.ROOT) PrivilegeMode.ROOT else PrivilegeMode.SHIZUKU

    /**
     * Checks whether an installed app has changed since its last backup (APK version/splits/libs OR
     * private data modified newer than `.scan_marker`). Used by Quick Action 103 ("Backup updated").
     */
    suspend fun hasAppChangedSinceBackup(
        app: AppEntry,
        latestBackup: BackupRecord?,
        userId: Int = 0,
        backend: RevDaemonClient.Backend? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (latestBackup == null) return@withContext true
        if (app.versionCode > latestBackup.versionCode && latestBackup.versionCode > 0L) {
            return@withContext true
        }
        val latestMs = UnifiedManifestCodec.parseIsoToMs(latestBackup.createdAt)
        val apkMtime = File(app.sourceDir).takeIf { it.exists() }?.lastModified() ?: 0L
        if (latestMs > 0L && apkMtime > latestMs) return@withContext true
        if (latestMs > 0L && app.splitSourceDirs.any { File(it).takeIf(File::exists)?.lastModified()?.let { m -> m > latestMs } == true }) {
            return@withContext true
        }
        if (backend == RevDaemonClient.Backend.ROOT) {
            val marker = File(unified.scopeRoot(BackupKind.APP, app.packageName), ".scan_marker")
            if (!marker.exists()) return@withContext true
            val ceDir = "/data/user/$userId/${app.packageName}"
            val res = RootShell.execRoot(
                "find ${RootShell.shellSingleQuote(ceDir)} -maxdepth 4 -newer ${RootShell.shellSingleQuote(marker.absolutePath)} ! -path '*/cache*' ! -path '*/code_cache*' -print -quit 2>/dev/null || true",
                timeoutSec = 6
            )
            if (res.stdout.isNotBlank()) return@withContext true
        }
        false
    }

    suspend fun backupAppWithRevCore(
        app: AppEntry,
        request: BackupRequest,
        backend: RevDaemonClient.Backend,
        systemManager: RevSystemManager? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = app.packageName,
            activeMode = privilegeModeForBackend(backend),
            selfPackage = context.packageName
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        val cfg = store.readConfig()
        val includeGlobs = request.includeGlobs.ifEmpty { cfg.appIncludeGlobs[app.packageName].orEmpty() }
        val excludeGlobs = request.excludeGlobs.ifEmpty { cfg.appExcludeGlobs[app.packageName].orEmpty() }
        val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
        val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
        val partLimits = request.perPartSizeLimits ?: cfg.perPartSizeLimits
        val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
        val encryptData = request.encryptData && effectivePass.isNotBlank()

        var skipDataForLimit = false
        if (backend == RevDaemonClient.Backend.ROOT &&
            (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items)
        ) {
            val dataLimitMb = partLimits.dataMb
            if (maxSizeMb > 0 || dataLimitMb > 0) {
                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""
                val dataBytes =
                    (if (cePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, cePath) else 0L) +
                        (if (dePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, dePath) else 0L)
                val estBytes = app.apkSizeBytes + dataBytes
                if (maxSizeMb > 0 && estBytes > maxSizeMb.toLong() * 1024L * 1024L) {
                    return@withContext Result.failure(
                        IllegalStateException("ERR_SIZE_LIMIT: ${app.packageName} exceeds max size limit (${RevVaultStore.formatBytes(estBytes)} > $maxSizeMb MiB)")
                    )
                }
                if (dataLimitMb > 0 && dataBytes > dataLimitMb.toLong() * 1024L * 1024L) {
                    skipDataForLimit = true
                }
            }
        }

        val scopeDir = unified.scopeRoot(BackupKind.APP, app.packageName)

        if (request.dryRun) {
            val baseDry = appEngine.backupAppApk(app, request, onProgress).getOrElse { return@withContext Result.failure(it) }
            if (request.mode == BackupMode.SNAPSHOT && backend == RevDaemonClient.Backend.ROOT && BackupItemType.DATA in request.items) {
                val repoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}")
                val snapDry = RevDaemonClient.createDaemonSnapshot(
                    context = context,
                    backend = backend,
                    sourceDir = "/data/user/${request.userId}/${app.packageName}",
                    repoDir = repoDir.absolutePath,
                    excludeCache = excludeCache,
                    includeGlobs = includeGlobs,
                    excludeGlobs = excludeGlobs,
                    passphrase = if (encryptData) effectivePass else "",
                    dryRun = true
                )
                val note = "Dry run snapshot: ${snapDry.optInt("filesProcessed")} files (${snapDry.optInt("reusedChunks")} reused chunks)"
                return@withContext Result.success(baseDry.copy(mode = "dry-run", note = note))
            }
            if (request.mode == BackupMode.MIRROR && backend == RevDaemonClient.Backend.ROOT && BackupItemType.DATA in request.items) {
                val mirrorDir = File(scopeDir, "mirror_latest/ce")
                val mirDry = RevDaemonClient.syncDaemonMirror(
                    context = context,
                    backend = backend,
                    sourceDir = "/data/user/${request.userId}/${app.packageName}",
                    mirrorDir = mirrorDir.absolutePath,
                    excludeCache = excludeCache,
                    includeGlobs = includeGlobs,
                    excludeGlobs = excludeGlobs,
                    deleteExtraneous = true,
                    dryRun = true
                )
                val note = "Dry run mirror: ${mirDry.optInt("copiedFiles")} to sync, ${mirDry.optInt("skippedUnchanged")} unchanged, ${mirDry.optInt("deletedFiles")} prune"
                return@withContext Result.success(baseDry.copy(mode = "dry-run", note = note))
            }
            return@withContext Result.success(baseDry)
        }

        val baseResult = appEngine.backupAppApk(
            app = app,
            request = request,
            sealMetadata = false,
            skipExternalParts = true
        ) { pct, phase, item ->
            onProgress((pct * 45) / 100, phase, item)
        }
        val baseRecord = baseResult.getOrElse { return@withContext Result.failure(it) }

        runCatching {
            val backupDir = File(baseRecord.ref)
            val existingUnified = unified.inspectBackup(baseRecord.ref, effectivePass)
            val manifestFile = File(backupDir, "manifest.json")
            val rawManifest = runCatching { JSONObject(manifestFile.readText()) }.getOrDefault(JSONObject())
            val partsList = (existingUnified?.parts ?: emptyList()).toMutableList()
            val itemsMeta = rawManifest.optJSONArray("items_meta") ?: JSONArray()
            val existingTypes = partsList.filter { it.status == PartStatus.SUCCESS }.map { it.partId }.toMutableSet()

            fun recordPart(part: UnifiedBackupPart) {
                partsList.removeAll { it.partId == part.partId }
                partsList.add(part)
                if (part.status == PartStatus.SUCCESS) {
                    existingTypes.add(part.partId)
                    itemsMeta.put(JSONObject().apply {
                        put("type", part.partId)
                        put("part_id", part.partId)
                        put("archive", part.archiveFile)
                        put("sha256", part.sha256)
                        put("size", part.sizeBytes)
                        put("status", part.status.wireName)
                        if (part.sourcePath.isNotBlank()) put("source_path", part.sourcePath)
                        if (part.snapshotId.isNotBlank()) put("snapshot_id", part.snapshotId)
                        if (part.snapshotRepo.isNotBlank()) put("snapshot_repo", part.snapshotRepo)
                        if (part.mirrorDir.isNotBlank()) put("mirror_dir", part.mirrorDir)
                        put("daemon", when {
                            part.snapshotId.isNotBlank() -> "revcore-snapshot"
                            part.mirrorDir.isNotBlank() -> "revcore-mirror"
                            else -> "revcore"
                        })
                    })
                }
            }

            var totalSize = baseRecord.sizeBytes
            val wantsPrivateData = (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items) &&
                backend == RevDaemonClient.Backend.ROOT

            if (wantsPrivateData && skipDataForLimit) {
                if (BackupItemType.DATA in request.items) {
                    recordPart(UnifiedBackupPart("data", status = PartStatus.SKIPPED, errorCode = "ERR_PART_SIZE_LIMIT", errorMessage = "Skipped: app data exceeds ${partLimits.dataMb} MiB limit"))
                }
                if (BackupItemType.DATA_DE in request.items) {
                    recordPart(UnifiedBackupPart("data_de", status = PartStatus.SKIPPED, errorCode = "ERR_PART_SIZE_LIMIT", errorMessage = "Skipped: DE data exceeds ${partLimits.dataMb} MiB limit"))
                }
            } else if (wantsPrivateData) {
                onProgress(60, "stopping", app.packageName)
                RevDaemonClient.forceStop(context, backend, app.packageName)
                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""

                when (request.mode) {
                    BackupMode.SNAPSHOT -> {
                        val repoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}")
                        if (cePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val snapRes = RevDaemonClient.createDaemonSnapshot(
                                context = context,
                                backend = backend,
                                sourceDir = cePath,
                                repoDir = repoDir.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                passphrase = if (encryptData) effectivePass else "",
                                dryRun = false
                            ) { pct, _, item, _, _ ->
                                onProgress(62 + (pct * 18) / 100, "snapshot-ce", item)
                            }
                            val dt = System.currentTimeMillis() - t0
                            if (snapRes.optBoolean("ok", false)) {
                                val bytes = snapRes.optLong("bytes", 0L)
                                totalSize += bytes
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        sizeBytes = bytes,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        snapshotId = snapRes.optString("snapshotId"),
                                        snapshotRepo = repoDir.absolutePath,
                                        sourcePath = cePath
                                    )
                                )
                            } else {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        status = PartStatus.FAILED,
                                        errorCode = snapRes.optString("code", "ERR_SNAPSHOT_CE"),
                                        errorMessage = snapRes.optString("message", "Snapshot CE backup failed"),
                                        durationMs = dt,
                                        sourcePath = cePath
                                    )
                                )
                            }
                        }
                        if (dePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val deRepoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}_de")
                            val deSnap = RevDaemonClient.createDaemonSnapshot(
                                context = context,
                                backend = backend,
                                sourceDir = dePath,
                                repoDir = deRepoDir.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                passphrase = if (encryptData) effectivePass else "",
                                dryRun = false
                            )
                            val dt = System.currentTimeMillis() - t0
                            if (deSnap.optBoolean("ok", false)) {
                                val bytes = deSnap.optLong("bytes", 0L)
                                totalSize += bytes
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        sizeBytes = bytes,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        snapshotId = deSnap.optString("snapshotId"),
                                        snapshotRepo = deRepoDir.absolutePath,
                                        sourcePath = dePath
                                    )
                                )
                            } else {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        status = PartStatus.FAILED,
                                        errorCode = deSnap.optString("code", "ERR_SNAPSHOT_DE"),
                                        errorMessage = deSnap.optString("message", "Snapshot DE backup failed"),
                                        durationMs = dt,
                                        sourcePath = dePath
                                    )
                                )
                            }
                        }
                    }

                    BackupMode.MIRROR -> {
                        val mirrorRoot = File(scopeDir, "mirror_latest")
                        if (cePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val ceMirror = File(mirrorRoot, "ce")
                            val res = RevDaemonClient.syncDaemonMirror(
                                context = context,
                                backend = backend,
                                sourceDir = cePath,
                                mirrorDir = ceMirror.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                deleteExtraneous = true,
                                dryRun = false,
                                restoreSelinux = false
                            )
                            val dt = System.currentTimeMillis() - t0
                            if (res.optBoolean("ok", false)) {
                                val mirBytes = store.calculateDirectorySize(ceMirror)
                                totalSize += mirBytes
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        sizeBytes = mirBytes,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        mirrorDir = ceMirror.absolutePath,
                                        sourcePath = cePath
                                    )
                                )
                            } else {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        status = PartStatus.FAILED,
                                        errorCode = res.optString("code", "ERR_MIRROR_CE"),
                                        errorMessage = res.optString("message", "Mirror CE sync failed"),
                                        durationMs = dt,
                                        sourcePath = cePath
                                    )
                                )
                            }
                        }
                        if (dePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val deMirror = File(mirrorRoot, "de")
                            val res = RevDaemonClient.syncDaemonMirror(
                                context = context,
                                backend = backend,
                                sourceDir = dePath,
                                mirrorDir = deMirror.absolutePath,
                                excludeCache = excludeCache,
                                includeGlobs = includeGlobs,
                                excludeGlobs = excludeGlobs,
                                deleteExtraneous = true,
                                dryRun = false,
                                restoreSelinux = false
                            )
                            val dt = System.currentTimeMillis() - t0
                            if (res.optBoolean("ok", false)) {
                                val mirBytes = store.calculateDirectorySize(deMirror)
                                totalSize += mirBytes
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        sizeBytes = mirBytes,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        mirrorDir = deMirror.absolutePath,
                                        sourcePath = dePath
                                    )
                                )
                            } else {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        status = PartStatus.FAILED,
                                        errorCode = res.optString("code", "ERR_MIRROR_DE"),
                                        errorMessage = res.optString("message", "Mirror DE sync failed"),
                                        durationMs = dt,
                                        sourcePath = dePath
                                    )
                                )
                            }
                        }
                    }

                    BackupMode.FULL -> {
                        val t0 = System.currentTimeMillis()
                        val freeNow = store.getStorageStats().first
                        val spaceCheck = if (freeNow > 2L * 1024L * 1024L * 1024L || freeNow <= 0L) {
                            Result.success(freeNow)
                        } else {
                            val ceBytesEst = if (cePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, cePath) else 0L
                            val deBytesEst = if (dePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, dePath) else 0L
                            store.checkFreeSpaceBytes(ceBytesEst + deBytesEst)
                        }
                        if (spaceCheck.isFailure) {
                            val errMsg = spaceCheck.exceptionOrNull()?.message ?: "ERR_LOW_SPACE: Low free space"
                            val dt = System.currentTimeMillis() - t0
                            if (BackupItemType.DATA in request.items) {
                                recordPart(UnifiedBackupPart("data", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = cePath))
                            }
                            if (BackupItemType.DATA_DE in request.items) {
                                recordPart(UnifiedBackupPart("data_de", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = dePath))
                            }
                        } else {
                        val dataExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                        val dataArchiveName = "data.$dataExt"
                        val dataArchiveFile = File(backupDir, dataArchiveName)

                        val daemonRes = RevDaemonClient.backupAppDataTree(
                            context = context,
                            backend = backend,
                            packageName = app.packageName,
                            sourceDataDir = cePath,
                            sourceDeDataDir = dePath,
                            outArchivePath = dataArchiveFile.absolutePath,
                            excludeCache = excludeCache,
                            passphrase = if (encryptData) effectivePass else "",
                            includeGlobs = includeGlobs,
                            excludeGlobs = excludeGlobs
                        ) { pct, _, item, _, _ ->
                            onProgress(50 + (pct * 35) / 100, "archiving-data", item)
                        }
                        val dt = System.currentTimeMillis() - t0
                        val daemonArchiveSize = daemonRes.optLong("archiveSize", -1L).let {
                            if (it > 0L) it else if (dataArchiveFile.exists()) dataArchiveFile.length() else 0L
                        }

                        if (daemonRes.optBoolean("ok", false) && daemonArchiveSize > 0L) {
                            val dataSize = daemonArchiveSize
                            totalSize += dataSize
                            val dataSha = daemonRes.optString("sha256", "").ifBlank {
                                if (dataArchiveFile.exists()) sha256OfFile(dataArchiveFile) else ""
                            }
                            if (BackupItemType.DATA in request.items && "data" !in existingTypes) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        archiveFile = dataArchiveName,
                                        sha256 = dataSha,
                                        sizeBytes = dataSize,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        sourcePath = cePath
                                    )
                                )
                            }
                            if (BackupItemType.DATA_DE in request.items && "data_de" !in existingTypes) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        archiveFile = dataArchiveName,
                                        sha256 = dataSha,
                                        sizeBytes = dataSize,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        sourcePath = dePath
                                    )
                                )
                            }
                        } else {
                            runCatching { dataArchiveFile.delete() }
                            val errCode = daemonRes.optString("code", "ERR_DATA_ARCHIVE")
                            val isEmptyData = daemonRes.optBoolean("empty", false) || errCode == "ERR_NOT_FOUND"
                            val partStatus = if (isEmptyData) PartStatus.SKIPPED else PartStatus.FAILED
                            val errMsg = if (isEmptyData) {
                                "No app data stored yet"
                            } else {
                                daemonRes.optString("message", "App data backup failed; APK-only backup kept")
                            }
                            if (BackupItemType.DATA in request.items) {
                                recordPart(UnifiedBackupPart("data", status = partStatus, errorCode = errCode, errorMessage = errMsg, durationMs = dt, sourcePath = cePath))
                            }
                            if (BackupItemType.DATA_DE in request.items) {
                                recordPart(UnifiedBackupPart("data_de", status = partStatus, errorCode = errCode, errorMessage = errMsg, durationMs = dt, sourcePath = dePath))
                            }
                        }
                        }
                    }
                }
            }

            // Capture Android/data, Android/obb, and Android/media via Shizuku or Root
            val extRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/sdcard"
            for ((itemType, subDir) in listOf(
                BackupItemType.EXTERNAL to "$extRoot/Android/data/${app.packageName}",
                BackupItemType.OBB to "$extRoot/Android/obb/${app.packageName}",
                BackupItemType.MEDIA to "$extRoot/Android/media/${app.packageName}"
            )) {
                if (itemType in request.items && itemType.apiKey !in existingTypes) {
                    val t0 = System.currentTimeMillis()
                    val extExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                    val extArchiveName = "${itemType.apiKey}.$extExt"
                    val extArchiveFile = File(backupDir, extArchiveName)
                    val resolvedSubDir = RevPathResolver.resolvePrivilegedPath(
                        rawPath = subDir,
                        userId = request.userId,
                        isRooted = (backend == RevDaemonClient.Backend.ROOT)
                    )
                    val partLimitMb = partLimits.limitMbForPart(itemType.apiKey)
                    if (partLimitMb > 0) {
                        val estPartBytes = RevDaemonClient.measurePathBytes(context, backend, resolvedSubDir)
                        if (estPartBytes > partLimitMb.toLong() * 1024L * 1024L) {
                            recordPart(
                                UnifiedBackupPart(
                                    partId = itemType.apiKey,
                                    status = PartStatus.SKIPPED,
                                    errorCode = "ERR_PART_SIZE_LIMIT",
                                    errorMessage = "Skipped: ${itemType.apiKey} (${RevVaultStore.formatBytes(estPartBytes)}) exceeds ${partLimitMb} MiB limit",
                                    durationMs = System.currentTimeMillis() - t0,
                                    sourcePath = subDir
                                )
                            )
                            continue
                        }
                    }
                    val freeExt = store.getStorageStats().first
                    val extSpace = if (freeExt > 2L * 1024L * 1024L * 1024L || freeExt <= 0L) {
                        Result.success(freeExt)
                    } else {
                        val estExtBytes = RevDaemonClient.measurePathBytes(context, backend, resolvedSubDir)
                        if (estExtBytes > 0L) store.checkFreeSpaceBytes(estExtBytes) else Result.success(0L)
                    }
                    if (extSpace.isFailure) {
                        recordPart(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                status = PartStatus.FAILED,
                                errorCode = "ERR_LOW_SPACE",
                                errorMessage = extSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                                durationMs = System.currentTimeMillis() - t0,
                                sourcePath = subDir
                            )
                        )
                        continue
                    }
                    val extRes = RevDaemonClient.backupAppDataTree(
                        context = context,
                        backend = backend,
                        packageName = app.packageName,
                        sourceDataDir = resolvedSubDir,
                        sourceDeDataDir = "",
                        outArchivePath = extArchiveFile.absolutePath,
                        excludeCache = excludeCache,
                        passphrase = if (encryptData) effectivePass else "",
                        includeGlobs = includeGlobs,
                        excludeGlobs = excludeGlobs
                    )
                    val dt = System.currentTimeMillis() - t0
                    val extArchiveSize = extRes.optLong("archiveSize", -1L).let {
                        if (it > 0L) it else if (extArchiveFile.exists()) extArchiveFile.length() else 0L
                    }
                    if (extRes.optBoolean("ok", false) && !extRes.optBoolean("empty", false) && extArchiveSize > 0L) {
                        totalSize += extArchiveSize
                        val extSha = extRes.optString("sha256", "").ifBlank {
                            if (extArchiveFile.exists()) sha256OfFile(extArchiveFile) else ""
                        }
                        recordPart(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                archiveFile = extArchiveName,
                                sha256 = extSha,
                                sizeBytes = extArchiveSize,
                                status = PartStatus.SUCCESS,
                                durationMs = dt,
                                sourcePath = subDir
                            )
                        )
                    } else {
                        extArchiveFile.delete()
                        // Missing external dir is SKIPPED rather than hard failure
                        val code = extRes.optString("code", "")
                        val status = if (code == "ERR_NOT_FOUND" || extRes.optString("message").contains("not found", true)) {
                            PartStatus.SKIPPED
                        } else {
                            PartStatus.FAILED
                        }
                        recordPart(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                status = status,
                                errorCode = code.ifBlank { "ERR_EXT_SKIPPED" },
                                errorMessage = extRes.optString("message", "Directory unavailable"),
                                durationMs = dt,
                                sourcePath = subDir
                            )
                        )
                    }
                }
            }

            // Record shared libraries metadata
            val sharedLibs = app.sharedLibs.ifEmpty {
                runCatching {
                    val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        store.env.packageManager.getApplicationInfo(
                            app.packageName,
                            PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong())
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        store.env.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_SHARED_LIBRARY_FILES)
                    }
                    ai.sharedLibraryFiles?.toList().orEmpty()
                }.getOrDefault(emptyList())
            }

            var appopsCount = 0
            var hasNotifXml = false
            var hasAcc = false
            var hasNotifListener = false
            var hasSsaid = false

            val extraFields = JSONObject(rawManifest.toString())
            if (sharedLibs.isNotEmpty()) {
                extraFields.put("shared_libs", JSONArray(sharedLibs))
            }

            // Run root/Shizuku metadata queries in parallel so per-app overhead stays ~150ms instead of 2s+
            coroutineScope {
                val permsDeferred = if (BackupItemType.PERMISSIONS in request.items) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        runCatching {
                            if (systemManager != null) {
                                val opsD = async { systemManager.captureAppOps(app.packageName, backend) }
                                val batD = async { systemManager.captureBatteryWhitelist(app.packageName, backend) }
                                val notifD = async { systemManager.captureNotificationPolicy(app.packageName, backend) }
                                val notifXmlD = async {
                                    if (backend == RevDaemonClient.Backend.ROOT) systemManager.captureNotificationPolicyXml(app.packageName) else null
                                }
                                val notifChanD = async {
                                    if (backend == RevDaemonClient.Backend.SHIZUKU) {
                                        systemManager.captureNotificationChannelState(app.packageName, request.userId, backend)
                                    } else null
                                }
                                val localesD = async {
                                    systemManager.captureAppLocales(app.packageName, request.userId, backend)
                                }
                                val accD = async {
                                    systemManager.capturePackageComponentSetting(app.packageName, "enabled_accessibility_services", backend)
                                }
                                val nlD = async {
                                    systemManager.capturePackageComponentSetting(app.packageName, "enabled_notification_listeners", backend)
                                }
                                val ops = opsD.await()
                                val bat = batD.await()
                                val notif = notifD.await()
                                val xmlBlock = notifXmlD.await()
                                val notifChan = notifChanD.await()
                                val appLocales = localesD.await()
                                val accServices = accD.await()
                                val notifListeners = nlD.await()
                                val extraMeta = Triple(xmlBlock, notifChan, appLocales)
                                Triple(Triple(ops, bat, notif), Triple(extraMeta, accServices, notifListeners), System.currentTimeMillis() - t0)
                            } else null
                        }
                    }
                } else null

                val ssaidDeferred = if (request.includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        runCatching { systemManager.capturePackageSsaid(app.packageName, request.userId) } to (System.currentTimeMillis() - t0)
                    }
                } else null

                val netpolicyDeferred = if (request.includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        val uid = runCatching { store.env.packageManager.getApplicationInfo(app.packageName, 0).uid }.getOrDefault(-1)
                        runCatching { systemManager.captureNetpolicy(uid) } to (System.currentTimeMillis() - t0)
                    }
                } else null

                permsDeferred?.await()?.onSuccess { bundle ->
                    if (bundle != null) {
                        val (ops, bat, notif) = bundle.first
                        val (extraMeta, accServices, notifListeners) = bundle.second
                        val (xmlBlock, notifChan, appLocales) = extraMeta
                        if (ops.length() > 0) {
                            extraFields.put("appops", ops)
                            appopsCount = ops.length()
                        }
                        extraFields.put("battery_whitelist", bat)
                        notif?.let { extraFields.put("notification_allowed", it.optBoolean("allowed", true)) }
                        xmlBlock?.let {
                            extraFields.put("notification_policy_xml", it)
                            hasNotifXml = true
                        }
                        notifChan?.let { ch ->
                            val bubbles = ch.optInt("bubbles", -1)
                            if (bubbles in 0..2) extraFields.put("notification_bubbles", bubbles)
                            val chArr = ch.optJSONArray("channels")
                            if (chArr != null && chArr.length() > 0) {
                                extraFields.put("notification_channels_summary", ch)
                            }
                        }
                        appLocales?.let { extraFields.put("app_locales", it) }
                        if (accServices.isNotEmpty()) {
                            extraFields.put("accessibility_services", JSONArray(accServices))
                            hasAcc = true
                        }
                        if (notifListeners.isNotEmpty()) {
                            extraFields.put("notification_listeners", JSONArray(notifListeners))
                            hasNotifListener = true
                        }
                    }
                    recordPart(UnifiedBackupPart(partId = "permissions", status = PartStatus.SUCCESS, durationMs = bundle?.third ?: 0L))
                }?.onFailure { err ->
                    recordPart(UnifiedBackupPart(partId = "permissions", status = PartStatus.FAILED, errorCode = "ERR_PERMISSIONS", errorMessage = err.message ?: "Permissions capture failed"))
                }

                ssaidDeferred?.await()?.let { (res, dt) ->
                    res.onSuccess { ssaid ->
                        if (ssaid != null) {
                            extraFields.put("ssaid", ssaid)
                            hasSsaid = true
                            recordPart(UnifiedBackupPart("ssaid", status = PartStatus.SUCCESS, durationMs = dt))
                        } else {
                            recordPart(UnifiedBackupPart("ssaid", status = PartStatus.SKIPPED, errorMessage = "No SSAID entry found", durationMs = dt))
                        }
                    }.onFailure { err ->
                        recordPart(UnifiedBackupPart("ssaid", status = PartStatus.FAILED, errorCode = "ERR_SSAID", errorMessage = err.message ?: "SSAID capture failed", durationMs = dt))
                    }
                }

                val magiskDeferred = if ((request.includeMagiskDenyList || cfg.includeMagiskDenyList) &&
                    backend == RevDaemonClient.Backend.ROOT && systemManager != null
                ) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        runCatching { systemManager.captureMagiskDenyList(app.packageName) } to (System.currentTimeMillis() - t0)
                    }
                } else null

                netpolicyDeferred?.await()?.let { (res, dt) ->
                    res.onSuccess { np ->
                        if (np != null) {
                            extraFields.put("netpolicy", np)
                            recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.SUCCESS, durationMs = dt))
                        } else {
                            recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.SKIPPED, errorMessage = "No netpolicy overrides", durationMs = dt))
                        }
                    }.onFailure { err ->
                        recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.FAILED, errorCode = "ERR_NETPOLICY", errorMessage = err.message ?: "Netpolicy capture failed", durationMs = dt))
                    }
                }

                magiskDeferred?.await()?.let { (res, dt) ->
                    res.onSuccess { entries ->
                        if (entries.isNotEmpty()) {
                            extraFields.put("magisk_denylist", JSONArray(entries))
                            recordPart(UnifiedBackupPart("magisk_denylist", status = PartStatus.SUCCESS, durationMs = dt))
                        }
                    }
                }
            }

            extraFields.put("engine", "revcore-daemon")
            extraFields.put("items", JSONArray(existingTypes.toList()))
            extraFields.put("items_meta", itemsMeta)

            val prevMeta = existingUnified?.appMeta
            val committed = unified.commitBackup(
                dir = backupDir,
                manifest = (existingUnified ?: UnifiedManifest(
                    backupId = backupDir.name,
                    ref = backupDir.absolutePath,
                    kind = BackupKind.APP,
                    scopeId = app.packageName,
                    title = app.label,
                    createdAt = baseRecord.createdAt,
                    createdAtMs = System.currentTimeMillis()
                )).copy(
                    mode = request.mode.apiKey,
                    compression = RevArchiveEngine.resolveCodecName(request.compression.apiKey),
                    encrypted = existingUnified?.encrypted == true || encryptData,
                    sizeBytes = totalSize,
                    parts = partsList,
                    timingSpans = partsList.associate { it.partId to it.durationMs },
                    appMeta = (prevMeta ?: UnifiedAppMeta(app.packageName, app.versionName, app.versionCode)).copy(
                        sharedLibs = sharedLibs,
                        deviceRoot = if (backend == RevDaemonClient.Backend.ROOT) "Root (RevCore)" else "Shizuku (RevCore)",
                        appopsCount = appopsCount,
                        hasSsaid = hasSsaid,
                        hasNotificationPolicyXml = hasNotifXml,
                        hasAccessibilityService = hasAcc,
                        hasNotificationListener = hasNotifListener
                    )
                ),
                passphrase = if (encryptData) effectivePass else "",
                extraRawFields = extraFields
            )

            RevRecoveryKit.writeRecoveryKit(
                targetDir = backupDir,
                packageName = app.packageName,
                compression = request.compression.apiKey,
                encrypted = encryptData
            )
            runCatching { File(scopeDir, ".scan_marker").writeText(System.currentTimeMillis().toString()) }

            onProgress(100, "verified", committed.succeededPartIds.joinToString("+"))
            committed.toBackupRecord()
        }
    }

    private suspend fun verifyInstalledAndResolveUid(
        pkg: String,
        userId: Int,
        backend: RevDaemonClient.Backend
    ): Int {
        val pmUid = runCatching { store.env.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        if (pmUid > 0) return pmUid

        val state = RevDaemonClient.queryPackageState(context, backend, pkg, userId)
        val installed = state.optBoolean("installed", false)
        val hidden = state.optBoolean("hidden", false)
        val daemonUid = state.optInt("uid", -1)

        if (hidden && !installed) {
            error("ERR_PACKAGE_HIDDEN: Package $pkg exists in a hidden/uninstalled state for user $userId. Reinstall or unhide it before restoring data.")
        }
        if (!installed) {
            error("ERR_PACKAGE_NOT_INSTALLED: Package $pkg is not installed for user $userId. Install the APK first.")
        }
        if (daemonUid <= 0) {
            error("ERR_UID_NOT_FOUND: Cannot resolve current UID for installed package $pkg.")
        }
        return daemonUid
    }

    suspend fun restoreAppWithRevCore(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        backend: RevDaemonClient.Backend,
        installer: LocalPackageInstaller,
        spoofInstaller: Boolean = false,
        systemManager: RevSystemManager? = null,
        includeSsaid: Boolean = false,
        includeNetpolicy: Boolean = false,
        deepSpoof: Boolean = false,
        asSystem: Boolean = false,
        cleanRestore: Boolean = false,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<String> = restoreAppWithOutcomes(
        ref = ref,
        passphrase = passphrase,
        selectedItems = selectedItems,
        backend = backend,
        installer = installer,
        spoofInstaller = spoofInstaller,
        systemManager = systemManager,
        includeSsaid = includeSsaid,
        includeNetpolicy = includeNetpolicy,
        deepSpoof = deepSpoof,
        asSystem = asSystem,
        cleanRestore = cleanRestore,
        onProgress = onProgress
    ).map { it.summary }

    suspend fun restoreAppWithOutcomes(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        backend: RevDaemonClient.Backend,
        installer: LocalPackageInstaller,
        spoofInstaller: Boolean = false,
        systemManager: RevSystemManager? = null,
        includeSsaid: Boolean = false,
        includeNetpolicy: Boolean = false,
        deepSpoof: Boolean = false,
        asSystem: Boolean = false,
        cleanRestore: Boolean = false,
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        includeMagiskDenyList: Boolean = false,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return@withContext Result.failure(IllegalStateException("ERR_BAD_REF: Missing manifest.json"))
        val rawManifest = JSONObject(mf.readText())
        val pkg = rawManifest.optString("package", rawManifest.optString("scope_id", dir.parentFile?.name.orEmpty()))
        val candidatePasswords = store.resolveCandidatePasswords(pkg, passphrase)
        val primaryPass = candidatePasswords.firstOrNull().orEmpty()
        val oldPasses = candidatePasswords.drop(1)
        val unsealRes = runCatching {
            RevPasswordKeyring.unsealManifestWithFallback(dir, rawManifest, primaryPass, oldPasses, strict = true)
        }.getOrElse { return@withContext Result.failure(it) }
        val manifest = unsealRes.manifest
        val resolvedPassphrase = unsealRes.matchedPassphrase.ifBlank { primaryPass }

        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = pkg,
            activeMode = privilegeModeForBackend(backend),
            selfPackage = context.packageName
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        val cfg = store.readConfig()
        val originalInstaller = manifest.optString("installer_package", "")
        val targetInstaller = if (spoofInstaller || cfg.forcePlayStoreInstaller) "com.android.vending" else originalInstaller

        val partOutcomes = mutableListOf<PartOutcome>()
        val timingSpans = linkedMapOf<String, Long>()
        val apkStart = System.currentTimeMillis()
        val baseRes = appEngine.restoreAppLocal(
            ref = ref,
            passphrase = resolvedPassphrase,
            selectedItems = selectedItems,
            installer = installer,
            silentBackend = backend,
            installerPackage = targetInstaller,
            allowDowngrade = allowDowngrade || cfg.allowBatchApkDowngrades,
            inPlaceDowngrade = inPlaceDowngrade || cfg.inPlaceApkDowngrades
        ) { pct, phase, item ->
            onProgress((pct * 60) / 100, phase, item)
        }
        val apkElapsed = System.currentTimeMillis() - apkStart
        val baseMsg = baseRes.getOrElse { err ->
            partOutcomes.add(
                PartOutcome(
                    partId = "apk",
                    label = "APK",
                    status = PartOutcomeStatus.FAILED,
                    durationMs = apkElapsed,
                    errorCode = "ERR_APK_RESTORE",
                    errorMessage = err.message ?: "APK restore failed"
                )
            )
            return@withContext Result.failure(err)
        }
        if (BackupItemType.APK in selectedItems || selectedItems.isEmpty()) {
            timingSpans["apk"] = apkElapsed
            partOutcomes.add(PartOutcome(partId = "apk", label = "APK", status = PartOutcomeStatus.SUCCESS, durationMs = apkElapsed))
        }

        runCatching {
            val userId = manifest.optInt("user_id", manifest.optInt("user", 0))
            val effectivePass = resolvedPassphrase.ifBlank { resolvePassphrase(pkg) }
            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val itemsMeta = manifest.optJSONArray("items_meta") ?: manifest.optJSONArray("parts") ?: JSONArray()
            val extraSummary = mutableListOf<String>()
            var restoredDataArchive = false

            val needsInstalledPackage = "data" in wantedKeys || "data_de" in wantedKeys ||
                "permissions" in wantedKeys || includeSsaid || includeNetpolicy
            val currentUid = if (needsInstalledPackage) {
                runCatching { verifyInstalledAndResolveUid(pkg, userId, backend) }.getOrElse { -1 }
            } else -1

            for (i in 0 until itemsMeta.length()) {
                val io = itemsMeta.getJSONObject(i)
                val type = io.optString("type", io.optString("part_id"))
                val statusStr = io.optString("status", "SUCCESS")
                if (statusStr == "FAILED" || statusStr == "SKIPPED") continue
                val daemonKind = io.optString("daemon", when {
                    io.optString("snapshot_id").isNotBlank() -> "revcore-snapshot"
                    io.optString("mirror_dir").isNotBlank() -> "revcore-mirror"
                    type in setOf("data", "data_de") -> "revcore"
                    else -> ""
                })
                if (type !in wantedKeys) continue

                val partStart = System.currentTimeMillis()
                runCatching {
                    when (daemonKind) {
                        "revcore-snapshot" -> {
                            if ((type == "data" || type == "data_de") && backend == RevDaemonClient.Backend.ROOT) {
                                if (currentUid <= 0) error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                RevDaemonClient.forceStop(context, backend, pkg)
                                val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                                val snapRes = RevDaemonClient.restoreDaemonSnapshot(
                                    context = context,
                                    backend = backend,
                                    repoDir = io.optString("snapshot_repo"),
                                    snapshotId = io.optString("snapshot_id"),
                                    targetDir = targetPath,
                                    targetUid = currentUid,
                                    targetGid = currentUid,
                                    restoreSelinux = true,
                                    cleanRestore = cleanRestore,
                                    passphrase = effectivePass
                                )
                                if (!snapRes.optBoolean("ok", false)) {
                                    error(snapRes.optString("message", "Snapshot restore failed"))
                                }
                                extraSummary.add("snapshot $type (${snapRes.optInt("entries")} files)")
                                val dt = System.currentTimeMillis() - partStart
                                timingSpans[type] = dt
                                partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SUCCESS, snapRes.optLong("bytes", 0L), dt))
                            }
                        }

                        "revcore-mirror" -> {
                            if ((type == "data" || type == "data_de") && backend == RevDaemonClient.Backend.ROOT) {
                                if (currentUid <= 0) error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                RevDaemonClient.forceStop(context, backend, pkg)
                                val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                                val mirRes = RevDaemonClient.syncDaemonMirror(
                                    context = context,
                                    backend = backend,
                                    sourceDir = io.optString("mirror_dir"),
                                    mirrorDir = targetPath,
                                    excludeCache = false,
                                    deleteExtraneous = cleanRestore,
                                    dryRun = false,
                                    targetUid = currentUid,
                                    targetGid = currentUid,
                                    restoreSelinux = true
                                )
                                if (!mirRes.optBoolean("ok", false)) {
                                    error(mirRes.optString("message", "Mirror restore failed"))
                                }
                                extraSummary.add("mirror $type (${mirRes.optInt("copiedFiles")} files)")
                                val dt = System.currentTimeMillis() - partStart
                                timingSpans[type] = dt
                                partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SUCCESS, mirRes.optLong("bytes", 0L), dt))
                            }
                        }

                        "revcore" -> {
                            val arcName = io.optString("archive_file", io.optString("archive"))
                            val arcFile = File(dir, arcName)
                            val expectedSha = io.optString("sha256", "")
                            if (!arcFile.exists()) {
                                partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SKIPPED, errorCode = "ERR_NOT_FOUND", errorMessage = "Archive missing: $arcName"))
                                return@runCatching
                            }
                            if (expectedSha.isNotBlank() && sha256OfFile(arcFile) != expectedSha) {
                                error("ERR_VERIFY: Checksum mismatch for $type")
                            }
                            if ((type == "data" || type == "data_de") && !restoredDataArchive && backend == RevDaemonClient.Backend.ROOT) {
                                restoredDataArchive = true
                                if (currentUid <= 0) {
                                    error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                }
                                RevDaemonClient.forceStop(context, backend, pkg)
                                val ceTarget = if ("data" in wantedKeys) "/data/user/$userId/$pkg" else ""
                                val deTarget = if ("data_de" in wantedKeys) "/data/user_de/$userId/$pkg" else ""
                                val daemonArcPath = RevPathResolver.resolvePrivilegedPath(
                                    rawPath = arcFile.absolutePath,
                                    userId = userId,
                                    isRooted = (backend == RevDaemonClient.Backend.ROOT)
                                )
                                val res = RevDaemonClient.restoreAppDataTree(
                                    context = context,
                                    backend = backend,
                                    packageName = pkg,
                                    archivePath = daemonArcPath,
                                    targetDataDir = ceTarget,
                                    targetDeDataDir = deTarget,
                                    targetUid = currentUid,
                                    targetGid = currentUid,
                                    restoreSelinux = true,
                                    cleanRestore = cleanRestore,
                                    passphrase = effectivePass
                                ) { pct, _, item, _, _ ->
                                    onProgress(65 + (pct * 25) / 100, "restoring-data", item)
                                }
                                if (!res.optBoolean("ok", false)) {
                                    error(res.optString("message", "Data restore failed via RevCore daemon"))
                                }
                                val modeTag = if (cleanRestore) "clean" else "merged"
                                extraSummary.add("app data (${res.optInt("entries")} entries, $modeTag)")
                                val dt = System.currentTimeMillis() - partStart
                                val bytes = res.optLong("bytes", arcFile.length())
                                if (ceTarget.isNotBlank()) {
                                    timingSpans["data"] = dt
                                    partOutcomes.add(PartOutcome("data", "App Data", PartOutcomeStatus.SUCCESS, bytes, dt))
                                }
                                if (deTarget.isNotBlank()) {
                                    timingSpans["data_de"] = dt
                                    partOutcomes.add(PartOutcome("data_de", "Device-Protected Data", PartOutcomeStatus.SUCCESS, 0L, dt))
                                }
                            } else if (type == "external" || type == "obb" || type == "media") {
                                val targetPath = io.optString("source_path")
                                if (targetPath.isNotBlank()) {
                                    val resolvedTargetPath = RevPathResolver.resolvePrivilegedPath(
                                        rawPath = targetPath,
                                        userId = userId,
                                        isRooted = (backend == RevDaemonClient.Backend.ROOT)
                                    )
                                    val daemonExtArcPath = RevPathResolver.resolvePrivilegedPath(
                                        rawPath = arcFile.absolutePath,
                                        userId = userId,
                                        isRooted = (backend == RevDaemonClient.Backend.ROOT)
                                    )
                                    val res = RevDaemonClient.restoreAppDataTree(
                                        context = context,
                                        backend = backend,
                                        packageName = pkg,
                                        archivePath = daemonExtArcPath,
                                        targetDataDir = resolvedTargetPath,
                                        targetDeDataDir = "",
                                        targetUid = -1,
                                        targetGid = -1,
                                        restoreSelinux = false,
                                        cleanRestore = cleanRestore,
                                        passphrase = effectivePass
                                    )
                                    val dt = System.currentTimeMillis() - partStart
                                    if (res.optBoolean("ok", false)) {
                                        extraSummary.add(type)
                                        timingSpans[type] = dt
                                        partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SUCCESS, res.optLong("bytes", arcFile.length()), dt))
                                    } else {
                                        error(res.optString("message", "$type restore failed"))
                                    }
                                }
                            }
                        }
                    }
                }.onFailure { err ->
                    val dt = System.currentTimeMillis() - partStart
                    val msg = err.message ?: "$type restore failed"
                    val code = if (msg.startsWith("ERR_")) msg.substringBefore(":") else "ERR_${type.uppercase()}"
                    partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.FAILED, durationMs = dt, errorCode = code, errorMessage = msg))
                }
            }

            if ("permissions" in wantedKeys) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val permMode = cfg.runtimePermissionsRestoreMode.lowercase()
                    if (cfg.testPdras) {
                        store.indexRepository.logDiagnostic(
                            level = "DEBUG",
                            category = "PDRA",
                            tag = pkg,
                            message = "PDRA restore check: permMode=$permMode, restoreSpecialData=${cfg.restoreSpecialDataDefault}, backend=${backend.name}",
                            detail = "wantedKeys=${wantedKeys.joinToString(",")}"
                        )
                    }
                    if (permMode != "none") {
                        val permSet = linkedSetOf<String>()
                        val permsArr = manifest.optJSONArray("granted_permissions")
                        if (permsArr != null) {
                            for (idx in 0 until permsArr.length()) {
                                permsArr.optString(idx)?.takeIf { it.isNotBlank() }?.let(permSet::add)
                            }
                        }
                        if (permMode == "all") {
                            runCatching {
                                val pi = context.packageManager.getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS)
                                pi.requestedPermissions?.forEach { reqPerm ->
                                    val pInfo = runCatching { context.packageManager.getPermissionInfo(reqPerm, 0) }.getOrNull()
                                    val isRuntime = pInfo != null && (
                                        (pInfo.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE) ==
                                            android.content.pm.PermissionInfo.PROTECTION_DANGEROUS
                                    )
                                    if (isRuntime) permSet.add(reqPerm)
                                }
                            }
                        }
                        if (permSet.isNotEmpty()) {
                            val daemon = RevDaemonClient.getOrBind(context, backend)
                            if (daemon != null) {
                                daemon.grantPermissions(pkg, permSet.toTypedArray())
                                extraSummary.add("${permSet.size} permissions")
                            }
                        }
                    }
                    if (cfg.restoreSpecialDataDefault) {
                        val opsArr = manifest.optJSONArray("appops")
                        if (opsArr != null && opsArr.length() > 0 && systemManager != null) {
                            val restoredOps = systemManager.restoreAppOps(pkg, opsArr, backend)
                            if (restoredOps > 0) extraSummary.add("$restoredOps appops")
                        }
                        if (systemManager != null && manifest.has("battery_whitelist")) {
                            if (manifest.optBoolean("battery_whitelist", false)) {
                                if (systemManager.restoreBatteryWhitelist(pkg, true, backend)) {
                                    extraSummary.add("battery whitelist")
                                }
                            }
                        }
                        if (systemManager != null && manifest.has("notification_allowed")) {
                            val allowed = manifest.optBoolean("notification_allowed", true)
                            if (systemManager.restoreNotificationPolicy(pkg, allowed, backend)) {
                                extraSummary.add("notification policy")
                            }
                        }
                        if (systemManager != null && backend == RevDaemonClient.Backend.ROOT) {
                            val xmlBlock = manifest.optString("notification_policy_xml", "")
                            if (xmlBlock.isNotBlank() && systemManager.restoreNotificationPolicyXml(pkg, xmlBlock)) {
                                extraSummary.add("notification channels")
                            }
                        } else if (systemManager != null && backend == RevDaemonClient.Backend.SHIZUKU) {
                            val bubbles = manifest.optInt("notification_bubbles", -1)
                            if (bubbles in 0..2 && systemManager.restoreNotificationBubblePreference(pkg, userId, bubbles, backend)) {
                                extraSummary.add("notification bubbles")
                            }
                        }
                        if (systemManager != null) {
                            val savedLocales = manifest.optString("app_locales", "")
                            if (savedLocales.isNotBlank() && systemManager.restoreAppLocales(pkg, userId, savedLocales, backend)) {
                                extraSummary.add("app language")
                            }
                        }
                        if (systemManager != null) {
                            val accArr = manifest.optJSONArray("accessibility_services")
                            if (accArr != null && accArr.length() > 0) {
                                val entries = (0 until accArr.length()).map { accArr.getString(it) }
                                if (systemManager.restorePackageComponentSetting("enabled_accessibility_services", entries, backend)) {
                                    extraSummary.add("accessibility")
                                }
                            }
                            val nlArr = manifest.optJSONArray("notification_listeners")
                            if (nlArr != null && nlArr.length() > 0) {
                                val entries = (0 until nlArr.length()).map { nlArr.getString(it) }
                                if (systemManager.restorePackageComponentSetting("enabled_notification_listeners", entries, backend)) {
                                    extraSummary.add("notification listener")
                                }
                            }
                        }
                    }
                }.onSuccess {
                    val dt = System.currentTimeMillis() - t0
                    timingSpans["permissions"] = dt
                    partOutcomes.add(PartOutcome("permissions", "Permissions", PartOutcomeStatus.SUCCESS, durationMs = dt))
                }.onFailure { err ->
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("permissions", "Permissions", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = "ERR_PERMISSIONS", errorMessage = err.message ?: "Permissions restore failed"))
                }
            }
            if (deepSpoof && backend == RevDaemonClient.Backend.ROOT) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val desiredInstaller = if (spoofInstaller) "com.android.vending" else originalInstaller.ifBlank { "com.android.vending" }
                    RevDaemonClient.setInstallSource(context, backend, pkg, desiredInstaller)
                    extraSummary.add("install-source")
                }.onSuccess {
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("install_source", "Install Source", PartOutcomeStatus.SUCCESS, durationMs = dt))
                }.onFailure { err ->
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("install_source", "Install Source", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = "ERR_INSTALL_SOURCE", errorMessage = err.message ?: "Install source failed"))
                }
            }
            if (includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val ssaidVal = manifest.optString("ssaid", "")
                    if (ssaidVal.isNotBlank() && systemManager.restorePackageSsaid(pkg, userId, ssaidVal)) {
                        extraSummary.add("SSAID")
                        partOutcomes.add(PartOutcome("ssaid", "SSAID", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0))
                    } else {
                        partOutcomes.add(PartOutcome("ssaid", "SSAID", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorMessage = "No SSAID in backup"))
                    }
                }.onFailure { err ->
                    partOutcomes.add(PartOutcome("ssaid", "SSAID", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SSAID", errorMessage = err.message ?: "SSAID failed"))
                }
            }
            if (includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val np = manifest.optJSONObject("netpolicy")
                    if (np != null && currentUid > 0 && systemManager.restoreNetpolicy(currentUid, np)) {
                        extraSummary.add("netpolicy")
                        partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0))
                    }
                }.onFailure { err ->
                    partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_NETPOLICY", errorMessage = err.message ?: "Netpolicy failed"))
                }
            }
            if ((includeMagiskDenyList || cfg.includeMagiskDenyList) && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val denyArr = manifest.optJSONArray("magisk_denylist")
                    if (denyArr != null && denyArr.length() > 0) {
                        val entries = (0 until denyArr.length()).mapNotNull { denyArr.optString(it).takeIf(String::isNotBlank) }
                        val restoredDeny = systemManager.restoreMagiskDenyList(pkg, entries)
                        if (restoredDeny > 0) {
                            extraSummary.add("Magisk DenyList ($restoredDeny)")
                            partOutcomes.add(PartOutcome("magisk_denylist", "Magisk DenyList", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0))
                        }
                    }
                }.onFailure { err ->
                    partOutcomes.add(PartOutcome("magisk_denylist", "Magisk DenyList", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_MAGISK_DENYLIST", errorMessage = err.message ?: "Magisk DenyList restore failed"))
                }
            }
            if (asSystem && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    systemManager.mountInstalledApp(pkg, privApp = false)
                    extraSummary.add("sysmount")
                    partOutcomes.add(PartOutcome("sysmount", "System Mount", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0))
                }.onFailure { err ->
                    partOutcomes.add(PartOutcome("sysmount", "System Mount", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SYSMOUNT", errorMessage = err.message ?: "SysMount failed"))
                }
            }
            onProgress(100, "restored", pkg)
            val failedCount = partOutcomes.count { it.status == PartOutcomeStatus.FAILED }
            val succeededCount = partOutcomes.count { it.status == PartOutcomeStatus.SUCCESS }
            val runStatus = when {
                failedCount == 0 -> OperationRunStatus.SUCCESS
                succeededCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            val summary = if (extraSummary.isEmpty()) baseMsg else "$baseMsg + ${extraSummary.joinToString(", ")}"
            RestoreExecutionOutcome(
                summary = summary,
                partResults = partOutcomes,
                runStatus = runStatus,
                timingSpans = timingSpans
            )
        }
    }
}
