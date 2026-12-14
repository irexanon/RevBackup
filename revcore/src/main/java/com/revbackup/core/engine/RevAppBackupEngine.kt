package com.revbackup.core.engine

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Environment
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)

    suspend fun backupAppApk(
        app: AppEntry,
        request: BackupRequest,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = backupAppApk(app, request, sealMetadata = true, onProgress = onProgress)

    suspend fun backupAppApk(
        app: AppEntry,
        request: BackupRequest,
        sealMetadata: Boolean,
        skipExternalParts: Boolean = false,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val sourceFiles = buildList {
                if (app.sourceDir.isNotBlank()) {
                    val f = File(app.sourceDir)
                    if (f.exists() && f.canRead()) add("base.apk" to f)
                }
                app.splitSourceDirs.forEachIndexed { idx, path ->
                    val f = File(path)
                    if (f.exists() && f.canRead()) add("split_${idx}_${f.name}" to f)
                }
            }
            if (sourceFiles.isEmpty()) {
                error("ERR_NO_APK: Cannot read APK files for ${app.packageName}")
            }

            val extRoot = Environment.getExternalStorageDirectory()
            val readableExtras = linkedMapOf<BackupItemType, File>()
            if (!skipExternalParts && extRoot != null) {
                if (BackupItemType.MEDIA in request.items) {
                    File(extRoot, "Android/media/${app.packageName}").takeIf { it.exists() && it.canRead() }?.let {
                        readableExtras[BackupItemType.MEDIA] = it
                    }
                }
                if (BackupItemType.OBB in request.items) {
                    File(extRoot, "Android/obb/${app.packageName}").takeIf { it.exists() && it.canRead() }?.let {
                        readableExtras[BackupItemType.OBB] = it
                    }
                }
                if (BackupItemType.EXTERNAL in request.items) {
                    File(extRoot, "Android/data/${app.packageName}").takeIf { it.exists() && it.canRead() }?.let {
                        readableExtras[BackupItemType.EXTERNAL] = it
                    }
                }
            }

            val totalBytes = sourceFiles.sumOf { it.second.length() } +
                readableExtras.values.sumOf { calculateDirectorySize(it) }
            val cfg = store.readConfig()
            val (freeBytes, _) = getStorageStats()
            if (!cfg.skipSpaceChecks && cfg.spacePreflight && freeBytes > 0 && totalBytes > freeBytes) {
                error("ERR_NO_SPACE: Need $totalBytes bytes, only $freeBytes bytes available")
            }

            val backedItems = buildList {
                add("apk")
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

            // Save app icon locally so uninstalled backups retain their icon cleanly
            runCatching {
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
                FileOutputStream(File(backupDir, "icon.png")).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
            }

            var requestedPermCount = 0
            val grantedPerms = runCatching {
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
                names.indices.filter { idx ->
                    idx < flags.size && (flags[idx] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                }.map { names[it] }
            }.getOrDefault(emptyList())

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

            val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
            val shouldEncrypt = (request.encryptApk || request.encryptData) && effectivePass.isNotBlank()

            val finalApkArchive = File(backupDir, if (shouldEncrypt) "apk.zip.rvb2" else "apk.zip")
            // Write temp file in the SAME directory as finalApkArchive so renameTo() is atomic (zero cross-FS copy).
            val apkTmp = File(backupDir, ".rev_apk_${System.currentTimeMillis()}.tmp")
            val apkStartMs = System.currentTimeMillis()
            val apkDigest = MessageDigest.getInstance("SHA-256")
            var apkOk = false
            onProgress(15, if (shouldEncrypt) "archiving+encrypting" else "archiving", "apk")
            try {
                FileOutputStream(apkTmp).use { rawFos ->
                    val digestOut = DigestOutputStream(BufferedOutputStream(rawFos, 512 * 1024), apkDigest)
                    val baseOut = if (shouldEncrypt) {
                        RevVaultCrypto.openEncryptingStream(digestOut, effectivePass, RevVaultCrypto.ROLE_APP_ARCHIVE)
                    } else {
                        digestOut
                    }
                    ZipOutputStream(baseOut).use { zos ->
                        // APKs are already ZIP-compressed; level 0 avoids 10-30x wasted single-thread DEFLATE CPU.
                        zos.setLevel(Deflater.NO_COMPRESSION)
                        val copyBuf = ByteArray(512 * 1024)
                        sourceFiles.forEachIndexed { index, (entryName, srcFile) ->
                            zos.putNextEntry(ZipEntry(entryName))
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
                if (finalApkArchive.exists()) finalApkArchive.delete()
                if (!apkTmp.renameTo(finalApkArchive)) {
                    apkTmp.copyTo(finalApkArchive, overwrite = true)
                    apkTmp.delete()
                }
                RevRecoveryKit.writeRecoveryKit(
                    targetDir = backupDir,
                    packageName = app.packageName,
                    compression = request.compression.apiKey,
                    encrypted = shouldEncrypt
                )
                apkOk = true
            } finally {
                if (!apkOk) apkTmp.delete()
            }

            val partsList = mutableListOf<UnifiedBackupPart>()
            val apkSha = apkDigest.digest().joinToString("") { "%02x".format(it) }
            partsList.add(
                UnifiedBackupPart(
                    partId = "apk",
                    archiveFile = finalApkArchive.name,
                    sha256 = apkSha,
                    sizeBytes = finalApkArchive.length(),
                    status = PartStatus.SUCCESS,
                    durationMs = System.currentTimeMillis() - apkStartMs
                )
            )
            var totalArchiveSize = finalApkArchive.length()

            // Archive readable shared media/obb/external folders independently per part
            readableExtras.entries.forEachIndexed { idx, (itemType, srcDir) ->
                val partStart = System.currentTimeMillis()
                val finalPart = File(backupDir, if (shouldEncrypt) "${itemType.apiKey}.zip.rvb2" else "${itemType.apiKey}.zip")
                val partTmp = File(context.cacheDir, ".rev_part_${System.currentTimeMillis()}_${itemType.apiKey}.tmp")
                val basePct = 60 + (idx * 8)
                onProgress(basePct, "archiving", itemType.apiKey)
                var partEntries = 0
                var partOk = false
                runCatching {
                    try {
                        FileOutputStream(partTmp).use { rawFos ->
                            val baseOut = if (shouldEncrypt) {
                                RevVaultCrypto.openEncryptingStream(rawFos, effectivePass, RevVaultCrypto.ROLE_APP_ARCHIVE)
                            } else {
                                BufferedOutputStream(rawFos, 256 * 1024)
                            }
                            ZipOutputStream(baseOut).use { zos ->
                                srcDir.walkTopDown().filter { it.isFile && it.canRead() }.forEach { file ->
                                    val rel = file.relativeTo(srcDir).path.replace('\\', '/')
                                    if (request.excludeGlobs.any { RevSecurityGuards.matchesGlob(rel, it) }) return@forEach
                                    if (request.includeGlobs.isNotEmpty() &&
                                        request.includeGlobs.none { RevSecurityGuards.matchesGlob(rel, it) }
                                    ) return@forEach
                                    zos.putNextEntry(ZipEntry(rel))
                                    BufferedInputStream(FileInputStream(file), 256 * 1024).use { it.copyTo(zos, 256 * 1024) }
                                    zos.closeEntry()
                                    partEntries++
                                }
                            }
                        }
                        if (partEntries > 0) {
                            if (finalPart.exists()) finalPart.delete()
                            if (!partTmp.renameTo(finalPart)) {
                                partTmp.copyTo(finalPart, overwrite = true)
                                partTmp.delete()
                            }
                            partOk = true
                        }
                    } finally {
                        if (!partOk) partTmp.delete()
                    }
                    if (partOk && finalPart.exists()) {
                        totalArchiveSize += finalPart.length()
                        partsList.add(
                            UnifiedBackupPart(
                                partId = itemType.apiKey,
                                archiveFile = finalPart.name,
                                sha256 = sha256OfFile(finalPart),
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

            onProgress(85, "verifying", "sha256")
            if (request.verify) {
                val recheck = sha256OfFile(finalApkArchive)
                if (recheck != apkSha) {
                    error("ERR_VERIFY: Checksum mismatch after write")
                }
            }

            val nowMs = System.currentTimeMillis()
            val createdIso = UnifiedManifestCodec.formatMsToIso(nowMs)
            val extraRaw = JSONObject().apply {
                put("engine", "revbackup-native")
                put("apk_last_modified", File(app.sourceDir).takeIf { it.exists() }?.lastModified() ?: 0L)
                put("apk_size_bytes", app.apkSizeBytes)
                put("encryption_scheme", if (shouldEncrypt) "rvb2-v3-argon2id-aes256gcm" else "none")
                put("items", JSONArray(partsList.filter { it.status == PartStatus.SUCCESS }.map { it.partId }))
            }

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
                    verified = true,
                    sizeBytes = totalArchiveSize,
                    dest = request.destId,
                    userId = request.userId,
                    parts = partsList,
                    note = request.note,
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
                        requestedPermissionsCount = requestedPermCount
                    )
                ),
                passphrase = if (sealMetadata && shouldEncrypt) effectivePass else "",
                extraRawFields = extraRaw
            )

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
                code = "ERR_NONE"
            )

            committed.toBackupRecord()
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
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val rawMfFile = File(dir, "manifest.json")
            if (!rawMfFile.exists()) error("ERR_BAD_REF: manifest.json missing")
            val rawManifest = JSONObject(rawMfFile.readText())
            val pkg = rawManifest.optString("package", rawManifest.optString("scope_id", dir.parentFile?.name.orEmpty()))
            val candidatePasswords = store.resolveCandidatePasswords(pkg, passphrase)
            val primaryPass = candidatePasswords.firstOrNull().orEmpty()
            val oldPasses = candidatePasswords.drop(1)
            val unsealRes = RevPasswordKeyring.unsealManifestWithFallback(dir, rawManifest, primaryPass, oldPasses, strict = false)
            val effectivePass = unsealRes.matchedPassphrase.ifBlank { primaryPass }
            val unifiedMf = unified.inspectBackup(ref, effectivePass)
                ?: error("ERR_BAD_REF: Cannot parse manifest")

            val encrypted = unifiedMf.encrypted
            if (encrypted && candidatePasswords.isEmpty()) {
                error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt backup")
            }

            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val stageDir = File(context.cacheDir, "vdb_rest_${System.currentTimeMillis()}").apply { mkdirs() }
            val summaryParts = mutableListOf<String>()
            if (unsealRes.usedFallbackPassword) {
                summaryParts.add("decrypted via keyring")
            }

            try {
                // Restore readable shared media/obb/external parts if selected
                for (part in unifiedMf.parts) {
                    val type = part.partId
                    if (type == "apk" || type !in wantedKeys) continue
                    if (part.status != PartStatus.SUCCESS || part.archiveFile.isBlank()) continue
                    val arcFile = File(dir, part.archiveFile)
                    val targetPath = part.sourcePath
                    if (!arcFile.exists() || targetPath.isBlank()) continue
                    onProgress(20, "verifying", type)
                    if (part.sha256.isNotBlank() && sha256OfFile(arcFile) != part.sha256) {
                        summaryParts.add("$type skipped (SHA mismatch)")
                        continue
                    }
                    val partStream = if (encrypted || RevVaultCrypto.isEncryptedContainer(arcFile)) {
                        RevPasswordKeyring.openDecryptingStreamWithFallback(arcFile, effectivePass, oldPasses).stream
                    } else {
                        BufferedInputStream(FileInputStream(arcFile), 256 * 1024)
                    }
                    val targetDir = File(targetPath).apply { mkdirs() }
                    val canonicalTarget = targetDir.canonicalPath + File.separator
                    var restoredFiles = 0
                    runCatching {
                        ZipInputStream(partStream).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                if (!entry.isDirectory && !entry.name.contains("..") && !entry.name.startsWith("/")) {
                                    val out = File(targetDir, entry.name)
                                    if (out.canonicalPath.startsWith(canonicalTarget)) {
                                        out.parentFile?.mkdirs()
                                        FileOutputStream(out).use { zis.copyTo(it) }
                                        restoredFiles++
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                        if (restoredFiles > 0) summaryParts.add("$restoredFiles $type file(s)")
                    }.onFailure {
                        summaryParts.add("$type failed (${it.message})")
                    }
                }

                // Restore & install APK (base + split APKs)
                if ("apk" in wantedKeys) {
                    val apkPart = unifiedMf.parts.firstOrNull { it.partId == "apk" }
                    val archiveName = apkPart?.archiveFile?.ifBlank { null }
                        ?: rawManifest.optString("archive_file", "apk.zip")
                    val expectedSha = apkPart?.sha256?.ifBlank { null }
                        ?: rawManifest.optString("sha256", "")
                    val archiveFile = File(dir, archiveName)
                    if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")

                    onProgress(35, "verifying", "sha256")
                    if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                        error("ERR_VERIFY: APK archive SHA-256 mismatch")
                    }

                    val apkStream = try {
                        if (encrypted || RevVaultCrypto.isEncryptedContainer(archiveFile)) {
                            onProgress(45, "decrypting", "aes-256-gcm")
                            RevPasswordKeyring.openDecryptingStreamWithFallback(archiveFile, effectivePass, oldPasses).stream
                        } else {
                            BufferedInputStream(FileInputStream(archiveFile), 256 * 1024)
                        }
                    } catch (_: AEADBadTagException) {
                        error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                    }

                    onProgress(55, "extracting", "apk")
                    val apkStage = File(stageDir, "apks").apply { mkdirs() }
                    val canonicalRoot = apkStage.canonicalPath + File.separator
                    val extractedApks = mutableListOf<File>()
                    try {
                        ZipInputStream(apkStream).use { zis ->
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
                                    FileOutputStream(out).use { zis.copyTo(it, 256 * 1024) }
                                    if (out.name.endsWith(".apk", ignoreCase = true)) extractedApks.add(out)
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    } catch (_: AEADBadTagException) {
                        error("ERR_WRONG_PASSWORD: Wrong password or corrupted archive")
                    }

                    val installedVc = runCatching {
                        val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            store.env.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
                        } else {
                            @Suppress("DEPRECATION")
                            store.env.packageManager.getPackageInfo(pkg, 0)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
                    }.getOrDefault(-1L)
                    val backupVc = unifiedMf.appMeta?.versionCode ?: 0L
                    val isDowngrade = installedVc > 0L && backupVc > 0L && backupVc < installedVc

                    val cfg = store.readConfig()
                    val effectiveInstaller = when {
                        installerPackage.isNotBlank() -> installerPackage
                        cfg.forcePlayStoreInstaller -> "com.android.vending"
                        else -> unifiedMf.appMeta?.installerPackage.orEmpty()
                    }

                    var downgradeInstallMsg: String? = null
                    if (isDowngrade && silentBackend == RevDaemonClient.Backend.ROOT && extractedApks.isNotEmpty()) {
                        if (!allowDowngrade) {
                            error("ERR_APK_DOWNGRADE: Installed version ($installedVc) is newer than backup ($backupVc). Enable APK downgrade in Restore options to proceed.")
                        }
                        val quotedApks = extractedApks.joinToString(" ") { RootShell.shellSingleQuote(it.absolutePath) }
                        val instArg = if (effectiveInstaller.isNotBlank()) "-i ${RootShell.shellSingleQuote(effectiveInstaller)} " else ""
                        if (inPlaceDowngrade) {
                            onProgress(72, "downgrading-inplace", pkg)
                            val res = RootShell.execRoot("pm install -r -d $instArg$quotedApks", timeoutSec = 90)
                            if (res.ok && res.stdout.contains("Success", ignoreCase = true)) {
                                downgradeInstallMsg = "Downgraded $pkg in-place (v$installedVc -> v$backupVc)"
                            }
                        } else {
                            // Capture automatic .downgrade pre-uninstall safety snapshot of existing APK
                            onProgress(68, "safety-snapshot", pkg)
                            runCatching {
                                val currentAi = store.env.packageManager.getApplicationInfo(pkg, 0)
                                val safetyDir = File(unified.scopeRoot(BackupKind.APP, pkg), ".downgrade").apply { mkdirs() }
                                val srcApk = File(currentAi.sourceDir)
                                if (srcApk.exists() && srcApk.canRead()) {
                                    srcApk.copyTo(File(safetyDir, "pre_downgrade_${installedVc}.apk"), overwrite = true)
                                }
                                File(safetyDir, "meta.txt").writeText("pkg=$pkg\nfrom_vc=$installedVc\nto_vc=$backupVc\nts=${store.nowIso()}\n")
                            }
                            onProgress(74, "uninstalling-newer", pkg)
                            RootShell.execRoot("pm uninstall ${RootShell.shellSingleQuote(pkg)}", timeoutSec = 45)
                            onProgress(82, "installing-older", pkg)
                            val res = RootShell.execRoot("pm install -r $instArg$quotedApks", timeoutSec = 90)
                            if (res.ok && res.stdout.contains("Success", ignoreCase = true)) {
                                downgradeInstallMsg = "Downgraded $pkg cleanly with .downgrade safety snapshot (v$installedVc -> v$backupVc)"
                            }
                        }
                    }

                    val daemonInstallMsg = downgradeInstallMsg ?: if (silentBackend != null && extractedApks.isNotEmpty()) {
                        onProgress(75, "installing", pkg)
                        val dRes = RevDaemonClient.installApks(
                            context = context,
                            backend = silentBackend,
                            packageName = pkg,
                            apkPaths = extractedApks.map { it.absolutePath },
                            installerPackage = effectiveInstaller
                        )
                        if (dRes.optBoolean("ok", false)) "Installed $pkg silently via RevCore" else null
                    } else null
                    val installMsg = daemonInstallMsg ?: installer.installApks(pkg, extractedApks, onProgress).getOrThrow()
                    summaryParts.add(0, installMsg)
                }

                val finalMsg = summaryParts.ifEmpty { listOf("Verified backup contents.") }.joinToString(" · ")
                onProgress(100, "restored", pkg)
                appendAudit("restore", pkg, "ok", finalMsg, "ERR_NONE")
                finalMsg
            } finally {
                stageDir.deleteRecursively()
            }
        }
    }

    suspend fun deleteBackup(ref: String): Boolean = unified.deleteBackup(ref)

    suspend fun prunePackageBackups(packageName: String, keep: Int): Int =
        unified.applyRetention(BackupKind.APP, packageName, BackupRetentionStrategy.Conditional(keep))
}
