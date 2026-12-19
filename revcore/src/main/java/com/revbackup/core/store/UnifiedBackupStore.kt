package com.revbackup.core.store

import com.revbackup.core.archive.RevPosixFs
import com.revbackup.core.crypto.RevPasswordKeyring
import com.revbackup.core.crypto.RevSealedMetadata
import com.revbackup.core.engine.RevVaultStore
import com.revbackup.core.model.AdbBackupRecord
import com.revbackup.core.model.BackupDetailInfo
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.model.SpecialBackupRecord
import com.revbackup.core.sba.SbaLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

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
            for (pkgDir in root.listFiles()?.filter { it.isDirectory && it.name !in reservedDirs && !it.name.startsWith(".") }.orEmpty()) {
                for (child in pkgDir.listFiles().orEmpty()) {
                    if (!child.isDirectory || child.name.startsWith(".")) continue
                    if (isPendingBackupDir(child)) {
                        sweepDir(child)
                    } else if (!File(child, "manifest.json").exists() &&
                        SbaLayoutManager.isValidBackupFolderName(child.name) &&
                        !SbaLayoutManager.isValidBackupDir(child)
                    ) {
                        val ref = child.absolutePath
                        if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                            cleaned++
                            runCatching { vault.indexRepository.deleteUnifiedByRef(ref) }
                        }
                    }
                }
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
        if (SbaLayoutManager.isSbaBackupDir(dir) && !SbaLayoutManager.isLegacyBackupDir(dir)) {
            return@withContext runCatching {
                SbaLayoutManager.toUnifiedManifest(SbaLayoutManager.readMetadata(dir), dir)
            }.getOrNull()
        }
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
        if (SbaLayoutManager.isSbaBackupDir(dir) && !SbaLayoutManager.isLegacyBackupDir(dir)) {
            runCatching {
                val meta = SbaLayoutManager.readMetadata(dir)
                SbaLayoutManager.writeMetadataAtomic(dir, meta.copy(isProtected = locked))
            }
        }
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
            if (SbaLayoutManager.isSbaBackupDir(dir) && !SbaLayoutManager.isLegacyBackupDir(dir)) {
                runCatching {
                    val meta = SbaLayoutManager.readMetadata(dir)
                    SbaLayoutManager.writeMetadataAtomic(dir, meta.copy(note = note))
                }
            }
        }
        inspectBackupWithStoredKeys(dir)?.let { vault.indexRepository.upsertUnifiedBackup(it) }
        vault.appendAudit("note-set", dir.parentFile?.name ?: dir.name, "ok", "Updated note/tags", "ERR_NONE")
        true
    }

    suspend fun deleteBackup(ref: String, forceUnlock: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val dir = File(ref)
        if (!isValidBackupDir(dir)) return@withContext false
        val mf = inspectBackupWithStoredKeys(dir) ?: inspectBackup(ref)
        val isLocked = (mf?.locked == true) ||
            File(dir, ".protectedBackup").exists() ||
            File(dir, ".locked").exists()
        if (isLocked && !forceUnlock) return@withContext false

        // Never orphan surviving incremental folder deltas by deleting a live BASE or parent ancestor
        if (mf?.kind == BackupKind.FOLDER && mf.folderMeta?.engine == "revcore-incremental") {
            val targetIds = setOfNotNull(
                mf.backupId.takeIf { it.isNotBlank() },
                dir.name.takeIf { it.isNotBlank() },
                dir.absolutePath
            )
            val siblings = listBackups(BackupKind.FOLDER, mf.scopeId, refreshIndex = false)
            val hasLiveDescendant = siblings.any { other ->
                if (other.ref == mf.ref || other.ref == dir.absolutePath) return@any false
                val ofm = other.folderMeta ?: return@any false
                if (ofm.engine != "revcore-incremental" || ofm.backupType != FolderBackupType.INCREMENTAL) return@any false
                val parentCandidates = setOfNotNull(
                    ofm.parentBackupId.takeIf { it.isNotBlank() },
                    ofm.baseBackupId.takeIf { it.isNotBlank() },
                    ofm.parentRef.takeIf { it.isNotBlank() },
                    ofm.baseRef.takeIf { it.isNotBlank() },
                    ofm.parentRef.takeIf { it.isNotBlank() }?.let { File(it).name },
                    ofm.baseRef.takeIf { it.isNotBlank() }?.let { File(it).name }
                )
                parentCandidates.any { it in targetIds }
            }
            if (hasLiveDescendant) {
                vault.appendAudit(
                    "delete-backup",
                    mf.scopeId,
                    "blocked",
                    "Refused to delete live incremental ancestor ${dir.name} while dependent delta backups exist",
                    "ERR_CHAIN_ANCESTOR_IN_USE"
                )
                return@withContext false
            }
        }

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
     *
     * Guarantees:
     * - Locked (`.protectedBackup`) and pinned backups are strictly immutable and never pruned.
     * - Incremental folder BASE + dependent INCREMENTAL deltas are treated as one retention unit;
     *   a BASE or ancestor referenced by any surviving (or locked/pinned) delta is NEVER deleted.
     * - For APP backups, if retention would leave zero kept backups containing a valid APK part,
     *   the newest backup that holds an APK is preserved (never delete the sole APK backup).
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
        val protectedByFlag = all.filter { it.locked || it.pinned }
        val candidates = all.filter { !it.locked && !it.pinned }

        // Group backups into retention units so incremental BASE + dependent deltas act as one unit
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

        data class RetentionUnit(
            val key: String,
            val members: List<UnifiedManifest>,
            val newestMs: Long,
            val hasFullSuccess: Boolean
        )

        val candidateUnits = candidates
            .groupBy(unitKeyFor)
            .map { (key, members) ->
                RetentionUnit(
                    key = key,
                    members = members,
                    newestMs = members.maxOf { it.createdAtMs },
                    hasFullSuccess = members.any { it.runStatus == RunStatus.SUCCESS }
                )
            }
            .sortedByDescending { it.newestMs }

        val fullSuccessUnits = candidateUnits.filter { it.hasFullSuccess }
        val keptUnitKeys = when (strategy) {
            is BackupRetentionStrategy.Single -> buildSet {
                fullSuccessUnits.firstOrNull()?.let { add(it.key) }
                candidateUnits.firstOrNull()?.let { if (isEmpty()) add(it.key) }
            }
            is BackupRetentionStrategy.Conditional -> {
                val keep = strategy.maxNumOfBackups.coerceAtLeast(1)
                if (fullSuccessUnits.isNotEmpty()) {
                    val keptSuccess = fullSuccessUnits.take(keep)
                    val oldestKeptSuccessMs = keptSuccess.last().newestMs
                    buildSet {
                        keptSuccess.forEach { add(it.key) }
                        // Also keep any newer partial unit without letting it evict kept full SUCCESS units
                        candidateUnits.filter { it.newestMs > oldestKeptSuccessMs }.forEach { add(it.key) }
                    }
                } else {
                    candidateUnits.take(keep).map { it.key }.toSet()
                }
            }
            is BackupRetentionStrategy.Dated -> {
                val cutoffMs = nowMs - (strategy.maxAgeDays.coerceAtLeast(1) * 86_400_000L)
                val pinnedUnitKeys = setOfNotNull(
                    candidateUnits.firstOrNull()?.key,
                    fullSuccessUnits.firstOrNull()?.key
                )
                candidateUnits
                    .filter { it.key in pinnedUnitKeys || it.newestMs <= 0L || it.newestMs >= cutoffMs }
                    .map { it.key }
                    .toSet()
            }
        }

        val keptRefs = mutableSetOf<String>()
        protectedByFlag.forEach { keptRefs.add(it.ref) }
        candidateUnits.filter { it.key in keptUnitKeys }.forEach { unit ->
            unit.members.forEach { keptRefs.add(it.ref) }
        }

        // Transitive ancestor closure: never delete a BASE or parent delta referenced by any surviving/protected backup
        val byBackupId = HashMap<String, UnifiedManifest>()
        val byRef = HashMap<String, UnifiedManifest>()
        for (mf in all) {
            byRef[mf.ref] = mf
            if (mf.backupId.isNotBlank()) byBackupId[mf.backupId] = mf
            val dirName = File(mf.ref).name
            if (dirName.isNotBlank()) byBackupId.putIfAbsent(dirName, mf)
        }
        val queue = ArrayDeque<UnifiedManifest>()
        all.filter { it.ref in keptRefs }.forEach { queue.addLast(it) }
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

        // Swift parity: for APP backups, never delete the sole remaining backup that contains an APK part
        if (kind == BackupKind.APP) {
            val keptHasApk = all.any { it.ref in keptRefs && hasApkPart(it) }
            if (!keptHasApk) {
                val soleNewestApk = all.firstOrNull { hasApkPart(it) }
                if (soleNewestApk != null) {
                    keptRefs.add(soleNewestApk.ref)
                }
            }
        }

        // Delete leaf-first (newest createdAtMs descending, INCREMENTAL before BASE) so entire expired chains delete cleanly
        val toDelete = candidates
            .filter { it.ref !in keptRefs }
            .sortedWith(
                compareByDescending<UnifiedManifest> { it.folderMeta?.backupType == FolderBackupType.INCREMENTAL }
                    .thenByDescending { it.createdAtMs }
            )
        var removed = 0
        toDelete.forEach { mf ->
            if (deleteBackup(mf.ref)) removed++
        }
        if (removed > 0) {
            vault.appendAudit("prune", "$kind/$scopeId", "ok", "Pruned $removed old backup(s)", "ERR_NONE")
        }
        removed
    }

    private fun hasApkPart(mf: UnifiedManifest): Boolean =
        mf.parts.any { part ->
            part.status == PartStatus.SUCCESS &&
                part.archiveFile.isNotBlank() &&
                (part.partId.equals("apk", ignoreCase = true) ||
                    part.partId.equals("apks", ignoreCase = true) ||
                    part.partId.equals("app", ignoreCase = true))
        }

    private fun scanDiskBackups(kind: BackupKind?, scopeId: String?): List<UnifiedManifest> {
        val seenCanonical = HashSet<String>()
        val collected = mutableListOf<UnifiedManifest>()

        fun tryAdd(dir: File, hintedKind: BackupKind) {
            if (!dir.isDirectory) return
            if (isPendingBackupDir(dir)) return
            val mfFile = File(dir, "manifest.json")
            val isSba = !mfFile.exists() && SbaLayoutManager.isSbaBackupDir(dir)
            if (!mfFile.exists() && !isSba) return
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
        if (!mf.exists()) {
            if (SbaLayoutManager.isSbaBackupDir(dir)) {
                return runCatching {
                    SbaLayoutManager.toUnifiedManifest(SbaLayoutManager.readMetadata(dir), dir)
                }.getOrNull()
            }
            return null
        }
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

    private fun sanitizeScopeSegment(scopeId: String): String =
        scopeId.trim().replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "default" }

    companion object {
        const val PENDING_MARKER_FILE = ".pending_backup"
    }
}
