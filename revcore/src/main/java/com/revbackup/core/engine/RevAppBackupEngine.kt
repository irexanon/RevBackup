package com.revbackup.core.engine

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Environment
import android.os.StatFs
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.*
import com.revbackup.core.privilege.PrivilegeProvider
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.StandardPrivilegeProvider
import com.revbackup.core.sba.RevNativeBridge
import com.revbackup.core.sba.SbaLayoutManager
import com.revbackup.core.sba.SbaLiveEngine
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.AEADBadTagException

/**
 * Standard/local APK + split + external-data backup/restore and retention pruning,
 * unified through [UnifiedBackupStore].
 */
class RevAppBackupEngine(
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine
) {
    private val context: Context get() = store.context
    private val backupsRoot: File get() = store.backupsRoot
    private val unified: UnifiedBackupStore get() = store.unifiedStore
    private fun getStorageStats(dir: File = backupsRoot): Pair<Long, Long> = store.getStorageStats(dir)
    private fun formatBytes(bytes: Long): String = RevFormatters.formatBytes(bytes)
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private suspend fun appendAudit(
        op: String,
        target: String,
        status: String,
        detail: String,
        code: String = "",
        timingSpans: Map<String, Long> = emptyMap(),
        stageTimings: List<StageTiming> = emptyList()
    ) = store.appendAudit(op, target, status, detail, code, timingSpans, stageTimings)

    private fun checkTargetFreeSpace(
        targetDir: File,
        requiredBytes: Long,
        cfg: AppEngineConfig,
        minReserveBytes: Long = 50L * 1024L * 1024L
    ): Result<Long> {
        if (cfg.skipSpaceChecks || !cfg.spacePreflight) return Result.success(Long.MAX_VALUE)
        var probe: File? = targetDir
        while (probe != null && !probe.exists()) {
            probe = probe.parentFile
        }
        val validProbe = probe ?: return Result.success(Long.MAX_VALUE)
        val freeBytes = runCatching { StatFs(validProbe.absolutePath).availableBytes }.getOrDefault(0L)
        if (freeBytes <= 0L) return Result.success(freeBytes)
        if (freeBytes <= minReserveBytes) {
            return Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Very low storage space (${formatBytes(freeBytes)} available)"
                )
            )
        }
        val reqClean = requiredBytes.coerceAtLeast(0L)
        val overhead = maxOf(16L * 1024L * 1024L, reqClean / 100L)
        val needed = reqClean + overhead
        val avail = freeBytes - minReserveBytes
        return if (avail < needed) {
            Result.failure(
                IllegalStateException(
                    "ERR_LOW_SPACE: Need ${formatBytes(needed + minReserveBytes)} free space, only ${formatBytes(freeBytes)} available"
                )
            )
        } else {
            Result.success(freeBytes)
        }
    }

    suspend fun backupAppApk(
        app: AppEntry,
        request: BackupRequest,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = backupAppApk(
        app = app,
        request = request,
        sealMetadata = true,
        skipExternalParts = false,
        privilegeProvider = StandardPrivilegeProvider(),
        finalizeCommit = true,
        onProgress = onProgress
    )

    suspend fun backupAppApk(
        app: AppEntry,
        request: BackupRequest,
        sealMetadata: Boolean,
        skipExternalParts: Boolean = false,
        privilegeProvider: PrivilegeProvider = StandardPrivilegeProvider(),
        finalizeCommit: Boolean = true,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        var allocatedDir: File? = null
        var commitFinished = false
        val timer = StageTimer()
        try {
            val res = runCatching {
                val skipReason = RevSecurityGuards.skipReasonForPackage(
                    packageName = app.packageName,
                    activeMode = privilegeProvider.mode,
                    selfPackage = context.packageName
                )
                if (skipReason != null) {
                    error("ERR_SKIPPED_PACKAGE: $skipReason")
                }
                if (finalizeCommit && !skipExternalParts && !request.dryRun && request.mode == BackupMode.FULL) {
                    if (RevNativeBridge.isAvailable) {
                        return@withContext SbaLiveEngine.backupAppLocalSba(store, app, request, onProgress)
                    } else {
                        SbaLayoutManager.logNativeFallbackOnce { android.util.Log.w("RevBackup", it) }
                    }
                }
                val unavailableParts = mutableListOf<UnifiedBackupPart>()
                if (!skipExternalParts) {
                    val requestedWithExtras = buildSet {
                        addAll(request.items)
                        if (request.includeSsaid) add(BackupItemType.SSAID)
                    }
                    val plan = BackupPlanner.planAppBackup(app, requestedWithExtras, privilegeProvider)
                    if (request.items.isNotEmpty() && BackupItemType.APK !in request.items && plan.includedItems.isEmpty()) {
                        val reason = plan.parts.firstOrNull()?.reason?.ifBlank { plan.blockReason } ?: plan.blockReason
                        error("ERR_UNAVAILABLE: $reason")
                    }
                    for (planned in plan.parts) {
                        if (planned.status == PlanPartStatus.UNAVAILABLE_MODE) {
                            unavailableParts.add(
                                UnifiedBackupPart(
                                    partId = planned.itemType.apiKey,
                                    status = PartStatus.SKIPPED,
                                    errorCode = "ERR_UNAVAILABLE",
                                    errorMessage = planned.reason
                                )
                            )
                        }
                    }
                    if (request.includeNetpolicy) {
                        unavailableParts.add(
                            UnifiedBackupPart(
                                partId = "netpolicy",
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_UNAVAILABLE",
                                errorMessage = "Capturing or restoring network policy requires Root."
                            )
                        )
                    }
                }
                val unavailableIds = unavailableParts.map { it.partId }.toSet()

                val wantsApk = BackupItemType.APK in request.items || request.items.isEmpty()
                val sourceFiles = if (wantsApk) {
                    buildList {
                        if (app.sourceDir.isNotBlank()) {
                            val f = File(app.sourceDir)
                            if (f.exists() && f.canRead()) add("base.apk" to f)
                        }
                        app.splitSourceDirs.forEachIndexed { idx, path ->
                            val f = File(path)
                            if (f.exists() && f.canRead()) add("split_${idx}_${f.name}" to f)
                        }
                    }
                } else {
                    emptyList()
                }
                if (wantsApk && sourceFiles.isEmpty()) {
                    error("ERR_NO_APK: Cannot read APK files for ${app.packageName}")
                }

                val extRoot = Environment.getExternalStorageDirectory()
                val readableExtras = linkedMapOf<BackupItemType, File>()
                if (!skipExternalParts && extRoot != null) {
                    for ((itemType, relSub) in listOf(
                        BackupItemType.MEDIA to "Android/media/${app.packageName}",
                        BackupItemType.OBB to "Android/obb/${app.packageName}",
                        BackupItemType.EXTERNAL to "Android/data/${app.packageName}"
                    )) {
                        if (itemType !in request.items || itemType.apiKey in unavailableIds) continue
                        val dir = File(extRoot, relSub)
                        if (!dir.exists()) {
                            // On Android 11+, scoped storage may hide or block Android/data and Android/obb
                            if ((itemType == BackupItemType.EXTERNAL || itemType == BackupItemType.OBB) &&
                                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                            ) {
                                unavailableParts.add(
                                    UnifiedBackupPart(
                                        partId = itemType.apiKey,
                                        status = PartStatus.SKIPPED,
                                        errorCode = "ERR_UNAVAILABLE",
                                        errorMessage = "Android 11+ restricts ${relSub.substringBeforeLast('/')}; enable Shizuku or Root.",
                                        sourcePath = dir.absolutePath
                                    )
                                )
                            }
                        } else if (!dir.canRead() || dir.listFiles() == null) {
                            unavailableParts.add(
                                UnifiedBackupPart(
                                    partId = itemType.apiKey,
                                    status = PartStatus.SKIPPED,
                                    errorCode = "ERR_UNAVAILABLE",
                                    errorMessage = "Cannot read $relSub without Shizuku or Root access.",
                                    sourcePath = dir.absolutePath
                                )
                            )
                        } else {
                            readableExtras[itemType] = dir
                        }
                    }
                }

                val apkBytes = if (wantsApk) sourceFiles.sumOf { it.second.length() } else 0L
                val cfg = store.readConfig()
                val partLimits = request.perPartSizeLimits ?: cfg.perPartSizeLimits
                val maxSizeMb = if (request.maxSizeMb > 0) request.maxSizeMb else (cfg.appMaxSizeMb[app.packageName] ?: 0)
                if (wantsApk && maxSizeMb > 0 && apkBytes > maxSizeMb.toLong() * 1024L * 1024L) {
                    error("ERR_SIZE_LIMIT: ${app.packageName} APK exceeds max size limit (${formatBytes(apkBytes)} > $maxSizeMb MiB)")
                }
                val extraPartSizes = linkedMapOf<BackupItemType, Long>()
                val iterator = readableExtras.entries.iterator()
                while (iterator.hasNext()) {
                    val (etype, edir) = iterator.next()
                    val sz = calculateDirectorySize(edir)
                    val limitMb = partLimits.limitMbForPart(etype.apiKey)
                    if (limitMb > 0 && sz > limitMb.toLong() * 1024L * 1024L) {
                        unavailableParts.add(
                            UnifiedBackupPart(
                                partId = etype.apiKey,
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_SIZE_LIMIT",
                                errorMessage = "${etype.label} (${formatBytes(sz)}) exceeds $limitMb MiB limit",
                                sourcePath = edir.absolutePath
                            )
                        )
                        iterator.remove()
                        continue
                    }
                    extraPartSizes[etype] = sz
                }
                val totalBytes = apkBytes + extraPartSizes.values.sum()
                if (!request.dryRun) {
                    if (apkBytes > 0L) {
                        checkTargetFreeSpace(backupsRoot, apkBytes, cfg).getOrThrow()
                    }
                    for ((_, pBytes) in extraPartSizes) {
                        if (pBytes > 0L) {
                            checkTargetFreeSpace(backupsRoot, pBytes, cfg).getOrThrow()
                        }
                    }
                }

                val backedItems = buildList {
                    if (wantsApk) add("apk")
                    readableExtras.keys.forEach { add(it.apiKey) }
                }

            if (request.dryRun) {
                onProgress(100, "dry-run", "apk")
                appendAudit("backup-dry-run", app.packageName, "ok", "Estimated ${formatBytes(totalBytes)} (${sourceFiles.size} APK files, ${backedItems.size} parts)")
                return@runCatching BackupRecord(
                    ref = "dry-run://${app.packageName}",
                    packageName = app.packageName,
                    label = app.label,
                    versionName = app.versionName,
                    versionCode = app.versionCode,
                    createdAt = store.nowIso(),
                    mode = "dry-run",
                    compression = request.compression.apiKey,
                    sizeBytes = totalBytes,
                    note = "Dry run estimate: ${sourceFiles.size} APK file(s)",
                    items = backedItems
                )
            }

            val backupDir = unified.allocateBackupDir(
                kind = BackupKind.APP,
                scopeId = app.packageName,
                suffixHint = app.versionCode.toString()
            )
            allocatedDir = backupDir

            // Save app icon locally so uninstalled backups retain their icon cleanly (reuse cached icon.png for same versionCode)
            timer.measure("icon") {
                runCatching {
                    val targetIcon = File(backupDir, "icon.png")
                    val vcSuffix = "_${app.versionCode}"
                    val reusableIcon = unified.scopeRoot(BackupKind.APP, app.packageName)
                        .listFiles()
                        ?.firstOrNull { sibling ->
                            sibling.isDirectory &&
                                sibling != backupDir &&
                                sibling.name.endsWith(vcSuffix) &&
                                File(sibling, "icon.png").let { it.isFile && it.length() > 64L }
                        }
                        ?.let { File(it, "icon.png") }
                    if (reusableIcon != null) {
                        reusableIcon.copyTo(targetIcon, overwrite = true)
                    } else {
                        val drawable = store.env.packageManager.getApplicationIcon(app.packageName)
                        val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                            drawable.bitmap
                        } else {
                            Bitmap.createBitmap(
                                drawable.intrinsicWidth.coerceIn(48, 128),
                                drawable.intrinsicHeight.coerceIn(48, 128),
                                Bitmap.Config.ARGB_8888
                            ).also { b ->
                                val c = Canvas(b)
                                drawable.setBounds(0, 0, c.width, c.height)
                                drawable.draw(c)
                            }
                        }
                        FileOutputStream(targetIcon).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                    }
                }
            }

            var requestedPermCount = 0
            val (grantedPerms, deniedPerms) = timer.measure("perms_query") {
                runCatching {
                    val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        store.env.packageManager.getPackageInfo(
                            app.packageName,
                            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
                        )
                    } else {
                        @Suppress("DEPRECATION")
                        store.env.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                    }
                    val names = pi.requestedPermissions.orEmpty()
                    requestedPermCount = names.size
                    val flags = pi.requestedPermissionsFlags ?: IntArray(0)
                    val granted = mutableListOf<String>()
                    val denied = mutableListOf<String>()
                    for (idx in names.indices) {
                        val permName = names[idx]
                        val isGranted = idx < flags.size && (flags[idx] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                        if (isGranted) {
                            granted.add(permName)
                        } else {
                            val pInfo = runCatching { store.env.packageManager.getPermissionInfo(permName, 0) }.getOrNull()
                            val isRuntime = pInfo != null &&
                                ((pInfo.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS)
                            if (isRuntime) denied.add(permName)
                        }
                    }
                    granted to denied
                }.getOrDefault(emptyList<String>() to emptyList<String>())
            }

            val sharedLibs = app.sharedLibs.ifEmpty {
                runCatching {
                    val ai = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        store.env.packageManager.getApplicationInfo(app.packageName, PackageManager.ApplicationInfoFlags.of(PackageManager.GET_SHARED_LIBRARY_FILES.toLong()))
                    } else {
                        @Suppress("DEPRECATION")
                        store.env.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_SHARED_LIBRARY_FILES)
                    }
                    ai.sharedLibraryFiles?.toList().orEmpty()
                }.getOrDefault(emptyList())
            }

            val effectivePass = request.passphrase.ifBlank {
                store.resolvePassphraseForBackup(app.packageName, encryptionRequested = request.encryptApk || request.encryptData)
            }
            val shouldEncrypt = (request.encryptApk || request.encryptData) && effectivePass.isNotBlank()

            val partsList = mutableListOf<UnifiedBackupPart>()
            var totalArchiveSize = 0L
            var apkSha = ""
            var finalApkArchive: File? = null

            if (wantsApk) {
                val targetApkArchive = File(backupDir, if (shouldEncrypt) "apk.zip.rvb2" else "apk.zip")
                finalApkArchive = targetApkArchive
                // Write temp file in the SAME directory as targetApkArchive so atomicReplaceFile() is zero-copy.
                val apkTmp = File(backupDir, ".${targetApkArchive.name}.root-${System.nanoTime()}")
                val apkStartMs = System.currentTimeMillis()
                val apkDigest = MessageDigest.getInstance("SHA-256")
                var apkOk = false
                onProgress(15, if (shouldEncrypt) "archiving+encrypting" else "archiving", "apk")
                try {
                    FileOutputStream(apkTmp).use { rawFos ->
                        val digestOut = DigestOutputStream(BufferedOutputStream(rawFos, 512 * 1024), apkDigest)
                        val baseOut = if (shouldEncrypt) {
                            RevVaultCrypto.openEncryptingStream(
                                rawOut = digestOut,
                                passphrase = effectivePass,
                                role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                                useSessionSubkey = true
                            )
                        } else {
                            digestOut
                        }
                        ZipOutputStream(baseOut).use { zos ->
                            // APKs are already ZIP-compressed; level 0 avoids 10-30x wasted single-thread DEFLATE CPU.
                            zos.setLevel(Deflater.NO_COMPRESSION)
                            val copyBuf = ByteArray(512 * 1024)
                            sourceFiles.forEachIndexed { index, (entryName, srcFile) ->
                                val ze = ZipEntry(entryName).apply {
                                    val mt = srcFile.lastModified()
                                    if (mt > 0L) time = mt
                                }
                                zos.putNextEntry(ze)
                                FileInputStream(srcFile).use { fis ->
                                    while (true) {
                                        val n = fis.read(copyBuf)
                                        if (n <= 0) break
                                        zos.write(copyBuf, 0, n)
                                    }
                                }
                                zos.closeEntry()
                                val pct = 15 + (((index + 1) * 40) / sourceFiles.size)
                                onProgress(pct, "archiving", entryName)
                            }
                        }
                        digestOut.flush()
                    }
                    RevPosixFs.atomicReplaceFile(apkTmp, targetApkArchive, fsyncFile = false)
                    apkOk = true
                } finally {
                    if (!apkOk) apkTmp.delete()
                }
                apkSha = apkDigest.digest().joinToString("") { "%02x".format(it) }
                val apkPackMs = System.currentTimeMillis() - apkStartMs
                timer.record("apk_pack", apkPackMs, apkBytes)
                partsList.add(
                    UnifiedBackupPart(
                        partId = "apk",
                        archiveFile = targetApkArchive.name,
                        sha256 = apkSha,
                        sizeBytes = targetApkArchive.length(),
                        status = PartStatus.SUCCESS,
                        durationMs = apkPackMs
                    )
                )
                totalArchiveSize += targetApkArchive.length()
            }

            RevRecoveryKit.writeRecoveryKit(
                targetDir = backupDir,
                packageName = app.packageName,
                compression = request.compression.apiKey,
                encrypted = shouldEncrypt
            )

            // Archive readable shared media/obb/external folders independently per part
            val excludeCache = !(request.backupCacheOverride ?: cfg.includeCache)
            readableExtras.entries.forEachIndexed { idx, (itemType, srcDir) ->
                val partStart = System.currentTimeMillis()
                val estPartBytes = extraPartSizes[itemType] ?: calculateDirectorySize(srcDir)
                val spaceCheck = checkTargetFreeSpace(backupsRoot, estPartBytes, cfg)
                if (spaceCheck.isFailure) {
                    partsList.add(
                        UnifiedBackupPart(
                            partId = itemType.apiKey,
                            status = PartStatus.FAILED,
                            errorCode = "ERR_LOW_SPACE",
                            errorMessage = spaceCheck.exceptionOrNull()?.message ?: "ERR_LOW_SPACE",
                            durationMs = System.currentTimeMillis() - partStart,
                            sourcePath = srcDir.absolutePath
                        )
                    )
                    return@forEachIndexed
                }
                val finalPart = File(backupDir, if (shouldEncrypt) "${itemType.apiKey}.zip.rvb2" else "${itemType.apiKey}.zip")
                val partTmp = File(backupDir, ".${finalPart.name}.root-${System.nanoTime()}")
                val basePct = 60 + (idx * 8)
                onProgress(basePct, "archiving", itemType.apiKey)
                var partEntries = 0
                var partOk = false
                val partDigest = MessageDigest.getInstance("SHA-256")
                runCatching {
                    try {
                        FileOutputStream(partTmp).use { rawFos ->
                            val digestOut = DigestOutputStream(BufferedOutputStream(rawFos, 256 * 1024), partDigest)
                            val baseOut = if (shouldEncrypt) {
                                RevVaultCrypto.openEncryptingStream(
                                    rawOut = digestOut,
                                    passphrase = effectivePass,
                                    role = RevVaultCrypto.ROLE_APP_ARCHIVE,
                                    useSessionSubkey = true
                                )
                            } else {
                                digestOut
                            }
                            ZipOutputStream(baseOut).use { zos ->
                                zos.setLevel(
                                    if (request.compression == CompressionCodec.NONE) Deflater.NO_COMPRESSION
                                    else Deflater.BEST_SPEED
                                )
                                val partCopyBuf = ByteArray(256 * 1024)
                                srcDir.walkTopDown().filter { it.isFile && it.canRead() }.forEach { file ->
                                    val rel = file.relativeTo(srcDir).path.replace('\\', '/')
                                    if (excludeCache && (rel == "cache" || rel.startsWith("cache/") || rel == "code_cache" || rel.startsWith("code_cache/"))) {
                                        return@forEach
                                    }
                                    if (request.excludeGlobs.any { RevSecurityGuards.matchesGlob(rel, it) }) return@forEach
                                    if (request.includeGlobs.isNotEmpty() &&
                                        request.includeGlobs.none { RevSecurityGuards.matchesGlob(rel, it) }
                                    ) return@forEach
                                    val ze = ZipEntry(rel).apply {
                                        val mt = file.lastModified()
                                        if (mt > 0L) time = mt
                                    }
                                    zos.putNextEntry(ze)
                                    FileInputStream(file).use { fis ->
                                        while (true) {
                                            val n = fis.read(partCopyBuf)
                                            if (n <= 0) break
                                            zos.write(partCopyBuf, 0, n)
                                        }
                                    }
                                    zos.closeEntry()
                                    partEntries++
                                }
                            }
                            digestOut.flush()
                        }
                        if (partEntries > 0) {
                            RevPosixFs.atomicReplaceFile(partTmp, finalPart, fsyncFile = false)
                            partOk = true
                        }
                    } finally {
                        if (!partOk) partTmp.delete()
                    }
                    if (partOk && finalPart.exists()) {
                        val partPackMs = System.currentTimeMillis() - partStart
                        val partSha = partDigest.digest().joinToString("") { "%02x".format(it) }
                        timer.record("part_${itemType.apiKey}_pack", partPackMs, finalPart.length())
                        totalArchiveSize += finalPart.length()
                        partsList.add(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                archiveFile = finalPart.name,
                                sha256 = partSha,
                                sizeBytes = finalPart.length(),
                                status = PartStatus.SUCCESS,
                                durationMs = System.currentTimeMillis() - partStart,
                                sourcePath = srcDir.absolutePath
                            )
                        )
                    } else {
                        partsList.add(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                status = PartStatus.SKIPPED,
                                errorCode = "ERR_EMPTY_PART",
                                errorMessage = "No matching files in ${srcDir.name}",
                                durationMs = System.currentTimeMillis() - partStart,
                                sourcePath = srcDir.absolutePath
                            )
                        )
                    }
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    partsList.add(
                        UnifiedBackupPart(
                            partId = itemType.apiKey,
                            status = PartStatus.FAILED,
                            errorCode = "ERR_PART_FAILED",
                            errorMessage = err.message ?: "Failed to archive ${itemType.apiKey}",
                            durationMs = System.currentTimeMillis() - partStart,
                            sourcePath = srcDir.absolutePath
                        )
                    )
                }
            }

            for (unavail in unavailableParts) {
                if (partsList.none { it.partId == unavail.partId }) {
                    partsList.add(unavail)
                }
            }

            // Phase 2 (Swift parity): no post-write read-back SHA-256 verification;
            // checksums were computed inline during write via DigestOutputStream.

            val nowMs = System.currentTimeMillis()
            val createdIso = UnifiedManifestCodec.formatMsToIso(nowMs)
            val extraRaw = JSONObject().apply {
                put("engine", "revbackup-native")
                put("apk_last_modified", File(app.sourceDir).takeIf { it.exists() }?.lastModified() ?: 0L)
                put("apk_size_bytes", app.apkSizeBytes)
                put("encryption_scheme", if (shouldEncrypt) "rvb2-v3-argon2id-aes256gcm" else "none")
                put("items", JSONArray(partsList.filter { it.status == PartStatus.SUCCESS }.map { it.partId }))
            }

            val commitStartNs = System.nanoTime()
            val committed = unified.commitBackup(
                dir = backupDir,
                manifest = UnifiedManifest(
                    backupId = backupDir.name,
                    ref = backupDir.absolutePath,
                    kind = BackupKind.APP,
                    scopeId = app.packageName,
                    title = app.label,
                    createdAt = createdIso,
                    createdAtMs = nowMs,
                    mode = request.mode.apiKey,
                    compression = request.compression.apiKey,
                    encrypted = shouldEncrypt,
                    verified = finalizeCommit,
                    sizeBytes = totalArchiveSize,
                    dest = request.destId,
                    userId = request.userId,
                    parts = partsList,
                    note = request.note,
                    timingSpans = timer.toDurationMap(),
                    appMeta = UnifiedAppMeta(
                        packageName = app.packageName,
                        versionName = app.versionName,
                        versionCode = app.versionCode,
                        installerPackage = app.installerPackage.orEmpty(),
                        isSplitApk = app.isSplitApk,
                        splitCount = app.splitCount,
                        sharedLibs = sharedLibs,
                        deviceSdk = Build.VERSION.SDK_INT,
                        deviceAbi = RootShell.primaryAbi(),
                        deviceRoot = "Standard Mode",
                        grantedPermissions = grantedPerms,
                        deniedPermissions = deniedPerms,
                        requestedPermissionsCount = requestedPermCount
                    )
                ),
                passphrase = if (sealMetadata && shouldEncrypt) effectivePass else "",
                extraRawFields = extraRaw,
                finalizeCommit = finalizeCommit
            )
            timer.record("manifest_commit", (System.nanoTime() - commitStartNs) / 1_000_000L)
            commitFinished = true

            if (finalizeCommit) {
                // Update scan marker for fast change detection
                runCatching {
                    File(unified.scopeRoot(BackupKind.APP, app.packageName), ".scan_marker").writeText(nowMs.toString())
                }

                val finalBackedTypes = committed.succeededPartIds
                onProgress(100, "verified", finalBackedTypes.joinToString("+"))
                appendAudit(
                    op = "backup",
                    target = app.packageName,
                    status = if (committed.runStatus == RunStatus.COMPLETED_WITH_ISSUES) "partial" else "ok",
                    detail = "Saved ${finalBackedTypes.joinToString("+")} (${formatBytes(committed.sizeBytes)}${if (shouldEncrypt) ", encrypted" else ""})",
                    code = "ERR_NONE",
                    timingSpans = timer.toDurationMap(),
                    stageTimings = timer.snapshot()
                )
            }

            committed.toBackupRecord().copy(timingSpans = timer.toDurationMap())
            }
            res.onFailure { if (it is CancellationException) throw it }
            res
        } finally {
            if (!commitFinished) {
                allocatedDir?.let { dir -> runCatching { dir.deleteRecursively() } }
            }
        }
    }

    suspend fun restoreAppLocal(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend? = null,
        installerPackage: String = "",
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        allowInteractiveFallback: Boolean = true,
        targetUserIdOverride: Int = -1,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> {
        val outRes = restoreAppLocalWithOutcomes(
            ref = ref,
            passphrase = passphrase,
            selectedItems = selectedItems,
            installer = installer,
            silentBackend = silentBackend,
            installerPackage = installerPackage,
            allowDowngrade = allowDowngrade,
            inPlaceDowngrade = inPlaceDowngrade,
            allowInteractiveFallback = allowInteractiveFallback,
            targetUserIdOverride = targetUserIdOverride,
            onProgress = onProgress
        )
        return outRes.fold(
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
    }

    private class NonClosingStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun available(): Int = delegate.available()
        override fun close() {
            // Keep underlying DigestInputStream open so trailing bytes can be drained before SHA-256 check
        }
    }

    internal fun resolveShizukuReadableStagingParent(backupsRootDir: File = backupsRoot): File {
        return context.externalCacheDir?.takeIf {
            it.exists() || runCatching { it.mkdirs() }.getOrDefault(false)
        }?.takeIf {
            RevSecurityGuards.isAllowedReadPath(it.absolutePath)
        } ?: backupsRootDir.takeIf {
            (it.exists() || runCatching { it.mkdirs() }.getOrDefault(false)) &&
                RevSecurityGuards.isAllowedReadPath(it.absolutePath)
        } ?: context.cacheDir
    }

    suspend fun restoreAppLocalWithOutcomes(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend? = null,
        installerPackage: String = "",
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        allowInteractiveFallback: Boolean = true,
        privilegeProvider: PrivilegeProvider = StandardPrivilegeProvider(),
        skipUnavailablePlanning: Boolean = false,
        targetUserIdOverride: Int = -1,
        preUnsealedManifestJson: JSONObject? = null,
        preMatchedPassphrase: String? = null,
        hasDependentParts: Boolean = false,
        installMutex: Mutex? = null,
        onProgress: (Int, String, String) -> Unit
    ): Result<RevPrivilegedAppEngine.RestoreExecutionOutcome> = withContext(Dispatchers.IO) {
        val timer = StageTimer()
        val res = runCatching {
            val dir = File(ref)
            if (preUnsealedManifestJson == null && SbaLayoutManager.isSbaBackupDir(dir) && !SbaLayoutManager.isLegacyBackupDir(dir)) {
                if (!RevNativeBridge.isAvailable) {
                    SbaLayoutManager.logNativeFallbackOnce { android.util.Log.w("RevBackup", it) }
                }
                return@withContext SbaLiveEngine.restoreAppLocalSba(
                    store = store,
                    dir = dir,
                    passphrase = passphrase,
                    selectedItems = selectedItems,
                    installer = installer,
                    silentBackend = silentBackend,
                    installerPackage = installerPackage,
                    allowDowngrade = allowDowngrade,
                    inPlaceDowngrade = inPlaceDowngrade,
                    hasDependentParts = hasDependentParts,
                    targetUserId = if (targetUserIdOverride >= 0) targetUserIdOverride else 0,
                    installMutex = installMutex,
                    onProgress = onProgress
                )
            }
            val unsealStartNs = System.nanoTime()
            val rawManifest = if (preUnsealedManifestJson != null) {
                preUnsealedManifestJson
            } else {
                val rawMfFile = File(dir, "manifest.json")
                if (!rawMfFile.exists()) error("ERR_BAD_REF: manifest.json missing")
                JSONObject(rawMfFile.readText())
            }
            val pkg = rawManifest.optString("package", rawManifest.optString("scope_id", dir.parentFile?.name.orEmpty()))
            val skipReason = RevSecurityGuards.skipReasonForPackage(
                packageName = pkg,
                activeMode = privilegeProvider.mode,
                selfPackage = context.packageName
            )
            if (skipReason != null) {
                error("ERR_SKIPPED_PACKAGE: $skipReason")
            }
            val candidatePasswords = store.resolveCandidatePasswords(pkg, passphrase)
            val primaryPass = candidatePasswords.firstOrNull().orEmpty()
            val oldPasses = candidatePasswords.drop(1)
            val effectivePass: String
            val usedFallbackPass: Boolean
            val unifiedMf: UnifiedManifest
            if (preUnsealedManifestJson != null) {
                effectivePass = preMatchedPassphrase?.takeIf { it.isNotBlank() } ?: primaryPass
                usedFallbackPass = false
                unifiedMf = UnifiedManifestCodec.fromJson(preUnsealedManifestJson, dir, BackupKind.APP)
            } else {
                val unsealRes = RevPasswordKeyring.unsealManifestWithFallback(dir, rawManifest, primaryPass, oldPasses, strict = false)
                effectivePass = unsealRes.matchedPassphrase.ifBlank { primaryPass }
                usedFallbackPass = unsealRes.usedFallbackPassword
                unifiedMf = UnifiedManifestCodec.fromJson(unsealRes.manifest, dir, BackupKind.APP)
            }
            timer.record("unseal", (System.nanoTime() - unsealStartNs) / 1_000_000L)

            val encrypted = unifiedMf.encrypted
            if (encrypted && candidatePasswords.isEmpty()) {
                error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt backup")
            }
            var workingPass = effectivePass

            val cfg = store.readConfig()
            val effectiveUserId = if (targetUserIdOverride >= 0) targetUserIdOverride else unifiedMf.userId
            val effectiveItems = if (selectedItems.isEmpty()) setOf(BackupItemType.APK) else selectedItems
            val wantedKeys = effectiveItems.map { it.apiKey }.toSet()
            val effectiveHasDependentParts = hasDependentParts || (wantedKeys - "apk").isNotEmpty()
            val stageParent = if (silentBackend == RevDaemonClient.Backend.SHIZUKU) {
                resolveShizukuReadableStagingParent(store.backupsRoot)
            } else {
                context.cacheDir
            }
            val stageDir = File(stageParent, ".vdb_rest_${System.currentTimeMillis()}").apply { mkdirs() }
            val summaryParts = mutableListOf<String>()
            val partOutcomes = mutableListOf<PartOutcome>()
            val timingSpans = linkedMapOf<String, Long>()
            if (usedFallbackPass) {
                summaryParts.add("decrypted via keyring")
            }

            try {
                // 1. Restore & install APK FIRST (base + split APKs)
                if ("apk" in wantedKeys) {
                    val apkStart = System.currentTimeMillis()
                    val installedInTargetUser = if (effectiveUserId != 0 && silentBackend != null) {
                        RevDaemonClient.queryPackageState(context, silentBackend, pkg, effectiveUserId).optBoolean("installed", false)
                    } else {
                        true
                    }
                    val installedPi = if (!installedInTargetUser) {
                        null
                    } else {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                store.env.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                            } else {
                                @Suppress("DEPRECATION")
                                store.env.packageManager.getPackageInfo(pkg, 0)
                            }
                        }.getOrNull()
                    }
                    val installedVc = if (installedPi == null) {
                        -1L
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        installedPi.longVersionCode
                    } else {
                        @Suppress("DEPRECATION")
                        installedPi.versionCode.toLong()
                    }
                    val isInstalledSystemApp = installedPi?.applicationInfo?.let { ai ->
                        (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    } ?: false
                    val backupVc = unifiedMf.appMeta?.versionCode ?: 0L
                    val backupApkSize = rawManifest.optLong("apk_size_bytes", 0L)
                    val installedApkSize = installedPi?.applicationInfo?.sourceDir
                        ?.takeIf { it.isNotBlank() }
                        ?.let { runCatching { File(it).length() }.getOrDefault(0L) } ?: 0L
                    val isSameVersion = installedVc > 0L && backupVc > 0L && installedVc == backupVc &&
                        (backupApkSize <= 0L || installedApkSize <= 0L || backupApkSize == installedApkSize)
                    val isDowngrade = installedVc > 0L && backupVc > 0L && backupVc < installedVc

                    // Swift Backup parity: skip APK install when the exact same version (+ size when known) is already installed.
                    if (isSameVersion && !inPlaceDowngrade) {
                        val skipMsg = "Skipped APK installation: same version (v$installedVc) is already installed"
                        val apkDt = System.currentTimeMillis() - apkStart
                        timingSpans["apk"] = apkDt
                        timer.record("apk_same_version_skip", apkDt)
                        summaryParts.add(0, skipMsg)
                        partOutcomes.add(
                            PartOutcome(
                                partId = "apk",
                                label = "APK",
                                status = PartOutcomeStatus.SKIPPED,
                                durationMs = apkDt,
                                errorCode = "ERR_SAME_VERSION",
                                errorMessage = skipMsg
                            )
                        )
                    // Swift Backup parity: never downgrade system apps, and when restoring APK + Data onto a newer
                    // installed version with downgrade disabled, skip APK extraction/install and continue data restore.
                    } else if (isDowngrade && isInstalledSystemApp) {
                        val skipMsg = "Skipped APK installation: system apps must not be downgraded (installed v$installedVc > backup v$backupVc)"
                        val apkDt = System.currentTimeMillis() - apkStart
                        timingSpans["apk"] = apkDt
                        summaryParts.add(0, skipMsg)
                        partOutcomes.add(
                            PartOutcome(
                                partId = "apk",
                                label = "APK",
                                status = PartOutcomeStatus.SKIPPED,
                                durationMs = apkDt,
                                errorCode = "ERR_SYSTEM_APP_DOWNGRADE",
                                errorMessage = skipMsg
                            )
                        )
                    } else if (isDowngrade && !allowDowngrade && effectiveHasDependentParts) {
                        val skipMsg = "APK restore skipped because installed version ($installedVc) is newer than backup ($backupVc)"
                        val apkDt = System.currentTimeMillis() - apkStart
                        timingSpans["apk"] = apkDt
                        summaryParts.add(0, skipMsg)
                        partOutcomes.add(
                            PartOutcome(
                                partId = "apk",
                                label = "APK",
                                status = PartOutcomeStatus.SKIPPED,
                                durationMs = apkDt,
                                errorCode = "ERR_APK_DOWNGRADE_SKIPPED",
                                errorMessage = skipMsg
                            )
                        )
                    } else {
                    val apkAttempt = runCatching {
                        if (isDowngrade && !allowDowngrade) {
                            error("ERR_APK_DOWNGRADE: Installed version ($installedVc) is newer than backup ($backupVc). Enable APK downgrade in Restore options to proceed.")
                        }
                        val apkPart = unifiedMf.parts.firstOrNull { it.partId == "apk" }
                        val archiveName = apkPart?.archiveFile?.ifBlank { null }
                            ?: rawManifest.optString("archive_file", "apk.zip")
                        var archiveFile = File(dir, archiveName)
                        if (!archiveFile.exists()) {
                            val fallbackDir = SbaLayoutManager.findFallbackApkBackupDir(store.allBackupRoots(), pkg, dir)
                            if (fallbackDir != null) {
                                if (SbaLayoutManager.isSbaBackupDir(fallbackDir) && !SbaLayoutManager.isLegacyBackupDir(fallbackDir)) {
                                    val fbMsg = "No APK in backup ${dir.name}. Installing APK from backup ${fallbackDir.name}"
                                    runCatching { store.indexRepository.logDiagnostic("INFO", "RESTORE", pkg, fbMsg) }
                                    val sbaFb = SbaLiveEngine.restoreAppLocalSba(
                                        store = store,
                                        dir = fallbackDir,
                                        passphrase = passphrase,
                                        selectedItems = setOf(BackupItemType.APK),
                                        installer = installer,
                                        silentBackend = silentBackend,
                                        installerPackage = installerPackage,
                                        allowDowngrade = allowDowngrade,
                                        inPlaceDowngrade = inPlaceDowngrade,
                                        hasDependentParts = effectiveHasDependentParts,
                                        targetUserId = effectiveUserId,
                                        installMutex = installMutex,
                                        onProgress = onProgress
                                    ).getOrThrow()
                                    val fbApkPart = sbaFb.partResults.firstOrNull { it.partId == "apk" }
                                    if (fbApkPart?.status == PartOutcomeStatus.FAILED) {
                                        error(fbApkPart.errorMessage.ifBlank { sbaFb.summary })
                                    }
                                    return@runCatching "$fbMsg (${sbaFb.summary})" to (fbApkPart?.bytesProcessed ?: 0L)
                                } else if (File(fallbackDir, "apk.zip").isFile) {
                                    val fbMsg = "No APK in backup ${dir.name}. Installing APK from backup ${fallbackDir.name}"
                                    runCatching { store.indexRepository.logDiagnostic("INFO", "RESTORE", pkg, fbMsg) }
                                    summaryParts.add(fbMsg)
                                    archiveFile = File(fallbackDir, "apk.zip")
                                }
                            }
                        }
                        if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")

                        val apkSizeEst = (apkPart?.sizeBytes?.takeIf { it > 0L } ?: archiveFile.length()).coerceAtLeast(1L)
                        timer.measure("space_check") {
                            checkTargetFreeSpace(Environment.getDataDirectory(), apkSizeEst, cfg).getOrThrow()
                        }

                        val effectiveInstaller = if (installerPackage.isNotBlank()) {
                            installerPackage
                        } else {
                            cfg.resolveTargetInstaller(false, unifiedMf.appMeta?.installerPackage.orEmpty())
                        }

                        val isEncApk = encrypted || RevVaultCrypto.isEncryptedContainer(archiveFile)

                        // Phase 2 fast path (Swift parity): for standard PackageInstaller sessions,
                        // stream APKs straight from the archive into PackageInstaller.Session.openWrite
                        // with zero temp APK files and zero separate whole-file SHA pass.
                        if (silentBackend == null && !isDowngrade) {
                            onProgress(45, "streaming-apk", "apk")
                            val streamStartNs = System.nanoTime()
                            val localInstallTimings = linkedMapOf<String, Long>()
                            suspend fun runStreamInstall(): String {
                                val rawBaseStream = BufferedInputStream(FileInputStream(archiveFile), 256 * 1024)
                                return rawBaseStream.use { rawIn ->
                                    val nonClosingRaw = NonClosingStream(rawIn)
                                    val apkStream = try {
                                        if (isEncApk) {
                                            val dec = RevPasswordKeyring.openDecryptingStreamOverRawWithFallback(
                                                fileForProbe = archiveFile,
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
                                            error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                                        }
                                        throw e
                                    }
                                    try {
                                        apkStream.use { decOrRaw ->
                                            ZipInputStream(NonClosingStream(decOrRaw)).use { zis ->
                                                installer.installApksFromZipStream(
                                                    packageName = pkg,
                                                    zipInputStream = zis,
                                                    totalSizeHint = apkSizeEst,
                                                    installerPackage = effectiveInstaller,
                                                    onProgress = onProgress,
                                                    expectedVersionCode = backupVc,
                                                    timingsOut = localInstallTimings,
                                                    afterStreamDrain = {
                                                        val aeadDrain = ByteArray(64 * 1024)
                                                        while (decOrRaw.read(aeadDrain) >= 0) {
                                                            // authenticate final AEAD chunk before commit
                                                        }
                                                    }
                                                ).getOrThrow()
                                            }
                                        }
                                    } catch (e: Throwable) {
                                        if (RevPasswordKeyring.isWrongPasswordError(e)) {
                                            error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                                        }
                                        throw e
                                    }
                                }
                            }
                            val streamedMsg = if (installMutex != null) {
                                installMutex.withLock { runStreamInstall() }
                            } else {
                                runStreamInstall()
                            }
                            val lb = localInstallTimings["bytes"] ?: apkSizeEst
                            localInstallTimings.forEach { (k, v) ->
                                if (k != "bytes") timer.record("apk_$k", v, if (k == "session_write") lb else 0L)
                            }
                            timer.record("apk_install", (System.nanoTime() - streamStartNs) / 1_000_000L, lb)
                            return@runCatching streamedMsg to lb
                        }

                        timer.measure("space_check_stage") {
                            checkTargetFreeSpace(stageDir, apkSizeEst, cfg).getOrThrow()
                        }

                        onProgress(45, "extracting", "apk")
                        val apkExtractStartNs = System.nanoTime()
                        val apkStage = File(stageDir, "apks").apply { mkdirs() }
                        val canonicalRoot = apkStage.canonicalPath + File.separator
                        val extractedApks = mutableListOf<File>()
                        val rawBaseStream: InputStream = BufferedInputStream(FileInputStream(archiveFile), 256 * 1024)

                        rawBaseStream.use { rawIn ->
                            val nonClosingRaw = NonClosingStream(rawIn)
                            val apkStream = try {
                                if (isEncApk) {
                                    val dec = RevPasswordKeyring.openDecryptingStreamOverRawWithFallback(
                                        fileForProbe = archiveFile,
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
                                    error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                                }
                                throw e
                            }

                            try {
                                apkStream.use { decOrRaw ->
                                    ZipInputStream(NonClosingStream(decOrRaw)).use { zis ->
                                        val copyBuf = ByteArray(256 * 1024)
                                        var totalExtracted = 0L
                                        var entry = zis.nextEntry
                                        while (entry != null) {
                                            val name = entry.name
                                            if (name.startsWith("/") || name.contains("..")) {
                                                error("ERR_UNSAFE_ARCHIVE: Unsafe entry '$name'")
                                            }
                                            val out = File(apkStage, name)
                                            if (!out.canonicalPath.startsWith(canonicalRoot)) {
                                                error("ERR_UNSAFE_ARCHIVE: Entry escapes staging root")
                                            }
                                            if (!entry.isDirectory) {
                                                out.parentFile?.mkdirs()
                                                FileOutputStream(out).use { fos ->
                                                    while (true) {
                                                        val n = zis.read(copyBuf)
                                                        if (n <= 0) break
                                                        totalExtracted += n
                                                        if (totalExtracted > MAX_ZIP_EXTRACT_BYTES) {
                                                            error("ERR_UNSAFE_ARCHIVE: Zip extraction exceeded safety limit")
                                                        }
                                                        fos.write(copyBuf, 0, n)
                                                    }
                                                }
                                                if (entry.time > 0L) runCatching { out.setLastModified(entry.time) }
                                                if (out.name.endsWith(".apk", ignoreCase = true)) extractedApks.add(out)
                                            }
                                            zis.closeEntry()
                                            entry = zis.nextEntry
                                        }
                                    }
                                    // Drain remaining ZIP central directory bytes through AEAD stream so final tag is always verified
                                    val aeadDrain = ByteArray(64 * 1024)
                                    while (decOrRaw.read(aeadDrain) >= 0) {
                                        // authenticate final chunk
                                    }
                                }
                            } catch (e: Throwable) {
                                if (RevPasswordKeyring.isWrongPasswordError(e)) {
                                    error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                                }
                                throw e
                            }
                        }
                        val extractedApkTotalBytes = extractedApks.sumOf { it.length() }
                        timer.record("apk_extract", (System.nanoTime() - apkExtractStartNs) / 1_000_000L, extractedApkTotalBytes)
                        if (extractedApks.isEmpty()) {
                            error("ERR_NO_APK: No APK files extracted from $archiveName")
                        }
                        extractedApks.sortWith(
                            compareBy<File> {
                                val n = it.name.lowercase()
                                if (n == "base.apk" || n == "base-master.apk" || n.startsWith("base_")) 0 else 1
                            }.thenBy { it.name }
                        )

                        suspend fun isInstalledAtVersion(expectedVc: Long): Boolean {
                            return if (effectiveUserId == 0) {
                                installer.isPackageInstalled(pkg, expectedVc) || (
                                    silentBackend != null &&
                                        RevDaemonClient.queryPackageState(context, silentBackend, pkg, 0).optBoolean("installed", false)
                                    )
                            } else {
                                silentBackend != null &&
                                    RevDaemonClient.queryPackageState(context, silentBackend, pkg, effectiveUserId).optBoolean("installed", false)
                            }
                        }

                        var downgradeInstallMsg: String? = null
                        if (isDowngrade && silentBackend != null && extractedApks.isNotEmpty()) {
                            val userId = effectiveUserId
                            val isDaemonRoot = RevDaemonClient.isDaemonRootUid(context, silentBackend)
                            if (inPlaceDowngrade || !isDaemonRoot) {
                                onProgress(72, "downgrading-inplace", pkg)
                                val dRes = RevDaemonClient.installApks(
                                    context = context,
                                    backend = silentBackend,
                                    packageName = pkg,
                                    apkPaths = extractedApks.map { it.absolutePath },
                                    installerPackage = effectiveInstaller,
                                    userId = userId,
                                    allowDowngrade = true
                                )
                                if (dRes.optBoolean("ok", false) && isInstalledAtVersion(backupVc)) {
                                    downgradeInstallMsg = "Downgraded $pkg in-place (v$installedVc -> v$backupVc)"
                                } else {
                                    val detail = dRes.optString("message", dRes.optString("code", "in-place downgrade failed"))
                                    error("ERR_DOWNGRADE_INPLACE: In-place downgrade failed for $pkg: $detail")
                                }
                            } else {
                                // Capture verified restorable pre-uninstall safety copy of ALL currently installed APKs (base + splits)
                                onProgress(68, "safety-snapshot", pkg)
                                val safetyDir = File(unified.scopeRoot(BackupKind.APP, pkg), ".downgrade").apply {
                                    deleteRecursively()
                                    mkdirs()
                                }
                                val savedSafetyApks = runCatching {
                                    val currentAi = store.env.packageManager.getApplicationInfo(pkg, 0)
                                    val currentPaths = buildList {
                                        if (!currentAi.sourceDir.isNullOrBlank()) add("base_${installedVc}.apk" to File(currentAi.sourceDir))
                                        currentAi.splitSourceDirs?.forEachIndexed { idx, sp ->
                                            if (sp.isNotBlank()) add("split_${idx}_${File(sp).name}" to File(sp))
                                        }
                                    }
                                    if (currentPaths.isEmpty()) emptyList()
                                    else currentPaths.map { (dstName, srcFile) ->
                                        if (!srcFile.exists() || !srcFile.canRead() || srcFile.length() <= 0L) {
                                            error("Installed APK unreadable: ${srcFile.absolutePath}")
                                        }
                                        val dst = File(safetyDir, dstName)
                                        srcFile.copyTo(dst, overwrite = true)
                                        if (!dst.exists() || dst.length() != srcFile.length()) {
                                            error("Safety APK copy incomplete: ${dst.absolutePath}")
                                        }
                                        dst
                                    }
                                }.getOrElse { emptyList() }
                                if (savedSafetyApks.isEmpty()) {
                                    runCatching { safetyDir.deleteRecursively() }
                                    error("ERR_DOWNGRADE_NO_SAFETY_APK: Refusing clean downgrade for $pkg because a restorable copy of the installed APK(s) could not be saved.")
                                }
                                // Snapshot private CE data tarball via RevCore daemon before pm uninstall -k (no artificial 64 MiB cap)
                                val ceDataPath = "/data/user/$userId/$pkg"
                                val safetyDataTar = File(safetyDir, "pre_downgrade_data.tar.zst")
                                val ceSize = RevDaemonClient.measurePathBytes(context, silentBackend, ceDataPath)
                                if (ceSize > 0L && checkTargetFreeSpace(safetyDir, ceSize, cfg).isSuccess) {
                                    runCatching {
                                        RevDaemonClient.backupAppDataTree(
                                            context = context,
                                            backend = silentBackend,
                                            packageName = pkg,
                                            sourceDataDir = ceDataPath,
                                            sourceDeDataDir = "",
                                            outArchivePath = safetyDataTar.absolutePath,
                                            excludeCache = true,
                                            codecSpec = "zstd:1"
                                        )
                                    }
                                }
                                File(safetyDir, "meta.txt").writeText("pkg=$pkg\nuser=$userId\nfrom_vc=$installedVc\nto_vc=$backupVc\nts=${store.nowIso()}\n")

                                suspend fun restoreSafetyDataIfWiped() {
                                    if (!safetyDataTar.exists() || safetyDataTar.length() <= 0L) return
                                    val resolvedUid = if (userId == 0) {
                                        runCatching { store.env.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
                                    } else {
                                        RevDaemonClient.queryPackageState(context, silentBackend, pkg, userId).optInt("uid", -1)
                                    }
                                    if (resolvedUid <= 0) return
                                    val curBytes = RevDaemonClient.measurePathBytes(context, silentBackend, ceDataPath)
                                    if (curBytes <= 4096L) {
                                        val cacheGid = if (resolvedUid >= 10_000 && (resolvedUid % 100_000) in 10_000..19_999) resolvedUid + 10_000 else -1
                                        runCatching {
                                            RevDaemonClient.restoreAppDataTree(
                                                context = context,
                                                backend = silentBackend,
                                                packageName = pkg,
                                                archivePath = safetyDataTar.absolutePath,
                                                targetDataDir = ceDataPath,
                                                targetDeDataDir = "",
                                                targetUid = resolvedUid,
                                                targetGid = resolvedUid,
                                                cacheGid = cacheGid,
                                                restoreSelinux = true,
                                                cleanRestore = false
                                            )
                                        }
                                    }
                                }

                                onProgress(74, "uninstalling-newer", pkg)
                                val uninstCode = RevDaemonClient.uninstallPackageKeepData(context, silentBackend, pkg, userId)
                                if (uninstCode != 0) {
                                    runCatching { safetyDir.deleteRecursively() }
                                    error("ERR_DOWNGRADE_UNINSTALL: Aborting downgrade; failed to uninstall $pkg with -k (data kept intact): exit $uninstCode")
                                }

                                onProgress(82, "installing-older", pkg)
                                val installRes = RevDaemonClient.installApks(
                                    context = context,
                                    backend = silentBackend,
                                    packageName = pkg,
                                    apkPaths = extractedApks.map { it.absolutePath },
                                    installerPackage = effectiveInstaller,
                                    userId = userId,
                                    allowDowngrade = true
                                )
                                if (installRes.optBoolean("ok", false) && isInstalledAtVersion(backupVc)) {
                                    restoreSafetyDataIfWiped()
                                    runCatching { safetyDir.deleteRecursively() }
                                    downgradeInstallMsg = "Downgraded $pkg cleanly while keeping data (v$installedVc -> v$backupVc)"
                                } else {
                                    val installErr = installRes.optString("message", "install session failed")
                                    onProgress(88, "rolling-back-apk", pkg)
                                    val rollbackRes = RevDaemonClient.installApks(
                                        context = context,
                                        backend = silentBackend,
                                        packageName = pkg,
                                        apkPaths = savedSafetyApks.map { it.absolutePath },
                                        installerPackage = effectiveInstaller,
                                        userId = userId,
                                        allowDowngrade = true
                                    )
                                    if (rollbackRes.optBoolean("ok", false) && isInstalledAtVersion(installedVc)) {
                                        restoreSafetyDataIfWiped()
                                        runCatching { safetyDir.deleteRecursively() }
                                        error("ERR_DOWNGRADE_INSTALL: Downgrade install of $pkg v$backupVc failed ($installErr); reinstalled original v$installedVc safely with data intact.")
                                    } else {
                                        val rbErr = rollbackRes.optString("message", "rollback failed")
                                        error("ERR_DOWNGRADE_ROLLBACK_FAILED: Downgrade install failed ($installErr) and automatic reinstall of original v$installedVc failed ($rbErr). Safety copy kept at ${safetyDir.absolutePath}")
                                    }
                                }
                            }
                        }

                        val apkInstallStartNs = System.nanoTime()
                        val localInstallTimings = linkedMapOf<String, Long>()
                        suspend fun executeInstall(): String = when {
                            downgradeInstallMsg != null -> downgradeInstallMsg
                            silentBackend != null -> {
                                onProgress(75, "installing", pkg)
                                val dRes = RevDaemonClient.installApks(
                                    context = context,
                                    backend = silentBackend,
                                    packageName = pkg,
                                    apkPaths = extractedApks.map { it.absolutePath },
                                    installerPackage = effectiveInstaller,
                                    userId = effectiveUserId
                                )
                                timer.mergeFromJson("apk", dRes.optJSONObject("timings"))
                                val verifiedSilent = dRes.optBoolean("ok", false) && isInstalledAtVersion(backupVc)
                                if (verifiedSilent) {
                                    "Installed $pkg silently via RevCore"
                                } else {
                                    val silentErr = dRes.optString("message", dRes.optString("code", "Silent install failed")).ifBlank { "Silent install could not be verified" }
                                    if (!allowInteractiveFallback || effectiveUserId != 0) {
                                        error("ERR_SILENT_INSTALL: $silentErr")
                                    }
                                    val fbMsg = installer.installApks(
                                        packageName = pkg,
                                        apkFiles = extractedApks,
                                        onProgress = onProgress,
                                        expectedVersionCode = backupVc,
                                        timingsOut = localInstallTimings,
                                        installerPackage = effectiveInstaller
                                    ).getOrElse { fbErr ->
                                        error("ERR_INSTALL: ${fbErr.message} (silent install failed: $silentErr)")
                                    }
                                    "$fbMsg (silent install failed: $silentErr)"
                                }
                            }
                            else -> {
                                installer.installApks(
                                    packageName = pkg,
                                    apkFiles = extractedApks,
                                    onProgress = onProgress,
                                    expectedVersionCode = backupVc,
                                    timingsOut = localInstallTimings,
                                    installerPackage = effectiveInstaller
                                ).getOrThrow()
                            }
                        }
                        val installMsg = if (installMutex != null) {
                            installMutex.withLock { executeInstall() }
                        } else {
                            executeInstall()
                        }
                        if (localInstallTimings.isNotEmpty()) {
                            val lb = localInstallTimings["bytes"] ?: 0L
                            localInstallTimings.forEach { (k, v) ->
                                if (k != "bytes") timer.record("apk_$k", v, if (k == "session_write") lb else 0L)
                            }
                        }
                        timer.record("apk_install", (System.nanoTime() - apkInstallStartNs) / 1_000_000L, extractedApkTotalBytes)
                        installMsg to extractedApkTotalBytes
                    }
                    val apkDt = System.currentTimeMillis() - apkStart
                    timingSpans["apk"] = apkDt
                    apkAttempt.onSuccess { (installMsg, bytes) ->
                        summaryParts.add(0, installMsg)
                        partOutcomes.add(
                            PartOutcome(
                                partId = "apk",
                                label = "APK",
                                status = PartOutcomeStatus.SUCCESS,
                                bytesProcessed = bytes,
                                durationMs = apkDt
                            )
                        )
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        val errMsg = err.message ?: "APK restore failed"
                        val code = if (errMsg.startsWith("ERR_")) errMsg.substringBefore(":") else "ERR_APK_RESTORE"
                        partOutcomes.add(
                            PartOutcome(
                                partId = "apk",
                                label = "APK",
                                status = PartOutcomeStatus.FAILED,
                                durationMs = apkDt,
                                errorCode = code,
                                errorMessage = errMsg
                            )
                        )
                        val stillInstalledForData = code.contains("DOWNGRADE") && (wantedKeys - "apk").isNotEmpty() && (
                            (effectiveUserId == 0 && installer.isPackageInstalled(pkg, -1L)) ||
                                (silentBackend != null && RevDaemonClient.queryPackageState(context, silentBackend, pkg, effectiveUserId).optBoolean("installed", false))
                            )
                        if (!stillInstalledForData) {
                            for (remKey in (wantedKeys - "apk")) {
                                partOutcomes.add(
                                    PartOutcome(
                                        partId = remKey,
                                        label = remKey.uppercase(),
                                        status = PartOutcomeStatus.SKIPPED,
                                        errorCode = "ERR_NOT_INSTALLED",
                                        errorMessage = "App must be installed to restore other data parts"
                                    )
                                )
                            }
                            appendAudit("restore", pkg, "error", errMsg, code)
                            return@runCatching RevPrivilegedAppEngine.RestoreExecutionOutcome(
                                summary = errMsg,
                                partResults = partOutcomes,
                                runStatus = OperationRunStatus.FAILED,
                                timingSpans = timingSpans
                            )
                        } else {
                            summaryParts.add(0, "APK downgrade failed; continuing data restore on installed app")
                        }
                    }
                    }
                }

                // 2. If non-APK parts are requested, ensure target app is actually installed
                val nonApkKeys = wantedKeys - "apk"
                if (nonApkKeys.isNotEmpty()) {
                    val pkgInstalled = (effectiveUserId == 0 && installer.isPackageInstalled(pkg, -1L)) || (
                        silentBackend != null &&
                            RevDaemonClient.queryPackageState(context, silentBackend, pkg, effectiveUserId).optBoolean("installed", false)
                    )
                    if (!pkgInstalled) {
                        for (remKey in nonApkKeys) {
                            partOutcomes.add(
                                PartOutcome(
                                    partId = remKey,
                                    label = remKey.uppercase(),
                                    status = PartOutcomeStatus.SKIPPED,
                                    errorCode = "ERR_NOT_INSTALLED",
                                    errorMessage = "App must be installed to restore other data parts"
                                )
                            )
                        }
                        val notInstMsg = "ERR_PACKAGE_NOT_INSTALLED: App must be installed to restore other data parts"
                        appendAudit("restore", pkg, "error", notInstMsg, "ERR_NOT_INSTALLED")
                        return@runCatching RevPrivilegedAppEngine.RestoreExecutionOutcome(
                            summary = notInstMsg,
                            partResults = partOutcomes,
                            runStatus = OperationRunStatus.FAILED,
                            timingSpans = timingSpans
                        )
                    }
                }

                // 3. Record explicit SKIPPED/ERR_UNAVAILABLE outcomes for parts unavailable in current mode
                val unavailableIds = mutableSetOf<String>()
                if (!skipUnavailablePlanning && nonApkKeys.isNotEmpty()) {
                    val plan = BackupPlanner.planAppRestore(
                        record = unifiedMf.toBackupRecord(),
                        requestedItems = effectiveItems,
                        provider = privilegeProvider
                    )
                    for (planned in plan.parts) {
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
                }

                // 4. Restore readable shared media/obb/external parts AFTER APK install
                for (part in unifiedMf.parts) {
                    val type = part.partId
                    if (type == "apk" || type !in wantedKeys || type in unavailableIds) continue
                    if (part.status != PartStatus.SUCCESS || part.archiveFile.isBlank()) continue
                    val partStart = System.currentTimeMillis()
                    val partAttempt = runCatching {
                        val arcFile = File(dir, part.archiveFile)
                        val defaultSub = when (type) {
                            "external" -> "Android/data/$pkg"
                            "obb" -> "Android/obb/$pkg"
                            "media" -> "Android/media/$pkg"
                            else -> ""
                        }
                        val targetPath = part.sourcePath.ifBlank {
                            val extBase = Environment.getExternalStorageDirectory()?.absolutePath.orEmpty()
                            if (extBase.isNotBlank() && defaultSub.isNotBlank()) "$extBase/$defaultSub" else ""
                        }
                        if (!arcFile.exists()) error("ERR_MISSING_ARCHIVE: Archive ${part.archiveFile} not found for $type")
                        if (targetPath.isBlank()) error("ERR_INVALID_TARGET: Missing target path for $type")

                        onProgress(88, "extracting", type)
                        val targetDir = File(targetPath)
                        val estBytes = part.sizeBytes.takeIf { it > 0L } ?: arcFile.length()
                        checkTargetFreeSpace(targetDir, estBytes, cfg).getOrThrow()
                        if (!targetDir.exists() && !targetDir.mkdirs()) {
                            error("ERR_UNWRITABLE: Cannot create target directory $targetPath without privilege")
                        }

                        val baseArcName = part.archiveFile.lowercase().removeSuffix(".rvb2").removeSuffix(".enc")
                        val isTarArchive = baseArcName.contains(".tar")
                        var restoredFiles = 0
                        if (isTarArchive) {
                            val isEncTar = encrypted || RevVaultCrypto.isEncryptedContainer(arcFile)
                            fun unpackTarWithPass(pass: String): RevArchiveEngine.ArchiveStats {
                                var s = RevArchiveEngine.unpackArchiveToTargets(
                                    archiveFile = arcFile,
                                    targets = listOf(
                                        RevArchiveEngine.RestoreTarget(
                                            archivePrefix = "ce",
                                            targetDir = targetDir,
                                            restoreSelinux = false,
                                            requireExplicitOwnership = false
                                        )
                                    ),
                                    passphrase = pass,
                                    cleanRestore = false,
                                    expectedSha256 = ""
                                )
                                if (s.entriesProcessed == 0) {
                                    s = RevArchiveEngine.unpackArchiveToTargets(
                                        archiveFile = arcFile,
                                        targets = listOf(
                                            RevArchiveEngine.RestoreTarget(
                                                archivePrefix = "",
                                                targetDir = targetDir,
                                                restoreSelinux = false,
                                                requireExplicitOwnership = false
                                            )
                                        ),
                                        passphrase = pass,
                                        cleanRestore = false,
                                        expectedSha256 = ""
                                    )
                                }
                                return s
                            }
                            val stats = if (!isEncTar) {
                                unpackTarWithPass("")
                            } else {
                                try {
                                    unpackTarWithPass(workingPass)
                                } catch (e: Throwable) {
                                    if (RevPasswordKeyring.isWrongPasswordError(e) && oldPasses.isNotEmpty()) {
                                        val fallbackPass = RevPasswordKeyring.resolveWorkingPassphrase(arcFile, oldPasses)?.first
                                            ?: throw e
                                        workingPass = fallbackPass
                                        unpackTarWithPass(fallbackPass)
                                    } else {
                                        throw e
                                    }
                                }
                            }
                            restoredFiles = stats.entriesProcessed
                        } else {
                            // Phase 2 (Swift parity): direct merge-extract into targetDir using
                            // sibling temp file .<name>.root-<nanoTime> + atomic rename per file.
                            val canonicalTarget = targetDir.canonicalPath + File.separator
                            val isEncZip = encrypted || RevVaultCrypto.isEncryptedContainer(arcFile)
                            val rawBaseStream: InputStream = BufferedInputStream(FileInputStream(arcFile), 256 * 1024)
                            rawBaseStream.use { rawIn ->
                                val nonClosingRaw = NonClosingStream(rawIn)
                                val partStream = try {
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
                                    partStream.use { decOrRaw ->
                                        ZipInputStream(NonClosingStream(decOrRaw)).use { zis ->
                                            val copyBuf = ByteArray(256 * 1024)
                                            var totalExtracted = 0L
                                            var entry = zis.nextEntry
                                            while (entry != null) {
                                                if (entry.name.contains("..") || entry.name.startsWith("/")) {
                                                    error("ERR_UNSAFE_ARCHIVE: Unsafe entry '${entry.name}' in $type")
                                                }
                                                val out = File(targetDir, entry.name)
                                                if (!out.canonicalPath.startsWith(canonicalTarget)) {
                                                    error("ERR_UNSAFE_ARCHIVE: Entry escapes target root in $type")
                                                }
                                                if (entry.isDirectory) {
                                                    out.mkdirs()
                                                } else {
                                                    out.parentFile?.mkdirs()
                                                    val tmpOut = File(out.parentFile ?: targetDir, ".${out.name}.root-${System.nanoTime()}")
                                                    var wroteOk = false
                                                    try {
                                                        BufferedOutputStream(FileOutputStream(tmpOut), 256 * 1024).use { fos ->
                                                            while (true) {
                                                                val n = zis.read(copyBuf)
                                                                if (n <= 0) break
                                                                totalExtracted += n
                                                                if (totalExtracted > MAX_ZIP_EXTRACT_BYTES) {
                                                                    error("ERR_UNSAFE_ARCHIVE: Zip extraction exceeded safety limit in $type")
                                                                }
                                                                fos.write(copyBuf, 0, n)
                                                            }
                                                        }
                                                        if (entry.time > 0L) runCatching { tmpOut.setLastModified(entry.time) }
                                                        RevPosixFs.atomicReplaceFile(tmpOut, out, fsyncFile = false)
                                                        wroteOk = true
                                                        restoredFiles++
                                                    } finally {
                                                        if (!wroteOk) tmpOut.delete()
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
                                        error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive for $type")
                                    }
                                    throw e
                                }
                            }
                        }
                        if (restoredFiles == 0 && arcFile.length() > 0L) {
                            error("ERR_EMPTY_EXTRACT: Archive ${part.archiveFile} extracted 0 entries")
                        }
                        restoredFiles
                    }
                    val dt = System.currentTimeMillis() - partStart
                    timingSpans[type] = dt
                    timer.record("part_${type}_unpack", dt, part.sizeBytes)
                    partAttempt.onSuccess { restoredFiles ->
                        summaryParts.add("$restoredFiles $type file(s)")
                        partOutcomes.add(
                            PartOutcome(
                                partId = type,
                                label = type.uppercase(),
                                status = PartOutcomeStatus.SUCCESS,
                                bytesProcessed = part.sizeBytes,
                                durationMs = dt
                            )
                        )
                    }.onFailure { err ->
                        if (err is CancellationException) throw err
                        val errMsg = err.message ?: "$type restore failed"
                        val code = if (errMsg.startsWith("ERR_")) errMsg.substringBefore(":") else "ERR_${type.uppercase()}"
                        partOutcomes.add(
                            PartOutcome(
                                partId = type,
                                label = type.uppercase(),
                                status = PartOutcomeStatus.FAILED,
                                durationMs = dt,
                                errorCode = code,
                                errorMessage = errMsg
                            )
                        )
                    }
                }

                val failedCount = partOutcomes.count { it.status == PartOutcomeStatus.FAILED }
                val succeededCount = partOutcomes.count { it.status == PartOutcomeStatus.SUCCESS }
                val hasUnavailableIssue = partOutcomes.any {
                    it.status == PartOutcomeStatus.SKIPPED && it.errorCode in UnifiedBackupPart.ISSUE_SKIP_CODES
                }
                val runStatus = when {
                    failedCount == 0 && !hasUnavailableIssue -> OperationRunStatus.SUCCESS
                    succeededCount > 0 -> OperationRunStatus.COMPLETED_WITH_ISSUES
                    failedCount > 0 -> OperationRunStatus.FAILED
                    else -> OperationRunStatus.COMPLETED_WITH_ISSUES
                }
                val finalMsg = when {
                    summaryParts.isNotEmpty() -> summaryParts.joinToString(" · ")
                    runStatus == OperationRunStatus.FAILED ->
                        partOutcomes.firstOrNull { it.status == PartOutcomeStatus.FAILED }?.errorMessage ?: "Restore failed"
                    else -> "Verified backup contents."
                }
                onProgress(100, if (runStatus == OperationRunStatus.FAILED) "failed" else "restored", pkg)
                val mergedSpans = linkedMapOf<String, Long>().apply {
                    putAll(timingSpans)
                    putAll(timer.toDurationMap())
                }
                appendAudit(
                    op = "restore",
                    target = pkg,
                    status = when (runStatus) {
                        OperationRunStatus.SUCCESS -> "ok"
                        OperationRunStatus.COMPLETED_WITH_ISSUES -> "partial"
                        else -> "error"
                    },
                    detail = finalMsg,
                    code = if (runStatus == OperationRunStatus.SUCCESS) "ERR_NONE" else "ERR_RESTORE",
                    timingSpans = mergedSpans,
                    stageTimings = timer.snapshot()
                )
                RevPrivilegedAppEngine.RestoreExecutionOutcome(
                    summary = finalMsg,
                    partResults = partOutcomes,
                    runStatus = runStatus,
                    timingSpans = mergedSpans
                )
            } finally {
                stageDir.deleteRecursively()
            }
        }
        res.onFailure { if (it is CancellationException) throw it }
        res
    }

    suspend fun deleteBackup(ref: String): Boolean = unified.deleteBackup(ref)

    suspend fun prunePackageBackups(packageName: String, keep: Int): Int =
        unified.applyRetention(BackupKind.APP, packageName, BackupRetentionStrategy.Conditional(keep))

    companion object {
        private const val MAX_ZIP_EXTRACT_BYTES = 64L * 1024L * 1024L * 1024L
    }
}
