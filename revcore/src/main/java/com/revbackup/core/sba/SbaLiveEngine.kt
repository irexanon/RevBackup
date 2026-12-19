package com.revbackup.core.sba

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevPrivilegedAppEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.engine.StageTimer
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.CompressionCodec
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.privilege.PrivilegeMode
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Live SBA2 backup/restore orchestrator aligned with Swift Backup v5.1.1:
 * - On-disk layout `<backupRoot>/<pkg>/<yyyyMMdd-HHmmss-XX>/` ([SbaLayoutManager])
 * - Native fd-passing daemon pipeline ([SbaDaemonBridge] -> `sba_tar_fd.c`)
 * - Streaming container writer/reader ([SbaContainerWriter] / [SbaContainerReader])
 * - Real POSIX ustar/PAX/GNU tar inner streams ([SbaTarStream])
 * - Per-part SpaceChecker (`need = size + max(16 MiB, 1%)`, `available = free - 50 MiB`),
 *   per-part privilege & size-limit checks, shared-library `.apk` `.libs` install before APK,
 *   sibling-backup APK fallback, hidden-package detection, `force-stop` before restore,
 *   clean downgrade with `.downgrade` rollback, `disable-user` during `extdat` restore,
 *   and `finally (NonCancellable)` post-restore metadata with per-item logs.
 */
object SbaLiveEngine {
    private const val AID_MEDIA_RW = 1023
    private const val SPACE_RESERVE_BYTES = 50L * 1024L * 1024L
    private const val SPACE_MIN_OVERHEAD_BYTES = 16L * 1024L * 1024L
    private const val MAX_NOTIF_POLICY_XML_CHARS = 48 * 1024
    private const val GMS_PACKAGE = "com.google.android.gms"

    fun resolveZstdLevel(codec: CompressionCodec): Int = codec.zstdLevel

    /**
     * Exact Swift Backup v5.1.1 `SpaceChecker` (`Lpu7;`):
     * `available = free - 50 MiB` (fails immediately if `free <= 50 MiB`),
     * `need = size + max(16 MiB, size / 100)`.
     */
    internal fun checkPartSpace(
        targetPath: File,
        partBytes: Long,
        cfg: AppEngineConfig,
        partLabel: String
    ): Result<Unit> {
        if (cfg.skipSpaceChecks || !cfg.spacePreflight) return Result.success(Unit)
        var probe: File? = targetPath
        while (probe != null && !probe.exists()) {
            probe = probe.parentFile
        }
        val validProbe = probe ?: Environment.getDataDirectory()
        val freeBytes = runCatching { StatFs(validProbe.absolutePath).availableBytes }.getOrDefault(-1L)
        if (freeBytes < 0L) return Result.success(Unit)
        if (freeBytes <= SPACE_RESERVE_BYTES) {
            return Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Very low storage space (${RevVaultStore.formatBytes(freeBytes)} available)"
                )
            )
        }
        val available = freeBytes - SPACE_RESERVE_BYTES
        val cleanSize = partBytes.coerceAtLeast(0L)
        val need = cleanSize + maxOf(SPACE_MIN_OVERHEAD_BYTES, cleanSize / 100L)
        if (available < need) {
            return Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Insufficient storage space for $partLabel (need ${RevVaultStore.formatBytes(need + SPACE_RESERVE_BYTES)}, available ${RevVaultStore.formatBytes(freeBytes)})"
                )
            )
        }
        return Result.success(Unit)
    }

    internal fun hiddenPackageErrorMessage(pkg: String): String =
        "ERR_PACKAGE_HIDDEN: Package $pkg is hidden from PackageManager queries, but is visible through elevated verification. Stopping restore."

    private suspend fun logRestoreItem(store: RevVaultStore, level: String, pkg: String, message: String) {
        runCatching { store.indexRepository.logDiagnostic(level, "RESTORE", pkg, message) }
    }

    private fun passwordHashHex(passphrase: String): String {
        if (passphrase.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("SBA-PASS-HASH-v1:$passphrase".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun copyRawApkWithSha256(src: File, dst: File): Pair<Long, String> {
        val tmp = SbaLayoutManager.tempSiblingFile(dst)
        dst.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        var total = 0L
        var ok = false
        try {
            FileInputStream(src).use { input ->
                FileOutputStream(tmp).use { output ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        digest.update(buf, 0, n)
                        output.write(buf, 0, n)
                        total += n
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
            ok = true
            return total to digest.digest().joinToString("") { "%02x".format(it) }
        } finally {
            if (!ok) tmp.delete()
        }
    }

    private fun writeStreamingDirectoryContainer(
        outFile: File,
        entryName: String,
        sourceDir: File,
        excludeCache: Boolean,
        zstdLevel: Int,
        passphrase: String?,
        archiveMetaJson: String
    ): Pair<SbaHeader, Long> {
        val (hdr, records) = SbaContainerWriter.writeStreaming(
            outputFile = outFile,
            entries = listOf(
                SbaStreamingEntryInput(
                    name = entryName,
                    isTar = true
                ) { tarOut ->
                    SbaTarStream.writeDirectoryToStream(tarOut, sourceDir, excludeCache = excludeCache)
                }
            ),
            zstdLevel = zstdLevel,
            passphrase = passphrase,
            archiveMetadata = archiveMetaJson
        )
        return hdr to (records.firstOrNull()?.uncompressedSize ?: 0L)
    }

    private fun writeStreamingFilesContainer(
        outFile: File,
        entryName: String,
        namedFiles: List<Pair<String, File>>,
        zstdLevel: Int,
        passphrase: String?,
        archiveMetaJson: String
    ): Pair<SbaHeader, Long> {
        val (hdr, records) = SbaContainerWriter.writeStreaming(
            outputFile = outFile,
            entries = listOf(
                SbaStreamingEntryInput(
                    name = entryName,
                    isTar = true
                ) { tarOut ->
                    SbaTarStream.writeNamedFilesToStream(tarOut, namedFiles)
                }
            ),
            zstdLevel = zstdLevel,
            passphrase = passphrase,
            archiveMetadata = archiveMetaJson
        )
        return hdr to (records.firstOrNull()?.uncompressedSize ?: 0L)
    }

    private fun resolveSharedLibApkFiles(
        context: Context,
        app: AppEntry,
        daemonSharedLibs: List<String> = emptyList()
    ): List<File> {
        val excludedPaths = buildSet {
            if (app.sourceDir.isNotBlank()) add(app.sourceDir)
            addAll(app.splitSourceDirs)
        }
        val candidates = LinkedHashSet<String>()
        app.sharedLibs.forEach { if (it.isNotBlank()) candidates.add(it) }
        daemonSharedLibs.forEach { if (it.isNotBlank()) candidates.add(it) }
        if (candidates.isEmpty()) {
            runCatching {
                val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getApplicationInfo(
                        app.packageName,
                        PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong())
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_SHARED_LIBRARY_FILES)
                }
                ai.sharedLibraryFiles?.forEach { if (!it.isNullOrBlank()) candidates.add(it) }
            }
        }
        return candidates
            .filter { it !in excludedPaths && it.endsWith(".apk", ignoreCase = true) }
            .map { File(it) }
            .filter { it.isFile && it.canRead() && it.length() > 0L }
    }

    private fun estimateLocalTreeBytes(dir: File, excludeCache: Boolean): Long {
        if (!dir.isDirectory || !dir.canRead()) return 0L
        var total = 0L
        val rootPath = dir.absolutePath
        for (f in dir.walkTopDown()) {
            if (excludeCache && f != dir) {
                val rel = f.absolutePath.removePrefix(rootPath).trimStart(File.separatorChar)
                val firstSeg = rel.substringBefore(File.separatorChar)
                if (firstSeg == "cache" || firstSeg == "code_cache") continue
            }
            if (f.isFile) total += f.length()
        }
        return total
    }

    private fun writeApkParts(
        context: Context,
        backupDir: File,
        app: AppEntry,
        zstdLevel: Int,
        apkPassphrase: String?,
        nowMs: Long,
        partsOut: MutableMap<String, SbaPartMetadata>,
        daemonState: JSONObject? = null
    ): Pair<Boolean, Boolean> {
        val preset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel)
        val resolvedBasePath = app.sourceDir.takeIf { it.isNotBlank() && File(it).isFile }
            ?: daemonState?.optString("sourceDir", "").orEmpty()
        val baseFile = resolvedBasePath.takeIf { it.isNotBlank() }?.let { File(it) }
        if (baseFile == null || !baseFile.isFile || !baseFile.canRead()) {
            error("ERR_NO_BASE_APK: Base APK unreadable for ${app.packageName}")
        }
        // Per real Swift Backup v5.1.1 sample: <pkg>.app is a RAW APK (PK\x03\x04), NOT wrapped in SBA1/tar.
        val appOut = File(backupDir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_APP))
        val (rawSize, _) = copyRawApkWithSha256(baseFile, appOut)
        partsOut[SbaContainerFormat.PART_APP] = SbaPartMetadata(
            backupDate = nowMs,
            backupSize = appOut.length(),
            sizeMirrored = rawSize,
            requiredMinAppVersion = app.versionCode,
            isEncrypted = false,
            encryptionMethod = SbaContainerFormat.ENC_NONE,
            passwordHash = ""
        )

        val rawSplits = app.splitSourceDirs.ifEmpty {
            val arr = daemonState?.optJSONArray("splitSourceDirs")
            if (arr != null) (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) } else emptyList()
        }
        val splitFiles = rawSplits.mapIndexedNotNull { idx, p ->
            val f = File(p)
            if (f.isFile && f.canRead()) "split_${idx}_${f.name}" to f else null
        }
        val hasSplits = splitFiles.isNotEmpty()
        if (hasSplits) {
            val splitsOut = File(backupDir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_SPLITS))
            val metaJson = SbaContainerFormat.buildAppDataMetaJson(
                packageName = app.packageName,
                entries = listOf(SbaContainerFormat.PART_SPLITS),
                encrypted = !apkPassphrase.isNullOrEmpty(),
                compressionPreset = SbaContainerFormat.CompressionPreset.NONE,
                versionCode = app.versionCode,
                versionName = app.versionName
            )
            val (hdr, splitsRawSize) = writeStreamingFilesContainer(
                outFile = splitsOut,
                entryName = SbaContainerFormat.PART_SPLITS,
                namedFiles = splitFiles,
                zstdLevel = 0,
                passphrase = apkPassphrase,
                archiveMetaJson = metaJson
            )
            partsOut[SbaContainerFormat.PART_SPLITS] = SbaPartMetadata(
                backupDate = nowMs,
                backupSize = splitsOut.length(),
                sizeMirrored = splitsRawSize,
                requiredMinAppVersion = app.versionCode,
                isEncrypted = hdr.isEncrypted,
                encryptionMethod = hdr.encryptionMethod,
                passwordHash = if (hdr.isEncrypted) passwordHashHex(apkPassphrase.orEmpty()) else ""
            )
        }

        // Swift Backup v5.1.1 parity: <pkg>.libs contains shared library APKs (sharedLibraryFiles *.apk), NOT JNI lib/*.so.
        val daemonLibs = daemonState?.optJSONArray("sharedLibraryFiles")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        val sharedLibFiles = resolveSharedLibApkFiles(context, app, daemonLibs)
            .mapIndexed { idx, f -> "lib_${idx}_${f.name}" to f }
        val hasLibs = sharedLibFiles.isNotEmpty()
        if (hasLibs) {
            val libsOut = File(backupDir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_LIBS))
            val metaJson = SbaContainerFormat.buildAppDataMetaJson(
                packageName = app.packageName,
                entries = listOf(SbaContainerFormat.PART_LIBS),
                encrypted = !apkPassphrase.isNullOrEmpty(),
                compressionPreset = preset,
                versionCode = app.versionCode,
                versionName = app.versionName
            )
            val (hdr, libsRawSize) = writeStreamingFilesContainer(
                outFile = libsOut,
                entryName = SbaContainerFormat.PART_LIBS,
                namedFiles = sharedLibFiles,
                zstdLevel = 0,
                passphrase = apkPassphrase,
                archiveMetaJson = metaJson
            )
            partsOut[SbaContainerFormat.PART_LIBS] = SbaPartMetadata(
                backupDate = nowMs,
                backupSize = libsOut.length(),
                sizeMirrored = libsRawSize,
                requiredMinAppVersion = app.versionCode,
                isEncrypted = hdr.isEncrypted,
                encryptionMethod = hdr.encryptionMethod,
                passwordHash = if (hdr.isEncrypted) passwordHashHex(apkPassphrase.orEmpty()) else ""
            )
        }
        SbaLayoutManager.pruneStaleApkSidecars(backupDir, hasSplits = hasSplits, hasLibs = hasLibs, packageName = app.packageName)
        return hasSplits to hasLibs
    }

    suspend fun backupAppLocalSba(
        store: RevVaultStore,
        app: AppEntry,
        request: BackupRequest,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val context = store.context
        val timer = StageTimer()
        var backupDir: File? = null
        try {
            coroutineContext.ensureActive()
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = app.packageName,
                activeMode = PrivilegeMode.STANDARD,
                selfPackage = context.packageName
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")

            val cfg = store.readConfig()
            val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
            val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
            val partLimits = request.perPartSizeLimits ?: cfg.perPartSizeLimits
            val nowMs = System.currentTimeMillis()
            val dir = SbaLayoutManager.allocateBackupDir(store.backupsRoot, app.packageName, nowMs)
            backupDir = dir
            val zstdLevel = resolveZstdLevel(request.compression)
            val effectivePass = request.passphrase.ifBlank {
                store.resolvePassphraseForBackup(app.packageName, encryptionRequested = request.encryptApk || request.encryptData)
            }
            val apkPass = if (request.encryptApk && effectivePass.isNotBlank()) effectivePass else null
            val dataPass = if (request.encryptData && effectivePass.isNotBlank()) effectivePass else null
            val parts = linkedMapOf<String, SbaPartMetadata>()
            val partOutcomes = mutableListOf<PartOutcome>()
            val wantsApk = BackupItemType.APK in request.items || request.items.isEmpty()

            // Record explicit outcomes for privileged-only items requested in Standard mode
            for (privItem in listOf(BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.PERMISSIONS, BackupItemType.SSAID, BackupItemType.PROFILES)) {
                if (privItem in request.items) {
                    partOutcomes.add(
                        PartOutcome(
                            partId = privItem.apiKey,
                            label = privItem.label,
                            status = PartOutcomeStatus.SKIPPED,
                            errorCode = "ERR_PRIVILEGE_REQUIRED",
                            errorMessage = "${privItem.label} requires Root or Shizuku"
                        )
                    )
                }
            }

            if (wantsApk) {
                coroutineContext.ensureActive()
                val baseLen = app.sourceDir.takeIf { it.isNotBlank() }?.let { File(it).length() } ?: app.apkSizeBytes
                val splitsLen = app.splitSourceDirs.sumOf { File(it).takeIf(File::isFile)?.length() ?: 0L }
                val libsLen = resolveSharedLibApkFiles(context, app).sumOf { it.length() }
                val totalApkBytes = (baseLen + splitsLen + libsLen).coerceAtLeast(app.apkSizeBytes)
                if (maxSizeMb > 0 && totalApkBytes > maxSizeMb.toLong() * 1024L * 1024L) {
                    error("ERR_SIZE_LIMIT: ${app.packageName} exceeds max size limit (${RevVaultStore.formatBytes(totalApkBytes)} > $maxSizeMb MiB)")
                }
                checkPartSpace(store.backupsRoot, totalApkBytes, cfg, "APK").getOrThrow()
                onProgress(15, "packing-sba-apk", app.packageName)
                val t0 = System.currentTimeMillis()
                timer.measure("apk") {
                    writeApkParts(context, dir, app, zstdLevel, apkPass, nowMs, parts)
                }
                partOutcomes.add(
                    PartOutcome(
                        partId = "apk",
                        label = "APK",
                        status = PartOutcomeStatus.SUCCESS,
                        bytesProcessed = parts[SbaContainerFormat.PART_APP]?.backupSize ?: 0L,
                        durationMs = System.currentTimeMillis() - t0
                    )
                )
            }

            val extRoot = Environment.getExternalStorageDirectory()
            if (extRoot != null) {
                val extras = listOf(
                    Triple(BackupItemType.EXTERNAL, SbaContainerFormat.PART_EXTDAT, "Android/data/${app.packageName}"),
                    Triple(BackupItemType.OBB, SbaContainerFormat.PART_EXP, "Android/obb/${app.packageName}"),
                    Triple(BackupItemType.MEDIA, SbaContainerFormat.PART_MED, "Android/media/${app.packageName}")
                )
                for ((itemType, partCode, relSub) in extras) {
                    coroutineContext.ensureActive()
                    if (itemType !in request.items) continue
                    // Swift Backup v5.1.1 parity: Android 11+ restricts Android/data and Android/obb without Root or Shizuku
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                        (itemType == BackupItemType.EXTERNAL || itemType == BackupItemType.OBB)
                    ) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = itemType.apiKey,
                                label = partCode.uppercase(),
                                status = PartOutcomeStatus.SKIPPED,
                                errorCode = "ERR_PRIVILEGE_REQUIRED",
                                errorMessage = "Android 11+ restricts ${relSub.substringBeforeLast('/')}; enable Root or Shizuku"
                            )
                        )
                        continue
                    }
                    val src = File(extRoot, relSub)
                    if (!SbaTarStream.hasReadableDirectoryEntries(src, excludeCache = excludeCache)) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = itemType.apiKey,
                                label = partCode.uppercase(),
                                status = PartOutcomeStatus.SKIPPED
                            )
                        )
                        continue
                    }
                    val estBytes = estimateLocalTreeBytes(src, excludeCache)
                    val limitMb = partLimits.limitMbForPart(itemType.apiKey)
                    if (limitMb > 0 && estBytes > limitMb.toLong() * 1024L * 1024L) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = itemType.apiKey,
                                label = partCode.uppercase(),
                                status = PartOutcomeStatus.SKIPPED,
                                errorCode = "ERR_SIZE_LIMIT",
                                errorMessage = "${partCode.uppercase()} (${RevVaultStore.formatBytes(estBytes)}) exceeds $limitMb MiB limit"
                            )
                        )
                        continue
                    }
                    val spaceRes = checkPartSpace(store.backupsRoot, estBytes, cfg, partCode.uppercase())
                    if (spaceRes.isFailure) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = itemType.apiKey,
                                label = partCode.uppercase(),
                                status = PartOutcomeStatus.FAILED,
                                errorCode = "ERR_LOW_SPACE",
                                errorMessage = spaceRes.exceptionOrNull()?.message.orEmpty()
                            )
                        )
                        continue
                    }
                    onProgress(55, "packing-sba-$partCode", app.packageName)
                    val t0 = System.currentTimeMillis()
                    val outFile = File(dir, SbaContainerFormat.partFileName(app.packageName, partCode))
                    val metaJson = SbaContainerFormat.buildAppDataMetaJson(
                        packageName = app.packageName,
                        entries = listOf(partCode),
                        encrypted = !dataPass.isNullOrEmpty(),
                        compressionPreset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel),
                        backupCache = !excludeCache,
                        versionCode = app.versionCode,
                        versionName = app.versionName
                    )
                    val (hdr, rawSize) = writeStreamingDirectoryContainer(
                        outFile = outFile,
                        entryName = partCode,
                        sourceDir = src,
                        excludeCache = excludeCache,
                        zstdLevel = zstdLevel,
                        passphrase = dataPass,
                        archiveMetaJson = metaJson
                    )
                    parts[partCode] = SbaPartMetadata(
                        backupDate = nowMs,
                        backupSize = outFile.length(),
                        sizeMirrored = rawSize,
                        requiredMinAppVersion = app.versionCode,
                        isEncrypted = hdr.isEncrypted,
                        encryptionMethod = hdr.encryptionMethod,
                        passwordHash = if (hdr.isEncrypted) passwordHashHex(dataPass.orEmpty()) else ""
                    )
                    partOutcomes.add(
                        PartOutcome(
                            partId = itemType.apiKey,
                            label = partCode.uppercase(),
                            status = PartOutcomeStatus.SUCCESS,
                            bytesProcessed = outFile.length(),
                            durationMs = System.currentTimeMillis() - t0
                        )
                    )
                }
            }

            val metadata = LocalMetadata(
                packageName = app.packageName,
                name = app.label,
                versionCode = app.versionCode,
                versionName = app.versionName,
                installerPackage = app.installerPackage.orEmpty(),
                userId = request.userId,
                appEnabledState = if (!app.isEnabled) 3 else 0,
                note = request.note,
                dateBackup = nowMs,
                dateBackupUpdated = nowMs,
                parts = parts
            )
            SbaLayoutManager.writeMetadataAtomic(dir, metadata)
            if (!SbaLayoutManager.isValidBackupDir(dir)) {
                SbaLayoutManager.cleanupIfInvalid(dir)
                val firstErr = partOutcomes.firstOrNull { it.errorMessage.isNotBlank() }?.errorMessage
                error(firstErr ?: "ERR_EMPTY_BACKUP: No valid SBA part files produced for ${app.packageName}")
            }
            val manifest = SbaLayoutManager.toUnifiedManifest(metadata, dir)
            runCatching { store.indexRepository.upsertUnifiedBackup(manifest) }
            onProgress(100, "done", app.packageName)
            val anyFailed = partOutcomes.any { it.status == PartOutcomeStatus.FAILED }
            Result.success(
                manifest.toBackupRecord().copy(
                    runStatus = if (anyFailed) OperationRunStatus.COMPLETED_WITH_ISSUES else OperationRunStatus.SUCCESS,
                    partResults = partOutcomes,
                    timingSpans = timer.toDurationMap()
                )
            )
        } catch (ce: CancellationException) {
            backupDir?.let { SbaLayoutManager.cleanupIfInvalid(it) }
            throw ce
        } catch (t: Throwable) {
            backupDir?.let { SbaLayoutManager.cleanupIfInvalid(it) }
            Result.failure(t)
        }
    }

    suspend fun backupAppPrivilegedSba(
        store: RevVaultStore,
        app: AppEntry,
        request: BackupRequest,
        backend: RevDaemonClient.Backend,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val context = store.context
        val timer = StageTimer()
        var backupDir: File? = null
        try {
            coroutineContext.ensureActive()
            val isDaemonRoot = RevDaemonClient.isDaemonRootUid(context, backend)
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = app.packageName,
                activeMode = if (isDaemonRoot) PrivilegeMode.ROOT else PrivilegeMode.SHIZUKU,
                selfPackage = context.packageName,
                shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")

            val cfg = store.readConfig()
            val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
            val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
            val partLimits = request.perPartSizeLimits ?: cfg.perPartSizeLimits
            val nowMs = System.currentTimeMillis()
            val dir = SbaLayoutManager.allocateBackupDir(store.backupsRoot, app.packageName, nowMs)
            backupDir = dir
            val zstdLevel = resolveZstdLevel(request.compression)
            val effectivePass = request.passphrase.ifBlank {
                store.resolvePassphraseForBackup(app.packageName, encryptionRequested = request.encryptApk || request.encryptData)
            }
            val apkPass = if (request.encryptApk && effectivePass.isNotBlank()) effectivePass else null
            val dataPass = if (request.encryptData && effectivePass.isNotBlank()) effectivePass else ""
            val parts = linkedMapOf<String, SbaPartMetadata>()
            val partOutcomes = mutableListOf<PartOutcome>()
            val daemonPkgState = RevDaemonClient.queryPackageState(context, backend, app.packageName, request.userId)
            if (request.userId != 0 && daemonPkgState.optBoolean("ok", false) && !daemonPkgState.optBoolean("installed", false)) {
                error("ERR_PACKAGE_NOT_INSTALLED: ${app.packageName} is not installed in user ${request.userId}")
            }

            // 1. APK / Splits / Shared-library APKs (.libs) with SpaceChecker preflight
            if (BackupItemType.APK in request.items || request.items.isEmpty()) {
                coroutineContext.ensureActive()
                onProgress(15, "packing-sba-apk", app.packageName)
                val t0 = System.currentTimeMillis()
                try {
                    val baseLen = app.sourceDir.takeIf { it.isNotBlank() && File(it).isFile }?.let { File(it).length() }
                        ?: daemonPkgState.optLong("apkSize", app.apkSizeBytes)
                    val splitsLen = app.splitSourceDirs.sumOf { File(it).takeIf(File::isFile)?.length() ?: 0L }
                    val libsLen = resolveSharedLibApkFiles(context, app).sumOf { it.length() }
                    val totalApkBytes = (baseLen + splitsLen + libsLen).coerceAtLeast(1L)
                    if (maxSizeMb > 0 && totalApkBytes > maxSizeMb.toLong() * 1024L * 1024L) {
                        error("ERR_SIZE_LIMIT: ${app.packageName} APK exceeds max size limit (${RevVaultStore.formatBytes(totalApkBytes)} > $maxSizeMb MiB)")
                    }
                    checkPartSpace(store.backupsRoot, totalApkBytes, cfg, "APK").getOrThrow()
                    timer.measure("apk") {
                        writeApkParts(context, dir, app, zstdLevel, apkPass, nowMs, parts, daemonPkgState)
                    }
                    partOutcomes.add(
                        PartOutcome(
                            partId = "apk",
                            label = "APK",
                            status = PartOutcomeStatus.SUCCESS,
                            bytesProcessed = parts[SbaContainerFormat.PART_APP]?.backupSize ?: 0L,
                            durationMs = System.currentTimeMillis() - t0
                        )
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    partOutcomes.add(
                        PartOutcome(
                            partId = "apk",
                            label = "APK",
                            status = PartOutcomeStatus.FAILED,
                            durationMs = System.currentTimeMillis() - t0,
                            errorCode = if (err.message?.startsWith("ERR_") == true) err.message!!.substringBefore(":") else "ERR_APK_PACK",
                            errorMessage = err.message.orEmpty()
                        )
                    )
                }
            }

            // 2. CE ("data") + DE ("data_de") together in one `dat` archive via native fd-passing (Root / uid 0 only)
            val wantsCeData = BackupItemType.DATA in request.items
            val wantsDeData = BackupItemType.DATA_DE in request.items
            if (wantsCeData || wantsDeData) {
                coroutineContext.ensureActive()
                if (!isDaemonRoot) {
                    partOutcomes.add(
                        PartOutcome(
                            partId = "data",
                            label = "Data",
                            status = PartOutcomeStatus.SKIPPED,
                            errorCode = "ERR_ROOT_REQUIRED",
                            errorMessage = "Shizuku (ADB uid 2000) cannot read /data/data; Root is required"
                        )
                    )
                } else {
                    val datRoots = buildList {
                        if (wantsCeData) add(SbaContainerFormat.DAT_ENTRY_CE to "/data/user/${request.userId}/${app.packageName}")
                        if (wantsDeData) add(SbaContainerFormat.DAT_ENTRY_DE to "/data/user_de/${request.userId}/${app.packageName}")
                    }
                    val t0 = System.currentTimeMillis()
                    val dataBytesEst = timer.measure("dat_measure") {
                        datRoots.sumOf { (_, path) -> RevDaemonClient.measurePathBytes(context, backend, path).coerceAtLeast(0L) }
                    }
                    val dataLimitMb = partLimits.dataMb
                    val apkBytesSoFar = parts[SbaContainerFormat.PART_APP]?.backupSize ?: app.apkSizeBytes
                    if (maxSizeMb > 0 && (apkBytesSoFar + dataBytesEst) > maxSizeMb.toLong() * 1024L * 1024L) {
                        error("ERR_SIZE_LIMIT: ${app.packageName} exceeds max size limit (${RevVaultStore.formatBytes(apkBytesSoFar + dataBytesEst)} > $maxSizeMb MiB)")
                    }
                    if (dataLimitMb > 0 && dataBytesEst > dataLimitMb.toLong() * 1024L * 1024L) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = "data",
                                label = "Data",
                                status = PartOutcomeStatus.SKIPPED,
                                durationMs = System.currentTimeMillis() - t0,
                                errorCode = "ERR_SIZE_LIMIT",
                                errorMessage = "Data (${RevVaultStore.formatBytes(dataBytesEst)}) exceeds $dataLimitMb MiB limit"
                            )
                        )
                    } else {
                        val spaceRes = checkPartSpace(store.backupsRoot, dataBytesEst, cfg, "Data")
                        if (spaceRes.isFailure) {
                            partOutcomes.add(
                                PartOutcome(
                                    partId = "data",
                                    label = "Data",
                                    status = PartOutcomeStatus.FAILED,
                                    durationMs = System.currentTimeMillis() - t0,
                                    errorCode = "ERR_LOW_SPACE",
                                    errorMessage = spaceRes.exceptionOrNull()?.message.orEmpty()
                                )
                            )
                        } else {
                            onProgress(40, "packing-sba-dat", app.packageName)
                            val datFile = File(dir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_DAT))
                            val packRes = timer.measure("dat") {
                                SbaDaemonBridge.packTreesViaFd(
                                    context = context,
                                    backend = backend,
                                    sourceDirs = datRoots,
                                    outputArchiveFile = datFile,
                                    excludeCache = excludeCache,
                                    zstdLevel = zstdLevel,
                                    passphrase = dataPass,
                                    archiveMetaJson = SbaContainerFormat.buildAppDataMetaJson(
                                        packageName = app.packageName,
                                        entries = datRoots.map { it.first },
                                        encrypted = dataPass.isNotEmpty(),
                                        compressionPreset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel),
                                        backupCache = !excludeCache,
                                        includeDeviceProtectedData = wantsDeData,
                                        versionCode = app.versionCode,
                                        versionName = app.versionName
                                    )
                                ) { _, bytes, _ -> onProgress(50, "packing-sba-dat", RevVaultStore.formatBytes(bytes)) }
                            }
                            packRes.onSuccess { json ->
                                if (json.optBoolean("empty", false) || !datFile.isFile || datFile.length() == 0L) {
                                    datFile.delete()
                                    partOutcomes.add(PartOutcome("data", "Data", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0))
                                } else {
                                    parts[SbaContainerFormat.PART_DAT] = SbaPartMetadata(
                                        backupDate = nowMs,
                                        backupSize = datFile.length(),
                                        sizeMirrored = json.optLong("bytes", 0L),
                                        requiredMinAppVersion = app.versionCode,
                                        isEncrypted = dataPass.isNotEmpty(),
                                        encryptionMethod = if (dataPass.isNotEmpty()) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE,
                                        passwordHash = if (dataPass.isNotEmpty()) passwordHashHex(dataPass) else ""
                                    )
                                    partOutcomes.add(
                                        PartOutcome("data", "Data", PartOutcomeStatus.SUCCESS, datFile.length(), System.currentTimeMillis() - t0)
                                    )
                                }
                            }.onFailure { err ->
                                if (err is CancellationException) throw err
                                datFile.delete()
                                partOutcomes.add(
                                    PartOutcome("data", "Data", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_SBA_DAT", err.message.orEmpty())
                                )
                            }
                        }
                    }
                }
            }

            // 3. Independent external parts: extdat, exp (obb), med (media) with per-part limits & SpaceChecker
            val extParts = listOf(
                Triple(BackupItemType.EXTERNAL, SbaContainerFormat.PART_EXTDAT, "/data/media/${request.userId}/Android/data/${app.packageName}"),
                Triple(BackupItemType.OBB, SbaContainerFormat.PART_EXP, "/data/media/${request.userId}/Android/obb/${app.packageName}"),
                Triple(BackupItemType.MEDIA, SbaContainerFormat.PART_MED, "/data/media/${request.userId}/Android/media/${app.packageName}")
            )
            for ((itemType, partCode, remoteDir) in extParts) {
                coroutineContext.ensureActive()
                if (itemType !in request.items) continue
                val t0 = System.currentTimeMillis()
                val extEstBytes = RevDaemonClient.measurePathBytes(context, backend, remoteDir).coerceAtLeast(0L)
                val limitMb = partLimits.limitMbForPart(itemType.apiKey)
                if (limitMb > 0 && extEstBytes > limitMb.toLong() * 1024L * 1024L) {
                    partOutcomes.add(
                        PartOutcome(
                            partId = itemType.apiKey,
                            label = partCode.uppercase(),
                            status = PartOutcomeStatus.SKIPPED,
                            durationMs = System.currentTimeMillis() - t0,
                            errorCode = "ERR_SIZE_LIMIT",
                            errorMessage = "${partCode.uppercase()} (${RevVaultStore.formatBytes(extEstBytes)}) exceeds $limitMb MiB limit"
                        )
                    )
                    continue
                }
                val spaceRes = checkPartSpace(store.backupsRoot, extEstBytes, cfg, partCode.uppercase())
                if (spaceRes.isFailure) {
                    partOutcomes.add(
                        PartOutcome(
                            partId = itemType.apiKey,
                            label = partCode.uppercase(),
                            status = PartOutcomeStatus.FAILED,
                            durationMs = System.currentTimeMillis() - t0,
                            errorCode = "ERR_LOW_SPACE",
                            errorMessage = spaceRes.exceptionOrNull()?.message.orEmpty()
                        )
                    )
                    continue
                }
                val outFile = File(dir, SbaContainerFormat.partFileName(app.packageName, partCode))
                onProgress(65, "packing-sba-$partCode", app.packageName)
                val packRes = timer.measure(partCode) {
                    SbaDaemonBridge.packTreesViaFd(
                        context = context,
                        backend = backend,
                        sourceDirs = listOf(partCode to remoteDir),
                        outputArchiveFile = outFile,
                        excludeCache = excludeCache,
                        zstdLevel = zstdLevel,
                        passphrase = dataPass,
                        archiveMetaJson = SbaContainerFormat.buildAppDataMetaJson(
                            packageName = app.packageName,
                            entries = listOf(partCode),
                            encrypted = dataPass.isNotEmpty(),
                            compressionPreset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel),
                            backupCache = !excludeCache,
                            versionCode = app.versionCode,
                            versionName = app.versionName
                        )
                    )
                }
                packRes.onSuccess { json ->
                    if (json.optBoolean("empty", false) || !outFile.isFile || outFile.length() == 0L) {
                        outFile.delete()
                        partOutcomes.add(PartOutcome(itemType.apiKey, partCode.uppercase(), PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0))
                    } else {
                        parts[partCode] = SbaPartMetadata(
                            backupDate = nowMs,
                            backupSize = outFile.length(),
                            sizeMirrored = json.optLong("bytes", 0L),
                            requiredMinAppVersion = app.versionCode,
                            isEncrypted = dataPass.isNotEmpty(),
                            encryptionMethod = if (dataPass.isNotEmpty()) SbaContainerFormat.ENC_AEGIS_256 else SbaContainerFormat.ENC_NONE,
                            passwordHash = if (dataPass.isNotEmpty()) passwordHashHex(dataPass) else ""
                        )
                        partOutcomes.add(
                            PartOutcome(itemType.apiKey, partCode.uppercase(), PartOutcomeStatus.SUCCESS, outFile.length(), System.currentTimeMillis() - t0)
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    outFile.delete()
                    partOutcomes.add(
                        PartOutcome(itemType.apiKey, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_SBA_${partCode.uppercase()}", err.message.orEmpty())
                    )
                }
            }

            // 4. Collect LocalMetadata (SSAID, permissions, AppOps, battery whitelist, notification channels, accessibility, notification listeners)
            val sysMgr = RevSystemManager(context, store)
            val wantsSsaid = request.includeSsaid || BackupItemType.SSAID in request.items || cfg.includeSsaidDefault
            val ssaid = if (wantsSsaid && isDaemonRoot) {
                try {
                    RevDaemonClient.readPackageSsaid(context, backend, app.packageName, request.userId)
                        .optString("ssaid", "")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    ""
                }
            } else {
                ""
            }
            val capturePermsMeta = BackupItemType.PERMISSIONS in request.items || BackupItemType.DATA in request.items
            val perms = if (capturePermsMeta) {
                collectRuntimePermissions(context, app.packageName)
            } else {
                emptyList()
            }
            val (pkgOpsList, uidOpsList) = if (capturePermsMeta) {
                try {
                    val (pkgArr, uidArr) = sysMgr.captureAppOpsBundle(app.packageName, backend, request.userId)
                    fun toStates(arr: org.json.JSONArray): List<SbaAppOpState> = buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val op = o.optString("op")
                            val mode = o.optString("mode")
                            if (op.isNotBlank() && mode.isNotBlank()) add(SbaAppOpState(op, mode))
                        }
                    }
                    toStates(pkgArr) to toStates(uidArr)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList<SbaAppOpState>() to emptyList()
                }
            } else {
                emptyList<SbaAppOpState>() to emptyList()
            }
            val batteryWhitelisted = if (capturePermsMeta) {
                runCatching { sysMgr.captureBatteryWhitelist(app.packageName, backend) }.getOrDefault(false)
            } else false
            val notifAllowed = if (capturePermsMeta) {
                runCatching { sysMgr.captureNotificationPolicy(app.packageName, backend)?.optBoolean("allowed") }.getOrNull()
            } else null
            val notifPolicyXml = if (capturePermsMeta && isDaemonRoot) {
                runCatching {
                    RevDaemonClient.readNotificationPolicyPackage(context, backend, app.packageName)
                        .takeIf { it.isNotBlank() && it.length <= MAX_NOTIF_POLICY_XML_CHARS }
                        .orEmpty()
                }.getOrDefault("")
            } else ""
            val accessibilityList = runCatching {
                sysMgr.capturePackageComponentSetting(app.packageName, "enabled_accessibility_services", backend)
            }.getOrDefault(emptyList())
            val notifListenerList = runCatching {
                sysMgr.capturePackageComponentSetting(app.packageName, "enabled_notification_listeners", backend)
            }.getOrDefault(emptyList())
            val enabledNow = daemonPkgState.optBoolean("enabled", app.isEnabled)

            val metadata = LocalMetadata(
                packageName = app.packageName,
                name = app.label,
                versionCode = app.versionCode,
                versionName = app.versionName,
                installerPackage = app.installerPackage.orEmpty(),
                userId = request.userId,
                ssaid = ssaid,
                permissions = perms,
                appOps = pkgOpsList,
                uidAppOps = uidOpsList,
                batteryWhitelisted = batteryWhitelisted,
                notificationAllowed = notifAllowed,
                notificationPolicyXml = notifPolicyXml,
                appEnabledState = if (!enabledNow) 3 else 0,
                accessibilityComponents = accessibilityList,
                notificationAccessComponents = notifListenerList,
                note = request.note,
                dateBackup = nowMs,
                dateBackupUpdated = nowMs,
                parts = parts
            )
            SbaLayoutManager.writeMetadataAtomic(dir, metadata)
            if (!SbaLayoutManager.isValidBackupDir(dir)) {
                SbaLayoutManager.cleanupIfInvalid(dir)
                val firstErr = partOutcomes.firstOrNull { it.errorMessage.isNotBlank() }?.errorMessage
                error(firstErr ?: "ERR_EMPTY_BACKUP: No valid SBA part files produced for ${app.packageName}")
            }
            val manifest = SbaLayoutManager.toUnifiedManifest(metadata, dir)
            runCatching { store.indexRepository.upsertUnifiedBackup(manifest) }
            onProgress(100, "done", app.packageName)
            val anyFailed = partOutcomes.any { it.status == PartOutcomeStatus.FAILED }
            Result.success(
                manifest.toBackupRecord().copy(
                    runStatus = if (anyFailed) OperationRunStatus.COMPLETED_WITH_ISSUES else OperationRunStatus.SUCCESS,
                    partResults = partOutcomes,
                    timingSpans = timer.toDurationMap()
                )
            )
        } catch (ce: CancellationException) {
            backupDir?.let { SbaLayoutManager.cleanupIfInvalid(it) }
            throw ce
        } catch (t: Throwable) {
            backupDir?.let { SbaLayoutManager.cleanupIfInvalid(it) }
            Result.failure(t)
        }
    }

    private fun collectRuntimePermissions(context: Context, packageName: String): List<SbaPermissionState> =
        runCatching {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            }
            val names = pi.requestedPermissions ?: return@runCatching emptyList()
            val flags = pi.requestedPermissionsFlags ?: IntArray(names.size)
            names.indices.map { i ->
                val granted = (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                SbaPermissionState(id = names[i], granted = granted, flags = flags[i])
            }.take(256)
        }.getOrDefault(emptyList())

    private fun resolveCandidatePasswordForPart(
        store: RevVaultStore,
        pkg: String,
        explicitPassphrase: String,
        partMeta: SbaPartMetadata?,
        partFile: File? = null
    ): String {
        val candidates = store.resolveCandidatePasswords(pkg, explicitPassphrase)
        if (candidates.isEmpty()) return ""
        val isEncryptedByHeader = partFile != null && SbaLayoutManager.hasSbaMagic(partFile) &&
            runCatching {
                val hdr = ByteArray(SbaContainerFormat.HEADER_SIZE_V2)
                RandomAccessFile(partFile, "r").use { it.readFully(hdr) }
                SbaContainerReader.readHeader(hdr).isEncrypted
            }.getOrDefault(false)
        if ((partMeta == null || !partMeta.isEncrypted) && !isEncryptedByHeader) {
            return candidates.first()
        }
        if (partMeta != null && partMeta.passwordHash.isNotBlank()) {
            candidates.firstOrNull { passwordHashHex(it) == partMeta.passwordHash }?.let { return it }
        }
        if (candidates.size > 1 && partFile != null && isEncryptedByHeader) {
            candidates.firstOrNull { SbaContainerReader.verifyPassphraseFast(partFile, it) }?.let { return it }
        }
        return candidates.first()
    }

    internal data class InstalledAppSnapshot(
        val installed: Boolean,
        val hidden: Boolean,
        val isSystem: Boolean,
        val versionCode: Long,
        val versionName: String,
        val baseApkSize: Long,
        val hasSplits: Boolean,
        val hasSharedLibs: Boolean,
        val sourceDir: String,
        val splitSourceDirs: List<String>
    )

    private suspend fun queryInstalledSnapshot(
        context: Context,
        pkg: String,
        userId: Int,
        backend: RevDaemonClient.Backend?
    ): InstalledAppSnapshot {
        val pmPi: PackageInfo? = if (userId == 0) {
            runCatching {
                val flags = PackageManager.GET_SHARED_LIBRARY_FILES
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(flags.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(pkg, flags)
                }
            }.getOrNull()
        } else null

        val daemonJson = if (backend != null) {
            runCatching { RevDaemonClient.queryPackageState(context, backend, pkg, userId) }.getOrNull()
        } else null

        val ai = pmPi?.applicationInfo
        if (pmPi != null && ai != null) {
            val vc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pmPi.longVersionCode else @Suppress("DEPRECATION") pmPi.versionCode.toLong()
            val src = ai.sourceDir.orEmpty()
            val splits = ai.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()
            val hasLibs = ai.sharedLibraryFiles?.any { it.endsWith(".apk", ignoreCase = true) } == true
            return InstalledAppSnapshot(
                installed = true,
                hidden = false,
                isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                versionCode = vc,
                versionName = pmPi.versionName.orEmpty(),
                baseApkSize = src.takeIf { it.isNotBlank() }?.let { File(it).length() } ?: 0L,
                hasSplits = splits.isNotEmpty(),
                hasSharedLibs = hasLibs,
                sourceDir = src,
                splitSourceDirs = splits
            )
        }
        if (daemonJson != null && daemonJson.optBoolean("ok", false)) {
            val dInst = daemonJson.optBoolean("installed", false)
            val dHid = daemonJson.optBoolean("hidden", false) || (userId == 0 && dInst)
            val splitsArr = daemonJson.optJSONArray("splitSourceDirs")
            val splits = if (splitsArr != null) {
                (0 until splitsArr.length()).mapNotNull { splitsArr.optString(it).takeIf(String::isNotBlank) }
            } else emptyList()
            return InstalledAppSnapshot(
                installed = dInst,
                hidden = dHid,
                isSystem = daemonJson.optBoolean("isSystem", false),
                versionCode = daemonJson.optLong("versionCode", 0L),
                versionName = daemonJson.optString("versionName", ""),
                baseApkSize = daemonJson.optLong("apkSize", 0L),
                hasSplits = daemonJson.optBoolean("hasSplits", splits.isNotEmpty()),
                hasSharedLibs = daemonJson.optBoolean("hasSharedLibs", false),
                sourceDir = daemonJson.optString("sourceDir", ""),
                splitSourceDirs = splits
            )
        }
        return InstalledAppSnapshot(
            installed = false,
            hidden = false,
            isSystem = false,
            versionCode = 0L,
            versionName = "",
            baseApkSize = 0L,
            hasSplits = false,
            hasSharedLibs = false,
            sourceDir = "",
            splitSourceDirs = emptyList()
        )
    }

    /**
     * Exact Swift Backup v5.1.1 `Luq;.a` unchanged-APK check (used for skip-install on restore):
     * compares `versionCode`, `versionName`, base APK `sizeMirrored`, `splits` presence, and `libs` presence.
     */
    internal fun isSameInstalledApk(
        snap: InstalledAppSnapshot,
        apkDir: File,
        apkMeta: LocalMetadata,
        pkg: String,
        appFile: File
    ): Boolean {
        if (!snap.installed || snap.versionCode <= 0L || apkMeta.versionCode <= 0L) return false
        if (snap.versionCode != apkMeta.versionCode) return false
        if (snap.versionName.isNotBlank() && apkMeta.versionName.isNotBlank() && snap.versionName != apkMeta.versionName) {
            return false
        }
        val backupBaseSize = apkMeta.parts[SbaContainerFormat.PART_APP]?.sizeMirrored?.takeIf { it > 0L }
            ?: if (SbaLayoutManager.hasApkZipMagic(appFile)) appFile.length() else 0L
        if (backupBaseSize > 0L && snap.baseApkSize > 0L && backupBaseSize != snap.baseApkSize) {
            return false
        }
        val backupHasSplits = SbaLayoutManager.findPartFile(apkDir, SbaContainerFormat.PART_SPLITS, pkg) != null
        if (snap.hasSplits != backupHasSplits) return false
        val backupHasLibs = SbaLayoutManager.findPartFile(apkDir, SbaContainerFormat.PART_LIBS, pkg) != null
        if (backupHasLibs && !snap.hasSharedLibs) return false
        return true
    }

    private fun extractApksFromSbaFile(sbaFile: File, entryHint: String, passphrase: String?, stageDir: File): List<Pair<String, File>> {
        val extractDir = File(stageDir, "${entryHint}_${System.nanoTime()}").apply { mkdirs() }
        SbaContainerReader.streamEntry(sbaFile, entryHint, passphrase) { _, tarStream ->
            SbaTarStream.extractStreamToDirectory(tarStream, extractDir)
        }
        return extractDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".apk", ignoreCase = true) }
            .sortedBy { it.name }
            .map { it.name to it }
            .toList()
    }

    private fun extractLegacyZipApks(zipFile: File, stageDir: File): List<Pair<String, File>> {
        val extractDir = File(stageDir, "legacy_apk_${System.nanoTime()}").apply { mkdirs() }
        val canonRoot = extractDir.canonicalPath + File.separator
        val out = mutableListOf<Pair<String, File>>()
        java.util.zip.ZipInputStream(FileInputStream(zipFile).buffered()).use { zis ->
            val buf = ByteArray(128 * 1024)
            var entry = zis.nextEntry
            while (entry != null) {
                val name = entry.name
                if (!entry.isDirectory && !name.startsWith("/") && !name.contains("..") && name.endsWith(".apk", ignoreCase = true)) {
                    val dst = File(extractDir, File(name).name)
                    if (dst.canonicalPath.startsWith(canonRoot)) {
                        FileOutputStream(dst).use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                            fos.flush()
                            runCatching { fos.fd.sync() }
                        }
                        out.add(dst.name to dst)
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return out.sortedWith(
            compareBy<Pair<String, File>> {
                val n = it.first.lowercase()
                if (n == "base.apk" || n.startsWith("base")) 0 else 1
            }.thenBy { it.first }
        )
    }

    /**
     * Swift Backup v5.1.1 parity: installs shared-library APKs from `<pkg>.libs` BEFORE installing `<pkg>.app` + `<pkg>.splits`.
     */
    private suspend fun restoreSharedLibsBeforeApk(
        store: RevVaultStore,
        apkDir: File,
        apkMeta: LocalMetadata,
        pkg: String,
        passphrase: String,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend?,
        targetUserId: Int,
        installMutex: Mutex?,
        stageParent: File,
        onProgress: (Int, String, String) -> Unit
    ) {
        val libsFile = SbaLayoutManager.findPartFile(apkDir, SbaContainerFormat.PART_LIBS, pkg) ?: return
        val stageDir = File(stageParent, ".sba_libs_${System.nanoTime()}").apply { mkdirs() }
        try {
            val libsPass = resolveCandidatePasswordForPart(
                store, pkg, passphrase, apkMeta.parts[SbaContainerFormat.PART_LIBS], libsFile
            ).ifEmpty { null }
            val libApks = extractApksFromSbaFile(libsFile, SbaContainerFormat.PART_LIBS, libsPass, stageDir)
            if (libApks.isEmpty()) return
            for ((libName, libFile) in libApks) {
                if (silentBackend != null) {
                    val block = suspend {
                        RevDaemonClient.installApks(
                            context = store.context,
                            backend = silentBackend,
                            packageName = "",
                            apkPaths = listOf(libFile.absolutePath),
                            installerPackage = "",
                            userId = targetUserId,
                            allowDowngrade = false,
                            grantRuntimePermissions = false
                        )
                    }
                    val res = if (installMutex != null) installMutex.withLock { block() } else block()
                    if (res.optBoolean("ok", false)) {
                        logRestoreItem(store, "INFO", pkg, "Installed shared library $libName before $pkg")
                    } else {
                        logRestoreItem(store, "WARN", pkg, "Shared library $libName install returned: ${res.optString("message")}")
                    }
                } else {
                    val block = suspend {
                        installer.installRawApkFiles(
                            packageName = "",
                            apkEntries = listOf(libName to libFile),
                            onProgress = onProgress
                        )
                    }
                    val res = if (installMutex != null) installMutex.withLock { block() } else block()
                    if (res.isSuccess) {
                        logRestoreItem(store, "INFO", pkg, "Installed shared library $libName before $pkg")
                    } else {
                        logRestoreItem(store, "WARN", pkg, "Shared library $libName install skipped: ${res.exceptionOrNull()?.message}")
                    }
                }
            }
        } finally {
            stageDir.deleteRecursively()
        }
    }

    /**
     * Swift Backup v5.1.1 `AppDowngradeTask` clean root downgrade with `.downgrade` safety APK + CE data backup & rollback.
     */
    private suspend fun executeCleanRootDowngradeSba(
        store: RevVaultStore,
        pkg: String,
        backupParentDir: File,
        installedSnap: InstalledAppSnapshot,
        targetVersionCode: Long,
        stagedNewApkPaths: List<String>,
        effectiveInstaller: String,
        targetUserId: Int,
        backend: RevDaemonClient.Backend,
        grantAllPerms: Boolean,
        willOverwriteCeData: Boolean,
        cfg: AppEngineConfig,
        installMutex: Mutex?,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> {
        val context = store.context
        RevDaemonClient.forceStop(context, backend, pkg, targetUserId)
        val safetyDir = File(backupParentDir, ".downgrade").apply {
            deleteRecursively()
            mkdirs()
        }
        val savedSafetyApks = runCatching {
            val currentFiles = buildList {
                if (installedSnap.sourceDir.isNotBlank()) add("base_${installedSnap.versionCode}.apk" to File(installedSnap.sourceDir))
                installedSnap.splitSourceDirs.forEachIndexed { idx, sp ->
                    if (sp.isNotBlank()) add("split_${idx}_${File(sp).name}" to File(sp))
                }
            }
            if (currentFiles.isEmpty()) emptyList()
            else currentFiles.map { (dstName, srcFile) ->
                require(srcFile.isFile && srcFile.canRead() && srcFile.length() > 0L) {
                    "Installed APK unreadable: ${srcFile.absolutePath}"
                }
                val dst = File(safetyDir, dstName)
                FileInputStream(srcFile).use { inp ->
                    FileOutputStream(dst).use { out ->
                        inp.copyTo(out, 256 * 1024)
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                }
                require(dst.isFile && dst.length() == srcFile.length()) {
                    "Safety APK copy incomplete: ${dst.absolutePath}"
                }
                dst
            }
        }.getOrElse { emptyList() }

        if (savedSafetyApks.isEmpty()) {
            safetyDir.deleteRecursively()
            return Result.failure(
                IllegalStateException("ERR_DOWNGRADE_NO_SAFETY_APK: Refusing clean downgrade for $pkg because installed APK(s) could not be saved.")
            )
        }

        val ceDataPath = "/data/user/$targetUserId/$pkg"
        val safetyDataSba = File(safetyDir, "$pkg.downgrade.sba")
        val ceBytes = RevDaemonClient.measurePathBytes(context, backend, ceDataPath).coerceAtLeast(0L)
        if (ceBytes > 0L && checkPartSpace(safetyDir, ceBytes, cfg, "Downgrade safety snapshot").isSuccess) {
            onProgress(32, "downgrade-safety-backup", pkg)
            SbaDaemonBridge.packTreesViaFd(
                context = context,
                backend = backend,
                sourceDirs = listOf(SbaContainerFormat.DAT_ENTRY_CE to ceDataPath),
                outputArchiveFile = safetyDataSba,
                excludeCache = true,
                zstdLevel = SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel,
                passphrase = "",
                archiveMetaJson = SbaContainerFormat.buildAppDataMetaJson(
                    packageName = pkg,
                    entries = listOf(SbaContainerFormat.DAT_ENTRY_CE),
                    encrypted = false,
                    compressionPreset = SbaContainerFormat.CompressionPreset.FASTEST,
                    backupCache = false,
                    versionCode = installedSnap.versionCode,
                    versionName = installedSnap.versionName
                )
            )
        }

        suspend fun unpackSafetyCeIfNeeded() {
            if (!safetyDataSba.isFile || safetyDataSba.length() <= 0L) return
            val uidNow = RevDaemonClient.queryPackageState(context, backend, pkg, targetUserId).optInt("uid", -1)
            if (uidNow <= 0) return
            val curBytes = RevDaemonClient.measurePathBytes(context, backend, ceDataPath)
            if (curBytes <= 4096L) {
                SbaDaemonBridge.unpackTreesViaFd(
                    context = context,
                    backend = backend,
                    inputArchiveFile = safetyDataSba,
                    targets = listOf(SbaContainerFormat.DAT_ENTRY_CE to ceDataPath),
                    passphrase = "",
                    targetUid = uidNow,
                    targetGid = uidNow,
                    cacheGid = RevPosixFs.computeCacheGidForUid(uidNow),
                    restoreSelinux = false
                )
            }
        }

        onProgress(38, "uninstalling-newer", pkg)
        val uninstCode = RevDaemonClient.uninstallPackageKeepData(context, backend, pkg, targetUserId)
        if (uninstCode != 0) {
            safetyDir.deleteRecursively()
            return Result.failure(
                IllegalStateException("ERR_DOWNGRADE_UNINSTALL: Failed to uninstall $pkg for downgrade (exit $uninstCode)")
            )
        }

        onProgress(45, "installing-older", pkg)
        val installBlock = suspend {
            RevDaemonClient.installApks(
                context = context,
                backend = backend,
                packageName = pkg,
                apkPaths = stagedNewApkPaths,
                installerPackage = effectiveInstaller,
                userId = targetUserId,
                allowDowngrade = true,
                grantRuntimePermissions = grantAllPerms
            )
        }
        val installRes = if (installMutex != null) installMutex.withLock { installBlock() } else installBlock()
        val afterSnap = queryInstalledSnapshot(context, pkg, targetUserId, backend)
        if (installRes.optBoolean("ok", false) && afterSnap.installed &&
            (targetVersionCode <= 0L || afterSnap.versionCode <= 0L || afterSnap.versionCode == targetVersionCode)
        ) {
            if (!willOverwriteCeData) {
                runCatching { unpackSafetyCeIfNeeded() }
            }
            safetyDir.deleteRecursively()
            logRestoreItem(store, "INFO", pkg, "Downgraded $pkg cleanly (v${installedSnap.versionCode} -> v$targetVersionCode)")
            return Result.success("Downgraded $pkg (v${installedSnap.versionCode} -> v$targetVersionCode)")
        }

        val installErr = installRes.optString("message", "downgrade install failed")
        onProgress(50, "rolling-back-downgrade", pkg)
        val rbBlock = suspend {
            RevDaemonClient.installApks(
                context = context,
                backend = backend,
                packageName = pkg,
                apkPaths = savedSafetyApks.map { it.absolutePath },
                installerPackage = effectiveInstaller,
                userId = targetUserId,
                allowDowngrade = true,
                grantRuntimePermissions = grantAllPerms
            )
        }
        val rbRes = if (installMutex != null) installMutex.withLock { rbBlock() } else rbBlock()
        val rbSnap = queryInstalledSnapshot(context, pkg, targetUserId, backend)
        return if (rbRes.optBoolean("ok", false) && rbSnap.installed) {
            runCatching { unpackSafetyCeIfNeeded() }
            safetyDir.deleteRecursively()
            logRestoreItem(store, "WARN", pkg, "Downgrade failed ($installErr); rolled back to v${installedSnap.versionCode}")
            Result.failure(
                IllegalStateException("ERR_DOWNGRADE_INSTALL: Downgrade of $pkg to v$targetVersionCode failed ($installErr); rolled back safely to v${installedSnap.versionCode}")
            )
        } else {
            val rbErr = rbRes.optString("message", "rollback failed")
            logRestoreItem(store, "ERROR", pkg, "Downgrade failed ($installErr) and rollback failed ($rbErr); safety copy preserved at ${safetyDir.absolutePath}")
            Result.failure(
                IllegalStateException("ERR_DOWNGRADE_ROLLBACK_FAILED: Downgrade failed ($installErr) and rollback failed ($rbErr). Safety copy preserved at ${safetyDir.absolutePath}")
            )
        }
    }

    private fun resolveShizukuReadableStageParent(store: RevVaultStore, backend: RevDaemonClient.Backend?): File {
        if (backend == RevDaemonClient.Backend.SHIZUKU) {
            val root = store.backupsRoot
            if (root.exists() && root.canWrite()) return root
            Environment.getExternalStorageDirectory()?.takeIf { it.exists() && it.canWrite() }?.let { return it }
        }
        return store.context.cacheDir
    }

    suspend fun restoreAppLocalSba(
        store: RevVaultStore,
        dir: File,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend? = null,
        installerPackage: String = "",
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        hasDependentParts: Boolean = false,
        targetUserId: Int = 0,
        installMutex: Mutex? = null,
        onProgress: (Int, String, String) -> Unit
    ): Result<RevPrivilegedAppEngine.RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val context = store.context
        val timer = StageTimer()
        try {
            coroutineContext.ensureActive()
            val meta = SbaLayoutManager.readMetadata(dir)
            val pkg = meta.packageName.ifBlank { dir.parentFile?.name.orEmpty() }
            val isDaemonRoot = silentBackend != null && RevDaemonClient.isDaemonRootUid(context, silentBackend)
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = pkg,
                activeMode = when {
                    isDaemonRoot -> PrivilegeMode.ROOT
                    silentBackend != null -> PrivilegeMode.SHIZUKU
                    else -> PrivilegeMode.STANDARD
                },
                selfPackage = context.packageName,
                shizukuBackendActive = silentBackend == RevDaemonClient.Backend.SHIZUKU
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")

            val cfg = store.readConfig()
            val wantedKeys = (if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems)
                .map { it.apiKey }.toSet()
            val effectiveHasOtherParts = hasDependentParts || (wantedKeys - "apk").isNotEmpty()
            val partOutcomes = mutableListOf<PartOutcome>()
            val summaryParts = mutableListOf<String>()

            // Check hidden package before touching APK or data when elevated verification is available
            val installedSnap = queryInstalledSnapshot(context, pkg, targetUserId, silentBackend)
            if (silentBackend != null && targetUserId == 0 && installedSnap.hidden && installedSnap.installed) {
                error(hiddenPackageErrorMessage(pkg))
            }

            if (silentBackend == null) {
                for (privKey in listOf("data", "data_de", "permissions", "ssaid", "profiles")) {
                    if (privKey in wantedKeys) {
                        partOutcomes.add(
                            PartOutcome(
                                partId = privKey,
                                label = privKey.uppercase(),
                                status = PartOutcomeStatus.SKIPPED,
                                errorCode = "ERR_PRIVILEGE_REQUIRED",
                                errorMessage = "${privKey.uppercase()} restore requires Root or Shizuku"
                            )
                        )
                    }
                }
            }

            if ("apk" in wantedKeys) {
                coroutineContext.ensureActive()
                val t0 = System.currentTimeMillis()
                var apkSourceDir = dir
                var apkSourceMeta = meta
                var appFile = SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_APP, pkg)
                var legacyFallbackZip: File? = null

                // Swift Backup v5.1.1 parity: when chosen backup has no APK, locate newest sibling backup with an APK!
                if (appFile == null) {
                    val fallbackDir = SbaLayoutManager.findFallbackApkBackupDir(store.allBackupRoots(), pkg, dir)
                    if (fallbackDir != null) {
                        if (SbaLayoutManager.isSbaBackupDir(fallbackDir) && !SbaLayoutManager.isLegacyBackupDir(fallbackDir)) {
                            appFile = SbaLayoutManager.findPartFile(fallbackDir, SbaContainerFormat.PART_APP, pkg)
                            if (appFile != null) {
                                apkSourceDir = fallbackDir
                                apkSourceMeta = runCatching { SbaLayoutManager.readMetadata(fallbackDir) }.getOrDefault(meta)
                            }
                        } else if (File(fallbackDir, "apk.zip").isFile) {
                            legacyFallbackZip = File(fallbackDir, "apk.zip")
                            apkSourceDir = fallbackDir
                        }
                        if (appFile != null || legacyFallbackZip != null) {
                            val fbMsg = "No APK in backup ${dir.name}. Installing APK from backup ${fallbackDir.name}"
                            logRestoreItem(store, "INFO", pkg, fbMsg)
                            summaryParts.add(fbMsg)
                        }
                    }
                }

                if (appFile == null && legacyFallbackZip == null) {
                    if (installedSnap.installed && effectiveHasOtherParts) {
                        val msg = "No APK in backup; continuing restore onto installed $pkg"
                        summaryParts.add(msg)
                        partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_MISSING_PART", errorMessage = msg))
                    } else {
                        partOutcomes.add(
                            PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_MISSING_PART", errorMessage = "No APK found in ${dir.name} or any other backup of $pkg")
                        )
                    }
                } else {
                    val backupVc = apkSourceMeta.versionCode
                    val isSameApk = appFile != null && isSameInstalledApk(installedSnap, apkSourceDir, apkSourceMeta, pkg, appFile)
                    val isDowngrade = installedSnap.installed && installedSnap.versionCode > 0L && backupVc > 0L && backupVc < installedSnap.versionCode
                    val effAllowDowngrade = allowDowngrade || cfg.allowBatchApkDowngrades
                    val effInPlaceDowngrade = inPlaceDowngrade || cfg.inPlaceApkDowngrades
                    val grantAllOnInstall = silentBackend != null && cfg.runtimePermissionsRestoreMode.equals("all", ignoreCase = true)

                    if (isSameApk && !effInPlaceDowngrade) {
                        val msg = "Skipped APK install: identical version & size already installed (v$backupVc)"
                        summaryParts.add(msg)
                        partOutcomes.add(
                            PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SAME_VERSION", errorMessage = msg)
                        )
                    } else if (isDowngrade && installedSnap.isSystem) {
                        val msg = "Skipped APK installation. System apps must not be downgraded!"
                        logRestoreItem(store, "WARN", pkg, msg)
                        summaryParts.add(msg)
                        partOutcomes.add(
                            PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SYSTEM_APP_DOWNGRADE", errorMessage = msg)
                        )
                    } else if (isDowngrade && !effAllowDowngrade) {
                        val msg = "Skipped APK install: installed v${installedSnap.versionCode} is newer than backup v$backupVc"
                        if (effectiveHasOtherParts) {
                            summaryParts.add(msg)
                            partOutcomes.add(
                                PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_APK_DOWNGRADE_SKIPPED", errorMessage = msg)
                            )
                        } else {
                            partOutcomes.add(
                                PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_APK_DOWNGRADE", errorMessage = "$msg. Enable APK downgrade to proceed.")
                            )
                        }
                    } else {
                        val stageParent = resolveShizukuReadableStageParent(store, silentBackend)
                        val splitsFile = if (legacyFallbackZip == null) SbaLayoutManager.findPartFile(apkSourceDir, SbaContainerFormat.PART_SPLITS, pkg) else null
                        val estApkBytes = (appFile?.length() ?: legacyFallbackZip?.length() ?: 0L) + (splitsFile?.length() ?: 0L)
                        checkPartSpace(Environment.getDataDirectory(), estApkBytes, cfg, "APK").getOrThrow()

                        // 1a. Shared library APKs (<pkg>.libs) BEFORE main APK
                        if (legacyFallbackZip == null) {
                            restoreSharedLibsBeforeApk(
                                store = store,
                                apkDir = apkSourceDir,
                                apkMeta = apkSourceMeta,
                                pkg = pkg,
                                passphrase = passphrase,
                                installer = installer,
                                silentBackend = silentBackend,
                                targetUserId = targetUserId,
                                installMutex = installMutex,
                                stageParent = stageParent,
                                onProgress = onProgress
                            )
                        }

                        val effInstaller = if (installerPackage.isNotBlank()) {
                            installerPackage
                        } else {
                            cfg.resolveTargetInstaller(
                                spoofInstallerRequested = false,
                                fallbackInstaller = apkSourceMeta.installerPackage
                            )
                        }
                        val isRawApk = appFile != null && SbaLayoutManager.hasApkZipMagic(appFile)
                        val shizukuCanReadDirect = silentBackend != RevDaemonClient.Backend.SHIZUKU ||
                            !appFile?.absolutePath.orEmpty().startsWith("/data/user/")

                        val installResult: Result<String> = if (isRawApk && appFile != null && splitsFile == null && !isDowngrade && shizukuCanReadDirect) {
                            // Fast path matching Swift Backup v5.1.1: stream raw <pkg>.app straight into PackageInstaller session!
                            if (silentBackend == null) {
                                val block = suspend {
                                    installer.installRawApkFiles(
                                        packageName = pkg,
                                        apkEntries = listOf("base.apk" to appFile),
                                        onProgress = onProgress,
                                        expectedVersionCode = backupVc,
                                        installerPackage = effInstaller
                                    )
                                }
                                if (installMutex != null) installMutex.withLock { block() } else block()
                            } else {
                                val block = suspend {
                                    RevDaemonClient.installApks(
                                        context = context,
                                        backend = silentBackend,
                                        packageName = pkg,
                                        apkPaths = listOf(appFile.absolutePath),
                                        installerPackage = effInstaller,
                                        userId = targetUserId,
                                        allowDowngrade = false,
                                        grantRuntimePermissions = grantAllOnInstall
                                    )
                                }
                                val daemonRes = if (installMutex != null) installMutex.withLock { block() } else block()
                                if (daemonRes.optBoolean("ok", false)) {
                                    Result.success("Installed $pkg silently (raw APK)")
                                } else {
                                    Result.failure(IllegalStateException(daemonRes.optString("message", "Silent APK install failed")))
                                }
                            }
                        } else {
                            checkPartSpace(stageParent, estApkBytes, cfg, "APK staging").getOrThrow()
                            val stageDir = File(stageParent, ".sba_apk_${System.nanoTime()}").apply { mkdirs() }
                            try {
                                val stagedApkFiles = mutableListOf<Pair<String, File>>()
                                if (legacyFallbackZip != null) {
                                    stagedApkFiles.addAll(extractLegacyZipApks(legacyFallbackZip, stageDir))
                                } else if (appFile != null) {
                                    if (isRawApk && shizukuCanReadDirect) {
                                        stagedApkFiles.add("base.apk" to appFile)
                                    } else if (isRawApk) {
                                        val copied = File(stageDir, "base.apk")
                                        appFile.copyTo(copied, overwrite = true)
                                        stagedApkFiles.add("base.apk" to copied)
                                    } else {
                                        val appPass = resolveCandidatePasswordForPart(
                                            store, pkg, passphrase, apkSourceMeta.parts[SbaContainerFormat.PART_APP], appFile
                                        ).ifEmpty { null }
                                        stagedApkFiles.addAll(extractApksFromSbaFile(appFile, SbaContainerFormat.PART_APP, appPass, stageDir))
                                    }
                                    if (splitsFile != null) {
                                        val spPass = resolveCandidatePasswordForPart(
                                            store, pkg, passphrase, apkSourceMeta.parts[SbaContainerFormat.PART_SPLITS], splitsFile
                                        ).ifEmpty { null }
                                        stagedApkFiles.addAll(extractApksFromSbaFile(splitsFile, SbaContainerFormat.PART_SPLITS, spPass, stageDir))
                                    }
                                }
                                if (stagedApkFiles.isEmpty()) {
                                    Result.failure(IllegalStateException("ERR_NO_APK: No APK files extracted for $pkg"))
                                } else if (silentBackend == null) {
                                    val block = suspend {
                                        installer.installRawApkFiles(
                                            packageName = pkg,
                                            apkEntries = stagedApkFiles,
                                            onProgress = onProgress,
                                            expectedVersionCode = backupVc,
                                            installerPackage = effInstaller
                                        )
                                    }
                                    if (installMutex != null) installMutex.withLock { block() } else block()
                                } else if (isDowngrade && isDaemonRoot && !effInPlaceDowngrade) {
                                    executeCleanRootDowngradeSba(
                                        store = store,
                                        pkg = pkg,
                                        backupParentDir = dir.parentFile ?: store.backupsRoot,
                                        installedSnap = installedSnap,
                                        targetVersionCode = backupVc,
                                        stagedNewApkPaths = stagedApkFiles.map { it.second.absolutePath },
                                        effectiveInstaller = effInstaller,
                                        targetUserId = targetUserId,
                                        backend = silentBackend,
                                        grantAllPerms = grantAllOnInstall,
                                        willOverwriteCeData = "data" in wantedKeys && SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_DAT, pkg) != null,
                                        cfg = cfg,
                                        installMutex = installMutex,
                                        onProgress = onProgress
                                    )
                                } else {
                                    val paths = stagedApkFiles.map { it.second.absolutePath }
                                    val block = suspend {
                                        RevDaemonClient.installApks(
                                            context = context,
                                            backend = silentBackend,
                                            packageName = pkg,
                                            apkPaths = paths,
                                            installerPackage = effInstaller,
                                            userId = targetUserId,
                                            allowDowngrade = isDowngrade && effAllowDowngrade,
                                            grantRuntimePermissions = grantAllOnInstall
                                        )
                                    }
                                    val daemonRes = if (installMutex != null) installMutex.withLock { block() } else block()
                                    if (daemonRes.optBoolean("ok", false)) {
                                        Result.success("Installed $pkg silently (${paths.size} APK(s))")
                                    } else {
                                        Result.failure(IllegalStateException(daemonRes.optString("message", "Silent APK install failed")))
                                    }
                                }
                            } finally {
                                stageDir.deleteRecursively()
                            }
                        }
                        val processedLen = appFile?.length() ?: legacyFallbackZip?.length() ?: 0L
                        installResult.onSuccess { msg ->
                            summaryParts.add(msg)
                            partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.SUCCESS, processedLen, System.currentTimeMillis() - t0))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            val code = if (err.message?.startsWith("ERR_") == true) err.message!!.substringBefore(":") else "ERR_INSTALL"
                            partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, code, err.message.orEmpty()))
                        }
                    }
                }
            }

            // Local non-daemon restore of external / obb / media when requested directly
            if (silentBackend == null) {
                val extRoot = Environment.getExternalStorageDirectory()
                if (extRoot != null) {
                    val localExtras = listOf(
                        Triple("external", SbaContainerFormat.PART_EXTDAT, "Android/data/$pkg"),
                        Triple("obb", SbaContainerFormat.PART_EXP, "Android/obb/$pkg"),
                        Triple("media", SbaContainerFormat.PART_MED, "Android/media/$pkg")
                    )
                    for ((key, partCode, relSub) in localExtras) {
                        coroutineContext.ensureActive()
                        if (key !in wantedKeys) continue
                        val partFile = SbaLayoutManager.findPartFile(dir, partCode, pkg) ?: continue
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (key == "external" || key == "obb")) {
                            partOutcomes.add(
                                PartOutcome(
                                    partId = key,
                                    label = partCode.uppercase(),
                                    status = PartOutcomeStatus.SKIPPED,
                                    errorCode = "ERR_PRIVILEGE_REQUIRED",
                                    errorMessage = "Android 11+ restricts ${relSub.substringBeforeLast('/')}; enable Root or Shizuku"
                                )
                            )
                            continue
                        }
                        val t0 = System.currentTimeMillis()
                        val estRaw = meta.parts[partCode]?.sizeMirrored?.takeIf { it > 0L } ?: partFile.length()
                        val spaceRes = checkPartSpace(extRoot, estRaw, cfg, partCode.uppercase())
                        if (spaceRes.isFailure) {
                            partOutcomes.add(
                                PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_LOW_SPACE", spaceRes.exceptionOrNull()?.message.orEmpty())
                            )
                            continue
                        }
                        val partPass = resolveCandidatePasswordForPart(store, pkg, passphrase, meta.parts[partCode], partFile)
                            .ifEmpty { null }
                        val dstDir = File(extRoot, relSub)
                        onProgress(75, "unpacking-sba-$partCode", pkg)
                        try {
                            timer.measure(partCode) {
                                SbaContainerReader.streamEntry(partFile, partCode, partPass) { _, tarStream ->
                                    SbaTarStream.extractStreamToDirectory(tarStream, dstDir)
                                }
                            }
                            partOutcomes.add(
                                PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.SUCCESS, partFile.length(), System.currentTimeMillis() - t0)
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (err: Throwable) {
                            partOutcomes.add(
                                PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_SBA_${partCode.uppercase()}", err.message.orEmpty())
                            )
                        }
                    }
                }
            }

            val anyFailed = partOutcomes.any { it.status == PartOutcomeStatus.FAILED }
            val anySucceeded = partOutcomes.any { it.status == PartOutcomeStatus.SUCCESS }
            val status = when {
                anyFailed && !anySucceeded -> OperationRunStatus.FAILED
                anyFailed -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.SUCCESS
            }
            Result.success(
                RevPrivilegedAppEngine.RestoreExecutionOutcome(
                    summary = summaryParts.joinToString("; ").ifBlank { "SBA restore completed for $pkg" },
                    partResults = partOutcomes,
                    runStatus = status,
                    timingSpans = timer.toDurationMap()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    suspend fun restoreAppPrivilegedSba(
        store: RevVaultStore,
        dir: File,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        backend: RevDaemonClient.Backend,
        installer: LocalPackageInstaller,
        spoofInstaller: Boolean = false,
        includeSsaid: Boolean = false,
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        isBatchRestore: Boolean = false,
        targetUserIdOverride: Int = -1,
        installMutex: Mutex? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<RevPrivilegedAppEngine.RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val context = store.context
        val timer = StageTimer()
        try {
            coroutineContext.ensureActive()
            val meta = SbaLayoutManager.readMetadata(dir)
            val pkg = meta.packageName.ifBlank { dir.parentFile?.name.orEmpty() }
            val isDaemonRoot = RevDaemonClient.isDaemonRootUid(context, backend)
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = pkg,
                activeMode = if (isDaemonRoot) PrivilegeMode.ROOT else PrivilegeMode.SHIZUKU,
                selfPackage = context.packageName,
                shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")

            val targetUserId = if (targetUserIdOverride >= 0) targetUserIdOverride else meta.userId
            val cfg = store.readConfig()
            val targetInstaller = cfg.resolveTargetInstaller(spoofInstaller, meta.installerPackage)
            val wantedKeys = (if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems)
                .map { it.apiKey }.toSet()
            val hasOtherParts = (wantedKeys - "apk").isNotEmpty() || includeSsaid
            val partOutcomes = mutableListOf<PartOutcome>()
            val summaryParts = mutableListOf<String>()

            // Pre-restore hidden-package check (Swift Backup v5.1.1 parity)
            val preSnap = queryInstalledSnapshot(context, pkg, targetUserId, backend)
            if (targetUserId == 0 && preSnap.hidden && preSnap.installed) {
                error(hiddenPackageErrorMessage(pkg))
            }
            if (preSnap.hidden && !preSnap.installed && "apk" !in wantedKeys) {
                error(hiddenPackageErrorMessage(pkg))
            }
            val wasInstalledBefore = preSnap.installed

            // 1. APK / Splits / Shared-library APKs (.libs) + sibling-backup fallback + downgrade rollback
            if ("apk" in wantedKeys) {
                coroutineContext.ensureActive()
                val apkRes = restoreAppLocalSba(
                    store = store,
                    dir = dir,
                    passphrase = passphrase,
                    selectedItems = setOf(BackupItemType.APK),
                    installer = installer,
                    silentBackend = backend,
                    installerPackage = targetInstaller,
                    allowDowngrade = allowDowngrade || cfg.allowBatchApkDowngrades,
                    inPlaceDowngrade = inPlaceDowngrade || cfg.inPlaceApkDowngrades,
                    hasDependentParts = hasOtherParts,
                    targetUserId = targetUserId,
                    installMutex = installMutex,
                    onProgress = onProgress
                )
                apkRes.onSuccess { outcome ->
                    partOutcomes.addAll(outcome.partResults)
                    summaryParts.add(outcome.summary)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    val code = if (err.message?.startsWith("ERR_") == true) err.message!!.substringBefore(":") else "ERR_INSTALL"
                    partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, 0L, 0L, code, err.message.orEmpty()))
                }
            }

            // 2. Post-APK installed & hidden-package verification + fresh target UID + force-stop before data/ext restore
            val pkgState = RevDaemonClient.queryPackageState(context, backend, pkg, targetUserId)
            val isInstalledNow = pkgState.optBoolean("installed", false)
            val isHiddenNow = pkgState.optBoolean("hidden", false)
            if (isHiddenNow && !isInstalledNow) {
                error(hiddenPackageErrorMessage(pkg))
            }
            if (targetUserId == 0 && isInstalledNow) {
                val pmVisibleAfter = runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid > 0 }.getOrDefault(false)
                if (!pmVisibleAfter) {
                    error(hiddenPackageErrorMessage(pkg))
                }
            }
            val targetUid = pkgState.optInt("uid", -1)
            val cacheGid = RevPosixFs.computeCacheGidForUid(targetUid)

            val wantsDataOrExt = wantedKeys.any { it in setOf("data", "data_de", "external", "obb", "media") }
            var disableForExt = false
            var cancelledDuringRestore: CancellationException? = null

            try {
                if (wantsDataOrExt && isInstalledNow) {
                    // Swift Backup v5.1.1 parity: always force-stop target app BEFORE unpacking data/extdat/exp/med!
                    RevDaemonClient.forceStop(context, backend, pkg, targetUserId)
                }

                // 3. Restore CE ("data") + DE ("data_de") via native fd-passing
                val datTargets = buildList {
                    if ("data" in wantedKeys) add(SbaContainerFormat.DAT_ENTRY_CE to "/data/user/$targetUserId/$pkg")
                    if ("data_de" in wantedKeys) add(SbaContainerFormat.DAT_ENTRY_DE to "/data/user_de/$targetUserId/$pkg")
                }
                if (datTargets.isNotEmpty()) {
                    coroutineContext.ensureActive()
                    val datFile = SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_DAT, pkg)
                    val t0 = System.currentTimeMillis()
                    when {
                        isBatchRestore && pkg == GMS_PACKAGE -> {
                            val gmsMsg = "Skipping Play services data in batch restore."
                            logRestoreItem(store, "INFO", pkg, gmsMsg)
                            summaryParts.add(gmsMsg)
                            partOutcomes.add(PartOutcome("data", "Data", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_GMS_BATCH_SKIP", errorMessage = gmsMsg))
                        }
                        !isDaemonRoot -> {
                            partOutcomes.add(
                                PartOutcome("data", "Data", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_ROOT_REQUIRED", errorMessage = "Shizuku (ADB uid 2000) cannot write /data/data; Root is required")
                            )
                        }
                        datFile == null -> {
                            partOutcomes.add(
                                PartOutcome("data", "Data", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_MISSING_PART", errorMessage = "No data archive in backup")
                            )
                        }
                        !isInstalledNow || targetUid <= 0 -> {
                            partOutcomes.add(
                                PartOutcome("data", "Data", PartOutcomeStatus.FAILED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_NOT_INSTALLED", errorMessage = "Cannot restore data: $pkg is not installed (uid=$targetUid)")
                            )
                        }
                        else -> {
                            val estDatSize = meta.parts[SbaContainerFormat.PART_DAT]?.sizeMirrored?.takeIf { it > 0L } ?: datFile.length()
                            val spaceRes = checkPartSpace(Environment.getDataDirectory(), estDatSize, cfg, "Data")
                            if (spaceRes.isFailure) {
                                partOutcomes.add(
                                    PartOutcome("data", "Data", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_LOW_SPACE", spaceRes.exceptionOrNull()?.message.orEmpty())
                                )
                            } else {
                                val datPass = resolveCandidatePasswordForPart(store, pkg, passphrase, meta.parts[SbaContainerFormat.PART_DAT], datFile)
                                onProgress(60, "unpacking-sba-dat", pkg)
                                val unpackRes = timer.measure("dat") {
                                    SbaDaemonBridge.unpackTreesViaFd(
                                        context = context,
                                        backend = backend,
                                        inputArchiveFile = datFile,
                                        targets = datTargets,
                                        passphrase = datPass,
                                        targetUid = targetUid,
                                        targetGid = targetUid,
                                        cacheGid = cacheGid,
                                        restoreSelinux = false
                                    )
                                }
                                unpackRes.onSuccess {
                                    partOutcomes.add(PartOutcome("data", "Data", PartOutcomeStatus.SUCCESS, datFile.length(), System.currentTimeMillis() - t0))
                                }.onFailure { err ->
                                    if (err is CancellationException) throw err
                                    val code = if (err.message?.startsWith("ERR_") == true) err.message!!.substringBefore(":") else "ERR_SBA_DAT"
                                    partOutcomes.add(PartOutcome("data", "Data", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, code, err.message.orEmpty()))
                                }
                            }
                        }
                    }
                }

                // 4. Restore extdat / exp / med onto /data/media (AID_MEDIA_RW = 1023, kernel-inherited media_rw label)
                val extSpecs = listOf(
                    Triple("external", SbaContainerFormat.PART_EXTDAT, "/data/media/$targetUserId/Android/data/$pkg"),
                    Triple("obb", SbaContainerFormat.PART_EXP, "/data/media/$targetUserId/Android/obb/$pkg"),
                    Triple("media", SbaContainerFormat.PART_MED, "/data/media/$targetUserId/Android/media/$pkg")
                )
                disableForExt = isInstalledNow && !wasInstalledBefore && ("external" in wantedKeys) &&
                    SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_EXTDAT, pkg) != null
                if (disableForExt) {
                    runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, targetUserId, 3) }
                }
                for ((key, partCode, remoteDir) in extSpecs) {
                    coroutineContext.ensureActive()
                    if (key !in wantedKeys) continue
                    val partFile = SbaLayoutManager.findPartFile(dir, partCode, pkg) ?: continue
                    val t0 = System.currentTimeMillis()
                    val estSize = meta.parts[partCode]?.sizeMirrored?.takeIf { it > 0L } ?: partFile.length()
                    val spaceRes = checkPartSpace(Environment.getExternalStorageDirectory() ?: Environment.getDataDirectory(), estSize, cfg, partCode.uppercase())
                    if (spaceRes.isFailure) {
                        partOutcomes.add(
                            PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_LOW_SPACE", spaceRes.exceptionOrNull()?.message.orEmpty())
                        )
                        continue
                    }
                    val partPass = resolveCandidatePasswordForPart(store, pkg, passphrase, meta.parts[partCode], partFile)
                    onProgress(78, "unpacking-sba-$partCode", pkg)
                    val unpackRes = timer.measure(partCode) {
                        SbaDaemonBridge.unpackTreesViaFd(
                            context = context,
                            backend = backend,
                            inputArchiveFile = partFile,
                            targets = listOf(partCode to remoteDir),
                            passphrase = partPass,
                            targetUid = AID_MEDIA_RW,
                            targetGid = AID_MEDIA_RW,
                            cacheGid = -1,
                            restoreSelinux = false
                        )
                    }
                    unpackRes.onSuccess {
                        partOutcomes.add(PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.SUCCESS, partFile.length(), System.currentTimeMillis() - t0))
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        val code = if (err.message?.startsWith("ERR_") == true) err.message!!.substringBefore(":") else "ERR_SBA_${partCode.uppercase()}"
                        partOutcomes.add(PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, code, err.message.orEmpty()))
                    }
                }
            } catch (ce: CancellationException) {
                cancelledDuringRestore = ce
            } finally {
                // 5. Swift Backup v5.1.1 parity: post-restore re-enable + permissions/AppOps/SSAID/notification channels/accessibility
                // execute inside finally (NonCancellable) whenever the package is installed — even if cancelled mid-restore!
                withContext(NonCancellable) {
                    if (disableForExt) {
                        val reEnabled = runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, targetUserId, 0) }.getOrDefault(false)
                        logRestoreItem(store, if (reEnabled) "INFO" else "WARN", pkg, "Re-enable package after extdat restore: $reEnabled")
                    }
                    val postInstalled = isInstalledNow ||
                        runCatching { RevDaemonClient.queryPackageState(context, backend, pkg, targetUserId).optBoolean("installed", false) }.getOrDefault(false)
                    if (postInstalled) {
                        applyPostRestoreMetadataNonCancellable(
                            store = store,
                            meta = meta,
                            pkg = pkg,
                            targetUserId = targetUserId,
                            backend = backend,
                            isDaemonRoot = isDaemonRoot,
                            wantedKeys = wantedKeys,
                            targetInstaller = targetInstaller,
                            includeSsaid = includeSsaid,
                            cfg = cfg,
                            partOutcomes = partOutcomes
                        )
                    }
                }
            }
            if (cancelledDuringRestore != null) throw cancelledDuringRestore!!

            val anyFailed = partOutcomes.any { it.status == PartOutcomeStatus.FAILED }
            val anySucceeded = partOutcomes.any { it.status == PartOutcomeStatus.SUCCESS }
            if (cfg.relaunchApps && !isBatchRestore && !anyFailed && meta.appEnabledState != 3 && targetUserId == 0) {
                runCatching {
                    context.packageManager.getLaunchIntentForPackage(pkg)?.let { intent ->
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        logRestoreItem(store, "INFO", pkg, "Relaunched $pkg after restore")
                    }
                }
            }
            val runStatus = when {
                anyFailed && !anySucceeded -> OperationRunStatus.FAILED
                anyFailed -> OperationRunStatus.COMPLETED_WITH_ISSUES
                else -> OperationRunStatus.SUCCESS
            }
            Result.success(
                RevPrivilegedAppEngine.RestoreExecutionOutcome(
                    summary = summaryParts.joinToString("; ").ifBlank { "SBA2 restore completed for $pkg" },
                    partResults = partOutcomes,
                    runStatus = runStatus,
                    timingSpans = timer.toDurationMap()
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun applyPostRestoreMetadataNonCancellable(
        store: RevVaultStore,
        meta: LocalMetadata,
        pkg: String,
        targetUserId: Int,
        backend: RevDaemonClient.Backend,
        isDaemonRoot: Boolean,
        wantedKeys: Set<String>,
        targetInstaller: String,
        includeSsaid: Boolean,
        cfg: AppEngineConfig,
        partOutcomes: MutableList<PartOutcome>
    ) {
        val context = store.context
        val sysMgr = RevSystemManager(context, store)

        if (targetInstaller.isNotBlank() && RevSecurityGuards.isValidPackageName(targetInstaller)) {
            val res = runCatching { RevDaemonClient.setInstallSource(context, backend, pkg, targetInstaller) }.getOrNull()
            val ok = res?.optBoolean("ok", false) == true
            logRestoreItem(store, if (ok) "INFO" else "WARN", pkg, "Set installer source ($targetInstaller): $ok")
        }

        if ("permissions" in wantedKeys) {
            val t0 = System.currentTimeMillis()
            val permMode = cfg.runtimePermissionsRestoreMode.lowercase()
            val (grants, revokes) = when (permMode) {
                "none" -> emptyList<String>() to emptyList()
                "all" -> {
                    val allRequested = collectRuntimePermissions(context, pkg).map { it.id }
                        .ifEmpty { meta.permissions.map { it.id } }
                    allRequested to emptyList()
                }
                else -> {
                    meta.permissions.filter { it.granted }.map { it.id } to
                        meta.permissions.filter { !it.granted }.map { it.id }
                }
            }
            val pkgOpsSpecs = if (cfg.restoreSpecialDataDefault) meta.appOps.map { "${it.op}:${it.mode}" } else emptyList()
            val uidOpsSpecs = if (cfg.restoreSpecialDataDefault) meta.uidAppOps.map { "${it.op}:${it.mode}" } else emptyList()
            var anyPermError = false

            if (grants.isNotEmpty() || revokes.isNotEmpty() || pkgOpsSpecs.isNotEmpty() || uidOpsSpecs.isNotEmpty()) {
                val batchRes = runCatching {
                    RevDaemonClient.applyPermissionsAndAppOpsBatch(
                        context = context,
                        backend = backend,
                        packageName = pkg,
                        userId = targetUserId,
                        grantPerms = grants,
                        revokePerms = revokes,
                        pkgOps = pkgOpsSpecs,
                        uidOps = uidOpsSpecs
                    )
                }.getOrNull()
                val grantedCount = batchRes?.optInt("granted", 0) ?: 0
                val appOpsApplied = batchRes?.optInt("appOpsApplied", 0) ?: 0
                logRestoreItem(
                    store,
                    "INFO",
                    pkg,
                    "Restored runtime permissions (mode=$permMode, granted=$grantedCount/${grants.size}) and AppOps (special=${cfg.restoreSpecialDataDefault}, applied=$appOpsApplied/${pkgOpsSpecs.size + uidOpsSpecs.size})"
                )
            }

            if (cfg.restoreSpecialDataDefault) {
                if (meta.batteryWhitelisted) {
                    val bwOk = runCatching { sysMgr.restoreBatteryWhitelist(pkg, true, backend) }.getOrDefault(false)
                    logRestoreItem(store, if (bwOk) "INFO" else "WARN", pkg, "Restored battery optimization whitelist: $bwOk")
                }

                if (meta.notificationAllowed != null) {
                    val npOk = runCatching { sysMgr.restoreNotificationPolicy(pkg, meta.notificationAllowed, backend) }.getOrDefault(false)
                    logRestoreItem(store, if (npOk) "INFO" else "WARN", pkg, "Restored notification allowance (${meta.notificationAllowed}): $npOk")
                }

                if (isDaemonRoot && meta.notificationPolicyXml.isNotBlank()) {
                    val chOk = runCatching { RevDaemonClient.writeNotificationPolicyPackage(context, backend, pkg, meta.notificationPolicyXml) }.getOrDefault(false)
                    logRestoreItem(store, if (chOk) "INFO" else "WARN", pkg, "Restored notification channels XML: $chOk")
                    if (!chOk) anyPermError = true
                }

                if (meta.accessibilityComponents.isNotEmpty()) {
                    val accOk = runCatching {
                        sysMgr.restorePackageComponentSetting("enabled_accessibility_services", meta.accessibilityComponents, backend)
                    }.getOrDefault(false)
                    logRestoreItem(store, if (accOk) "INFO" else "WARN", pkg, "Restored accessibility services (${meta.accessibilityComponents.size}): $accOk")
                    if (!accOk) anyPermError = true
                }

                if (meta.notificationAccessComponents.isNotEmpty()) {
                    val nlOk = runCatching {
                        sysMgr.restorePackageComponentSetting("enabled_notification_listeners", meta.notificationAccessComponents, backend)
                    }.getOrDefault(false)
                    logRestoreItem(store, if (nlOk) "INFO" else "WARN", pkg, "Restored notification listeners (${meta.notificationAccessComponents.size}): $nlOk")
                    if (!nlOk) anyPermError = true
                }
            }

            partOutcomes.add(
                PartOutcome(
                    partId = "permissions",
                    label = "Permissions",
                    status = if (anyPermError) PartOutcomeStatus.SKIPPED else PartOutcomeStatus.SUCCESS,
                    durationMs = System.currentTimeMillis() - t0,
                    errorCode = if (anyPermError) "ERR_PERMISSIONS_PARTIAL" else "",
                    errorMessage = if (anyPermError) "Some system component settings could not be restored" else ""
                )
            )
        }

        if ((includeSsaid || "ssaid" in wantedKeys) && meta.ssaid.isNotBlank()) {
            val t0 = System.currentTimeMillis()
            if (!isDaemonRoot) {
                logRestoreItem(store, "WARN", pkg, "Skipped SSAID restore: Root is required")
                partOutcomes.add(
                    PartOutcome("ssaid", "SSAID", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_ROOT_REQUIRED", errorMessage = "SSAID restore requires Root")
                )
            } else {
                val ssaidOk = runCatching {
                    RevDaemonClient.writePackageSsaid(context, backend, pkg, targetUserId, meta.ssaid)
                }.getOrDefault(false)
                logRestoreItem(store, if (ssaidOk) "INFO" else "WARN", pkg, "Restored SSAID: $ssaidOk")
                partOutcomes.add(
                    PartOutcome(
                        partId = "ssaid",
                        label = "SSAID",
                        status = if (ssaidOk) PartOutcomeStatus.SUCCESS else PartOutcomeStatus.FAILED,
                        durationMs = System.currentTimeMillis() - t0,
                        errorCode = if (ssaidOk) "" else "ERR_SSAID",
                        errorMessage = if (ssaidOk) "" else "Failed to write SSAID"
                    )
                )
            }
        }

        if (meta.appEnabledState == 3) {
            val disOk = runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, targetUserId, 3) }.getOrDefault(false)
            logRestoreItem(store, if (disOk) "INFO" else "WARN", pkg, "Restored disabled package state: $disOk")
        }
    }
}
