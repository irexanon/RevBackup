package com.revbackup.core.index

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface CachedAppDao {
    @Query("SELECT * FROM cached_apps ORDER BY label COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<CachedAppEntity>>

    @Query("SELECT * FROM cached_apps WHERE userId = :userId ORDER BY label COLLATE NOCASE ASC")
    suspend fun getByUser(userId: Int): List<CachedAppEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(apps: List<CachedAppEntity>)

    @Query("DELETE FROM cached_apps WHERE userId = :userId")
    suspend fun clearUser(userId: Int)

    @Transaction
    suspend fun replaceForUser(userId: Int, apps: List<CachedAppEntity>) {
        clearUser(userId)
        if (apps.isNotEmpty()) upsertAll(apps)
    }
}

@Dao
interface SnapshotIndexDao {
    @Query("SELECT * FROM snapshot_index ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<SnapshotIndexEntity>>

    @Query("SELECT * FROM snapshot_index ORDER BY createdAt DESC")
    suspend fun getAll(): List<SnapshotIndexEntity>

    @Query("SELECT * FROM snapshot_index WHERE packageName = :packageName ORDER BY createdAt DESC")
    suspend fun getByPackage(packageName: String): List<SnapshotIndexEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: SnapshotIndexEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<SnapshotIndexEntity>)

    @Query("DELETE FROM snapshot_index WHERE ref = :ref")
    suspend fun deleteByRef(ref: String)

    @Query("DELETE FROM snapshot_index")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<SnapshotIndexEntity>) {
        clearAll()
        if (items.isNotEmpty()) upsertAll(items)
    }
}

@Dao
interface UnifiedBackupDao {
    @Query("SELECT * FROM unified_backups ORDER BY createdAtMs DESC")
    fun observeAll(): Flow<List<UnifiedBackupEntity>>

    @Query("SELECT * FROM unified_backups WHERE kind = :kind ORDER BY createdAtMs DESC")
    fun observeByKind(kind: String): Flow<List<UnifiedBackupEntity>>

    @Query("SELECT * FROM unified_backups ORDER BY createdAtMs DESC")
    suspend fun getAll(): List<UnifiedBackupEntity>

    @Query("SELECT * FROM unified_backups WHERE kind = :kind ORDER BY createdAtMs DESC")
    suspend fun getByKind(kind: String): List<UnifiedBackupEntity>

    @Query("SELECT * FROM unified_backups WHERE kind = :kind AND scopeId = :scopeId ORDER BY createdAtMs DESC")
    suspend fun getByKindAndScope(kind: String, scopeId: String): List<UnifiedBackupEntity>

    @Query("SELECT * FROM unified_backups WHERE ref = :ref LIMIT 1")
    suspend fun getByRef(ref: String): UnifiedBackupEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: UnifiedBackupEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(items: List<UnifiedBackupEntity>)

    @Query("DELETE FROM unified_backups WHERE ref = :ref")
    suspend fun deleteByRef(ref: String)

    @Query("DELETE FROM unified_backups WHERE kind = :kind")
    suspend fun deleteByKind(kind: String)

    @Query("DELETE FROM unified_backups")
    suspend fun clearAll()

    @Transaction
    suspend fun replaceAll(items: List<UnifiedBackupEntity>) {
        clearAll()
        if (items.isNotEmpty()) upsertAll(items)
    }
}

@Dao
interface FolderItemDao {
    @Query("SELECT * FROM folder_items ORDER BY displayName COLLATE NOCASE ASC")
    fun observeAll(): Flow<List<FolderItemEntity>>

    @Query("SELECT * FROM folder_items ORDER BY displayName COLLATE NOCASE ASC")
    suspend fun getAll(): List<FolderItemEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: FolderItemEntity)

    @Query("DELETE FROM folder_items WHERE folderId = :folderId")
    suspend fun delete(folderId: String)
}

@Dao
interface ScheduleNoticeDao {
    @Query("SELECT * FROM schedule_notices ORDER BY createdAtMs DESC LIMIT 50")
    fun observeRecent(): Flow<List<ScheduleNoticeEntity>>

    @Query("SELECT * FROM schedule_notices ORDER BY createdAtMs DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 50): List<ScheduleNoticeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(notice: ScheduleNoticeEntity)

    @Query("DELETE FROM schedule_notices WHERE id NOT IN (SELECT id FROM schedule_notices ORDER BY createdAtMs DESC LIMIT :keep)")
    suspend fun pruneToRecent(keep: Int = 50)
}

@Dao
interface DiagnosticLogDao {
    @Query("SELECT * FROM diagnostic_logs ORDER BY timestampMs DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int = 500): Flow<List<DiagnosticLogEntity>>

    @Query("SELECT * FROM diagnostic_logs ORDER BY timestampMs DESC, id DESC LIMIT :limit")
    suspend fun getRecent(limit: Int = 1000): List<DiagnosticLogEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entry: DiagnosticLogEntity)

    @Query("DELETE FROM diagnostic_logs")
    suspend fun clearAll()

    @Query("DELETE FROM diagnostic_logs WHERE id NOT IN (SELECT id FROM diagnostic_logs ORDER BY timestampMs DESC, id DESC LIMIT :keep)")
    suspend fun pruneToRecent(keep: Int = 2000)
}

