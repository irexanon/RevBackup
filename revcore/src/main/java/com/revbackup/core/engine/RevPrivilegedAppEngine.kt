package com.revbackup.core.engine

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupMode
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.privilege.RevPathResolver
import com.revbackup.core.privilege.RootPrivilegeProvider
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.ShizukuPrivilegeProvider
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.*
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import javax.crypto.AEADBadTagException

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
        val timingSpans: Map<String, Long> = emptyMap(),
        val stageTimings: List<StageTiming> = emptyList()
    )

    private fun privilegeModeForBackend(backend: RevDaemonClient.Backend): PrivilegeMode =
        if (backend == RevDaemonClient.Backend.ROOT) PrivilegeMode.ROOT else PrivilegeMode.SHIZUKU

    private fun currentKeystoreFingerprint(): String =
        "${Build.MANUFACTURER}|${Build.MODEL}|${Build.VERSION.SDK_INT}|${Build.FINGERPRINT.hashCode()}"

    private fun checkDestinationSpace(targetPath: String, requiredBytes: Long, cfg: AppEngineConfig): Result<Long> {
        if (cfg.skipSpaceChecks || !cfg.spacePreflight || requiredBytes <= 0L) return Result.success(Long.MAX_VALUE)
        var probe: File? = File(targetPath)
        while (probe != null && !probe.exists()) {
            probe = probe.parentFile
        }
        val dir = probe ?: Environment.getDataDirectory()
        val freeBytes = runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(-1L)
        if (freeBytes < 0L) return Result.success(freeBytes)
        val reserveBytes = 50L * 1024L * 1024L
        if (freeBytes <= reserveBytes) {
            return Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Very low storage space (${RevVaultStore.formatBytes(freeBytes)} available)"
                )
            )
        }
        val reqClean = requiredBytes.coerceAtLeast(0L)
        val overhead = maxOf(16L * 1024L * 1024L, reqClean / 100L)
        val needed = reqClean + overhead
        val avail = freeBytes - reserveBytes
        if (avail < needed) {
            return Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Need ${RevVaultStore.formatBytes(needed + reserveBytes)} free space, only ${RevVaultStore.formatBytes(freeBytes)} available"
                )
            )
        }
        return Result.success(freeBytes)
    }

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
        if (latestBackup.versionCode > 0L && app.versionCode != latestBackup.versionCode) {
            return@withContext true
        }
        if (latestBackup.versionName.isNotBlank() && app.versionName.isNotBlank() && app.versionName != latestBackup.versionName) {
            return@withContext true
        }
        val latestDir = File(latestBackup.ref)
        val sbaMeta = if (com.revbackup.core.sba.SbaLayoutManager.isSbaBackupDir(latestDir) &&
            !com.revbackup.core.sba.SbaLayoutManager.isLegacyBackupDir(latestDir)
        ) {
            runCatching { com.revbackup.core.sba.SbaLayoutManager.readMetadata(latestDir) }.getOrNull()
        } else null

        val baseApkFile = File(app.sourceDir).takeIf { it.isFile }
        if (sbaMeta != null) {
            val savedBaseSize = sbaMeta.parts[com.revbackup.core.sba.SbaContainerFormat.PART_APP]?.sizeMirrored ?: 0L
            if (savedBaseSize > 0L && baseApkFile != null && baseApkFile.length() != savedBaseSize) {
                return@withContext true
            }
            val backupHasSplits = com.revbackup.core.sba.SbaLayoutManager.findPartFile(
                latestDir, com.revbackup.core.sba.SbaContainerFormat.PART_SPLITS, app.packageName
            ) != null
            if (app.splitSourceDirs.isNotEmpty() != backupHasSplits) return@withContext true
            val backupHasLibs = com.revbackup.core.sba.SbaLayoutManager.findPartFile(
                latestDir, com.revbackup.core.sba.SbaContainerFormat.PART_LIBS, app.packageName
            ) != null
            val currentHasApkLibs = app.sharedLibs.any { it.endsWith(".apk", ignoreCase = true) }
            if (currentHasApkLibs != backupHasLibs) return@withContext true
        }

        val latestMs = sbaMeta?.dateBackupUpdated?.takeIf { it > 0L }
            ?: UnifiedManifestCodec.parseIsoToMs(latestBackup.createdAt)
        val apkMtime = baseApkFile?.lastModified() ?: 0L
        if (latestMs > 0L && apkMtime > latestMs) return@withContext true
        if (latestMs > 0L && app.lastUpdateTimeMs > latestMs) return@withContext true
        if (latestMs > 0L && app.splitSourceDirs.any { File(it).takeIf(File::exists)?.lastModified()?.let { m -> m > latestMs } == true }) {
            return@withContext true
        }

        if (backend != null) {
            val isDaemonRoot = RevDaemonClient.isDaemonRootUid(context, backend)
            if (sbaMeta != null) {
                if (isDaemonRoot) {
                    val savedDatMirrored = sbaMeta.parts[com.revbackup.core.sba.SbaContainerFormat.PART_DAT]?.sizeMirrored ?: -1L
                    if (savedDatMirrored >= 0L) {
                        val ceBytes = RevDaemonClient.measurePathBytes(context, backend, "/data/user/$userId/${app.packageName}").coerceAtLeast(0L)
                        val deBytes = RevDaemonClient.measurePathBytes(context, backend, "/data/user_de/$userId/${app.packageName}").coerceAtLeast(0L)
                        // sizeMirrored tracks exact packed file payload; any mismatch indicates modified app data
                        if (ceBytes != savedDatMirrored && (ceBytes + deBytes) != savedDatMirrored) {
                            return@withContext true
                        }
                    }
                }
                val extChecks = listOf(
                    com.revbackup.core.sba.SbaContainerFormat.PART_EXTDAT to "/data/media/$userId/Android/data/${app.packageName}",
                    com.revbackup.core.sba.SbaContainerFormat.PART_EXP to "/data/media/$userId/Android/obb/${app.packageName}",
                    com.revbackup.core.sba.SbaContainerFormat.PART_MED to "/data/media/$userId/Android/media/${app.packageName}"
                )
                for ((code, remotePath) in extChecks) {
                    val savedMirrored = sbaMeta.parts[code]?.sizeMirrored ?: continue
                    val liveBytes = RevDaemonClient.measurePathBytes(context, backend, remotePath).coerceAtLeast(0L)
                    if (liveBytes != savedMirrored) return@withContext true
                }
            } else if (isDaemonRoot) {
                val ceBytes = RevDaemonClient.measurePathBytes(context, backend, "/data/user/$userId/${app.packageName}").coerceAtLeast(0L)
                if (app.dataSizeBytes > 0L && ceBytes != app.dataSizeBytes) return@withContext true
            }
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
            selfPackage = context.packageName,
            shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        if (!request.dryRun && request.mode == BackupMode.FULL) {
            if (com.revbackup.core.sba.RevNativeBridge.isAvailable) {
                return@withContext com.revbackup.core.sba.SbaLiveEngine.backupAppPrivilegedSba(
                    store = store,
                    app = app,
                    request = request,
                    backend = backend,
                    onProgress = onProgress
                )
            } else {
                com.revbackup.core.sba.SbaLayoutManager.logNativeFallbackOnce {
                    android.util.Log.w("RevBackup", it)
                }
            }
        }

        val cfg = store.readConfig()
        val includeGlobs = request.includeGlobs.ifEmpty { cfg.appIncludeGlobs[app.packageName].orEmpty() }
        val excludeGlobs = request.excludeGlobs.ifEmpty { cfg.appExcludeGlobs[app.packageName].orEmpty() }
        val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
        val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
        val partLimits = request.perPartSizeLimits ?: cfg.perPartSizeLimits
        val effectivePass = request.passphrase.ifBlank {
            store.resolvePassphraseForBackup(app.packageName, encryptionRequested = request.encryptApk || request.encryptData)
        }
        val encryptData = request.encryptData && effectivePass.isNotBlank()

        var skipDataForLimit = false
        var preMeasuredCeBytes = -1L
        var preMeasuredDeBytes = -1L
        val needStrictSpaceEstimate = !cfg.skipSpaceChecks && cfg.spacePreflight
        val isDaemonRoot = RevDaemonClient.isDaemonRootUid(context, backend)

        val timer = StageTimer()
        if (isDaemonRoot &&
            (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items)
        ) {
            val dataLimitMb = partLimits.dataMb
            if (maxSizeMb > 0 || dataLimitMb > 0) {
                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""
                timer.measure("size_measure") {
                    preMeasuredCeBytes = if (cePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, cePath) else 0L
                    preMeasuredDeBytes = if (dePath.isNotBlank()) RevDaemonClient.measurePathBytes(context, backend, dePath) else 0L
                }
                val dataBytes = preMeasuredCeBytes + preMeasuredDeBytes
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
                val prevMirrorDir = scopeDir.listFiles()
                    ?.filter { it.isDirectory && !it.name.startsWith(".") }
                    ?.sortedByDescending { it.name }
                    ?.firstNotNullOfOrNull { d -> File(d, "mirror_data/ce").takeIf { it.isDirectory } }
                    ?: File(scopeDir, "mirror_latest/ce")
                val mirDry = RevDaemonClient.syncDaemonMirror(
                    context = context,
                    backend = backend,
                    sourceDir = "/data/user/${request.userId}/${app.packageName}",
                    mirrorDir = prevMirrorDir.absolutePath,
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

        val privilegeProvider: PrivilegeProvider =
            if (backend == RevDaemonClient.Backend.ROOT) RootPrivilegeProvider(context)
            else ShizukuPrivilegeProvider(context)

        val apkStageStartNs = System.nanoTime()
        val baseResult = appEngine.backupAppApk(
            app = app,
            request = request,
            sealMetadata = false,
            skipExternalParts = true,
            privilegeProvider = privilegeProvider,
            finalizeCommit = false
        ) { pct, phase, item ->
            onProgress((pct * 45) / 100, phase, item)
        }
        val baseRecord = baseResult.getOrElse { return@withContext Result.failure(it) }
        timer.record("apk_stage", (System.nanoTime() - apkStageStartNs) / 1_000_000L, baseRecord.sizeBytes)

        var finalized = false
        try {
            val res = runCatching {
                val backupDir = File(baseRecord.ref)
                val existingUnified = unified.inspectBackup(baseRecord.ref, effectivePass, includePending = true)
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

                // Reuse BackupPlanner to record explicit SKIPPED/ERR_UNAVAILABLE outcomes for parts unsupported in this mode (e.g. Shizuku + DATA/DATA_DE/PROFILES/SSAID)
                val requestedWithExtras = buildSet {
                    addAll(request.items)
                    if (request.includeSsaid) add(BackupItemType.SSAID)
                }
                val backupPlan = BackupPlanner.planAppBackup(app, requestedWithExtras, privilegeProvider)
                for (planned in backupPlan.parts) {
                    if (planned.status == PlanPartStatus.UNAVAILABLE_MODE) {
                        recordPart(
                            UnifiedBackupPart(
                                partId = planned.itemType.apiKey,
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_UNAVAILABLE",
                                errorMessage = planned.reason
                            )
                        )
                    }
                }
                if (request.includeNetpolicy && backend != RevDaemonClient.Backend.ROOT) {
                    recordPart(
                        UnifiedBackupPart(
                            partId = "netpolicy",
                            status = PartStatus.SKIPPED,
                            errorCode = "ERR_UNAVAILABLE",
                            errorMessage = "Capturing or restoring network policy requires Root."
                        )
                    )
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
                // Live non-disruptive backup (Swift Backup parity): SQLite WAL/journal consistency is preserved
                // without killing active apps, VPN tunnels, or background sessions during backup.
                onProgress(60, "archiving-data", app.packageName)
                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""

                val ceBytesEst = when {
                    cePath.isBlank() -> 0L
                    preMeasuredCeBytes >= 0L -> preMeasuredCeBytes
                    needStrictSpaceEstimate -> RevDaemonClient.measurePathBytes(context, backend, cePath)
                    else -> 0L
                }
                val deBytesEst = when {
                    dePath.isBlank() -> 0L
                    preMeasuredDeBytes >= 0L -> preMeasuredDeBytes
                    needStrictSpaceEstimate -> RevDaemonClient.measurePathBytes(context, backend, dePath)
                    else -> 0L
                }

                when (request.mode) {
                    BackupMode.SNAPSHOT -> {
                        val repoDir = File(store.backupsRoot, ".snapshot_repos/${app.packageName}")
                        if (cePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val ceSpace = if (ceBytesEst > 0L) store.checkFreeSpaceBytes(ceBytesEst) else Result.success(0L)
                            if (ceSpace.isFailure) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        status = PartStatus.FAILED,
                                        errorCode = "ERR_LOW_SPACE",
                                        errorMessage = ceSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                                        durationMs = System.currentTimeMillis() - t0,
                                        sourcePath = cePath
                                    )
                                )
                            } else {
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
                        }
                        if (dePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val deSpace = if (deBytesEst > 0L) store.checkFreeSpaceBytes(deBytesEst) else Result.success(0L)
                            if (deSpace.isFailure) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        status = PartStatus.FAILED,
                                        errorCode = "ERR_LOW_SPACE",
                                        errorMessage = deSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                                        durationMs = System.currentTimeMillis() - t0,
                                        sourcePath = dePath
                                    )
                                )
                            } else {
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
                    }

                    BackupMode.MIRROR -> {
                        if (request.encryptData) {
                            store.indexRepository.logDiagnostic(
                                "WARN",
                                "MIRROR",
                                app.packageName,
                                "Mirror mode stores 1:1 file trees without container encryption; use Full or Snapshot mode for encrypted app data."
                            )
                        }
                        val mirrorRoot = File(backupDir, "mirror_data").apply { mkdirs() }
                        if (cePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val ceSpace = if (ceBytesEst > 0L) store.checkFreeSpaceBytes(ceBytesEst) else Result.success(0L)
                            if (ceSpace.isFailure) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        status = PartStatus.FAILED,
                                        errorCode = "ERR_LOW_SPACE",
                                        errorMessage = ceSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                                        durationMs = System.currentTimeMillis() - t0,
                                        sourcePath = cePath
                                    )
                                )
                            } else {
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
                        }
                        if (dePath.isNotBlank()) {
                            val t0 = System.currentTimeMillis()
                            val deSpace = if (deBytesEst > 0L) store.checkFreeSpaceBytes(deBytesEst) else Result.success(0L)
                            if (deSpace.isFailure) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        status = PartStatus.FAILED,
                                        errorCode = "ERR_LOW_SPACE",
                                        errorMessage = deSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                                        durationMs = System.currentTimeMillis() - t0,
                                        sourcePath = dePath
                                    )
                                )
                            } else {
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
                    }

                    BackupMode.FULL -> {
                        val t0 = System.currentTimeMillis()
                        val totalDataEst = ceBytesEst + deBytesEst
                        val combinedSpace = if (totalDataEst > 0L) store.checkFreeSpaceBytes(totalDataEst) else Result.success(0L)
                        var effectiveCePath = cePath
                        var effectiveDePath = dePath
                        if (combinedSpace.isFailure) {
                            val errMsg = combinedSpace.exceptionOrNull()?.message ?: "ERR_LOW_SPACE: Low free space"
                            val dt = System.currentTimeMillis() - t0
                            val ceAloneFits = cePath.isNotBlank() && dePath.isNotBlank() &&
                                (ceBytesEst <= 0L || store.checkFreeSpaceBytes(ceBytesEst).isSuccess)
                            val deAloneFits = cePath.isNotBlank() && dePath.isNotBlank() && !ceAloneFits &&
                                (deBytesEst <= 0L || store.checkFreeSpaceBytes(deBytesEst).isSuccess)
                            if (ceAloneFits) {
                                effectiveDePath = ""
                                recordPart(UnifiedBackupPart("data_de", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = dePath))
                            } else if (deAloneFits) {
                                effectiveCePath = ""
                                recordPart(UnifiedBackupPart("data", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = cePath))
                            } else {
                                effectiveCePath = ""
                                effectiveDePath = ""
                                if (BackupItemType.DATA in request.items) {
                                    recordPart(UnifiedBackupPart("data", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = cePath))
                                }
                                if (BackupItemType.DATA_DE in request.items) {
                                    recordPart(UnifiedBackupPart("data_de", status = PartStatus.FAILED, errorCode = "ERR_LOW_SPACE", errorMessage = errMsg, durationMs = dt, sourcePath = dePath))
                                }
                            }
                        }
                        if (effectiveCePath.isNotBlank() || effectiveDePath.isNotBlank()) {
                        val dataExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                        val dataArchiveName = "data.$dataExt"
                        val dataArchiveFile = File(backupDir, dataArchiveName)

                        val daemonRes = RevDaemonClient.backupAppDataTree(
                            context = context,
                            backend = backend,
                            packageName = app.packageName,
                            sourceDataDir = effectiveCePath,
                            sourceDeDataDir = effectiveDePath,
                            outArchivePath = dataArchiveFile.absolutePath,
                            excludeCache = excludeCache,
                            passphrase = if (encryptData) effectivePass else "",
                            includeGlobs = includeGlobs,
                            excludeGlobs = excludeGlobs,
                            codecSpec = request.compression.apiKey
                        ) { pct, _, item, _, _ ->
                            onProgress(50 + (pct * 35) / 100, "archiving-data", item)
                        }
                        val dt = System.currentTimeMillis() - t0
                        val daemonArchiveSize = daemonRes.optLong("archiveSize", -1L).let {
                            if (it > 0L) it else if (dataArchiveFile.exists()) dataArchiveFile.length() else 0L
                        }
                        timer.record("data_pack", dt, daemonRes.optLong("bytes", daemonArchiveSize))
                        timer.mergeFromJson("data", daemonRes.optJSONObject("timings"))

                        if (daemonRes.optBoolean("ok", false) && daemonArchiveSize > 0L) {
                            val dataSize = daemonArchiveSize
                            totalSize += dataSize
                            val dataSha = daemonRes.optString("sha256", "").ifBlank {
                                if (dataArchiveFile.exists()) sha256OfFile(dataArchiveFile) else ""
                            }
                            if (effectiveCePath.isNotBlank() && "data" !in existingTypes) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data",
                                        archiveFile = dataArchiveName,
                                        sha256 = dataSha,
                                        sizeBytes = dataSize,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        sourcePath = effectiveCePath
                                    )
                                )
                            }
                            if (effectiveDePath.isNotBlank() && "data_de" !in existingTypes) {
                                recordPart(
                                    UnifiedBackupPart(
                                        partId = "data_de",
                                        archiveFile = dataArchiveName,
                                        sha256 = dataSha,
                                        sizeBytes = dataSize,
                                        status = PartStatus.SUCCESS,
                                        durationMs = dt,
                                        sourcePath = effectiveDePath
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
                            if (effectiveCePath.isNotBlank()) {
                                recordPart(UnifiedBackupPart("data", status = partStatus, errorCode = errCode, errorMessage = errMsg, durationMs = dt, sourcePath = effectiveCePath))
                            }
                            if (effectiveDePath.isNotBlank()) {
                                recordPart(UnifiedBackupPart("data_de", status = partStatus, errorCode = errCode, errorMessage = errMsg, durationMs = dt, sourcePath = effectiveDePath))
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
                    val estExtBytes = if (partLimitMb > 0 || needStrictSpaceEstimate) {
                        RevDaemonClient.measurePathBytes(context, backend, resolvedSubDir)
                    } else 0L
                    if (partLimitMb > 0 && estExtBytes > partLimitMb.toLong() * 1024L * 1024L) {
                        recordPart(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_PART_SIZE_LIMIT",
                                errorMessage = "Skipped: ${itemType.apiKey} (${RevVaultStore.formatBytes(estExtBytes)}) exceeds ${partLimitMb} MiB limit",
                                durationMs = System.currentTimeMillis() - t0,
                                sourcePath = subDir
                            )
                        )
                        continue
                    }
                    val extSpace = if (estExtBytes > 0L) store.checkFreeSpaceBytes(estExtBytes) else Result.success(0L)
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
                        excludeGlobs = excludeGlobs,
                        codecSpec = request.compression.apiKey
                    )
                    val dt = System.currentTimeMillis() - t0
                    val extArchiveSize = extRes.optLong("archiveSize", -1L).let {
                        if (it > 0L) it else if (extArchiveFile.exists()) extArchiveFile.length() else 0L
                    }
                    timer.record("ext_${itemType.apiKey}_pack", dt, extRes.optLong("bytes", extArchiveSize))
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

            // Capture ART Dex Profiles (/data/misc/profiles/cur/<userId>/<pkg> & ref/<pkg>) for zero-JIT fast launch
            if (BackupItemType.PROFILES in request.items &&
                backend == RevDaemonClient.Backend.ROOT &&
                BackupItemType.PROFILES.apiKey !in existingTypes
            ) {
                val t0 = System.currentTimeMillis()
                val profExt = RevArchiveEngine.archiveExtensionForCodec(request.compression.apiKey, encryptData)
                val profArchiveName = "profiles.$profExt"
                val profArchiveFile = File(backupDir, profArchiveName)
                val profRes = RevDaemonClient.backupArtProfiles(
                    context = context,
                    backend = backend,
                    packageName = app.packageName,
                    userId = request.userId,
                    outArchivePath = profArchiveFile.absolutePath,
                    passphrase = if (encryptData) effectivePass else ""
                )
                val dt = System.currentTimeMillis() - t0
                val profSize = profRes.optLong("archiveSize", -1L).let {
                    if (it > 0L) it else if (profArchiveFile.exists()) profArchiveFile.length() else 0L
                }
                timer.record("profiles_pack", dt, profSize)
                if (profRes.optBoolean("ok", false) && profSize > 0L) {
                    totalSize += profSize
                    val profSha = profRes.optString("sha256", "").ifBlank {
                        if (profArchiveFile.exists()) sha256OfFile(profArchiveFile) else ""
                    }
                    recordPart(
                        UnifiedBackupPart(
                            partId = BackupItemType.PROFILES.apiKey,
                            archiveFile = profArchiveName,
                            sha256 = profSha,
                            sizeBytes = profSize,
                            status = PartStatus.SUCCESS,
                            durationMs = dt,
                            sourcePath = "/data/misc/profiles/cur/${request.userId}/${app.packageName}"
                        )
                    )
                } else {
                    runCatching { profArchiveFile.delete() }
                    val isEmptyProf = profRes.optBoolean("empty", false) || profRes.optString("code") == "ERR_EMPTY"
                    recordPart(
                        UnifiedBackupPart(
                            partId = BackupItemType.PROFILES.apiKey,
                            status = if (isEmptyProf) PartStatus.SKIPPED else PartStatus.FAILED,
                            errorCode = profRes.optString("code", "ERR_PROFILES"),
                            errorMessage = profRes.optString("message", if (isEmptyProf) "No ART profile generated yet" else "ART profile backup failed"),
                            durationMs = dt
                        )
                    )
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
            extraFields.put("keystore_fingerprint", currentKeystoreFingerprint())
            extraFields.put("app_enabled_state", if (app.isEnabled) 1 else 3)

            // Run root/Shizuku metadata queries in parallel so per-app overhead stays ~150ms instead of 2s+
            val metaPermsStartNs = System.nanoTime()
            coroutineScope {
                val permsDeferred = if (BackupItemType.PERMISSIONS in request.items) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        runCatching {
                            if (systemManager != null) {
                                val opsD = async { systemManager.captureAppOpsBundle(app.packageName, backend, request.userId) }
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
                                val opsBundle = opsD.await()
                                val bat = batD.await()
                                val notif = notifD.await()
                                val xmlBlock = notifXmlD.await()
                                val notifChan = notifChanD.await()
                                val appLocales = localesD.await()
                                val accServices = accD.await()
                                val notifListeners = nlD.await()
                                val extraMeta = Triple(xmlBlock, notifChan, appLocales)
                                Triple(Triple(opsBundle, bat, notif), Triple(extraMeta, accServices, notifListeners), System.currentTimeMillis() - t0)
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
                        val uid = if (request.userId == 0) {
                            runCatching { store.env.packageManager.getApplicationInfo(app.packageName, 0).uid }.getOrDefault(-1)
                        } else {
                            RevDaemonClient.queryPackageState(context, backend, app.packageName, request.userId).optInt("uid", -1)
                        }
                        runCatching { systemManager.captureNetpolicy(uid) } to (System.currentTimeMillis() - t0)
                    }
                } else null

                val magiskDeferred = if ((request.includeMagiskDenyList || cfg.includeMagiskDenyList) &&
                    backend == RevDaemonClient.Backend.ROOT && systemManager != null
                ) {
                    async(Dispatchers.IO) {
                        val t0 = System.currentTimeMillis()
                        runCatching { systemManager.captureMagiskDenyList(app.packageName) } to (System.currentTimeMillis() - t0)
                    }
                } else null

                permsDeferred?.await()?.onSuccess { bundle ->
                    if (bundle != null) {
                        val (opsBundle, bat, notif) = bundle.first
                        val (ops, uidOps) = opsBundle
                        val (extraMeta, accServices, notifListeners) = bundle.second
                        val (xmlBlock, notifChan, appLocales) = extraMeta
                        if (ops.length() > 0) {
                            extraFields.put("appops", ops)
                            appopsCount = ops.length()
                        }
                        if (uidOps.length() > 0) {
                            extraFields.put("appops_uid", uidOps)
                            appopsCount += uidOps.length()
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
                        recordPart(UnifiedBackupPart(partId = "permissions", status = PartStatus.SUCCESS, durationMs = bundle.third))
                    } else {
                        recordPart(UnifiedBackupPart(partId = "permissions", status = PartStatus.SKIPPED, errorCode = "ERR_UNAVAILABLE", errorMessage = "System manager unavailable for permissions backup"))
                    }
                }?.onFailure { err ->
                    if (err is CancellationException) throw err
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
                        if (err is CancellationException) throw err
                        recordPart(UnifiedBackupPart("ssaid", status = PartStatus.FAILED, errorCode = "ERR_SSAID", errorMessage = err.message ?: "SSAID capture failed", durationMs = dt))
                    }
                }

                netpolicyDeferred?.await()?.let { (res, dt) ->
                    res.onSuccess { np ->
                        if (np != null) {
                            extraFields.put("netpolicy", np)
                            recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.SUCCESS, durationMs = dt))
                        } else {
                            recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.SKIPPED, errorMessage = "No netpolicy overrides", durationMs = dt))
                        }
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        recordPart(UnifiedBackupPart("netpolicy", status = PartStatus.FAILED, errorCode = "ERR_NETPOLICY", errorMessage = err.message ?: "Netpolicy capture failed", durationMs = dt))
                    }
                }

                magiskDeferred?.await()?.let { (res, dt) ->
                    res.onFailure { err -> if (err is CancellationException) throw err }
                    res.onSuccess { entries ->
                        if (entries.isNotEmpty()) {
                            extraFields.put("magisk_denylist", JSONArray(entries))
                            recordPart(UnifiedBackupPart("magisk_denylist", status = PartStatus.SUCCESS, durationMs = dt))
                        }
                    }
                }
            }
            timer.record("meta_perms_parallel", (System.nanoTime() - metaPermsStartNs) / 1_000_000L)

            extraFields.put("engine", "revcore-daemon")
            extraFields.put("items", JSONArray(existingTypes.toList()))
            extraFields.put("items_meta", itemsMeta)

                val prevMeta = existingUnified?.appMeta
                val hasEncryptedPayload = existingUnified?.encrypted == true ||
                    (encryptData && request.mode != BackupMode.MIRROR)
                val mergedBackupSpans = linkedMapOf<String, Long>().apply {
                    partsList.forEach { put(it.partId, it.durationMs) }
                    putAll(timer.toDurationMap())
                }
                val commitStartNs = System.nanoTime()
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
                        encrypted = hasEncryptedPayload,
                        verified = true,
                        sizeBytes = totalSize,
                        parts = partsList,
                        timingSpans = mergedBackupSpans,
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
                    passphrase = if (hasEncryptedPayload) effectivePass else "",
                    extraRawFields = extraFields,
                    finalizeCommit = true
                )
                timer.record("manifest_commit", (System.nanoTime() - commitStartNs) / 1_000_000L)
                finalized = true

                RevRecoveryKit.writeRecoveryKit(
                    targetDir = backupDir,
                    packageName = app.packageName,
                    compression = request.compression.apiKey,
                    encrypted = hasEncryptedPayload
                )
                runCatching { File(scopeDir, ".scan_marker").writeText(System.currentTimeMillis().toString()) }

                onProgress(100, "verified", committed.succeededPartIds.joinToString("+"))
                val finalSpans = linkedMapOf<String, Long>().apply {
                    putAll(mergedBackupSpans)
                    putAll(timer.toDurationMap())
                }
                committed.toBackupRecord().copy(timingSpans = finalSpans)
            }
            res.onFailure { if (it is CancellationException) throw it }
            res
        } finally {
            if (!finalized) {
                runCatching { File(baseRecord.ref).deleteRecursively() }
            }
        }
    }

    private suspend fun verifyInstalledAndResolveUid(
        pkg: String,
        userId: Int,
        backend: RevDaemonClient.Backend
    ): Int {
        val pmUid = if (userId == 0) {
            runCatching { store.env.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
        } else -1
        if (userId == 0 && pmUid > 0) return pmUid

        val state = RevDaemonClient.queryPackageState(context, backend, pkg, userId)
        val installed = state.optBoolean("installed", false)
        val hidden = state.optBoolean("hidden", false)
        val daemonUid = state.optInt("uid", -1)

        if ((userId == 0 && pmUid <= 0 && installed) || (hidden && !installed)) {
            error("ERR_PACKAGE_HIDDEN: Package $pkg is hidden from PackageManager queries, but is visible through elevated verification. Stopping restore.")
        }
        if (!installed) {
            error("ERR_PACKAGE_NOT_INSTALLED: Package $pkg is not installed for user $userId. Install the APK first.")
        }
        if (daemonUid <= 0) {
            error("ERR_UID_NOT_FOUND: Cannot resolve current UID for installed package $pkg.")
        }
        return daemonUid
    }

    private suspend fun waitForAppDataDir(
        pkg: String,
        userId: Int,
        backend: RevDaemonClient.Backend
    ) {
        if (backend != RevDaemonClient.Backend.ROOT) return
        val ceDir = "/data/user/$userId/$pkg"
        repeat(12) { attempt ->
            val listed = RevDaemonClient.listDir(context, backend, ceDir)
            if (listed.optBoolean("ok", false)) return
            if (attempt < 11) delay(200)
        }
    }

    private fun appendSkippedDependentParts(
        wantedKeys: Set<String>,
        includeSsaid: Boolean,
        includeNetpolicy: Boolean,
        partOutcomes: MutableList<PartOutcome>
    ) {
        val rem = buildSet {
            addAll(wantedKeys - "apk")
            if (includeSsaid) add("ssaid")
            if (includeNetpolicy) add("netpolicy")
        }
        for (key in rem) {
            if (partOutcomes.none { it.partId == key }) {
                partOutcomes.add(
                    PartOutcome(
                        partId = key,
                        label = key.uppercase(),
                        status = PartOutcomeStatus.SKIPPED,
                        errorCode = "ERR_NOT_INSTALLED",
                        errorMessage = "App must be installed to restore other data parts"
                    )
                )
            }
        }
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
        targetUserIdOverride: Int = -1,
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
        targetUserIdOverride = targetUserIdOverride,
        onProgress = onProgress
    ).fold(
        onSuccess = { outcome ->
            if (outcome.runStatus == OperationRunStatus.FAILED) {
                val errMsg = outcome.partResults
                    .firstOrNull { it.status == PartOutcomeStatus.FAILED }
                    ?.errorMessage
                    ?.ifBlank { outcome.summary }
                    ?: outcome.summary
                Result.failure(IllegalStateException(errMsg))
            } else {
                Result.success(outcome.summary)
            }
        },
        onFailure = { Result.failure(it) }
    )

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
        allowInteractiveFallback: Boolean = true,
        isBatchRestore: Boolean = false,
        targetUserIdOverride: Int = -1,
        installMutex: Mutex? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val timer = StageTimer()
        val unsealStartNs = System.nanoTime()
        val dir = File(ref)
        if (com.revbackup.core.sba.SbaLayoutManager.isSbaBackupDir(dir) &&
            !com.revbackup.core.sba.SbaLayoutManager.isLegacyBackupDir(dir)
        ) {
            if (!com.revbackup.core.sba.RevNativeBridge.isAvailable) {
                com.revbackup.core.sba.SbaLayoutManager.logNativeFallbackOnce {
                    android.util.Log.w("RevBackup", it)
                }
            }
            return@withContext com.revbackup.core.sba.SbaLiveEngine.restoreAppPrivilegedSba(
                store = store,
                dir = dir,
                passphrase = passphrase,
                selectedItems = selectedItems,
                backend = backend,
                installer = installer,
                spoofInstaller = spoofInstaller,
                includeSsaid = includeSsaid,
                allowDowngrade = allowDowngrade,
                inPlaceDowngrade = inPlaceDowngrade,
                isBatchRestore = isBatchRestore,
                targetUserIdOverride = targetUserIdOverride,
                installMutex = installMutex,
                onProgress = onProgress
            )
        }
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
        timer.record("unseal", (System.nanoTime() - unsealStartNs) / 1_000_000L)

        val skipReason = RevSecurityGuards.skipReasonForPackage(
            packageName = pkg,
            activeMode = privilegeModeForBackend(backend),
            selfPackage = context.packageName,
            shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
        )
        if (skipReason != null) {
            return@withContext Result.failure(IllegalStateException("ERR_SKIPPED_PACKAGE: $skipReason"))
        }

        val cfg = store.readConfig()
        val resolvedTargetUserId = if (targetUserIdOverride >= 0) {
            targetUserIdOverride
        } else {
            manifest.optInt("user_id", manifest.optInt("user", 0))
        }
        val originalInstaller = manifest.optString("installer_package", "")
        val targetInstaller = cfg.resolveTargetInstaller(spoofInstaller, originalInstaller)
        val effectiveSelectedItems = if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems
        val wantedKeys = effectiveSelectedItems.map { it.apiKey }.toSet()

        val partOutcomes = mutableListOf<PartOutcome>()
        val timingSpans = linkedMapOf<String, Long>()
        var baseMsg = "Data-only restore for $pkg"

        val hasOtherRequestedParts = (wantedKeys - "apk").isNotEmpty() || includeSsaid || includeNetpolicy
        val wasInstalledBeforeApk = runCatching {
            verifyInstalledAndResolveUid(pkg, resolvedTargetUserId, backend) > 0
        }.getOrDefault(false)

        // 1. Install APK FIRST (without touching external/obb/media yet)
        if ("apk" in wantedKeys) {
            val apkStart = System.currentTimeMillis()
            val apkRes = appEngine.restoreAppLocalWithOutcomes(
                ref = ref,
                passphrase = resolvedPassphrase,
                selectedItems = setOf(BackupItemType.APK),
                installer = installer,
                silentBackend = backend,
                installerPackage = targetInstaller,
                allowDowngrade = allowDowngrade || cfg.allowBatchApkDowngrades,
                inPlaceDowngrade = inPlaceDowngrade || cfg.inPlaceApkDowngrades,
                allowInteractiveFallback = allowInteractiveFallback,
                skipUnavailablePlanning = true,
                targetUserIdOverride = resolvedTargetUserId,
                preUnsealedManifestJson = manifest,
                preMatchedPassphrase = resolvedPassphrase,
                hasDependentParts = hasOtherRequestedParts,
                installMutex = installMutex
            ) { pct, phase, item ->
                onProgress((pct * 60) / 100, phase, item)
            }
            val apkElapsed = System.currentTimeMillis() - apkStart
            val apkOutcome = apkRes.getOrElse { err ->
                if (err is CancellationException) throw err
                val errMsg = err.message ?: "APK restore failed"
                partOutcomes.add(
                    PartOutcome(
                        partId = "apk",
                        label = "APK",
                        status = PartOutcomeStatus.FAILED,
                        durationMs = apkElapsed,
                        errorCode = "ERR_APK_RESTORE",
                        errorMessage = errMsg
                    )
                )
                appendSkippedDependentParts(wantedKeys, includeSsaid, includeNetpolicy, partOutcomes)
                return@withContext Result.success(
                    RestoreExecutionOutcome(
                        summary = errMsg,
                        partResults = partOutcomes,
                        runStatus = OperationRunStatus.FAILED,
                        timingSpans = mapOf("apk" to apkElapsed)
                    )
                )
            }
            timingSpans["apk"] = apkElapsed
            timer.record("apk_restore", apkElapsed)
            timer.recordAll(apkOutcome.stageTimings)
            val apkPart = apkOutcome.partResults.firstOrNull { it.partId == "apk" }
            val apkFailed = apkOutcome.runStatus == OperationRunStatus.FAILED || apkPart?.status == PartOutcomeStatus.FAILED
            if (apkFailed) {
                val failMsg = apkPart?.errorMessage?.ifBlank { apkOutcome.summary } ?: apkOutcome.summary
                val recordedFailPart = apkPart ?: PartOutcome(
                    partId = "apk",
                    label = "APK",
                    status = PartOutcomeStatus.FAILED,
                    durationMs = apkElapsed,
                    errorCode = "ERR_APK_RESTORE",
                    errorMessage = failMsg
                )
                partOutcomes.add(recordedFailPart)
                val canContinueOnInstalledApp = hasOtherRequestedParts &&
                    recordedFailPart.errorCode.contains("DOWNGRADE") &&
                    runCatching { verifyInstalledAndResolveUid(pkg, resolvedTargetUserId, backend) }.getOrDefault(-1) > 0
                if (!canContinueOnInstalledApp) {
                    appendSkippedDependentParts(wantedKeys, includeSsaid, includeNetpolicy, partOutcomes)
                    return@withContext Result.success(
                        RestoreExecutionOutcome(
                            summary = failMsg,
                            partResults = partOutcomes,
                            runStatus = OperationRunStatus.FAILED,
                            timingSpans = timingSpans
                        )
                    )
                }
                baseMsg = "APK downgrade failed; continuing data restore for $pkg"
            } else {
                partOutcomes.add(
                    apkPart ?: PartOutcome(
                        partId = "apk",
                        label = "APK",
                        status = PartOutcomeStatus.SUCCESS,
                        durationMs = apkElapsed
                    )
                )
                baseMsg = apkOutcome.summary
            }
        }

        val outRes = runCatching {
            val userId = resolvedTargetUserId
            var workingPass = resolvedPassphrase.ifBlank { resolvePassphrase(pkg) }
            val itemsMeta = manifest.optJSONArray("items_meta") ?: manifest.optJSONArray("parts") ?: JSONArray()
            val extraSummary = mutableListOf<String>()
            var restoredDataArchive = false

            val nonApkKeys = wantedKeys - "apk"
            val needsInstalledPackage = nonApkKeys.isNotEmpty() || includeSsaid || includeNetpolicy || deepSpoof || asSystem
            val uidResult = if (needsInstalledPackage) {
                timer.measure("uid_check") {
                    runCatching { verifyInstalledAndResolveUid(pkg, userId, backend) }
                }
            } else {
                Result.success(-1)
            }
            if (needsInstalledPackage && uidResult.isFailure) {
                val notInstErr = uidResult.exceptionOrNull()?.message
                    ?: "ERR_PACKAGE_NOT_INSTALLED: App must be installed to restore other data parts"
                appendSkippedDependentParts(wantedKeys, includeSsaid, includeNetpolicy, partOutcomes)
                return@runCatching RestoreExecutionOutcome(
                    summary = notInstErr,
                    partResults = partOutcomes,
                    runStatus = OperationRunStatus.FAILED,
                    timingSpans = timingSpans,
                    stageTimings = timer.snapshot()
                )
            }
            if ("apk" in wantedKeys && needsInstalledPackage && backend == RevDaemonClient.Backend.ROOT) {
                timer.measure("wait_data_dir") {
                    waitForAppDataDir(pkg, userId, backend)
                }
            }
            val currentUid = uidResult.getOrDefault(-1)
            val currentCacheGid = if (currentUid >= 10_000 && (currentUid % 100_000) in 10_000..19_999) {
                currentUid + 10_000
            } else {
                -1
            }

            // Record explicit SKIPPED/ERR_UNAVAILABLE outcomes for parts unsupported by active privilege mode (e.g. Shizuku + DATA/DATA_DE/SSAID)
            val unavailableIds = mutableSetOf<String>()
            val privilegeProvider: PrivilegeProvider =
                if (backend == RevDaemonClient.Backend.ROOT) RootPrivilegeProvider(context)
                else ShizukuPrivilegeProvider(context)
            val unifiedMf = UnifiedManifestCodec.fromJson(manifest, dir, BackupKind.APP)
            val restorePlan = BackupPlanner.planAppRestore(
                record = unifiedMf.toBackupRecord(),
                requestedItems = effectiveSelectedItems,
                provider = privilegeProvider
            )
            for (planned in restorePlan.parts) {
                if (planned.itemType != BackupItemType.APK && planned.status == PlanPartStatus.UNAVAILABLE_MODE) {
                    unavailableIds.add(planned.itemType.apiKey)
                    partOutcomes.add(
                        PartOutcome(
                            partId = planned.itemType.apiKey,
                            label = planned.itemType.label,
                            status = PartOutcomeStatus.SKIPPED,
                            errorCode = "ERR_UNAVAILABLE",
                            errorMessage = planned.reason
                        )
                    )
                }
            }
            if (includeSsaid && backend != RevDaemonClient.Backend.ROOT && partOutcomes.none { it.partId == "ssaid" }) {
                unavailableIds.add("ssaid")
                partOutcomes.add(
                    PartOutcome(
                        partId = "ssaid",
                        label = "SSAID",
                        status = PartOutcomeStatus.SKIPPED,
                        errorCode = "ERR_UNAVAILABLE",
                        errorMessage = "Capturing or restoring per-app Android ID (SSAID) requires Root."
                    )
                )
            }
            if (includeNetpolicy && backend != RevDaemonClient.Backend.ROOT && partOutcomes.none { it.partId == "netpolicy" }) {
                unavailableIds.add("netpolicy")
                partOutcomes.add(
                    PartOutcome(
                        partId = "netpolicy",
                        label = "Network Policy",
                        status = PartOutcomeStatus.SKIPPED,
                        errorCode = "ERR_UNAVAILABLE",
                        errorMessage = "Capturing or restoring network policy requires Root."
                    )
                )
            }

            var packageForceStopped = false
            suspend fun ensureForceStoppedOnce() {
                if (!packageForceStopped) {
                    timer.measure("force_stop") {
                        RevDaemonClient.forceStop(context, backend, pkg, userId)
                    }
                    packageForceStopped = true
                }
            }
            var disabledForExtRestore = false
            val savedEnabledState = manifest.optInt("app_enabled_state", 1)
            var postMetaApplied = false

            var cancelledDuringParts: CancellationException? = null
            try {
            for (i in 0 until itemsMeta.length()) {
                val io = itemsMeta.getJSONObject(i)
                val type = io.optString("type", io.optString("part_id"))
                val statusStr = io.optString("status", "SUCCESS")
                if (statusStr.equals("FAILED", ignoreCase = true) || statusStr.equals("SKIPPED", ignoreCase = true)) continue
                if (type !in wantedKeys || type in unavailableIds || type == "apk") continue
                if (isBatchRestore && pkg == "com.google.android.gms" && (type == "data" || type == "data_de")) {
                    val gmsMsg = "Skipping Play services data in batch restore."
                    runCatching { store.indexRepository.logDiagnostic("INFO", "RESTORE", pkg, gmsMsg) }
                    extraSummary.add(gmsMsg)
                    partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SKIPPED, errorCode = "ERR_GMS_BATCH_SKIP", errorMessage = gmsMsg))
                    continue
                }
                val daemonKind = io.optString("daemon", when {
                    io.optString("snapshot_id").isNotBlank() -> "revcore-snapshot"
                    io.optString("mirror_dir").isNotBlank() -> "revcore-mirror"
                    type in setOf("data", "data_de", "external", "obb", "media", "profiles") -> "revcore"
                    else -> ""
                })

                val partStart = System.currentTimeMillis()
                runCatching {
                    when (daemonKind) {
                        "revcore-snapshot" -> {
                            if ((type == "data" || type == "data_de") && backend == RevDaemonClient.Backend.ROOT) {
                                if (currentUid <= 0) error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                val estBytes = io.optLong("size", io.optLong("size_bytes", 0L))
                                val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                                checkDestinationSpace(targetPath, estBytes, cfg).getOrThrow()
                                ensureForceStoppedOnce()
                                val repoPath = io.optString("snapshot_repo")
                                suspend fun attemptSnapshotRestore(pass: String): JSONObject =
                                    RevDaemonClient.restoreDaemonSnapshot(
                                        context = context,
                                        backend = backend,
                                        repoDir = repoPath,
                                        snapshotId = io.optString("snapshot_id"),
                                        targetDir = targetPath,
                                        targetUid = currentUid,
                                        targetGid = currentUid,
                                        restoreSelinux = true,
                                        cleanRestore = cleanRestore,
                                        passphrase = pass
                                    )
                                var snapRes = attemptSnapshotRestore(workingPass)
                                if (!snapRes.optBoolean("ok", false) &&
                                    snapRes.optString("code") == "ERR_WRONG_PASSWORD" &&
                                    oldPasses.isNotEmpty()
                                ) {
                                    val sampleEncChunk = File(repoPath, "chunks")
                                        .takeIf { it.isDirectory }
                                        ?.walkTopDown()
                                        ?.firstOrNull { it.isFile && !it.name.endsWith(".tmp") && RevVaultCrypto.isEncryptedContainer(it) }
                                    val fallbackPass = sampleEncChunk?.let {
                                        RevPasswordKeyring.resolveWorkingPassphrase(it, oldPasses)?.first
                                    } ?: oldPasses.firstOrNull { cand ->
                                        attemptSnapshotRestore(cand).also { r -> snapRes = r }.optBoolean("ok", false)
                                    }
                                    if (!fallbackPass.isNullOrBlank()) {
                                        workingPass = fallbackPass
                                        if (!snapRes.optBoolean("ok", false)) {
                                            snapRes = attemptSnapshotRestore(fallbackPass)
                                        }
                                    }
                                }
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
                                val estBytes = io.optLong("size", io.optLong("size_bytes", 0L))
                                val targetPath = if (type == "data") "/data/user/$userId/$pkg" else "/data/user_de/$userId/$pkg"
                                checkDestinationSpace(targetPath, estBytes, cfg).getOrThrow()
                                ensureForceStoppedOnce()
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
                            if (arcName.isBlank() || !arcFile.exists()) {
                                error("ERR_NOT_FOUND: Archive missing: $arcName")
                            }
                            val estBytes = io.optLong("size", io.optLong("size_bytes", arcFile.length())).coerceAtLeast(arcFile.length())
                            if ((type == "data" || type == "data_de") && !restoredDataArchive && backend == RevDaemonClient.Backend.ROOT) {
                                restoredDataArchive = true
                                if (currentUid <= 0) {
                                    error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                }
                                timer.measure("data_space") {
                                    checkDestinationSpace("/data", estBytes, cfg).getOrThrow()
                                }
                                ensureForceStoppedOnce()
                                val ceTarget = if ("data" in wantedKeys && "data" !in unavailableIds) "/data/user/$userId/$pkg" else ""
                                val deTarget = if ("data_de" in wantedKeys && "data_de" !in unavailableIds) "/data/user_de/$userId/$pkg" else ""
                                val daemonArcPath = RevPathResolver.resolvePrivilegedPath(
                                    rawPath = arcFile.absolutePath,
                                    userId = userId,
                                    isRooted = (backend == RevDaemonClient.Backend.ROOT)
                                )
                                val isEncData = RevVaultCrypto.isEncryptedContainer(arcFile)
                                suspend fun attemptDaemonDataRestore(pass: String): JSONObject =
                                    RevDaemonClient.restoreAppDataTree(
                                        context = context,
                                        backend = backend,
                                        packageName = pkg,
                                        archivePath = daemonArcPath,
                                        targetDataDir = ceTarget,
                                        targetDeDataDir = deTarget,
                                        targetUid = currentUid,
                                        targetGid = currentUid,
                                        cacheGid = currentCacheGid,
                                        restoreSelinux = true,
                                        cleanRestore = cleanRestore,
                                        passphrase = pass,
                                        expectedSha256 = ""
                                    ) { pct, _, item, _, _ ->
                                        onProgress(65 + (pct * 25) / 100, "restoring-data", item)
                                    }
                                var res = attemptDaemonDataRestore(if (isEncData) workingPass else "")
                                if (!res.optBoolean("ok", false) &&
                                    isEncData &&
                                    res.optString("code") == "ERR_WRONG_PASSWORD" &&
                                    oldPasses.isNotEmpty()
                                ) {
                                    val fallbackPass = RevPasswordKeyring.resolveWorkingPassphrase(arcFile, oldPasses)?.first
                                    if (!fallbackPass.isNullOrBlank()) {
                                        workingPass = fallbackPass
                                        res = attemptDaemonDataRestore(fallbackPass)
                                    }
                                }
                                if (!res.optBoolean("ok", false)) {
                                    error(res.optString("message", "Data restore failed via RevCore daemon"))
                                }
                                val restoredEntries = res.optInt("entries", 0)
                                if (restoredEntries == 0 && arcFile.length() > 0L) {
                                    error("ERR_EMPTY_ARCHIVE: Archive $arcName extracted 0 entries")
                                }
                                val modeTag = if (cleanRestore) "clean" else "merged"
                                extraSummary.add("app data ($restoredEntries entries, $modeTag)")
                                val dt = System.currentTimeMillis() - partStart
                                val bytes = res.optLong("bytes", arcFile.length())
                                timer.record("data_restore", dt, bytes)
                                timer.mergeFromJson("data", res.optJSONObject("timings"))
                                if (ceTarget.isNotBlank()) {
                                    timingSpans["data"] = dt
                                    partOutcomes.add(PartOutcome("data", "App Data", PartOutcomeStatus.SUCCESS, bytes, dt))
                                }
                                if (deTarget.isNotBlank()) {
                                    timingSpans["data_de"] = dt
                                    partOutcomes.add(PartOutcome("data_de", "Device-Protected Data", PartOutcomeStatus.SUCCESS, 0L, dt))
                                }
                            } else if (type == "external" || type == "obb" || type == "media") {
                                val defaultSub = when (type) {
                                    "external" -> "Android/data/$pkg"
                                    "obb" -> "Android/obb/$pkg"
                                    else -> "Android/media/$pkg"
                                }
                                val targetPath = "/storage/emulated/$userId/$defaultSub"
                                checkDestinationSpace(targetPath, estBytes, cfg).getOrThrow()
                                ensureForceStoppedOnce()
                                if (type == "external" && !wasInstalledBeforeApk && !disabledForExtRestore) {
                                    disabledForExtRestore = RevDaemonClient.setPackageEnabledState(context, backend, pkg, userId, 3)
                                }
                                val extUid = if (type == "media") 1023 else (if (currentUid > 0) currentUid else 1023)
                                val extGid = when (type) {
                                    "external" -> 1078 // AID_EXT_DATA_RW
                                    "obb" -> 1079      // AID_EXT_OBB_RW
                                    else -> 1023       // AID_MEDIA_RW
                                }
                                val cleanArcName = arcName.lowercase().removeSuffix(".rvb2").removeSuffix(".enc")
                                val dt: Long
                                val bytesOut: Long
                                if (cleanArcName.endsWith(".zip")) {
                                    val zipStageDir = File(store.backupsRoot, ".tmp_ext_stage_${System.currentTimeMillis()}_$type").apply { mkdirs() }
                                    try {
                                        val isEncZip = RevVaultCrypto.isEncryptedContainer(arcFile)
                                        val rawBase: InputStream = BufferedInputStream(FileInputStream(arcFile), 256 * 1024)
                                        val canonicalStage = zipStageDir.canonicalPath + File.separator
                                        var extractedCount = 0
                                        var extractedBytes = 0L
                                        rawBase.use { rawIn ->
                                            val nonClosingRaw = object : InputStream() {
                                                override fun read(): Int = rawIn.read()
                                                override fun read(b: ByteArray, off: Int, len: Int): Int = rawIn.read(b, off, len)
                                                override fun available(): Int = rawIn.available()
                                                override fun close() {}
                                            }
                                            val zipIn = try {
                                                if (isEncZip) {
                                                    val dec = RevPasswordKeyring.openDecryptingStreamOverRawWithFallback(
                                                        fileForProbe = arcFile,
                                                        rawStream = nonClosingRaw,
                                                        primaryPassphrase = workingPass,
                                                        oldPasswords = oldPasses
                                                    )
                                                    if (dec.matchedPassphrase.isNotBlank()) workingPass = dec.matchedPassphrase
                                                    dec.stream
                                                } else {
                                                    nonClosingRaw
                                                }
                                            } catch (e: Throwable) {
                                                if (RevPasswordKeyring.isWrongPasswordError(e)) {
                                                    error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive for $type")
                                                }
                                                throw e
                                            }
                                            try {
                                                zipIn.use { decOrRaw ->
                                                    val nonClosingDec = object : InputStream() {
                                                        override fun read(): Int = decOrRaw.read()
                                                        override fun read(b: ByteArray, off: Int, len: Int): Int = decOrRaw.read(b, off, len)
                                                        override fun available(): Int = decOrRaw.available()
                                                        override fun close() {}
                                                    }
                                                    ZipInputStream(nonClosingDec).use { zis ->
                                                        var entry = zis.nextEntry
                                                        val buf = ByteArray(256 * 1024)
                                                        while (entry != null) {
                                                            val safeRel = RevSecurityGuards.sanitizeArchiveEntry(entry.name)
                                                            if (!safeRel.isNullOrBlank()) {
                                                                val outF = File(zipStageDir, safeRel)
                                                                if (!outF.canonicalPath.startsWith(canonicalStage)) {
                                                                    error("ERR_UNSAFE_ARCHIVE: Zip entry escaped staging root: ${entry.name}")
                                                                }
                                                                if (entry.isDirectory) {
                                                                    outF.mkdirs()
                                                                } else {
                                                                    outF.parentFile?.mkdirs()
                                                                    FileOutputStream(outF).use { fos ->
                                                                        while (true) {
                                                                            val n = zis.read(buf)
                                                                            if (n <= 0) break
                                                                            fos.write(buf, 0, n)
                                                                            extractedBytes += n
                                                                        }
                                                                    }
                                                                    extractedCount++
                                                                }
                                                            }
                                                            zis.closeEntry()
                                                            entry = zis.nextEntry
                                                        }
                                                    }
                                                    val aeadDrain = ByteArray(64 * 1024)
                                                    while (decOrRaw.read(aeadDrain) >= 0) {
                                                        // authenticate final AEAD chunk
                                                    }
                                                }
                                            } catch (e: Throwable) {
                                                if (RevPasswordKeyring.isWrongPasswordError(e)) {
                                                    error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive for $type (${e.message})")
                                                }
                                                throw e
                                            }
                                        }
                                        if (extractedCount == 0 && arcFile.length() > 0L) {
                                            error("ERR_EMPTY_ARCHIVE: Zip archive $arcName extracted 0 entries")
                                        }
                                        val mirRes = RevDaemonClient.syncDaemonMirror(
                                            context = context,
                                            backend = backend,
                                            sourceDir = zipStageDir.absolutePath,
                                            mirrorDir = targetPath,
                                            excludeCache = false,
                                            deleteExtraneous = cleanRestore,
                                            dryRun = false,
                                            targetUid = extUid,
                                            targetGid = extGid,
                                            restoreSelinux = true
                                        )
                                        if (!mirRes.optBoolean("ok", false)) {
                                            error(mirRes.optString("message", "$type mirror sync failed"))
                                        }
                                        dt = System.currentTimeMillis() - partStart
                                        bytesOut = extractedBytes.coerceAtLeast(arcFile.length())
                                    } finally {
                                        runCatching { zipStageDir.deleteRecursively() }
                                    }
                                } else {
                                    val isEncExt = RevVaultCrypto.isEncryptedContainer(arcFile)
                                    val daemonExtArcPath = RevPathResolver.resolvePrivilegedPath(
                                        rawPath = arcFile.absolutePath,
                                        userId = userId,
                                        isRooted = (backend == RevDaemonClient.Backend.ROOT)
                                    )
                                    suspend fun attemptExtRestore(pass: String): JSONObject =
                                        RevDaemonClient.restoreAppDataTree(
                                            context = context,
                                            backend = backend,
                                            packageName = pkg,
                                            archivePath = daemonExtArcPath,
                                            targetDataDir = targetPath,
                                            targetDeDataDir = "",
                                            targetUid = extUid,
                                            targetGid = extGid,
                                            restoreSelinux = true,
                                            cleanRestore = cleanRestore,
                                            passphrase = pass,
                                            expectedSha256 = ""
                                        )
                                    var res = attemptExtRestore(if (isEncExt) workingPass else "")
                                    if (!res.optBoolean("ok", false) &&
                                        isEncExt &&
                                        res.optString("code") == "ERR_WRONG_PASSWORD" &&
                                        oldPasses.isNotEmpty()
                                    ) {
                                        val fallbackPass = RevPasswordKeyring.resolveWorkingPassphrase(arcFile, oldPasses)?.first
                                        if (!fallbackPass.isNullOrBlank()) {
                                            workingPass = fallbackPass
                                            res = attemptExtRestore(fallbackPass)
                                        }
                                    }
                                    dt = System.currentTimeMillis() - partStart
                                    if (!res.optBoolean("ok", false)) {
                                        error(res.optString("message", "$type restore failed"))
                                    }
                                    val extEntries = res.optInt("entries", 0)
                                    if (extEntries == 0 && arcFile.length() > 0L) {
                                        error("ERR_EMPTY_ARCHIVE: Archive $arcName extracted 0 entries for $type")
                                    }
                                    bytesOut = res.optLong("bytes", arcFile.length())
                                }
                                extraSummary.add(type)
                                timingSpans[type] = dt
                                timer.record("ext_${type}_restore", dt, bytesOut)
                                partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.SUCCESS, bytesOut, dt))
                            } else if (type == "profiles" && backend == RevDaemonClient.Backend.ROOT) {
                                if (currentUid <= 0) {
                                    error("ERR_UID_NOT_FOUND: Cannot resolve current UID for $pkg")
                                }
                                val isEncProf = RevVaultCrypto.isEncryptedContainer(arcFile)
                                val daemonProfArcPath = RevPathResolver.resolvePrivilegedPath(
                                    rawPath = arcFile.absolutePath,
                                    userId = userId,
                                    isRooted = true
                                )
                                suspend fun attemptProfRestore(pass: String): JSONObject =
                                    RevDaemonClient.restoreArtProfiles(
                                        context = context,
                                        backend = backend,
                                        packageName = pkg,
                                        userId = userId,
                                        targetUid = currentUid,
                                        archivePath = daemonProfArcPath,
                                        passphrase = pass,
                                        expectedSha256 = ""
                                    )
                                var res = attemptProfRestore(if (isEncProf) workingPass else "")
                                if (!res.optBoolean("ok", false) &&
                                    isEncProf &&
                                    res.optString("code") == "ERR_WRONG_PASSWORD" &&
                                    oldPasses.isNotEmpty()
                                ) {
                                    val fallbackPass = RevPasswordKeyring.resolveWorkingPassphrase(arcFile, oldPasses)?.first
                                    if (!fallbackPass.isNullOrBlank()) {
                                        workingPass = fallbackPass
                                        res = attemptProfRestore(fallbackPass)
                                    }
                                }
                                val dt = System.currentTimeMillis() - partStart
                                if (!res.optBoolean("ok", false)) {
                                    error(res.optString("message", "ART profile restore failed"))
                                }
                                extraSummary.add("ART profiles")
                                timingSpans["profiles"] = dt
                                timer.record("profiles_restore", dt, res.optLong("bytes", arcFile.length()))
                                partOutcomes.add(
                                    PartOutcome(
                                        partId = "profiles",
                                        label = BackupItemType.PROFILES.label,
                                        status = PartOutcomeStatus.SUCCESS,
                                        bytesProcessed = res.optLong("bytes", arcFile.length()),
                                        durationMs = dt
                                    )
                                )
                            }
                        }
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val dt = System.currentTimeMillis() - partStart
                    val msg = err.message ?: "$type restore failed"
                    val code = if (msg.startsWith("ERR_")) msg.substringBefore(":") else "ERR_${type.uppercase()}"
                    if ((type == "data" || type == "data_de") && restoredDataArchive) {
                        if ("data" in wantedKeys && partOutcomes.none { it.partId == "data" }) {
                            partOutcomes.add(PartOutcome("data", "App Data", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = code, errorMessage = msg))
                        }
                        if ("data_de" in wantedKeys && partOutcomes.none { it.partId == "data_de" }) {
                            partOutcomes.add(PartOutcome("data_de", "Device-Protected Data", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = code, errorMessage = msg))
                        }
                    } else {
                        partOutcomes.add(PartOutcome(type, type.uppercase(), PartOutcomeStatus.FAILED, durationMs = dt, errorCode = code, errorMessage = msg))
                    }
                }
            }
            } catch (ce: CancellationException) {
                cancelledDuringParts = ce
            } finally {
                if (disabledForExtRestore && savedEnabledState != 3) {
                    withContext(NonCancellable) {
                        runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, userId, 1) }
                    }
                }
            }

            // Swift Backup parity: restore permissions/AppOps/SSAID/notif-channels/accessibility
            // even on cancel if the package is already installed.
            suspend fun restorePostInstallMetadata() {
                if (postMetaApplied) return
                postMetaApplied = true
            if ("permissions" in wantedKeys && "permissions" !in unavailableIds) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val permMode = cfg.runtimePermissionsRestoreMode.lowercase()
                    var appliedOkCount = 0
                    val permFailures = mutableListOf<String>()

                    if (cfg.testPdras) {
                        store.indexRepository.logDiagnostic(
                            level = "DEBUG",
                            category = "PDRA",
                            tag = pkg,
                            message = "PDRA restore check: permMode=$permMode, restoreSpecialData=${cfg.restoreSpecialDataDefault}, backend=${backend.name}",
                            detail = "wantedKeys=${wantedKeys.joinToString(",")}"
                        )
                    }

                    val grantBatch = mutableListOf<String>()
                    val revokeBatch = mutableListOf<String>()
                    if (permMode != "none") {
                        val pi = runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                context.packageManager.getPackageInfo(
                                    pkg,
                                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                                )
                            } else {
                                @Suppress("DEPRECATION")
                                context.packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
                            }
                        }.getOrNull()

                        val declaredPerms = pi?.requestedPermissions.orEmpty().toSet()
                        val currentlyGranted = mutableSetOf<String>()
                        val declaredRuntimePerms = mutableSetOf<String>()
                        val changeablePerms = mutableSetOf<String>()
                        if (pi != null) {
                            val reqNames = pi.requestedPermissions.orEmpty()
                            val reqFlags = pi.requestedPermissionsFlags ?: IntArray(0)
                            for (idx in reqNames.indices) {
                                val pName = reqNames[idx]
                                if (idx < reqFlags.size && (reqFlags[idx] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) {
                                    currentlyGranted.add(pName)
                                }
                                val pInfo = runCatching { context.packageManager.getPermissionInfo(pName, 0) }.getOrNull()
                                if (pInfo != null) {
                                    val isRuntime = (pInfo.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS
                                    val isDev = (pInfo.protectionLevel and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0
                                    if (isRuntime) declaredRuntimePerms.add(pName)
                                    if (isRuntime || isDev) changeablePerms.add(pName)
                                }
                            }
                        }

                        val backedUpGranted = linkedSetOf<String>()
                        val permsArr = manifest.optJSONArray("granted_permissions")
                        if (permsArr != null) {
                            for (idx in 0 until permsArr.length()) {
                                permsArr.optString(idx)?.takeIf { it.isNotBlank() }?.let(backedUpGranted::add)
                            }
                        }
                        val backedUpDenied = linkedSetOf<String>()
                        val deniedArr = manifest.optJSONArray("denied_permissions")
                        if (deniedArr != null) {
                            for (idx in 0 until deniedArr.length()) {
                                deniedArr.optString(idx)?.takeIf { it.isNotBlank() }?.let(backedUpDenied::add)
                            }
                        }

                        val toGrant = linkedSetOf<String>().apply {
                            addAll(backedUpGranted)
                            if (permMode == "all") addAll(declaredRuntimePerms)
                        }
                        val toRevoke = linkedSetOf<String>().apply {
                            if (permMode != "all") {
                                addAll(backedUpDenied.filter { it in declaredRuntimePerms })
                                if (permsArr != null && deniedArr == null) {
                                    addAll(declaredRuntimePerms - backedUpGranted)
                                }
                            }
                        }

                        for (perm in toGrant) {
                            if (declaredPerms.isNotEmpty() && perm !in declaredPerms) continue
                            if (perm in currentlyGranted && userId == 0) {
                                // Already granted in target user — skip redundant IPC
                                continue
                            }
                            grantBatch.add(perm)
                        }
                        for (perm in toRevoke) {
                            if (userId == 0 && perm !in currentlyGranted) {
                                // Already denied in target user — skip redundant IPC
                                continue
                            }
                            revokeBatch.add(perm)
                        }
                    }

                    val pkgOpsBatch = mutableListOf<String>()
                    val uidOpsBatch = mutableListOf<String>()
                    if (cfg.restoreSpecialDataDefault) {
                        val opsArr = manifest.optJSONArray("appops")
                        if (opsArr != null) {
                            for (idx in 0 until opsArr.length()) {
                                val item = opsArr.optJSONObject(idx) ?: continue
                                val op = item.optString("op").trim()
                                val mode = item.optString("mode").trim()
                                if (op.isNotEmpty() && mode.isNotEmpty()) pkgOpsBatch.add("$op=$mode")
                            }
                        }
                        val uidOpsArr = manifest.optJSONArray("appops_uid")
                        if (uidOpsArr != null) {
                            for (idx in 0 until uidOpsArr.length()) {
                                val item = uidOpsArr.optJSONObject(idx) ?: continue
                                val op = item.optString("op").trim()
                                val mode = item.optString("mode").trim()
                                if (op.isNotEmpty() && mode.isNotEmpty()) uidOpsBatch.add("$op=$mode")
                            }
                        }
                    }

                    if (grantBatch.isNotEmpty() || revokeBatch.isNotEmpty() || pkgOpsBatch.isNotEmpty() || uidOpsBatch.isNotEmpty()) {
                        val batchRes = RevDaemonClient.applyPermissionsAndAppOpsBatch(
                            context = context,
                            backend = backend,
                            packageName = pkg,
                            userId = userId,
                            grantPerms = grantBatch,
                            revokePerms = revokeBatch,
                            pkgOps = pkgOpsBatch,
                            uidOps = uidOpsBatch
                        )
                        if (batchRes.optBoolean("ok", false)) {
                            var grantedCount = batchRes.optInt("granted", 0)
                            var revokedCount = batchRes.optInt("revoked", 0)
                            val restoredOps = batchRes.optInt("opsApplied", 0)
                            val failArr = batchRes.optJSONArray("failures")
                            if (failArr != null) {
                                for (idx in 0 until failArr.length()) {
                                    val entry = failArr.optString(idx)
                                    if (entry.startsWith("grant ") && userId == 0) {
                                        val perm = entry.removePrefix("grant ").trim()
                                        if (context.packageManager.checkPermission(perm, pkg) == PackageManager.PERMISSION_GRANTED) {
                                            grantedCount++
                                            continue
                                        }
                                    } else if (entry.startsWith("revoke ") && userId == 0) {
                                        val perm = entry.removePrefix("revoke ").trim()
                                        if (context.packageManager.checkPermission(perm, pkg) == PackageManager.PERMISSION_DENIED) {
                                            revokedCount++
                                            continue
                                        }
                                    }
                                    if (entry.isNotBlank()) permFailures.add(entry)
                                }
                            }
                            appliedOkCount += grantedCount + revokedCount + restoredOps
                            if (grantedCount > 0) extraSummary.add("$grantedCount permissions granted")
                            if (revokedCount > 0) extraSummary.add("$revokedCount permissions revoked")
                            if (restoredOps > 0) extraSummary.add("$restoredOps appops")
                            store.indexRepository.logDiagnostic(
                                level = if (permFailures.isEmpty()) "INFO" else "WARN",
                                category = "PERMS",
                                tag = pkg,
                                message = "Batched restore (user $userId): granted=$grantedCount, revoked=$revokedCount, appops=$restoredOps",
                                detail = if (permFailures.isEmpty()) "" else "failures=${permFailures.joinToString(", ")}"
                            )
                        } else {
                            permFailures.add(batchRes.optString("message", "Batch permission/AppOp IPC failed"))
                        }
                    }

                    if (cfg.restoreSpecialDataDefault) {
                        if (manifest.has("battery_whitelist")) {
                            val whitelisted = manifest.optBoolean("battery_whitelist", false)
                            val ok = systemManager?.restoreBatteryWhitelist(pkg, whitelisted, backend) == true
                            if (ok) {
                                appliedOkCount++
                                if (whitelisted) extraSummary.add("battery whitelist")
                            } else {
                                permFailures.add("battery_whitelist")
                            }
                        }
                        if (manifest.has("notification_allowed")) {
                            val allowed = manifest.optBoolean("notification_allowed", true)
                            val ok = systemManager?.restoreNotificationPolicy(pkg, allowed, backend) == true
                            if (ok) {
                                appliedOkCount++
                                extraSummary.add("notification policy")
                            } else {
                                permFailures.add("notification_policy")
                            }
                        }
                        val xmlBlock = manifest.optString("notification_policy_xml", "")
                        if (xmlBlock.isNotBlank()) {
                            if (systemManager?.restoreNotificationPolicyXml(pkg, xmlBlock, backend) == true) {
                                appliedOkCount++
                                extraSummary.add("notification channels")
                            } else if (backend == RevDaemonClient.Backend.ROOT) {
                                permFailures.add("notification_channels_xml")
                            }
                        }
                        if (backend == RevDaemonClient.Backend.SHIZUKU) {
                            val bubbles = manifest.optInt("notification_bubbles", -1)
                            if (bubbles in 0..2) {
                                if (systemManager?.restoreNotificationBubblePreference(pkg, userId, bubbles, backend) == true) {
                                    appliedOkCount++
                                    extraSummary.add("notification bubbles")
                                } else {
                                    permFailures.add("notification_bubbles")
                                }
                            }
                        }
                        val savedLocales = manifest.optString("app_locales", "")
                        if (savedLocales.isNotBlank()) {
                            if (systemManager?.restoreAppLocales(pkg, userId, savedLocales, backend) == true) {
                                appliedOkCount++
                                extraSummary.add("app language")
                            } else {
                                permFailures.add("app_locales")
                            }
                        }
                        val accArr = manifest.optJSONArray("accessibility_services")
                        val nlArr = manifest.optJSONArray("notification_listeners")
                        if (android.os.Build.VERSION.SDK_INT >= 33 &&
                            ((accArr != null && accArr.length() > 0) || (nlArr != null && nlArr.length() > 0))
                        ) {
                            runCatching {
                                RevDaemonClient.setAppOp(
                                    context,
                                    backend,
                                    pkg,
                                    "ACCESS_RESTRICTED_SETTINGS",
                                    "allow",
                                    userId = userId
                                )
                            }
                        }
                        if (accArr != null && accArr.length() > 0) {
                            val entries = (0 until accArr.length()).map { accArr.getString(it) }
                            if (systemManager?.restorePackageComponentSetting("enabled_accessibility_services", entries, backend) == true) {
                                appliedOkCount++
                                extraSummary.add("accessibility")
                            } else {
                                permFailures.add("accessibility_services")
                            }
                        }
                        if (nlArr != null && nlArr.length() > 0) {
                            val entries = (0 until nlArr.length()).map { nlArr.getString(it) }
                            if (systemManager?.restorePackageComponentSetting("enabled_notification_listeners", entries, backend) == true) {
                                appliedOkCount++
                                extraSummary.add("notification listener")
                            } else {
                                permFailures.add("notification_listeners")
                            }
                        }
                    }

                    val dt = System.currentTimeMillis() - t0
                    timingSpans["permissions"] = dt
                    timer.record("perms_appops", dt)
                    if (permFailures.isEmpty()) {
                        partOutcomes.add(PartOutcome("permissions", "Permissions", PartOutcomeStatus.SUCCESS, durationMs = dt))
                    } else {
                        val failDetail = "$appliedOkCount applied, ${permFailures.size} failed (${permFailures.take(3).joinToString(", ")})"
                        partOutcomes.add(
                            PartOutcome(
                                partId = "permissions",
                                label = "Permissions",
                                status = PartOutcomeStatus.FAILED,
                                durationMs = dt,
                                errorCode = "ERR_PERMISSIONS_PARTIAL",
                                errorMessage = failDetail
                            )
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("permissions", "Permissions", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = "ERR_PERMISSIONS", errorMessage = err.message ?: "Permissions restore failed"))
                }
            }
            if (deepSpoof && backend == RevDaemonClient.Backend.ROOT) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val desiredInstaller = if (spoofInstaller) "com.android.vending" else originalInstaller.ifBlank { "com.android.vending" }
                    val res = RevDaemonClient.setInstallSource(context, backend, pkg, desiredInstaller)
                    if (!res.optBoolean("ok", false)) {
                        error(res.optString("message", "Failed to set install source to $desiredInstaller"))
                    }
                    extraSummary.add("install-source")
                }.onSuccess {
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("install_source", "Install Source", PartOutcomeStatus.SUCCESS, durationMs = dt))
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val dt = System.currentTimeMillis() - t0
                    partOutcomes.add(PartOutcome("install_source", "Install Source", PartOutcomeStatus.FAILED, durationMs = dt, errorCode = "ERR_INSTALL_SOURCE", errorMessage = err.message ?: "Install source failed"))
                }
            }
            if (includeSsaid && backend == RevDaemonClient.Backend.ROOT && "ssaid" !in unavailableIds) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val ssaidVal = manifest.optString("ssaid", "")
                    val dt = System.currentTimeMillis() - t0
                    if (ssaidVal.isBlank()) {
                        partOutcomes.add(PartOutcome("ssaid", "SSAID", PartOutcomeStatus.SKIPPED, durationMs = dt, errorMessage = "No SSAID in backup"))
                    } else if (systemManager?.restorePackageSsaid(pkg, userId, ssaidVal) == true) {
                        extraSummary.add("SSAID (reboot required)")
                        partOutcomes.add(
                            PartOutcome(
                                partId = "ssaid",
                                label = "SSAID",
                                status = PartOutcomeStatus.SUCCESS,
                                durationMs = System.currentTimeMillis() - t0,
                                errorMessage = "Reboot required for SSAID change to take effect"
                            )
                        )
                    } else {
                        partOutcomes.add(
                            PartOutcome(
                                partId = "ssaid",
                                label = "SSAID",
                                status = PartOutcomeStatus.FAILED,
                                durationMs = System.currentTimeMillis() - t0,
                                errorCode = "ERR_SSAID",
                                errorMessage = "Failed to write SSAID entry"
                            )
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    partOutcomes.add(PartOutcome("ssaid", "SSAID", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SSAID", errorMessage = err.message ?: "SSAID failed"))
                }
            }
            if (includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && "netpolicy" !in unavailableIds) {
                val t0 = System.currentTimeMillis()
                runCatching {
                    val np = manifest.optJSONObject("netpolicy")
                    if (np == null) {
                        partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorMessage = "No network policy in backup"))
                    } else if (currentUid <= 0) {
                        partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_UID_NOT_FOUND", errorMessage = "Cannot resolve UID for network policy"))
                    } else if (systemManager?.restoreNetpolicy(currentUid, np) == true) {
                        extraSummary.add("netpolicy")
                        partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.SUCCESS, durationMs = System.currentTimeMillis() - t0))
                    } else {
                        partOutcomes.add(PartOutcome("netpolicy", "Network Policy", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_NETPOLICY", errorMessage = "Failed to apply network policy"))
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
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
                    if (err is CancellationException) throw err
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
                    if (err is CancellationException) throw err
                    partOutcomes.add(PartOutcome("sysmount", "System Mount", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SYSMOUNT", errorMessage = err.message ?: "SysMount failed"))
                }
            }
            if (savedEnabledState == 3) {
                if (RevDaemonClient.setPackageEnabledState(context, backend, pkg, userId, 3)) {
                    extraSummary.add("disabled state")
                }
            }
            } // end restorePostInstallMetadata()

            if (currentUid > 0 || runCatching { verifyInstalledAndResolveUid(pkg, userId, backend) > 0 }.getOrDefault(false)) {
                withContext(NonCancellable) {
                    restorePostInstallMetadata()
                }
            } else if (cancelledDuringParts == null) {
                restorePostInstallMetadata()
            }
            if (cancelledDuringParts != null) throw cancelledDuringParts

            val savedKsFp = manifest.optString("keystore_fingerprint", "")
            val restoredPrivateData = partOutcomes.any {
                (it.partId == "data" || it.partId == "data_de") && it.status == PartOutcomeStatus.SUCCESS
            }
            if (restoredPrivateData && savedKsFp.isNotBlank() && savedKsFp != currentKeystoreFingerprint()) {
                extraSummary.add("cross-device KeyStore: app re-login may be needed")
                store.indexRepository.logDiagnostic(
                    "INFO",
                    "KEYSTORE",
                    pkg,
                    "Cross-device/ROM KeyStore hardware keys cannot migrate; apps using AndroidKeyStore tokens may prompt for re-login."
                )
            }
            onProgress(100, "restored", pkg)
            val failedCount = partOutcomes.count { it.status == PartOutcomeStatus.FAILED }
            val succeededCount = partOutcomes.count { it.status == PartOutcomeStatus.SUCCESS }
            val hasIssueSkips = partOutcomes.any {
                it.status == PartOutcomeStatus.SKIPPED && it.errorCode in UnifiedBackupPart.ISSUE_SKIP_CODES
            }
            val runStatus = when {
                failedCount == 0 && !hasIssueSkips && succeededCount > 0 -> OperationRunStatus.SUCCESS
                failedCount == 0 && hasIssueSkips && succeededCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                succeededCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                failedCount == 0 && partOutcomes.isNotEmpty() && partOutcomes.all { it.status == PartOutcomeStatus.SKIPPED } ->
                    OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.FAILED
            }
            if (cfg.relaunchApps && !isBatchRestore && runStatus != OperationRunStatus.FAILED && savedEnabledState != 3 && resolvedTargetUserId == 0) {
                runCatching {
                    context.packageManager.getLaunchIntentForPackage(pkg)?.let { intent ->
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                }
            }
            val mergedSpans = linkedMapOf<String, Long>().apply {
                putAll(timingSpans)
                putAll(timer.toDurationMap())
            }
            val summary = if (extraSummary.isEmpty()) baseMsg else "$baseMsg + ${extraSummary.joinToString(", ")}"
            RestoreExecutionOutcome(
                summary = summary,
                partResults = partOutcomes,
                runStatus = runStatus,
                timingSpans = mergedSpans,
                stageTimings = timer.snapshot()
            )
        }
        outRes.onFailure { if (it is CancellationException) throw it }
        outRes
    }
}
