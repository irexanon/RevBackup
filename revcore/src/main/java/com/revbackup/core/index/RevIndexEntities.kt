package com.revbackup.core.index

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord

@Entity(tableName = "cached_apps")
data class CachedAppEntity(
    @PrimaryKey val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val isSystem: Boolean,
    val isSplitApk: Boolean,
    val splitCount: Int,
    val apkSizeBytes: Long,
    val userId: Int,
    val excluded: Boolean,
    val installerPackage: String,
    val isSystemMounted: Boolean,
    val backupCount: Int,
    val latestBackupAt: String,
    val sourceDir: String,
    val splitDirsJoined: String,
    val isInstalled: Boolean,
    val updatedAtMs: Long
) {
    fun toAppEntry(): AppEntry = AppEntry(
        packageName = packageName,
        label = label,
        versionName = versionName,
        versionCode = versionCode,
        isSystem = isSystem,
        isSplitApk = isSplitApk,
        splitCount = splitCount,
        apkSizeBytes = apkSizeBytes,
        userId = userId,
        excluded = excluded,
        installerPackage = installerPackage.takeIf { it.isNotBlank() },
        isSystemMounted = isSystemMounted,
        backupCount = backupCount,
        latestBackupAt = latestBackupAt.takeIf { it.isNotBlank() },
        sourceDir = sourceDir,
        splitSourceDirs = if (splitDirsJoined.isBlank()) emptyList() else splitDirsJoined.split("\n"),
        isInstalled = isInstalled
    )

    companion object {
        fun fromAppEntry(app: AppEntry, nowMs: Long = System.currentTimeMillis()): CachedAppEntity =
            CachedAppEntity(
                packageName = app.packageName,
                label = app.label,
                versionName = app.versionName,
                versionCode = app.versionCode,
                isSystem = app.isSystem,
                isSplitApk = app.isSplitApk,
                splitCount = app.splitCount,
                apkSizeBytes = app.apkSizeBytes,
                userId = app.userId,
                excluded = app.excluded,
                installerPackage = app.installerPackage.orEmpty(),
                isSystemMounted = app.isSystemMounted,
                backupCount = app.backupCount,
                latestBackupAt = app.latestBackupAt.orEmpty(),
                sourceDir = app.sourceDir,
                splitDirsJoined = app.splitSourceDirs.joinToString("\n"),
                isInstalled = app.isInstalled,
                updatedAtMs = nowMs
            )
    }
}

@Entity(tableName = "snapshot_index")
data class SnapshotIndexEntity(
    @PrimaryKey val ref: String,
    val packageName: String,
    val label: String,
    val versionName: String,
    val versionCode: Long,
    val createdAt: String,
    val mode: String,
    val compression: String,
    val sizeBytes: Long,
    val note: String,
    val tagsJoined: String,
    val encrypted: Boolean,
    val locked: Boolean,
    val verified: Boolean,
    val itemsJoined: String,
    val pinned: Boolean,
    val dest: String,
    val userId: Int,
    val indexedAtMs: Long
) {
    fun toBackupRecord(): BackupRecord = BackupRecord(
        ref = ref,
        packageName = packageName,
        label = label,
        versionName = versionName,
        versionCode = versionCode,
        createdAt = createdAt,
        mode = mode,
        compression = compression,
        sizeBytes = sizeBytes,
        note = note,
        tags = if (tagsJoined.isBlank()) emptyList() else tagsJoined.split("\n"),
        encrypted = encrypted,
        locked = locked,
        verified = verified,
        items = if (itemsJoined.isBlank()) listOf("apk") else itemsJoined.split(","),
        pinned = pinned,
        dest = dest,
        userId = userId
    )

    companion object {
        fun fromBackupRecord(record: BackupRecord, nowMs: Long = System.currentTimeMillis()): SnapshotIndexEntity =
            SnapshotIndexEntity(
                ref = record.ref,
                packageName = record.packageName,
                label = record.label,
                versionName = record.versionName,
                versionCode = record.versionCode,
                createdAt = record.createdAt,
                mode = record.mode,
                compression = record.compression,
                sizeBytes = record.sizeBytes,
                note = record.note,
                tagsJoined = record.tags.joinToString("\n"),
                encrypted = record.encrypted,
                locked = record.locked,
                verified = record.verified,
                itemsJoined = record.items.joinToString(","),
                pinned = record.pinned,
                dest = record.dest,
                userId = record.userId,
                indexedAtMs = nowMs
            )
    }
}

@Entity(tableName = "schedule_notices")
data class ScheduleNoticeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val scheduleId: String,
    val title: String,
    val status: String,
    val blockReason: String,
    val detail: String,
    val createdAtMs: Long
)
