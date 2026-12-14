package com.revbackup.core.index

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        CachedAppEntity::class,
        SnapshotIndexEntity::class,
        UnifiedBackupEntity::class,
        FolderItemEntity::class,
        ScheduleNoticeEntity::class,
        DiagnosticLogEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class RevIndexDatabase : RoomDatabase() {
    abstract fun cachedAppDao(): CachedAppDao
    abstract fun snapshotIndexDao(): SnapshotIndexDao
    abstract fun unifiedBackupDao(): UnifiedBackupDao
    abstract fun folderItemDao(): FolderItemDao
    abstract fun scheduleNoticeDao(): ScheduleNoticeDao
    abstract fun diagnosticLogDao(): DiagnosticLogDao

    companion object {
        @Volatile
        private var instance: RevIndexDatabase? = null

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `diagnostic_logs` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `timestampMs` INTEGER NOT NULL,
                        `level` TEXT NOT NULL,
                        `category` TEXT NOT NULL,
                        `tag` TEXT NOT NULL,
                        `message` TEXT NOT NULL,
                        `detail` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diagnostic_logs_timestampMs` ON `diagnostic_logs` (`timestampMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diagnostic_logs_level` ON `diagnostic_logs` (`level`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_diagnostic_logs_category` ON `diagnostic_logs` (`category`)")
            }
        }

        fun getInstance(context: Context): RevIndexDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    RevIndexDatabase::class.java,
                    "revbackup_index.db"
                )
                    .addMigrations(MIGRATION_2_3)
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

