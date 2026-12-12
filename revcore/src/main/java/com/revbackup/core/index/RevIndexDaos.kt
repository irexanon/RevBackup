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
