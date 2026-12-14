package com.revbackup.core.index

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.store.BackupKind
import com.revbackup.core.store.FolderItemSetup
import com.revbackup.core.store.UnifiedManifest
import com.revbackup.core.store.UnifiedManifestCodec
import org.json.JSONObject
import java.io.File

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
    val updatedAtMs: Long,
    val dataSizeBytes: Long = 0L,
    val externalSizeBytes: Long = 0L,
    val obbSizeBytes: Long = 0L,
    val lastUpdateTimeMs: Long = 0L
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
        isInstalled = isInstalled,
        dataSizeBytes = dataSizeBytes,
        externalSizeBytes = externalSizeBytes,
        obbSizeBytes = obbSizeBytes,
        lastUpdateTimeMs = lastUpdateTimeMs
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
                updatedAtMs = nowMs,
                dataSizeBytes = app.dataSizeBytes,
                externalSizeBytes = app.externalSizeBytes,
                obbSizeBytes = app.obbSizeBytes,
                lastUpdateTimeMs = app.lastUpdateTimeMs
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

@Entity(
    tableName = "unified_backups",
    indices = [
        Index(value = ["kind", "scopeId"]),
        Index(value = ["createdAtMs"])
    ]
)
data class UnifiedBackupEntity(
    @PrimaryKey val ref: String,
    val backupId: String,
    val kind: String,
    val scopeId: String,
    val title: String,
    val createdAt: String,
    val createdAtMs: Long,
    val mode: String,
    val compression: String,
    val sizeBytes: Long,
    val encrypted: Boolean,
    val locked: Boolean,
    val pinned: Boolean,
    val verified: Boolean,
    val dest: String,
    val userId: Int,
    val runStatus: String,
    val partsSummary: String,
    val manifestJson: String,
    val indexedAtMs: Long
) {
    fun toUnifiedManifest(): UnifiedManifest? = runCatching {
        val dir = File(ref)
        if (dir.exists()) {
            UnifiedManifestCodec.fromDirectory(dir, BackupKind.fromWire(kind))
        } else {
            // Fallback reconstruction when directory is offline/remote-cached
            val o = JSONObject(manifestJson)
            val tmpDir = File(ref)
            UnifiedManifest(
                schemaVersion = o.optInt("schema_version", UnifiedManifest.SCHEMA_VERSION),
                backupId = backupId,
                ref = ref,
                kind = BackupKind.fromWire(kind) ?: BackupKind.APP,
                scopeId = scopeId,
                title = title,
                createdAt = createdAt,
                createdAtMs = createdAtMs,
                mode = mode,
                compression = compression,
                encrypted = encrypted,
                locked = locked,
                pinned = pinned,
                verified = verified,
                sizeBytes = sizeBytes,
                dest = dest,
                userId = userId
            ).also { _ -> tmpDir.hashCode() }
        }
    }.getOrNull()

    companion object {
        fun fromUnifiedManifest(m: UnifiedManifest, nowMs: Long = System.currentTimeMillis()): UnifiedBackupEntity =
            UnifiedBackupEntity(
                ref = m.ref,
                backupId = m.backupId,
                kind = m.kind.wireName,
                scopeId = m.scopeId,
                title = m.title,
                createdAt = m.createdAt,
                createdAtMs = m.createdAtMs,
                mode = m.mode,
                compression = m.compression,
                sizeBytes = m.sizeBytes,
                encrypted = m.encrypted,
                locked = m.locked,
                pinned = m.pinned,
                verified = m.verified,
                dest = m.dest,
                userId = m.userId,
                runStatus = m.runStatus.wireName,
                partsSummary = m.parts.joinToString(",") { "${it.partId}:${it.status.wireName}" },
                manifestJson = UnifiedManifestCodec.toJson(m).toString(),
                indexedAtMs = nowMs
            )
    }
}

@Entity(tableName = "folder_items")
data class FolderItemEntity(
    @PrimaryKey val folderId: String,
    val displayName: String,
    val sourcePath: String,
    val safTreeUri: String,
    val setupCreationTimeMs: Long,
    val latestBackupAt: String,
    val backupCount: Int,
    val latestRef: String
) {
    fun toSetup(): FolderItemSetup = FolderItemSetup(
        folderId = folderId,
        displayName = displayName,
        sourcePath = sourcePath,
        safTreeUri = safTreeUri,
        setupCreationTimeMs = setupCreationTimeMs,
        latestBackupAt = latestBackupAt,
        backupCount = backupCount,
        latestRef = latestRef
    )

    companion object {
        fun fromSetup(s: FolderItemSetup): FolderItemEntity = FolderItemEntity(
            folderId = s.folderId,
            displayName = s.displayName,
            sourcePath = s.sourcePath,
            safTreeUri = s.safTreeUri,
            setupCreationTimeMs = s.setupCreationTimeMs,
            latestBackupAt = s.latestBackupAt,
            backupCount = s.backupCount,
            latestRef = s.latestRef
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

@Entity(
    tableName = "diagnostic_logs",
    indices = [
        Index(value = ["timestampMs"]),
        Index(value = ["level"]),
        Index(value = ["category"])
    ]
)
data class DiagnosticLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val timestampMs: Long,
    val level: String,
    val category: String,
    val tag: String,
    val message: String,
    val detail: String = ""
) {
    fun toModel(): com.revbackup.core.model.DiagnosticLogEntry =
        com.revbackup.core.model.DiagnosticLogEntry(
            id = id,
            timestampMs = timestampMs,
            level = level,
            category = category,
            tag = tag,
            message = message,
            detail = detail
        )
}

