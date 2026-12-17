package com.revbackup.core.store

import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.AdbBackupRecord
import com.revbackup.core.model.BackupDetailInfo
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.model.SpecialBackupRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Single authoritative backup store for ALL RevBackup artifacts (Apps, Phone Data, Folders, ADB).
 *
 * Canonical disk layout under [RevVaultStore.backupsRoot]:
 *   - apps/<packageName>/<backupId>/manifest.json
 *   - phone_data/<bundleScope>/<backupId>/manifest.json
 *   - folders/<folderId>/<backupId>/manifest.json
 *   - adb/<backupId>/manifest.json
 *
 * Also transparently indexes legacy directories (<pkg>/<ts>_<ver>, .special_backups, .special, .paths, .adb_backups)
 * on read so pre-refactor backups remain visible, restorable, and deletable through the exact same API.
 */
class UnifiedBackupStore(val vault: RevVaultStore) {

    private val indexMutex = Mutex()
    private val reservedDirs = setOf(
        ".paths", ".special", ".special_backups", ".adb_backups",
        ".config_exports", ".snapshot_repos", "apps", "phone_data", "folders", "adb"
    )

    private fun utcStampNow(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())

    fun kindRoot(kind: BackupKind, baseRoot: File = vault.backupsRoot): File =
        File(baseRoot, kind.rootSubdir).also { vault.ensureNoMedia(it) }

    fun scopeRoot(kind: BackupKind, scopeId: String, baseRoot: File = vault.backupsRoot): File {
        val safeScope = sanitizeScopeSegment(scopeId)
        return when (kind) {
            BackupKind.ADB -> kindRoot(kind, baseRoot)
            else -> File(kindRoot(kind, baseRoot), safeScope).also { vault.ensureNoMedia(it) }
        }
    }

    fun allocateBackupDir(
        kind: BackupKind,
        scopeId: String,
        suffixHint: String = "",
        baseRoot: File = vault.backupsRoot
    ): File {
        val parent = scopeRoot(kind, scopeId, baseRoot)
        val stamp = utcStampNow()
        val cleanHint = suffixHint.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val baseId = if (cleanHint.isNotBlank()) "${stamp}_$cleanHint" else stamp
        var candidate = File(parent, baseId)
        var n = 1
        while (candidate.exists()) {
            candidate = File(parent, "${baseId}_$n")
            n++
        }
        candidate.mkdirs()
        runCatching { File(candidate, PENDING_MARKER_FILE).writeText(System.currentTimeMillis().toString()) }
        return candidate
    }

    fun isPendingBackupDir(dir: File): Boolean =
        File(dir, PENDING_MARKER_FILE).exists()

    /**
     * Sweeps and removes incomplete backup directories left behind by an interrupted two-phase commit
     * or process death.
     */
    suspend fun cleanupIncompleteBackups(): Int = withContext(Dispatchers.IO) {
        var cleaned = 0
        suspend fun sweepDir(dir: File) {
            if (!dir.isDirectory) return
            if (isPendingBackupDir(dir)) {
                val ref = dir.absolutePath
                if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) {
                    cleaned++
                    runCatching { vault.indexRepository.deleteUnifiedByRef(ref) }
                }
            }
        }
        for (root in vault.allBackupRoots()) {
            if (!root.isDirectory) continue
            for (pkgDir in File(root, BackupKind.APP.rootSubdir).listFiles()?.filter { it.isDirectory }.orEmpty()) {
                for (child in pkgDir.listFiles().orEmpty()) sweepDir(child)
            }
            for (scopeDir in File(root, BackupKind.PHONE_DATA.rootSubdir).listFiles()?.filter { it.isDirectory }.orEmpty()) {
                sweepDir(scopeDir)
                for (child in scopeDir.listFiles().orEmpty()) sweepDir(child)
            }
            for (folderDir in File(root, BackupKind.FOLDER.rootSubdir).listFiles()?.filter { it.isDirectory }.orEmpty()) {
                sweepDir(folderDir)
                for (child in folderDir.listFiles().orEmpty()) sweepDir(child)
            }
            for (adbDir in File(root, BackupKind.ADB.rootSubdir).listFiles().orEmpty()) {
                sweepDir(adbDir)
            }
        }
        if (cleaned > 0) {
            vault.appendAudit("cleanup-incomplete", "vault", "ok", "Removed $cleaned incomplete backup(s)", "ERR_NONE")
        }
        cleaned
    }

    /**
     * Commits a completed (or partially completed) backup into the unified store & Room index.
     *
     * Rules:
     * - If NO usable part succeeded (and no usable archive exists on disk), cleans up [dir] and throws
     *   or returns a FAILED manifest without polluting the backup catalog.
     * - If at least one usable part succeeded (e.g., APK-only backup when DATA failed), keeps the
     *   backup with `runStatus = RunStatus.COMPLETED_WITH_ISSUES` so the user never loses what succeeded.
     * - When [finalizeCommit] is false, keeps the `.pending_backup` marker in place and skips indexing
     *   so an interrupted multi-step backup never looks complete.
     */
    suspend fun commitBackup(
        dir: File,
        manifest: UnifiedManifest,
        passphrase: String = "",
        extraRawFields: JSONObject? = null,
        finalizeCommit: Boolean = true
    ): UnifiedManifest = withContext(Dispatchers.IO) {
        val usableSuccess = manifest.parts.any { it.status == PartStatus.SUCCESS }
        if (!usableSuccess) {
            runCatching { dir.deleteRecursively() }
            return@withContext manifest.copy(runStatus = RunStatus.FAILED)
        }

        val hasIssue = manifest.parts.any { it.hasIssue }
        val finalStatus = if (hasIssue) RunStatus.COMPLETED_WITH_ISSUES else RunStatus.SUCCESS
        val dirSize = vault.calculateDirectorySize(dir).coerceAtLeast(manifest.sizeBytes)
        val finalManifest = manifest.copy(
            ref = dir.absolutePath,
            backupId = manifest.backupId.ifBlank { dir.name },
            verified = if (finalizeCommit) manifest.verified else false,
            sizeBytes = dirSize,
            runStatus = finalStatus
        )

        val json = UnifiedManifestCodec.toJson(finalManifest)
        if (extraRawFields != null) {
            val keys = extraRawFields.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (!json.has(k)) json.put(k, extraRawFields.get(k))
            }
        }

        val mf = File(dir, "manifest.json")
        if (finalizeCommit && finalManifest.encrypted && passphrase.isNotBlank()) {
            val publicJson = RevSealedMetadata.sealManifest(dir, json, passphrase)
            writeAtomicText(mf, publicJson.toString(2))
        } else {
            writeAtomicText(mf, json.toString(2))
        }

        if (finalManifest.locked) {
            runCatching { File(dir, ".protectedBackup").writeText("locked\n") }
        }
        if (finalManifest.pinned) {
            runCatching { File(dir, ".pinned").writeText("pinned\n") }
        }

        if (!finalizeCommit) {
            if (!isPendingBackupDir(dir)) {
                runCatching { File(dir, PENDING_MARKER_FILE).writeText(System.currentTimeMillis().toString()) }
            }
            return@withContext finalManifest
        }

        runCatching { File(dir, PENDING_MARKER_FILE).delete() }

        indexMutex.withLock {
            runCatching { vault.indexRepository.upsertUnifiedBackup(finalManifest) }
            if (finalManifest.kind == BackupKind.FOLDER && finalManifest.folderMeta != null) {
                val fm = finalManifest.folderMeta
                val existing = vault.indexRepository.getFolderItems().firstOrNull { it.folderId == fm.folderId }
                val allForFolder = scanDiskBackups(BackupKind.FOLDER, fm.folderId)
                vault.indexRepository.upsertFolderItem(
                    FolderItemSetup(
                        folderId = fm.folderId,
                        displayName = fm.displayName,
                        sourcePath = fm.sourcePath,
                        safTreeUri = fm.safTreeUri,
                        setupCreationTimeMs = existing?.setupCreationTimeMs ?: finalManifest.createdAtMs,
                        latestBackupAt = finalManifest.createdAt,
                        backupCount = allForFolder.size.coerceAtLeast(1),
                        latestRef = finalManifest.ref
                    )
                )
            }
        }

        finalManifest
    }

    suspend fun inspectBackup(
        ref: String,
        passphrase: String = "",
        includePending: Boolean = false
    ): UnifiedManifest? = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!dir.exists() || !dir.isDirectory) return@withContext null
        if (!includePending && isPendingBackupDir(dir)) return@withContext null
        UnifiedManifestCodec.fromDirectory(dir, passphrase = passphrase)
    }

    suspend fun inspectAppBackupDetail(ref: String, passphrase: String = ""): BackupDetailInfo? =
        inspectBackup(ref, passphrase)?.let { mf ->
            val unlocked = !mf.encrypted || passphrase.isNotBlank() || !File(ref, RevSealedMetadata.SEALED_META_FILE).exists()
            mf.toBackupDetailInfo(unlocked = unlocked)
        }

    /**
     * Single unified reader across canonical and legacy roots. Lists always come from the
     * exact store where writers write, and refresh the Room catalog atomically.
     */
    suspend fun listBackups(
        kind: BackupKind? = null,
        scopeId: String? = null,
        refreshIndex: Boolean = true
    ): List<UnifiedManifest> = withContext(Dispatchers.IO) {
        val results = scanDiskBackups(kind, scopeId)
        if (refreshIndex && kind == null && scopeId.isNullOrBlank()) {
            indexMutex.withLock {
                runCatching { vault.indexRepository.syncUnifiedBackups(results) }
            }
        }
        results
    }

    suspend fun listAppBackups(packageFilter: String? = null): List<BackupRecord> =
        listBackups(BackupKind.APP, packageFilter?.takeIf { it.isNotBlank() })
            .map { it.toBackupRecord() }

    suspend fun listPhoneDataBackups(): List<SpecialBackupRecord> =
        listBackups(BackupKind.PHONE_DATA)
            .map { it.toSpecialBackupRecord() }

    suspend fun listFolderBackups(folderIdOrPath: String? = null): List<PathBackupRecord> {
        val all = listBackups(BackupKind.FOLDER)
        val filtered = if (folderIdOrPath.isNullOrBlank()) {
            all
        } else {
            all.filter {
                it.scopeId == folderIdOrPath ||
                    it.folderMeta?.sourcePath == folderIdOrPath
            }
        }
        return filtered.map { it.toPathBackupRecord() }
    }

    suspend fun listFolderUnifiedBackups(folderIdOrPath: String? = null): List<UnifiedManifest> {
        val all = listBackups(BackupKind.FOLDER)
        return if (folderIdOrPath.isNullOrBlank()) all else all.filter {
            it.scopeId == folderIdOrPath || it.folderMeta?.sourcePath == folderIdOrPath
        }
    }

    suspend fun listAdbBackups(): List<AdbBackupRecord> =
        listBackups(BackupKind.ADB).map { it.toAdbBackupRecord() }

    suspend fun listFolderItems(): List<FolderItemSetup> = withContext(Dispatchers.IO) {
        val folderBackups = listBackups(BackupKind.FOLDER)
        val existing = runCatching { vault.indexRepository.getFolderItems() }.getOrDefault(emptyList())
        val byId = linkedMapOf<String, FolderItemSetup>()
        existing.forEach { byId[it.folderId] = it }

        folderBackups.groupBy { it.scopeId }.forEach { (folderId, list) ->
            val latest = list.maxByOrNull { it.createdAtMs } ?: return@forEach
            val fm = latest.folderMeta
            val prev = byId[folderId]
            val merged = FolderItemSetup(
                folderId = folderId,
                displayName = fm?.displayName ?: latest.title,
                sourcePath = fm?.sourcePath ?: prev?.sourcePath.orEmpty(),
                safTreeUri = fm?.safTreeUri ?: prev?.safTreeUri.orEmpty(),
                setupCreationTimeMs = prev?.setupCreationTimeMs ?: list.minOf { it.createdAtMs },
                latestBackupAt = latest.createdAt,
                backupCount = list.size,
                latestRef = latest.ref
            )
            byId[folderId] = merged
            runCatching { vault.indexRepository.upsertFolderItem(merged) }
        }
        byId.values.sortedBy { it.displayName.lowercase(Locale.US) }
    }

    suspend fun registerFolderItem(sourcePath: String, safTreeUri: String = "", displayName: String = ""): FolderItemSetup =
        withContext(Dispatchers.IO) {
            val key = safTreeUri.ifBlank { sourcePath }
            val folderId = UnifiedManifestCodec.computeFolderId(key)
            val name = displayName.ifBlank { File(sourcePath).name.ifBlank { "Folder" } }
            val existing = runCatching { vault.indexRepository.getFolderItems() }.getOrDefault(emptyList())
                .firstOrNull { it.folderId == folderId }
            val item = existing ?: FolderItemSetup(
                folderId = folderId,
                displayName = name,
                sourcePath = sourcePath,
                safTreeUri = safTreeUri
            )
            runCatching { vault.indexRepository.upsertFolderItem(item) }
            item
        }

    suspend fun setLocked(ref: String, locked: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!isValidBackupDir(dir)) return@withContext false
        val protectFile = File(dir, ".protectedBackup")
        val legacyLockFile = File(dir, ".locked")
        if (locked) {
            protectFile.writeText("locked\n")
        } else {
            protectFile.delete()
            legacyLockFile.delete()
        }
        patchManifestField(dir) { put("locked", locked) }
        inspectBackupWithStoredKeys(dir)?.let { vault.indexRepository.upsertUnifiedBackup(it) }
        vault.appendAudit("lock-backup", dir.name, "ok", if (locked) "Locked $ref" else "Unlocked $ref", "ERR_NONE")
        true
    }

    suspend fun setPinned(ref: String, pinned: Boolean): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!isValidBackupDir(dir)) return@withContext false
        val pinFile = File(dir, ".pinned")
        if (pinned) pinFile.writeText("pinned\n") else pinFile.delete()
        patchManifestField(dir) { put("pinned", pinned) }
        inspectBackupWithStoredKeys(dir)?.let { vault.indexRepository.upsertUnifiedBackup(it) }
        vault.appendAudit("pin-backup", dir.name, "ok", if (pinned) "Pinned $ref" else "Unpinned $ref", "ERR_NONE")
        true
    }

    suspend fun setNoteAndTags(ref: String, note: String, tags: List<String>): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!isValidBackupDir(dir)) return@withContext false
        val mfFile = File(dir, "manifest.json")
        val rawJson = runCatching { if (mfFile.exists()) JSONObject(mfFile.readText()) else null }.getOrNull()
        val isSealed = RevSealedMetadata.hasSealedMetadata(dir) || (rawJson?.optBoolean("metadata_sealed", false) == true)

        if (isSealed && rawJson != null) {
            val scopeHint = rawJson.optString("package", rawJson.optString("scope_id", dir.parentFile?.name.orEmpty()))
            val candidates = vault.resolveCandidatePasswords(scopeHint, "")
            val primary = candidates.firstOrNull().orEmpty()
            val olds = candidates.drop(1)
            val unsealed = RevPasswordKeyring.unsealManifestWithFallback(dir, rawJson, primary, olds, strict = false)
            if (!unsealed.unsealed || unsealed.matchedPassphrase.isBlank()) {
                return@withContext false
            }
            val updatedFull = unsealed.manifest.apply {
                put("note", note)
                put("tags", JSONArray(tags))
            }
            val resealedPublic = RevSealedMetadata.sealManifest(dir, updatedFull, unsealed.matchedPassphrase)
            writeAtomicText(mfFile, resealedPublic.toString(2))
            runCatching { File(dir, "note.json").delete() }
        } else {
            val sidecar = JSONObject().apply {
                put("note", note)
                put("tags", JSONArray(tags))
            }
            writeAtomicText(File(dir, "note.json"), sidecar.toString(2))
            patchManifestField(dir) {
                put("note", note)
                put("tags", JSONArray(tags))
            }
        }
        inspectBackupWithStoredKeys(dir)?.let { vault.indexRepository.upsertUnifiedBackup(it) }
        vault.appendAudit("note-set", dir.parentFile?.name ?: dir.name, "ok", "Updated note/tags", "ERR_NONE")
        true
    }

    suspend fun deleteBackup(ref: String, forceUnlock: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!isValidBackupDir(dir)) return@withContext false
        val mf = inspectBackup(ref)
        val isLocked = (mf?.locked == true) ||
            File(dir, ".protectedBackup").exists() ||
            File(dir, ".locked").exists()
        if (isLocked && !forceUnlock) return@withContext false

        val ok = dir.deleteRecursively()
        if (ok) {
            indexMutex.withLock {
                runCatching { vault.indexRepository.deleteUnifiedByRef(ref) }
            }
            vault.appendAudit("delete-backup", mf?.scopeId ?: dir.name, "ok", "Deleted $ref", "ERR_NONE")
        }
        ok
    }

    /**
     * Applies [BackupRetentionStrategy] to a scope (e.g. a packageName or folderId).
     * Locked (`.protectedBackup`) and pinned backups are strictly immutable and never pruned.
     */
    suspend fun applyRetention(
        kind: BackupKind,
        scopeId: String,
        strategy: BackupRetentionStrategy,
        nowMs: Long = System.currentTimeMillis()
    ): Int = withContext(Dispatchers.IO) {
        val all = listBackups(kind, scopeId, refreshIndex = false)
            .filter { !isPendingBackupDir(File(it.ref)) }
            .sortedByDescending { it.createdAtMs }
        val candidates = all.filter { !it.locked && !it.pinned }
        val fullSuccess = candidates.filter { it.runStatus == RunStatus.SUCCESS }
        val toDelete = when (strategy) {
            is BackupRetentionStrategy.Single -> {
                val keptRefs = buildSet {
                    fullSuccess.firstOrNull()?.let { add(it.ref) }
                    candidates.firstOrNull()?.let { if (isEmpty()) add(it.ref) }
                }
                candidates.filter { it.ref !in keptRefs }
            }
            is BackupRetentionStrategy.Conditional -> {
                val keep = strategy.maxNumOfBackups.coerceAtLeast(1)
                val keptRefs = if (fullSuccess.isNotEmpty()) {
                    val keptSuccess = fullSuccess.take(keep)
                    val oldestKeptSuccessMs = keptSuccess.last().createdAtMs
                    buildSet {
                        keptSuccess.forEach { add(it.ref) }
                        // Also keep any newer partial backup without letting it evict kept full SUCCESS backups
                        candidates.filter { it.createdAtMs > oldestKeptSuccessMs }.forEach { add(it.ref) }
                    }
                } else {
                    candidates.take(keep).map { it.ref }.toSet()
                }
                candidates.filter { it.ref !in keptRefs }
            }
            is BackupRetentionStrategy.Dated -> {
                val cutoffMs = nowMs - (strategy.maxAgeDays.coerceAtLeast(1) * 86_400_000L)
                // Always keep the newest backup AND the newest full SUCCESS backup even if older than cutoff
                val protectedRefs = setOfNotNull(
                    candidates.firstOrNull()?.ref,
                    fullSuccess.firstOrNull()?.ref
                )
                candidates.filter { it.ref !in protectedRefs && it.createdAtMs in 1 until cutoffMs }
            }
        }
        var removed = 0
        toDelete.forEach { mf ->
            if (deleteBackup(mf.ref)) removed++
        }
        if (removed > 0) {
            vault.appendAudit("prune", "$kind/$scopeId", "ok", "Pruned $removed old backup(s)", "ERR_NONE")
        }
        removed
    }

    private fun scanDiskBackups(kind: BackupKind?, scopeId: String?): List<UnifiedManifest> {
        val seenCanonical = HashSet<String>()
        val collected = mutableListOf<UnifiedManifest>()

        fun tryAdd(dir: File, hintedKind: BackupKind) {
            if (!dir.isDirectory) return
            if (isPendingBackupDir(dir)) return
            val mfFile = File(dir, "manifest.json")
            if (!mfFile.exists()) return
            val canon = runCatching { dir.canonicalPath }.getOrDefault(dir.absolutePath)
            if (!seenCanonical.add(canon)) return
            val parsed = inspectBackupWithStoredKeys(dir, hintedKind) ?: return
            if (kind != null && parsed.kind != kind) return
            if (!scopeId.isNullOrBlank() && parsed.scopeId != scopeId &&
                parsed.folderMeta?.sourcePath != scopeId
            ) return
            collected.add(parsed)
        }

        for (root in vault.allBackupRoots()) {
            // 1. Canonical unified tree: apps/<pkg>/<backupId>
            if (kind == null || kind == BackupKind.APP) {
                File(root, BackupKind.APP.rootSubdir).listFiles()?.filter { it.isDirectory }?.forEach { pkgDir ->
                    if (scopeId.isNullOrBlank() || pkgDir.name == scopeId) {
                        pkgDir.listFiles()?.forEach { snapDir -> tryAdd(snapDir, BackupKind.APP) }
                    }
                }
                // Legacy app layout: <root>/<pkg>/<ts>_<ver>
                root.listFiles()?.filter { it.isDirectory && it.name !in reservedDirs && !it.name.startsWith(".") }?.forEach { pkgDir ->
                    if (scopeId.isNullOrBlank() || pkgDir.name == scopeId) {
                        pkgDir.listFiles()?.forEach { snapDir -> tryAdd(snapDir, BackupKind.APP) }
                    }
                }
            }

            // 2. Canonical phone_data/<scope>/<backupId> + legacy .special_backups & .special
            if (kind == null || kind == BackupKind.PHONE_DATA) {
                File(root, BackupKind.PHONE_DATA.rootSubdir).listFiles()?.filter { it.isDirectory }?.forEach { scopeDir ->
                    if (File(scopeDir, "manifest.json").exists()) {
                        tryAdd(scopeDir, BackupKind.PHONE_DATA)
                    } else {
                        scopeDir.listFiles()?.forEach { snapDir -> tryAdd(snapDir, BackupKind.PHONE_DATA) }
                    }
                }
                File(root, ".special_backups").listFiles()?.forEach { tryAdd(it, BackupKind.PHONE_DATA) }
                File(root, ".special").listFiles()?.forEach { tryAdd(it, BackupKind.PHONE_DATA) }
            }

            // 3. Canonical folders/<folderId>/<backupId> + legacy .paths
            if (kind == null || kind == BackupKind.FOLDER) {
                File(root, BackupKind.FOLDER.rootSubdir).listFiles()?.filter { it.isDirectory }?.forEach { folderDir ->
                    if (File(folderDir, "manifest.json").exists()) {
                        tryAdd(folderDir, BackupKind.FOLDER)
                    } else {
                        folderDir.listFiles()?.forEach { snapDir -> tryAdd(snapDir, BackupKind.FOLDER) }
                    }
                }
                File(root, ".paths").listFiles()?.forEach { tryAdd(it, BackupKind.FOLDER) }
            }

            // 4. Canonical adb/<backupId> + legacy .adb_backups
            if (kind == null || kind == BackupKind.ADB) {
                File(root, BackupKind.ADB.rootSubdir).listFiles()?.forEach { tryAdd(it, BackupKind.ADB) }
                File(root, ".adb_backups").listFiles()?.forEach { tryAdd(it, BackupKind.ADB) }
            }
        }

        return collected.sortedByDescending { it.createdAtMs }
    }

    fun inspectBackupWithStoredKeys(
        dir: File,
        hintedKind: BackupKind? = null,
        explicitPassphrase: String = ""
    ): UnifiedManifest? {
        if (!dir.isDirectory || isPendingBackupDir(dir)) return null
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return null
        if (!RevSealedMetadata.hasSealedMetadata(dir)) {
            return UnifiedManifestCodec.fromDirectory(dir, inferredKind = hintedKind)
        }
        val rawJson = runCatching { JSONObject(mf.readText()) }.getOrNull() ?: return null
        val scopeHint = rawJson.optString("package", rawJson.optString("scope_id", dir.parentFile?.name.orEmpty()))
        val candidates = vault.resolveCandidatePasswords(scopeHint, explicitPassphrase)
        val primary = candidates.firstOrNull().orEmpty()
        val olds = candidates.drop(1)
        val unsealed = RevPasswordKeyring.unsealManifestWithFallback(dir, rawJson, primary, olds, strict = false)
        return UnifiedManifestCodec.fromJson(unsealed.manifest, dir, hintedKind)
    }

    private fun isValidBackupDir(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        val canonDir = runCatching { dir.canonicalPath }.getOrNull() ?: return false
        return vault.allBackupRoots().any { root ->
            val canonRoot = runCatching { root.canonicalPath }.getOrNull() ?: return@any false
            canonDir.startsWith(canonRoot + File.separator) || canonDir == canonRoot
        }
    }

    private fun patchManifestField(dir: File, patch: JSONObject.() -> Unit) {
        val mf = File(dir, "manifest.json")
        if (!mf.exists()) return
        runCatching {
            val obj = JSONObject(mf.readText())
            obj.patch()
            writeAtomicText(mf, obj.toString(2))
        }
    }

    private fun writeAtomicText(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.tmp")
        tmp.writeText(text)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun sanitizeScopeSegment(scopeId: String): String =
        scopeId.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "default" }

    companion object {
        const val PENDING_MARKER_FILE = ".pending_backup"
    }
}
