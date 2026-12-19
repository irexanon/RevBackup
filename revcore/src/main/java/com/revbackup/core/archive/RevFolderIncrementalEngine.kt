package com.revbackup.core.archive

import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.model.FolderRestoreStrategy
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderBackupType
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedBackupStore
import com.revbackup.core.store.UnifiedFolderMeta
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Incremental Base + Delta chain engine for local folders.
 * Emits unified v3 `manifest.json` and `file_index.json`, resolves parent/base chains by sibling
 * backup ID (surviving backup store relocation), uses millisecond mtime precision + SHA-256,
 * parses JSON with a real RFC-8259 recursive-descent parser, verifies archive SHA-256 during
 * chain restore, and propagates `deleted_paths` deletion failures.
 */
object RevFolderIncrementalEngine {
    private const val INDEX_FILE = "file_index.json"
    private const val MANIFEST_FILE = "manifest.json"

    data class TrackedFile(
        val relPath: String,
        val size: Long,
        val mtimeSec: Long,
        val sha256: String,
        val mtimeMs: Long = 0L
    )

    data class IncrementalCreateResult(
        val outDir: File,
        val isDelta: Boolean,
        val baseRef: String,
        val changedFiles: Int,
        val unchangedSkipped: Int,
        val deletedPaths: List<String>,
        val archiveFile: File?,
        val manifest: UnifiedManifest? = null,
        val noChanges: Boolean = false,
        val filesAdded: List<String> = emptyList(),
        val filesModified: List<String> = emptyList(),
        val directoriesDeleted: List<String> = emptyList()
    )

    data class ChainValidationResult(
        val valid: Boolean,
        val chain: List<File>,
        val missingFiles: List<String> = emptyList(),
        val message: String = ""
    )

    private data class IncManifest(
        val sourcePath: String = "",
        val createdAt: String = "",
        val createdAtMs: Long = 0L,
        val engine: String = "",
        val kind: String = "",
        val backupType: String = "",
        val backupId: String = "",
        val baseBackupId: String = "",
        val parentBackupId: String = "",
        val baseRef: String = "",
        val parentRef: String = "",
        val archiveFile: String = "",
        val archiveSha256: String = "",
        val deletedPaths: List<String> = emptyList(),
        val filesAdded: List<String> = emptyList(),
        val filesModified: List<String> = emptyList(),
        val directoriesDeleted: List<String> = emptyList()
    ) {
        val isBaseSnapshot: Boolean
            get() = backupType.equals("BASE", ignoreCase = true) || kind == "BaseBackup"
    }

    suspend fun createUnifiedIncrementalBackup(
        sourceDir: File,
        unifiedStore: UnifiedBackupStore,
        passphrase: String = "",
        candidatePassphrases: List<String> = emptyList(),
        compression: String = "zstd:1",
        includeHidden: Boolean = true,
        excludeCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        forceBase: Boolean = false,
        skipIfNoChanges: Boolean = true,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): IncrementalCreateResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Folder not found: ${sourceDir.absolutePath}"
        }
        val folderId = UnifiedManifestCodec.computeFolderId(sourceDir.absolutePath)
        val scopeRoot = unifiedStore.scopeRoot(BackupKind.FOLDER, folderId)
        val allCandidates = buildCandidateList(passphrase, candidatePassphrases)
        val latestFromStore = if (forceBase) {
            null
        } else {
            unifiedStore.listFolderUnifiedBackups(folderId)
                .filter { mf ->
                    val fm = mf.folderMeta
                    fm?.engine == "revcore-incremental" && File(mf.ref, INDEX_FILE).exists()
                }
                .maxByOrNull { it.createdAtMs }
                ?.let { File(it.ref) }
        }
        val outDir = unifiedStore.allocateBackupDir(BackupKind.FOLDER, folderId)
        var completed = false
        try {
            val result = createIncrementalInternal(
                sourceDir = sourceDir,
                outDir = outDir,
                latestOverride = latestFromStore,
                searchRoot = scopeRoot,
                folderId = folderId,
                passphrase = passphrase,
                candidatePassphrases = allCandidates,
                compression = compression,
                includeHidden = includeHidden,
                excludeCache = excludeCache,
                preserveTimestamps = preserveTimestamps,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
                forceBase = forceBase,
                skipIfNoChanges = skipIfNoChanges,
                onProgress = onProgress
            )
            if (result.noChanges) {
                runCatching { outDir.deleteRecursively() }
                val existingMf = unifiedStore.inspectBackupWithStoredKeys(result.outDir, BackupKind.FOLDER, passphrase)
                completed = true
                return result.copy(manifest = existingMf ?: result.manifest)
            }
            val committed = result.manifest?.let { unifiedStore.commitBackup(outDir, it, passphrase) }
            completed = true
            return result.copy(manifest = committed ?: result.manifest)
        } catch (t: Throwable) {
            if (!completed) runCatching { outDir.deleteRecursively() }
            if (t is CancellationException) throw t
            throw t
        }
    }

    fun createIncrementalBackup(
        sourceDir: File,
        pathBackupsRoot: File,
        slug: String,
        passphrase: String = "",
        candidatePassphrases: List<String> = emptyList(),
        compression: String = "zstd:1",
        includeHidden: Boolean = true,
        excludeCache: Boolean = true,
        preserveTimestamps: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        forceBase: Boolean = false,
        skipIfNoChanges: Boolean = true,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): IncrementalCreateResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Folder not found: ${sourceDir.absolutePath}"
        }
        val nowMs = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowMs))
        var candidate = File(pathBackupsRoot, "${slug}_$stamp")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(pathBackupsRoot, "${slug}_${stamp}_$suffix")
            suffix++
        }
        val allCandidates = buildCandidateList(passphrase, candidatePassphrases)
        val latest = if (forceBase) null else findLatestForSource(pathBackupsRoot, sourceDir.absolutePath, allCandidates)
        candidate.mkdirs()
        var completed = false
        try {
            val res = createIncrementalInternal(
                sourceDir = sourceDir,
                outDir = candidate,
                latestOverride = latest,
                searchRoot = pathBackupsRoot,
                folderId = UnifiedManifestCodec.computeFolderId(sourceDir.absolutePath),
                passphrase = passphrase,
                candidatePassphrases = allCandidates,
                compression = compression,
                includeHidden = includeHidden,
                excludeCache = excludeCache,
                preserveTimestamps = preserveTimestamps,
                includeGlobs = includeGlobs,
                excludeGlobs = excludeGlobs,
                forceBase = forceBase,
                skipIfNoChanges = skipIfNoChanges,
                onProgress = onProgress
            )
            if (res.noChanges) {
                runCatching { candidate.deleteRecursively() }
            }
            completed = true
            return res
        } finally {
            if (!completed && candidate.exists()) {
                runCatching { candidate.deleteRecursively() }
            }
        }
    }

    private fun createIncrementalInternal(
        sourceDir: File,
        outDir: File,
        latestOverride: File?,
        searchRoot: File,
        folderId: String,
        passphrase: String,
        candidatePassphrases: List<String>,
        compression: String,
        includeHidden: Boolean,
        excludeCache: Boolean,
        preserveTimestamps: Boolean,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
        forceBase: Boolean,
        skipIfNoChanges: Boolean,
        onProgress: (percent: Int, currentItem: String) -> Unit
    ): IncrementalCreateResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Folder not found: ${sourceDir.absolutePath}"
        }
        val startMs = System.currentTimeMillis()
        val latest = if (forceBase) {
            null
        } else {
            latestOverride ?: findLatestForSource(searchRoot, sourceDir.absolutePath, candidatePassphrases)
        }
        val hasPrevIndexFile = latest != null && File(latest, INDEX_FILE).exists()
        val prevIndex = if (hasPrevIndexFile) readIndex(File(latest!!, INDEX_FILE)) else emptyMap()
        val prevManifest = latest?.let { readManifest(File(it, MANIFEST_FILE), passphrase, candidatePassphrases) }
        val prevBaseId = prevManifest?.baseBackupId?.takeIf { it.isNotBlank() }
            ?: prevManifest?.baseRef?.takeIf { it.isNotBlank() }?.let { File(it).name }
            ?: latest?.name.orEmpty()
        val resolvedBaseDir: File? = resolveRelativeOrFallbackDir(
            parentDir = outDir.parentFile ?: latest?.parentFile ?: searchRoot,
            backupId = prevBaseId,
            legacyAbsRef = prevManifest?.baseRef.orEmpty().ifBlank { latest?.absolutePath.orEmpty() }
        )
        val prevValidation = if (latest != null) validateChain(latest, passphrase, candidatePassphrases) else null

        val currentFiles = mutableMapOf<String, TrackedFile>()
        val changedRelPaths = linkedSetOf<String>()
        val filesAdded = mutableListOf<String>()
        val filesModified = mutableListOf<String>()

        fun walk(dir: File, relBase: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (!includeHidden && child.name.startsWith(".")) continue
                if (excludeCache && relBase.isEmpty() && child.name in setOf("cache", "code_cache")) continue
                val relPath = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                if (excludeGlobs.any { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                val st = RevPosixFs.stat(child)
                if (st.isSpecial) continue
                when {
                    st.isSymlink -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                        val target = st.symlinkTarget.orEmpty()
                        if (!RevSecurityGuards.isSafeSymlinkTarget(sourceDir, child, target)) continue
                        val linkSig = "symlink:" + java.security.MessageDigest.getInstance("SHA-256")
                            .digest(target.toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it) }
                        val prev = prevIndex[relPath]
                        currentFiles[relPath] = TrackedFile(relPath, 0L, st.mtimeSec, linkSig, child.lastModified())
                        if (prev == null) {
                            changedRelPaths.add(relPath)
                            filesAdded.add(relPath)
                        } else if (prev.sha256 != linkSig) {
                            changedRelPaths.add(relPath)
                            filesModified.add(relPath)
                        }
                    }
                    st.isDir -> {
                        val beforeCount = currentFiles.size
                        walk(child, relPath)
                        // Track empty directories explicitly so they survive incremental backup & restore
                        if (currentFiles.size == beforeCount) {
                            val includeDir = includeGlobs.isEmpty() ||
                                includeGlobs.any { pat ->
                                    RevSecurityGuards.matchesGlob(relPath, pat) || pat.startsWith("$relPath/") || pat.startsWith("**")
                                }
                            if (includeDir) {
                                val prev = prevIndex[relPath]
                                currentFiles[relPath] = TrackedFile(relPath, 0L, st.mtimeSec, "dir", child.lastModified())
                                if (prev == null || prev.sha256 != "dir") {
                                    changedRelPaths.add(relPath)
                                }
                            }
                        }
                    }
                    else -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                        val prev = prevIndex[relPath]
                        val fileMtimeMs = child.lastModified()
                        // Only skip hashing when millisecond mtime is recorded and matches exactly
                        // (and file is not modified within the same coarse filesystem tick as the previous backup).
                        val canTrustMtime = prev != null &&
                            prev.size == st.size &&
                            prev.mtimeMs > 0L &&
                            fileMtimeMs > 0L &&
                            prev.mtimeMs == fileMtimeMs &&
                            (startMs - fileMtimeMs) > 2000L &&
                            !prev.sha256.startsWith("symlink:") &&
                            prev.sha256 != "dir"
                        val sha = if (canTrustMtime) {
                            prev.sha256
                        } else {
                            RevSecurityGuards.computeSha256(child)
                        }
                        currentFiles[relPath] = TrackedFile(relPath, st.size, st.mtimeSec, sha, fileMtimeMs)
                        if (prev == null) {
                            changedRelPaths.add(relPath)
                            filesAdded.add(relPath)
                        } else if (prev.sha256 != sha) {
                            changedRelPaths.add(relPath)
                            filesModified.add(relPath)
                        }
                    }
                }
            }
        }
        walk(sourceDir, "")

        val deletedPaths = prevIndex.keys.filter { it !in currentFiles }.sorted()
        val directoriesDeleted = deletedPaths.filter { prevIndex[it]?.sha256 == "dir" }
        // Empty-folder BASE backups legitimately have prevIndex.isEmpty(); use hasPrevIndexFile + prevManifest!
        val isDelta = !forceBase &&
            hasPrevIndexFile &&
            prevManifest != null &&
            resolvedBaseDir != null &&
            resolvedBaseDir.exists() &&
            (prevValidation?.valid == true)

        val baseBackupId = if (isDelta) prevBaseId.ifBlank { resolvedBaseDir!!.name } else outDir.name
        val parentBackupId = if (isDelta) latest?.name.orEmpty() else ""
        val baseRef = if (isDelta) resolvedBaseDir!!.absolutePath else outDir.absolutePath
        val parentRef = parentBackupId

        // Match Swift BackupResult$NoChange: when an incremental run detects zero file/directory changes,
        // do not write a redundant empty incremental backup directory.
        if (isDelta && skipIfNoChanges && changedRelPaths.isEmpty() && deletedPaths.isEmpty() && latest != null) {
            onProgress(100, latest.name)
            return IncrementalCreateResult(
                outDir = latest,
                isDelta = true,
                baseRef = baseRef,
                changedFiles = 0,
                unchangedSkipped = currentFiles.size,
                deletedPaths = emptyList(),
                archiveFile = null,
                manifest = null,
                noChanges = true
            )
        }

        // Guarantee strictly monotonic timestamp relative to parent manifest (Swift ManifestManager parity)
        val nowMs = maxOf(System.currentTimeMillis(), (prevManifest?.createdAtMs ?: 0L) + 1L)

        var archiveFile: File? = null
        val encrypted = passphrase.isNotBlank()
        val resolvedCodec = RevArchiveEngine.resolveCodecName(compression)
        if (!isDelta || changedRelPaths.isNotEmpty()) {
            val ext = RevArchiveEngine.archiveExtensionForCodec(resolvedCodec, encrypted)
            val arcName = "path.$ext"
            val targetArc = File(outDir, arcName)
            RevArchiveEngine.packTreesToArchive(
                sources = listOf(
                    RevArchiveEngine.TreeSource(
                        rootDir = sourceDir,
                        archivePrefix = "",
                        excludeCache = excludeCache,
                        includeGlobs = if (isDelta) emptyList() else includeGlobs,
                        excludeGlobs = excludeGlobs,
                        exactPaths = if (isDelta) changedRelPaths else emptySet()
                    )
                ),
                outArchiveFile = targetArc,
                passphrase = passphrase,
                zstdLevel = RevArchiveEngine.resolveZstdLevel(compression, 1),
                codec = resolvedCodec,
                onProgress = { pct, item, _, _ -> onProgress(pct, item) }
            )
            archiveFile = targetArc
        }

        writeIndex(File(outDir, INDEX_FILE), currentFiles.values.sortedBy { it.relPath })
        val createdAtIso = UnifiedManifestCodec.formatMsToIso(nowMs)
        val arcSha = archiveFile?.let { RevSecurityGuards.computeSha256(it) }.orEmpty()
        val sortedAdded = filesAdded.sorted()
        val sortedModified = filesModified.sorted()
        val part = UnifiedBackupPart(
            partId = if (isDelta) "folder_incremental" else "folder_base",
            archiveFile = archiveFile?.name.orEmpty(),
            sha256 = arcSha,
            sizeBytes = archiveFile?.length() ?: 0L,
            status = PartStatus.SUCCESS,
            durationMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            sourcePath = sourceDir.absolutePath
        )
        val manifest = UnifiedManifest(
            backupId = outDir.name,
            ref = outDir.absolutePath,
            kind = BackupKind.FOLDER,
            scopeId = folderId,
            title = sourceDir.name.ifBlank { folderId },
            createdAt = createdAtIso,
            createdAtMs = nowMs,
            mode = if (isDelta) "incremental" else "base",
            compression = resolvedCodec,
            encrypted = encrypted,
            sizeBytes = archiveFile?.length() ?: 0L,
            parts = listOf(part),
            folderMeta = UnifiedFolderMeta(
                folderId = folderId,
                displayName = sourceDir.name.ifBlank { folderId },
                sourcePath = sourceDir.absolutePath,
                backupType = if (isDelta) FolderBackupType.INCREMENTAL else FolderBackupType.BASE,
                parentBackupId = parentBackupId,
                baseBackupId = baseBackupId,
                baseRef = baseBackupId,
                parentRef = parentBackupId,
                changedCount = changedRelPaths.size,
                addedCount = sortedAdded.size,
                modifiedCount = sortedModified.size,
                unchangedSkipped = (currentFiles.size - changedRelPaths.size).coerceAtLeast(0),
                filesAdded = sortedAdded,
                filesModified = sortedModified,
                deletedPaths = deletedPaths,
                directoriesDeleted = directoriesDeleted,
                includeHidden = includeHidden,
                skipCache = excludeCache,
                preserveTimestamps = preserveTimestamps,
                engine = "revcore-incremental"
            )
        )
        val deletedJson = deletedPaths.joinToString(",") { jsonStr(it) }
        val addedJson = sortedAdded.joinToString(",") { jsonStr(it) }
        val modifiedJson = sortedModified.joinToString(",") { jsonStr(it) }
        val dirsDeletedJson = directoriesDeleted.joinToString(",") { jsonStr(it) }
        val arcName = archiveFile?.name.orEmpty()
        val arcSize = archiveFile?.length() ?: 0L
        val bType = if (isDelta) "INCREMENTAL" else "BASE"
        val partJson = buildString {
            append("{")
            append("\"part_id\":").append(jsonStr(part.partId)).append(",")
            append("\"type\":").append(jsonStr(part.partId)).append(",")
            append("\"archive\":").append(jsonStr(arcName)).append(",")
            append("\"archive_file\":").append(jsonStr(arcName)).append(",")
            append("\"sha256\":").append(jsonStr(arcSha)).append(",")
            append("\"size\":").append(arcSize).append(",")
            append("\"size_bytes\":").append(arcSize).append(",")
            append("\"status\":\"SUCCESS\",")
            append("\"duration_ms\":").append(part.durationMs).append(",")
            append("\"source_path\":").append(jsonStr(sourceDir.absolutePath))
            append("}")
        }
        val manifestJsonText = buildString {
            append("{\n")
            append("  \"schema_version\": 3,\n")
            append("  \"format_version\": 3,\n")
            append("  \"backup_id\": ").append(jsonStr(outDir.name)).append(",\n")
            append("  \"kind\": \"FOLDER\",\n")
            append("  \"scope_id\": ").append(jsonStr(folderId)).append(",\n")
            append("  \"folder_id\": ").append(jsonStr(folderId)).append(",\n")
            append("  \"display_name\": ").append(jsonStr(sourceDir.name.ifBlank { folderId })).append(",\n")
            append("  \"title\": ").append(jsonStr(sourceDir.name.ifBlank { folderId })).append(",\n")
            append("  \"source_path\": ").append(jsonStr(sourceDir.absolutePath)).append(",\n")
            append("  \"created_at\": ").append(jsonStr(createdAtIso)).append(",\n")
            append("  \"created_at_ms\": ").append(nowMs).append(",\n")
            append("  \"engine\": \"revcore-incremental\",\n")
            append("  \"mode\": ").append(jsonStr(if (isDelta) "incremental" else "base")).append(",\n")
            append("  \"backup_type\": ").append(jsonStr(bType)).append(",\n")
            append("  \"parent_backup_id\": ").append(jsonStr(parentBackupId)).append(",\n")
            append("  \"base_backup_id\": ").append(jsonStr(baseBackupId)).append(",\n")
            append("  \"base_ref\": ").append(jsonStr(baseBackupId)).append(",\n")
            append("  \"parent_ref\": ").append(jsonStr(parentRef)).append(",\n")
            append("  \"encrypted\": ").append(encrypted).append(",\n")
            append("  \"compression\": ").append(jsonStr(resolvedCodec)).append(",\n")
            append("  \"run_status\": \"SUCCESS\",\n")
            append("  \"archive_file\": ").append(jsonStr(arcName)).append(",\n")
            append("  \"sha256\": ").append(jsonStr(arcSha)).append(",\n")
            append("  \"size_bytes\": ").append(arcSize).append(",\n")
            append("  \"changed_count\": ").append(changedRelPaths.size).append(",\n")
            append("  \"added_count\": ").append(sortedAdded.size).append(",\n")
            append("  \"modified_count\": ").append(sortedModified.size).append(",\n")
            append("  \"unchanged_skipped\": ").append((currentFiles.size - changedRelPaths.size).coerceAtLeast(0)).append(",\n")
            append("  \"files_added\": [").append(addedJson).append("],\n")
            append("  \"files_modified\": [").append(modifiedJson).append("],\n")
            append("  \"deleted_paths\": [").append(deletedJson).append("],\n")
            append("  \"directories_deleted\": [").append(dirsDeletedJson).append("],\n")
            append("  \"parts\": [").append(partJson).append("],\n")
            append("  \"items_meta\": [").append(partJson).append("]\n")
            append("}\n")
        }
        writeAtomicText(File(outDir, MANIFEST_FILE), manifestJsonText)

        onProgress(100, outDir.name)
        return IncrementalCreateResult(
            outDir = outDir,
            isDelta = isDelta,
            baseRef = baseRef,
            changedFiles = changedRelPaths.size,
            unchangedSkipped = (currentFiles.size - changedRelPaths.size).coerceAtLeast(0),
            deletedPaths = deletedPaths,
            archiveFile = archiveFile,
            manifest = manifest,
            noChanges = false,
            filesAdded = sortedAdded,
            filesModified = sortedModified,
            directoriesDeleted = directoriesDeleted
        )
    }

    /**
     * Validates that the incremental backup chain from BASE -> ... -> [leafDir] has no cycles,
     * begins at a BASE backup, and contains every referenced archive file on disk.
     * Resolves parent backup IDs as siblings FIRST so moving the backup store keeps chains valid.
     */
    fun validateChain(
        leafDir: File,
        passphrase: String = "",
        candidatePassphrases: List<String> = emptyList()
    ): ChainValidationResult {
        if (!leafDir.exists() || !leafDir.isDirectory) {
            return ChainValidationResult(
                valid = false,
                chain = emptyList(),
                missingFiles = listOf(leafDir.absolutePath),
                message = "Backup folder missing: ${leafDir.name}"
            )
        }
        val allCandidates = buildCandidateList(passphrase, candidatePassphrases)
        val chainReversed = mutableListOf<File>()
        val missing = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var cursor: File? = leafDir
        var reachedBase = false
        var childCreatedMs: Long? = null
        var childName: String = ""

        while (cursor != null) {
            val canon = runCatching { cursor.canonicalPath }.getOrDefault(cursor.absolutePath)
            if (!seen.add(canon)) {
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    message = "Incremental backup chain contains a cycle at ${cursor.name}"
                )
            }
            if (!cursor.exists() || !cursor.isDirectory) {
                missing += cursor.absolutePath
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    missingFiles = missing,
                    message = "Missing ancestor backup directory: ${cursor.name}"
                )
            }
            val mf = readManifest(File(cursor, MANIFEST_FILE), passphrase, allCandidates)
            if (mf == null) {
                missing += File(cursor, MANIFEST_FILE).absolutePath
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    missingFiles = missing,
                    message = "Missing manifest in backup ${cursor.name}"
                )
            }
            val prevChildMs = childCreatedMs
            if (prevChildMs != null && prevChildMs > 0L && mf.createdAtMs > 0L && prevChildMs < mf.createdAtMs) {
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    message = "Timestamp not monotonic: $childName ($prevChildMs) < ${cursor.name} (${mf.createdAtMs})"
                )
            }
            childCreatedMs = mf.createdAtMs
            childName = cursor.name

            if (mf.archiveFile.isNotBlank()) {
                val arc = File(cursor, mf.archiveFile)
                if (!arc.exists() || !arc.isFile) {
                    missing += arc.absolutePath
                }
            } else if (mf.isBaseSnapshot) {
                missing += "${cursor.name}/archive"
            }
            chainReversed.add(cursor)
            if (mf.isBaseSnapshot) {
                reachedBase = true
                break
            }
            if (mf.parentBackupId.isBlank() && mf.parentRef.isBlank()) {
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    missingFiles = missing,
                    message = "Incremental backup missing parentBackupId: ${cursor.name}"
                )
            }
            cursor = resolveRelativeOrFallbackDir(
                parentDir = cursor.parentFile,
                backupId = mf.parentBackupId,
                legacyAbsRef = mf.parentRef
            )
        }

        if (!reachedBase) {
            return ChainValidationResult(
                valid = false,
                chain = emptyList(),
                missingFiles = missing,
                message = "Incremental chain does not reach a valid BASE backup."
            )
        }
        if (missing.isNotEmpty()) {
            return ChainValidationResult(
                valid = false,
                chain = chainReversed.reversed(),
                missingFiles = missing,
                message = "Broken incremental chain: missing ${missing.joinToString(", ")}"
            )
        }
        return ChainValidationResult(
            valid = true,
            chain = chainReversed.reversed(),
            message = "Chain valid (${chainReversed.size} step(s))"
        )
    }

    /**
     * Validates and replays BaseBackup -> ... -> target IncrementalBackup in chronological order,
     * verifying every archive's SHA-256 checksum before unpacking, applying deltas, removing
     * files recorded in `deleted_paths`, and honouring [FolderRestoreStrategy]:
     * - [FolderRestoreStrategy.MISSING_ONLY]: preserves all files already present in [targetDir] before restore.
     * - [FolderRestoreStrategy.OVERWRITE]: overwrites backed-up files and replays chain `deleted_paths` without touching untracked extraneous files.
     * - [FolderRestoreStrategy.CLEAN_SYNC] (Swift `FULL_RESTORE`): extracts first and removes extraneous files/directories ONLY after all steps complete without error.
     */
    fun restoreIncrementalChain(
        ref: String,
        targetDir: File,
        passphrase: String = "",
        strategy: FolderRestoreStrategy = FolderRestoreStrategy.OVERWRITE,
        candidatePassphrases: List<String> = emptyList(),
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): Int {
        val allCandidates = buildCandidateList(passphrase, candidatePassphrases)
        val leafDir = File(ref)
        val validation = validateChain(leafDir, passphrase, allCandidates)
        require(validation.valid && validation.chain.isNotEmpty()) {
            "ERR_CHAIN_INVALID: ${validation.message.ifBlank { "Incremental backup chain empty or invalid for $ref" }}"
        }
        val chain = validation.chain

        // Pre-verify every archive's SHA-256 and resolve working passphrase across the chain BEFORE modifying targetDir
        data class StepPlan(
            val stepDir: File,
            val mf: IncManifest,
            val archivePassphrase: String
        )

        val stepPlans = chain.map { stepDir ->
            val mf = readManifest(File(stepDir, MANIFEST_FILE), passphrase, allCandidates)
                ?: throw IOException("ERR_CHAIN_INVALID: Missing or corrupt manifest in ${stepDir.name}")
            var stepPass = passphrase
            if (mf.archiveFile.isNotBlank()) {
                val arcFile = File(stepDir, mf.archiveFile)
                if (!arcFile.exists()) {
                    throw IOException("ERR_NOT_FOUND: Missing chain archive ${arcFile.absolutePath}")
                }
                if (mf.archiveSha256.isNotBlank()) {
                    val actualSha = RevSecurityGuards.computeSha256(arcFile)
                    if (!actualSha.equals(mf.archiveSha256.trim(), ignoreCase = true)) {
                        throw SecurityException(
                            "ERR_CHECKSUM_MISMATCH: Chain archive '${arcFile.name}' SHA-256 mismatch (expected ${mf.archiveSha256}, got $actualSha)"
                        )
                    }
                }
                if (RevVaultCrypto.isEncryptedContainer(arcFile)) {
                    stepPass = RevPasswordKeyring.resolveWorkingPassphrase(arcFile, allCandidates)?.first
                        ?: passphrase.ifBlank { allCandidates.firstOrNull().orEmpty() }
                    if (stepPass.isBlank()) {
                        throw SecurityException("ERR_PASSPHRASE_REQUIRED: Passphrase required for encrypted chain archive '${arcFile.name}'")
                    }
                } else {
                    stepPass = ""
                }
            }
            StepPlan(stepDir, mf, stepPass)
        }

        val skipExistingMode = strategy == FolderRestoreStrategy.MISSING_ONLY
        val cleanSyncMode = strategy == FolderRestoreStrategy.CLEAN_SYNC
        val preExistingOnDisk: Set<String> = if (skipExistingMode && targetDir.exists()) {
            collectExistingRelativeFiles(targetDir)
        } else {
            emptySet()
        }

        targetDir.mkdirs()
        var totalEntries = 0
        stepPlans.forEachIndexed { idx, plan ->
            val (stepDir, mf, stepPass) = plan
            if (mf.archiveFile.isNotBlank()) {
                val arcFile = File(stepDir, mf.archiveFile)
                if (arcFile.exists()) {
                    val stats = try {
                        RevArchiveEngine.unpackArchiveToTargets(
                            archiveFile = arcFile,
                            targets = listOf(
                                RevArchiveEngine.RestoreTarget(
                                    archivePrefix = "",
                                    targetDir = targetDir,
                                    restoreSelinux = false,
                                    requireExplicitOwnership = false
                                )
                            ),
                            passphrase = stepPass,
                            cleanRestore = false,
                            skipExisting = false,
                            excludeRelPaths = preExistingOnDisk,
                            onProgress = { pct, item, _, _ ->
                                val overall = ((idx * 100) + pct) / chain.size.coerceAtLeast(1)
                                onProgress(overall, item)
                            }
                        )
                    } catch (e: IllegalStateException) {
                        if (e.message?.startsWith("ERR_EMPTY_ARCHIVE") == true) {
                            RevArchiveEngine.ArchiveStats(entriesProcessed = 0, bytesProcessed = 0L, encrypted = stepPass.isNotBlank())
                        } else {
                            throw e
                        }
                    }
                    totalEntries += stats.entriesProcessed
                }
            }
            mf.deletedPaths.forEach { rel ->
                if (rel.isNotBlank() && !(skipExistingMode && rel in preExistingOnDisk)) {
                    val dead = RevSecurityGuards.requirePathUnderTarget(targetDir, rel)
                    if (RevPosixFs.isReadableLinkOrFile(dead)) {
                        val deleted = RevPosixFs.deleteRecursivelyNoFollow(dead)
                        if (!deleted && RevPosixFs.isReadableLinkOrFile(dead)) {
                            throw IOException("ERR_DELETE_FAILED: Could not delete '$rel' during incremental restore")
                        }
                    }
                }
            }
        }

        // Swift FULL_RESTORE parity: remove extraneous files/directories ONLY after all chain steps succeed
        if (cleanSyncMode && targetDir.exists()) {
            val leafIndexFile = File(leafDir, INDEX_FILE)
            if (leafIndexFile.exists()) {
                val expectedSet = buildExpectedTreePaths(readIndex(leafIndexFile).keys)
                pruneExtraneousPaths(targetDir, "", expectedSet)
            }
        }

        onProgress(100, targetDir.name)
        return totalEntries
    }

    fun resolveChain(leafDir: File): List<File> = validateChain(leafDir).chain

    private fun buildCandidateList(primary: String, extras: List<String>): List<String> = buildList {
        if (primary.isNotBlank()) add(primary)
        for (p in extras) {
            if (p.isNotBlank() && p !in this) add(p)
        }
    }

    private fun collectExistingRelativeFiles(root: File): Set<String> {
        val out = HashSet<String>()
        fun walk(dir: File, relBase: String) {
            val children = dir.listFiles() ?: return
            for (child in children) {
                val rel = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
                val st = RevPosixFs.fastStat(child)
                if (st.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                    walk(child, rel)
                } else {
                    out.add(rel)
                }
            }
        }
        walk(root, "")
        return out
    }

    private fun buildExpectedTreePaths(leafRelPaths: Collection<String>): Set<String> {
        val expected = HashSet<String>(leafRelPaths.size * 2)
        for (p in leafRelPaths) {
            var cur = p.trim('/')
            while (cur.isNotEmpty()) {
                if (!expected.add(cur)) break
                cur = cur.substringBeforeLast('/', "")
            }
        }
        return expected
    }

    private fun pruneExtraneousPaths(dir: File, relBase: String, expectedPaths: Set<String>) {
        val children = dir.listFiles() ?: return
        for (child in children) {
            val rel = if (relBase.isEmpty()) child.name else "$relBase/${child.name}"
            val st = RevPosixFs.fastStat(child)
            if (st.kind == RevPosixFs.PosixFileKind.DIRECTORY) {
                pruneExtraneousPaths(child, rel, expectedPaths)
                if (rel !in expectedPaths) {
                    RevPosixFs.deleteRecursivelyNoFollow(child)
                }
            } else if (rel !in expectedPaths) {
                RevPosixFs.deleteRecursivelyNoFollow(child)
            }
        }
    }

    private fun resolveRelativeOrFallbackDir(
        parentDir: File?,
        backupId: String,
        legacyAbsRef: String
    ): File? {
        val cleanId = backupId.trim()
        if (cleanId.isNotBlank() && parentDir != null && !cleanId.contains('/') && !cleanId.contains('\\')) {
            val sibling = File(parentDir, cleanId)
            if (sibling.exists() && sibling.isDirectory) return sibling
        }
        val cleanRef = legacyAbsRef.trim()
        if (cleanRef.isNotBlank()) {
            // Legacy ref might itself be a relative sibling ID or a moved absolute path whose leaf name is the sibling
            if (parentDir != null) {
                val refName = File(cleanRef).name
                if (refName.isNotBlank()) {
                    val siblingByRefName = File(parentDir, refName)
                    if (siblingByRefName.exists() && siblingByRefName.isDirectory) return siblingByRefName
                }
            }
            val direct = File(cleanRef)
            if (direct.exists() && direct.isDirectory) return direct
        }
        // Return expected sibling (non-existent) so validateChain reports a clear missing ancestor error
        if (cleanId.isNotBlank() && parentDir != null) return File(parentDir, cleanId)
        if (cleanRef.isNotBlank()) return File(cleanRef)
        return null
    }

    private fun findLatestForSource(
        pathBackupsRoot: File,
        sourcePath: String,
        candidatePassphrases: List<String> = emptyList()
    ): File? {
        val normSrc = runCatching { File(sourcePath).canonicalPath }.getOrDefault(sourcePath)
        return pathBackupsRoot.listFiles()
            ?.filter { it.isDirectory && File(it, MANIFEST_FILE).exists() && File(it, INDEX_FILE).exists() }
            ?.mapNotNull { dir ->
                val mf = readManifest(File(dir, MANIFEST_FILE), "", candidatePassphrases) ?: return@mapNotNull null
                if (mf.engine != "revcore-incremental") return@mapNotNull null
                val src = runCatching { File(mf.sourcePath).canonicalPath }.getOrDefault(mf.sourcePath)
                if (src != normSrc) return@mapNotNull null
                Triple(dir, mf.createdAtMs, "${mf.createdAt}|${dir.name}")
            }
            ?.maxWithOrNull(compareBy<Triple<File, Long, String>> { it.second }.thenBy { it.third })
            ?.first
    }

    private fun readManifest(
        file: File,
        passphrase: String = "",
        candidatePassphrases: List<String> = emptyList()
    ): IncManifest? {
        if (!file.exists()) return null
        val publicText = runCatching { file.readText() }.getOrNull() ?: return null
        val publicObj = runCatching { parseJsonObject(publicText) }.getOrNull() ?: return null
        val dir = file.parentFile
        val allCandidates = buildCandidateList(passphrase, candidatePassphrases)
        val sealedFile = if (dir != null) File(dir, RevSealedMetadata.SEALED_META_FILE) else null
        val sealedObj = if (sealedFile != null && sealedFile.exists() && allCandidates.isNotEmpty()) {
            var decoded: Map<String, Any?>? = null
            val sealedBytes = runCatching { sealedFile.readBytes() }.getOrNull()
            if (sealedBytes != null) {
                for (cand in allCandidates) {
                    val attempt = runCatching {
                        val raw = String(RevVaultCrypto.decryptBytes(sealedBytes, cand), Charsets.UTF_8)
                        parseJsonObject(raw)
                    }.getOrNull()
                    if (attempt != null) {
                        decoded = attempt
                        break
                    }
                }
            }
            decoded
        } else null

        fun pickString(key: String): String =
            sealedObj?.jsonString(key)?.takeIf { it.isNotBlank() }
                ?: publicObj.jsonString(key)

        fun pickArray(key: String): List<String> =
            sealedObj?.jsonStringList(key)?.takeIf { it.isNotEmpty() }
                ?: publicObj.jsonStringList(key)

        val inferredArchive = pickString("archive_file").ifBlank {
            if (dir != null) {
                RevArchiveEngine.findArchiveFile(dir, "path")?.name.orEmpty()
            } else {
                ""
            }
        }
        val shaFromRoot = pickString("sha256")
        val shaFromParts = (sealedObj?.get("parts") as? List<*> ?: publicObj["parts"] as? List<*>)
            ?.firstOrNull()
            ?.let { (it as? Map<*, *>)?.get("sha256") as? String }
            .orEmpty()

        return IncManifest(
            sourcePath = pickString("source_path"),
            createdAt = pickString("created_at"),
            createdAtMs = publicObj.jsonLong("created_at_ms"),
            engine = pickString("engine"),
            kind = pickString("kind"),
            backupType = pickString("backup_type"),
            backupId = pickString("backup_id"),
            baseBackupId = pickString("base_backup_id"),
            parentBackupId = pickString("parent_backup_id"),
            baseRef = pickString("base_ref"),
            parentRef = pickString("parent_ref"),
            archiveFile = inferredArchive,
            archiveSha256 = shaFromRoot.ifBlank { shaFromParts },
            deletedPaths = pickArray("deleted_paths"),
            filesAdded = pickArray("files_added"),
            filesModified = pickArray("files_modified"),
            directoriesDeleted = pickArray("directories_deleted")
        )
    }

    private fun readIndex(file: File): Map<String, TrackedFile> {
        if (!file.exists()) return emptyMap()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyMap()
        val arr = runCatching { parseJsonArray(text) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, TrackedFile>(arr.size)
        for (item in arr) {
            val obj = item as? Map<*, *> ?: continue
            val p = obj["path"] as? String ?: continue
            if (p.isBlank()) continue
            val size = (obj["size"] as? Number)?.toLong() ?: 0L
            val mtimeSec = (obj["mtime"] as? Number)?.toLong() ?: 0L
            val mtimeMs = (obj["mtime_ms"] as? Number)?.toLong() ?: 0L
            val sha = obj["sha256"] as? String ?: ""
            out[p] = TrackedFile(
                relPath = p,
                size = size,
                mtimeSec = mtimeSec,
                sha256 = sha,
                mtimeMs = mtimeMs
            )
        }
        return out
    }

    private fun writeIndex(file: File, items: List<TrackedFile>) {
        val body = items.joinToString(",\n") { t ->
            """  {"path":${jsonStr(t.relPath)},"size":${t.size},"mtime":${t.mtimeSec},"mtime_ms":${t.mtimeMs},"sha256":${jsonStr(t.sha256)}}"""
        }
        writeAtomicText(file, "[\n$body\n]\n")
    }

    private fun writeAtomicText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        var ok = false
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(text.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            RevPosixFs.atomicReplaceFile(tmp, target, fsyncFile = false)
            ok = true
        } finally {
            if (!ok && tmp.exists()) runCatching { tmp.delete() }
        }
    }

    private fun jsonStr(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

    private fun Map<String, Any?>.jsonString(key: String): String =
        (this[key] as? String).orEmpty()

    private fun Map<String, Any?>.jsonLong(key: String): Long =
        (this[key] as? Number)?.toLong() ?: 0L

    private fun Map<String, Any?>.jsonStringList(key: String): List<String> =
        (this[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonObject(text: String): Map<String, Any?> =
        MiniJsonParser(text).parseRoot() as? Map<String, Any?>
            ?: throw IOException("ERR_JSON: Expected JSON object")

    private fun parseJsonArray(text: String): List<Any?> =
        MiniJsonParser(text).parseRoot() as? List<*>
            ?: throw IOException("ERR_JSON: Expected JSON array")

    /**
     * Strict RFC-8259 recursive-descent JSON parser (zero Android framework dependency so it runs
     * identically on Android devices and pure JVM unit tests without Regex hacks).
     */
    private class MiniJsonParser(private val src: String) {
        private var pos = 0

        fun parseRoot(): Any? {
            skipWs()
            val v = parseValue()
            skipWs()
            if (pos != src.length) throw IOException("ERR_JSON: Trailing content at offset $pos")
            return v
        }

        private fun parseValue(): Any? {
            skipWs()
            if (pos >= src.length) throw IOException("ERR_JSON: Unexpected end of input")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IOException("ERR_JSON: Unexpected char '${src[pos]}' at offset $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            pos++ // '{'
            skipWs()
            val map = LinkedHashMap<String, Any?>()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                if (pos >= src.length || src[pos] != '"') {
                    throw IOException("ERR_JSON: Expected string key at offset $pos")
                }
                val key = parseString()
                skipWs()
                if (pos >= src.length || src[pos] != ':') {
                    throw IOException("ERR_JSON: Expected ':' at offset $pos")
                }
                pos++
                val value = parseValue()
                map[key] = value
                skipWs()
                if (pos >= src.length) throw IOException("ERR_JSON: Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IOException("ERR_JSON: Expected ',' or '}' at offset $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            pos++ // '['
            skipWs()
            val list = ArrayList<Any?>()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWs()
                if (pos >= src.length) throw IOException("ERR_JSON: Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IOException("ERR_JSON: Expected ',' or ']' at offset $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw IOException("ERR_JSON: Unterminated escape")
                        when (val esc = src[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw IOException("ERR_JSON: Truncated unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw IOException("ERR_JSON: Invalid unicode escape '\\u$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IOException("ERR_JSON: Invalid escape '\\$esc'")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IOException("ERR_JSON: Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < src.length && src[pos] == '.') {
                isFloat = true
                pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isFloat) {
                token.toDoubleOrNull() ?: throw IOException("ERR_JSON: Invalid number '$token'")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull() ?: throw IOException("ERR_JSON: Invalid number '$token'")
            }
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (!src.regionMatches(pos, expected, 0, expected.length)) {
                throw IOException("ERR_JSON: Expected '$expected' at offset $pos")
            }
            pos += expected.length
            return result
        }

        private fun skipWs() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }
    }
}
