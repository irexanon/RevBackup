package com.revbackup.core.index

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        CachedAppEntity::class,
        SnapshotIndexEntity::class,
        UnifiedBackupEntity::class,
        FolderItemEntity::class,
        ScheduleNoticeEntity::class
    ],
    version = 2,
    exportSchema = false
)
abstract class RevIndexDatabase : RoomDatabase() {
    abstract fun cachedAppDao(): CachedAppDao
    abstract fun snapshotIndexDao(): SnapshotIndexDao
    abstract fun unifiedBackupDao(): UnifiedBackupDao
    abstract fun folderItemDao(): FolderItemDao
    abstract fun scheduleNoticeDao(): ScheduleNoticeDao

    companion object {
        @Volatile
        private var instance: RevIndexDatabase? = null

        fun getInstance(context: Context): RevIndexDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    RevIndexDatabase::class.java,
                    "revbackup_index.db"
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }

        fun createInMemory(context: Context): RevIndexDatabase =
            Room.inMemoryDatabaseBuilder(
                context.applicationContext,
                RevIndexDatabase::class.java
            ).allowMainThreadQueries().build()
    }
}
