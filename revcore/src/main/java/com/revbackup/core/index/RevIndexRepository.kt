package com.revbackup.core.index

import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Room-backed index repository providing instant reactive app/snapshot lookups,
 * `.manifest` read-through caching, and schedule run/block notices.
 */
class RevIndexRepository(private val db: RevIndexDatabase) {
    private val appDao = db.cachedAppDao()
    private val snapshotDao = db.snapshotIndexDao()
    private val noticeDao = db.scheduleNoticeDao()

    val cachedAppsFlow: Flow<List<AppEntry>> =
        appDao.observeAll().map { rows -> rows.map { it.toAppEntry() } }

    val snapshotsFlow: Flow<List<BackupRecord>> =
        snapshotDao.observeAll().map { rows -> rows.map { it.toBackupRecord() } }

    val noticesFlow: Flow<List<ScheduleNoticeEntity>> = noticeDao.observeRecent()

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

    suspend fun clearAllSnapshots() = snapshotDao.clearAll()
}
