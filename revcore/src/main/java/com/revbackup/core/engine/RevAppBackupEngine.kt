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
import com.revbackup.core.archive.ArchiveCodecEngine
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.system.RevSystemManager
import com.revbackup.core.model.*
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Standard/local APK + split + external-data backup/restore and retention pruning.
 */
class RevAppBackupEngine(
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine
) {
    private val context: Context get() = store.context
    private val backupsRoot: File get() = store.backupsRoot
    private fun nowIso(): String = store.nowIso()
    private fun stampNow(): String = store.stampNow
    private fun getStorageStats(dir: File = backupsRoot): Pair<Long, Long> = store.getStorageStats(dir)
    private fun formatBytes(bytes: Long): String = RevFormatters.formatBytes(bytes)
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun encryptFileAesGcm(input: File, out: File, pass: String) = store.encryptFileAesGcmPublic(input, out, pass)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)
    private suspend fun listLocalBackups(packageFilter: String? = null) = browser.listLocalBackups(packageFilter)

    suspend fun backupAppApk(
        app: AppEntry,
        request: BackupRequest,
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
            if (extRoot != null) {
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
            val (freeBytes, _) = getStorageStats()
            if (freeBytes > 0 && totalBytes > freeBytes) {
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
                    createdAt = nowIso(),
                    mode = "dry-run",
                    compression = request.compression.apiKey,
                    sizeBytes = totalBytes,
                    note = "Dry run estimate: ${sourceFiles.size} APK file(s)",
                    items = backedItems
                )
            }

            val timestamp = stampNow()
            val backupDir = File(File(backupsRoot, app.packageName), "${timestamp}_${app.versionCode}").apply { mkdirs() }

            // Save app icon locally so uninstalled backups keep their icon cleanly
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

            // Record granted runtime permissions metadata for diagnostics
            val grantedPerms = runCatching {
                val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    store.env.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    store.env.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
                }
                val names = pi.requestedPermissions.orEmpty()
                val flags = pi.requestedPermissionsFlags ?: IntArray(0)
                names.indices.filter { idx ->
                    idx < flags.size && (flags[idx] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                }.map { names[it] }
            }.getOrDefault(emptyList())

            val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
            val shouldEncrypt = (request.encryptApk || request.encryptData) && effectivePass.isNotBlank()

            val rawApkArchive = File(backupDir, "apk.zip")
            onProgress(15, "archiving", "apk")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(rawApkArchive))).use { zos ->
                if (request.compression == CompressionCodec.NONE) {
                    zos.setLevel(0)
                }
                sourceFiles.forEachIndexed { index, (entryName, srcFile) ->
                    zos.putNextEntry(ZipEntry(entryName))
                    BufferedInputStream(FileInputStream(srcFile)).use { bis ->
                        bis.copyTo(zos, 64 * 1024)
                    }
                    zos.closeEntry()
                    val pct = 15 + (((index + 1) * 35) / sourceFiles.size)
                    onProgress(pct, "archiving", entryName)
                }
            }

            val finalApkArchive = if (shouldEncrypt) {
                onProgress(55, "encrypting", "apk")
                val encFile = File(backupDir, "apk.zip.rvb2")
                encryptFileAesGcm(rawApkArchive, encFile, effectivePass)
                rawApkArchive.delete()
                File(backupDir, "RECOVERY.md").writeText(RevSystemManager.readRecoveryGuide())
                encFile
            } else rawApkArchive

            val itemsMeta = JSONArray()
            val apkSha = sha256OfFile(finalApkArchive)
            itemsMeta.put(JSONObject().apply {
                put("type", "apk")
                put("archive", finalApkArchive.name)
                put("sha256", apkSha)
                put("size", finalApkArchive.length())
            })
            var totalArchiveSize = finalApkArchive.length()

            // Archive readable shared media/obb/external folders if requested & accessible
            readableExtras.entries.forEachIndexed { idx, (itemType, srcDir) ->
                val partRaw = File(backupDir, "${itemType.apiKey}.zip")
                val basePct = 60 + (idx * 8)
                onProgress(basePct, "archiving", itemType.apiKey)
                val files = srcDir.walkTopDown().filter { it.isFile && it.canRead() }.toList()
                if (files.isNotEmpty()) {
                    ZipOutputStream(BufferedOutputStream(FileOutputStream(partRaw))).use { zos ->
                        files.forEach { file ->
                            val rel = file.relativeTo(srcDir).path
                            zos.putNextEntry(ZipEntry(rel))
                            BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                            zos.closeEntry()
                        }
                    }
                    val finalPart = if (shouldEncrypt) {
                        val enc = File(backupDir, "${itemType.apiKey}.zip.rvb2")
                        encryptFileAesGcm(partRaw, enc, effectivePass)
                        partRaw.delete()
                        enc
                    } else partRaw
                    totalArchiveSize += finalPart.length()
                    itemsMeta.put(JSONObject().apply {
                        put("type", itemType.apiKey)
                        put("archive", finalPart.name)
                        put("sha256", sha256OfFile(finalPart))
                        put("size", finalPart.length())
                        put("source_path", srcDir.absolutePath)
                    })
                }
            }

            onProgress(85, "verifying", "sha256")
            val createdIso = nowIso()
            val finalBackedTypes = (0 until itemsMeta.length()).map { itemsMeta.getJSONObject(it).getString("type") }

            val manifest = JSONObject().apply {
                put("format_version", 2)
                put("engine", "revbackup-native")
                put("package", app.packageName)
                put("label", app.label)
                put("versionName", app.versionName)
                put("versionCode", app.versionCode)
                put("created_at", createdIso)
                put("mode", request.mode.apiKey)
                put("compression", request.compression.apiKey)
                put("encrypted", shouldEncrypt)
                put("encryption_scheme", if (shouldEncrypt) "aes-256-gcm-pbkdf2" else "none")
                put("archive_file", finalApkArchive.name)
                put("sha256", apkSha)
                put("size_bytes", totalArchiveSize)
                put("note", request.note)
                put("tags", JSONArray())
                put("items", JSONArray(finalBackedTypes))
                put("items_meta", itemsMeta)
                put("granted_permissions", JSONArray(grantedPerms))
                put("dest", request.destId)
                put("user", request.userId)
                put("split_count", app.splitCount)
            }
            File(backupDir, "manifest.json").writeText(manifest.toString(2))

            if (request.verify) {
                val recheck = sha256OfFile(finalApkArchive)
                if (recheck != apkSha) {
                    error("ERR_VERIFY: Checksum mismatch after write")
                }
            }

            onProgress(100, "verified", finalBackedTypes.joinToString("+"))
            appendAudit(
                op = "backup",
                target = app.packageName,
                status = "ok",
                detail = "Saved ${finalBackedTypes.joinToString("+")} (${formatBytes(totalArchiveSize)}${if (shouldEncrypt) ", encrypted" else ""})",
                code = "ERR_NONE"
            )

            BackupRecord(
                ref = backupDir.absolutePath,
                packageName = app.packageName,
                label = app.label,
                versionName = app.versionName,
                versionCode = app.versionCode,
                createdAt = createdIso,
                mode = request.mode.apiKey,
                compression = request.compression.apiKey,
                sizeBytes = totalArchiveSize,
                note = request.note,
                encrypted = shouldEncrypt,
                verified = true,
                items = finalBackedTypes,
                dest = request.destId,
                userId = request.userId
            )
        }
    }

    suspend fun restoreAppLocal(
        ref: String,
        passphrase: String,
        selectedItems: Set<BackupItemType>,
        installer: LocalPackageInstaller,
        silentBackend: RevDaemonClient.Backend? = null,
        installerPackage: String = "",
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.exists()) error("ERR_BAD_REF: manifest.json missing")
            val manifest = JSONObject(manifestFile.readText())
            val pkg = manifest.optString("package", dir.parentFile?.name.orEmpty())
            val encrypted = manifest.optBoolean("encrypted", false)
            val effectivePass = passphrase.ifBlank { resolvePassphrase(pkg) }
            if (encrypted && effectivePass.isBlank()) {
                error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt backup")
            }

            val itemsMetaArr = manifest.optJSONArray("items_meta")
            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val stageDir = File(context.cacheDir, "vdb_rest_${System.currentTimeMillis()}").apply { mkdirs() }
            val summaryParts = mutableListOf<String>()

            try {
                // Restore readable shared media/obb/external parts if selected
                if (itemsMetaArr != null) {
                    for (i in 0 until itemsMetaArr.length()) {
                        val io = itemsMetaArr.getJSONObject(i)
                        val type = io.optString("type")
                        if (type == "apk" || type !in wantedKeys) continue
                        val arcFile = File(dir, io.optString("archive"))
                        val expectedSha = io.optString("sha256", "")
                        val targetPath = io.optString("source_path", "")
                        if (!arcFile.exists() || targetPath.isBlank()) continue
                        onProgress(20, "verifying", type)
                        if (expectedSha.isNotBlank() && sha256OfFile(arcFile) != expectedSha) {
                            error("ERR_VERIFY: Checksum mismatch for $type")
                        }
                        val zipFile = if (encrypted) {
                            File(stageDir, "${type}_dec.zip").also { decryptFileAesGcm(arcFile, it, effectivePass) }
                        } else arcFile
                        val targetDir = File(targetPath).apply { mkdirs() }
                        val canonicalTarget = targetDir.canonicalPath + File.separator
                        var restoredFiles = 0
                        runCatching {
                            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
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
                        }
                    }
                }

                // Restore & install APK (base + split APKs)
                if ("apk" in wantedKeys) {
                    val archiveName = manifest.optString("archive_file", "apk.zip")
                    val expectedSha = manifest.optString("sha256", "")
                    val archiveFile = File(dir, archiveName)
                    if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")

                    onProgress(35, "verifying", "sha256")
                    if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                        error("ERR_VERIFY: APK archive SHA-256 mismatch")
                    }

                    val apkZip = if (encrypted) {
                        onProgress(45, "decrypting", "aes-256-gcm")
                        File(stageDir, "apk_dec.zip").also { decryptFileAesGcm(archiveFile, it, effectivePass) }
                    } else archiveFile

                    onProgress(55, "extracting", "apk")
                    val apkStage = File(stageDir, "apks").apply { mkdirs() }
                    val canonicalRoot = apkStage.canonicalPath + File.separator
                    val extractedApks = mutableListOf<File>()
                    ZipInputStream(BufferedInputStream(FileInputStream(apkZip))).use { zis ->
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
                                FileOutputStream(out).use { zis.copyTo(it) }
                                if (out.name.endsWith(".apk", ignoreCase = true)) extractedApks.add(out)
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }

                    val daemonInstallMsg = if (silentBackend != null && extractedApks.isNotEmpty()) {
                        onProgress(75, "installing", pkg)
                        val dRes = RevDaemonClient.installApks(
                            context = context,
                            backend = silentBackend,
                            packageName = pkg,
                            apkPaths = extractedApks.map { it.absolutePath },
                            installerPackage = installerPackage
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


    suspend fun deleteBackup(ref: String): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = store.allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val ok = dir.deleteRecursively()
        if (ok) appendAudit("delete-backup", dir.parentFile?.name ?: dir.name, "ok", "Deleted $ref", "ERR_NONE")
        ok
    }

    suspend fun prunePackageBackups(packageName: String, keep: Int): Int = withContext(Dispatchers.IO) {
        val list = browser.listLocalBackups(packageName)
        if (list.size <= keep) return@withContext 0
        var removed = 0
        list.drop(keep).forEach { rec ->
            if (deleteBackup(rec.ref)) removed++
        }
        appendAudit("prune", packageName, "ok", "Pruned $removed old backup(s), kept $keep", "ERR_NONE")
        removed
    }

}
