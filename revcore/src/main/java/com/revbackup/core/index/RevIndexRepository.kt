package com.revbackup.core.index

import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderItemSetup
import com.revbackup.core.store.UnifiedManifest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room-backed index repository providing instant reactive app/unified-backup lookups,
 * `.manifest` read-through caching, folder setup registry, and schedule notices.
 */
class RevIndexRepository(private val db: RevIndexDatabase) {
    private val appDao = db.cachedAppDao()
    private val snapshotDao = db.snapshotIndexDao()
    private val unifiedDao = db.unifiedBackupDao()
    private val folderDao = db.folderItemDao()
    private val noticeDao = db.scheduleNoticeDao()
    private val diagnosticLogDao = db.diagnosticLogDao()

    val cachedAppsFlow: Flow<List<AppEntry>> =
        appDao.observeAll().map { rows -> rows.map { it.toAppEntry() } }

    val snapshotsFlow: Flow<List<BackupRecord>> =
        snapshotDao.observeAll().map { rows -> rows.map { it.toBackupRecord() } }

    val unifiedBackupsFlow: Flow<List<UnifiedManifest>> =
        unifiedDao.observeAll().map { rows -> rows.mapNotNull { it.toUnifiedManifest() } }

    val folderItemsFlow: Flow<List<FolderItemSetup>> =
        folderDao.observeAll().map { rows -> rows.map { it.toSetup() } }

    val noticesFlow: Flow<List<ScheduleNoticeEntity>> = noticeDao.observeRecent()

    fun observeDiagnosticLogs(limit: Int = 500): Flow<List<com.revbackup.core.model.DiagnosticLogEntry>> =
        diagnosticLogDao.observeRecent(limit).map { rows -> rows.map { it.toModel() } }

    suspend fun logDiagnostic(
        level: String,
        category: String,
        tag: String,
        message: String,
        detail: String = ""
    ) {
        runCatching {
            diagnosticLogDao.insert(
                DiagnosticLogEntity(
                    timestampMs = System.currentTimeMillis(),
                    level = level.uppercase(),
                    category = category.lowercase(),
                    tag = tag,
                    message = message,
                    detail = detail
                )
            )
            diagnosticLogDao.pruneToRecent(2000)
        }
    }

    suspend fun getDiagnosticLogs(limit: Int = 1000): List<com.revbackup.core.model.DiagnosticLogEntry> =
        runCatching { diagnosticLogDao.getRecent(limit).map { it.toModel() } }.getOrDefault(emptyList())

    suspend fun clearDiagnosticLogs() {
        runCatching { diagnosticLogDao.clearAll() }
    }

    suspend fun exportDiagnosticLogsText(limit: Int = 1000): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
        val entries = getDiagnosticLogs(limit).reversed()
        return buildString {
            appendLine("=== RevBackup Diagnostic Log (SLog) ===")
            appendLine("Entries: ${entries.size}")
            appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE}, API ${android.os.Build.VERSION.SDK_INT})")
            appendLine("=======================================")
            entries.forEach { e ->
                val ts = fmt.format(java.util.Date(e.timestampMs))
                append("[$ts] [${e.level}/${e.category}] ${e.tag}: ${e.message}")
                if (e.detail.isNotBlank()) append(" | ${e.detail}")
                appendLine()
            }
        }
    }

    suspend fun getCachedApps(userId: Int): List<AppEntry> =
        appDao.getByUser(userId).map { it.toAppEntry() }

    suspend fun syncApps(userId: Int, apps: List<AppEntry>) {
        val now = System.currentTimeMillis()
        appDao.replaceForUser(userId, apps.map { CachedAppEntity.fromAppEntry(it, now) })
    }

    suspend fun getCachedSnapshots(packageFilter: String? = null): List<BackupRecord> =
        if (packageFilter.isNullOrBlank()) {
            snapshotDao.getAll().map { it.toBackupRecord() }
        } else {
            snapshotDao.getByPackage(packageFilter).map { it.toBackupRecord() }
        }

    suspend fun syncSnapshots(records: List<BackupRecord>) {
        val now = System.currentTimeMillis()
        snapshotDao.replaceAll(records.map { SnapshotIndexEntity.fromBackupRecord(it, now) })
    }

    suspend fun upsertSnapshot(record: BackupRecord) {
        snapshotDao.upsert(SnapshotIndexEntity.fromBackupRecord(record))
    }

    suspend fun deleteSnapshotByRef(ref: String) {
        snapshotDao.deleteByRef(ref)
        unifiedDao.deleteByRef(ref)
    }

    suspend fun upsertUnifiedBackup(manifest: UnifiedManifest) {
        unifiedDao.upsert(UnifiedBackupEntity.fromUnifiedManifest(manifest))
        if (manifest.kind == BackupKind.APP) {
            snapshotDao.upsert(SnapshotIndexEntity.fromBackupRecord(manifest.toBackupRecord()))
        }
    }

    suspend fun syncUnifiedBackups(manifests: List<UnifiedManifest>) {
        val now = System.currentTimeMillis()
        unifiedDao.replaceAll(manifests.map { UnifiedBackupEntity.fromUnifiedManifest(it, now) })
        val appRecs = manifests.filter { it.kind == BackupKind.APP }.map {
            SnapshotIndexEntity.fromBackupRecord(it.toBackupRecord(), now)
        }
        snapshotDao.replaceAll(appRecs)
    }

    suspend fun getUnifiedBackups(kind: BackupKind? = null, scopeId: String? = null): List<UnifiedManifest> {
        val rows = when {
            kind != null && !scopeId.isNullOrBlank() -> unifiedDao.getByKindAndScope(kind.wireName, scopeId)
            kind != null -> unifiedDao.getByKind(kind.wireName)
            else -> unifiedDao.getAll()
        }
        return rows.mapNotNull { it.toUnifiedManifest() }
    }

    suspend fun getUnifiedBackupByRef(ref: String): UnifiedManifest? =
        unifiedDao.getByRef(ref)?.toUnifiedManifest()

    suspend fun deleteUnifiedByRef(ref: String) {
        unifiedDao.deleteByRef(ref)
        snapshotDao.deleteByRef(ref)
    }

    suspend fun getFolderItems(): List<FolderItemSetup> =
        folderDao.getAll().map { it.toSetup() }

    suspend fun upsertFolderItem(item: FolderItemSetup) {
        folderDao.upsert(FolderItemEntity.fromSetup(item))
    }

    suspend fun deleteFolderItem(folderId: String) {
        folderDao.delete(folderId)
    }

    suspend fun recordScheduleNotice(
        scheduleId: String,
        title: String,
        status: String,
        blockReason: String = "",
        detail: String = ""
    ) {
        noticeDao.insert(
            ScheduleNoticeEntity(
                scheduleId = scheduleId,
                title = title,
                status = status,
                blockReason = blockReason,
                detail = detail,
                createdAtMs = System.currentTimeMillis()
            )
        )
        noticeDao.pruneToRecent(50)
    }

    suspend fun getRecentNotices(limit: Int = 50): List<ScheduleNoticeEntity> =
        noticeDao.getRecent(limit)

    suspend fun clearAllSnapshots() {
        snapshotDao.clearAll()
        unifiedDao.clearAll()
    }
}

