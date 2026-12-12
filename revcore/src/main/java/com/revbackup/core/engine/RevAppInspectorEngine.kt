package com.revbackup.core.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Installed app discovery, backup size estimation, and archive/SHA-256 verification.
 */
class RevAppInspectorEngine(
    private val store: RevVaultStore,
    private val browser: RevVaultBrowserEngine
) {
    private val context: Context get() = store.context
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun resolvePassphrase(pkg: String): String = store.resolvePassphrase(pkg)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)
    private suspend fun listLocalBackups(packageFilter: String? = null) = browser.listLocalBackups(packageFilter)

    suspend fun listInstalledApps(
        excludedPackages: Set<String>,
        backupCounts: Map<String, Pair<Int, String?>>
    ): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = store.env.packageManager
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
            com.revbackup.core.privilege.SecurityValidators.isValidPackageName(app.packageName) &&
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

}
