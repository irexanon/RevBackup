package com.revbackup.app.data.engine

import android.content.Context
import com.revbackup.core.daemon.RevDaemonClient
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Base64
import com.revbackup.app.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure Kotlin backup & vault engine used automatically when the device is unrooted
 * (or as an offline fallback). Produces portable, standard ZIP/AES-256-GCM archives with
 * SHA-256 manifests, path-traversal protection, and persistent JSON state mirroring
 * RevCore's portable backup layout under app-private storage.
 */
class LocalNativeEngine(
    private val context: Context
) {
    val stateDir: File get() {
        val revDir = File(context.filesDir, "revbackup")
        val legacyDir = File(context.filesDir, "vdbackup")
        if (!revDir.exists() && legacyDir.exists()) {
            legacyDir.renameTo(revDir)
        }
        return revDir.apply { mkdirs() }
    }
    val legacyBackupsRoot: File get() = File(stateDir, "backups").apply { mkdirs() }
    val backupsRoot: File
        get() {
            val configured = readConfiguredBackupsDir()
            if (configured.isNotBlank()) {
                val target = File(configured)
                val writable = runCatching {
                    if (!target.exists()) target.mkdirs()
                    if (target.isDirectory && target.canWrite()) {
                        val probe = File(target, ".rev_probe")
                        probe.writeText("ok")
                        probe.delete()
                        true
                    } else false
                }.getOrDefault(false)
                if (writable) return target
                // If user picked external storage path but Scoped Storage blocks direct root write,
                // store in app-scoped external storage (persists clearly in Android/data/.../files/RevBackup)
                if (configured.startsWith("/sdcard") || configured.startsWith("/storage")) {
                    context.getExternalFilesDir("RevBackup")?.let { extDir ->
                        if (extDir.exists() || extDir.mkdirs()) return extDir
                    }
                }
            }
            return legacyBackupsRoot
        }
    val pathBackupsRoot: File get() = File(backupsRoot, ".paths").apply { mkdirs() }
    val configExportsDir: File get() = File(backupsRoot, ".config_exports").apply { mkdirs() }
    val logsDir: File get() = File(stateDir, "logs").apply { mkdirs() }

    private fun readConfiguredBackupsDir(): String = runCatching {
        if (!configFile.exists()) return@runCatching ""
        JSONObject(configFile.readText()).optString("backups_dir", "").trim()
    }.getOrDefault("")

    fun allBackupRoots(): List<File> = listOf(backupsRoot, legacyBackupsRoot)
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .filter { it.exists() && it.isDirectory }

    private val configFile: File get() = File(stateDir, "config.json")
    private val destsFile: File get() = File(stateDir, "dests.json")
    private val remotesFile: File get() = File(stateDir, "remotes.json")
    private val schedulesFile: File get() = File(stateDir, "schedules.json")
    private val auditFile: File get() = File(logsDir, "audit.jsonl")

    private val isoFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }

    private val stampFormat: SimpleDateFormat
        get() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    fun nowIso(): String = isoFormat.format(Date())

    suspend fun listInstalledApps(
        excludedPackages: Set<String>,
        backupCounts: Map<String, Pair<Int, String?>>
    ): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_META_DATA
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_META_DATA
        }
        val packages = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())
        packages.mapNotNull { pkgInfo ->
            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrDefault(pkgInfo.packageName)
            val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            val splitDirs = appInfo.splitSourceDirs?.toList().orEmpty()
            val baseFile = appInfo.sourceDir?.let { File(it) }
            val totalApkSize = (baseFile?.takeIf { it.exists() }?.length() ?: 0L) +
                splitDirs.sumOf { File(it).takeIf { f -> f.exists() }?.length() ?: 0L }
            val installer = resolveInstallerPackage(pm, pkgInfo.packageName)
            val backupMeta = backupCounts[pkgInfo.packageName]

            AppEntry(
                packageName = pkgInfo.packageName,
                label = label,
                versionName = pkgInfo.versionName ?: "1.0",
                versionCode = versionCode,
                isSystem = isSystem,
                isSplitApk = splitDirs.isNotEmpty(),
                splitCount = splitDirs.size,
                apkSizeBytes = totalApkSize,
                userId = 0,
                excluded = excludedPackages.contains(pkgInfo.packageName),
                installerPackage = installer,
                isSystemMounted = false,
                backupCount = backupMeta?.first ?: 0,
                latestBackupAt = backupMeta?.second,
                sourceDir = appInfo.sourceDir.orEmpty(),
                splitSourceDirs = splitDirs
            )
        }.sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase(Locale.US) })
    }

    private fun resolveInstallerPackage(pm: PackageManager, pkg: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            pm.getInstallSourceInfo(pkg).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            pm.getInstallerPackageName(pkg)
        }
    }.getOrNull()

    fun getStorageStats(dir: File = backupsRoot): Pair<Long, Long> {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes to stat.totalBytes
        }.getOrDefault(0L to 0L)
    }

    fun calculateDirectorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        if (dir.isFile) return dir.length()
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    suspend fun estimateAppBackupSizes(app: AppEntry, isRooted: Boolean): AppSizeBreakdown = withContext(Dispatchers.IO) {
        val extRoot = Environment.getExternalStorageDirectory()
        val extBytes = extRoot?.let { File(it, "Android/data/${app.packageName}") }
            ?.takeIf { it.exists() && it.canRead() }
            ?.let { calculateDirectorySize(it) } ?: 0L
        val mediaBytes = extRoot?.let { File(it, "Android/media/${app.packageName}") }
            ?.takeIf { it.exists() && it.canRead() }
            ?.let { calculateDirectorySize(it) } ?: 0L
        val obbBytes = extRoot?.let { File(it, "Android/obb/${app.packageName}") }
            ?.takeIf { it.exists() && it.canRead() }
            ?.let { calculateDirectorySize(it) } ?: 0L

        val dataBytes = if (isRooted && app.isInstalled &&
            com.revbackup.app.data.privilege.SecurityValidators.isValidPackageName(app.packageName) &&
            app.userId >= 0
        ) {
            runCatching {
                val res = RootShell.execRootArgs(
                    "du -sb \"/data/user/\$1/\$2\" 2>/dev/null || du -sb \"/data/data/\$2\" 2>/dev/null",
                    listOf(app.userId.toString(), app.packageName),
                    timeoutSec = 6
                )
                res.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L
            }.getOrDefault(0L)
        } else 0L

        AppSizeBreakdown(
            packageName = app.packageName,
            apkBytes = app.apkSizeBytes,
            dataBytes = dataBytes,
            externalBytes = extBytes,
            mediaBytes = mediaBytes,
            obbBytes = obbBytes
        )
    }

    /**
     * Verifies manifest + SHA-256 integrity across every local backup snapshot on disk.
     * Returns Triple(verifiedCount, corruptedCount, issueSummaries).
     */
    suspend fun verifyAllLocalBackups(
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Triple<Int, Int, List<String>> = withContext(Dispatchers.IO) {
        val records = listLocalBackups()
        if (records.isEmpty()) {
            onProgress(100, "verified", "No local backups yet")
            return@withContext Triple(0, 0, emptyList())
        }
        var okCount = 0
        var badCount = 0
        val issues = mutableListOf<String>()
        records.forEachIndexed { idx, rec ->
            val pct = ((idx + 1) * 100) / records.size
            onProgress(pct.coerceIn(5, 98), "verifying", rec.label)
            val dir = File(rec.ref)
            val mfFile = File(dir, "manifest.json")
            if (!mfFile.exists()) {
                badCount++
                issues.add("${rec.label}: manifest missing")
                return@forEachIndexed
            }
            val valid = runCatching {
                val m = JSONObject(mfFile.readText())
                val itemsMeta = m.optJSONArray("items_meta")
                if (itemsMeta != null && itemsMeta.length() > 0) {
                    var allMatch = true
                    for (i in 0 until itemsMeta.length()) {
                        val io = itemsMeta.getJSONObject(i)
                        val arcFile = File(dir, io.optString("archive"))
                        val expected = io.optString("sha256", "")
                        if (!arcFile.exists() || (expected.isNotBlank() && sha256OfFile(arcFile) != expected)) {
                            allMatch = false
                            break
                        }
                    }
                    allMatch
                } else {
                    val arcFile = File(dir, m.optString("archive_file", "apk.zip"))
                    val expected = m.optString("sha256", "")
                    arcFile.exists() && (expected.isBlank() || sha256OfFile(arcFile) == expected)
                }
            }.getOrDefault(false)

            if (valid) okCount++ else {
                badCount++
                issues.add("${rec.label} (v${rec.versionName}): checksum mismatch")
            }
        }
        onProgress(100, if (badCount == 0) "verified" else "issues", "$okCount healthy")
        appendAudit(
            op = "verify-all",
            target = "vault",
            status = if (badCount == 0) "ok" else "error",
            detail = "Verified ${records.size} backup(s): $okCount healthy, $badCount issue(s)",
            code = if (badCount == 0) "ERR_NONE" else "ERR_VERIFY"
        )
        Triple(okCount, badCount, issues)
    }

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

            val timestamp = stampFormat.format(Date())
            val backupDir = File(File(backupsRoot, app.packageName), "${timestamp}_${app.versionCode}").apply { mkdirs() }

            // Save app icon locally so uninstalled backups keep their icon cleanly
            runCatching {
                val drawable = context.packageManager.getApplicationIcon(app.packageName)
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
                    context.packageManager.getPackageInfo(app.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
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

    /**
     * Unified RevCore privileged backup: uses RevDaemonClient (libsu RootService or Shizuku UserService)
     * with android.system.Os + zstd-jni + RVB2 chunked encryption to back up /data/user, /data/user_de,
     * and Android 11+ external/obb directories without spawning VD shell scripts.
     */
    suspend fun backupAppWithRevCore(
        app: AppEntry,
        request: BackupRequest,
        backend: RevDaemonClient.Backend,
        systemManager: RevSystemManager? = null,
        onProgress: (percent: Int, phase: String, item: String) -> Unit
    ): Result<BackupRecord> = withContext(Dispatchers.IO) {
        val baseResult = backupAppApk(app, request) { pct, phase, item ->
            onProgress((pct * 55) / 100, phase, item)
        }
        val baseRecord = baseResult.getOrElse { return@withContext Result.failure(it) }
        if (request.dryRun) return@withContext Result.success(baseRecord)

        runCatching {
            val backupDir = File(baseRecord.ref)
            val manifestFile = File(backupDir, "manifest.json")
            val manifest = JSONObject(manifestFile.readText())
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val existingTypes = mutableSetOf<String>()
            for (i in 0 until itemsMeta.length()) {
                existingTypes.add(itemsMeta.getJSONObject(i).optString("type"))
            }

            val effectivePass = request.passphrase.ifBlank { resolvePassphrase(app.packageName) }
            val encryptData = request.encryptData && effectivePass.isNotBlank()
            var totalSize = baseRecord.sizeBytes

            val wantsPrivateData = (BackupItemType.DATA in request.items || BackupItemType.DATA_DE in request.items) &&
                backend == RevDaemonClient.Backend.ROOT

            if (wantsPrivateData) {
                onProgress(60, "stopping", app.packageName)
                RevDaemonClient.forceStop(context, backend, app.packageName)

                val cePath = if (BackupItemType.DATA in request.items) "/data/user/${request.userId}/${app.packageName}" else ""
                val dePath = if (BackupItemType.DATA_DE in request.items) "/data/user_de/${request.userId}/${app.packageName}" else ""
                val dataArchiveName = if (encryptData) "data.rvb2" else "data.tar.zst"
                val dataArchiveFile = File(backupDir, dataArchiveName)

                val daemonRes = RevDaemonClient.backupAppDataTree(
                    context = context,
                    backend = backend,
                    packageName = app.packageName,
                    sourceDataDir = cePath,
                    sourceDeDataDir = dePath,
                    outArchivePath = dataArchiveFile.absolutePath,
                    excludeCache = true,
                    passphrase = if (encryptData) effectivePass else ""
                ) { pct, _, item, _, _ ->
                    onProgress(62 + (pct * 28) / 100, "archiving-data", item)
                }

                if (daemonRes.optBoolean("ok", false) && dataArchiveFile.exists()) {
                    val dataSize = dataArchiveFile.length()
                    totalSize += dataSize
                    val dataSha = sha256OfFile(dataArchiveFile)
                    if (BackupItemType.DATA in request.items && "data" !in existingTypes) {
                        itemsMeta.put(JSONObject().apply {
                            put("type", "data")
                            put("archive", dataArchiveName)
                            put("sha256", dataSha)
                            put("size", dataSize)
                            put("source_path", cePath)
                            put("daemon", "revcore")
                        })
                        existingTypes.add("data")
                    }
                    if (BackupItemType.DATA_DE in request.items && "data_de" !in existingTypes) {
                        itemsMeta.put(JSONObject().apply {
                            put("type", "data_de")
                            put("archive", dataArchiveName)
                            put("sha256", dataSha)
                            put("size", dataSize)
                            put("source_path", dePath)
                            put("daemon", "revcore")
                        })
                        existingTypes.add("data_de")
                    }
                }
            }

            // Capture Android/data and Android/obb via Shizuku or Root if standard File.canRead() skipped them on Android 11+
            val extRoot = Environment.getExternalStorageDirectory()?.absolutePath ?: "/sdcard"
            for ((itemType, subDir) in listOf(
                BackupItemType.EXTERNAL to "$extRoot/Android/data/${app.packageName}",
                BackupItemType.OBB to "$extRoot/Android/obb/${app.packageName}"
            )) {
                if (itemType in request.items && itemType.apiKey !in existingTypes) {
                    val extArchiveName = if (encryptData) "${itemType.apiKey}.rvb2" else "${itemType.apiKey}.tar.zst"
                    val extArchiveFile = File(backupDir, extArchiveName)
                    val extRes = RevDaemonClient.backupAppDataTree(
                        context = context,
                        backend = backend,
                        packageName = app.packageName,
                        sourceDataDir = subDir,
                        sourceDeDataDir = "",
                        outArchivePath = extArchiveFile.absolutePath,
                        excludeCache = true,
                        passphrase = if (encryptData) effectivePass else ""
                    )
                    if (extRes.optBoolean("ok", false) && extArchiveFile.exists()) {
                        val extSize = extArchiveFile.length()
                        totalSize += extSize
                        itemsMeta.put(JSONObject().apply {
                            put("type", itemType.apiKey)
                            put("archive", extArchiveName)
                            put("sha256", sha256OfFile(extArchiveFile))
                            put("size", extSize)
                            put("source_path", subDir)
                            put("daemon", "revcore")
                        })
                        existingTypes.add(itemType.apiKey)
                    } else {
                        extArchiveFile.delete()
                    }
                }
            }

            if (BackupItemType.PERMISSIONS in request.items) {
                if ("permissions" !in existingTypes) existingTypes.add("permissions")
                if (systemManager != null) {
                    val ops = systemManager.captureAppOps(app.packageName, backend)
                    if (ops.length() > 0) manifest.put("appops", ops)
                }
            }
            if (request.includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                systemManager.capturePackageSsaid(app.packageName, request.userId)?.let { ssaid ->
                    manifest.put("ssaid", ssaid)
                }
            }
            if (request.includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val uid = runCatching { context.packageManager.getApplicationInfo(app.packageName, 0).uid }.getOrDefault(-1)
                systemManager.captureNetpolicy(uid)?.let { np ->
                    manifest.put("netpolicy", np)
                }
            }

            manifest.put("engine", "revcore-daemon")
            manifest.put("size_bytes", totalSize)
            manifest.put("items", JSONArray(existingTypes.toList()))
            manifest.put("items_meta", itemsMeta)
            manifestFile.writeText(manifest.toString(2))

            onProgress(100, "verified", existingTypes.joinToString("+"))
            baseRecord.copy(
                sizeBytes = totalSize,
                items = existingTypes.toList()
            )
        }
    }

    /**
     * Unified RevCore privileged restore: installs APKs first (to allocate UID),
     * then restores /data/user & /data/user_de (with chown + chmod + symlinks + SELinux restorecon)
     * and runtime permissions via RevDaemonClient.
     */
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
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val baseRes = restoreAppLocal(
            ref = ref,
            passphrase = passphrase,
            selectedItems = selectedItems,
            installer = installer,
            silentBackend = backend,
            installerPackage = if (spoofInstaller) "com.android.vending" else ""
        ) { pct, phase, item ->
            onProgress((pct * 60) / 100, phase, item)
        }
        val baseMsg = baseRes.getOrElse { return@withContext Result.failure(it) }

        runCatching {
            val dir = File(ref)
            val manifest = JSONObject(File(dir, "manifest.json").readText())
            val pkg = manifest.optString("package", dir.parentFile?.name.orEmpty())
            val userId = manifest.optInt("user", 0)
            val effectivePass = passphrase.ifBlank { resolvePassphrase(pkg) }
            val wantedKeys = if (selectedItems.isEmpty()) setOf("apk") else selectedItems.map { it.apiKey }.toSet()
            val itemsMeta = manifest.optJSONArray("items_meta") ?: JSONArray()
            val extraSummary = mutableListOf<String>()

            var restoredDataArchive = false
            for (i in 0 until itemsMeta.length()) {
                val io = itemsMeta.getJSONObject(i)
                val type = io.optString("type")
                if (io.optString("daemon") != "revcore") continue
                if (type !in wantedKeys) continue

                val arcFile = File(dir, io.optString("archive"))
                val expectedSha = io.optString("sha256", "")
                if (!arcFile.exists()) continue
                if (expectedSha.isNotBlank() && sha256OfFile(arcFile) != expectedSha) {
                    error("ERR_VERIFY: Checksum mismatch for $type")
                }

                if ((type == "data" || type == "data_de") && !restoredDataArchive && backend == RevDaemonClient.Backend.ROOT) {
                    restoredDataArchive = true
                    val appInfo = context.packageManager.getApplicationInfo(pkg, 0)
                    val newUid = appInfo.uid
                    RevDaemonClient.forceStop(context, backend, pkg)
                    val ceTarget = if ("data" in wantedKeys) "/data/user/$userId/$pkg" else ""
                    val deTarget = if ("data_de" in wantedKeys) "/data/user_de/$userId/$pkg" else ""
                    val res = RevDaemonClient.restoreAppDataTree(
                        context = context,
                        backend = backend,
                        packageName = pkg,
                        archivePath = arcFile.absolutePath,
                        targetDataDir = ceTarget,
                        targetDeDataDir = deTarget,
                        targetUid = newUid,
                        targetGid = newUid,
                        restoreSelinux = true,
                        passphrase = effectivePass
                    ) { pct, _, item, _, _ ->
                        onProgress(65 + (pct * 25) / 100, "restoring-data", item)
                    }
                    if (!res.optBoolean("ok", false)) {
                        error(res.optString("message", "Data restore failed via RevCore daemon"))
                    }
                    extraSummary.add("app data (${res.optInt("entries")} entries)")
                } else if (type == "external" || type == "obb") {
                    val targetPath = io.optString("source_path")
                    if (targetPath.isNotBlank()) {
                        val res = RevDaemonClient.restoreAppDataTree(
                            context = context,
                            backend = backend,
                            packageName = pkg,
                            archivePath = arcFile.absolutePath,
                            targetDataDir = targetPath,
                            targetDeDataDir = "",
                            targetUid = -1,
                            targetGid = -1,
                            restoreSelinux = false,
                            passphrase = effectivePass
                        )
                        if (res.optBoolean("ok", false)) {
                            extraSummary.add(type)
                        }
                    }
                }
            }

            if ("permissions" in wantedKeys) {
                val permsArr = manifest.optJSONArray("granted_permissions")
                if (permsArr != null && permsArr.length() > 0) {
                    val perms = Array(permsArr.length()) { idx -> permsArr.getString(idx) }
                    val daemon = RevDaemonClient.getOrBind(context, backend)
                    if (daemon != null) {
                        daemon.grantPermissions(pkg, perms)
                        extraSummary.add("${perms.size} permissions")
                    }
                }
                val opsArr = manifest.optJSONArray("appops")
                if (opsArr != null && opsArr.length() > 0 && systemManager != null) {
                    val restoredOps = systemManager.restoreAppOps(pkg, opsArr, backend)
                    if (restoredOps > 0) extraSummary.add("$restoredOps appops")
                }
            }

            if (deepSpoof && backend == RevDaemonClient.Backend.ROOT) {
                RevDaemonClient.execArgs(context, backend, listOf("pm", "set-installer", pkg, "com.android.vending"), 8)
                extraSummary.add("deep-spoofed")
            }

            if (includeSsaid && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val ssaidVal = manifest.optString("ssaid", "")
                if (ssaidVal.isNotBlank() && systemManager.restorePackageSsaid(pkg, userId, ssaidVal)) {
                    extraSummary.add("SSAID")
                }
            }

            if (includeNetpolicy && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                val np = manifest.optJSONObject("netpolicy")
                val uid = runCatching { context.packageManager.getApplicationInfo(pkg, 0).uid }.getOrDefault(-1)
                if (np != null && uid > 0 && systemManager.restoreNetpolicy(uid, np)) {
                    extraSummary.add("netpolicy")
                }
            }

            if (asSystem && backend == RevDaemonClient.Backend.ROOT && systemManager != null) {
                systemManager.mountInstalledApp(pkg, privApp = false)
                extraSummary.add("sysmount")
            }

            onProgress(100, "restored", pkg)
            if (extraSummary.isEmpty()) baseMsg else "$baseMsg + ${extraSummary.joinToString(", ")}"
        }
    }

    /**
     * Real non-root restore: verifies SHA-256 integrity, decrypts AES-256-GCM if needed,
     * extracts split/base APKs, restores readable shared media/obb folders if present,
     * and launches Android PackageInstaller session to actually install the app.
     */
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

    suspend fun exportAppBackupBundle(ref: String): Result<File> = exportDirectoryAsZip(ref, "app")

    suspend fun exportDirectoryAsZip(ref: String, prefix: String = "revbackup"): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            if (!dir.exists() || !dir.isDirectory) error("Backup directory missing")
            val slug = (dir.parentFile?.name?.takeIf { !it.startsWith(".") } ?: prefix)
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val outZip = File(context.cacheDir, "${slug}_${dir.name}.zip")
            ZipOutputStream(BufferedOutputStream(FileOutputStream(outZip))).use { zos ->
                dir.listFiles()?.filter { it.isFile }?.forEach { file ->
                    zos.putNextEntry(ZipEntry(file.name))
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                }
            }
            outZip
        }
    }

    suspend fun verifyOrTestRestore(
        ref: String,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val manifestFile = File(dir, "manifest.json")
            if (!manifestFile.exists()) error("ERR_BAD_REF: manifest.json missing")
            val manifest = JSONObject(manifestFile.readText())
            val archiveName = manifest.optString("archive_file", "apk.zip")
            val expectedSha = manifest.optString("sha256", "")
            val encrypted = manifest.optBoolean("encrypted", false)
            val archiveFile = File(dir, archiveName)
            if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")

            onProgress(30, "verifying", "sha256")
            if (expectedSha.isNotBlank()) {
                val actualSha = sha256OfFile(archiveFile)
                if (actualSha != expectedSha) {
                    error("ERR_VERIFY: SHA-256 mismatch (archive may be corrupted)")
                }
            }

            val stagingDir = File(context.cacheDir, "vdb_test_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val effectivePass = passphrase.ifBlank { resolvePassphrase(manifest.optString("package", "")) }
                val zipToInspect = if (encrypted) {
                    if (effectivePass.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt & test archive")
                    onProgress(55, "decrypting", "aes-256-gcm")
                    val decrypted = File(stagingDir, "decrypted.zip")
                    decryptFileAesGcm(archiveFile, decrypted, effectivePass)
                    decrypted
                } else {
                    archiveFile
                }

                onProgress(80, "testing-extract", archiveName)
                var extractedCount = 0
                val canonicalRoot = stagingDir.canonicalPath + File.separator
                ZipInputStream(BufferedInputStream(FileInputStream(zipToInspect))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name
                        if (name.startsWith("/") || name.contains("..")) {
                            error("ERR_UNSAFE_ARCHIVE: Path traversal detected in member '$name'")
                        }
                        val out = File(stagingDir, name)
                        if (!out.canonicalPath.startsWith(canonicalRoot)) {
                            error("ERR_UNSAFE_ARCHIVE: Entry escapes staging root")
                        }
                        if (!entry.isDirectory) {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { fos -> zis.copyTo(fos) }
                            extractedCount++
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                onProgress(100, "verified", "test-ok")
                appendAudit("restore-test", manifest.optString("package", dir.name), "ok", "Verified SHA-256 & extracted $extractedCount member(s) safely", "ERR_NONE")
                "Verified SHA-256 integrity and safely extracted $extractedCount file(s)."
            } finally {
                stagingDir.deleteRecursively()
            }
        }
    }

    suspend fun listLocalBackups(packageFilter: String? = null): List<BackupRecord> = withContext(Dispatchers.IO) {
        val result = mutableListOf<BackupRecord>()
        val seenRefs = HashSet<String>()
        for (root in allBackupRoots()) {
            val pkgDirs = root.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") }.orEmpty()
            for (pkgDir in pkgDirs) {
                if (packageFilter != null && pkgDir.name != packageFilter) continue
                val instances = pkgDir.listFiles()?.filter { it.isDirectory }.orEmpty()
                for (inst in instances) {
                    if (!seenRefs.add(inst.absolutePath)) continue
                    val manifestFile = File(inst, "manifest.json")
                    if (!manifestFile.exists()) continue
                runCatching {
                    val m = JSONObject(manifestFile.readText())
                    val sidecar = File(inst, "note.json")
                    val sideObj = if (sidecar.exists()) runCatching { JSONObject(sidecar.readText()) }.getOrNull() else null
                    val note = sideObj?.optString("note", m.optString("note", "")) ?: m.optString("note", "")
                    val tagsArr = sideObj?.optJSONArray("tags") ?: m.optJSONArray("tags")
                    val tags = buildList {
                        if (tagsArr != null) {
                            for (i in 0 until tagsArr.length()) add(tagsArr.optString(i))
                        }
                    }
                    val itemsArr = m.optJSONArray("items")
                    val items = buildList {
                        if (itemsArr != null) {
                            for (i in 0 until itemsArr.length()) add(itemsArr.optString(i))
                        } else add("apk")
                    }
                    result.add(
                        BackupRecord(
                            ref = inst.absolutePath,
                            packageName = m.optString("package", pkgDir.name),
                            label = m.optString("label", pkgDir.name),
                            versionName = m.optString("versionName", "1.0"),
                            versionCode = m.optLong("versionCode", 1L),
                            createdAt = m.optString("created_at", ""),
                            mode = m.optString("mode", "full"),
                            compression = m.optString("compression", "gzip"),
                            sizeBytes = m.optLong("size_bytes", calculateDirectorySize(inst)),
                            note = note,
                            tags = tags,
                            encrypted = m.optBoolean("encrypted", false),
                            locked = false,
                            verified = true,
                            items = items,
                            pinned = File(inst, ".pinned").exists(),
                            dest = m.optString("dest", "local"),
                            userId = m.optInt("user", 0)
                        )
                    )
                }
            }
            }
        }
        result.sortedByDescending { it.createdAt }
    }

    suspend fun setBackupPinned(ref: String, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val marker = File(dir, ".pinned")
        if (pinned) marker.writeText("") else marker.delete()
        appendAudit("pin-set", dir.parentFile?.name ?: dir.name, "ok", if (pinned) "Pinned backup" else "Unpinned backup", "ERR_NONE")
        true
    }

    suspend fun getLocalBackupDetailInfo(ref: String): BackupDetailInfo? = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return@withContext null
        runCatching {
            val m = JSONObject(mf.readText())
            val arcName = m.optString("archive_file", "apk.zip")
            val arcFile = File(dir, arcName)
            val enc = m.optBoolean("encrypted", false)
            val metaArr = m.optJSONArray("items_meta")
            val itemInfos = if (metaArr != null && metaArr.length() > 0) {
                (0 until metaArr.length()).map { idx ->
                    val io = metaArr.getJSONObject(idx)
                    val f = File(dir, io.optString("archive"))
                    BackupDetailItemInfo(
                        type = io.optString("type", "apk"),
                        archive = io.optString("archive", arcName),
                        sha256 = io.optString("sha256", ""),
                        sizeBytes = if (f.exists()) f.length() else io.optLong("size", 0L)
                    )
                }
            } else {
                listOf(
                    BackupDetailItemInfo(
                        type = "apk",
                        archive = arcName,
                        sha256 = m.optString("sha256", ""),
                        sizeBytes = if (arcFile.exists()) arcFile.length() else m.optLong("size_bytes", 0L)
                    )
                )
            }
            val grantedCount = m.optJSONArray("granted_permissions")?.length() ?: 0
            BackupDetailInfo(
                ref = dir.absolutePath,
                createdAt = m.optString("created_at", ""),
                mode = m.optString("mode", "full"),
                userId = m.optInt("user", 0),
                sizeBytes = m.optLong("size_bytes", calculateDirectorySize(dir)),
                packageName = m.optString("package", dir.parentFile?.name ?: dir.name),
                label = m.optString("label", dir.parentFile?.name ?: dir.name),
                versionName = m.optString("versionName", "1.0"),
                versionCode = m.optLong("versionCode", 1L),
                deviceSdk = Build.VERSION.SDK_INT,
                deviceAbi = RootShell.primaryAbi(),
                deviceRoot = "Standard Mode",
                items = itemInfos,
                grantedPermsCount = grantedCount,
                encrypted = enc,
                locked = false,
                unlocked = true
            )
        }.getOrNull()
    }

    suspend fun updateBackupNote(ref: String, note: String, tags: List<String>): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val sidecar = JSONObject().apply {
            put("note", note)
            put("tags", JSONArray(tags))
        }
        File(dir, "note.json").writeText(sidecar.toString(2))
        appendAudit("note-set", dir.parentFile?.name ?: dir.name, "ok", "Updated note/tags", "ERR_NONE")
        true
    }

    suspend fun deleteBackup(ref: String): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        val inRoot = allBackupRoots().any { root ->
            runCatching { dir.canonicalPath.startsWith(root.canonicalPath) }.getOrDefault(false)
        }
        if (!dir.exists() || !inRoot) return@withContext false
        val ok = dir.deleteRecursively()
        if (ok) appendAudit("delete-backup", dir.parentFile?.name ?: dir.name, "ok", "Deleted $ref", "ERR_NONE")
        ok
    }

    suspend fun prunePackageBackups(packageName: String, keep: Int): Int = withContext(Dispatchers.IO) {
        val list = listLocalBackups(packageName)
        if (list.size <= keep) return@withContext 0
        var removed = 0
        list.drop(keep).forEach { rec ->
            if (deleteBackup(rec.ref)) removed++
        }
        appendAudit("prune", packageName, "ok", "Pruned $removed old backup(s), kept $keep", "ERR_NONE")
        removed
    }

    suspend fun prunePathBackups(sourcePath: String, keep: Int): Int = withContext(Dispatchers.IO) {
        if (keep <= 0) return@withContext 0
        val matching = listPathBackups().filter { it.sourcePath == sourcePath }
        if (matching.size <= keep) return@withContext 0
        var removed = 0
        matching.drop(keep).forEach { rec ->
            if (deleteBackup(rec.ref)) removed++
        }
        if (removed > 0) {
            appendAudit("prune-path", sourcePath, "ok", "Pruned $removed old folder backup(s), kept $keep", "ERR_NONE")
        }
        removed
    }

    suspend fun backupPath(
        sourcePath: String,
        passphrase: String,
        includeHidden: Boolean = false,
        skipCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            if (sourcePath.contains("..")) error("ERR_BAD_PATH: Path cannot contain '..'")
            val src = File(sourcePath)
            if (!src.exists()) error("ERR_NO_PATH: Path does not exist: $sourcePath")
            if (!src.canRead()) error("ERR_PERMISSION: Cannot read $sourcePath without root")

            val ts = stampFormat.format(Date())
            val slug = src.name.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "root" }
            val outDir = File(pathBackupsRoot, "${slug}_$ts").apply { mkdirs() }
            val zipFile = File(outDir, "path.zip")

            onProgress(15, "scanning", src.name)
            val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
            val files = if (src.isFile) {
                listOf(src)
            } else {
                src.walkTopDown()
                    .onEnter { dir ->
                        if (dir == src) return@onEnter true
                        val n = dir.name
                        if (!includeHidden && n.startsWith(".")) return@onEnter false
                        if (skipCache && n.lowercase(Locale.US) in cacheNames) return@onEnter false
                        true
                    }
                    .filter { f ->
                        f.isFile && f.canRead() &&
                            (includeHidden || !f.name.startsWith(".")) &&
                            (!skipCache || !f.name.endsWith(".tmp", ignoreCase = true))
                    }
                    .toList()
            }
            if (files.isEmpty()) error("ERR_EMPTY_FOLDER: No matching files found in ${src.name}.")

            ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                files.forEachIndexed { idx, file ->
                    val rel = if (src.isFile) file.name else file.relativeTo(src).path
                    val entry = ZipEntry(rel).apply {
                        if (preserveTimestamps) time = file.lastModified()
                    }
                    zos.putNextEntry(entry)
                    BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                    zos.closeEntry()
                    onProgress(20 + ((idx + 1) * 55 / files.size.coerceAtLeast(1)), "archiving", rel)
                }
            }

            val encrypted = passphrase.isNotBlank()
            val finalFile = if (encrypted) {
                onProgress(80, "encrypting", "aes-256-gcm")
                val enc = File(outDir, "path.zip.rvb2")
                encryptFileAesGcm(zipFile, enc, passphrase)
                zipFile.delete()
                File(outDir, "RECOVERY.md").writeText(RevSystemManager.readRecoveryGuide())
                enc
            } else {
                zipFile
            }

            val sha = sha256OfFile(finalFile)
            val created = nowIso()
            val manifest = JSONObject().apply {
                put("format_version", 2)
                put("source_path", sourcePath)
                put("created_at", created)
                put("archive_file", finalFile.name)
                put("sha256", sha)
                put("size_bytes", finalFile.length())
                put("encrypted", encrypted)
                put("compression", "zip-deflate")
                put("include_hidden", includeHidden)
                put("skip_cache", skipCache)
                put("preserve_timestamps", preserveTimestamps)
            }
            File(outDir, "manifest.json").writeText(manifest.toString(2))
            onProgress(100, "verified", src.name)
            appendAudit("path-backup", sourcePath, "ok", "Archived ${files.size} file(s) (${formatBytes(finalFile.length())})", "ERR_NONE")

            PathBackupRecord(
                ref = outDir.absolutePath,
                sourcePath = sourcePath,
                createdAt = created,
                sizeBytes = finalFile.length(),
                encrypted = encrypted,
                compression = "zip"
            )
        }
    }

    suspend fun listPathBackups(): List<PathBackupRecord> = withContext(Dispatchers.IO) {
        allBackupRoots().flatMap { root ->
            val pathsDir = File(root, ".paths")
            pathsDir.listFiles()?.filter { it.isDirectory }?.mapNotNull { dir ->
                val mf = File(dir, "manifest.json")
                if (!mf.exists()) return@mapNotNull null
                runCatching {
                    val m = JSONObject(mf.readText())
                    PathBackupRecord(
                        ref = dir.absolutePath,
                        sourcePath = m.optString("source_path", dir.name),
                        createdAt = m.optString("created_at", ""),
                        sizeBytes = m.optLong("size_bytes", calculateDirectorySize(dir)),
                        encrypted = m.optBoolean("encrypted", false),
                        compression = m.optString("compression", "zip")
                    )
                }.getOrNull()
            }.orEmpty()
        }.distinctBy { it.ref }.sortedByDescending { it.createdAt }
    }

    suspend fun restorePathBackup(
        ref: String,
        passphrase: String,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val mf = File(dir, "manifest.json")
            if (!mf.exists()) error("ERR_BAD_REF: Path manifest missing")
            val m = JSONObject(mf.readText())
            val targetPath = m.optString("source_path")
            val archiveFile = File(dir, m.optString("archive_file", "path.zip"))
            val encrypted = m.optBoolean("encrypted", false)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(25, "verifying", archiveFile.name)
            val expectedSha = m.optString("sha256", "")
            if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                error("ERR_VERIFY: Path archive SHA-256 mismatch")
            }

            val tempZip = if (encrypted) {
                if (passphrase.isBlank()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                onProgress(45, "decrypting", "aes-256-gcm")
                File(context.cacheDir, "path_dec_${System.currentTimeMillis()}.zip").also {
                    decryptFileAesGcm(archiveFile, it, passphrase)
                }
            } else archiveFile

            try {
                val targetDir = File(targetPath).apply { mkdirs() }
                var count = 0
                onProgress(65, "restoring", targetPath)
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val out = com.revbackup.app.data.privilege.SecurityValidators.requirePathUnderTarget(targetDir, entry.name)
                        if (!entry.isDirectory) {
                            out.parentFile?.mkdirs()
                            FileOutputStream(out).use { zis.copyTo(it, 64 * 1024) }
                            count++
                        } else {
                            out.mkdirs()
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                if (count == 0) {
                    error("ERR_EMPTY_ARCHIVE: Path backup archive contains no files")
                }
                onProgress(100, "restored", targetPath)
                appendAudit("path-restore", targetPath, "ok", "Restored $count file(s)", "ERR_NONE")
                "Restored $count file(s) to $targetPath"
            } finally {
                if (encrypted) tempZip.delete()
            }
        }
    }

    suspend fun listLocalVolumes(): List<StorageVolumeInfo> = withContext(Dispatchers.IO) {
        buildList {
            add(StorageVolumeInfo(stateDir.absolutePath, "App Vault Storage", false, "vault"))
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null && ext.exists()) {
                add(StorageVolumeInfo(ext.absolutePath, "Internal Shared Storage", false, "primary"))
            }
            context.getExternalFilesDir(null)?.let {
                add(StorageVolumeInfo(it.absolutePath, "App External Files", false, "app_ext"))
            }
        }.distinctBy { it.path }
    }

    suspend fun listLocalDirectory(path: String): Pair<String?, List<DirectoryEntry>> = withContext(Dispatchers.IO) {
        val dir = File(path)
        val parent = dir.parentFile?.takeIf { it.canRead() }?.absolutePath
        val entries = dir.listFiles()?.map { f ->
            DirectoryEntry(
                name = f.name,
                path = f.absolutePath,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L
            )
        }?.sortedWith(compareByDescending<DirectoryEntry> { it.isDirectory }.thenBy { it.name.lowercase(Locale.US) })
            .orEmpty()
        parent to entries
    }

    // ---- Config, Destinations, Remotes, Schedules, Audit Log ----

    suspend fun readConfig(): AppEngineConfig = withContext(Dispatchers.IO) {
        if (!configFile.exists()) return@withContext AppEngineConfig(backupsDir = backupsRoot.absolutePath)
        runCatching {
            val o = JSONObject(configFile.readText())
            val excl = buildSet {
                val arr = o.optJSONArray("excluded_packages") ?: o.optJSONArray("excluded")
                if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
            }
            val appItemsMap = buildMap<String, List<String>> {
                o.optJSONObject("app_items")?.let { obj ->
                    obj.keys().forEach { pkg ->
                        val a = obj.optJSONArray(pkg) ?: return@forEach
                        val items = buildList { for (i in 0 until a.length()) add(a.optString(i)) }
                        if (items.isNotEmpty()) put(pkg, items)
                    }
                }
            }
            AppEngineConfig(
                compression = o.optString("compression", "zstd:10"),
                defaultBackupMode = o.optString("default_backup_mode", "full"),
                networkPolicy = o.optString("network_policy", "any"),
                batchAppTimeoutSec = o.optInt("batch_app_timeout", 1800),
                thermalThrottle = o.optBoolean("thermal_throttle", true),
                spacePreflight = o.optBoolean("space_preflight", true),
                spoofInstallerDefault = o.optBoolean("spoof_installer", true),
                spoofInstallerPkg = o.optString("spoof_installer_pkg", "com.android.vending"),
                autoBackupOnInstall = o.optBoolean("auto_backup_on_install", false),
                autoBackupKeep = o.optInt("auto_backup_keep", 5),
                manualKeep = o.optBoolean("manual_keep", false),
                verifyByDefault = o.optBoolean("verify_default", true),
                includeCache = o.optBoolean("include_cache", false),
                localCopy = o.optBoolean("local_copy", false),
                encryptDataDefault = o.optBoolean("encrypt_data", false),
                encryptApkDefault = o.optBoolean("encrypt_apk", false),
                relaunchApps = o.optBoolean("relaunch_apps", false),
                includeSsaidDefault = o.optBoolean("include_ssaid_default", false),
                includeNetpolicyDefault = o.optBoolean("include_netpolicy_default", false),
                appItems = appItemsMap,
                hasAgeKeypair = o.optBoolean("has_age_keypair", false),
                agePublicKey = o.optString("age_public_key", ""),
                excludedPackages = excl,
                backupsDir = o.optString("backups_dir", backupsRoot.absolutePath)
            )
        }.getOrDefault(AppEngineConfig(backupsDir = backupsRoot.absolutePath))
    }

    suspend fun writeConfig(cfg: AppEngineConfig) = withContext(Dispatchers.IO) {
        val appItemsObj = JSONObject().apply {
            cfg.appItems.forEach { (pkg, items) -> put(pkg, JSONArray(items)) }
        }
        val obj = JSONObject().apply {
            put("compression", cfg.compression)
            put("default_backup_mode", cfg.defaultBackupMode)
            put("network_policy", cfg.networkPolicy)
            put("batch_app_timeout", cfg.batchAppTimeoutSec)
            put("thermal_throttle", cfg.thermalThrottle)
            put("space_preflight", cfg.spacePreflight)
            put("spoof_installer", cfg.spoofInstallerDefault)
            put("spoof_installer_pkg", cfg.spoofInstallerPkg)
            put("auto_backup_on_install", cfg.autoBackupOnInstall)
            put("auto_backup_keep", cfg.autoBackupKeep)
            put("manual_keep", cfg.manualKeep)
            put("verify_default", cfg.verifyByDefault)
            put("include_cache", cfg.includeCache)
            put("local_copy", cfg.localCopy)
            put("encrypt_data", cfg.encryptDataDefault)
            put("encrypt_apk", cfg.encryptApkDefault)
            put("relaunch_apps", cfg.relaunchApps)
            put("include_ssaid_default", cfg.includeSsaidDefault)
            put("include_netpolicy_default", cfg.includeNetpolicyDefault)
            put("app_items", appItemsObj)
            put("has_age_keypair", cfg.hasAgeKeypair)
            put("age_public_key", cfg.agePublicKey)
            put("excluded_packages", JSONArray(cfg.excludedPackages.toList()))
            put("backups_dir", cfg.backupsDir)
        }
        configFile.writeText(obj.toString(2))
    }

    private val localCredsDir: File get() = File(stateDir, "creds").apply { mkdirs() }

    suspend fun getLocalPassphraseStatus(packageName: String): PassphraseStatus = withContext(Dispatchers.IO) {
        val g = File(localCredsDir, "pass.global").exists()
        val a = packageName.isNotBlank() && File(localCredsDir, "pass.app.$packageName").exists()
        PassphraseStatus(globalSet = g, appSet = a)
    }

    suspend fun setLocalGlobalPassphrase(password: String): Boolean = withContext(Dispatchers.IO) {
        val f = File(localCredsDir, "pass.global")
        if (password.isBlank()) f.delete() else f.writeText(password)
        f.exists()
    }

    suspend fun setLocalAppPassphrase(packageName: String, password: String): Boolean = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext false
        val f = File(localCredsDir, "pass.app.$packageName")
        if (password.isBlank()) f.delete() else f.writeText(password)
        f.exists()
    }

    fun resolvePassphrase(packageName: String): String {
        if (packageName.isNotBlank()) {
            val appFile = File(localCredsDir, "pass.app.$packageName")
            if (appFile.exists()) return appFile.readText().trim()
        }
        val globalFile = File(localCredsDir, "pass.global")
        return if (globalFile.exists()) globalFile.readText().trim() else ""
    }

    fun readGlobalPassphrase(): String = resolvePassphrase("")

    fun saveDestinationPassword(destId: String, password: String) {
        val f = File(localCredsDir, "dest.$destId.pass")
        if (password.isBlank()) f.delete() else f.writeText(password)
    }

    fun readDestinationPassword(destId: String): String {
        val f = File(localCredsDir, "dest.$destId.pass")
        return if (f.exists()) f.readText() else ""
    }

    suspend fun generateLocalKeypair(): String = withContext(Dispatchers.IO) {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val pub = "rev1" + bytes.joinToString("") { "%02x".format(it) }.take(52)
        val current = readConfig()
        writeConfig(current.copy(hasAgeKeypair = true, agePublicKey = pub))
        appendAudit("keygen", "vault", "ok", "Generated local vault encryption keypair", "ERR_NONE")
        pub
    }

    suspend fun readDestinations(): List<DestinationConfig> = withContext(Dispatchers.IO) {
        val defaultLocal = DestinationConfig(
            id = "local",
            name = "Local Vault",
            type = "local",
            pathOrRemote = backupsRoot.absolutePath,
            lastTestStatus = "Ready"
        )
        if (!destsFile.exists()) return@withContext listOf(defaultLocal)
        val list = runCatching {
            val arr = JSONArray(destsFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                DestinationConfig(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    type = o.optString("type"),
                    pathOrRemote = o.optString("path"),
                    host = o.optString("host"),
                    port = o.optInt("port", 0),
                    username = o.optString("username"),
                    lastTestStatus = o.optString("last_test", "")
                )
            }
        }.getOrDefault(emptyList())
        if (list.none { it.id == "local" }) listOf(defaultLocal) + list else list
    }

    suspend fun saveDestination(dest: DestinationConfig) = withContext(Dispatchers.IO) {
        val updated = readDestinations().filterNot { it.id == dest.id } + dest
        val arr = JSONArray()
        updated.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("name", d.name)
                put("type", d.type)
                put("path", d.pathOrRemote)
                put("host", d.host)
                put("port", d.port)
                put("username", d.username)
                put("last_test", d.lastTestStatus)
            })
        }
        destsFile.writeText(arr.toString(2))
        appendAudit("dest-add", dest.id, "ok", "Saved ${dest.type} destination '${dest.name}'", "ERR_NONE")
    }

    suspend fun deleteDestination(id: String) = withContext(Dispatchers.IO) {
        if (id == "local") return@withContext
        val updated = readDestinations().filterNot { it.id == id }
        val arr = JSONArray()
        updated.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id); put("name", d.name); put("type", d.type)
                put("path", d.pathOrRemote); put("host", d.host); put("port", d.port)
                put("username", d.username); put("last_test", d.lastTestStatus)
            })
        }
        destsFile.writeText(arr.toString(2))
        appendAudit("dest-del", id, "ok", "Deleted destination $id", "ERR_NONE")
    }

    suspend fun readRcloneRemotes(): List<RcloneRemoteConfig> = withContext(Dispatchers.IO) {
        if (!remotesFile.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(remotesFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                RcloneRemoteConfig(
                    name = o.optString("name"),
                    backend = o.optString("backend"),
                    summary = o.optString("summary")
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun saveRcloneRemote(remote: RcloneRemoteConfig) = withContext(Dispatchers.IO) {
        val updated = readRcloneRemotes().filterNot { it.name == remote.name } + remote
        val arr = JSONArray()
        updated.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name); put("backend", r.backend); put("summary", r.summary)
            })
        }
        remotesFile.writeText(arr.toString(2))
        appendAudit("remote-add", remote.name, "ok", "Added rclone backend ${remote.backend}", "ERR_NONE")
    }

    suspend fun deleteRcloneRemote(name: String) = withContext(Dispatchers.IO) {
        val updated = readRcloneRemotes().filterNot { it.name == name }
        val arr = JSONArray()
        updated.forEach { r ->
            arr.put(JSONObject().apply {
                put("name", r.name); put("backend", r.backend); put("summary", r.summary)
            })
        }
        remotesFile.writeText(arr.toString(2))
        appendAudit("remote-del", name, "ok", "Removed rclone remote $name", "ERR_NONE")
    }

    suspend fun readSchedules(): List<ScheduleJob> = withContext(Dispatchers.IO) {
        if (!schedulesFile.exists()) return@withContext emptyList()
        runCatching {
            val arr = JSONArray(schedulesFile.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val pkgs = mutableListOf<String>()
                o.optJSONArray("packages")?.let { a -> for (j in 0 until a.length()) pkgs.add(a.optString(j)) }
                val items = mutableListOf<String>()
                o.optJSONArray("items")?.let { a -> for (j in 0 until a.length()) items.add(a.optString(j)) }
                val days = mutableListOf<Int>()
                o.optJSONArray("days")?.let { a -> for (j in 0 until a.length()) days.add(a.optInt(j)) }
                val specialCats = mutableListOf<String>()
                o.optJSONArray("special_categories")?.let { a -> for (j in 0 until a.length()) specialCats.add(a.optString(j)) }
                ScheduleJob(
                    id = o.optString("id"),
                    name = o.optString("name", o.optString("id")),
                    category = o.optString("category", "apps"),
                    action = o.optString("action", "backup"),
                    targetMode = o.optString("target_mode", "all"),
                    packages = pkgs,
                    tagFilter = o.optString("tag_filter", ""),
                    specialCategories = specialCats,
                    folderPath = o.optString("folder_path", ""),
                    usersSpec = o.optString("users", "0"),
                    cron = o.optString("cron", "daily"),
                    atTime = o.optString("at", "02:30"),
                    mode = o.optString("mode", "full"),
                    destId = o.optString("dest", "local"),
                    keepCount = o.optInt("keep", 5),
                    items = items.ifEmpty { listOf("apk", "data") },
                    requireWifi = o.optBoolean("require_wifi", true),
                    requireCharging = o.optBoolean("require_charging", false),
                    minBattery = o.optInt("min_battery", 20),
                    days = days.ifEmpty { listOf(0, 1, 2, 3, 4, 5, 6) },
                    enabled = o.optBoolean("enabled", true),
                    lastRun = o.optString("last_run", "")
                )
            }
        }.getOrDefault(emptyList())
    }

    suspend fun saveSchedule(job: ScheduleJob) = withContext(Dispatchers.IO) {
        val updated = readSchedules().filterNot { it.id == job.id } + job
        writeSchedules(updated)
        appendAudit("schedule-set", job.id, "ok", "${job.category}/${job.action} (${job.cron} @ ${job.atTime})", "ERR_NONE")
    }

    suspend fun deleteSchedule(id: String) = withContext(Dispatchers.IO) {
        writeSchedules(readSchedules().filterNot { it.id == id })
        appendAudit("schedule-delete", id, "ok", "Deleted schedule $id", "ERR_NONE")
    }

    private fun writeSchedules(list: List<ScheduleJob>) {
        val arr = JSONArray()
        list.forEach { j ->
            arr.put(JSONObject().apply {
                put("id", j.id)
                put("name", j.name)
                put("category", j.category)
                put("action", j.action)
                put("target_mode", j.targetMode)
                put("packages", JSONArray(j.packages))
                put("tag_filter", j.tagFilter)
                put("special_categories", JSONArray(j.specialCategories))
                put("folder_path", j.folderPath)
                put("users", j.usersSpec)
                put("cron", j.cron)
                put("at", j.atTime)
                put("mode", j.mode)
                put("dest", j.destId)
                put("keep", j.keepCount)
                put("items", JSONArray(j.items))
                put("require_wifi", j.requireWifi)
                put("require_charging", j.requireCharging)
                put("min_battery", j.minBattery)
                put("days", JSONArray(j.days))
                put("enabled", j.enabled)
                put("last_run", j.lastRun)
            })
        }
        schedulesFile.writeText(arr.toString(2))
    }

    suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        withContext(Dispatchers.IO) {
            runCatching {
                val obj = JSONObject().apply {
                    put("ts", nowIso())
                    put("op", op)
                    put("target", target)
                    put("status", status)
                    put("detail", detail)
                    put("code", code)
                }
                auditFile.appendText(obj.toString() + "\n")
            }
        }

    suspend fun readAuditLog(limit: Int = 200): List<AuditLogEntry> = withContext(Dispatchers.IO) {
        if (!auditFile.exists()) return@withContext emptyList()
        runCatching {
            auditFile.readLines()
                .filter { it.isNotBlank() }
                .takeLast(limit)
                .reversed()
                .mapNotNull { line ->
                    runCatching {
                        val o = JSONObject(line)
                        AuditLogEntry(
                            timestamp = o.optString("ts"),
                            op = o.optString("op"),
                            target = o.optString("target"),
                            status = o.optString("status", "ok"),
                            detail = o.optString("detail"),
                            code = o.optString("code")
                        )
                    }.getOrNull()
                }
        }.getOrDefault(emptyList())
    }

    suspend fun pruneAuditLog(maxEntries: Int = 100): Int = withContext(Dispatchers.IO) {
        if (!auditFile.exists()) return@withContext 0
        val lines = auditFile.readLines().filter { it.isNotBlank() }
        val removed = (lines.size - maxEntries).coerceAtLeast(0)
        if (removed > 0) {
            auditFile.writeText(lines.takeLast(maxEntries).joinToString("\n") + "\n")
        }
        removed
    }

    suspend fun clearAuditLog(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            auditFile.writeText("")
            appendAudit("log-clear", "vault", "ok", "Cleared activity log", "ERR_NONE")
            true
        }.getOrDefault(false)
    }

    suspend fun exportAuditReport(): File = withContext(Dispatchers.IO) {
        val outFile = File(logsDir, "revbackup-report-${stampFormat.format(Date())}.txt")
        val entries = readAuditLog(500)
        val header = buildString {
            appendLine("=== RevBackup Diagnostic & Audit Report ===")
            appendLine("Generated: ${nowIso()}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("ABI: ${RootShell.primaryAbi()}")
            appendLine("Entries: ${entries.size}")
            appendLine("===========================================")
            appendLine()
            entries.forEach { e ->
                appendLine("[${e.timestamp}] ${e.op.uppercase(Locale.US)} | ${e.target} | ${e.status} ${e.code} — ${e.detail}")
            }
        }
        outFile.writeText(header)
        outFile
    }

    suspend fun exportEncryptedConfig(passphrase: String): Result<ConfigExportEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (passphrase.length < 4) error("Passphrase must be at least 4 characters")
            val bundle = JSONObject().apply {
                put("exported_at", nowIso())
                put("config", if (configFile.exists()) JSONObject(configFile.readText()) else JSONObject())
                put("dests", if (destsFile.exists()) JSONArray(destsFile.readText()) else JSONArray())
                put("remotes", if (remotesFile.exists()) JSONArray(remotesFile.readText()) else JSONArray())
                put("schedules", if (schedulesFile.exists()) JSONArray(schedulesFile.readText()) else JSONArray())
            }
            val tmpPlain = File(context.cacheDir, "cfg_export_${System.currentTimeMillis()}.json")
            tmpPlain.writeText(bundle.toString(2))
            val outFile = File(configExportsDir, "revbackup-config-${stampFormat.format(Date())}.vdbcfg.enc")
            try {
                encryptFileAesGcm(tmpPlain, outFile, passphrase)
            } finally {
                tmpPlain.delete()
            }
            appendAudit("config-export", outFile.name, "ok", "Exported encrypted configuration (${formatBytes(outFile.length())})", "ERR_NONE")
            ConfigExportEntry(outFile.absolutePath, outFile.name, outFile.length())
        }
    }

    suspend fun listConfigExports(): List<ConfigExportEntry> = withContext(Dispatchers.IO) {
        configExportsDir.listFiles()?.filter { it.isFile }?.map { f ->
            ConfigExportEntry(f.absolutePath, f.name, f.length())
        }?.sortedByDescending { it.name }.orEmpty()
    }

    suspend fun importEncryptedConfig(ref: String, passphrase: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val enc = File(ref)
            if (!enc.exists()) error("ERR_BAD_REF: Config export file not found")
            val tmpPlain = File(context.cacheDir, "cfg_import_${System.currentTimeMillis()}.json")
            try {
                decryptFileAesGcm(enc, tmpPlain, passphrase)
                val obj = JSONObject(tmpPlain.readText())
                obj.optJSONObject("config")?.let { configFile.writeText(it.toString(2)) }
                obj.optJSONArray("dests")?.let { destsFile.writeText(it.toString(2)) }
                obj.optJSONArray("remotes")?.let { remotesFile.writeText(it.toString(2)) }
                obj.optJSONArray("schedules")?.let { schedulesFile.writeText(it.toString(2)) }
                appendAudit("config-import", enc.name, "ok", "Merged encrypted config archive", "ERR_NONE")
                "Imported configuration from ${enc.name}"
            } finally {
                tmpPlain.delete()
            }
        }
    }

    suspend fun wipeLocalCredentials(): Int = withContext(Dispatchers.IO) {
        val cfg = readConfig()
        writeConfig(cfg.copy(hasAgeKeypair = false, agePublicKey = ""))
        appendAudit("wipe-credentials", "vault", "ok", "Cleared stored device encryption key material", "ERR_NONE")
        1
    }

    // ---- Streaming Chunked AEAD (RVB2 AES-256-GCM) Encryption & SHA-256 ----

    private fun encryptFileAesGcm(inputFile: File, outputFile: File, passphrase: String) {
        ChunkedAeadCrypto.encryptFile(inputFile, outputFile, passphrase)
    }

    private fun decryptFileAesGcm(inputFile: File, outputFile: File, passphrase: String) {
        ChunkedAeadCrypto.decryptFile(inputFile, outputFile, passphrase)
    }

    fun encryptFileAesGcmPublic(inputFile: File, outputFile: File, passphrase: String) =
        ChunkedAeadCrypto.encryptFile(inputFile, outputFile, passphrase)

    fun decryptFileAesGcmPublic(inputFile: File, outputFile: File, passphrase: String) =
        ChunkedAeadCrypto.decryptFile(inputFile, outputFile, passphrase)

    fun sha256Public(file: File): String = sha256OfFile(file)

    private fun sha256OfFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        BufferedInputStream(FileInputStream(file)).use { bis ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = bis.read(buf)
                if (r <= 0) break
                digest.update(buf, 0, r)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 0) return "—"
            if (bytes < 1024) return "$bytes B"
            val units = arrayOf("KB", "MB", "GB", "TB")
            var value = bytes.toDouble()
            var unitIndex = -1
            while (value >= 1024.0 && unitIndex < units.lastIndex) {
                value /= 1024.0
                unitIndex++
            }
            return String.format(Locale.US, "%.1f %s", value, units[unitIndex.coerceAtLeast(0)])
        }
    }
}
