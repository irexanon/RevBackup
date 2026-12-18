package com.revbackup.app.ui.viewmodel

import com.revbackup.app.RevFeatureFlags
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.revbackup.app.service.AppEngineEnvironmentFactory
import com.revbackup.core.api.*
import com.revbackup.core.index.ScheduleNoticeEntity
import com.revbackup.core.store.FolderItemSetup
import com.revbackup.core.installer.InstallResultBus
import com.revbackup.core.model.*
import com.revbackup.core.privilege.PrivilegeManager
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.data.preferences.CustomAppLabel
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.service.BootReceiverController
import com.revbackup.app.service.ExactScheduleAlarmScheduler
import com.revbackup.app.service.PackageChangeReceiver
import com.revbackup.app.service.ScheduleWorker
import com.revbackup.app.ui.screens.QuickAppsActionScope
import com.revbackup.app.ui.screens.QuickRestoreScope
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.ThemePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class AppFilter(val label: String) {
    USER("User"),
    BACKED_UP("Backed up"),
    NOT_BACKED_UP("Not backed up"),
    SYSTEM("System"),
    UPDATED("Updated"),
    NOT_INSTALLED("Not installed"),
    ALL("All apps"),
    SPLIT("Split APKs"),
    EXCLUDED("Excluded")
}

enum class AppsScreenMode(
    val headerTitle: String,
    val isSelectionMode: Boolean,
    val isDestructiveRedFab: Boolean = false
) {
    LOCAL_APPS("LOCAL APPS", isSelectionMode = false),
    BACKUP_ALL_APPS("BACKUP ALL APPS", isSelectionMode = true),
    BACKUP_PENDING_APPS("BACKUP PENDING APPS", isSelectionMode = true),
    BACKUP_UPDATED_APPS("BACKUP UPDATED APPS", isSelectionMode = true),
    REDO_EXISTING_BACKUPS("REDO EXISTING BACKUPS", isSelectionMode = true),
    SYNC_DEVICE_TO_CLOUD("SYNC TO CLOUD", isSelectionMode = true),
    RESTORE_ALL_APPS("RESTORE ALL APPS", isSelectionMode = true),
    RESTORE_MISSING_APPS("RESTORE MISSING APPS", isSelectionMode = true),
    RESTORE_NEW_VERSIONS("RESTORE NEW VERSIONS", isSelectionMode = true),
    DELETE_LOCAL_BACKUP("DELETE LOCAL BACKUP", isSelectionMode = true, isDestructiveRedFab = true),
    EXPORT_APPS_LIST("EXPORT APPS LIST", isSelectionMode = true),
    SET_APP_LABELS("SET APP LABELS", isSelectionMode = true),
    ENABLE_DISABLE_APPS("ENABLE/DISABLE APPS", isSelectionMode = true, isDestructiveRedFab = true),
    UNINSTALL_USER_APPS("UNINSTALL USER APPS", isSelectionMode = true, isDestructiveRedFab = true);

    val isBackupFamily: Boolean
        get() = this in setOf(
            BACKUP_ALL_APPS,
            BACKUP_PENDING_APPS,
            BACKUP_UPDATED_APPS,
            REDO_EXISTING_BACKUPS,
            SYNC_DEVICE_TO_CLOUD
        )

    val isRestoreFamily: Boolean
        get() = this in setOf(
            RESTORE_ALL_APPS,
            RESTORE_MISSING_APPS,
            RESTORE_NEW_VERSIONS
        )
}

enum class BatchLabelUpdateMode {
    SET,
    ADD,
    CLEAR
}

enum class AppSortOrder(val label: String) {
    NAME("Name"),
    INSTALL_DATE("Install date"),
    UPDATE_DATE("Update date"),
    BACKUP_DATE("Backup date"),
    SIZE("Backup size")
}

enum class FavoritesFilter {
    ALL,
    FAVORITES,
    NOT_FAVORITES
}

enum class LabelsFilter {
    ALL,
    LABELLED,
    NOT_LABELLED,
    SELECTED
}

data class AppsUiState(
    val isLoading: Boolean = true,
    val selectedUserId: Int = 0,
    val searchQuery: String = "",
    val searchBarOpen: Boolean = false,
    val screenMode: AppsScreenMode = AppsScreenMode.LOCAL_APPS,
    val filter: AppFilter = AppFilter.USER,
    val sortOrder: AppSortOrder = AppSortOrder.NAME,
    val sortAscending: Boolean = true,
    val favoritesFilter: FavoritesFilter = FavoritesFilter.ALL,
    val labelsFilter: LabelsFilter = LabelsFilter.ALL,
    val selectedFilterLabels: Set<String> = emptySet(),
    val apps: List<AppEntry> = emptyList(),
    val backups: List<BackupRecord> = emptyList(),
    val selectedPackages: Set<String> = emptySet(),
    val batchTargetDestId: String = "local",
    val enteredFromBatchMenu: Boolean = false,
    val inspectedApp: AppEntry? = null,
    val inspectedInstallSource: InstallSourceInfo? = null,
    val inspectedPassStatus: PassphraseStatus = PassphraseStatus(),
    val inspectedBackupInfo: BackupDetailInfo? = null,
    val inspectedBackupInfoError: String? = null,
    val inspectedSizeBreakdown: AppSizeBreakdown? = null,
    val detectedChangedPackages: Set<String> = emptySet()
) {
    val userAppsCount: Int get() = apps.count { !it.isSystem && it.isInstalled }
    val backedUpAppsCount: Int get() = apps.count { it.backupCount > 0 }
    val notInstalledBackedUpCount: Int get() = apps.count { !it.isInstalled && it.backupCount > 0 }
    val unbackedUserAppsCount: Int get() = apps.count { !it.isSystem && it.isInstalled && !it.excluded && it.backupCount == 0 }
    val updatedSinceBackupPackages: Set<String>
        get() {
            val latestCodeByPkg = backups.groupBy { it.packageName }
                .mapValues { (_, list) -> list.maxByOrNull { it.createdAt }?.versionCode ?: -1L }
            val verUpdated = apps.filter { app ->
                val savedCode = latestCodeByPkg[app.packageName] ?: return@filter false
                app.isInstalled && savedCode > 0L && app.versionCode > savedCode
            }.map { it.packageName }.toSet()
            return verUpdated + detectedChangedPackages
        }

    val filteredApps: List<AppEntry>
        get() = filteredAppsWithTags(emptyMap())

    fun filteredAppsWithTags(appTags: Map<String, List<String>>): List<AppEntry> {
        val updatedSet = if (filter == AppFilter.UPDATED) updatedSinceBackupPackages else emptySet()
        val backupBytesByPkg = if (sortOrder == AppSortOrder.SIZE) {
            backups.groupBy { it.packageName }.mapValues { (_, list) -> list.maxByOrNull { it.createdAt }?.sizeBytes ?: 0L }
        } else emptyMap()
        val q = searchQuery.trim()
        val matched = apps.filter { app ->
            val tags = appTags[app.packageName].orEmpty()
            val isFav = tags.any { it.equals("Favorites", ignoreCase = true) }
            val nonFavLabels = tags.filterNot { it.equals("Favorites", ignoreCase = true) }

            val matchesFilter = when (filter) {
                AppFilter.ALL -> true
                AppFilter.USER -> !app.isSystem && app.isInstalled
                AppFilter.NOT_BACKED_UP -> !app.isSystem && app.isInstalled && !app.excluded && app.backupCount == 0
                AppFilter.UPDATED -> updatedSet.contains(app.packageName)
                AppFilter.NOT_INSTALLED -> !app.isInstalled && app.backupCount > 0
                AppFilter.SYSTEM -> app.isSystem && app.isInstalled
                AppFilter.BACKED_UP -> app.backupCount > 0
                AppFilter.SPLIT -> app.isSplitApk
                AppFilter.EXCLUDED -> app.excluded
            }
            val matchesFav = when (favoritesFilter) {
                FavoritesFilter.ALL -> true
                FavoritesFilter.FAVORITES -> isFav
                FavoritesFilter.NOT_FAVORITES -> !isFav
            }
            val matchesLabels = when (labelsFilter) {
                LabelsFilter.ALL -> true
                LabelsFilter.LABELLED -> nonFavLabels.isNotEmpty()
                LabelsFilter.NOT_LABELLED -> nonFavLabels.isEmpty()
                LabelsFilter.SELECTED -> selectedFilterLabels.isEmpty() ||
                    tags.any { t -> selectedFilterLabels.any { sel -> sel.equals(t, ignoreCase = true) } }
            }
            val matchesQuery = q.isEmpty() ||
                app.label.contains(q, ignoreCase = true) ||
                app.packageName.contains(q, ignoreCase = true) ||
                tags.any { it.contains(q, ignoreCase = true) }
            matchesFilter && matchesFav && matchesLabels && matchesQuery
        }
        val sorted = when (sortOrder) {
            AppSortOrder.NAME -> matched.sortedBy { it.label.lowercase() }
            AppSortOrder.INSTALL_DATE, AppSortOrder.UPDATE_DATE -> matched.sortedWith(
                compareBy<AppEntry> { it.lastUpdateTimeMs }.thenBy { it.label.lowercase() }
            )
            AppSortOrder.BACKUP_DATE -> matched.sortedWith(
                compareBy<AppEntry> { it.latestBackupAt.orEmpty() }.thenBy { it.label.lowercase() }
            )
            AppSortOrder.SIZE -> matched.sortedWith(
                compareBy<AppEntry> { backupBytesByPkg[it.packageName]?.takeIf { b -> b > 0L } ?: it.apkSizeBytes }
                    .thenBy { it.label.lowercase() }
            )
        }
        return if (sortAscending) sorted else sorted.reversed()
    }
}

data class SystemToolsUiState(
    val specialCategories: List<SpecialCategoryInfo> = emptyList(),
    val specialBackups: List<SpecialBackupRecord> = emptyList(),
    val volumes: List<StorageVolumeInfo> = emptyList(),
    val currentBrowsePath: String = "",
    val parentBrowsePath: String? = null,
    val directoryEntries: List<DirectoryEntry> = emptyList(),
    val pathBackups: List<PathBackupRecord> = emptyList(),
    val folderItems: List<FolderItemSetup> = emptyList(),
    val adbCurrentPath: String = "/data/adb",
    val adbNodes: List<AdbTreeNode> = emptyList(),
    val adbSelectedPaths: Set<String> = emptySet(),
    val adbSizeCache: Map<String, Long> = emptyMap(),
    val adbBackups: List<AdbBackupRecord> = emptyList(),
    val adbRestoreIndex: List<String> = emptyList(),
    val sysMountStatus: SysMountStatus = SysMountStatus(),
    val sysMounts: List<SysMountEntry> = emptyList(),
    val messagePreviews: List<MessagePreviewItem> = emptyList(),
    val callLogPreviews: List<CallLogPreviewItem> = emptyList(),
    val wifiNetworks: List<WifiNetworkEntry> = emptyList(),
    val isLoadingPreviews: Boolean = false
)

data class CloudUiState(
    val destinations: List<DestinationConfig> = emptyList(),
    val rcloneRemotes: List<RcloneRemoteConfig> = emptyList(),
    val rcloneBackups: List<RcloneBackupEntry> = emptyList(),
    val gdriveBackups: List<GdriveBackupEntry> = emptyList(),
    val activeRcloneDestId: String = "",
    val activeGdriveDestId: String = "",
    val binaryStatus: CloudBinaryStatus = CloudBinaryStatus(),
    val oauthPendingUrl: String = "",
    val oauthTokenResult: String = "",
    val telegram: TelegramSessionState = TelegramSessionState(),
    val telegramBackups: List<TelegramBackupEntry> = emptyList(),
    val importSource: ImportSourceType = ImportSourceType.SWIFT_BACKUP,
    val importScanPath: String = "/sdcard/SwiftBackup",
    val importCandidates: List<ImportCandidate> = emptyList(),
    val isScanningImport: Boolean = false,
    val diagnosticReport: CloudDiagnosticReport? = null,
    val cloudOrphans: List<CloudOrphanEntry> = emptyList(),
    val orphanScanDestId: String = "",
    val isRunningCloudMaintenance: Boolean = false,
    val downloadingCloudRrefs: Set<String> = emptySet(),
    val downloadedCloudRrefs: Set<String> = emptySet(),
    val restoringCloudRrefs: Set<String> = emptySet(),
    val destinationTestStatus: Map<String, Pair<Boolean, String>> = emptyMap(),
    val cloudBusy: Boolean = false,
    val isInstallingRclone: Boolean = false,
    val cloudStatusMessage: String? = null,
    val cloudStatusIsError: Boolean = false
)

data class VaultSpaceCategory(
    val id: String,
    val title: String,
    val subtitle: String,
    val bytes: Long,
    val itemCount: Int
)

data class VaultSpaceBreakdown(
    val totalDeviceBytes: Long = 0L,
    val freeDeviceBytes: Long = 0L,
    val vaultTotalBytes: Long = 0L,
    val cacheBytes: Long = 0L,
    val categories: List<VaultSpaceCategory> = emptyList(),
    val orphanedAppsCount: Int = 0,
    val orphanedSnapshotsCount: Int = 0,
    val orphanedBytes: Long = 0L
)

data class AutomateUiState(
    val schedules: List<ScheduleJob> = emptyList(),
    val auditLogs: List<AuditLogEntry> = emptyList(),
    val config: AppEngineConfig = AppEngineConfig(),
    val globalPassSet: Boolean = false,
    val verifierHealth: VerifierHealth? = null,
    val moduleUpdateInfo: ModuleUpdateInfo? = null,
    val configExports: List<ConfigExportEntry> = emptyList(),
    val provenanceJson: String = "",
    val exportedReportFile: File? = null,
    val scheduleNotices: List<ScheduleNoticeEntity> = emptyList(),
    val oldPasswords: List<String> = emptyList(),
    val fgsQuota: FgsQuotaStatus = FgsQuotaStatus(usedMsInLast24h = 0L),
    val savedApks: List<SavedApkEntry> = emptyList(),
    val packageVisibilityReport: RawPackageVisibilityReport? = null,
    val localBackupScanReport: String? = null,
    val offlineMessageThreads: List<OfflineConversationSummary> = emptyList(),
    val offlineMessagesByThread: Map<String, List<OfflineChatMessage>> = emptyMap(),
    val offlineMessagesLoading: Boolean = false,
    val offlineMessagesError: String? = null
)

class RevBackupViewModel(application: Application) : AndroidViewModel(application) {

    /** Launch that logs instead of crashing the app on an unexpected exception. */
    private fun safeLaunch(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        viewModelScope.launch(
            kotlinx.coroutines.CoroutineExceptionHandler { _, t ->
                android.util.Log.e("RevVM", "Unhandled error", t)
            },
            block = block
        )


    private val prefsRepo = AppPreferencesRepository(application.applicationContext)
    val engine: RevEngine = AppEngineEnvironmentFactory.getSharedEngine(
        application.applicationContext,
        prefsRepo
    )

    val overview: StateFlow<EnvironmentOverview> = engine.overview
    val activeOps: StateFlow<List<OperationProgress>> = engine.observeProgress()
    val snackbarMessage: StateFlow<String?> = engine.lastMessage
    val persistedTaskErrors: StateFlow<List<PersistedTaskError>> = engine.system.observePersistedTaskErrors()
    val diagnosticLogs: StateFlow<List<DiagnosticLogEntry>> = engine.system.observeDiagnosticLogs(500).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val uiPreferences: StateFlow<UiPreferences> = prefsRepo.preferencesFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UiPreferences()
    )

    private val _appsState = MutableStateFlow(AppsUiState())
    val appsState: StateFlow<AppsUiState> = _appsState.asStateFlow()

    private val _systemState = MutableStateFlow(SystemToolsUiState())
    val systemState: StateFlow<SystemToolsUiState> = _systemState.asStateFlow()

    private val _cloudState = MutableStateFlow(CloudUiState())
    val cloudState: StateFlow<CloudUiState> = _cloudState.asStateFlow()
    private var oauthPollJob: Job? = null

    private val _automateState = MutableStateFlow(AutomateUiState())
    val automateState: StateFlow<AutomateUiState> = _automateState.asStateFlow()

    private val _showOpProgressOverlay = MutableStateFlow(false)
    val showOpProgressOverlay: StateFlow<Boolean> = _showOpProgressOverlay.asStateFlow()

    private val _shareableBackupFile = MutableStateFlow<File?>(null)
    val shareableBackupFile: StateFlow<File?> = _shareableBackupFile.asStateFlow()

    private val _shizukuStatus = MutableStateFlow(ShizukuStatus())
    val shizukuStatus: StateFlow<ShizukuStatus> = _shizukuStatus.asStateFlow()

    private val _healthReport = MutableStateFlow<BackupHealthReport?>(null)
    val healthReport: StateFlow<BackupHealthReport?> = _healthReport.asStateFlow()

    private val _isScanningHealth = MutableStateFlow(false)
    val isScanningHealth: StateFlow<Boolean> = _isScanningHealth.asStateFlow()

    private val processedCompletedOpIds = HashSet<String>()
    private var packageChangeReceiver: PackageChangeReceiver? = null

    init {
        packageChangeReceiver = runCatching {
            PackageChangeReceiver.register(application.applicationContext)
        }.getOrNull()
        safeLaunch {
            PackageChangeReceiver.lastPackageEventMs.drop(1).collect {
                refreshApps()
            }
        }
        ScheduleWorker.enqueuePeriodicHeartbeat(application.applicationContext)
        safeLaunch {
            var initializedFilter = false
            prefsRepo.preferencesFlow.collect { ui ->
                PrivilegeManager.setPreferredMode(ui.preferredAccessMode)
                if (ui.loaded && !initializedFilter) {
                    initializedFilter = true
                    if (ui.showSystemAppsByDefault) {
                        _appsState.update { st ->
                            if (st.filter == AppFilter.USER) st.copy(filter = AppFilter.ALL) else st
                        }
                    }
                }
            }
        }
        safeLaunch {
            engine.vault.observeCachedBackups().collect { cached ->
                _appsState.update { st ->
                    if (cached.isEmpty() && st.isLoading) {
                        st
                    } else {
                        val grouped = cached.groupBy { it.packageName }
                        val updatedApps = if (st.apps.isEmpty()) st.apps else st.apps.map { app ->
                            val pkgBackups = grouped[app.packageName].orEmpty()
                            val latest = pkgBackups.maxByOrNull { it.createdAt }
                            app.copy(
                                backupCount = pkgBackups.size,
                                latestBackupAt = latest?.createdAt
                            )
                        }
                        val updatedInspected = st.inspectedApp?.let { curr ->
                            updatedApps.firstOrNull { it.packageName == curr.packageName } ?: curr
                        }
                        st.copy(backups = cached, apps = updatedApps, inspectedApp = updatedInspected)
                    }
                }
            }
        }
        safeLaunch {
            engine.observeProgress().collect { ops ->
                val newlyCompleted = ops.filter { it.done && processedCompletedOpIds.add(it.opid) }
                if (newlyCompleted.isNotEmpty()) {
                    refreshApps()
                    refreshSystemTools()
                    refreshCloud()
                    refreshAutomate()
                    engine.probeEnvironment(reattachOps = false)
                }
            }
        }
        safeLaunch {
            engine.vault.observeScheduleNotices().collect { notices ->
                _automateState.update { it.copy(scheduleNotices = notices) }
            }
        }
        refreshAll()
        safeLaunch {
            InstallResultBus.events.collect { ev ->
                if (ev.status == PackageInstaller.STATUS_SUCCESS) {
                    refreshApps()
                }
            }
        }
        runCatching {
            rikka.shizuku.Shizuku.addBinderReceivedListener { refreshShizukuStatus() }
            rikka.shizuku.Shizuku.addRequestPermissionResultListener { _, _ -> refreshShizukuStatus() }
        }
    }

    val lastFailedBatchApps: StateFlow<List<AppEntry>> = engine.lastFailedBatchApps

    fun clearMessage() = engine.clearMessage()
    fun licenseText(): String = engine.system.licenseText()
    fun cancelOperation(opid: String) { safeLaunch { engine.cancel(opid) } }
    fun cancelAllOperations() { safeLaunch { engine.cancel(null) } }
    fun retryLastFailedBatch() {
        engine.retryLastFailedBatch()
        _showOpProgressOverlay.value = true
    }
    fun dismissCompletedOp(opid: String) {
        engine.dismissCompletedOp(opid)
        if (activeOps.value.none { !it.done }) {
            _showOpProgressOverlay.value = false
        }
    }
    fun openOperationProgressOverlay() {
        _showOpProgressOverlay.value = true
    }
    fun closeOperationProgressOverlay() {
        _showOpProgressOverlay.value = false
    }
    fun getAppIcon(packageName: String): Bitmap? = engine.getAppIcon(packageName)
    fun getCachedAppIcon(packageName: String): Bitmap? = engine.getCachedAppIcon(packageName)
    suspend fun loadWallpaperPreview(): Bitmap? = engine.vault.loadWallpaperPreview().getOrNull()

    suspend fun loadAppIconAsync(packageName: String): Bitmap? = withContext(Dispatchers.IO) {
        engine.getAppIcon(packageName) ?: run {
            val latestRef = _appsState.value.backups
                .filter { it.packageName == packageName }
                .maxByOrNull { it.createdAt }
                ?.ref
            if (!latestRef.isNullOrBlank()) engine.loadBackupIconBitmap(latestRef) else null
        }
    }

    fun exportBackupForShare(ref: String) {
        safeLaunch {
            engine.vault.exportBackupBundle(ref).onOk { file ->
                _shareableBackupFile.value = file
            }.onErr {
                engine.emitMessage(it.message ?: "Failed to prepare backup bundle")
            }
        }
    }

    fun exportDirectoryForShare(ref: String, prefix: String) {
        safeLaunch {
            engine.vault.exportDirectoryForShare(ref, prefix).onOk { file ->
                _shareableBackupFile.value = file
            }.onErr {
                engine.emitMessage(it.message ?: "Failed to prepare backup ZIP")
            }
        }
    }

    fun consumeShareableBackupFile() {
        _shareableBackupFile.value = null
    }

    fun refreshAll() {
        // Start app list hydration immediately in parallel instead of waiting behind probeEnvironment()
        refreshApps()
        refreshShizukuStatus()
        safeLaunch {
            engine.probeEnvironment()
            refreshSystemTools()
            refreshCloud()
            refreshAutomate()
        }
    }

    fun refreshShizukuStatus() {
        _shizukuStatus.value = engine.system.probeShizukuStatus()
    }

    fun requestShizukuPermission() {
        val requested = engine.system.requestShizukuPermission()
        if (!requested) {
            engine.emitMessage("Start Shizuku app first, then tap Request Permission.")
        }
        refreshShizukuStatus()
    }

    fun runBackupHealthScan() {
        if (_isScanningHealth.value) return
        safeLaunch {
            _isScanningHealth.value = true
            val report = engine.vault.runBackupHealthScan(
                apps = _appsState.value.apps,
                backups = _appsState.value.backups,
                destinations = if (RevFeatureFlags.isCloudEnabled) _cloudState.value.destinations else emptyList(),
                shizukuStatus = _shizukuStatus.value
            )
            _healthReport.value = report.getOrNull()
            _isScanningHealth.value = false
        }
    }

    fun clearHealthReport() {
        _healthReport.value = null
    }

    fun installApkBundleUri(uri: Uri) {
        safeLaunch { engine.vault.installApkBundleUri(uri) }
        _showOpProgressOverlay.value = true
    }

    // ---- Apps Actions ----

    fun refreshApps(
        userId: Int = _appsState.value.selectedUserId,
        deepScanDataDirs: Boolean = false
    ) {
        safeLaunch {
            val hadNoApps = _appsState.value.apps.isEmpty() || _appsState.value.selectedUserId != userId
            if (hadNoApps) {
                // 0ms Room cache-first emission so the app list renders immediately before PackageManager sync
                val (cachedApps, cachedBackups) = engine.loadCachedApps(userId)
                    .getOrDefault(emptyList<AppEntry>() to emptyList())
                if (cachedApps.isNotEmpty()) {
                    _appsState.update { st ->
                        st.copy(
                            isLoading = false,
                            selectedUserId = userId,
                            apps = cachedApps,
                            backups = if (st.backups.isEmpty()) cachedBackups else st.backups
                        )
                    }
                } else {
                    _appsState.update { it.copy(isLoading = true, selectedUserId = userId) }
                }
            } else {
                _appsState.update { it.copy(selectedUserId = userId) }
            }

            val (apps, backups) = engine.listApps(userId).getOrDefault(emptyList<AppEntry>() to emptyList())
            // Fast in-memory versionCode / APK-mtime diff on routine refresh; batched root data scan only when requested
            val changedPkgs = engine.vault.detectChangedPackages(
                apps = apps,
                backups = backups,
                checkDataDirs = deepScanDataDirs && overview.value.isRooted
            ).getOrDefault(emptySet())
            _appsState.update { state ->
                val updatedInspected = state.inspectedApp?.let { curr ->
                    apps.firstOrNull { it.packageName == curr.packageName } ?: curr
                }
                val wasLoading = state.isLoading
                val autoSelected = if (wasLoading && state.selectedPackages.isEmpty()) {
                    when (state.screenMode) {
                        AppsScreenMode.BACKUP_ALL_APPS -> apps.filter { !it.isSystem && it.isInstalled && !it.excluded }.map { it.packageName }.toSet()
                        AppsScreenMode.RESTORE_ALL_APPS -> apps.filter { it.backupCount > 0 }.map { it.packageName }.toSet()
                        else -> state.selectedPackages
                    }
                } else state.selectedPackages
                state.copy(
                    isLoading = false,
                    apps = apps,
                    backups = backups,
                    selectedPackages = autoSelected,
                    inspectedApp = updatedInspected,
                    detectedChangedPackages = if (deepScanDataDirs) changedPkgs else (state.detectedChangedPackages + changedPkgs)
                )
            }
        }
    }

    fun updateSearchQuery(query: String) = _appsState.update { it.copy(searchQuery = query) }
    fun setSearchBarOpen(open: Boolean) = _appsState.update {
        it.copy(searchBarOpen = open, searchQuery = if (!open) "" else it.searchQuery)
    }
    fun updateAppFilter(filter: AppFilter) {
        _appsState.update { it.copy(filter = filter) }
        if (filter == AppFilter.UPDATED && overview.value.isRooted) {
            safeLaunch {
                val cur = _appsState.value
                val deepChanged = engine.vault.detectChangedPackages(
                    apps = cur.apps,
                    backups = cur.backups,
                    checkDataDirs = true
                ).getOrDefault(emptySet())
                _appsState.update { it.copy(detectedChangedPackages = deepChanged) }
            }
        }
    }
    fun updateSortOrder(order: AppSortOrder) = _appsState.update { it.copy(sortOrder = order) }

    fun applyAppsSortAndFilters(
        filter: AppFilter,
        sortOrder: AppSortOrder,
        sortAscending: Boolean,
        favoritesFilter: FavoritesFilter,
        labelsFilter: LabelsFilter,
        selectedLabels: Set<String>,
        selectedUserId: Int
    ) {
        val userChanged = _appsState.value.selectedUserId != selectedUserId
        _appsState.update {
            it.copy(
                filter = filter,
                sortOrder = sortOrder,
                sortAscending = sortAscending,
                favoritesFilter = favoritesFilter,
                labelsFilter = labelsFilter,
                selectedFilterLabels = selectedLabels
            )
        }
        if (userChanged) {
            refreshApps(selectedUserId)
        }
        if (filter == AppFilter.UPDATED && overview.value.isRooted) {
            updateAppFilter(filter)
        }
    }

    fun enterAppsMode(
        mode: AppsScreenMode,
        openSearch: Boolean = false,
        fromBatchMenu: Boolean = false,
        targetDestId: String = "local"
    ) {
        val defaultFilter = if (uiPreferences.value.showSystemAppsByDefault) AppFilter.ALL else AppFilter.USER
        val tags = uiPreferences.value.appTags
        _appsState.update { st ->
            when (mode) {
                AppsScreenMode.LOCAL_APPS -> st.copy(
                    screenMode = AppsScreenMode.LOCAL_APPS,
                    searchBarOpen = openSearch,
                    searchQuery = if (!openSearch) "" else st.searchQuery,
                    selectedPackages = emptySet(),
                    batchTargetDestId = "local",
                    enteredFromBatchMenu = false
                )
                AppsScreenMode.BACKUP_ALL_APPS -> {
                    val userPkgs = st.apps
                        .filter { (defaultFilter == AppFilter.ALL || !it.isSystem) && it.isInstalled && !it.excluded }
                        .map { it.packageName }
                        .toSet()
                    st.copy(
                        screenMode = mode,
                        filter = defaultFilter,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = userPkgs,
                        batchTargetDestId = targetDestId,
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.BACKUP_PENDING_APPS -> {
                    val pkgs = st.apps
                        .filter { !it.isSystem && it.isInstalled && !it.excluded && it.backupCount == 0 }
                        .map { it.packageName }
                        .toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.NOT_BACKED_UP,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = targetDestId,
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.BACKUP_UPDATED_APPS -> {
                    val updated = st.updatedSinceBackupPackages
                    val pkgs = st.apps
                        .filter { it.isInstalled && !it.excluded && updated.contains(it.packageName) }
                        .map { it.packageName }
                        .toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.UPDATED,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = targetDestId,
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.REDO_EXISTING_BACKUPS,
                AppsScreenMode.SYNC_DEVICE_TO_CLOUD -> {
                    val pkgs = st.apps
                        .filter { it.isInstalled && !it.excluded && it.backupCount > 0 }
                        .map { it.packageName }
                        .toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.BACKED_UP,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = targetDestId,
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.RESTORE_ALL_APPS -> {
                    val pkgs = st.apps.filter { it.backupCount > 0 }.map { it.packageName }.toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.BACKED_UP,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = "local",
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.RESTORE_MISSING_APPS -> {
                    val pkgs = st.apps.filter { !it.isInstalled && it.backupCount > 0 }.map { it.packageName }.toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.NOT_INSTALLED,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = "local",
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.RESTORE_NEW_VERSIONS -> {
                    val latestByPkg = st.backups.groupBy { it.packageName }
                        .mapValues { (_, list) -> list.maxByOrNull { it.createdAt } }
                    val pkgs = st.apps.filter { app ->
                        val savedCode = latestByPkg[app.packageName]?.versionCode ?: -1L
                        app.isInstalled && savedCode > app.versionCode
                    }.map { it.packageName }.toSet()
                    st.copy(
                        screenMode = mode,
                        filter = AppFilter.BACKED_UP,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        batchTargetDestId = "local",
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.DELETE_LOCAL_BACKUP -> st.copy(
                    screenMode = mode,
                    filter = AppFilter.BACKED_UP,
                    searchBarOpen = false,
                    searchQuery = "",
                    selectedPackages = emptySet(),
                    enteredFromBatchMenu = fromBatchMenu
                )
                AppsScreenMode.EXPORT_APPS_LIST -> {
                    val activeFilter = if (fromBatchMenu) st.filter else defaultFilter
                    val pkgs = st.copy(filter = activeFilter, searchQuery = "")
                        .filteredAppsWithTags(tags)
                        .map { it.packageName }
                        .toSet()
                    st.copy(
                        screenMode = mode,
                        filter = activeFilter,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = pkgs,
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.SET_APP_LABELS,
                AppsScreenMode.ENABLE_DISABLE_APPS -> {
                    val activeFilter = if (fromBatchMenu) st.filter else defaultFilter
                    st.copy(
                        screenMode = mode,
                        filter = activeFilter,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = emptySet(),
                        enteredFromBatchMenu = fromBatchMenu
                    )
                }
                AppsScreenMode.UNINSTALL_USER_APPS -> st.copy(
                    screenMode = mode,
                    filter = AppFilter.USER,
                    searchBarOpen = false,
                    searchQuery = "",
                    selectedPackages = emptySet(),
                    enteredFromBatchMenu = fromBatchMenu
                )
            }
        }
    }

    fun startQuickSelectionWithPackage(pkg: String) {
        _appsState.update { st ->
            st.copy(
                screenMode = AppsScreenMode.BACKUP_ALL_APPS,
                selectedPackages = setOf(pkg),
                enteredFromBatchMenu = true
            )
        }
    }

    fun exitBatchModeToLocalApps() {
        val defaultFilter = if (uiPreferences.value.showSystemAppsByDefault) AppFilter.ALL else AppFilter.USER
        _appsState.update { st ->
            st.copy(
                screenMode = AppsScreenMode.LOCAL_APPS,
                filter = defaultFilter,
                selectedPackages = emptySet(),
                batchTargetDestId = "local",
                enteredFromBatchMenu = false
            )
        }
    }

    fun toggleSelectPackage(pkg: String) {
        _appsState.update { st ->
            val next = if (st.selectedPackages.contains(pkg)) st.selectedPackages - pkg else st.selectedPackages + pkg
            st.copy(selectedPackages = next)
        }
    }

    fun clearSelection() = _appsState.update {
        it.copy(
            selectedPackages = emptySet(),
            screenMode = AppsScreenMode.LOCAL_APPS,
            batchTargetDestId = "local",
            enteredFromBatchMenu = false
        )
    }

    fun selectAllFiltered() {
        val tags = uiPreferences.value.appTags
        _appsState.update { st ->
            val visiblePkgs = st.filteredAppsWithTags(tags).map { it.packageName }.toSet()
            st.copy(selectedPackages = st.selectedPackages + visiblePkgs)
        }
    }

    fun deselectAllFiltered() {
        val tags = uiPreferences.value.appTags
        _appsState.update { st ->
            val visiblePkgs = st.filteredAppsWithTags(tags).map { it.packageName }.toSet()
            st.copy(selectedPackages = st.selectedPackages - visiblePkgs)
        }
    }

    fun selectUnbackedUpApps() {
        enterAppsMode(AppsScreenMode.BACKUP_PENDING_APPS, fromBatchMenu = true)
    }

    fun startQuickBackupUserApps(onlyMissing: Boolean = false) {
        val st = _appsState.value
        val updatedPkgs = if (onlyMissing) st.updatedSinceBackupPackages else emptySet()
        val targets = st.apps.filter { app ->
            !app.isSystem && app.isInstalled && !app.excluded && (!onlyMissing || app.backupCount == 0 || updatedPkgs.contains(app.packageName))
        }
        if (targets.isEmpty()) {
            engine.emitMessage(if (onlyMissing) "All user apps are already backed up & up to date!" else "No user apps found to back up.")
            return
        }
        val rooted = overview.value.isRooted
        val cfg = _automateState.value.config
        val template = BackupRequest(
            packageName = "",
            userId = st.selectedUserId,
            mode = BackupMode.FULL,
            compression = CompressionCodec.fromApiKey(cfg.compression),
            items = if (rooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS) else setOf(BackupItemType.APK, BackupItemType.MEDIA),
            encryptData = cfg.encryptDataDefault,
            encryptApk = cfg.encryptApkDefault,
            verify = cfg.verifyByDefault
        )
        safeLaunch {
            engine.startBackup(
                EngineBackupRequest.BatchApps(
                    apps = targets,
                    template = template,
                    autoCloudUpload = RevFeatureFlags.isCloudEnabled && cfg.autoCloudUpload,
                    autoCloudWifiOnly = cfg.autoCloudWifiOnly
                )
            )
        }
        _showOpProgressOverlay.value = true
    }

    fun startQuickAppActionBackup(
        scope: QuickAppsActionScope,
        destId: String = "local",
        templateOverride: BackupRequest? = null
    ) {
        val st = _appsState.value
        val updatedPkgs = st.updatedSinceBackupPackages
        val targets = when (scope) {
            QuickAppsActionScope.ALL_USER -> st.apps.filter { !it.isSystem && it.isInstalled && !it.excluded }
            QuickAppsActionScope.PENDING -> st.apps.filter { !it.isSystem && it.isInstalled && !it.excluded && it.backupCount == 0 }
            QuickAppsActionScope.UPDATED -> st.apps.filter { it.isInstalled && !it.excluded && updatedPkgs.contains(it.packageName) }
            QuickAppsActionScope.REDO_EXISTING -> st.apps.filter { it.isInstalled && !it.excluded && it.backupCount > 0 }
        }
        if (targets.isEmpty()) {
            val emptyMsg = when (scope) {
                QuickAppsActionScope.ALL_USER -> "No installed user apps found to back up."
                QuickAppsActionScope.PENDING -> "All user apps already have backups on this device."
                QuickAppsActionScope.UPDATED -> "No apps have newer installed versions since their last backup."
                QuickAppsActionScope.REDO_EXISTING -> "No existing app backups found to redo."
            }
            engine.emitMessage(emptyMsg)
            return
        }
        val rooted = overview.value.isRooted
        val cfg = _automateState.value.config
        val effectiveDestId = if (RevFeatureFlags.isCloudEnabled) destId else "local"
        val template = (templateOverride ?: BackupRequest(
            packageName = "",
            userId = st.selectedUserId,
            mode = BackupMode.FULL,
            compression = CompressionCodec.fromApiKey(cfg.compression),
            items = if (rooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS) else setOf(BackupItemType.APK, BackupItemType.MEDIA),
            encryptData = cfg.encryptDataDefault,
            encryptApk = cfg.encryptApkDefault,
            destId = effectiveDestId,
            verify = cfg.verifyByDefault
        )).copy(
            userId = st.selectedUserId,
            destId = if (RevFeatureFlags.isCloudEnabled) (templateOverride?.destId?.ifBlank { effectiveDestId } ?: effectiveDestId) else "local"
        )
        safeLaunch {
            engine.startBackup(
                EngineBackupRequest.BatchApps(
                    apps = targets,
                    template = template,
                    autoCloudUpload = RevFeatureFlags.isCloudEnabled && (cfg.autoCloudUpload || effectiveDestId != "local"),
                    autoCloudWifiOnly = if (effectiveDestId != "local") false else cfg.autoCloudWifiOnly
                )
            )
        }
        _showOpProgressOverlay.value = true
    }

    fun prepareQuickBackupApps(
        scope: QuickAppsActionScope,
        destId: String = "local",
        asCloudSync: Boolean = false
    ): Int {
        val mode = when {
            asCloudSync -> AppsScreenMode.SYNC_DEVICE_TO_CLOUD
            scope == QuickAppsActionScope.ALL_USER -> AppsScreenMode.BACKUP_ALL_APPS
            scope == QuickAppsActionScope.PENDING -> AppsScreenMode.BACKUP_PENDING_APPS
            scope == QuickAppsActionScope.UPDATED -> AppsScreenMode.BACKUP_UPDATED_APPS
            else -> AppsScreenMode.REDO_EXISTING_BACKUPS
        }
        enterAppsMode(mode = mode, fromBatchMenu = false, targetDestId = destId)
        return _appsState.value.selectedPackages.size
    }

    fun prepareQuickRestoreApps(scope: QuickRestoreScope): Int {
        val mode = when (scope) {
            QuickRestoreScope.ALL_BACKED_UP -> AppsScreenMode.RESTORE_ALL_APPS
            QuickRestoreScope.MISSING -> AppsScreenMode.RESTORE_MISSING_APPS
            QuickRestoreScope.NEW_VERSIONS -> AppsScreenMode.RESTORE_NEW_VERSIONS
        }
        enterAppsMode(mode = mode, fromBatchMenu = false)
        return _appsState.value.selectedPackages.size
    }

    fun deleteMissingAppBackups() {
        safeLaunch {
            val installedPkgs = _appsState.value.apps.filter { it.isInstalled }.map { it.packageName }.toSet()
            val toDelete = _appsState.value.backups.filter { !installedPkgs.contains(it.packageName) }
            if (toDelete.isEmpty()) {
                engine.emitMessage("No backups of missing apps found on this device.")
                return@safeLaunch
            }
            var removed = 0
            toDelete.forEach { rec ->
                if (engine.vault.deleteBackup(rec.ref).getOrDefault(false)) removed++
            }
            engine.emitMessage("Deleted $removed backup snapshot(s) of missing apps")
            refreshApps()
        }
    }

    fun emitMessage(message: String) = engine.emitMessage(message)

    fun startVerifyAllBackups() {
        safeLaunch { engine.verify(null) }
        _showOpProgressOverlay.value = true
    }

    fun inspectApp(app: AppEntry?) {
        _appsState.update {
            it.copy(
                inspectedApp = app,
                inspectedInstallSource = null,
                inspectedPassStatus = PassphraseStatus(),
                inspectedBackupInfo = null,
                inspectedBackupInfoError = null,
                inspectedSizeBreakdown = null
            )
        }
        if (app != null) {
            safeLaunch {
                val src = if (app.isInstalled) engine.system.getInstallSourceStatus(app.packageName).getOrNull() else null
                val passSt = engine.vault.getPassphraseStatus(app.packageName).getOrDefault(PassphraseStatus())
                _appsState.update { it.copy(inspectedInstallSource = src, inspectedPassStatus = passSt) }
                val sizes = engine.vault.estimateAppSizes(app).getOrNull()
                _appsState.update { st ->
                    if (st.inspectedApp?.packageName == app.packageName) st.copy(inspectedSizeBreakdown = sizes) else st
                }
            }
        }
    }

    fun inspectBackupDetails(ref: String, passphrase: String = "") {
        _appsState.update { it.copy(inspectedBackupInfo = null, inspectedBackupInfoError = null) }
        safeLaunch {
            engine.vault.loadBackupDetailInfo(ref, passphrase).onOk { info ->
                _appsState.update { it.copy(inspectedBackupInfo = info, inspectedBackupInfoError = null) }
            }.onErr { err ->
                _appsState.update { it.copy(inspectedBackupInfoError = err.message ?: "Failed to inspect backup") }
            }
        }
    }

    fun clearInspectedBackupDetails() {
        _appsState.update { it.copy(inspectedBackupInfo = null, inspectedBackupInfoError = null) }
    }

    fun startSingleBackup(app: AppEntry, request: BackupRequest) {
        val prefs = uiPreferences.value
        val safeReq = if (RevFeatureFlags.isCloudEnabled) request else request.copy(destId = "local")
        safeLaunch { engine.startBackup(EngineBackupRequest.SingleApp(app, safeReq, RevFeatureFlags.isCloudEnabled && prefs.autoCloudUpload, prefs.autoCloudWifiOnly)) }
        if (!safeReq.dryRun) _showOpProgressOverlay.value = true
    }

    fun startBatchBackup(template: BackupRequest) {
        val selected = _appsState.value.apps.filter { _appsState.value.selectedPackages.contains(it.packageName) && it.isInstalled }
        if (selected.isEmpty()) {
            engine.emitMessage("Select at least one installed app to back up.")
            return
        }
        val prefs = uiPreferences.value
        val safeTemplate = if (RevFeatureFlags.isCloudEnabled) template else template.copy(destId = "local")
        safeLaunch { engine.startBackup(EngineBackupRequest.BatchApps(selected, safeTemplate, RevFeatureFlags.isCloudEnabled && prefs.autoCloudUpload, prefs.autoCloudWifiOnly)) }
        clearSelection()
        if (!template.dryRun) _showOpProgressOverlay.value = true
    }

    fun startSingleRestore(request: RestoreRequest) {
        safeLaunch { engine.startRestore(EngineRestoreRequest.SingleApp(request)) }
        if (!request.testOnly) _showOpProgressOverlay.value = true
    }

    fun startBatchRestoreForSelected(
        passphrase: String,
        spoofInstaller: Boolean,
        includeSsaid: Boolean = false,
        ssaidPackages: List<String> = emptyList(),
        includeNetpolicy: Boolean = false,
        dataOnly: Boolean = false,
        customItems: Set<BackupItemType> = emptySet(),
        allowDowngrade: Boolean = false,
        inPlaceDowngrade: Boolean = false,
        includeMagiskDenyList: Boolean = false
    ) {
        val selectedPkgs = _appsState.value.selectedPackages
        val latestPerPkg = _appsState.value.backups
            .filter { selectedPkgs.contains(it.packageName) }
            .groupBy { it.packageName }
            .mapNotNull { (_, list) -> list.maxByOrNull { it.createdAt } }
        if (latestPerPkg.isEmpty()) {
            engine.emitMessage("None of the selected apps have backups to restore.")
            return
        }
        val batchItems = when {
            customItems.isNotEmpty() -> customItems
            dataOnly -> setOf(
                BackupItemType.DATA, BackupItemType.DATA_DE, BackupItemType.EXTERNAL,
                BackupItemType.OBB, BackupItemType.MEDIA, BackupItemType.PERMISSIONS
            )
            else -> emptySet()
        }
        safeLaunch {
            engine.startRestore(
                EngineRestoreRequest.BatchApps(
                    backups = latestPerPkg,
                    items = batchItems,
                    password = passphrase,
                    userId = _appsState.value.selectedUserId,
                    includeSsaid = includeSsaid,
                    includeNetpolicy = includeNetpolicy,
                    deepSpoof = spoofInstaller,
                    allowDowngrade = allowDowngrade,
                    inPlaceDowngrade = inPlaceDowngrade,
                    includeMagiskDenyList = includeMagiskDenyList,
                    ssaidPackages = ssaidPackages.toSet()
                )
            )
        }
        clearSelection()
        _showOpProgressOverlay.value = true
    }

    fun startSwiftBatchRestore(selectedParts: Set<BackupItemType>) {
        val cfg = _automateState.value.config
        val rooted = overview.value.isRooted
        val expanded = buildSet {
            addAll(selectedParts)
            if (rooted && selectedParts.contains(BackupItemType.DATA)) {
                add(BackupItemType.DATA_DE)
                if (!cfg.runtimePermissionsRestoreMode.equals("none", ignoreCase = true)) {
                    add(BackupItemType.PERMISSIONS)
                }
            }
        }
        startBatchRestoreForSelected(
            passphrase = "",
            spoofInstaller = cfg.forcePlayStoreInstaller || cfg.spoofInstallerDefault,
            includeSsaid = false,
            ssaidPackages = emptyList(),
            includeNetpolicy = rooted && cfg.restoreSpecialDataDefault,
            dataOnly = !expanded.contains(BackupItemType.APK) && expanded.any { it != BackupItemType.APK },
            customItems = expanded,
            allowDowngrade = cfg.allowBatchApkDowngrades,
            inPlaceDowngrade = rooted && cfg.inPlaceApkDowngrades,
            includeMagiskDenyList = rooted && cfg.includeMagiskDenyList
        )
    }

    fun toggleExcludeApp(pkg: String) {
        safeLaunch {
            val updatedCfg = engine.system.toggleExcludedPackage(pkg).getOrDefault(_automateState.value.config)
            _automateState.update { it.copy(config = updatedCfg) }
            refreshApps()
        }
    }

    fun saveAppDefaultItems(pkg: String, items: List<String>) {
        safeLaunch {
            val updatedCfg = engine.system.setAppDefaultItems(pkg, items).getOrDefault(_automateState.value.config)
            _automateState.update { it.copy(config = updatedCfg) }
            engine.emitMessage(if (items.isEmpty()) "Reset to global backup parts for $pkg" else "Saved default backup parts for $pkg")
        }
    }

    fun setAppDefaultPassphrase(pkg: String, passphrase: String) {
        safeLaunch {
            val ok = engine.vault.setAppPassphrase(pkg, passphrase).getOrDefault(false)
            val passSt = engine.vault.getPassphraseStatus(pkg).getOrDefault(PassphraseStatus())
            _appsState.update { it.copy(inspectedPassStatus = passSt) }
            engine.emitMessage(
                if (passphrase.isBlank()) "Cleared per-app password"
                else if (ok) "Saved per-app default password"
                else "Could not save per-app password"
            )
        }
    }

    fun toggleBackupPinned(ref: String, pinned: Boolean) {
        safeLaunch {
            if (engine.vault.setBackupPinned(ref, pinned).getOrDefault(false)) {
                engine.emitMessage(if (pinned) "Pinned backup (protected from prune)" else "Unpinned backup")
                refreshApps()
            } else {
                engine.emitMessage("Could not update pin state")
            }
        }
    }

    fun updateBackupNote(ref: String, note: String, tagsRaw: String) {
        safeLaunch {
            val tags = tagsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (engine.vault.setBackupNote(ref, note, tags).getOrDefault(false)) {
                engine.emitMessage("Updated note & tags")
                refreshApps()
            }
        }
    }

    fun toggleBackupLocked(ref: String, locked: Boolean) {
        safeLaunch {
            if (engine.vault.setBackupLocked(ref, locked).getOrDefault(false)) {
                engine.emitMessage(if (locked) "Locked snapshot (protected from delete & prune)" else "Unlocked snapshot")
                refreshApps()
            } else {
                engine.emitMessage("Could not update snapshot lock")
            }
        }
    }

    fun saveAppBackupRules(
        pkg: String,
        includeGlobs: List<String>,
        excludeGlobs: List<String>,
        maxSizeMb: Int
    ) {
        safeLaunch {
            val curr = _automateState.value.config
            val nextInc = curr.appIncludeGlobs.toMutableMap().apply {
                val cleaned = includeGlobs.map { it.trim() }.filter { it.isNotBlank() }
                if (cleaned.isEmpty()) remove(pkg) else put(pkg, cleaned)
            }
            val nextExc = curr.appExcludeGlobs.toMutableMap().apply {
                val cleaned = excludeGlobs.map { it.trim() }.filter { it.isNotBlank() }
                if (cleaned.isEmpty()) remove(pkg) else put(pkg, cleaned)
            }
            val nextLimit = curr.appMaxSizeMb.toMutableMap().apply {
                if (maxSizeMb <= 0) remove(pkg) else put(pkg, maxSizeMb)
            }
            val updated = curr.copy(
                appIncludeGlobs = nextInc,
                appExcludeGlobs = nextExc,
                appMaxSizeMb = nextLimit
            )
            engine.system.saveConfig(updated)
            _automateState.update { it.copy(config = updated) }
            engine.emitMessage("Saved backup filter & size rules for $pkg")
        }
    }

    fun deleteBackup(ref: String) {
        safeLaunch {
            if (engine.vault.deleteBackup(ref).getOrDefault(false)) {
                engine.emitMessage("Backup deleted")
                refreshApps()
            } else {
                engine.emitMessage("Snapshot is locked — unlock it before deleting")
            }
        }
    }

    fun prunePackage(pkg: String, keep: Int) {
        safeLaunch {
            val msg = engine.vault.prunePackage(pkg, keep).getOrDefault("Prune failed")
            engine.emitMessage(msg)
            refreshApps()
        }
    }

    fun applyInstallSource(pkg: String, mode: String) {
        engine.system.applyInstallSourceMode(pkg, mode)
    }

    // ---- System Tools (Special, Paths, /data/adb, SysMount) ----

    fun refreshSystemTools() {
        safeLaunch {
            val categories = engine.vault.loadSpecialCategories().getOrDefault(emptyList())
            val specialBackups = engine.vault.loadSpecialBackups().getOrDefault(emptyList())
            val volumes = engine.vault.loadVolumes().getOrDefault(emptyList())
            val browsePath = _systemState.value.currentBrowsePath.ifBlank {
                volumes.firstOrNull()?.path ?: "/sdcard"
            }
            val (parent, entries) = engine.vault.listDirectory(browsePath, includeHidden = true).getOrDefault(null to emptyList())
            val pathBackups = engine.vault.loadPathBackups().getOrDefault(emptyList())
            val folderItems = engine.vault.listFolderItems().getOrDefault(emptyList())
            val adbNodes = engine.system.listAdbTree(_systemState.value.adbCurrentPath).getOrDefault(emptyList())
            val adbBackups = engine.system.loadAdbBackups().getOrDefault(emptyList())
            val (mountStatus, mounts) = engine.system.loadSysMountInfo().getOrDefault(SysMountStatus() to emptyList())

            _systemState.update {
                it.copy(
                    specialCategories = categories,
                    specialBackups = specialBackups,
                    volumes = volumes,
                    currentBrowsePath = browsePath,
                    parentBrowsePath = parent,
                    directoryEntries = entries,
                    pathBackups = pathBackups,
                    folderItems = folderItems,
                    adbNodes = adbNodes,
                    adbBackups = adbBackups,
                    sysMountStatus = mountStatus,
                    sysMounts = mounts
                )
            }
        }
    }

    fun browseDirectory(path: String) {
        safeLaunch {
            val (parent, entries) = engine.vault.listDirectory(path, includeHidden = true).getOrDefault(null to emptyList())
            _systemState.update {
                it.copy(currentBrowsePath = path, parentBrowsePath = parent, directoryEntries = entries)
            }
        }
    }

    fun createDirectory(name: String) {
        safeLaunch {
            val curr = _systemState.value.currentBrowsePath
            engine.vault.makeDirectory(curr, name).onOk {
                engine.emitMessage("Created folder '$name'")
                browseDirectory(curr)
            }.onErr {
                engine.emitMessage(it.message ?: "Failed to create folder")
            }
        }
    }

    fun startSpecialBackup(
        cats: List<String>,
        compression: String,
        password: String,
        portableJson: Boolean,
        wallpaperPickUri: Uri? = null
    ) {
        safeLaunch { engine.startBackup(EngineBackupRequest.SpecialPhoneData(cats, password, "local", wallpaperPickUri, portableJson)) }
        _showOpProgressOverlay.value = true
    }

    fun startSpecialRestore(ref: String, cats: List<String>, password: String) {
        safeLaunch { engine.startRestore(EngineRestoreRequest.SpecialPhoneData(ref, cats, password)) }
        _showOpProgressOverlay.value = true
    }

    fun deleteSpecialBackup(ref: String) {
        safeLaunch {
            if (engine.vault.deleteBackup(ref).getOrDefault(false)) {
                engine.emitMessage("Removed backup snapshot")
                refreshSystemTools()
            } else {
                engine.emitMessage("Could not remove backup snapshot")
            }
        }
    }

    fun startPathBackup(path: String, compression: String, password: String, mode: String = "full") {
        safeLaunch { engine.startBackup(EngineBackupRequest.LocalPath(path, compression, password, mode = mode)) }
        _showOpProgressOverlay.value = true
    }

    fun startPathRestore(ref: String, password: String, customTargetPath: String = "") {
        startPathRestore(ref, password, customTargetPath, FolderRestoreStrategy.OVERWRITE)
    }

    fun startPathRestore(
        ref: String,
        password: String,
        customTargetPath: String,
        strategy: FolderRestoreStrategy
    ) {
        safeLaunch { engine.startRestore(EngineRestoreRequest.LocalPath(ref, password, customTargetPath, strategy)) }
        _showOpProgressOverlay.value = true
    }

    fun deletePathBackup(ref: String) {
        safeLaunch {
            if (engine.vault.deleteBackup(ref).getOrDefault(false)) {
                engine.emitMessage("Removed folder backup")
                refreshSystemTools()
            } else {
                engine.emitMessage("Could not remove folder backup")
            }
        }
    }

    fun startSafPathBackup(treeUri: Uri, password: String) {
        runCatching {
            getApplication<Application>().contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        safeLaunch { engine.startBackup(EngineBackupRequest.SafTree(treeUri, password)) }
        _showOpProgressOverlay.value = true
    }

    fun startSafPathRestore(ref: String, targetTreeUri: Uri?, password: String) {
        if (targetTreeUri != null) {
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    targetTreeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        safeLaunch { engine.startRestore(EngineRestoreRequest.SafTree(ref, targetTreeUri, password)) }
        _showOpProgressOverlay.value = true
    }

    fun addFolderBookmark(treeUri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        runCatching {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrDefault("")
        val displayName = docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Selected Folder" }
        val entry = FolderBookmark(
            id = "bm_${System.currentTimeMillis()}",
            name = displayName,
            uriOrPath = treeUri.toString(),
            isSafUri = true,
            addedAt = RevFormatters.nowIso()
        )
        safeLaunch {
            val current = uiPreferences.value.folderBookmarks
            if (current.none { it.uriOrPath == entry.uriOrPath }) {
                prefsRepo.saveFolderBookmarks(current + entry)
                engine.emitMessage("Added folder '$displayName'")
            } else {
                engine.emitMessage("Folder '$displayName' is already bookmarked")
            }
        }
    }

    fun removeFolderBookmark(id: String) {
        safeLaunch {
            val updated = uiPreferences.value.folderBookmarks.filterNot { it.id == id }
            prefsRepo.saveFolderBookmarks(updated)
            engine.emitMessage("Removed bookmarked folder")
        }
    }

    fun addLocalFolderBookmark(path: String) {
        val clean = path.trim().trimEnd('/').ifBlank { return }
        val displayName = clean.substringAfterLast('/').ifBlank { "Storage" }
        val entry = FolderBookmark(
            id = "bm_${System.currentTimeMillis()}",
            name = displayName,
            uriOrPath = clean,
            isSafUri = false,
            addedAt = RevFormatters.nowIso()
        )
        safeLaunch {
            val current = uiPreferences.value.folderBookmarks
            if (current.none { it.uriOrPath.trimEnd('/') == clean }) {
                prefsRepo.saveFolderBookmarks(current + entry)
                engine.emitMessage("Added folder '$displayName'")
            } else {
                engine.emitMessage("Folder '$displayName' is already added")
            }
        }
    }

    fun backupBookmarkedFolder(bookmark: FolderBookmark, password: String, mode: String = "incremental") {
        if (bookmark.isSafUri) {
            safeLaunch { engine.startBackup(EngineBackupRequest.SafTree(Uri.parse(bookmark.uriOrPath), password)) }
            _showOpProgressOverlay.value = true
        } else {
            startPathBackup(bookmark.uriOrPath, _automateState.value.config.folderCompression, password, mode)
        }
    }

    fun isDefaultSmsApp(): Boolean = engine.vault.isDefaultSmsApp()

    fun loadMessagePreviews() {
        safeLaunch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val items = engine.vault.loadMessagePreviews(5000).getOrDefault(emptyList())
            _systemState.update { it.copy(messagePreviews = items, isLoadingPreviews = false) }
        }
    }

    fun loadCallLogPreviews() {
        safeLaunch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val items = engine.vault.loadCallLogPreviews(60).getOrDefault(emptyList())
            _systemState.update { it.copy(callLogPreviews = items, isLoadingPreviews = false) }
        }
    }

    fun loadRootWifiNetworks() {
        safeLaunch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val nets = engine.vault.loadRootWifiNetworks().getOrDefault(emptyList())
            _systemState.update { it.copy(wifiNetworks = nets, isLoadingPreviews = false) }
        }
    }

    fun browseAdbPath(path: String) {
        safeLaunch {
            val nodes = engine.system.listAdbTree(path).getOrDefault(emptyList())
            _systemState.update { it.copy(adbCurrentPath = path, adbNodes = nodes) }
        }
    }

    fun toggleAdbSelection(relPath: String) {
        _systemState.update { st ->
            val next = if (st.adbSelectedPaths.contains(relPath)) st.adbSelectedPaths - relPath else st.adbSelectedPaths + relPath
            st.copy(adbSelectedPaths = next)
        }
    }

    fun measureAdbPath(relPath: String) {
        safeLaunch {
            val full = if (relPath.startsWith("/")) relPath else "/data/adb/$relPath"
            val sz = engine.system.measureAdbSubtree(full).getOrDefault(0L)
            _systemState.update { it.copy(adbSizeCache = it.adbSizeCache + (relPath to sz)) }
        }
    }

    fun loadAdbIndex(ref: String) {
        safeLaunch {
            val lines = engine.system.loadAdbBackupIndex(ref).getOrDefault(emptyList())
            _systemState.update { it.copy(adbRestoreIndex = lines) }
        }
    }

    fun startAdbBackup(compression: String, encrypt: Boolean, password: String) {
        safeLaunch { engine.startBackup(EngineBackupRequest.AdbTree(_systemState.value.adbSelectedPaths.toList(), compression, encrypt, password)) }
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String) {
        safeLaunch { engine.startRestore(EngineRestoreRequest.AdbTree(ref, paths, password)) }
    }

    fun mountInstalledApp(pkg: String, priv: Boolean) {
        safeLaunch {
            engine.system.mountInstalledApp(pkg, priv).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshSystemTools()
        }
    }

    fun mountSideloadedApk(apkPath: String, splitsRaw: String, priv: Boolean, pkgName: String) {
        safeLaunch {
            val splits = splitsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }
            engine.system.mountSideloadedApk(apkPath, splits, priv, pkgName).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshSystemTools()
        }
    }

    fun unmountApp(pkg: String) {
        safeLaunch {
            engine.system.unmountSystemApp(pkg).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshSystemTools()
        }
    }

    fun runSysMountMaintenance(verb: String) {
        safeLaunch {
            engine.system.runSysMountMaintenance(verb).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshSystemTools()
        }
    }

    // ---- Cloud, Rclone, Telegram, Migration ----

    fun refreshCloud() {
        if (!RevFeatureFlags.isCloudEnabled) {
            _cloudState.value = CloudUiState()
            return
        }
        safeLaunch {
            val dests = engine.cloud.loadDestinations().getOrDefault(emptyList())
            val remotes = engine.cloud.loadRcloneRemotes().getOrDefault(emptyList())
            val tg = engine.cloud.checkTelegramSession().getOrDefault(TelegramSessionState())
            val tgBackups = if (tg.loggedIn) engine.cloud.listTelegramBackups().getOrDefault(emptyList()) else emptyList()
            val binStatus = engine.cloud.loadCloudBinaryStatus().getOrDefault(CloudBinaryStatus())
            _cloudState.update {
                it.copy(
                    destinations = dests,
                    rcloneRemotes = remotes,
                    binaryStatus = binStatus,
                    telegram = tg,
                    telegramBackups = tgBackups
                )
            }
        }
    }

    fun addDestination(dest: DestinationConfig, password: String) {
        safeLaunch {
            _cloudState.update {
                it.copy(
                    cloudBusy = true,
                    cloudStatusMessage = "Connecting ${dest.name}…",
                    cloudStatusIsError = false
                )
            }
            engine.cloud.addDestination(dest, password)
                .onOk { msg ->
                    engine.emitMessage(msg)
                    _cloudState.update {
                        it.copy(
                            cloudBusy = false,
                            cloudStatusMessage = "Connected ${dest.name} — ready to sync",
                            cloudStatusIsError = false
                        )
                    }
                }
                .onErr { err ->
                    engine.emitMessage(err.message)
                    _cloudState.update {
                        it.copy(
                            cloudBusy = false,
                            cloudStatusMessage = err.message,
                            cloudStatusIsError = true
                        )
                    }
                }
            refreshCloud()
        }
    }

    fun clearCloudStatus() {
        _cloudState.update { it.copy(cloudStatusMessage = null, cloudStatusIsError = false) }
    }

    fun addSafCloudDestination(customName: String, treeUri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        runCatching {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrDefault("")
        val inferredName = customName.ifBlank {
            docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Synced Folder" }
        }
        val destId = "saf_" + inferredName.lowercase().replace(Regex("[^a-z0-9]"), "").take(12).ifBlank { "cloud" }
        addDestination(
            DestinationConfig(
                id = destId,
                name = inferredName,
                type = "saf",
                pathOrRemote = treeUri.toString(),
                lastTestStatus = "Connected"
            ),
            ""
        )
    }

    fun testDestination(id: String) {
        safeLaunch {
            val destName = _cloudState.value.destinations.firstOrNull { it.id == id }?.name ?: "cloud storage"
            _cloudState.update {
                it.copy(
                    cloudBusy = true,
                    cloudStatusMessage = "Testing connection to $destName…",
                    cloudStatusIsError = false
                )
            }
            val res = engine.cloud.testDestination(id)
            val ok = res is RevResult.Ok && !res.value.contains("fail", ignoreCase = true) && !res.value.contains("error", ignoreCase = true)
            val msg = when (res) {
                is RevResult.Ok -> res.value
                is RevResult.Err -> res.error.message
            }
            engine.emitMessage(msg)
            _cloudState.update { st ->
                st.copy(
                    cloudBusy = false,
                    cloudStatusMessage = if (ok) "$destName is connected and ready" else msg,
                    cloudStatusIsError = !ok,
                    destinations = st.destinations.map { if (it.id == id) it.copy(lastTestStatus = msg) else it },
                    destinationTestStatus = st.destinationTestStatus + (id to (ok to msg))
                )
            }
        }
    }

    fun runCloudDiagnostics(destId: String) {
        safeLaunch {
            _cloudState.update { it.copy(isRunningCloudMaintenance = true) }
            when (val res = engine.cloud.runCloudDiagnostics(destId)) {
                is RevResult.Ok -> {
                    _cloudState.update { it.copy(diagnosticReport = res.value, isRunningCloudMaintenance = false) }
                    engine.emitMessage(res.value.detail.ifBlank { if (res.value.reachable && res.value.authenticated) "Cloud destination healthy (${res.value.latencyMs} ms)" else "Cloud diagnostics detected issues" })
                }
                is RevResult.Err -> {
                    _cloudState.update { it.copy(isRunningCloudMaintenance = false) }
                    engine.emitMessage(res.error.message)
                }
            }
        }
    }

    fun clearCloudDiagnostics() {
        _cloudState.update { it.copy(diagnosticReport = null) }
    }

    fun scanCloudOrphans(destId: String) {
        safeLaunch {
            _cloudState.update { it.copy(isRunningCloudMaintenance = true, orphanScanDestId = destId) }
            when (val res = engine.cloud.scanCloudOrphans(destId)) {
                is RevResult.Ok -> {
                    _cloudState.update {
                        it.copy(
                            cloudOrphans = res.value,
                            orphanScanDestId = destId,
                            isRunningCloudMaintenance = false
                        )
                    }
                    engine.emitMessage(
                        if (res.value.isEmpty()) "Cloud vault is clean — no stale or orphaned entries found"
                        else "Found ${res.value.size} cloud orphan/stale entry(s)"
                    )
                }
                is RevResult.Err -> {
                    _cloudState.update { it.copy(isRunningCloudMaintenance = false) }
                    engine.emitMessage(res.error.message)
                }
            }
        }
    }

    fun deleteCloudOrphans(destId: String, orphans: List<CloudOrphanEntry>) {
        if (orphans.isEmpty()) return
        safeLaunch {
            _cloudState.update { it.copy(isRunningCloudMaintenance = true) }
            when (val res = engine.cloud.deleteCloudOrphans(destId, orphans)) {
                is RevResult.Ok -> {
                    val deletedRefs = orphans.map { it.remoteRef }.toSet()
                    _cloudState.update { st ->
                        st.copy(
                            cloudOrphans = st.cloudOrphans.filterNot { it.remoteRef in deletedRefs },
                            isRunningCloudMaintenance = false
                        )
                    }
                    engine.emitMessage("Cleaned ${res.value}/${orphans.size} cloud orphan(s)")
                }
                is RevResult.Err -> {
                    _cloudState.update { it.copy(isRunningCloudMaintenance = false) }
                    engine.emitMessage(res.error.message)
                }
            }
        }
    }

    fun clearCloudOrphans() {
        _cloudState.update { it.copy(cloudOrphans = emptyList(), orphanScanDestId = "") }
    }

    fun deleteDestination(id: String) {
        safeLaunch {
            if (engine.cloud.deleteDestination(id).getOrDefault(false)) {
                engine.emitMessage("Deleted destination '$id'")
                refreshCloud()
            }
        }
    }

    fun addRcloneRemote(
        name: String,
        backend: String,
        params: Map<String, String>,
        folderPath: String = "RevBackup"
    ) {
        safeLaunch {
            engine.cloud.addRcloneRemote(
                name = name,
                backend = backend,
                params = params,
                autoCreateDestination = true,
                folderPath = folderPath
            ).onOk { msg ->
                engine.emitMessage(msg)
                _cloudState.update {
                    it.copy(
                        oauthTokenResult = "",
                        oauthPendingUrl = "",
                        cloudStatusMessage = msg,
                        cloudStatusIsError = false
                    )
                }
            }.onErr { err ->
                engine.emitMessage(err.message)
                _cloudState.update {
                    it.copy(
                        oauthTokenResult = "",
                        oauthPendingUrl = "",
                        cloudStatusMessage = err.message,
                        cloudStatusIsError = true
                    )
                }
            }
            refreshCloud()
        }
    }

    fun fetchCloudBinaries() {
        if (_cloudState.value.isInstallingRclone) return
        safeLaunch {
            _cloudState.update {
                it.copy(
                    isInstallingRclone = true,
                    cloudBusy = true,
                    cloudStatusMessage = "Downloading official rclone engine…",
                    cloudStatusIsError = false
                )
            }
            engine.cloud.installRcloneBinary()
                .onOk { summary ->
                    _cloudState.update {
                        it.copy(
                            isInstallingRclone = false,
                            cloudBusy = false,
                            cloudStatusMessage = summary,
                            cloudStatusIsError = false
                        )
                    }
                }
                .onErr { err ->
                    _cloudState.update {
                        it.copy(
                            isInstallingRclone = false,
                            cloudBusy = false,
                            cloudStatusMessage = err.message,
                            cloudStatusIsError = true
                        )
                    }
                }
            refreshCloud()
        }
    }

    fun installGdriveCompanion() {
        safeLaunch {
            engine.cloud.installGdriveCompanion().onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshCloud()
        }
    }

    fun deleteRcloneRemote(name: String) {
        safeLaunch {
            if (engine.cloud.deleteRcloneRemote(name).getOrDefault(false)) {
                engine.emitMessage("Removed remote '$name'")
                refreshCloud()
            }
        }
    }

    fun startRcloneOAuth(backend: String) {
        oauthPollJob?.cancel()
        safeLaunch {
            _cloudState.update {
                it.copy(
                    cloudBusy = true,
                    cloudStatusMessage = "Starting $backend browser sign-in…",
                    cloudStatusIsError = false
                )
            }
            engine.cloud.startRcloneOAuth(backend).onOk { url ->
                _cloudState.update {
                    it.copy(
                        oauthPendingUrl = url,
                        cloudBusy = false,
                        cloudStatusMessage = "Complete sign-in in browser, then return to RevBackup",
                        cloudStatusIsError = false
                    )
                }
                engine.emitMessage("Browser opened for $backend sign-in")
                oauthPollJob = safeLaunch {
                    repeat(120) {
                        if (!isActive || _cloudState.value.oauthPendingUrl.isBlank()) return@safeLaunch
                        delay(1000L)
                        val poll = engine.cloud.pollRcloneOAuth()
                        poll.onOk { (done, token) ->
                            if (done && token.isNotBlank()) {
                                _cloudState.update {
                                    it.copy(
                                        oauthTokenResult = token,
                                        oauthPendingUrl = "",
                                        cloudStatusMessage = "Signed in! Tap Connect to save.",
                                        cloudStatusIsError = false
                                    )
                                }
                                engine.emitMessage("Account signed in — tap Connect to finish!")
                                return@safeLaunch
                            }
                        }.onErr { err ->
                            _cloudState.update {
                                it.copy(
                                    oauthPendingUrl = "",
                                    cloudStatusMessage = err.message,
                                    cloudStatusIsError = true
                                )
                            }
                            engine.emitMessage(err.message)
                            return@safeLaunch
                        }
                    }
                }
            }.onErr { err ->
                _cloudState.update {
                    it.copy(
                        cloudBusy = false,
                        cloudStatusMessage = err.message,
                        cloudStatusIsError = true
                    )
                }
                engine.emitMessage(err.message ?: "Sign-in failed")
            }
        }
    }

    fun pollRcloneOAuth() {
        safeLaunch {
            engine.cloud.pollRcloneOAuth().onOk { (done, token) ->
                if (done && token.isNotBlank()) {
                    oauthPollJob?.cancel()
                    _cloudState.update {
                        it.copy(
                            oauthTokenResult = token,
                            oauthPendingUrl = "",
                            cloudStatusMessage = "Account signed in — tap Connect to finish!",
                            cloudStatusIsError = false
                        )
                    }
                    engine.emitMessage("Account signed in — tap Connect to finish!")
                } else {
                    engine.emitMessage("Waiting for browser sign-in…")
                }
            }.onErr { err ->
                oauthPollJob?.cancel()
                _cloudState.update { it.copy(oauthPendingUrl = "") }
                engine.emitMessage(err.message)
            }
        }
    }

    fun cancelRcloneOAuth() {
        oauthPollJob?.cancel()
        safeLaunch {
            engine.cloud.cancelRcloneOAuth()
            _cloudState.update { it.copy(oauthPendingUrl = "", cloudBusy = false) }
            engine.emitMessage("Cancelled browser sign-in")
        }
    }

    fun loadRcloneBackups(destId: String) {
        safeLaunch {
            _cloudState.update { it.copy(cloudBusy = true, cloudStatusMessage = "Loading backups from cloud…", cloudStatusIsError = false) }
            val list = engine.cloud.listRcloneBackups(destId).getOrDefault(emptyList())
            _cloudState.update {
                it.copy(
                    activeRcloneDestId = destId,
                    rcloneBackups = list,
                    cloudBusy = false,
                    cloudStatusMessage = if (list.isEmpty()) "No backups found in this cloud folder yet." else "Loaded ${list.size} cloud backup(s)",
                    cloudStatusIsError = false
                )
            }
        }
    }

    fun pullRcloneBackup(destId: String, rref: String) {
        _cloudState.update {
            it.copy(
                downloadingCloudRrefs = it.downloadingCloudRrefs + rref,
                cloudBusy = true,
                cloudStatusMessage = "Downloading backup from cloud…",
                cloudStatusIsError = false
            )
        }
        _showOpProgressOverlay.value = true
        engine.cloud.pullRcloneBackup(destId, rref)
        safeLaunch {
            engine.awaitRunningOperations(timeoutMs = 180_000L)
            refreshApps()
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs - rref,
                    downloadedCloudRrefs = it.downloadedCloudRrefs + rref,
                    cloudBusy = false,
                    cloudStatusMessage = "Downloaded to your phone — ready to restore",
                    cloudStatusIsError = false
                )
            }
        }
    }

    /**
     * 1-tap Swift-style Cloud Restore: downloads the backup from cloud, waits for the download
     * to finish, refreshes local backups, and immediately starts restoring that app automatically.
     */
    fun downloadAndRestoreCloudBackup(destId: String, rref: String, packageName: String) {
        safeLaunch {
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs + rref,
                    restoringCloudRrefs = it.restoringCloudRrefs + rref,
                    cloudBusy = true,
                    cloudStatusMessage = "Downloading ${packageName.ifBlank { rref }} from cloud…",
                    cloudStatusIsError = false
                )
            }
            _showOpProgressOverlay.value = true
            engine.cloud.pullRcloneBackup(destId, rref)
            engine.awaitRunningOperations(timeoutMs = 180_000L)
            val (apps, backups) = engine.listApps(_appsState.value.selectedUserId).getOrDefault(emptyList<AppEntry>() to emptyList())
            _appsState.update { it.copy(apps = apps, backups = backups) }
            val matched = backups
                .filter { rec ->
                    (packageName.isNotBlank() && rec.packageName.equals(packageName, ignoreCase = true)) ||
                        rec.ref.contains(rref, ignoreCase = true)
                }
                .maxByOrNull { it.createdAt }
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs - rref,
                    downloadedCloudRrefs = it.downloadedCloudRrefs + rref
                )
            }
            if (matched != null) {
                _cloudState.update {
                    it.copy(
                        cloudStatusMessage = "Download complete — restoring ${matched.label.ifBlank { matched.packageName }}…",
                        cloudStatusIsError = false
                    )
                }
                engine.startRestore(
                    EngineRestoreRequest.SingleApp(
                        RestoreRequest(
                            ref = matched.ref,
                            packageName = matched.packageName
                        )
                    )
                )
                engine.awaitRunningOperations(timeoutMs = 180_000L)
                refreshApps()
                _cloudState.update {
                    it.copy(
                        restoringCloudRrefs = it.restoringCloudRrefs - rref,
                        cloudBusy = false,
                        cloudStatusMessage = "Restored ${matched.label.ifBlank { matched.packageName }} from cloud",
                        cloudStatusIsError = false
                    )
                }
            } else {
                _cloudState.update {
                    it.copy(
                        restoringCloudRrefs = it.restoringCloudRrefs - rref,
                        cloudBusy = false,
                        cloudStatusMessage = "Downloaded to local vault. Open Apps or Folders to finish restoring.",
                        cloudStatusIsError = false
                    )
                }
            }
        }
    }

    fun downloadAndRestoreTelegramBackup(entry: TelegramBackupEntry) {
        safeLaunch {
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs + entry.messageId,
                    restoringCloudRrefs = it.restoringCloudRrefs + entry.messageId,
                    cloudBusy = true,
                    cloudStatusMessage = "Downloading ${entry.name} from Telegram…",
                    cloudStatusIsError = false
                )
            }
            _showOpProgressOverlay.value = true
            engine.cloud.pullTelegramBackup(entry)
            engine.awaitRunningOperations(timeoutMs = 180_000L)
            val (apps, backups) = engine.listApps(_appsState.value.selectedUserId).getOrDefault(emptyList<AppEntry>() to emptyList())
            _appsState.update { it.copy(apps = apps, backups = backups) }
            val guessedPkg = entry.name.substringBefore('/').substringBefore(' ')
            val matched = backups
                .filter { rec ->
                    (guessedPkg.isNotBlank() && rec.packageName.equals(guessedPkg, ignoreCase = true)) ||
                        entry.name.contains(rec.packageName, ignoreCase = true)
                }
                .maxByOrNull { it.createdAt }
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs - entry.messageId,
                    downloadedCloudRrefs = it.downloadedCloudRrefs + entry.messageId
                )
            }
            if (matched != null) {
                _cloudState.update {
                    it.copy(cloudStatusMessage = "Restoring ${matched.label.ifBlank { matched.packageName }}…")
                }
                engine.startRestore(
                    EngineRestoreRequest.SingleApp(
                        RestoreRequest(ref = matched.ref, packageName = matched.packageName)
                    )
                )
                engine.awaitRunningOperations(timeoutMs = 180_000L)
                refreshApps()
                _cloudState.update {
                    it.copy(
                        restoringCloudRrefs = it.restoringCloudRrefs - entry.messageId,
                        cloudBusy = false,
                        cloudStatusMessage = "Restored ${matched.label.ifBlank { matched.packageName }} from Telegram"
                    )
                }
            } else {
                _cloudState.update {
                    it.copy(
                        restoringCloudRrefs = it.restoringCloudRrefs - entry.messageId,
                        cloudBusy = false,
                        cloudStatusMessage = "Downloaded ${entry.name} to your local vault."
                    )
                }
            }
        }
    }

    fun deleteRcloneBackup(destId: String, rref: String) {
        safeLaunch {
            if (engine.cloud.deleteRcloneBackup(destId, rref).getOrDefault(false)) {
                engine.emitMessage("Deleted remote backup $rref")
                loadRcloneBackups(destId)
            }
        }
    }

    fun loadGdriveBackups(destId: String) {
        safeLaunch {
            val list = engine.cloud.listGdriveBackups(destId).getOrDefault(emptyList())
            _cloudState.update { it.copy(activeGdriveDestId = destId, gdriveBackups = list) }
        }
    }

    fun pullGdriveBackup(entry: GdriveBackupEntry) {
        _cloudState.update { it.copy(downloadingCloudRrefs = it.downloadingCloudRrefs + entry.rref) }
        _showOpProgressOverlay.value = true
        engine.cloud.pullGdriveBackup(entry)
        safeLaunch {
            kotlinx.coroutines.delay(900L)
            _cloudState.update {
                it.copy(
                    downloadingCloudRrefs = it.downloadingCloudRrefs - entry.rref,
                    downloadedCloudRrefs = it.downloadedCloudRrefs + entry.rref
                )
            }
        }
    }

    fun deleteGdriveBackup(entry: GdriveBackupEntry) {
        safeLaunch {
            if (engine.cloud.deleteGdriveBackup(entry).getOrDefault(false)) {
                engine.emitMessage("Deleted Drive backup ${entry.rref}")
                loadGdriveBackups(entry.destId)
            }
        }
    }

    fun detectTelegramChat(botToken: String) {
        safeLaunch {
            engine.cloud.detectTelegramChat(botToken).onOk { (chatId, title) ->
                _cloudState.update {
                    it.copy(
                        telegram = it.telegram.copy(
                            detectedChatId = chatId,
                            detectedChatTitle = title
                        )
                    )
                }
                engine.emitMessage("Detected chat: $title ($chatId)")
            }.onErr { err ->
                engine.emitMessage(err.message ?: "Could not detect Telegram chat")
            }
        }
    }

    fun connectTelegramBot(botToken: String, chatId: String) {
        safeLaunch {
            engine.cloud.connectTelegramBot(botToken, chatId).onOk { session ->
                _cloudState.update { it.copy(telegram = session) }
                engine.emitMessage("Connected Telegram Cloud (${session.channelDisplay})")
                refreshCloud()
            }.onErr { err ->
                engine.emitMessage(err.message ?: "Telegram connection failed")
            }
        }
    }

    fun logoutTelegram() {
        safeLaunch {
            engine.cloud.telegramLogout()
            engine.emitMessage("Logged out of Telegram")
            refreshCloud()
        }
    }

    fun pullTelegramBackup(entry: TelegramBackupEntry) {
        _showOpProgressOverlay.value = true
        engine.cloud.pullTelegramBackup(entry)
    }

    fun deleteTelegramBackup(messageId: String) {
        safeLaunch {
            if (engine.cloud.deleteTelegramBackup(messageId).getOrDefault(false)) {
                engine.emitMessage("Deleted Telegram backup")
                refreshCloud()
            }
        }
    }

    fun updateImportConfig(source: ImportSourceType, path: String) {
        _cloudState.update { it.copy(importSource = source, importScanPath = path) }
    }

    fun scanImports() {
        safeLaunch {
            val st = _cloudState.value
            _cloudState.update { it.copy(isScanningImport = true) }
            val candidates = engine.cloud.scanImportBackups(st.importSource, st.importScanPath).getOrDefault(emptyList())
            _cloudState.update { it.copy(isScanningImport = false, importCandidates = candidates) }
            engine.emitMessage("Found ${candidates.size} ${st.importSource.label} backup(s)")
        }
    }

    fun scanSwiftSafTree(treeUri: Uri) {
        val resolver = getApplication<Application>().contentResolver
        runCatching {
            resolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        safeLaunch {
            _cloudState.update { it.copy(isScanningImport = true, importSource = ImportSourceType.SWIFT_BACKUP) }
            val candidates = engine.cloud.scanSwiftSafTree(treeUri).getOrDefault(emptyList())
            _cloudState.update { it.copy(isScanningImport = false, importCandidates = candidates) }
            engine.emitMessage("Found ${candidates.size} Swift Backup item(s)")
        }
    }

    fun startImport(candidate: ImportCandidate, password: String, includeSsaid: Boolean) {
        safeLaunch { engine.startRestore(EngineRestoreRequest.ExternalImport(candidate, password, includeSsaid, _appsState.value.selectedUserId)) }
        _showOpProgressOverlay.value = true
    }

    // ---- Automate, Audit Log, Settings ----

    fun refreshAutomate() {
        safeLaunch {
            val schedules = engine.schedules.loadSchedules().getOrDefault(emptyList())
            val logs = engine.system.loadAuditLog().getOrDefault(emptyList())
            val cfg = engine.system.loadConfig().getOrDefault(AppEngineConfig())
            val exports = engine.system.listConfigExports().getOrDefault(emptyList())
            val prov = engine.system.readProvenanceJson().getOrDefault("")
            val passStatus = engine.vault.getPassphraseStatus().getOrDefault(PassphraseStatus())
            val oldPwds = engine.vault.readOldPasswords().getOrDefault(emptyList())
            val fgsQuota = engine.system.getFgsQuotaStatus().getOrDefault(FgsQuotaStatus(usedMsInLast24h = 0L))
            val savedApks = engine.vault.listSavedApks().getOrDefault(emptyList())
            val verifier = engine.system.checkVerifierHealth().getOrNull()
            val appCtx = getApplication<Application>().applicationContext
            ExactScheduleAlarmScheduler.syncAll(appCtx, schedules)
            BootReceiverController.syncWithSchedules(appCtx, schedules)
            _automateState.update {
                it.copy(
                    schedules = schedules,
                    auditLogs = logs,
                    config = cfg,
                    globalPassSet = passStatus.globalSet,
                    oldPasswords = oldPwds,
                    fgsQuota = fgsQuota,
                    savedApks = savedApks,
                    verifierHealth = verifier,
                    configExports = exports,
                    provenanceJson = prov
                )
            }
        }
    }

    fun saveSchedule(job: ScheduleJob) {
        safeLaunch {
            engine.schedules.saveSchedule(job).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
        }
    }

    fun deleteSchedule(id: String) {
        safeLaunch {
            if (engine.schedules.deleteSchedule(id).getOrDefault(false)) {
                engine.emitMessage("Deleted schedule")
                refreshAutomate()
            }
        }
    }

    fun reorderSchedules(orderedIds: List<String>) {
        safeLaunch {
            engine.schedules.reorderSchedules(orderedIds)
                .onOk { refreshAutomate() }
                .onErr { engine.emitMessage(it.message) }
        }
    }

    fun runScheduleNow(job: ScheduleJob) {
        safeLaunch {
            val msg = engine.schedules.runScheduleNow(job, uiPreferences.value.appTags).let { when (it) { is RevResult.Ok -> it.value; is RevResult.Err -> it.error.message } }
            engine.emitMessage(msg)
            if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
            refreshAutomate()
        }
    }

    fun triggerSchedulerTick() {
        safeLaunch {
            val msg = engine.schedules.runScheduledTick(trigger = "manual").let { when (it) { is RevResult.Ok -> it.value.message; is RevResult.Err -> it.error.message } }
            engine.emitMessage(msg)
            if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
            refreshAutomate()
        }
    }

    fun exportAuditReport() {
        safeLaunch {
            engine.system.exportAuditLogFile().onOk { file ->
                _automateState.update { it.copy(exportedReportFile = file) }
                engine.emitMessage("Exported audit log to ${file.name}")
            }.onErr {
                engine.emitMessage(it.message ?: "Log export failed")
            }
        }
    }

    fun clearAuditLogs() {
        safeLaunch {
            if (engine.system.clearAuditLog().getOrDefault(false)) {
                engine.emitMessage("Activity log cleared")
                refreshAutomate()
            } else {
                engine.emitMessage("Failed to clear log")
            }
        }
    }

    fun consumeExportedReportFile() {
        _automateState.update { it.copy(exportedReportFile = null) }
    }

    fun updateEngineConfig(transform: (AppEngineConfig) -> AppEngineConfig) {
        safeLaunch {
            val previous = _automateState.value.config
            val updated = transform(previous)
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
            if (updated.backupsDir != previous.backupsDir) {
                refreshAll()
            }
            engine.emitMessage("Configuration saved")
        }
    }

    fun setGlobalPassphrase(passphrase: String) {
        safeLaunch {
            val setNow = engine.vault.setGlobalPassphrase(passphrase).getOrDefault(false)
            val passStatus = engine.vault.getPassphraseStatus().getOrDefault(PassphraseStatus())
            val oldPwds = engine.vault.readOldPasswords().getOrDefault(emptyList())
            _automateState.update { it.copy(globalPassSet = passStatus.globalSet, oldPasswords = oldPwds) }
            engine.emitMessage(
                if (passphrase.isBlank()) "Removed active user password"
                else if (setNow) "Saved user password"
                else "Could not save user password"
            )
        }
    }

    fun cleanVerifierHealth() {
        safeLaunch {
            engine.system.cleanVerifierHealth().onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
        }
    }

    fun checkModuleUpdate() {
        safeLaunch {
            engine.system.checkModuleUpdate().onOk { info ->
                _automateState.update { it.copy(moduleUpdateInfo = info) }
                engine.emitMessage(
                    if (info.updateAvailable) "Update available: ${info.latestVersion}"
                    else "Engine is up to date (${info.currentVersion})"
                )
            }.onErr {
                engine.emitMessage(it.message ?: "Update check failed")
            }
        }
    }

    fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean) {
        safeLaunch {
            engine.system.resetEngineData(resetConfig, resetBackups).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAll()
        }
    }

    fun generateKeypair() {
        safeLaunch {
            engine.system.generateAgeKeypair().onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
        }
    }

    fun exportConfig(passphrase: String) {
        safeLaunch {
            engine.system.exportEncryptedConfig(passphrase).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
        }
    }

    fun importConfig(ref: String, passphrase: String) {
        safeLaunch {
            engine.system.importEncryptedConfig(ref, passphrase).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
            refreshCloud()
        }
    }

    fun runMaintenance(verb: String) {
        safeLaunch {
            engine.system.runMaintenanceVerb(verb).onOk { engine.emitMessage(it) }.onErr { engine.emitMessage(it.message) }
            refreshAutomate()
        }
    }

    fun setThemePreference(theme: ThemePreference) {
        safeLaunch { prefsRepo.setTheme(theme) }
    }

    fun setThemeStyle(style: AppThemeStyle) {
        safeLaunch { prefsRepo.setThemeStyle(style) }
    }

    fun setDynamicColor(enabled: Boolean) {
        safeLaunch { prefsRepo.setDynamicColor(enabled) }
    }

    fun setAmoledBlack(enabled: Boolean) {
        safeLaunch { prefsRepo.setAmoledBlack(enabled) }
    }

    fun setNotificationSounds(enabled: Boolean) {
        engine.setNotificationSoundsCached(enabled)
        safeLaunch { prefsRepo.setNotificationSounds(enabled) }
    }

    fun setReduceMotion(enabled: Boolean) {
        safeLaunch { prefsRepo.setReduceMotion(enabled) }
    }

    fun previewAccessMode(accessMode: String) {
        PrivilegeManager.setPreferredMode(accessMode)
        safeLaunch {
            engine.probeEnvironment()
            refreshShizukuStatus()
        }
    }

    fun completeOnboarding(accessMode: String) {
        PrivilegeManager.setPreferredMode(accessMode)
        safeLaunch {
            prefsRepo.completeOnboarding(accessMode)
            refreshAll()
        }
    }

    fun setPreferredAccessMode(accessMode: String) {
        PrivilegeManager.setPreferredMode(accessMode)
        safeLaunch {
            prefsRepo.completeOnboarding(accessMode)
            refreshAll()
        }
    }

    fun dismissSusfsHint() {
        safeLaunch { prefsRepo.setSusfsHintDismissed(true) }
    }

    fun setAutoCloudUpload(enabled: Boolean) {
        safeLaunch {
            val effective = RevFeatureFlags.isCloudEnabled && enabled
            prefsRepo.setAutoCloudUpload(effective)
            val updated = _automateState.value.config.copy(autoCloudUpload = effective)
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
            if (RevFeatureFlags.isCloudEnabled) {
                engine.emitMessage(if (effective) "New backups will auto-upload to cloud" else "Auto-upload paused")
            }
        }
    }

    fun setAutoCloudWifiOnly(enabled: Boolean) {
        safeLaunch {
            prefsRepo.setAutoCloudWifiOnly(enabled)
            val updated = _automateState.value.config.copy(autoCloudWifiOnly = enabled)
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
        }
    }

    fun saveBackupPreset(name: String, items: List<String>) {
        val cleanName = name.trim()
        if (cleanName.isBlank() || items.isEmpty()) return
        safeLaunch {
            val curr = uiPreferences.value.backupPresets
            val next = curr + BackupPreset(
                id = "preset_${System.currentTimeMillis()}",
                name = cleanName,
                items = items.distinct()
            )
            prefsRepo.saveBackupPresets(next)
            engine.emitMessage("Saved backup preset '$cleanName'")
        }
    }

    fun saveBackupConfigProfile(profile: BackupConfigProfile) {
        safeLaunch {
            val saved = engine.system.saveBackupProfile(profile).getOrNull()
            if (saved != null) {
                _automateState.update { it.copy(config = saved) }
                engine.emitMessage("Saved backup profile '${profile.name}'")
            }
        }
    }

    fun deleteBackupConfigProfile(profileId: String) {
        safeLaunch {
            val saved = engine.system.deleteBackupProfile(profileId).getOrNull()
            if (saved != null) {
                _automateState.update { it.copy(config = saved) }
                engine.emitMessage("Deleted backup profile")
            }
        }
    }

    fun deleteBackupPreset(id: String) {
        safeLaunch {
            val next = uiPreferences.value.backupPresets.filterNot { it.id == id }
            prefsRepo.saveBackupPresets(next)
            engine.emitMessage("Removed backup preset")
        }
    }

    fun setAppTags(packageName: String, tagsRaw: String) {
        safeLaunch {
            val parsed = tagsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val curr = uiPreferences.value.appTags.toMutableMap()
            if (parsed.isEmpty()) curr.remove(packageName) else curr[packageName] = parsed
            prefsRepo.saveAppTags(curr)
            engine.emitMessage(if (parsed.isEmpty()) "Cleared app tags" else "Saved tags: ${parsed.joinToString(", ")}")
        }
    }

    fun selectAppsByTag(tag: String) {
        val pkgs = uiPreferences.value.appTags
            .filterValues { list -> list.any { it.equals(tag, ignoreCase = true) } }
            .keys
        if (pkgs.isEmpty()) {
            engine.emitMessage("No apps tagged #$tag")
            return
        }
        _appsState.update { st ->
            st.copy(
                filter = AppFilter.ALL,
                selectedPackages = pkgs.intersect(st.apps.map { it.packageName }.toSet())
            )
        }
        engine.emitMessage("Selected ${pkgs.size} app(s) tagged #$tag")
    }

    fun updateMessagesBackupSettings(
        includeMms: Boolean,
        includeRcs: Boolean,
        portableJson: Boolean,
        maxCount: Int,
        encrypt: Boolean = true
    ) {
        safeLaunch {
            prefsRepo.updateMessagesBackupSettings(includeMms, includeRcs, portableJson, maxCount, true)
            val updated = _automateState.value.config.copy(
                messagesIncludeMms = includeMms,
                messagesIncludeRcs = includeRcs,
                messagesPortableJson = portableJson,
                messagesMaxBackups = maxCount,
                encryptDataDefault = true
            )
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
        }
    }

    fun updateCallLogsBackupSettings(
        maxCount: Int,
        includeBlocked: Boolean,
        encrypt: Boolean = true
    ) {
        safeLaunch {
            prefsRepo.updateCallLogsBackupSettings(maxCount, includeBlocked, true)
            val updated = _automateState.value.config.copy(
                callLogsMaxBackups = maxCount,
                callLogsIncludeBlocked = includeBlocked,
                encryptDataDefault = true
            )
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
        }
    }

    fun updateFolderBackupSettings(
        includeHidden: Boolean,
        skipCache: Boolean,
        preserveTimestamps: Boolean,
        encrypt: Boolean = true
    ) {
        safeLaunch {
            prefsRepo.updateFolderBackupSettings(includeHidden, skipCache, preserveTimestamps, true)
            val updated = _automateState.value.config.copy(
                foldersIncludeHidden = includeHidden,
                foldersSkipCache = skipCache,
                foldersPreserveTimestamps = preserveTimestamps,
                encryptDataDefault = true
            )
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
        }
    }

    // ---- v2.6.0 Parity Features (Keyring, Bulk Delete, AppLabelConfigs, Labs, SLog, UI Prefs) ----

    fun dismissWifiBatchNotice() {
        safeLaunch { prefsRepo.setWifiBatchNoticeDismissed(true) }
    }

    fun setSuppressIncompleteMessagesReminder(suppressed: Boolean) {
        safeLaunch { prefsRepo.setSuppressIncompleteMessagesReminder(suppressed) }
    }

    fun setSwipeActions(left: List<AppSwipeAction>, right: List<AppSwipeAction>) {
        safeLaunch {
            prefsRepo.setSwipeActions(left, right)
            engine.emitMessage("Updated app swipe actions")
        }
    }

    fun addOldPassword(password: String) {
        if (password.isBlank()) return
        safeLaunch {
            engine.vault.addOldPassword(password).onOk { list ->
                _automateState.update { it.copy(oldPasswords = list) }
                engine.emitMessage("Added historical password to keyring")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun removeOldPassword(index: Int) {
        safeLaunch {
            engine.vault.removeOldPassword(index).onOk { list ->
                _automateState.update { it.copy(oldPasswords = list) }
                engine.emitMessage("Removed password from keyring")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun clearOldPasswords() {
        safeLaunch {
            engine.vault.clearOldPasswords().onOk {
                _automateState.update { it.copy(oldPasswords = emptyList()) }
                engine.emitMessage("Cleared old passwords keyring")
            }
        }
    }

    fun bulkDeleteBackups(options: BulkDeleteOptions) {
        safeLaunch {
            engine.vault.bulkDeleteBackups(options).onOk { res ->
                engine.emitMessage(
                    "Deleted ${res.deletedCount} snapshot(s) · Freed ${RevFormatters.formatBytes(res.freedBytes)} " +
                        "(kept ${res.keptLatestCount} latest, ${res.skippedProtectedCount} protected)"
                )
                refreshApps()
                refreshAutomate()
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun saveAppLabelConfig(config: AppLabelConfig) {
        safeLaunch {
            engine.system.saveAppLabelConfig(config).onOk { saved ->
                _automateState.update { it.copy(config = saved) }
                engine.emitMessage("Saved App Config '${config.name}'")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun deleteAppLabelConfig(configId: String) {
        safeLaunch {
            engine.system.deleteAppLabelConfig(configId).onOk { saved ->
                _automateState.update { it.copy(config = saved) }
                engine.emitMessage("Deleted App Config")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun runAppLabelConfig(config: AppLabelConfig) {
        safeLaunch {
            engine.system.runAppLabelConfig(config, uiPreferences.value.appTags).onOk { msg ->
                engine.emitMessage(msg)
                if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun deleteGmsFilesForApps(packages: List<String>) {
        safeLaunch {
            engine.system.deleteGmsFilesForApps(packages, _appsState.value.selectedUserId).onOk { res ->
                engine.emitMessage("Cleaned ${res.filesDeleted} GMS/FCM file(s) across ${res.packagesProcessed} app(s)")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun runRawPackageVisibilityDiagnostic() {
        safeLaunch {
            engine.system.collectRawPackageVisibility().onOk { report ->
                _automateState.update { it.copy(packageVisibilityReport = report) }
                engine.emitMessage("Detected ${report.totalVisible} packages (${report.userAppsCount} user, ${report.systemAppsCount} system)")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun runScanLocalAppBackups() {
        safeLaunch {
            engine.system.scanLocalAppBackupsDiagnostic().onOk { report ->
                _automateState.update { it.copy(localBackupScanReport = report) }
                engine.emitMessage("Completed local app backups scan")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun clearLocalBackupScanReport() {
        _automateState.update { it.copy(localBackupScanReport = null) }
    }

    fun setShowSystemAppsByDefault(enabled: Boolean) {
        safeLaunch {
            prefsRepo.setShowSystemAppsByDefault(enabled)
            val updated = _automateState.value.config.copy(showSystemApps = enabled)
            _automateState.update { it.copy(config = updated) }
            engine.system.saveConfig(updated)
            _appsState.update { st ->
                val nextFilter = when {
                    enabled && st.filter == AppFilter.USER -> AppFilter.ALL
                    !enabled && st.filter == AppFilter.ALL -> AppFilter.USER
                    else -> st.filter
                }
                st.copy(filter = nextFilter)
            }
        }
    }

    fun setShowAlphabetFastScroller(enabled: Boolean) {
        safeLaunch {
            prefsRepo.setShowAlphabetFastScroller(enabled)
        }
    }

    fun saveCustomLabel(label: CustomAppLabel, previousName: String? = null) {
        safeLaunch {
            prefsRepo.upsertCustomLabel(label, previousName)
            engine.emitMessage("Saved label '${label.name}'")
        }
    }

    fun deleteCustomLabel(labelId: String, fallbackName: String? = null) {
        safeLaunch {
            prefsRepo.deleteCustomLabel(labelId, fallbackName)
            engine.emitMessage("Deleted label")
        }
    }

    fun assignAppsToLabel(labelName: String, selectedPackages: Set<String>) {
        safeLaunch {
            prefsRepo.assignAppsToLabel(labelName, selectedPackages)
            engine.emitMessage("Assigned '${labelName}' to ${selectedPackages.size} app(s)")
        }
    }

    fun clearAllCustomLabels() {
        safeLaunch {
            prefsRepo.clearAllCustomLabels()
            engine.emitMessage("Deleted all labels")
        }
    }

    fun toggleAppLabel(packageName: String, labelName: String) {
        safeLaunch {
            val clean = labelName.trim()
            if (clean.isBlank()) return@safeLaunch
            val curr = uiPreferences.value.appTags.toMutableMap()
            val list = curr[packageName].orEmpty().toMutableList()
            val existingIdx = list.indexOfFirst { it.equals(clean, ignoreCase = true) }
            if (existingIdx >= 0) {
                list.removeAt(existingIdx)
            } else {
                list.add(clean)
            }
            if (list.isEmpty()) curr.remove(packageName) else curr[packageName] = list
            prefsRepo.saveAppTags(curr)
        }
    }

    fun shareInstalledApk(packageName: String) {
        safeLaunch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val pm = getApplication<Application>().packageManager
                    val ai = pm.getApplicationInfo(packageName, 0)
                    val src = File(ai.sourceDir)
                    if (!src.exists()) error("APK file not accessible")
                    val safe = packageName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val out = File(getApplication<Application>().cacheDir, "${safe}.apk")
                    src.inputStream().use { inp -> out.outputStream().use { outp -> inp.copyTo(outp, 128 * 1024) } }
                    out
                }
            }
            res.onSuccess { apkFile ->
                _shareableBackupFile.value = apkFile
            }.onFailure { err ->
                engine.emitMessage("Could not share APK: ${err.message ?: "unknown error"}")
            }
        }
    }

    fun saveImportedApkBundle(uri: Uri) {
        safeLaunch {
            engine.vault.saveImportedApkBundle(uri).onOk { entry ->
                engine.emitMessage("Saved ${entry.fileName} to Saved APKs")
                refreshAutomate()
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun deleteSavedApk(absolutePath: String) {
        safeLaunch {
            engine.vault.deleteSavedApk(absolutePath).onOk {
                engine.emitMessage("Removed saved APK")
                refreshAutomate()
            }
        }
    }

    fun exportPortableSettingsJson() {
        safeLaunch {
            val prefs = uiPreferences.value
            val hostJson = org.json.JSONObject().apply {
                put("theme", prefs.theme.name)
                put("theme_style", prefs.themeStyle.name)
                put("amoled_black", prefs.amoledBlack)
                put("app_tags", org.json.JSONObject(prefs.appTags.mapValues { org.json.JSONArray(it.value) }))
            }.toString()
            engine.system.exportPortableSettingsJson(hostJson).onOk { file ->
                _shareableBackupFile.value = file
                engine.emitMessage("Exported settings JSON: ${file.name}")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun importPortableSettingsJson(rawJsonText: String) {
        safeLaunch {
            engine.system.importPortableSettingsJson(rawJsonText).onOk { hostPrefsRaw ->
                runCatching {
                    val obj = org.json.JSONObject(hostPrefsRaw)
                    obj.optJSONObject("app_tags")?.let { tagsObj ->
                        val map = mutableMapOf<String, List<String>>()
                        val keys = tagsObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val arr = tagsObj.optJSONArray(k) ?: continue
                            val list = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
                            if (list.isNotEmpty()) map[k] = list
                        }
                        if (map.isNotEmpty()) prefsRepo.saveAppTags(map)
                    }
                }
                refreshAutomate()
                refreshApps()
                engine.emitMessage("Imported settings bundle")
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun grantReadRestrictedMessagesAppOp() {
        safeLaunch {
            engine.system.grantReadRestrictedMessagesAppOp()
                .onOk { engine.emitMessage(it) }
                .onErr { engine.emitMessage(it.message) }
        }
    }

    fun clearDiagnosticLogs() {
        safeLaunch {
            engine.system.clearDiagnosticLogs()
            engine.emitMessage("Diagnostic logs cleared")
        }
    }

    fun exportDiagnosticLogsForShare() {
        safeLaunch {
            engine.system.exportDiagnosticLogsText(1500).onOk { text ->
                val outFile = File(getApplication<Application>().cacheDir, "revbackup-slog-${System.currentTimeMillis()}.txt")
                outFile.writeText(text)
                _shareableBackupFile.value = outFile
            }.onErr { engine.emitMessage(it.message) }
        }
    }

    fun buildShareableHealthReport(report: BackupHealthReport): String =
        engine.vault.buildShareableHealthReport(report)

    fun dismissPersistedTaskError(id: String) = engine.system.dismissPersistedTaskError(id)

    fun clearPersistedTaskErrors() = engine.system.clearPersistedTaskErrors()

    fun loadOfflineMessagesFromBackup(backupRef: String, passphrase: String = "") {
        safeLaunch {
            _automateState.update { it.copy(offlineMessagesLoading = true, offlineMessagesError = null) }
            engine.vault.loadOfflineMessagesFromBackup(backupRef, passphrase).onOk { (threads, byThread) ->
                _automateState.update {
                    it.copy(
                        offlineMessageThreads = threads,
                        offlineMessagesByThread = byThread,
                        offlineMessagesLoading = false,
                        offlineMessagesError = null
                    )
                }
            }.onErr { err ->
                _automateState.update {
                    it.copy(
                        offlineMessagesLoading = false,
                        offlineMessagesError = err.message
                    )
                }
            }
        }
    }

    fun launchInstalledApp(packageName: String) {
        val ctx = getApplication<Application>().applicationContext
        val intent = ctx.packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { ctx.startActivity(intent) }
                .onFailure { engine.emitMessage("Could not launch $packageName") }
        } else {
            engine.emitMessage("No launchable activity for $packageName")
        }
    }

    // ---- v2.7.0 Swift-Grade UX Helpers ----

    fun togglePinnedQuickAction(key: String) {
        safeLaunch {
            val pinned = prefsRepo.togglePinnedQuickAction(key)
            engine.emitMessage(if (pinned) "Pinned shortcut to Home" else "Unpinned shortcut from Home")
        }
    }

    fun manageAppProcess(packageName: String, action: String) {
        if (!overview.value.isRooted) {
            engine.emitMessage("Root access is required for direct app controls")
            return
        }
        val safePkg = packageName.replace(Regex("[^A-Za-z0-9._]"), "")
        if (safePkg.isBlank()) return
        val userId = _appsState.value.selectedUserId
        safeLaunch {
            val (cmd, successMsg) = when (action) {
                "force_stop" -> "am force-stop --user $userId $safePkg" to "Force-stopped $safePkg"
                "freeze" -> "pm disable-user --user $userId $safePkg" to "Frozen (disabled) $safePkg"
                "unfreeze" -> "pm enable --user $userId $safePkg" to "Unfrozen (enabled) $safePkg"
                "clear_cache" -> "rm -rf /data/user/$userId/$safePkg/cache/* /data/user/$userId/$safePkg/code_cache/* /sdcard/Android/data/$safePkg/cache/*" to "Cleared cache for $safePkg"
                "clear_data" -> "pm clear --user $userId $safePkg" to "Cleared all app data for $safePkg"
                else -> return@safeLaunch
            }
            val res = withContext(Dispatchers.IO) {
                com.revbackup.core.privilege.RootShell.execRoot(cmd, timeoutSec = 20)
            }
            if (res.ok) {
                engine.emitMessage(successMsg)
                refreshApps()
            } else {
                engine.emitMessage(res.stderr.ifBlank { "Action failed for $safePkg" })
            }
        }
    }

    fun applyWallpaperFromBackup(bitmap: Bitmap, flags: Int) {
        safeLaunch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val wm = android.app.WallpaperManager.getInstance(getApplication<Application>().applicationContext)
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                        wm.setBitmap(bitmap, null, true, flags)
                    } else {
                        wm.setBitmap(bitmap)
                    }
                }
            }
            res.onSuccess {
                val targetLabel = when (flags) {
                    android.app.WallpaperManager.FLAG_SYSTEM -> "Home screen"
                    android.app.WallpaperManager.FLAG_LOCK -> "Lock screen"
                    else -> "Home & Lock screens"
                }
                engine.emitMessage("Applied wallpaper to $targetLabel")
            }.onFailure { err ->
                engine.emitMessage("Could not apply wallpaper: ${err.message ?: "unknown error"}")
            }
        }
    }

    fun exportOfflineThread(title: String, messages: List<OfflineChatMessage>, asJson: Boolean) {
        if (messages.isEmpty()) return
        safeLaunch {
            val safeName = title.replace(Regex("[^A-Za-z0-9._-]"), "_").take(32).ifBlank { "messages" }
            val ext = if (asJson) "json" else "txt"
            val file = withContext(Dispatchers.IO) {
                val out = File(getApplication<Application>().cacheDir, "revbackup_${safeName}_${System.currentTimeMillis()}.$ext")
                val content = if (asJson) {
                    val arr = org.json.JSONArray()
                    messages.forEach { m ->
                        arr.put(
                            org.json.JSONObject()
                                .put("address", m.address)
                                .put("dateMs", m.dateMs)
                                .put("isSent", m.isSent)
                                .put("typeCode", m.typeCode)
                                .put("body", m.body)
                        )
                    }
                    arr.toString(2)
                } else {
                    buildString {
                        appendLine("RevBackup Conversation Export: $title")
                        appendLine("Messages: ${messages.size}")
                        appendLine("----------------------------------------")
                        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                        messages.forEach { m ->
                            val who = if (m.isSent) "Me" else m.address
                            val whenStr = if (m.dateMs > 0L) fmt.format(java.util.Date(m.dateMs)) else ""
                            appendLine("[$whenStr] $who: ${m.body}")
                        }
                    }
                }
                out.writeText(content)
                out
            }
            _shareableBackupFile.value = file
            engine.emitMessage("Exported ${messages.size} message(s) as .${ext.uppercase()}")
        }
    }

    fun computeStorageBreakdown(): VaultSpaceBreakdown {
        val ov = overview.value
        val appsBackups = _appsState.value.backups
        val specialBackups = _systemState.value.specialBackups
        val pathBackups = _systemState.value.pathBackups

        val appsBytes = appsBackups.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val msgList = specialBackups.filter { rec -> rec.categories.any { it in listOf("messages", "rcs") } }
        val callList = specialBackups.filter { rec -> rec.categories.any { it in listOf("call_logs", "contacts", "calendar") } && rec !in msgList }
        val wallList = specialBackups.filter { rec -> rec.categories.any { it in listOf("wallpaper", "wallpapers") } && rec !in msgList && rec !in callList }
        val wifiList = specialBackups.filter { rec -> rec.categories.any { it == "wifi" } && rec !in msgList && rec !in callList && rec !in wallList }
        val otherSpecial = specialBackups.filter { it !in msgList && it !in callList && it !in wallList && it !in wifiList }

        fun estimateSpecialSize(list: List<SpecialBackupRecord>): Long {
            return list.sumOf { rec ->
                val f = File(rec.ref)
                if (f.exists()) folderByteSize(f) else 0L
            }
        }

        val msgBytes = estimateSpecialSize(msgList)
        val callBytes = estimateSpecialSize(callList)
        val wallBytes = estimateSpecialSize(wallList)
        val wifiBytes = estimateSpecialSize(wifiList)
        val otherSpecialBytes = estimateSpecialSize(otherSpecial)
        val foldersBytes = pathBackups.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val cacheBytes = folderByteSize(getApplication<Application>().cacheDir)

        val statPath = File(ov.backupsDirectory.ifBlank { "/storage/emulated/0" }).let {
            if (it.exists()) it else getApplication<Application>().filesDir
        }
        val (totalDev, freeDev) = runCatching {
            val sf = android.os.StatFs(statPath.absolutePath)
            sf.totalBytes to sf.availableBytes
        }.getOrDefault(0L to ov.freeStorageBytes)

        val categories = listOf(
            VaultSpaceCategory("apps", "Apps", "${appsBackups.size} snapshot(s)", appsBytes, appsBackups.size),
            VaultSpaceCategory("messages", "Messages", "${msgList.size} snapshot(s)", msgBytes, msgList.size),
            VaultSpaceCategory("calls", "Calls", "${callList.size} snapshot(s)", callBytes, callList.size),
            VaultSpaceCategory("folders", "Folders", "${pathBackups.size} backup(s)", foldersBytes, pathBackups.size),
            VaultSpaceCategory("wallpapers", "Wallpapers", "${wallList.size} snapshot(s)", wallBytes, wallList.size),
            VaultSpaceCategory("wifi", "WiFi networks", "${wifiList.size + otherSpecial.size} snapshot(s)", wifiBytes + otherSpecialBytes, wifiList.size + otherSpecial.size),
            VaultSpaceCategory("cache", "Temporary cache", "Safe to clear anytime", cacheBytes, if (cacheBytes > 0L) 1 else 0)
        )
        val installedPkgs = _appsState.value.apps.filter { it.isInstalled }.map { it.packageName }.toSet()
        val orphanSnapshots = appsBackups.filter { it.packageName !in installedPkgs }
        val orphanAppsCount = orphanSnapshots.map { it.packageName }.distinct().size
        val orphanBytes = orphanSnapshots.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val vaultTotal = (appsBytes + foldersBytes + msgBytes + callBytes + wallBytes + wifiBytes + otherSpecialBytes).coerceAtLeast(ov.backupsSizeBytes)
        return VaultSpaceBreakdown(
            totalDeviceBytes = totalDev,
            freeDeviceBytes = freeDev.coerceAtLeast(ov.freeStorageBytes),
            vaultTotalBytes = vaultTotal,
            cacheBytes = cacheBytes,
            categories = categories,
            orphanedAppsCount = orphanAppsCount,
            orphanedSnapshotsCount = orphanSnapshots.size,
            orphanedBytes = orphanBytes
        )
    }

    private fun folderByteSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        return runCatching {
            file.walkTopDown().maxDepth(6).filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    fun clearAppCache() {
        safeLaunch {
            val freed = withContext(Dispatchers.IO) {
                val dir = getApplication<Application>().cacheDir
                val before = folderByteSize(dir)
                dir.listFiles()?.forEach { child -> runCatching { child.deleteRecursively() } }
                (before - folderByteSize(dir)).coerceAtLeast(0L)
            }
            engine.emitMessage("Cleared temporary cache (${RevFormatters.formatBytes(freed)} freed)")
            refreshAll()
        }
    }

    fun cleanSpaceCategory(categoryId: String) {
        when (categoryId) {
            "cache" -> clearAppCache()
            "apps" -> bulkDeleteBackups(
                BulkDeleteOptions(
                    keepLatest = true,
                    keepProtected = true
                )
            )
            "apps_keep_2" -> bulkDeleteBackups(
                BulkDeleteOptions(
                    keepLatest = true,
                    keepProtected = true,
                    keepMaxPerApp = 2
                )
            )
            "orphans" -> {
                val installedPkgs = _appsState.value.apps.filter { it.isInstalled }.map { it.packageName }.toSet()
                val orphanPkgs = _appsState.value.backups.map { it.packageName }.toSet() - installedPkgs
                if (orphanPkgs.isEmpty()) {
                    engine.emitMessage("No backups of uninstalled apps found")
                } else {
                    bulkDeleteBackups(
                        BulkDeleteOptions(
                            keepLatest = false,
                            keepProtected = true,
                            packageFilter = orphanPkgs
                        )
                    )
                }
            }
            "folders" -> safeLaunch {
                val items = _systemState.value.pathBackups
                var removed = 0
                items.forEach { rec ->
                    if (engine.vault.deleteBackup(rec.ref).getOrDefault(false)) removed++
                }
                engine.emitMessage("Deleted $removed folder backup(s)")
                refreshSystemTools()
                refreshAll()
            }
            "messages", "calls", "special" -> safeLaunch {
                val all = _systemState.value.specialBackups
                val targets = when (categoryId) {
                    "messages" -> all.filter { r -> r.categories.any { it in listOf("messages", "rcs") } }
                    "calls" -> all.filter { r -> r.categories.any { it in listOf("call_logs", "contacts", "calendar") } }
                    else -> all.filter { r -> r.categories.none { it in listOf("messages", "rcs", "call_logs", "contacts", "calendar") } }
                }
                var removed = 0
                targets.forEach { rec ->
                    if (engine.vault.deleteBackup(rec.ref).getOrDefault(false)) removed++
                }
                engine.emitMessage("Cleaned $removed backup snapshot(s)")
                refreshSystemTools()
                refreshAll()
            }
        }
    }

    fun deleteSelectedAppBackups(keepLatest: Boolean = false) {
        val selectedPkgs = _appsState.value.selectedPackages
        if (selectedPkgs.isEmpty()) return
        safeLaunch {
            val byPkg = _appsState.value.backups
                .filter { it.packageName in selectedPkgs }
                .groupBy { it.packageName }
            val targets = byPkg.values.flatMap { list ->
                val sorted = list.sortedByDescending { it.createdAt }
                val candidates = if (keepLatest) sorted.drop(1) else sorted
                candidates.filter { !it.pinned && !it.locked }
            }
            if (targets.isEmpty()) {
                val msg = if (keepLatest) {
                    "No older backups to delete (latest backups kept for ${selectedPkgs.size} app(s))"
                } else {
                    "No unlocked backups found for selected app(s)"
                }
                clearSelection()
                engine.emitMessage(msg)
                return@safeLaunch
            }
            var deleted = 0
            targets.forEach { rec ->
                if (engine.vault.deleteBackup(rec.ref).getOrDefault(false)) deleted++
            }
            clearSelection()
            refreshApps()
            engine.emitMessage(
                if (keepLatest) "Deleted $deleted older backup(s) across ${selectedPkgs.size} app(s) (kept latest)"
                else "Deleted $deleted backup(s) for ${selectedPkgs.size} app(s)"
            )
        }
    }

    fun batchUpdateSelectedAppLabels(mode: BatchLabelUpdateMode, labels: List<String>) {
        val selectedPkgs = _appsState.value.selectedPackages
        if (selectedPkgs.isEmpty()) return
        val cleaned = labels.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        safeLaunch {
            val curr = uiPreferences.value.appTags.toMutableMap()
            when (mode) {
                BatchLabelUpdateMode.SET -> {
                    selectedPkgs.forEach { pkg ->
                        if (cleaned.isEmpty()) curr.remove(pkg) else curr[pkg] = cleaned
                    }
                }
                BatchLabelUpdateMode.ADD -> {
                    selectedPkgs.forEach { pkg ->
                        val existing = curr[pkg].orEmpty()
                        val merged = (existing + cleaned).distinctBy { it.lowercase() }
                        if (merged.isNotEmpty()) curr[pkg] = merged
                    }
                }
                BatchLabelUpdateMode.CLEAR -> {
                    selectedPkgs.forEach { pkg -> curr.remove(pkg) }
                }
            }
            prefsRepo.saveAppTags(curr)
            val count = selectedPkgs.size
            clearSelection()
            val msg = when (mode) {
                BatchLabelUpdateMode.CLEAR -> "Cleared labels from $count app(s)"
                BatchLabelUpdateMode.SET -> "Set labels on $count app(s)"
                BatchLabelUpdateMode.ADD -> "Added labels to $count app(s)"
            }
            engine.emitMessage(msg)
        }
    }

    fun batchSetSelectedAppsEnabled(enable: Boolean) {
        val selectedPkgs = _appsState.value.selectedPackages
        if (selectedPkgs.isEmpty()) return
        if (!overview.value.isRooted) {
            engine.emitMessage("Root access is required to batch enable or disable apps")
            return
        }
        val userId = _appsState.value.selectedUserId
        safeLaunch {
            val safePkgs = selectedPkgs
                .map { it.replace(Regex("[^A-Za-z0-9._]"), "") }
                .filter { it.isNotBlank() }
            val subCmd = safePkgs.joinToString(" ; ") { pkg ->
                if (enable) "pm enable --user $userId $pkg" else "pm disable-user --user $userId $pkg"
            }
            val res = withContext(Dispatchers.IO) {
                com.revbackup.core.privilege.RootShell.execRoot(subCmd, timeoutSec = 45)
            }
            clearSelection()
            refreshApps()
            if (res.ok) {
                engine.emitMessage("${if (enable) "Enabled" else "Disabled"} ${safePkgs.size} app(s)")
            } else {
                engine.emitMessage(res.stderr.ifBlank { "Some apps could not be ${if (enable) "enabled" else "disabled"}" })
            }
        }
    }

    fun batchUninstallSelectedApps() {
        val selectedPkgs = _appsState.value.selectedPackages
        if (selectedPkgs.isEmpty()) return
        val selfPkg = getApplication<Application>().packageName
        val targets = _appsState.value.apps.filter {
            it.packageName in selectedPkgs && it.isInstalled && !it.isSystem && it.packageName != selfPkg
        }
        if (targets.isEmpty()) {
            engine.emitMessage("Select at least one installed user app to uninstall")
            return
        }
        if (overview.value.isRooted) {
            val userId = _appsState.value.selectedUserId
            safeLaunch {
                val safePkgs = targets
                    .map { it.packageName.replace(Regex("[^A-Za-z0-9._]"), "") }
                    .filter { it.isNotBlank() }
                val cmd = safePkgs.joinToString(" ; ") { pkg -> "pm uninstall --user $userId $pkg" }
                val res = withContext(Dispatchers.IO) {
                    com.revbackup.core.privilege.RootShell.execRoot(cmd, timeoutSec = 60)
                }
                clearSelection()
                refreshApps()
                if (res.ok) {
                    engine.emitMessage("Uninstalled ${safePkgs.size} user app(s)")
                } else {
                    engine.emitMessage(res.stderr.ifBlank { "Completed uninstall with warnings" })
                }
            }
        } else {
            val ctx = getApplication<Application>().applicationContext
            targets.forEach { app ->
                runCatching {
                    val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(intent)
                }
            }
            clearSelection()
        }
    }

    fun exportSelectedAppsList(format: String = "txt") {
        val selectedPkgs = _appsState.value.selectedPackages
        val apps = _appsState.value.apps
            .filter { it.packageName in selectedPkgs }
            .sortedBy { it.label.lowercase() }
        if (apps.isEmpty()) {
            engine.emitMessage("Select at least one app to export")
            return
        }
        val tagsMap = uiPreferences.value.appTags
        safeLaunch {
            val ext = format.lowercase().let { if (it in setOf("csv", "json", "txt")) it else "txt" }
            val outFile = withContext(Dispatchers.IO) {
                val file = File(
                    getApplication<Application>().cacheDir,
                    "revbackup-apps-list-${System.currentTimeMillis()}.$ext"
                )
                val body = when (ext) {
                    "json" -> {
                        val arr = org.json.JSONArray()
                        apps.forEach { app ->
                            arr.put(
                                org.json.JSONObject()
                                    .put("label", app.label)
                                    .put("packageName", app.packageName)
                                    .put("versionName", app.versionName)
                                    .put("versionCode", app.versionCode)
                                    .put("installed", app.isInstalled)
                                    .put("system", app.isSystem)
                                    .put("backedUp", app.backupCount > 0)
                                    .put("labels", org.json.JSONArray(tagsMap[app.packageName].orEmpty()))
                            )
                        }
                        arr.toString(2)
                    }
                    "csv" -> buildString {
                        appendLine("App Name,Package Name,Version,Version Code,Installed,Backed Up,Labels")
                        apps.forEach { app ->
                            val lbls = tagsMap[app.packageName].orEmpty().joinToString(";")
                            fun esc(s: String) = "\"${s.replace("\"", "\"\"")}\""
                            appendLine(
                                listOf(
                                    esc(app.label),
                                    esc(app.packageName),
                                    esc(app.versionName),
                                    app.versionCode.toString(),
                                    app.isInstalled.toString(),
                                    (app.backupCount > 0).toString(),
                                    esc(lbls)
                                ).joinToString(",")
                            )
                        }
                    }
                    else -> buildString {
                        appendLine("RevBackup Apps List (${apps.size} apps)")
                        appendLine("========================================")
                        apps.forEachIndexed { i, app ->
                            val lbls = tagsMap[app.packageName].orEmpty()
                            val tagSuffix = if (lbls.isNotEmpty()) " [${lbls.joinToString(", ")}]" else ""
                            appendLine("${i + 1}. ${app.label} (${app.packageName}) v${app.versionName}$tagSuffix")
                        }
                    }
                }
                file.writeText(body)
                file
            }
            clearSelection()
            _shareableBackupFile.value = outFile
            engine.emitMessage("Exported ${apps.size} app(s) as .${ext.uppercase()}")
        }
    }

    fun batchApplyTagsToSelected(tagsRaw: String) {
        val parsed = tagsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
        batchUpdateSelectedAppLabels(BatchLabelUpdateMode.ADD, parsed)
    }

    fun batchToggleExcludeSelected() {
        val selectedPkgs = _appsState.value.selectedPackages
        if (selectedPkgs.isEmpty()) return
        safeLaunch {
            var updatedCfg = _automateState.value.config
            selectedPkgs.forEach { pkg ->
                updatedCfg = engine.system.toggleExcludedPackage(pkg).getOrDefault(updatedCfg)
            }
            _automateState.update { it.copy(config = updatedCfg) }
            clearSelection()
            refreshApps()
            engine.emitMessage("Updated exclusion status for ${selectedPkgs.size} app(s)")
        }
    }

    override fun onCleared() {
        runCatching {
            packageChangeReceiver?.let { getApplication<Application>().applicationContext.unregisterReceiver(it) }
        }
        packageChangeReceiver = null
        super.onCleared()
    }
}
