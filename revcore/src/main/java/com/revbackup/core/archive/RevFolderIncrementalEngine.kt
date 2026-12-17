package com.revbackup.core.archive

import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.security.RevSecurityGuards
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderBackupType
import com.revbackup.core.store.PartStatus
import com.revbackup.core.store.UnifiedBackupPart
import com.revbackup.core.store.UnifiedBackupStore
import com.revbackup.core.store.UnifiedFolderMeta
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Incremental Base + Delta chain engine for local folders.
 * Emits unified v3 `manifest.json` and `file_index.json`, validates parent chains before restore,
 * and integrates directly with [UnifiedBackupStore].
 */
object RevFolderIncrementalEngine {
    private const val INDEX_FILE = "file_index.json"
    private const val MANIFEST_FILE = "manifest.json"

    data class TrackedFile(
        val relPath: String,
        val size: Long,
        val mtimeSec: Long,
        val sha256: String
    )

    data class IncrementalCreateResult(
        val outDir: File,
        val isDelta: Boolean,
        val baseRef: String,
        val changedFiles: Int,
        val unchangedSkipped: Int,
        val deletedPaths: List<String>,
        val archiveFile: File?,
        val manifest: UnifiedManifest? = null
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
        val deletedPaths: List<String> = emptyList()
    ) {
        val isBaseSnapshot: Boolean
            get() = backupType.equals("BASE", ignoreCase = true) || kind == "BaseBackup"
    }

    suspend fun createUnifiedIncrementalBackup(
        sourceDir: File,
        unifiedStore: UnifiedBackupStore,
        passphrase: String = "",
        includeHidden: Boolean = true,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        forceBase: Boolean = false,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): IncrementalCreateResult {
        val folderId = UnifiedManifestCodec.computeFolderId(sourceDir.absolutePath)
        val scopeRoot = unifiedStore.scopeRoot(BackupKind.FOLDER, folderId)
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
        val result = createIncrementalInternal(
            sourceDir = sourceDir,
            outDir = outDir,
            latestOverride = latestFromStore,
            searchRoot = scopeRoot,
            folderId = folderId,
            passphrase = passphrase,
            includeHidden = includeHidden,
            excludeCache = excludeCache,
            includeGlobs = includeGlobs,
            excludeGlobs = excludeGlobs,
            forceBase = forceBase,
            onProgress = onProgress
        )
        val committed = result.manifest?.let { unifiedStore.commitBackup(outDir, it, passphrase) }
        return result.copy(manifest = committed ?: result.manifest)
    }

    fun createIncrementalBackup(
        sourceDir: File,
        pathBackupsRoot: File,
        slug: String,
        passphrase: String = "",
        includeHidden: Boolean = true,
        excludeCache: Boolean = true,
        includeGlobs: List<String> = emptyList(),
        excludeGlobs: List<String> = emptyList(),
        forceBase: Boolean = false,
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): IncrementalCreateResult {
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
        val latest = if (forceBase) null else findLatestForSource(pathBackupsRoot, sourceDir.absolutePath)
        candidate.mkdirs()
        return createIncrementalInternal(
            sourceDir = sourceDir,
            outDir = candidate,
            latestOverride = latest,
            searchRoot = pathBackupsRoot,
            folderId = UnifiedManifestCodec.computeFolderId(sourceDir.absolutePath),
            passphrase = passphrase,
            includeHidden = includeHidden,
            excludeCache = excludeCache,
            includeGlobs = includeGlobs,
            excludeGlobs = excludeGlobs,
            forceBase = forceBase,
            onProgress = onProgress
        )
    }

    private fun createIncrementalInternal(
        sourceDir: File,
        outDir: File,
        latestOverride: File?,
        searchRoot: File,
        folderId: String,
        passphrase: String,
        includeHidden: Boolean,
        excludeCache: Boolean,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
        forceBase: Boolean,
        onProgress: (percent: Int, currentItem: String) -> Unit
    ): IncrementalCreateResult {
        require(sourceDir.exists() && sourceDir.isDirectory) {
            "ERR_NOT_FOUND: Folder not found: ${sourceDir.absolutePath}"
        }
        val startMs = System.currentTimeMillis()
        val latest = if (forceBase) null else (latestOverride ?: findLatestForSource(searchRoot, sourceDir.absolutePath))
        val prevIndex = latest?.let { readIndex(File(it, INDEX_FILE)) } ?: emptyMap()
        val prevManifest = latest?.let { readManifest(File(it, MANIFEST_FILE)) }
        val prevBaseRef = prevManifest?.baseRef?.ifBlank { latest.absolutePath } ?: latest?.absolutePath.orEmpty()
        val prevBaseId = prevManifest?.baseBackupId?.ifBlank { File(prevBaseRef).name } ?: File(prevBaseRef).name
        val prevValidation = if (latest != null) validateChain(latest) else null

        val currentFiles = mutableMapOf<String, TrackedFile>()
        val changedRelPaths = mutableSetOf<String>()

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
                        currentFiles[relPath] = TrackedFile(relPath, 0L, st.mtimeSec, linkSig)
                        if (prev == null || prev.sha256 != linkSig) {
                            changedRelPaths.add(relPath)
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
                                currentFiles[relPath] = TrackedFile(relPath, 0L, st.mtimeSec, "dir")
                                if (prev == null || prev.sha256 != "dir") {
                                    changedRelPaths.add(relPath)
                                }
                            }
                        }
                    }
                    else -> {
                        if (includeGlobs.isNotEmpty() && includeGlobs.none { RevSecurityGuards.matchesGlob(relPath, it) }) continue
                        val prev = prevIndex[relPath]
                        val sha = if (prev != null && prev.size == st.size && prev.mtimeSec == st.mtimeSec &&
                            !prev.sha256.startsWith("symlink:") && prev.sha256 != "dir"
                        ) {
                            prev.sha256
                        } else {
                            RevSecurityGuards.computeSha256(child)
                        }
                        currentFiles[relPath] = TrackedFile(relPath, st.size, st.mtimeSec, sha)
                        if (prev == null || prev.sha256 != sha) {
                            changedRelPaths.add(relPath)
                        }
                    }
                }
            }
        }
        walk(sourceDir, "")

        val deletedPaths = prevIndex.keys.filter { it !in currentFiles }.sorted()
        val isDelta = !forceBase &&
            prevIndex.isNotEmpty() &&
            prevBaseRef.isNotBlank() &&
            File(prevBaseRef).exists() &&
            (prevValidation?.valid == true)

        val nowMs = System.currentTimeMillis()
        val baseRef = if (isDelta) prevBaseRef else outDir.absolutePath
        val baseBackupId = if (isDelta) prevBaseId.ifBlank { File(baseRef).name } else outDir.name
        val parentRef = if (isDelta) latest?.absolutePath.orEmpty() else ""
        val parentBackupId = if (isDelta) latest?.name.orEmpty() else ""

        var archiveFile: File? = null
        val encrypted = passphrase.isNotBlank()
        if (!isDelta || changedRelPaths.isNotEmpty()) {
            val arcName = if (encrypted) "path.tar.zst.rvb2" else "path.tar.zst"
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
                onProgress = { pct, item, _, _ -> onProgress(pct, item) }
            )
            archiveFile = targetArc
        }

        writeIndex(File(outDir, INDEX_FILE), currentFiles.values.sortedBy { it.relPath })
        val createdAtIso = UnifiedManifestCodec.formatMsToIso(nowMs)
        val arcSha = archiveFile?.let { RevSecurityGuards.computeSha256(it) }.orEmpty()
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
            compression = "zstd",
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
                baseRef = baseRef,
                parentRef = parentRef,
                changedCount = changedRelPaths.size,
                unchangedSkipped = (currentFiles.size - changedRelPaths.size).coerceAtLeast(0),
                deletedPaths = deletedPaths,
                includeHidden = includeHidden,
                skipCache = excludeCache,
                preserveTimestamps = true,
                engine = "revcore-incremental"
            )
        )
        val deletedJson = deletedPaths.joinToString(",") { jsonStr(it) }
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
            append("  \"base_ref\": ").append(jsonStr(baseRef)).append(",\n")
            append("  \"parent_ref\": ").append(jsonStr(parentRef)).append(",\n")
            append("  \"encrypted\": ").append(encrypted).append(",\n")
            append("  \"compression\": \"zstd\",\n")
            append("  \"run_status\": \"SUCCESS\",\n")
            append("  \"archive_file\": ").append(jsonStr(arcName)).append(",\n")
            append("  \"sha256\": ").append(jsonStr(arcSha)).append(",\n")
            append("  \"size_bytes\": ").append(arcSize).append(",\n")
            append("  \"changed_count\": ").append(changedRelPaths.size).append(",\n")
            append("  \"unchanged_skipped\": ").append((currentFiles.size - changedRelPaths.size).coerceAtLeast(0)).append(",\n")
            append("  \"deleted_paths\": [").append(deletedJson).append("],\n")
            append("  \"parts\": [").append(partJson).append("],\n")
            append("  \"items_meta\": [").append(partJson).append("]\n")
            append("}\n")
        }
        File(outDir, MANIFEST_FILE).writeText(manifestJsonText)

        onProgress(100, outDir.name)
        return IncrementalCreateResult(
            outDir = outDir,
            isDelta = isDelta,
            baseRef = baseRef,
            changedFiles = changedRelPaths.size,
            unchangedSkipped = (currentFiles.size - changedRelPaths.size).coerceAtLeast(0),
            deletedPaths = deletedPaths,
            archiveFile = archiveFile,
            manifest = manifest
        )
    }

    /**
     * Validates that the incremental backup chain from BASE -> ... -> [leafDir] has no cycles,
     * begins at a BASE backup, and contains every referenced archive file on disk.
     */
    fun validateChain(leafDir: File, passphrase: String = ""): ChainValidationResult {
        if (!leafDir.exists() || !leafDir.isDirectory) {
            return ChainValidationResult(
                valid = false,
                chain = emptyList(),
                missingFiles = listOf(leafDir.absolutePath),
                message = "Backup folder missing: ${leafDir.name}"
            )
        }
        val chainReversed = mutableListOf<File>()
        val missing = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        var cursor: File? = leafDir
        var reachedBase = false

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
            val mf = readManifest(File(cursor, MANIFEST_FILE), passphrase)
            if (mf == null) {
                missing += File(cursor, MANIFEST_FILE).absolutePath
                return ChainValidationResult(
                    valid = false,
                    chain = emptyList(),
                    missingFiles = missing,
                    message = "Missing manifest in backup ${cursor.name}"
                )
            }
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
            cursor = if (mf.parentRef.isNotBlank()) {
                File(mf.parentRef)
            } else if (mf.parentBackupId.isNotBlank() && cursor.parentFile != null) {
                File(cursor.parentFile, mf.parentBackupId)
            } else {
                null
            }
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
     * applying deltas and removing files recorded in `deleted_paths`.
     */
    fun restoreIncrementalChain(
        ref: String,
        targetDir: File,
        passphrase: String = "",
        onProgress: (percent: Int, currentItem: String) -> Unit = { _, _ -> }
    ): Int {
        val validation = validateChain(File(ref), passphrase)
        require(validation.valid && validation.chain.isNotEmpty()) {
            "ERR_CHAIN_INVALID: ${validation.message.ifBlank { "Incremental backup chain empty or invalid for $ref" }}"
        }
        val chain = validation.chain
        targetDir.mkdirs()
        var totalEntries = 0
        chain.forEachIndexed { idx, stepDir ->
            val mf = readManifest(File(stepDir, MANIFEST_FILE), passphrase) ?: return@forEachIndexed
            if (mf.archiveFile.isNotBlank()) {
                val arcFile = File(stepDir, mf.archiveFile)
                if (arcFile.exists()) {
                    val stats = RevArchiveEngine.unpackArchiveToTargets(
                        archiveFile = arcFile,
                        targets = listOf(
                            RevArchiveEngine.RestoreTarget(
                                archivePrefix = "",
                                targetDir = targetDir,
                                restoreSelinux = false,
                                requireExplicitOwnership = false
                            )
                        ),
                        passphrase = passphrase,
                        cleanRestore = false,
                        onProgress = { pct, item, _, _ ->
                            val overall = ((idx * 100) + pct) / chain.size.coerceAtLeast(1)
                            onProgress(overall, item)
                        }
                    )
                    totalEntries += stats.entriesProcessed
                }
            }
            mf.deletedPaths.forEach { rel ->
                if (rel.isNotBlank()) {
                    runCatching {
                        val dead = RevSecurityGuards.requirePathUnderTarget(targetDir, rel)
                        if (dead.exists()) RevPosixFs.deleteRecursivelyNoFollow(dead)
                    }
                }
            }
        }
        onProgress(100, targetDir.name)
        return totalEntries
    }

    fun resolveChain(leafDir: File): List<File> = validateChain(leafDir).chain

    private fun findLatestForSource(pathBackupsRoot: File, sourcePath: String): File? {
        val normSrc = runCatching { File(sourcePath).canonicalPath }.getOrDefault(sourcePath)
        return pathBackupsRoot.listFiles()
            ?.filter { it.isDirectory && File(it, MANIFEST_FILE).exists() && File(it, INDEX_FILE).exists() }
            ?.mapNotNull { dir ->
                val mf = readManifest(File(dir, MANIFEST_FILE)) ?: return@mapNotNull null
                if (mf.engine != "revcore-incremental") return@mapNotNull null
                val src = runCatching { File(mf.sourcePath).canonicalPath }.getOrDefault(mf.sourcePath)
                if (src != normSrc) return@mapNotNull null
                Triple(dir, mf.createdAtMs, "${mf.createdAt}|${dir.name}")
            }
            ?.maxWithOrNull(compareBy<Triple<File, Long, String>> { it.second }.thenBy { it.third })
            ?.first
    }

    private fun readManifest(file: File, passphrase: String = ""): IncManifest? {
        if (!file.exists()) return null
        val publicText = runCatching { file.readText() }.getOrNull() ?: return null
        val dir = file.parentFile
        val sealedText = if (dir != null && passphrase.isNotBlank() && File(dir, RevSealedMetadata.SEALED_META_FILE).exists()) {
            runCatching {
                String(RevVaultCrypto.decryptBytes(File(dir, RevSealedMetadata.SEALED_META_FILE).readBytes(), passphrase), Charsets.UTF_8)
            }.getOrNull()
        } else null
        fun pickString(key: String): String =
            sealedText?.let { extractJsonString(it, key) }?.takeIf { it.isNotBlank() }
                ?: extractJsonString(publicText, key)
        fun pickArray(key: String): List<String> =
            sealedText?.let { extractJsonStringArray(it, key) }?.takeIf { it.isNotEmpty() }
                ?: extractJsonStringArray(publicText, key)

        val inferredArchive = pickString("archive_file").ifBlank {
            when {
                dir != null && File(dir, "path.tar.zst.rvb2").exists() -> "path.tar.zst.rvb2"
                dir != null && File(dir, "path.tar.zst").exists() -> "path.tar.zst"
                else -> ""
            }
        }
        return IncManifest(
            sourcePath = pickString("source_path"),
            createdAt = pickString("created_at"),
            createdAtMs = extractJsonLong(publicText, "created_at_ms"),
            engine = pickString("engine"),
            kind = pickString("kind"),
            backupType = pickString("backup_type"),
            backupId = pickString("backup_id"),
            baseBackupId = pickString("base_backup_id"),
            parentBackupId = pickString("parent_backup_id"),
            baseRef = pickString("base_ref"),
            parentRef = pickString("parent_ref"),
            archiveFile = inferredArchive,
            deletedPaths = pickArray("deleted_paths")
        )
    }

    private fun splitJsonObjectsInArray(text: String): List<String> {
        val objects = ArrayList<String>()
        var depth = 0
        var objStart = -1
        var inString = false
        var escaped = false
        for (i in text.indices) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> {
                    if (depth == 0) objStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 0 && objStart >= 0) {
                        objects.add(text.substring(objStart, i + 1))
                        objStart = -1
                    }
                }
            }
        }
        return objects
    }

    private fun readIndex(file: File): Map<String, TrackedFile> {
        if (!file.exists()) return emptyMap()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, TrackedFile>()
        for (block in splitJsonObjectsInArray(text)) {
            val p = extractJsonString(block, "path")
            if (p.isNotBlank()) {
                out[p] = TrackedFile(
                    relPath = p,
                    size = extractJsonLong(block, "size"),
                    mtimeSec = extractJsonLong(block, "mtime"),
                    sha256 = extractJsonString(block, "sha256")
                )
            }
        }
        return out
    }

    private fun writeIndex(file: File, items: List<TrackedFile>) {
        val body = items.joinToString(",\n") { t ->
            """  {"path":${jsonStr(t.relPath)},"size":${t.size},"mtime":${t.mtimeSec},"sha256":${jsonStr(t.sha256)}}"""
        }
        file.writeText("[\n$body\n]\n")
    }

    private fun jsonStr(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    private fun unescapeJson(raw: String): String = buildString(raw.length) {
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                when (val n = raw[i + 1]) {
                    '\\' -> append('\\')
                    '"' -> append('"')
                    'n' -> append('\n')
                    'r' -> append('\r')
                    't' -> append('\t')
                    '/' -> append('/')
                    else -> append(n)
                }
                i += 2
            } else {
                append(c)
                i++
            }
        }
    }

    private fun extractJsonString(json: String, key: String): String {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val m = rx.find(json) ?: return ""
        return unescapeJson(m.groupValues[1])
    }

    private fun extractJsonLong(json: String, key: String): Long {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*(-?\d+)""")
        return rx.find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    private fun extractJsonStringArray(json: String, key: String): List<String> {
        val rx = Regex(""""${Regex.escape(key)}"\s*:\s*\[(.*?)\]""", RegexOption.DOT_MATCHES_ALL)
        val inner = rx.find(json)?.groupValues?.get(1) ?: return emptyList()
        val strRx = Regex(""""((?:[^"\\]|\\.)*)"""")
        return strRx.findAll(inner).map { unescapeJson(it.groupValues[1]) }.toList()
    }
}
