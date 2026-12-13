package com.revbackup.core.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.model.*
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.privilege.RootShell
import javax.crypto.AEADBadTagException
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
        backupCounts: Map<String, Pair<Int, String?>>,
        cachedAppsByPkg: Map<String, AppEntry> = emptyMap(),
        userId: Int = 0,
        isRooted: Boolean = false
    ): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = store.env.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_META_DATA
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_META_DATA
        }
        val pmPackagesByName = runCatching { pm.getInstalledPackages(flags) }
            .getOrDefault(emptyList())
            .associateBy { it.packageName }

        fun buildEntryFromPkgInfo(pkgInfo: PackageInfo, resolvedUserId: Int, overrideSystem: Boolean? = null): AppEntry? {
            val appInfo = pkgInfo.applicationInfo ?: return null
            val isSystem = overrideSystem ?: (
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                )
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
            val sharedLibs = appInfo.sharedLibraryFiles?.toList().orEmpty()
            val backupMeta = backupCounts[pkgInfo.packageName]
            val lastUpdateMs = pkgInfo.lastUpdateTime
            val cached = cachedAppsByPkg[pkgInfo.packageName]
            val keepCachedSizes = cached != null && cached.lastUpdateTimeMs == lastUpdateMs && lastUpdateMs > 0L

            return AppEntry(
                packageName = pkgInfo.packageName,
                label = label,
                versionName = pkgInfo.versionName ?: "1.0",
                versionCode = versionCode,
                isSystem = isSystem,
                isSplitApk = splitDirs.isNotEmpty(),
                splitCount = splitDirs.size,
                apkSizeBytes = totalApkSize,
                userId = resolvedUserId,
                excluded = excludedPackages.contains(pkgInfo.packageName),
                installerPackage = installer,
                isSystemMounted = false,
                backupCount = backupMeta?.first ?: 0,
                latestBackupAt = backupMeta?.second,
                sourceDir = appInfo.sourceDir.orEmpty(),
                splitSourceDirs = splitDirs,
                sharedLibs = sharedLibs,
                dataSizeBytes = if (keepCachedSizes) cached.dataSizeBytes else 0L,
                externalSizeBytes = if (keepCachedSizes) cached.externalSizeBytes else 0L,
                obbSizeBytes = if (keepCachedSizes) cached.obbSizeBytes else 0L,
                lastUpdateTimeMs = lastUpdateMs
            )
        }

        if (userId != 0 && isRooted) {
            val allRes = RootShell.execRootArgs("pm list packages -f --user \"\$1\"", listOf(userId.toString()), timeoutSec = 15)
            val sysRes = RootShell.execRootArgs("pm list packages -s --user \"\$1\"", listOf(userId.toString()), timeoutSec = 12)
            val sysPkgs = sysRes.stdout.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }
                .toSet()

            val userPkgApkMap = LinkedHashMap<String, String>()
            allRes.stdout.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (!line.startsWith("package:")) return@forEach
                val body = line.removePrefix("package:")
                val eqIdx = body.lastIndexOf('=')
                if (eqIdx > 0 && eqIdx < body.length - 1) {
                    val apkPath = body.substring(0, eqIdx).trim()
                    val pkg = body.substring(eqIdx + 1).trim()
                    if (pkg.isNotBlank()) userPkgApkMap[pkg] = apkPath
                }
            }

            if (userPkgApkMap.isNotEmpty()) {
                return@withContext userPkgApkMap.mapNotNull { (pkg, apkPath) ->
                    val isSys = pkg in sysPkgs
                    val existingInfo = pmPackagesByName[pkg]
                    if (existingInfo != null) {
                        buildEntryFromPkgInfo(existingInfo, userId, overrideSystem = isSys)
                    } else {
                        // App installed ONLY inside the secondary user / work profile / dual space
                        val archiveInfo = runCatching {
                            @Suppress("DEPRECATION")
                            pm.getPackageArchiveInfo(apkPath, flags)?.also { pi ->
                                pi.applicationInfo?.sourceDir = apkPath
                                pi.applicationInfo?.publicSourceDir = apkPath
                            }
                        }.getOrNull()
                        if (archiveInfo != null) {
                            buildEntryFromPkgInfo(archiveInfo, userId, overrideSystem = isSys)
                        } else {
                            val apkFile = File(apkPath)
                            val backupMeta = backupCounts[pkg]
                            val cached = cachedAppsByPkg[pkg]
                            AppEntry(
                                packageName = pkg,
                                label = cached?.label?.ifBlank { pkg } ?: pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() },
                                versionName = cached?.versionName ?: "1.0",
                                versionCode = cached?.versionCode ?: 0L,
                                isSystem = isSys,
                                isSplitApk = false,
                                splitCount = 0,
                                apkSizeBytes = apkFile.takeIf { it.exists() }?.length() ?: 0L,
                                userId = userId,
                                excluded = excludedPackages.contains(pkg),
                                installerPackage = null,
                                isSystemMounted = false,
                                backupCount = backupMeta?.first ?: 0,
                                latestBackupAt = backupMeta?.second,
                                sourceDir = apkPath,
                                splitSourceDirs = emptyList(),
                                sharedLibs = emptyList(),
                                dataSizeBytes = cached?.dataSizeBytes ?: 0L,
                                externalSizeBytes = cached?.externalSizeBytes ?: 0L,
                                obbSizeBytes = cached?.obbSizeBytes ?: 0L,
                                lastUpdateTimeMs = cached?.lastUpdateTimeMs ?: 0L
                            )
                        }
                    }
                }.sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase(Locale.US) })
            }
        }

        pmPackagesByName.values.mapNotNull { pkgInfo ->
            buildEntryFromPkgInfo(pkgInfo, userId)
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
            val rawManifest = JSONObject(manifestFile.readText())
            val pkg = rawManifest.optString("package", dir.parentFile?.name.orEmpty())
            val effectivePass = passphrase.ifBlank { resolvePassphrase(pkg) }
            val (manifest, _) = RevSealedMetadata.unsealManifest(dir, rawManifest, effectivePass, strict = true)
            val archiveName = manifest.optString("archive_file", "apk.zip")
            val expectedSha = manifest.optString("sha256", "")
            val encrypted = manifest.optBoolean("encrypted", false)
            val archiveFile = File(dir, archiveName)
            if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")

            onProgress(25, "verifying", "sha256")
            if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                error("ERR_VERIFY: SHA-256 mismatch (archive may be corrupted)")
            }

            val archiveIsEncrypted = encrypted || RevVaultCrypto.isEncryptedContainer(archiveFile)
            if (archiveIsEncrypted && effectivePass.isBlank()) {
                error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt & verify archive")
            }

            onProgress(55, "verifying", archiveName)
            var verifiedMembers = 0
            try {
                val isTarBasedArchive = archiveName.endsWith(".tar.zst") ||
                    archiveName.endsWith(".tar.gz") ||
                    archiveName.endsWith(".tar.lz4") ||
                    archiveName.endsWith(".tar") ||
                    (archiveName.endsWith(".rvb2") && !archiveName.contains(".zip."))
                if (isTarBasedArchive) {
                    val stats = RevArchiveEngine.verifyArchive(archiveFile, if (archiveIsEncrypted) effectivePass else "")
                    verifiedMembers += stats.entriesProcessed
                } else {
                    val rawStream = if (archiveIsEncrypted) {
                        RevVaultCrypto.openDecryptingStream(archiveFile, effectivePass)
                    } else {
                        BufferedInputStream(FileInputStream(archiveFile), 256 * 1024)
                    }
                    val buf = ByteArray(256 * 1024)
                    ZipInputStream(rawStream).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val name = entry.name
                            if (name.startsWith("/") || name.contains("..")) {
                                error("ERR_UNSAFE_ARCHIVE: Path traversal detected in member '$name'")
                            }
                            if (!entry.isDirectory) {
                                while (zis.read(buf) > 0) { /* stream-verify CRC without writing plaintext */ }
                                verifiedMembers++
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }

                // Also verify additional items_meta archives (data.rvb2, external, obb, media)
                val itemsMeta = manifest.optJSONArray("items_meta")
                val checkedArchives = mutableSetOf(archiveName)
                if (itemsMeta != null) {
                    for (i in 0 until itemsMeta.length()) {
                        val io = itemsMeta.getJSONObject(i)
                        val itemArcName = io.optString("archive")
                        if (itemArcName.isBlank() || !checkedArchives.add(itemArcName)) continue
                        val itemFile = File(dir, itemArcName)
                        if (!itemFile.exists()) error("ERR_MISSING_ARCHIVE: $itemArcName not found")
                        val itemSha = io.optString("sha256", "")
                        if (itemSha.isNotBlank() && sha256OfFile(itemFile) != itemSha) {
                            error("ERR_VERIFY: Checksum mismatch for $itemArcName")
                        }
                        val itemEnc = RevVaultCrypto.isEncryptedContainer(itemFile)
                        if (itemEnc && effectivePass.isBlank()) {
                            error("ERR_PASSPHRASE_REQUIRED: Passphrase required to verify $itemArcName")
                        }
                        val itemIsTar = itemArcName.endsWith(".tar.zst") ||
                            itemArcName.endsWith(".tar.gz") ||
                            itemArcName.endsWith(".tar.lz4") ||
                            itemArcName.endsWith(".tar") ||
                            (itemArcName.endsWith(".rvb2") && !itemArcName.contains(".zip."))
                        if (itemIsTar) {
                            val stats = RevArchiveEngine.verifyArchive(itemFile, if (itemEnc) effectivePass else "")
                            verifiedMembers += stats.entriesProcessed
                        }
                    }
                }
            } catch (e: AEADBadTagException) {
                error("ERR_WRONG_PASSWORD: Wrong password or corrupted encrypted archive")
            }

            onProgress(100, "verified", "test-ok")
            appendAudit("restore-test", pkg.ifBlank { dir.name }, "ok", "Verified SHA-256 & streamed $verifiedMembers member(s) cleanly", "ERR_NONE")
            "Verified SHA-256 integrity and authenticated $verifiedMembers member(s) cleanly."
        }
    }
}
