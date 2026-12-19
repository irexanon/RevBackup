package com.revbackup.core.engine

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import com.revbackup.core.model.*
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.PartStatus
import javax.crypto.AEADBadTagException
import com.revbackup.core.privilege.SecurityValidators
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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

    @Volatile
    private var lastResolvedLocaleTag: String? = null

    private fun checkAndRecordLocaleMatch(): Boolean {
        val currentTag = Locale.getDefault().toLanguageTag()
        val memTag = lastResolvedLocaleTag
        if (memTag != null) {
            val matched = memTag == currentTag
            if (!matched) {
                lastResolvedLocaleTag = currentTag
                runCatching { RevPosixFs.writeTextAtomic(File(store.stateDir, "app_cache_locale.txt"), currentTag) }
            }
            return matched
        }
        val marker = File(store.stateDir, "app_cache_locale.txt")
        val diskTag = runCatching { if (marker.exists()) marker.readText().trim() else "" }.getOrDefault("")
        lastResolvedLocaleTag = currentTag
        if (diskTag != currentTag) {
            runCatching { RevPosixFs.writeTextAtomic(marker, currentTag) }
            return false
        }
        return true
    }

    suspend fun listInstalledApps(
        excludedPackages: Set<String>,
        backupCounts: Map<String, Pair<Int, String?>>,
        cachedAppsByPkg: Map<String, AppEntry> = emptyMap()
    ): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = store.env.packageManager
        val flags = PackageManager.GET_META_DATA
        val packages = runCatching { pm.getInstalledPackages(flags) }.getOrDefault(emptyList())
        if (packages.isEmpty()) return@withContext emptyList()

        val localeMatches = cachedAppsByPkg.isNotEmpty() && checkAndRecordLocaleMatch()

        val resolved = coroutineScope {
            packages.chunked(32).map { chunk ->
                async(Dispatchers.IO) {
                    chunk.mapNotNull { pkgInfo ->
                        val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
                        val pkgName = pkgInfo.packageName
                        val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            pkgInfo.longVersionCode
                        } else {
                            @Suppress("DEPRECATION")
                            pkgInfo.versionCode.toLong()
                        }
                        val lastUpdateMs = pkgInfo.lastUpdateTime
                        val cached = cachedAppsByPkg[pkgName]
                        val splitDirs = appInfo.splitSourceDirs?.toList().orEmpty()

                        // Fast reuse when package version + lastUpdateTime + device locale are unchanged (0 Binder/AssetManager/stat calls)
                        val canReuseCachedMeta = localeMatches &&
                            cached != null &&
                            lastUpdateMs > 0L &&
                            cached.lastUpdateTimeMs == lastUpdateMs &&
                            cached.versionCode == versionCode &&
                            cached.splitCount == splitDirs.size &&
                            cached.label.isNotBlank() &&
                            cached.apkSizeBytes > 0L

                        val label = if (canReuseCachedMeta) {
                            cached!!.label
                        } else {
                            runCatching { pm.getApplicationLabel(appInfo).toString() }.getOrDefault(pkgName)
                        }

                        val totalApkSize = if (canReuseCachedMeta) {
                            cached!!.apkSizeBytes
                        } else {
                            val baseFile = appInfo.sourceDir?.let { File(it) }
                            (baseFile?.takeIf { it.exists() }?.length() ?: 0L) +
                                splitDirs.sumOf { File(it).takeIf { f -> f.exists() }?.length() ?: 0L }
                        }

                        val installer = if (canReuseCachedMeta) {
                            cached!!.installerPackage
                        } else {
                            resolveInstallerPackage(pm, pkgName)
                        }

                        val keepCachedSizes = cached != null && cached.lastUpdateTimeMs == lastUpdateMs && lastUpdateMs > 0L
                        val sharedLibs = appInfo.sharedLibraryFiles?.toList().orEmpty()
                        val backupMeta = backupCounts[pkgName]

                        AppEntry(
                            packageName = pkgName,
                            label = label,
                            versionName = pkgInfo.versionName ?: "1.0",
                            versionCode = versionCode,
                            isSystem = isSystem,
                            isSplitApk = splitDirs.isNotEmpty(),
                            splitCount = splitDirs.size,
                            apkSizeBytes = totalApkSize,
                            userId = 0,
                            excluded = excludedPackages.contains(pkgName),
                            installerPackage = installer,
                            isSystemMounted = false,
                            backupCount = backupMeta?.first ?: 0,
                            latestBackupAt = backupMeta?.second,
                            sourceDir = appInfo.sourceDir.orEmpty(),
                            splitSourceDirs = splitDirs,
                            isEnabled = appInfo.enabled,
                            sharedLibs = sharedLibs,
                            dataSizeBytes = if (keepCachedSizes) cached!!.dataSizeBytes else 0L,
                            externalSizeBytes = if (keepCachedSizes) cached!!.externalSizeBytes else 0L,
                            obbSizeBytes = if (keepCachedSizes) cached!!.obbSizeBytes else 0L,
                            lastUpdateTimeMs = lastUpdateMs
                        )
                    }
                }
            }.awaitAll().flatten()
        }
        resolved.sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase(Locale.US) })
    }

    /**
     * Apps of another Android user (work profile, clone, secondary user). The system only lists the
     * calling user's packages, so this asks the root shell for `pm list packages --user N`.
     */
    suspend fun listInstalledAppsForUser(
        userId: Int,
        excludedPackages: Set<String>,
        backupCounts: Map<String, Pair<Int, String?>>
    ): List<AppEntry> = withContext(Dispatchers.IO) {
        val pm = store.env.packageManager
        val res = runCatching { RootShell.execRoot("pm list packages -f -U --user $userId", timeoutSec = 60) }.getOrNull()
        if (res == null || res.exitCode != 0) return@withContext emptyList()
        val disabledPkgs = runCatching {
            RootShell.execRoot("pm list packages -d --user $userId", timeoutSec = 15)
                .stdout.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("package:") }
                .map { it.removePrefix("package:").trim() }
                .toSet()
        }.getOrDefault(emptySet())
        val rx = Regex("""^package:(.+)=([^\s=]+)(?:\s+uid:(\d+))?\s*$""")
        res.stdout.lineSequence().mapNotNull { line ->
            val m = rx.matchEntire(line.trim()) ?: return@mapNotNull null
            val apkPath = m.groupValues[1]
            val pkg = m.groupValues[2]
            val isSystem = !apkPath.startsWith("/data/app/")
            val baseFile = File(apkPath)
            val dir = baseFile.parentFile
            val splits = dir?.listFiles { f -> f.isFile && f.name.endsWith(".apk") && f.name != baseFile.name }
                ?.map { it.absolutePath }.orEmpty()
            val size = (baseFile.takeIf { it.exists() }?.length() ?: 0L) +
                splits.sumOf { File(it).length() }
            val archive = runCatching { pm.getPackageArchiveInfo(apkPath, 0) }.getOrNull()
            val label = runCatching {
                archive?.applicationInfo?.also {
                    it.sourceDir = apkPath
                    it.publicSourceDir = apkPath
                }?.let { pm.getApplicationLabel(it).toString() }
            }.getOrNull().orEmpty().ifBlank { pkg }
            val versionCode = archive?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode
                else @Suppress("DEPRECATION") it.versionCode.toLong()
            } ?: 0L
            val meta = backupCounts[pkg]
            AppEntry(
                packageName = pkg,
                label = label,
                versionName = archive?.versionName ?: "1.0",
                versionCode = versionCode,
                isSystem = isSystem,
                isSplitApk = splits.isNotEmpty(),
                splitCount = splits.size,
                apkSizeBytes = size,
                userId = userId,
                excluded = excludedPackages.contains(pkg),
                backupCount = meta?.first ?: 0,
                latestBackupAt = meta?.second,
                sourceDir = apkPath,
                splitSourceDirs = splits,
                isEnabled = !disabledPkgs.contains(pkg)
            )
        }.toList().sortedWith(compareBy<AppEntry> { it.isSystem }.thenBy { it.label.lowercase(Locale.US) })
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
            SecurityValidators.isValidPackageName(app.packageName) &&
            app.userId >= 0
        ) {
            val cePath = "/data/user/${app.userId}/${app.packageName}"
            val daemonMeasured = runCatching {
                RevDaemonClient.measurePathBytes(context, RevDaemonClient.Backend.ROOT, cePath)
            }.getOrDefault(0L)
            if (daemonMeasured > 0L) {
                daemonMeasured
            } else {
                runCatching {
                    val res = RootShell.execRootArgs(
                        "du -sk \"/data/user/\$1/\$2\" 2>/dev/null || du -sk \"/data/data/\$2\" 2>/dev/null",
                        listOf(app.userId.toString(), app.packageName),
                        timeoutSec = 6
                    )
                    (res.stdout.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0L) * 1024L
                }.getOrDefault(0L)
            }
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
                val unifiedMf = store.unifiedStore.inspectBackupWithStoredKeys(dir, BackupKind.APP)
                if (unifiedMf != null && RevSealedMetadata.hasSealedMetadata(dir) && unifiedMf.parts.isEmpty()) {
                    // Sealed with an unknown external passphrase: confirm container & payload files exist and are non-empty
                    val hasPayload = dir.listFiles()?.any { f ->
                        f.isFile && f.length() > 0L && (
                            f.name.endsWith(".rvb2") && f.name != RevSealedMetadata.SEALED_META_FILE ||
                                f.name.endsWith(".zip") ||
                                f.name.endsWith(".tar.zst") ||
                                f.name.endsWith(".tar.gz")
                            )
                    } == true
                    File(dir, RevSealedMetadata.SEALED_META_FILE).length() > 0L && hasPayload
                } else if (unifiedMf != null && unifiedMf.parts.isNotEmpty()) {
                    var allMatch = true
                    var checkedAny = false
                    for (part in unifiedMf.parts) {
                        if (part.status != PartStatus.SUCCESS) continue
                        if (part.archiveFile.isNotBlank()) {
                            checkedAny = true
                            val arcFile = File(dir, part.archiveFile)
                            if (!arcFile.isFile || (part.sha256.isNotBlank() && sha256OfFile(arcFile) != part.sha256)) {
                                allMatch = false
                                break
                            }
                        } else if (part.snapshotRepo.isNotBlank()) {
                            checkedAny = true
                            if (!isHealthySnapshotRepo(part.snapshotRepo, part.snapshotId)) {
                                allMatch = false
                                break
                            }
                        } else if (part.mirrorDir.isNotBlank()) {
                            checkedAny = true
                            if (!isHealthyMirrorDir(part.mirrorDir)) {
                                allMatch = false
                                break
                            }
                        }
                    }
                    allMatch && checkedAny
                } else {
                    val m = JSONObject(mfFile.readText())
                    val partsArr = m.optJSONArray("parts") ?: m.optJSONArray("items_meta")
                    if (partsArr != null && partsArr.length() > 0) {
                        var allMatch = true
                        var checkedAny = false
                        for (i in 0 until partsArr.length()) {
                            val io = partsArr.getJSONObject(i)
                            val status = io.optString("status", "SUCCESS").uppercase(Locale.US)
                            if (status != "SUCCESS") continue
                            val arcName = io.optString("archive").ifBlank { io.optString("archive_file") }
                            val snapRepo = io.optString("snapshot_repo")
                            val snapId = io.optString("snapshot_id")
                            val mirrorDir = io.optString("mirror_dir")
                            if (arcName.isNotBlank()) {
                                checkedAny = true
                                val arcFile = File(dir, arcName)
                                val expected = io.optString("sha256", "")
                                if (!arcFile.isFile || (expected.isNotBlank() && sha256OfFile(arcFile) != expected)) {
                                    allMatch = false
                                    break
                                }
                            } else if (snapRepo.isNotBlank()) {
                                checkedAny = true
                                if (!isHealthySnapshotRepo(snapRepo, snapId)) {
                                    allMatch = false
                                    break
                                }
                            } else if (mirrorDir.isNotBlank()) {
                                checkedAny = true
                                if (!isHealthyMirrorDir(mirrorDir)) {
                                    allMatch = false
                                    break
                                }
                            }
                        }
                        allMatch && checkedAny
                    } else {
                        val arcName = m.optString("archive_file", "apk.zip")
                        val arcFile = File(dir, arcName)
                        val expected = m.optString("sha256", "")
                        arcFile.isFile && (expected.isBlank() || sha256OfFile(arcFile) == expected)
                    }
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
            val pkg = rawManifest.optString("package", rawManifest.optString("scope_id", dir.parentFile?.name.orEmpty()))
            val candidatePasses = store.resolveCandidatePasswords(pkg, passphrase)
            val primaryPass = candidatePasses.firstOrNull().orEmpty()
            val oldPasses = candidatePasses.drop(1)
            val unsealRes = RevPasswordKeyring.unsealManifestWithFallback(dir, rawManifest, primaryPass, oldPasses, strict = true)
            val manifest = unsealRes.manifest
            val effectivePass = unsealRes.matchedPassphrase.ifBlank { primaryPass }
            val encrypted = manifest.optBoolean("encrypted", false)
            val partsArr = manifest.optJSONArray("parts") ?: manifest.optJSONArray("items_meta")
            val explicitPrimary = manifest.optString("archive_file", "")
            val archiveName = when {
                explicitPrimary.isNotBlank() -> explicitPrimary
                partsArr == null -> "apk.zip"
                else -> ""
            }
            val expectedSha = manifest.optString("sha256", "")

            fun verifyZipStream(file: File, isEnc: Boolean): Int {
                val rawStream = if (isEnc) {
                    RevPasswordKeyring.openDecryptingStreamWithFallback(file, effectivePass, oldPasses).stream
                } else {
                    BufferedInputStream(FileInputStream(file), 256 * 1024)
                }
                val buf = ByteArray(256 * 1024)
                var count = 0
                rawStream.use { decOrRaw ->
                    val nonClosing = object : java.io.FilterInputStream(decOrRaw) {
                        override fun close() { /* Keep outer stream open so final AEAD GCM tag is verified */ }
                    }
                    ZipInputStream(nonClosing).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val name = entry.name
                            if (name.startsWith("/") || name.contains("..")) {
                                error("ERR_UNSAFE_ARCHIVE: Path traversal detected in member '$name'")
                            }
                            if (!entry.isDirectory) {
                                while (zis.read(buf) > 0) { /* stream-verify CRC without writing plaintext */ }
                                count++
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                    if (isEnc) {
                        val drainBuf = ByteArray(16 * 1024)
                        while (decOrRaw.read(drainBuf) >= 0) { /* verify final AEAD GCM tag */ }
                    }
                }
                return count
            }

            var verifiedMembers = 0
            val checkedArchives = mutableSetOf<String>()
            try {
                if (archiveName.isNotBlank()) {
                    val archiveFile = File(dir, archiveName)
                    if (!archiveFile.exists()) error("ERR_MISSING_ARCHIVE: $archiveName not found")
                    onProgress(25, "verifying", "sha256")
                    if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                        error("ERR_VERIFY: SHA-256 mismatch (archive may be corrupted)")
                    }
                    val archiveIsEncrypted = encrypted || RevVaultCrypto.isEncryptedContainer(archiveFile)
                    if (archiveIsEncrypted && candidatePasses.isEmpty()) {
                        error("ERR_PASSPHRASE_REQUIRED: Enter passphrase to decrypt & verify archive")
                    }
                    onProgress(55, "verifying", archiveName)
                    val isTarBasedArchive = archiveName.endsWith(".tar.zst") ||
                        archiveName.endsWith(".tar.gz") ||
                        archiveName.endsWith(".tar.lz4") ||
                        archiveName.endsWith(".tar") ||
                        (archiveName.endsWith(".rvb2") && !archiveName.contains(".zip."))
                    verifiedMembers += if (isTarBasedArchive) {
                        val passForTar = if (archiveIsEncrypted) {
                            RevPasswordKeyring.resolveWorkingPassphrase(archiveFile, candidatePasses)?.first ?: effectivePass
                        } else ""
                        RevArchiveEngine.verifyArchive(archiveFile, passForTar).entriesProcessed
                    } else {
                        verifyZipStream(archiveFile, archiveIsEncrypted)
                    }
                    checkedArchives.add(archiveName)
                }

                // Also verify additional parts/items_meta archives (data.rvb2, external, obb, media)
                if (partsArr != null) {
                    for (i in 0 until partsArr.length()) {
                        val io = partsArr.getJSONObject(i)
                        val status = io.optString("status", "SUCCESS").uppercase(Locale.US)
                        if (status != "SUCCESS") continue
                        val itemArcName = io.optString("archive").ifBlank { io.optString("archive_file") }
                        if (itemArcName.isBlank()) {
                            val snapRepo = io.optString("snapshot_repo")
                            val snapId = io.optString("snapshot_id")
                            val mirrorDir = io.optString("mirror_dir")
                            if (snapRepo.isNotBlank() && !isHealthySnapshotRepo(snapRepo, snapId)) {
                                error("ERR_MISSING_ARCHIVE: Snapshot repository missing or corrupted: $snapRepo")
                            }
                            if (mirrorDir.isNotBlank() && !isHealthyMirrorDir(mirrorDir)) {
                                error("ERR_MISSING_ARCHIVE: Mirror directory missing or empty: $mirrorDir")
                            }
                            continue
                        }
                        if (!checkedArchives.add(itemArcName)) continue
                        val itemFile = File(dir, itemArcName)
                        if (!itemFile.exists()) error("ERR_MISSING_ARCHIVE: $itemArcName not found")
                        val itemSha = io.optString("sha256", "")
                        if (itemSha.isNotBlank() && sha256OfFile(itemFile) != itemSha) {
                            error("ERR_VERIFY: Checksum mismatch for $itemArcName")
                        }
                        val itemEnc = RevVaultCrypto.isEncryptedContainer(itemFile)
                        if (itemEnc && candidatePasses.isEmpty()) {
                            error("ERR_PASSPHRASE_REQUIRED: Passphrase required to verify $itemArcName")
                        }
                        val itemIsTar = itemArcName.endsWith(".tar.zst") ||
                            itemArcName.endsWith(".tar.gz") ||
                            itemArcName.endsWith(".tar.lz4") ||
                            itemArcName.endsWith(".tar") ||
                            (itemArcName.endsWith(".rvb2") && !itemArcName.contains(".zip."))
                        verifiedMembers += if (itemIsTar) {
                            val passForTar = if (itemEnc) {
                                RevPasswordKeyring.resolveWorkingPassphrase(itemFile, candidatePasses)?.first ?: effectivePass
                            } else ""
                            RevArchiveEngine.verifyArchive(itemFile, passForTar).entriesProcessed
                        } else {
                            verifyZipStream(itemFile, itemEnc)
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

    private fun isHealthySnapshotRepo(repoPath: String, snapshotId: String = ""): Boolean {
        val repo = File(repoPath)
        val snapsDir = File(repo, "snapshots")
        val chunksDir = File(repo, "chunks")
        if (!repo.isDirectory || !snapsDir.isDirectory || !chunksDir.isDirectory) return false
        return if (snapshotId.isNotBlank()) {
            val snapFile = File(snapsDir, "$snapshotId.json")
            snapFile.isFile && snapFile.length() > 2L
        } else {
            snapsDir.listFiles()?.any { it.isFile && it.extension == "json" && it.length() > 2L } == true
        }
    }

    private fun isHealthyMirrorDir(mirrorPath: String): Boolean {
        val dir = File(mirrorPath)
        if (!dir.isDirectory) return false
        // Accept an existing mirror directory that has either synced files or a valid .rev_mirror_state marker
        return dir.listFiles()?.isNotEmpty() == true
    }
}
