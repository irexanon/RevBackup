package com.revbackup.core.engine

import android.content.Context
import android.os.Build
import android.os.Environment
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.archive.RevArchiveEngine
import com.revbackup.core.archive.RevFolderIncrementalEngine
import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevRecoveryKit
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.model.*
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.SecurityValidators
import com.revbackup.core.store.*
import kotlinx.coroutines.CancellationException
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
import java.util.UUID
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
        val folderId = if (sourcePath.startsWith("content://")) {
            runCatching {
                UnifiedManifestCodec.computeFolderId(
                    "saf:${android.provider.DocumentsContract.getTreeDocumentId(android.net.Uri.parse(sourcePath))}"
                )
            }.getOrElse { UnifiedManifestCodec.computeFolderId(sourcePath) }
        } else {
            UnifiedManifestCodec.computeFolderId(sourcePath)
        }
        val allForPath = unified.listFolderUnifiedBackups().filter {
            (it.scopeId == folderId ||
                it.folderMeta?.sourcePath == sourcePath ||
                it.folderMeta?.safTreeUri == sourcePath) &&
                !File(it.ref, UnifiedBackupStore.PENDING_MARKER_FILE).exists()
        }.sortedByDescending { it.createdAtMs }
        if (allForPath.isEmpty()) return@withContext 0

        val protectedByFlag = allForPath.filter { it.locked || it.pinned }
        val candidates = allForPath.filter { !it.locked && !it.pinned }
        val unitKeyFor: (UnifiedManifest) -> String = { mf ->
            val fm = mf.folderMeta
            if (fm != null && fm.engine == "revcore-incremental") {
                val baseId = fm.baseBackupId.ifBlank {
                    fm.baseRef.takeIf { it.isNotBlank() }?.let { File(it).name } ?: mf.backupId
                }
                "chain:$baseId"
            } else {
                "single:${mf.ref}"
            }
        }
        val units = candidates
            .groupBy(unitKeyFor)
            .map { (k, members) ->
                Triple(k, members, members.maxOf { it.createdAtMs })
            }
            .sortedByDescending { it.third }
        val successUnits = units.filter { (_, members, _) -> members.any { it.runStatus == RunStatus.SUCCESS } }
        val keptUnitKeys = if (successUnits.isNotEmpty()) {
            val topSuccess = successUnits.take(keep)
            val oldestMs = topSuccess.last().third
            buildSet {
                topSuccess.forEach { add(it.first) }
                units.filter { it.third > oldestMs }.forEach { add(it.first) }
            }
        } else {
            units.take(keep).map { it.first }.toSet()
        }

        val keptRefs = mutableSetOf<String>()
        protectedByFlag.forEach { keptRefs.add(it.ref) }
        units.filter { it.first in keptUnitKeys }.forEach { (_, members, _) ->
            members.forEach { keptRefs.add(it.ref) }
        }

        // Transitive ancestor closure: never delete a BASE or parent delta referenced by any surviving/protected backup
        val byBackupId = HashMap<String, UnifiedManifest>()
        val byRef = HashMap<String, UnifiedManifest>()
        for (mf in allForPath) {
            byRef[mf.ref] = mf
            if (mf.backupId.isNotBlank()) byBackupId[mf.backupId] = mf
            val dirName = File(mf.ref).name
            if (dirName.isNotBlank()) byBackupId.putIfAbsent(dirName, mf)
        }
        val queue = ArrayDeque<UnifiedManifest>()
        allForPath.filter { it.ref in keptRefs }.forEach { queue.addLast(it) }
        while (queue.isNotEmpty()) {
            val cur = queue.removeFirst()
            val fm = cur.folderMeta ?: continue
            val ancestorKeys = listOfNotNull(
                fm.parentBackupId.takeIf { it.isNotBlank() },
                fm.baseBackupId.takeIf { it.isNotBlank() },
                fm.parentRef.takeIf { it.isNotBlank() },
                fm.baseRef.takeIf { it.isNotBlank() },
                fm.parentRef.takeIf { it.isNotBlank() }?.let { File(it).name },
                fm.baseRef.takeIf { it.isNotBlank() }?.let { File(it).name }
            )
            for (ancKey in ancestorKeys) {
                val anc = byRef[ancKey] ?: byBackupId[ancKey]
                if (anc != null && keptRefs.add(anc.ref)) {
                    queue.addLast(anc)
                }
            }
        }

        val toDelete = candidates
            .filter { it.ref !in keptRefs }
            .sortedWith(
                compareByDescending<UnifiedManifest> { it.folderMeta?.backupType == FolderBackupType.INCREMENTAL }
                    .thenByDescending { it.createdAtMs }
            )
        var removed = 0
        toDelete.forEach { rec ->
            if (unified.deleteBackup(rec.ref)) removed++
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
            var completed = false
            try {
                val zipFile = File(outDir, "path.zip")
                val tmpZipFile = File(outDir, ".path.zip.${UUID.randomUUID().toString().take(8)}.tmp")
                onProgress(15, "scanning", displayName)

                val cacheNames = setOf("cache", "code_cache", ".thumbnails", "thumbnails", "tmp", "temp")
                val emptySubDirs = mutableListOf<Pair<String, Long>>()
                val files = mutableListOf<File>()
                if (src.isFile) {
                    files.add(src)
                } else {
                    fun scanDir(dir: File, relBase: String): Boolean {
                        val children = dir.listFiles()?.sortedBy { it.name }
                            ?: throw java.io.IOException("ERR_PERMISSION: Cannot list directory: ${dir.absolutePath}")
                        var hasAnyEntry = false
                        for (child in children) {
                            val n = child.name
                            if (!includeHidden && n.startsWith(".")) continue
                            if (child.isDirectory) {
                                if (skipCache && n.lowercase(Locale.US) in cacheNames) continue
                                val childRel = if (relBase.isEmpty()) n else "$relBase/$n"
                                val childHadEntries = scanDir(child, childRel)
                                if (!childHadEntries) {
                                    emptySubDirs.add(childRel to child.lastModified())
                                }
                                hasAnyEntry = true
                            } else if (child.isFile && child.canRead()) {
                                if (skipCache && n.endsWith(".tmp", ignoreCase = true)) continue
                                files.add(child)
                                hasAnyEntry = true
                            }
                        }
                        return hasAnyEntry
                    }
                    scanDir(src, "")
                }

                val startMs = System.currentTimeMillis()
                val noComp = CompressionCodec.fromApiKey(compression) == CompressionCodec.NONE
                FileOutputStream(tmpZipFile).use { fos ->
                    ZipOutputStream(BufferedOutputStream(fos)).use { zos ->
                        zos.setLevel(if (noComp) java.util.zip.Deflater.NO_COMPRESSION else java.util.zip.Deflater.BEST_SPEED)
                        // Empty root folder writes an authentic 0-entry ZIP (never a synthetic "<folderName>/" entry
                        // that would create a bogus nested subfolder on restore); nested empty subdirectories ARE preserved.
                        for ((relDir, mtime) in emptySubDirs) {
                            val dirEntry = ZipEntry("${relDir.trimEnd('/')}/").apply {
                                if (preserveTimestamps && mtime > 0L) time = mtime
                            }
                            zos.putNextEntry(dirEntry)
                            zos.closeEntry()
                        }
                        if (files.isEmpty()) {
                            onProgress(75, "archiving", src.name)
                        } else {
                            files.forEachIndexed { idx, file ->
                                val rel = if (src.isFile) file.name else file.relativeTo(src).path.replace('\\', '/')
                                val entry = ZipEntry(rel).apply {
                                    if (preserveTimestamps) time = file.lastModified()
                                }
                                zos.putNextEntry(entry)
                                BufferedInputStream(FileInputStream(file)).use { it.copyTo(zos, 64 * 1024) }
                                zos.closeEntry()
                                onProgress(20 + ((idx + 1) * 55 / files.size.coerceAtLeast(1)), "archiving", rel)
                            }
                        }
                        zos.finish()
                        zos.flush()
                        fos.flush()
                        runCatching { fos.fd.sync() }
                    }
                }
                RevPosixFs.atomicReplaceFile(tmpZipFile, zipFile, fsyncFile = false)

                val encrypted = passphrase.isNotBlank()
                val finalFile = if (encrypted) {
                    onProgress(80, "encrypting", "aes-256-gcm")
                    val enc = File(outDir, "path.zip.rvb2")
                    val tmpEnc = File(outDir, ".path.zip.rvb2.${UUID.randomUUID().toString().take(8)}.tmp")
                    try {
                        encryptFileAesGcm(zipFile, tmpEnc, passphrase)
                        RevPosixFs.atomicReplaceFile(tmpEnc, enc, fsyncFile = true)
                    } finally {
                        if (tmpEnc.exists()) runCatching { tmpEnc.delete() }
                    }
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
                completed = true
                committed.toPathBackupRecord()
            } finally {
                if (!completed && outDir.exists()) {
                    runCatching { outDir.deleteRecursively() }
                }
            }
        }.onFailure { if (it is CancellationException) throw it }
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
            val initialMf = unified.inspectBackupWithStoredKeys(dir, BackupKind.FOLDER, passphrase)
                ?: unified.inspectBackup(ref, passphrase)
                ?: error("ERR_BAD_REF: Path manifest missing")
            val candidatePasses = store.resolveCandidatePasswords(initialMf.scopeId.ifBlank { "folder" }, passphrase)
            val targetPath = customTargetPath.ifBlank { initialMf.folderMeta?.sourcePath.orEmpty() }
            if (targetPath.isBlank()) error("ERR_BAD_REF: Source path missing in manifest")

            // Delegate incremental folder backups (including deletion-only deltas with no archiveFile) to chain restore
            if (initialMf.folderMeta?.engine == "revcore-incremental" || File(dir, "file_index.json").exists()) {
                val primaryPass = passphrase.ifBlank { candidatePasses.firstOrNull().orEmpty() }
                val count = RevFolderIncrementalEngine.restoreIncrementalChain(
                    ref = ref,
                    targetDir = File(targetPath),
                    passphrase = if (initialMf.encrypted) primaryPass else "",
                    strategy = strategy,
                    candidatePassphrases = candidatePasses
                ) { pct, item ->
                    onProgress(pct, "restoring", item)
                }
                onProgress(100, "restored", targetPath)
                appendAudit("path-restore", targetPath, "ok", "Restored incremental chain ($count entries)", "ERR_NONE")
                return@runCatching "Restored $count file(s) to $targetPath"
            }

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
                archiveName.endsWith(".tar.gz") || archiveName.endsWith(".tar.gz.rvb2") ||
                archiveName.endsWith(".tar") || archiveName.endsWith(".tar.rvb2")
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
                        return@runCatching "Restored 0 file(s) to $targetPath"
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
                val cleanSync = strategy == FolderRestoreStrategy.CLEAN_SYNC
                val skipExisting = strategy == FolderRestoreStrategy.MISSING_ONLY
                val preserveTimestamps = mf.folderMeta?.preserveTimestamps ?: true
                val expectedZipPaths = HashSet<String>()
                fun markExpected(relPath: String) {
                    var cur = relPath.trim('/').replace('\\', '/')
                    while (cur.isNotEmpty()) {
                        if (!expectedZipPaths.add(cur)) break
                        cur = cur.substringBeforeLast('/', "")
                    }
                }
                var count = 0
                var sawAnyEntry = false
                val singleLegacyEmptyDir = "${targetDir.name.trimEnd('/')}/"
                onProgress(65, "restoring", targetPath)
                ZipInputStream(BufferedInputStream(FileInputStream(tempZip))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val entryNameNorm = entry.name.replace('\\', '/').trimStart('/')
                        // Guard against legacy 1-entry "<folderName>/" empty-folder placeholder creating a bogus nested subfolder
                        if (entry.isDirectory && !sawAnyEntry && entryNameNorm == singleLegacyEmptyDir) {
                            val next = zis.nextEntry
                            if (next == null) {
                                break
                            }
                            // There are more entries, so it really was a subdirectory named after parent
                            sawAnyEntry = true
                            val outFirst = SecurityValidators.requirePathUnderTarget(targetDir, entryNameNorm)
                            outFirst.mkdirs()
                            markExpected(entryNameNorm)
                            entry = next
                            continue
                        }
                        sawAnyEntry = true
                        val out = SecurityValidators.requirePathUnderTarget(targetDir, entryNameNorm)
                        markExpected(entryNameNorm)
                        if (!entry.isDirectory) {
                            if (!(skipExisting && out.exists())) {
                                out.parentFile?.mkdirs()
                                val tmpOut = File(out.parentFile ?: targetDir, ".${out.name}.${UUID.randomUUID().toString().take(8)}.tmp")
                                var wroteOk = false
                                try {
                                    FileOutputStream(tmpOut).use { fos ->
                                        zis.copyTo(fos, 64 * 1024)
                                        fos.flush()
                                        runCatching { fos.fd.sync() }
                                    }
                                    if (preserveTimestamps && entry.time > 0L) {
                                        runCatching { tmpOut.setLastModified(entry.time) }
                                    }
                                    RevPosixFs.atomicReplaceFile(tmpOut, out, fsyncFile = false)
                                    wroteOk = true
                                } finally {
                                    if (!wroteOk && tmpOut.exists()) runCatching { tmpOut.delete() }
                                }
                                count++
                            }
                        } else {
                            out.mkdirs()
                            if (preserveTimestamps && entry.time > 0L && !(skipExisting && out.exists())) {
                                runCatching { out.setLastModified(entry.time) }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
                // Swift FULL_RESTORE parity: prune extraneous files/directories ONLY after extraction succeeds
                if (cleanSync) {
                    fun pruneZipTarget(curDir: File, relBase: String) {
                        val children = curDir.listFiles() ?: return
                        for (child in children) {
                            val rel = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                            if (child.isDirectory && !RevPosixFs.isSymlink(child)) {
                                pruneZipTarget(child, rel)
                                if (rel !in expectedZipPaths) {
                                    RevPosixFs.deleteRecursivelyNoFollow(child)
                                }
                            } else if (rel !in expectedZipPaths) {
                                RevPosixFs.deleteRecursivelyNoFollow(child)
                            }
                        }
                    }
                    pruneZipTarget(targetDir, "")
                }
                onProgress(100, "restored", targetPath)
                appendAudit("path-restore", targetPath, "ok", "Restored $count file(s)", "ERR_NONE")
                "Restored $count file(s) to $targetPath"
            } finally {
                if (encrypted) tempZip.delete()
            }
        }.onFailure { if (it is CancellationException) throw it }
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
        }.onFailure { if (it is CancellationException) throw it }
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
                obj.optJSONObject("config")?.let { RevPosixFs.writeTextAtomic(configFile, it.toString(2)) }
                obj.optJSONArray("dests")?.let { RevPosixFs.writeTextAtomic(destsFile, it.toString(2)) }
                obj.optJSONArray("remotes")?.let { RevPosixFs.writeTextAtomic(remotesFile, it.toString(2)) }
                obj.optJSONArray("schedules")?.let { RevPosixFs.writeTextAtomic(schedulesFile, it.toString(2)) }
                store.importCredentialsBundleSync(obj.optJSONObject("creds"))
                appendAudit("config-import", enc.name, "ok", "Merged encrypted config archive", "ERR_NONE")
                "Imported configuration from ${enc.name}"
            } finally {
                tmpPlain.delete()
            }
        }.onFailure { if (it is CancellationException) throw it }
    }
}
