package com.revbackup.core.api

import android.graphics.Bitmap
import android.net.Uri
import com.revbackup.core.engine.BackupPlan
import com.revbackup.core.model.*
import com.revbackup.core.store.FolderItemSetup
import com.revbackup.core.index.ScheduleNoticeEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Primary public API exposed by `:revcore`.
 * All operations return [RevResult] with a sealed [RevError] (no exceptions cross this boundary).
 */
interface RevEngine {
    val overview: StateFlow<EnvironmentOverview>
    val lastMessage: StateFlow<String?>
    val lastFailedBatchApps: StateFlow<List<AppEntry>>

    val vault: RevVaultFacade
    val cloud: RevCloudFacade
    val system: RevSystemFacade
    val schedules: RevScheduleFacade

    fun observeProgress(): StateFlow<List<OperationProgress>>
    suspend fun capabilities(): RevResult<EngineCapabilities>
    suspend fun probeEnvironment(reattachOps: Boolean = true): RevResult<EnvironmentOverview>

    suspend fun listApps(userId: Int = 0): RevResult<Pair<List<AppEntry>, List<BackupRecord>>>
    suspend fun loadCachedApps(userId: Int = 0): RevResult<Pair<List<AppEntry>, List<BackupRecord>>>
    suspend fun plan(request: BackupPlanRequest): RevResult<BackupPlan>
    suspend fun startBackup(request: EngineBackupRequest): RevResult<String>
    suspend fun startRestore(request: EngineRestoreRequest): RevResult<String>
    suspend fun verify(packageName: String? = null): RevResult<String>
    suspend fun cancel(opId: String? = null): RevResult<Unit>

    fun dismissCompletedOp(opId: String)
    fun retryLastFailedBatch()
    fun emitMessage(message: String)
    fun clearMessage()
    fun setNotificationSoundsCached(enabled: Boolean)
    suspend fun awaitRunningOperations(timeoutMs: Long = 180_000L)

    fun getCachedAppIcon(packageName: String): Bitmap?
    fun getAppIcon(packageName: String): Bitmap?
    suspend fun loadBackupIconBitmap(ref: String): Bitmap?
}

/**
 * Local vault, app/phone-data inspection, health scanning, retention, and APK bundle installation.
 */
interface RevVaultFacade {
    suspend fun loadBackups(packageFilter: String? = null): RevResult<List<BackupRecord>>
    suspend fun estimateAppSizes(app: AppEntry): RevResult<AppSizeBreakdown>
    suspend fun loadBackupDetailInfo(ref: String, passphrase: String = ""): RevResult<BackupDetailInfo>
    suspend fun setBackupNote(ref: String, note: String, tags: List<String>): RevResult<Boolean>
    fun observeCachedBackups(): Flow<List<BackupRecord>>
    fun observeScheduleNotices(): Flow<List<ScheduleNoticeEntity>>
    suspend fun setBackupPinned(ref: String, pinned: Boolean): RevResult<Boolean>
    suspend fun setBackupLocked(ref: String, locked: Boolean): RevResult<Boolean>
    suspend fun deleteBackup(ref: String): RevResult<Boolean>
    suspend fun prunePackage(packageName: String, keep: Int): RevResult<String>
    suspend fun exportBackupBundle(ref: String): RevResult<File>
    suspend fun exportDirectoryForShare(ref: String, prefix: String): RevResult<File>

    suspend fun getPassphraseStatus(packageName: String = ""): RevResult<PassphraseStatus>
    suspend fun setGlobalPassphrase(password: String): RevResult<Boolean>
    suspend fun setAppPassphrase(packageName: String, password: String): RevResult<Boolean>

    suspend fun loadSpecialCategories(): RevResult<List<SpecialCategoryInfo>>
    suspend fun loadSpecialBackups(): RevResult<List<SpecialBackupRecord>>
    suspend fun loadWallpaperPreview(): RevResult<Bitmap?>
    suspend fun loadMessagePreviews(limit: Int = 50): RevResult<List<MessagePreviewItem>>
    suspend fun loadCallLogPreviews(limit: Int = 50): RevResult<List<CallLogPreviewItem>>
    suspend fun loadRootWifiNetworks(): RevResult<List<WifiNetworkEntry>>
    fun isDefaultSmsApp(): Boolean

    suspend fun loadVolumes(): RevResult<List<StorageVolumeInfo>>
    suspend fun listDirectory(path: String, includeHidden: Boolean = false): RevResult<Pair<String?, List<DirectoryEntry>>>
    suspend fun makeDirectory(parentPath: String, name: String): RevResult<String>
    suspend fun loadPathBackups(): RevResult<List<PathBackupRecord>>
    suspend fun listFolderItems(): RevResult<List<FolderItemSetup>>
    suspend fun detectChangedPackages(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        checkDataDirs: Boolean = false
    ): RevResult<Set<String>>

    suspend fun runBackupHealthScan(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        destinations: List<DestinationConfig>,
        shizukuStatus: ShizukuStatus
    ): RevResult<BackupHealthReport>

    fun buildShareableHealthReport(report: BackupHealthReport): String

    suspend fun bulkDeleteBackups(options: BulkDeleteOptions): RevResult<BulkDeleteResult>
    suspend fun readOldPasswords(): RevResult<List<String>>
    suspend fun addOldPassword(password: String): RevResult<List<String>>
    suspend fun removeOldPassword(index: Int): RevResult<List<String>>
    suspend fun clearOldPasswords(): RevResult<Boolean>

    suspend fun installApkBundleUri(uri: Uri): RevResult<String>
    suspend fun saveImportedApkBundle(uri: Uri): RevResult<SavedApkEntry>
    suspend fun listSavedApks(): RevResult<List<SavedApkEntry>>
    suspend fun deleteSavedApk(absolutePath: String): RevResult<Boolean>
    suspend fun loadOfflineMessagesFromBackup(
        backupRef: String,
        passphrase: String = ""
    ): RevResult<Pair<List<OfflineConversationSummary>, Map<String, List<OfflineChatMessage>>>>
}

/**
 * Cloud destinations, WebDAV/SAF/rclone/Telegram transports, and external backup importers.
 */
interface RevCloudFacade {
    suspend fun loadDestinations(): RevResult<List<DestinationConfig>>
    suspend fun addDestination(dest: DestinationConfig, password: String): RevResult<String>
    suspend fun testDestination(id: String): RevResult<String>
    suspend fun deleteDestination(id: String): RevResult<Boolean>
    suspend fun runCloudDiagnostics(destId: String): RevResult<CloudDiagnosticReport>
    suspend fun scanCloudOrphans(destId: String, localBackups: List<BackupRecord> = emptyList(), keepPerPackage: Int = 5): RevResult<List<CloudOrphanEntry>>
    suspend fun deleteCloudOrphans(destId: String, orphans: List<CloudOrphanEntry>): RevResult<Int>

    suspend fun loadRcloneRemotes(): RevResult<List<RcloneRemoteConfig>>
    suspend fun addRcloneRemote(
        name: String,
        backend: String,
        params: Map<String, String>,
        autoCreateDestination: Boolean = true,
        folderPath: String = "RevBackup"
    ): RevResult<String>
    suspend fun deleteRcloneRemote(name: String): RevResult<Boolean>
    suspend fun startRcloneOAuth(backend: String): RevResult<String>
    suspend fun pollRcloneOAuth(): RevResult<Pair<Boolean, String>>
    suspend fun cancelRcloneOAuth(): RevResult<Boolean>
    fun fetchCloudBinaries()
    suspend fun installRcloneBinary(): RevResult<String>
    suspend fun installGdriveCompanion(): RevResult<String>
    suspend fun loadCloudBinaryStatus(): RevResult<CloudBinaryStatus>

    suspend fun listRcloneBackups(destId: String): RevResult<List<RcloneBackupEntry>>
    fun pullRcloneBackup(destId: String, rref: String)
    suspend fun deleteRcloneBackup(destId: String, rref: String): RevResult<Boolean>
    suspend fun listGdriveBackups(destId: String): RevResult<List<GdriveBackupEntry>>
    fun pullGdriveBackup(entry: GdriveBackupEntry)
    suspend fun deleteGdriveBackup(entry: GdriveBackupEntry): RevResult<Boolean>

    suspend fun checkTelegramSession(): RevResult<TelegramSessionState>
    suspend fun detectTelegramChat(botToken: String): RevResult<Pair<String, String>>
    suspend fun connectTelegramBot(botToken: String, chatId: String): RevResult<TelegramSessionState>
    suspend fun telegramLogout(): RevResult<Boolean>
    suspend fun listTelegramBackups(): RevResult<List<TelegramBackupEntry>>
    fun pullTelegramBackup(entry: TelegramBackupEntry)
    suspend fun deleteTelegramBackup(messageId: String): RevResult<Boolean>

    suspend fun scanSwiftSafTree(treeUri: Uri): RevResult<List<ImportCandidate>>
    suspend fun scanImportBackups(source: ImportSourceType, path: String): RevResult<List<ImportCandidate>>
}

/**
 * Root/Shizuku system tools, ADB tree, SysMount, install source, config, maintenance, and audit log.
 */
interface RevSystemFacade {
    fun probeShizukuStatus(): ShizukuStatus
    fun requestShizukuPermission(): Boolean

    suspend fun listAdbTree(subPath: String = ""): RevResult<List<AdbTreeNode>>
    suspend fun measureAdbSubtree(path: String): RevResult<Long>
    suspend fun loadAdbBackups(): RevResult<List<AdbBackupRecord>>
    suspend fun loadAdbBackupIndex(ref: String): RevResult<List<String>>

    suspend fun loadSysMountInfo(): RevResult<Pair<SysMountStatus, List<SysMountEntry>>>
    suspend fun mountInstalledApp(packageName: String, privApp: Boolean, force: Boolean = false): RevResult<String>
    suspend fun mountSideloadedApk(apkPath: String, splits: List<String>, privApp: Boolean, packageName: String): RevResult<String>
    suspend fun unmountSystemApp(packageName: String): RevResult<String>
    suspend fun runSysMountMaintenance(verb: String): RevResult<String>

    suspend fun getInstallSourceStatus(packageName: String): RevResult<InstallSourceInfo>
    fun applyInstallSourceMode(packageName: String, mode: String)

    suspend fun loadConfig(): RevResult<AppEngineConfig>
    suspend fun saveConfig(config: AppEngineConfig): RevResult<Boolean>
    suspend fun setAppDefaultItems(packageName: String, items: List<String>): RevResult<AppEngineConfig>
    suspend fun toggleExcludedPackage(packageName: String): RevResult<AppEngineConfig>
    suspend fun saveBackupProfile(profile: BackupConfigProfile): RevResult<AppEngineConfig>
    suspend fun deleteBackupProfile(profileId: String): RevResult<AppEngineConfig>
    suspend fun saveAppLabelConfig(config: AppLabelConfig): RevResult<AppEngineConfig>
    suspend fun deleteAppLabelConfig(configId: String): RevResult<AppEngineConfig>
    suspend fun runAppLabelConfig(config: AppLabelConfig, appTags: Map<String, List<String>> = emptyMap()): RevResult<String>
    suspend fun generateAgeKeypair(): RevResult<String>
    suspend fun exportEncryptedConfig(passphrase: String): RevResult<String>
    suspend fun listConfigExports(): RevResult<List<ConfigExportEntry>>
    suspend fun importEncryptedConfig(ref: String, passphrase: String): RevResult<String>
    suspend fun exportPortableSettingsJson(hostPrefsJson: String = "{}"): RevResult<File>
    suspend fun importPortableSettingsJson(rawJsonText: String): RevResult<String>

    suspend fun deleteGmsFilesForApps(packages: List<String>, userId: Int = 0): RevResult<GmsCleanupResult>
    suspend fun collectRawPackageVisibility(): RevResult<RawPackageVisibilityReport>
    suspend fun scanLocalAppBackupsDiagnostic(): RevResult<String>
    suspend fun grantReadRestrictedMessagesAppOp(): RevResult<String>

    fun observeDiagnosticLogs(limit: Int = 500): Flow<List<DiagnosticLogEntry>>
    suspend fun clearDiagnosticLogs(): RevResult<Boolean>
    suspend fun exportDiagnosticLogsText(limit: Int = 1000): RevResult<String>
    suspend fun getFgsQuotaStatus(): RevResult<FgsQuotaStatus>
    fun observePersistedTaskErrors(): StateFlow<List<PersistedTaskError>>
    fun dismissPersistedTaskError(id: String)
    fun clearPersistedTaskErrors()

    suspend fun loadAuditLog(): RevResult<List<AuditLogEntry>>
    suspend fun exportAuditLogFile(): RevResult<File>
    suspend fun clearAuditLog(): RevResult<Boolean>
    suspend fun runMaintenanceVerb(verb: String): RevResult<String>
    suspend fun checkVerifierHealth(): RevResult<VerifierHealth?>
    suspend fun cleanVerifierHealth(): RevResult<String>
    suspend fun checkModuleUpdate(): RevResult<ModuleUpdateInfo>
    suspend fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean): RevResult<String>
    suspend fun readProvenanceJson(): RevResult<String>
    suspend fun bootSweep(): RevResult<Unit>
    fun licenseText(): String
}

/**
 * Schedule persistence, manual triggering, and periodic background tick execution.
 */
interface RevScheduleFacade {
    suspend fun loadSchedules(): RevResult<List<ScheduleJob>>
    suspend fun loadScheduleRuns(limit: Int = 50): RevResult<List<ScheduleRunRecord>>
    suspend fun saveSchedule(job: ScheduleJob): RevResult<String>
    suspend fun deleteSchedule(id: String): RevResult<Boolean>
    suspend fun reorderSchedules(orderedIds: List<String>): RevResult<Boolean>
    suspend fun runScheduleNow(job: ScheduleJob, appTags: Map<String, List<String>> = emptyMap()): RevResult<String>
    suspend fun runScheduledTick(
        isCharging: Boolean = false,
        isOnWifi: Boolean = false,
        batteryPercent: Int = 100,
        trigger: String = "manual",
        tempTenthsC: Int = 300
    ): RevResult<ScheduleTickSummary>

    suspend fun runQuickAction(
        actionKeyOrId: String,
        allowedAppTypes: Set<String> = setOf("user"),
        enableTargetState: Boolean? = null,
        destId: String = "local"
    ): RevResult<String>
}

object RevEngineFactory {
    fun create(environment: EngineEnvironment): RevEngine =
        com.revbackup.core.engine.RevEngineImpl(environment)
}
