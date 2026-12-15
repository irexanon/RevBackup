package com.revbackup.core.api

import android.net.Uri
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.BackupItemType
import com.revbackup.core.model.BackupRecord
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.ImportCandidate
import com.revbackup.core.model.CloudAppBackupEntry
import com.revbackup.core.model.CloudRestoreOptions
import com.revbackup.core.model.RestoreRequest
import com.revbackup.core.privilege.Capability
import com.revbackup.core.privilege.PrivilegeMode

data class BackupPlanRequest(
    val app: AppEntry,
    val requestedItems: Set<BackupItemType>,
    val latestBackup: BackupRecord? = null
)

data class EngineCapabilities(
    val privilegeMode: PrivilegeMode,
    val isRooted: Boolean,
    val shizukuReady: Boolean,
    val capabilities: Set<Capability>,
    val rootBackendName: String
)

sealed interface EngineBackupRequest {
    data class SingleApp(
        val app: AppEntry,
        val request: BackupRequest,
        val autoCloudUpload: Boolean = false,
        val autoCloudWifiOnly: Boolean = true
    ) : EngineBackupRequest

    data class BatchApps(
        val apps: List<AppEntry>,
        val template: BackupRequest,
        val autoCloudUpload: Boolean = false,
        val autoCloudWifiOnly: Boolean = true
    ) : EngineBackupRequest

    data class SpecialPhoneData(
        val categories: List<String>,
        val password: String = "",
        val destId: String = "local",
        val wallpaperPickUri: Uri? = null,
        val portableJson: Boolean = true
    ) : EngineBackupRequest

    data class LocalPath(
        val sourcePath: String,
        val compression: String = "zstd",
        val password: String = "",
        val destId: String = "local",
        val mode: String = "full",
        val dryRun: Boolean = false
    ) : EngineBackupRequest

    data class SafTree(
        val treeUri: Uri,
        val password: String = "",
        val destId: String = "local"
    ) : EngineBackupRequest

    data class AdbTree(
        val paths: List<String>,
        val compression: String = "zstd",
        val encrypt: Boolean = false,
        val password: String = "",
        val destId: String = "local"
    ) : EngineBackupRequest
}

sealed interface EngineRestoreRequest {
    data class SingleApp(val request: RestoreRequest) : EngineRestoreRequest

    data class BatchApps(
        val backups: List<BackupRecord>,
        val items: Set<BackupItemType>,
        val password: String = "",
        val userId: Int = 0,
        val includeSsaid: Boolean = false,
        val includeNetpolicy: Boolean = false,
        val deepSpoof: Boolean = false,
        val allowDowngrade: Boolean = false,
        val inPlaceDowngrade: Boolean = false,
        val includeMagiskDenyList: Boolean = false
    ) : EngineRestoreRequest

    data class BatchCloudApps(
        val entries: List<CloudAppBackupEntry>,
        val options: CloudRestoreOptions = CloudRestoreOptions()
    ) : EngineRestoreRequest

    data class SpecialPhoneData(
        val ref: String,
        val categories: List<String>,
        val password: String = ""
    ) : EngineRestoreRequest

    data class LocalPath(
        val ref: String,
        val password: String = "",
        val customTargetPath: String = ""
    ) : EngineRestoreRequest

    data class SafTree(
        val ref: String,
        val targetTreeUri: Uri? = null,
        val password: String = ""
    ) : EngineRestoreRequest

    data class AdbTree(
        val ref: String,
        val paths: List<String>,
        val password: String = ""
    ) : EngineRestoreRequest

    data class ExternalImport(
        val candidate: ImportCandidate,
        val password: String = "",
        val includeSsaid: Boolean = false,
        val userId: Int = 0
    ) : EngineRestoreRequest
}

data class ScheduleTickSummary(
    val evaluatedCount: Int,
    val ranCount: Int,
    val skippedCount: Int,
    val autoBackedUpNewApps: Int,
    val message: String
)
