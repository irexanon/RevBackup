package com.revbackup.core.sba

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.engine.RevPrivilegedAppEngine
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.engine.StageTimer
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.CompressionCodec
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.security.RevSecurityGuards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Live SBA2 backup/restore orchestrator bridging `RevAppBackupEngine` and
 * `RevPrivilegedAppEngine` to:
 * - On-disk layout `<backupRoot>/<pkg>/<yyyyMMdd-HHmmss-XX>/` ([SbaLayoutManager])
 * - Native fd-passing daemon pipeline ([SbaDaemonBridge] -> `sba_tar_fd.c`)
 * - Streaming container writer/reader ([SbaContainerWriter] / [SbaContainerReader])
 * - Real POSIX ustar/PAX/GNU tar inner streams ([SbaTarStream])
 *
 * Legacy tar/zip + manifest.json paths remain untouched and are used automatically
 * for existing legacy backups or when `librevbackup_native.so` is unavailable.
 */
object SbaLiveEngine {
    private const val AID_MEDIA_RW = 1023

    fun resolveZstdLevel(codec: CompressionCodec): Int = when (codec) {
        CompressionCodec.NONE -> SbaContainerFormat.CompressionPreset.NONE.zstdLevel
        CompressionCodec.ZSTD_FAST -> SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel
        CompressionCodec.ZSTD -> SbaContainerFormat.CompressionPreset.FAST.zstdLevel
        CompressionCodec.ZSTD_MAX -> SbaContainerFormat.CompressionPreset.ULTRA.zstdLevel
        else -> SbaContainerFormat.CompressionPreset.FASTEST.zstdLevel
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

    private fun writeApkParts(
        backupDir: File,
        app: AppEntry,
        zstdLevel: Int,
        apkPassphrase: String?,
        nowMs: Long,
        partsOut: MutableMap<String, SbaPartMetadata>
    ): Pair<Boolean, Boolean> {
        val preset = SbaContainerFormat.CompressionPreset.fromLevel(zstdLevel)
        val baseFile = app.sourceDir.takeIf { it.isNotBlank() }?.let { File(it) }
        if (baseFile != null && baseFile.isFile && baseFile.canRead()) {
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
        }

        val splitFiles = app.splitSourceDirs.mapIndexedNotNull { idx, p ->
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
            val (hdr, rawSize) = writeStreamingFilesContainer(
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
                sizeMirrored = rawSize,
                requiredMinAppVersion = app.versionCode,
                isEncrypted = hdr.isEncrypted,
                encryptionMethod = hdr.encryptionMethod,
                passwordHash = if (hdr.isEncrypted) passwordHashHex(apkPassphrase.orEmpty()) else ""
            )
        }

        val libDir = baseFile?.parentFile?.let { File(it, "lib") }
        val hasLibs = libDir != null && SbaTarStream.hasReadableDirectoryEntries(libDir, excludeCache = false)
        if (hasLibs && libDir != null) {
            val libsOut = File(backupDir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_LIBS))
            val metaJson = SbaContainerFormat.buildAppDataMetaJson(
                packageName = app.packageName,
                entries = listOf(SbaContainerFormat.PART_LIBS),
                encrypted = !apkPassphrase.isNullOrEmpty(),
                compressionPreset = preset,
                versionCode = app.versionCode,
                versionName = app.versionName
            )
            val (hdr, rawSize) = writeStreamingDirectoryContainer(
                outFile = libsOut,
                entryName = SbaContainerFormat.PART_LIBS,
                sourceDir = libDir,
                excludeCache = false,
                zstdLevel = zstdLevel,
                passphrase = apkPassphrase,
                archiveMetaJson = metaJson
            )
            partsOut[SbaContainerFormat.PART_LIBS] = SbaPartMetadata(
                backupDate = nowMs,
                backupSize = libsOut.length(),
                sizeMirrored = rawSize,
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
        val timer = StageTimer()
        var backupDir: File? = null
        try {
            coroutineContext.ensureActive()
            val cfg = store.readConfig()
            val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
            val nowMs = System.currentTimeMillis()
            val dir = SbaLayoutManager.allocateBackupDir(store.backupsRoot, app.packageName, nowMs)
            backupDir = dir
            val zstdLevel = resolveZstdLevel(request.compression)
            val effectivePass = request.passphrase.ifBlank { store.resolvePassphrase(app.packageName) }
            val apkPass = if (request.encryptApk && effectivePass.isNotBlank()) effectivePass else null
            val dataPass = if (request.encryptData && effectivePass.isNotBlank()) effectivePass else null
            val parts = linkedMapOf<String, SbaPartMetadata>()
            val wantsApk = BackupItemType.APK in request.items || request.items.isEmpty()

            if (wantsApk) {
                coroutineContext.ensureActive()
                onProgress(15, "packing-sba-apk", app.packageName)
                timer.measure("apk") {
                    writeApkParts(dir, app, zstdLevel, apkPass, nowMs, parts)
                }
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
                    val src = File(extRoot, relSub)
                    if (!SbaTarStream.hasReadableDirectoryEntries(src, excludeCache = excludeCache)) continue
                    onProgress(55, "packing-sba-$partCode", app.packageName)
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
                }
            }

            val metadata = LocalMetadata(
                packageName = app.packageName,
                name = app.label,
                versionCode = app.versionCode,
                versionName = app.versionName,
                installerPackage = app.installerPackage.orEmpty(),
                note = request.note,
                dateBackup = nowMs,
                dateBackupUpdated = nowMs,
                parts = parts
            )
            SbaLayoutManager.writeMetadataAtomic(dir, metadata)
            if (!SbaLayoutManager.isValidBackupDir(dir)) {
                SbaLayoutManager.cleanupIfInvalid(dir)
                error("ERR_EMPTY_BACKUP: No valid SBA part files produced for ${app.packageName}")
            }
            val manifest = SbaLayoutManager.toUnifiedManifest(metadata, dir)
            runCatching { store.indexRepository.upsertUnifiedBackup(manifest) }
            onProgress(100, "done", app.packageName)
            Result.success(
                manifest.toBackupRecord().copy(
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
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = app.packageName,
                activeMode = if (backend == RevDaemonClient.Backend.ROOT) com.revbackup.core.privilege.PrivilegeMode.ROOT else com.revbackup.core.privilege.PrivilegeMode.SHIZUKU,
                selfPackage = context.packageName,
                shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")
            val nowMs = System.currentTimeMillis()
            val dir = SbaLayoutManager.allocateBackupDir(store.backupsRoot, app.packageName, nowMs)
            backupDir = dir
            val cfg = store.readConfig()
            val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
            val zstdLevel = resolveZstdLevel(request.compression)
            val effectivePass = request.passphrase.ifBlank { store.resolvePassphrase(app.packageName) }
            val apkPass = if (request.encryptApk && effectivePass.isNotBlank()) effectivePass else null
            val dataPass = if (request.encryptData && effectivePass.isNotBlank()) effectivePass else ""
            val parts = linkedMapOf<String, SbaPartMetadata>()
            val partOutcomes = mutableListOf<PartOutcome>()

            // 1. APK / Splits / Libs via streaming SBA2 container writer (native crypto/zstd)
            if (BackupItemType.APK in request.items || request.items.isEmpty()) {
                coroutineContext.ensureActive()
                onProgress(15, "packing-sba-apk", app.packageName)
                val t0 = System.currentTimeMillis()
                try {
                    timer.measure("apk") {
                        writeApkParts(dir, app, zstdLevel, apkPass, nowMs, parts)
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
                            errorCode = "ERR_APK_PACK",
                            errorMessage = err.message.orEmpty()
                        )
                    )
                }
            }

            // 2. CE ("data") + DE ("data_de") together in one `dat` archive via native fd-passing
            val datRoots = buildList {
                if (BackupItemType.DATA in request.items) {
                    add(SbaContainerFormat.DAT_ENTRY_CE to "/data/user/${request.userId}/${app.packageName}")
                }
                if (BackupItemType.DATA_DE in request.items) {
                    add(SbaContainerFormat.DAT_ENTRY_DE to "/data/user_de/${request.userId}/${app.packageName}")
                }
            }
            if (datRoots.isNotEmpty()) {
                coroutineContext.ensureActive()
                onProgress(40, "packing-sba-dat", app.packageName)
                val datFile = File(dir, SbaContainerFormat.partFileName(app.packageName, SbaContainerFormat.PART_DAT))
                val t0 = System.currentTimeMillis()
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
                            includeDeviceProtectedData = BackupItemType.DATA_DE in request.items,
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

            // 3. Independent external parts: extdat, exp (obb), med (media)
            val extParts = listOf(
                Triple(BackupItemType.EXTERNAL, SbaContainerFormat.PART_EXTDAT, "/data/media/${request.userId}/Android/data/${app.packageName}"),
                Triple(BackupItemType.OBB, SbaContainerFormat.PART_EXP, "/data/media/${request.userId}/Android/obb/${app.packageName}"),
                Triple(BackupItemType.MEDIA, SbaContainerFormat.PART_MED, "/data/media/${request.userId}/Android/media/${app.packageName}")
            )
            for ((itemType, partCode, remoteDir) in extParts) {
                coroutineContext.ensureActive()
                if (itemType !in request.items) continue
                val outFile = File(dir, SbaContainerFormat.partFileName(app.packageName, partCode))
                onProgress(65, "packing-sba-$partCode", app.packageName)
                val t0 = System.currentTimeMillis()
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

            // 4. Collect LocalMetadata (SSAID, permissions, accessibility, notification listeners)
            val ssaid = if (request.includeSsaid && backend == RevDaemonClient.Backend.ROOT) {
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
            val perms = if (BackupItemType.PERMISSIONS in request.items) {
                collectRuntimePermissions(context, app.packageName)
            } else {
                emptyList()
            }
            val metadata = LocalMetadata(
                packageName = app.packageName,
                name = app.label,
                versionCode = app.versionCode,
                versionName = app.versionName,
                installerPackage = app.installerPackage.orEmpty(),
                ssaid = ssaid,
                permissions = perms,
                note = request.note,
                dateBackup = nowMs,
                dateBackupUpdated = nowMs,
                parts = parts
            )
            SbaLayoutManager.writeMetadataAtomic(dir, metadata)
            if (!SbaLayoutManager.isValidBackupDir(dir)) {
                SbaLayoutManager.cleanupIfInvalid(dir)
                error("ERR_EMPTY_BACKUP: No valid SBA part files produced for ${app.packageName}")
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
                val granted = (flags[i] and android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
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
                java.io.RandomAccessFile(partFile, "r").use { it.readFully(hdr) }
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

    private fun installedVersionCode(context: Context, pkg: String): Long? = runCatching {
        val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrNull()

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

    suspend fun restoreAppLocalSba(
        store: RevVaultStore,
        dir: File,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend? = null,
        installerPackage: String = "",
        allowDowngrade: Boolean = false,
        targetUserId: Int = 0,
        installMutex: Mutex? = null,
        onProgress: (Int, String, String) -> Unit
    ): Result<RevPrivilegedAppEngine.RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val timer = StageTimer()
        try {
            coroutineContext.ensureActive()
            val meta = SbaLayoutManager.readMetadata(dir)
            val pkg = meta.packageName.ifBlank { dir.parentFile?.name.orEmpty() }
            val wantedKeys = (if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems)
                .map { it.apiKey }.toSet()
            val partOutcomes = mutableListOf<PartOutcome>()
            val summaryParts = mutableListOf<String>()

            if ("apk" in wantedKeys) {
                coroutineContext.ensureActive()
                val appFile = SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_APP, pkg)
                if (appFile == null) {
                    partOutcomes.add(
                        PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, errorCode = "ERR_MISSING_PART", errorMessage = "No app part in SBA backup")
                    )
                } else {
                    val t0 = System.currentTimeMillis()
                    val installedVc = installedVersionCode(store.context, pkg)
                    if (installedVc != null && meta.versionCode > 0L && installedVc == meta.versionCode) {
                        val msg = "Skipped APK install: same version already installed (v${meta.versionCode})"
                        summaryParts.add(msg)
                        partOutcomes.add(
                            PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_SAME_VERSION", errorMessage = msg)
                        )
                    } else if (installedVc != null && meta.versionCode > 0L && installedVc > meta.versionCode && !allowDowngrade) {
                        val msg = "Skipped APK install: installed v$installedVc newer than backup v${meta.versionCode}"
                        summaryParts.add(msg)
                        partOutcomes.add(
                            PartOutcome("apk", "APK", PartOutcomeStatus.SKIPPED, durationMs = System.currentTimeMillis() - t0, errorCode = "ERR_APK_DOWNGRADE_SKIPPED", errorMessage = msg)
                        )
                    } else {
                        val isRawApk = SbaLayoutManager.hasApkZipMagic(appFile)
                        val splitsFile = SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_SPLITS, pkg)
                        val effInstaller = installerPackage.ifBlank { meta.installerPackage }
                        val installResult = if (isRawApk && splitsFile == null) {
                            // Fast path matching Swift Backup v5.1.1: stream raw <pkg>.app straight into installer session!
                            if (silentBackend == null) {
                                val block = suspend {
                                    installer.installRawApkFiles(
                                        packageName = pkg,
                                        apkEntries = listOf("base.apk" to appFile),
                                        onProgress = onProgress,
                                        expectedVersionCode = meta.versionCode,
                                        installerPackage = effInstaller
                                    )
                                }
                                if (installMutex != null) installMutex.withLock { block() } else block()
                            } else {
                                val block = suspend {
                                    RevDaemonClient.installApks(
                                        context = store.context,
                                        backend = silentBackend,
                                        packageName = pkg,
                                        apkPaths = listOf(appFile.absolutePath),
                                        installerPackage = effInstaller,
                                        userId = targetUserId,
                                        allowDowngrade = allowDowngrade,
                                        grantRuntimePermissions = false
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
                            val stageDir = File(store.context.cacheDir, ".sba_apk_${System.nanoTime()}").apply { mkdirs() }
                            try {
                                val stagedApkFiles = mutableListOf<Pair<String, File>>()
                                if (isRawApk) {
                                    stagedApkFiles.add("base.apk" to appFile)
                                } else {
                                    val appPass = resolveCandidatePasswordForPart(
                                        store, pkg, passphrase, meta.parts[SbaContainerFormat.PART_APP], appFile
                                    ).ifEmpty { null }
                                    stagedApkFiles.addAll(extractApksFromSbaFile(appFile, SbaContainerFormat.PART_APP, appPass, stageDir))
                                }
                                if (splitsFile != null) {
                                    val spPass = resolveCandidatePasswordForPart(
                                        store, pkg, passphrase, meta.parts[SbaContainerFormat.PART_SPLITS], splitsFile
                                    ).ifEmpty { null }
                                    stagedApkFiles.addAll(extractApksFromSbaFile(splitsFile, SbaContainerFormat.PART_SPLITS, spPass, stageDir))
                                }
                                if (silentBackend == null) {
                                    val block = suspend {
                                        installer.installRawApkFiles(
                                            packageName = pkg,
                                            apkEntries = stagedApkFiles,
                                            onProgress = onProgress,
                                            expectedVersionCode = meta.versionCode,
                                            installerPackage = effInstaller
                                        )
                                    }
                                    if (installMutex != null) installMutex.withLock { block() } else block()
                                } else {
                                    val paths = stagedApkFiles.map { it.second.absolutePath }
                                    val block = suspend {
                                        RevDaemonClient.installApks(
                                            context = store.context,
                                            backend = silentBackend,
                                            packageName = pkg,
                                            apkPaths = paths,
                                            installerPackage = effInstaller,
                                            userId = targetUserId,
                                            allowDowngrade = allowDowngrade,
                                            grantRuntimePermissions = false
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
                        installResult.onSuccess { msg ->
                            summaryParts.add(msg)
                            partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.SUCCESS, appFile.length(), System.currentTimeMillis() - t0))
                        }.onFailure { err ->
                            if (err is CancellationException) throw err
                            partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_INSTALL", err.message.orEmpty()))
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
                        val t0 = System.currentTimeMillis()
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
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = pkg,
                activeMode = if (backend == RevDaemonClient.Backend.ROOT) com.revbackup.core.privilege.PrivilegeMode.ROOT else com.revbackup.core.privilege.PrivilegeMode.SHIZUKU,
                selfPackage = context.packageName,
                shizukuBackendActive = backend == RevDaemonClient.Backend.SHIZUKU
            )
            if (skipReason != null) error("ERR_SKIPPED_PACKAGE: $skipReason")

            val targetUserId = if (targetUserIdOverride >= 0) targetUserIdOverride else 0
            val cfg = store.readConfig()
            val targetInstaller = if (spoofInstaller || cfg.forcePlayStoreInstaller) "com.android.vending" else meta.installerPackage
            val wantedKeys = (if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems)
                .map { it.apiKey }.toSet()
            val partOutcomes = mutableListOf<PartOutcome>()
            val summaryParts = mutableListOf<String>()
            val wasInstalledBefore = try {
                RevDaemonClient.queryPackageState(context, backend, pkg, targetUserId).optBoolean("installed", false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }

            // 1. APK / Splits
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
                    targetUserId = targetUserId,
                    installMutex = installMutex,
                    onProgress = onProgress
                )
                apkRes.onSuccess { outcome ->
                    partOutcomes.addAll(outcome.partResults)
                    summaryParts.add(outcome.summary)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    partOutcomes.add(PartOutcome("apk", "APK", PartOutcomeStatus.FAILED, 0L, 0L, "ERR_INSTALL", err.message.orEmpty()))
                }
            }

            // 2. Resolve fresh target UID + valid Android cache GID before native merge-extract
            val pkgState = RevDaemonClient.queryPackageState(context, backend, pkg, targetUserId)
            val targetUid = pkgState.optInt("uid", -1)
            val cacheGid = RevPosixFs.computeCacheGidForUid(targetUid)

            // 3. Restore CE ("data") + DE ("data_de") via native fd-passing
            // restoreSelinux = false lets newly created files inherit the live newly-installed package
            // directory's exact MCS SELinux label in-kernel instead of applying stale MCS labels.
            val datFile = SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_DAT, pkg)
            val datTargets = buildList {
                if ("data" in wantedKeys) add(SbaContainerFormat.DAT_ENTRY_CE to "/data/user/$targetUserId/$pkg")
                if ("data_de" in wantedKeys) add(SbaContainerFormat.DAT_ENTRY_DE to "/data/user_de/$targetUserId/$pkg")
            }
            if (datTargets.isNotEmpty() && datFile != null && targetUid > 0) {
                coroutineContext.ensureActive()
                val t0 = System.currentTimeMillis()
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
                    partOutcomes.add(PartOutcome("data", "Data", PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_SBA_DAT", err.message.orEmpty()))
                }
            }

            // 4. Restore extdat / exp / med independently onto /data/media (AID_MEDIA_RW = 1023, kernel-inherited media_rw label)
            val extSpecs = listOf(
                Triple("external", SbaContainerFormat.PART_EXTDAT, "/data/media/$targetUserId/Android/data/$pkg"),
                Triple("obb", SbaContainerFormat.PART_EXP, "/data/media/$targetUserId/Android/obb/$pkg"),
                Triple("media", SbaContainerFormat.PART_MED, "/data/media/$targetUserId/Android/media/$pkg")
            )
            val disableForExt = !wasInstalledBefore && ("external" in wantedKeys) && SbaLayoutManager.findPartFile(dir, SbaContainerFormat.PART_EXTDAT, pkg) != null
            if (disableForExt) {
                runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, targetUserId, 3) }
            }
            try {
                for ((key, partCode, remoteDir) in extSpecs) {
                    coroutineContext.ensureActive()
                    if (key !in wantedKeys) continue
                    val partFile = SbaLayoutManager.findPartFile(dir, partCode, pkg) ?: continue
                    val t0 = System.currentTimeMillis()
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
                        partOutcomes.add(PartOutcome(key, partCode.uppercase(), PartOutcomeStatus.FAILED, 0L, System.currentTimeMillis() - t0, "ERR_SBA_${partCode.uppercase()}", err.message.orEmpty()))
                    }
                }
            } finally {
                if (disableForExt) {
                    withContext(NonCancellable) {
                        runCatching { RevDaemonClient.setPackageEnabledState(context, backend, pkg, targetUserId, 0) }
                    }
                }
            }

            // 5. Restore permissions & SSAID non-cancellably
            withContext(NonCancellable) {
                if ("permissions" in wantedKeys && meta.permissions.isNotEmpty()) {
                    val grants = meta.permissions.filter { it.granted }.map { it.id }
                    val revokes = meta.permissions.filter { !it.granted }.map { it.id }
                    runCatching {
                        RevDaemonClient.applyPermissionsAndAppOpsBatch(
                            context = context,
                            backend = backend,
                            packageName = pkg,
                            userId = targetUserId,
                            grantPerms = grants,
                            revokePerms = revokes,
                            pkgOps = emptyList(),
                            uidOps = emptyList()
                        )
                    }
                }
                if (includeSsaid && meta.ssaid.isNotBlank() && backend == RevDaemonClient.Backend.ROOT) {
                    runCatching {
                        RevDaemonClient.writePackageSsaid(context, backend, pkg, targetUserId, meta.ssaid)
                    }
                }
            }

            val anyFailed = partOutcomes.any { it.status == PartOutcomeStatus.FAILED }
            val anySucceeded = partOutcomes.any { it.status == PartOutcomeStatus.SUCCESS }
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
}
