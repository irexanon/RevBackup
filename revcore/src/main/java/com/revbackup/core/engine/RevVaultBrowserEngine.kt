package com.revbackup.core.engine

import android.content.Context
import android.os.Build
import android.os.Environment
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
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
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Local vault listing, snapshot inspection/locking/noting, folder browsing,
 * path backups, and encrypted config export/import — backed by [UnifiedBackupStore].
 */
class RevVaultBrowserEngine(private val store: RevVaultStore) {
    private val context: Context get() = store.context
    private val backupsRoot: File get() = store.backupsRoot
    private val configExportsDir: File get() = store.configExportsDir
    private val stateDir: File get() = store.stateDir
    private val configFile: File get() = store.configFile
    private val destsFile: File get() = store.destsFile
    private val remotesFile: File get() = store.remotesFile
    private val schedulesFile: File get() = store.schedulesFile
    private val unified: UnifiedBackupStore get() = store.unifiedStore

    private fun nowIso(): String = store.nowIso()
    private fun stampNow(): String = store.stampNow
    private fun calculateDirectorySize(dir: File): Long = store.calculateDirectorySize(dir)
    private fun encryptFileAesGcm(input: File, out: File, pass: String) = store.encryptFileAesGcmPublic(input, out, pass)
    private fun decryptFileAesGcm(input: File, out: File, pass: String) = store.decryptFileAesGcmPublic(input, out, pass)
    private fun sha256OfFile(f: File): String = store.sha256Public(f)
    private suspend fun appendAudit(op: String, target: String, status: String, detail: String, code: String = "") =
        store.appendAudit(op, target, status, detail, code)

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

    suspend fun listLocalBackups(packageFilter: String? = null): List<BackupRecord> =
        unified.listAppBackups(packageFilter)

    suspend fun listCachedBackups(packageFilter: String? = null): List<BackupRecord> = withContext(Dispatchers.IO) {
        runCatching { store.indexRepository.getCachedSnapshots(packageFilter) }.getOrDefault(emptyList())
    }

    suspend fun setBackupPinned(ref: String, pinned: Boolean): Boolean =
        unified.setPinned(ref, pinned)

    suspend fun setBackupLocked(ref: String, locked: Boolean): Boolean =
        unified.setLocked(ref, locked)

    suspend fun getLocalBackupDetailInfo(ref: String, passphrase: String = ""): BackupDetailInfo? =
        withContext(Dispatchers.IO) {
            val dir = File(ref)
            val mf = unified.inspectBackup(ref, passphrase) ?: return@withContext null
            val sealedFile = File(dir, com.revbackup.core.crypto.RevSealedMetadata.SEALED_META_FILE)
            val hasSealed = sealedFile.exists()
            val candidates = if (passphrase.isNotBlank()) {
                listOf(passphrase)
            } else {
                store.resolveCandidatePasswords(mf.scopeId, "")
            }
            var unlockedPass = ""
            var didUnseal = !mf.encrypted || !hasSealed
            if (hasSealed) {
                val manifestFile = File(dir, "manifest.json")
                val pubJson = runCatching { org.json.JSONObject(manifestFile.readText()) }.getOrNull()
                if (pubJson != null) {
                    for (cand in candidates) {
                        if (cand.isBlank()) continue
                        val (_, ok) = com.revbackup.core.crypto.RevSealedMetadata.unsealManifest(dir, pubJson, cand, strict = false)
                        if (ok) {
                            unlockedPass = cand
                            didUnseal = true
                            break
                        }
                    }
                }
            }
            val effectivePass = unlockedPass.ifBlank { passphrase }
            val resolved = if (effectivePass != passphrase) unified.inspectBackup(ref, effectivePass) ?: mf else mf
            val info = resolved.toBackupDetailInfo(unlocked = didUnseal)
            info.copy(
                deviceSdk = if (info.deviceSdk > 0) info.deviceSdk else Build.VERSION.SDK_INT,
                deviceAbi = info.deviceAbi.ifBlank { RootShell.primaryAbi() },
                deviceRoot = info.deviceRoot.ifBlank { "Standard Mode" }
            )
        }

    suspend fun updateBackupNote(ref: String, note: String, tags: List<String>): Boolean =
        unified.setNoteAndTags(ref, note, tags)

    suspend fun prunePathBackups(sourcePath: String, keep: Int): Int = withContext(Dispatchers.IO) {
        if (keep <= 0) return@withContext 0
        val allForPath = unified.listFolderUnifiedBackups().filter {
            it.folderMeta?.sourcePath == sourcePath &&
                !File(it.ref, UnifiedBackupStore.PENDING_MARKER_FILE).exists()
        }.sortedByDescending { it.createdAtMs }
        val fullBackups = allForPath.filter { it.runStatus == RunStatus.SUCCESS }
        if (fullBackups.size <= keep) return@withContext 0
        val newestFullRef = fullBackups.firstOrNull()?.ref
        val keepRefs = fullBackups.take(keep).map { it.ref }.toSet()
        var removed = 0
        allForPath.forEach { rec ->
            if (!rec.locked && !rec.pinned && rec.ref != newestFullRef && rec.ref !in keepRefs) {
                if (unified.deleteBackup(rec.ref)) removed++
            }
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
        compression: String = "zstd:1",
        onProgress: (Int, String, String) -> Unit
    ): Result<PathBackupRecord> = withContext(Dispatchers.IO) {
        runCatching {
            if (sourcePath.contains("..")) error("ERR_BAD_PATH: Path cannot contain '..'")
            val src = File(sourcePath)
            if (!src.exists()) error("ERR_NO_PATH: Path does not exist: $sourcePath")
            if (!src.canRead()) error("ERR_PERMISSION: Cannot read $sourcePath without root")

            val folderId = UnifiedManifestCodec.computeFolderId(sourcePath)
            val displayName = src.name.ifBlank { sourcePath }
            val outDir = unified.allocateBackupDir(BackupKind.FOLDER, folderId)
            val zipFile = File(outDir, "path.zip")
            onProgress(15, "scanning", displayName)

            val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
            var base = src
            var files = if (src.isFile) {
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

            if (files.isEmpty() && !src.isFile) {
                val mirror = File(context.cacheDir, "rootmirror_${System.currentTimeMillis()}").apply { mkdirs() }
                val r = RootShell.execRootArgs(
                    "cp -a -- \"\$1/.\" \"\$2/\" && chmod -R a+rX -- \"\$2\"",
                    listOf(src.absolutePath, mirror.absolutePath),
                    timeoutSec = 600
                )
                if (r.exitCode == 0) {
                    base = mirror
                    files = mirror.walkTopDown()
                        .onEnter { dir ->
                            if (dir == mirror) return@onEnter true
                            val n = dir.name
                            if (!includeHidden && n.startsWith(".")) return@onEnter false
                            if (skipCache && n.lowercase(Locale.US) in cacheNames) return@onEnter false
                            true
                        }
                        .filter { f -> f.isFile && f.canRead() && (includeHidden || !f.name.startsWith(".")) }
                        .toList()
                }
            }

            val startMs = System.currentTimeMillis()
            val noComp = CompressionCodec.fromApiKey(compression) == CompressionCodec.NONE
            try {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
                    zos.setLevel(if (noComp) java.util.zip.Deflater.NO_COMPRESSION else java.util.zip.Deflater.BEST_SPEED)
                    if (files.isEmpty()) {
                        // Match Swift Backup: empty folders back up cleanly as a valid Base backup.
                        val dirEntry = ZipEntry("${src.name.trimEnd('/')}/").apply {
                            if (preserveTimestamps && src.lastModified() > 0L) time = src.lastModified()
                        }
                        zos.putNextEntry(dirEntry)
                        zos.closeEntry()
                        onProgress(75, "archiving", src.name)
                    } else {
                        files.forEachIndexed { idx, file ->
                            val rel = if (src.isFile) file.name else file.relativeTo(base).path
                            val entry = ZipEntry(rel).apply {
                                if (preserveTimestamps) time = file.lastModified()
                            }
                            zos.putNextEntry(entry)
                            BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                            zos.closeEntry()
                            onProgress(20 + ((idx + 1) * 55 / files.size.coerceAtLeast(1)), "archiving", rel)
                        }
                    }
                }
            } finally {
                if (base != src) runCatching { base.deleteRecursively() }
            }

            val encrypted = passphrase.isNotBlank()
            val finalFile = if (encrypted) {
                onProgress(80, "encrypting", "aes-256-gcm")
                val enc = File(outDir, "path.zip.rvb2")
                encryptFileAesGcm(zipFile, enc, passphrase)
                zipFile.delete()
                RevRecoveryKit.writeRecoveryKit(outDir, src.name, "zip", encrypted = true)
                enc
            } else {
                zipFile
            }

            val sha = sha256OfFile(finalFile)
            val nowMs = System.currentTimeMillis()
            val created = UnifiedManifestCodec.formatMsToIso(nowMs)
            val committed = unified.commitBackup(
                dir = outDir,
                manifest = UnifiedManifest(
                    backupId = outDir.name,
                    ref = outDir.absolutePath,
                    kind = BackupKind.FOLDER,
                    scopeId = folderId,
                    title = displayName,
                    createdAt = created,
                    createdAtMs = nowMs,
                    mode = "base",
                    compression = if (noComp) "none" else "zip-deflate",
                    encrypted = encrypted,
                    sizeBytes = finalFile.length(),
                    parts = listOf(
                        UnifiedBackupPart(
                            partId = "folder_payload",
                            archiveFile = finalFile.name,
                            sha256 = sha,
                            sizeBytes = finalFile.length(),
                            status = PartStatus.SUCCESS,
                            durationMs = nowMs - startMs,
                            sourcePath = sourcePath
                        )
                    ),
                    folderMeta = UnifiedFolderMeta(
                        folderId = folderId,
                        displayName = displayName,
                        sourcePath = sourcePath,
                        backupType = FolderBackupType.BASE,
                        baseBackupId = outDir.name,
                        baseRef = outDir.absolutePath,
                        changedCount = files.size,
                        includeHidden = includeHidden,
                        skipCache = skipCache,
                        preserveTimestamps = preserveTimestamps,
                        engine = "revbackup-zip"
                    )
                ),
                passphrase = if (encrypted) passphrase else ""
            )
            onProgress(100, "verified", src.name)
            appendAudit("path-backup", sourcePath, "ok", "Archived ${files.size} file(s) (${RevFormatters.formatBytes(finalFile.length())})", "ERR_NONE")
            committed.toPathBackupRecord()
        }
    }

    suspend fun listPathBackups(): List<PathBackupRecord> =
        unified.listFolderBackups()

    suspend fun restorePathBackup(
        ref: String,
        passphrase: String,
        customTargetPath: String = "",
        strategy: FolderRestoreStrategy = FolderRestoreStrategy.OVERWRITE,
        onProgress: (Int, String, String) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(ref)
            val candidatePasses = store.resolveCandidatePasswords("", passphrase)
            val initialMf = unified.inspectBackup(ref, passphrase)
                ?: error("ERR_BAD_REF: Path manifest missing")
            val preliminaryPart = initialMf.parts.firstOrNull { it.archiveFile.isNotBlank() }
            val preliminaryArchive = File(dir, preliminaryPart?.archiveFile ?: "path.zip")
            val isEncrypted = initialMf.encrypted || RevVaultCrypto.isEncryptedContainer(preliminaryArchive)
            val effectivePass = if (isEncrypted) {
                val targetProbe = when {
                    File(dir, com.revbackup.core.crypto.RevSealedMetadata.SEALED_META_FILE).exists() ->
                        File(dir, com.revbackup.core.crypto.RevSealedMetadata.SEALED_META_FILE)
                    preliminaryArchive.exists() -> preliminaryArchive
                    else -> null
                }
                if (targetProbe != null) {
                    RevPasswordKeyring.resolveWorkingPassphrase(targetProbe, candidatePasses)?.first
                        ?: passphrase.ifBlank { candidatePasses.firstOrNull().orEmpty() }
                } else {
                    passphrase.ifBlank { candidatePasses.firstOrNull().orEmpty() }
                }
            } else ""
            val mf = if (effectivePass.isNotBlank() && effectivePass != passphrase) {
                unified.inspectBackup(ref, effectivePass) ?: initialMf
            } else initialMf
            val targetPath = customTargetPath.ifBlank { mf.folderMeta?.sourcePath.orEmpty() }
            if (targetPath.isBlank()) error("ERR_BAD_REF: Source path missing in manifest")
            val part = mf.parts.firstOrNull { it.archiveFile.isNotBlank() }
            val archiveName = part?.archiveFile ?: "path.zip"
            val archiveFile = File(dir, archiveName)
            if (!archiveFile.exists()) error("ERR_BAD_REF: Archive missing")

            onProgress(25, "verifying", archiveFile.name)
            val expectedSha = part?.sha256.orEmpty()
            if (expectedSha.isNotBlank() && sha256OfFile(archiveFile) != expectedSha) {
                error("ERR_VERIFY: Path archive SHA-256 mismatch")
            }

            if (archiveName.endsWith(".tar.zst") || archiveName.endsWith(".tar.zst.rvb2") ||
                archiveName.endsWith(".tar.lz4") || archiveName.endsWith(".tar.lz4.rvb2") ||
                archiveName.endsWith(".tar.gz") || archiveName.endsWith(".tar.gz.rvb2")
            ) {
                val resolvedTarPass = if (isEncrypted) {
                    RevPasswordKeyring.resolveWorkingPassphrase(archiveFile, candidatePasses)?.first
                        ?: effectivePass
                } else ""
                val targetDir = File(targetPath).apply { mkdirs() }
                onProgress(55, "restoring", targetPath)
                val stats = try {
                    RevArchiveEngine.unpackArchiveToTargets(
                        archiveFile = archiveFile,
                        targets = listOf(
                            RevArchiveEngine.RestoreTarget(
                                archivePrefix = "",
                                targetDir = targetDir,
                                targetUid = -1,
                                targetGid = -1,
                                restoreSelinux = false,
                                requireExplicitOwnership = false
                            )
                        ),
                        passphrase = resolvedTarPass,
                        cleanRestore = strategy == FolderRestoreStrategy.CLEAN_SYNC,
                        skipExisting = strategy == FolderRestoreStrategy.MISSING_ONLY,
                        onProgress = { pct, item, _, _ ->
                            onProgress(55 + (pct * 45) / 100, "restoring", item)
                        }
                    )
                } catch (e: IllegalStateException) {
                    if (e.message?.startsWith("ERR_EMPTY_ARCHIVE") == true) {
                        onProgress(100, "restored", targetPath)
                        appendAudit("path-restore", targetPath, "ok", "Backup was empty, nothing to restore", "ERR_NONE")
                        return@runCatching "Nothing to restore: this folder backup is empty"
                    }
                    throw e
                }
                onProgress(100, "restored", targetPath)
                appendAudit("path-restore", targetPath, "ok", "Restored ${stats.entriesProcessed} file(s)", "ERR_NONE")
                return@runCatching "Restored ${stats.entriesProcessed} file(s) to $targetPath"
            }

            val encrypted = isEncrypted
            val tempZip = if (encrypted) {
                if (candidatePasses.isEmpty()) error("ERR_PASSPHRASE_REQUIRED: Passphrase required")
                onProgress(45, "decrypting", "aes-256-gcm")
                File(context.cacheDir, "path_dec_${System.currentTimeMillis()}.zip").also {
                    RevPasswordKeyring.decryptFileWithFallback(
                        inputFile = archiveFile,
                        outputFile = it,
                        primaryPassphrase = candidatePasses.first(),
                        oldPasswords = candidatePasses.drop(1)
                    )
                }
            } else archiveFile

            try {
                val targetDir = File(targetPath).apply { mkdirs() }
                if (strategy == FolderRestoreStrategy.CLEAN_SYNC) {
                    targetDir.listFiles()?.forEach { it.deleteRecursively() }
                }
                val skipExisting = strategy == FolderRestoreStrategy.MISSING_ONLY
                var count = 0
                onProgress(65, "restoring", targetPath)
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val out = SecurityValidators.requirePathUnderTarget(targetDir, entry.name)
                        if (!entry.isDirectory) {
                            if (!(skipExisting && out.exists())) {
                                out.parentFile?.mkdirs()
                                FileOutputStream(out).use { zis.copyTo(it, 64 * 1024) }
                                count++
                            }
                        } else {
                            out.mkdirs()
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                // An empty folder backs up as an empty archive; restoring it is a valid no-op, not an error.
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
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null && ext.exists()) {
                add(StorageVolumeInfo(ext.absolutePath, "Internal storage", false, "primary"))
            }
            // Fallback only if shared storage is unavailable; app-private dirs are not user-facing.
            if (isEmpty()) {
                add(StorageVolumeInfo(stateDir.absolutePath, "App storage", false, "vault"))
            }
        }.distinctBy { it.path }
    }

    suspend fun listLocalDirectory(path: String, includeHidden: Boolean = false): Pair<String?, List<DirectoryEntry>> = withContext(Dispatchers.IO) {
        val dir = File(path)
        val parent = dir.parentFile?.takeIf { it.canRead() }?.absolutePath
        val entries = dir.listFiles()
            ?.filter { includeHidden || !it.name.startsWith(".") }
            ?.map { f ->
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

    suspend fun exportEncryptedConfig(passphrase: String): Result<ConfigExportEntry> = withContext(Dispatchers.IO) {
        runCatching {
            if (passphrase.length < 4) error("Passphrase must be at least 4 characters")
            val bundle = JSONObject().apply {
                put("exported_at", nowIso())
                put("config", if (configFile.exists()) JSONObject(configFile.readText()) else JSONObject())
                put("dests", if (destsFile.exists()) JSONArray(destsFile.readText()) else JSONArray())
                put("remotes", if (remotesFile.exists()) JSONArray(remotesFile.readText()) else JSONArray())
                put("schedules", if (schedulesFile.exists()) JSONArray(schedulesFile.readText()) else JSONArray())
                put("creds", store.exportCredentialsBundleSync(includeCustomSecrets = true))
            }
            val tmpPlain = File(context.cacheDir, "cfg_export_${System.currentTimeMillis()}.json")
            tmpPlain.writeText(bundle.toString(2))
            val outFile = File(configExportsDir, "revbackup-config-${stampNow()}.vdbcfg.enc")
            try {
                encryptFileAesGcm(tmpPlain, outFile, passphrase)
            } finally {
                tmpPlain.delete()
            }
            appendAudit("config-export", outFile.name, "ok", "Exported encrypted configuration (${RevFormatters.formatBytes(outFile.length())})", "ERR_NONE")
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
                store.importCredentialsBundleSync(obj.optJSONObject("creds"))
                appendAudit("config-import", enc.name, "ok", "Merged encrypted config archive", "ERR_NONE")
                "Imported configuration from ${enc.name}"
            } finally {
                tmpPlain.delete()
            }
        }
    }
}
