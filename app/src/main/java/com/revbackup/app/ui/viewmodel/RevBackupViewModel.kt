package com.revbackup.app.ui.viewmodel

import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.revbackup.app.data.model.*
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.data.repository.BackupRepository
import com.revbackup.app.service.InstallResultBus
import com.revbackup.app.service.ScheduleWorker
import com.revbackup.app.ui.screens.QuickAppsActionScope
import com.revbackup.app.ui.screens.QuickRestoreScope
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.ThemePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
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

enum class AppsScreenMode {
    LOCAL_APPS,
    BACKUP_ALL_APPS,
    RESTORE_ALL_APPS
}

enum class AppSortOrder(val label: String) {
    NAME("Name (A–Z)"),
    SIZE("Size (Largest)"),
    BACKED_UP("Saved First")
}

data class AppsUiState(
    val isLoading: Boolean = true,
    val selectedUserId: Int = 0,
    val searchQuery: String = "",
    val searchBarOpen: Boolean = false,
    val screenMode: AppsScreenMode = AppsScreenMode.LOCAL_APPS,
    val filter: AppFilter = AppFilter.USER,
    val sortOrder: AppSortOrder = AppSortOrder.NAME,
    val apps: List<AppEntry> = emptyList(),
    val backups: List<BackupRecord> = emptyList(),
    val selectedPackages: Set<String> = emptySet(),
    val inspectedApp: AppEntry? = null,
    val inspectedInstallSource: InstallSourceInfo? = null,
    val inspectedPassStatus: PassphraseStatus = PassphraseStatus(),
    val inspectedBackupInfo: BackupDetailInfo? = null,
    val inspectedBackupInfoError: String? = null,
    val inspectedSizeBreakdown: AppSizeBreakdown? = null
) {
    val userAppsCount: Int get() = apps.count { !it.isSystem && it.isInstalled }
    val backedUpAppsCount: Int get() = apps.count { it.backupCount > 0 }
    val notInstalledBackedUpCount: Int get() = apps.count { !it.isInstalled && it.backupCount > 0 }
    val unbackedUserAppsCount: Int get() = apps.count { !it.isSystem && it.isInstalled && !it.excluded && it.backupCount == 0 }
    val updatedSinceBackupPackages: Set<String>
        get() {
            val latestCodeByPkg = backups.groupBy { it.packageName }
                .mapValues { (_, list) -> list.maxByOrNull { it.createdAt }?.versionCode ?: -1L }
            return apps.filter { app ->
                val savedCode = latestCodeByPkg[app.packageName] ?: return@filter false
                app.isInstalled && savedCode > 0L && app.versionCode > savedCode
            }.map { it.packageName }.toSet()
        }

    val filteredApps: List<AppEntry>
        get() = filteredAppsWithTags(emptyMap())

    fun filteredAppsWithTags(appTags: Map<String, List<String>>): List<AppEntry> {
        val updatedSet = if (filter == AppFilter.UPDATED) updatedSinceBackupPackages else emptySet()
        val q = searchQuery.trim()
        val matched = apps.filter { app ->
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
            val matchesQuery = q.isEmpty() ||
                app.label.contains(q, ignoreCase = true) ||
                app.packageName.contains(q, ignoreCase = true) ||
                appTags[app.packageName]?.any { it.contains(q, ignoreCase = true) } == true
            matchesFilter && matchesQuery
        }
        return when (sortOrder) {
            AppSortOrder.NAME -> matched.sortedBy { it.label.lowercase() }
            AppSortOrder.SIZE -> matched.sortedByDescending { it.apkSizeBytes }
            AppSortOrder.BACKED_UP -> matched.sortedWith(
                compareByDescending<AppEntry> { it.backupCount > 0 }.thenBy { it.label.lowercase() }
            )
        }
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
    val isScanningImport: Boolean = false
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
    val exportedReportFile: File? = null
)

class RevBackupViewModel(application: Application) : AndroidViewModel(application) {

    val repo = BackupRepository(application.applicationContext)
    private val prefsRepo = AppPreferencesRepository(application.applicationContext)

    val overview: StateFlow<EnvironmentOverview> = repo.overview
    val activeOps: StateFlow<List<OperationProgress>> = repo.activeOps
    val snackbarMessage: StateFlow<String?> = repo.lastMessage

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

    init {
        ScheduleWorker.enqueuePeriodicHeartbeat(application.applicationContext)
        refreshAll()
        viewModelScope.launch {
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

    val lastFailedBatchApps: StateFlow<List<AppEntry>> = repo.lastFailedBatchApps

    fun clearMessage() = repo.clearMessage()
    fun cancelOperation(opid: String) = repo.cancelOperation(opid)
    fun cancelAllOperations() = repo.cancelAllOperations()
    fun retryLastFailedBatch() {
        repo.retryLastFailedBatch()
        _showOpProgressOverlay.value = true
    }
    fun dismissCompletedOp(opid: String) {
        repo.dismissCompletedOp(opid)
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
    fun getAppIcon(packageName: String): Bitmap? = repo.getAppIcon(packageName)
    fun getCachedAppIcon(packageName: String): Bitmap? = repo.getCachedAppIcon(packageName)
    suspend fun loadWallpaperPreview(): Bitmap? = repo.loadWallpaperPreview()

    suspend fun loadAppIconAsync(packageName: String): Bitmap? = withContext(Dispatchers.IO) {
        repo.getAppIcon(packageName) ?: run {
            val latestRef = _appsState.value.backups
                .filter { it.packageName == packageName }
                .maxByOrNull { it.createdAt }
                ?.ref
            if (!latestRef.isNullOrBlank()) repo.loadBackupIconBitmap(latestRef) else null
        }
    }

    fun exportBackupForShare(ref: String) {
        viewModelScope.launch {
            repo.exportBackupBundle(ref).onSuccess { file ->
                _shareableBackupFile.value = file
            }.onFailure {
                repo.emitMessage(it.message ?: "Failed to prepare backup bundle")
            }
        }
    }

    fun exportDirectoryForShare(ref: String, prefix: String) {
        viewModelScope.launch {
            repo.exportDirectoryForShare(ref, prefix).onSuccess { file ->
                _shareableBackupFile.value = file
            }.onFailure {
                repo.emitMessage(it.message ?: "Failed to prepare backup ZIP")
            }
        }
    }

    fun consumeShareableBackupFile() {
        _shareableBackupFile.value = null
    }

    fun refreshAll() {
        viewModelScope.launch {
            repo.probeEnvironment()
            refreshShizukuStatus()
            refreshApps()
            refreshSystemTools()
            refreshCloud()
            refreshAutomate()
        }
    }

    fun refreshShizukuStatus() {
        _shizukuStatus.value = repo.probeShizukuStatus()
    }

    fun requestShizukuPermission() {
        val requested = repo.requestShizukuPermission()
        if (!requested) {
            repo.emitMessage("Start Shizuku app first, then tap Request Permission.")
        }
        refreshShizukuStatus()
    }

    fun runBackupHealthScan() {
        if (_isScanningHealth.value) return
        viewModelScope.launch {
            _isScanningHealth.value = true
            val report = repo.runBackupHealthScan(
                apps = _appsState.value.apps,
                backups = _appsState.value.backups,
                destinations = _cloudState.value.destinations
            )
            _healthReport.value = report
            _isScanningHealth.value = false
        }
    }

    fun clearHealthReport() {
        _healthReport.value = null
    }

    fun installApkBundleUri(uri: Uri) {
        repo.installApkBundleUri(uri)
        _showOpProgressOverlay.value = true
    }

    // ---- Apps Actions ----

    fun refreshApps(userId: Int = _appsState.value.selectedUserId) {
        viewModelScope.launch {
            _appsState.update { it.copy(isLoading = true, selectedUserId = userId) }
            val (apps, backups) = repo.loadApps(userId)
            _appsState.update { state ->
                val updatedInspected = state.inspectedApp?.let { curr ->
                    apps.firstOrNull { it.packageName == curr.packageName } ?: curr
                }
                state.copy(isLoading = false, apps = apps, backups = backups, inspectedApp = updatedInspected)
            }
        }
    }

    fun updateSearchQuery(query: String) = _appsState.update { it.copy(searchQuery = query) }
    fun setSearchBarOpen(open: Boolean) = _appsState.update {
        it.copy(searchBarOpen = open, searchQuery = if (!open) "" else it.searchQuery)
    }
    fun updateAppFilter(filter: AppFilter) = _appsState.update { it.copy(filter = filter) }
    fun updateSortOrder(order: AppSortOrder) = _appsState.update { it.copy(sortOrder = order) }

    fun enterAppsMode(mode: AppsScreenMode, openSearch: Boolean = false) {
        _appsState.update { st ->
            when (mode) {
                AppsScreenMode.LOCAL_APPS -> st.copy(
                    screenMode = AppsScreenMode.LOCAL_APPS,
                    searchBarOpen = openSearch,
                    searchQuery = if (!openSearch) "" else st.searchQuery,
                    selectedPackages = emptySet()
                )
                AppsScreenMode.BACKUP_ALL_APPS -> {
                    val userPkgs = st.apps.filter { !it.isSystem && !it.excluded }.map { it.packageName }.toSet()
                    st.copy(
                        screenMode = AppsScreenMode.BACKUP_ALL_APPS,
                        filter = AppFilter.USER,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = userPkgs
                    )
                }
                AppsScreenMode.RESTORE_ALL_APPS -> {
                    st.copy(
                        screenMode = AppsScreenMode.RESTORE_ALL_APPS,
                        filter = AppFilter.BACKED_UP,
                        searchBarOpen = false,
                        searchQuery = "",
                        selectedPackages = emptySet()
                    )
                }
            }
        }
    }

    fun toggleSelectPackage(pkg: String) {
        _appsState.update { st ->
            val next = if (st.selectedPackages.contains(pkg)) st.selectedPackages - pkg else st.selectedPackages + pkg
            st.copy(selectedPackages = next)
        }
    }

    fun clearSelection() = _appsState.update {
        it.copy(selectedPackages = emptySet(), screenMode = AppsScreenMode.LOCAL_APPS)
    }

    fun selectAllFiltered() {
        val tags = uiPreferences.value.appTags
        _appsState.update { st ->
            st.copy(selectedPackages = st.filteredAppsWithTags(tags).map { it.packageName }.toSet())
        }
    }

    fun selectUnbackedUpApps() {
        _appsState.update { st ->
            val unbacked = st.apps
                .filter { !it.isSystem && !it.excluded && it.backupCount == 0 }
                .map { it.packageName }
                .toSet()
            st.copy(filter = AppFilter.NOT_BACKED_UP, selectedPackages = unbacked)
        }
    }

    fun startQuickBackupUserApps(onlyMissing: Boolean = false) {
        val st = _appsState.value
        val updatedPkgs = if (onlyMissing) st.updatedSinceBackupPackages else emptySet()
        val targets = st.apps.filter { app ->
            !app.isSystem && !app.excluded && (!onlyMissing || app.backupCount == 0 || updatedPkgs.contains(app.packageName))
        }
        if (targets.isEmpty()) {
            repo.emitMessage(if (onlyMissing) "All user apps are already backed up & up to date!" else "No user apps found to back up.")
            return
        }
        val rooted = overview.value.isRooted
        val template = BackupRequest(
            packageName = "",
            userId = st.selectedUserId,
            mode = BackupMode.FULL,
            compression = if (rooted) CompressionCodec.ZSTD else CompressionCodec.GZIP,
            items = if (rooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS) else setOf(BackupItemType.APK, BackupItemType.MEDIA),
            verify = true
        )
        val prefs = uiPreferences.value
        repo.startBatchBackup(
            apps = targets,
            template = template,
            autoCloudUpload = prefs.autoCloudUpload,
            autoCloudWifiOnly = prefs.autoCloudWifiOnly
        )
        _showOpProgressOverlay.value = true
    }

    fun startQuickAppActionBackup(scope: QuickAppsActionScope, destId: String = "local") {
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
            repo.emitMessage(emptyMsg)
            return
        }
        val rooted = overview.value.isRooted
        val template = BackupRequest(
            packageName = "",
            userId = st.selectedUserId,
            mode = BackupMode.FULL,
            compression = if (rooted) CompressionCodec.ZSTD else CompressionCodec.GZIP,
            items = if (rooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS) else setOf(BackupItemType.APK, BackupItemType.MEDIA),
            destId = destId,
            verify = true
        )
        val prefs = uiPreferences.value
        repo.startBatchBackup(
            apps = targets,
            template = template,
            autoCloudUpload = prefs.autoCloudUpload || destId != "local",
            autoCloudWifiOnly = if (destId != "local") false else prefs.autoCloudWifiOnly
        )
        _showOpProgressOverlay.value = true
    }

    fun prepareQuickRestoreApps(scope: QuickRestoreScope): Int {
        val st = _appsState.value
        val latestByPkg = st.backups.groupBy { it.packageName }.mapValues { (_, list) -> list.maxByOrNull { it.createdAt } }
        val targetPkgs = when (scope) {
            QuickRestoreScope.ALL_BACKED_UP -> latestByPkg.keys
            QuickRestoreScope.MISSING -> st.apps.filter { !it.isInstalled && it.backupCount > 0 }.map { it.packageName }.toSet()
            QuickRestoreScope.NEW_VERSIONS -> st.apps.filter { app ->
                val savedCode = latestByPkg[app.packageName]?.versionCode ?: -1L
                app.isInstalled && savedCode > app.versionCode
            }.map { it.packageName }.toSet()
        }
        val targetFilter = if (scope == QuickRestoreScope.MISSING) AppFilter.NOT_INSTALLED else AppFilter.BACKED_UP
        _appsState.update {
            it.copy(
                screenMode = AppsScreenMode.RESTORE_ALL_APPS,
                filter = targetFilter,
                searchBarOpen = false,
                searchQuery = "",
                selectedPackages = targetPkgs
            )
        }
        return targetPkgs.size
    }

    fun deleteMissingAppBackups() {
        viewModelScope.launch {
            val installedPkgs = _appsState.value.apps.filter { it.isInstalled }.map { it.packageName }.toSet()
            val toDelete = _appsState.value.backups.filter { !installedPkgs.contains(it.packageName) }
            if (toDelete.isEmpty()) {
                repo.emitMessage("No backups of missing apps found on this device.")
                return@launch
            }
            var removed = 0
            toDelete.forEach { rec ->
                if (repo.deleteBackup(rec.ref)) removed++
            }
            repo.emitMessage("Deleted $removed backup snapshot(s) of missing apps")
            refreshApps()
        }
    }

    fun emitMessage(message: String) = repo.emitMessage(message)

    fun startVerifyAllBackups() {
        repo.startVerifyAllBackups()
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
            viewModelScope.launch {
                val src = if (app.isInstalled) repo.getInstallSourceStatus(app.packageName) else null
                val passSt = repo.getPassphraseStatus(app.packageName)
                _appsState.update { it.copy(inspectedInstallSource = src, inspectedPassStatus = passSt) }
                val sizes = repo.estimateAppSizes(app)
                _appsState.update { st ->
                    if (st.inspectedApp?.packageName == app.packageName) st.copy(inspectedSizeBreakdown = sizes) else st
                }
            }
        }
    }

    fun inspectBackupDetails(ref: String, passphrase: String = "") {
        _appsState.update { it.copy(inspectedBackupInfo = null, inspectedBackupInfoError = null) }
        viewModelScope.launch {
            repo.loadBackupDetailInfo(ref, passphrase).onSuccess { info ->
                _appsState.update { it.copy(inspectedBackupInfo = info, inspectedBackupInfoError = null) }
            }.onFailure { err ->
                _appsState.update { it.copy(inspectedBackupInfoError = err.message ?: "Failed to inspect backup") }
            }
        }
    }

    fun clearInspectedBackupDetails() {
        _appsState.update { it.copy(inspectedBackupInfo = null, inspectedBackupInfoError = null) }
    }

    fun startSingleBackup(app: AppEntry, request: BackupRequest) {
        val prefs = uiPreferences.value
        repo.startAppBackup(app, request, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
        if (!request.dryRun) _showOpProgressOverlay.value = true
    }

    fun startBatchBackup(template: BackupRequest) {
        val selected = _appsState.value.apps.filter { _appsState.value.selectedPackages.contains(it.packageName) && it.isInstalled }
        if (selected.isEmpty()) {
            repo.emitMessage("Select at least one installed app to back up.")
            return
        }
        val prefs = uiPreferences.value
        repo.startBatchBackup(selected, template, prefs.autoCloudUpload, prefs.autoCloudWifiOnly)
        clearSelection()
        if (!template.dryRun) _showOpProgressOverlay.value = true
    }

    fun startSingleRestore(request: RestoreRequest) {
        repo.startAppRestore(request)
        if (!request.testOnly) _showOpProgressOverlay.value = true
    }

    fun startBatchRestoreForSelected(
        passphrase: String,
        spoofInstaller: Boolean,
        includeSsaid: Boolean = false,
        ssaidPackages: List<String> = emptyList(),
        includeNetpolicy: Boolean = false,
        dataOnly: Boolean = false
    ) {
        val selectedPkgs = _appsState.value.selectedPackages
        val latestPerPkg = _appsState.value.backups
            .filter { selectedPkgs.contains(it.packageName) }
            .groupBy { it.packageName }
            .mapNotNull { (_, list) -> list.maxByOrNull { it.createdAt } }
        if (latestPerPkg.isEmpty()) {
            repo.emitMessage("None of the selected apps have backups to restore.")
            return
        }
        repo.startBatchRestore(
            records = latestPerPkg,
            passphrase = passphrase,
            spoofInstaller = spoofInstaller,
            includeSsaid = includeSsaid,
            ssaidPackages = ssaidPackages,
            includeNetpolicy = includeNetpolicy,
            dataOnly = dataOnly
        )
        clearSelection()
        _showOpProgressOverlay.value = true
    }

    fun toggleExcludeApp(pkg: String) {
        viewModelScope.launch {
            val updatedCfg = repo.toggleExcludedPackage(pkg)
            _automateState.update { it.copy(config = updatedCfg) }
            refreshApps()
        }
    }

    fun saveAppDefaultItems(pkg: String, items: List<String>) {
        viewModelScope.launch {
            val updatedCfg = repo.setAppDefaultItems(pkg, items)
            _automateState.update { it.copy(config = updatedCfg) }
            repo.emitMessage(if (items.isEmpty()) "Reset to global backup parts for $pkg" else "Saved default backup parts for $pkg")
        }
    }

    fun setAppDefaultPassphrase(pkg: String, passphrase: String) {
        viewModelScope.launch {
            val ok = repo.setAppPassphrase(pkg, passphrase)
            val passSt = repo.getPassphraseStatus(pkg)
            _appsState.update { it.copy(inspectedPassStatus = passSt) }
            repo.emitMessage(
                if (passphrase.isBlank()) "Cleared per-app password"
                else if (ok) "Saved per-app default password"
                else "Could not save per-app password"
            )
        }
    }

    fun toggleBackupPinned(ref: String, pinned: Boolean) {
        viewModelScope.launch {
            if (repo.setBackupPinned(ref, pinned)) {
                repo.emitMessage(if (pinned) "Pinned backup (protected from prune)" else "Unpinned backup")
                refreshApps()
            } else {
                repo.emitMessage("Could not update pin state")
            }
        }
    }

    fun updateBackupNote(ref: String, note: String, tagsRaw: String) {
        viewModelScope.launch {
            val tags = tagsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }
            if (repo.setBackupNote(ref, note, tags)) {
                repo.emitMessage("Updated note & tags")
                refreshApps()
            }
        }
    }

    fun deleteBackup(ref: String) {
        viewModelScope.launch {
            if (repo.deleteBackup(ref)) {
                repo.emitMessage("Backup deleted")
                refreshApps()
            }
        }
    }

    fun prunePackage(pkg: String, keep: Int) {
        viewModelScope.launch {
            val msg = repo.prunePackage(pkg, keep)
            repo.emitMessage(msg)
            refreshApps()
        }
    }

    fun applyInstallSource(pkg: String, mode: String) {
        repo.applyInstallSourceMode(pkg, mode)
    }

    // ---- System Tools (Special, Paths, /data/adb, SysMount) ----

    fun refreshSystemTools() {
        viewModelScope.launch {
            val categories = repo.loadSpecialCategories()
            val specialBackups = repo.loadSpecialBackups()
            val volumes = repo.loadVolumes()
            val browsePath = _systemState.value.currentBrowsePath.ifBlank {
                volumes.firstOrNull()?.path ?: "/sdcard"
            }
            val (parent, entries) = repo.listDirectory(browsePath)
            val pathBackups = repo.loadPathBackups()
            val adbNodes = repo.listAdbTree(_systemState.value.adbCurrentPath)
            val adbBackups = repo.loadAdbBackups()
            val (mountStatus, mounts) = repo.loadSysMountInfo()

            _systemState.update {
                it.copy(
                    specialCategories = categories,
                    specialBackups = specialBackups,
                    volumes = volumes,
                    currentBrowsePath = browsePath,
                    parentBrowsePath = parent,
                    directoryEntries = entries,
                    pathBackups = pathBackups,
                    adbNodes = adbNodes,
                    adbBackups = adbBackups,
                    sysMountStatus = mountStatus,
                    sysMounts = mounts
                )
            }
        }
    }

    fun browseDirectory(path: String) {
        viewModelScope.launch {
            val (parent, entries) = repo.listDirectory(path)
            _systemState.update {
                it.copy(currentBrowsePath = path, parentBrowsePath = parent, directoryEntries = entries)
            }
        }
    }

    fun createDirectory(name: String) {
        viewModelScope.launch {
            val curr = _systemState.value.currentBrowsePath
            repo.makeDirectory(curr, name).onSuccess {
                repo.emitMessage("Created folder '$name'")
                browseDirectory(curr)
            }.onFailure {
                repo.emitMessage(it.message ?: "Failed to create folder")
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
        repo.startSpecialBackup(cats, compression, password, portableJson, wallpaperPickUri)
        _showOpProgressOverlay.value = true
    }

    fun startSpecialRestore(ref: String, cats: List<String>, password: String) {
        repo.startSpecialRestore(ref, cats, password)
        _showOpProgressOverlay.value = true
    }

    fun deleteSpecialBackup(ref: String) {
        viewModelScope.launch {
            if (repo.deleteBackup(ref)) {
                repo.emitMessage("Removed backup snapshot")
                refreshSystemTools()
            } else {
                repo.emitMessage("Could not remove backup snapshot")
            }
        }
    }

    fun startPathBackup(path: String, compression: String, password: String) {
        repo.startPathBackup(path, compression, password)
        _showOpProgressOverlay.value = true
    }

    fun startPathRestore(ref: String, password: String) {
        repo.startPathRestore(ref, password)
        _showOpProgressOverlay.value = true
    }

    fun deletePathBackup(ref: String) {
        viewModelScope.launch {
            if (repo.deleteBackup(ref)) {
                repo.emitMessage("Removed folder backup")
                refreshSystemTools()
            } else {
                repo.emitMessage("Could not remove folder backup")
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
        repo.startSafPathBackup(treeUri, password)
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
        repo.startSafPathRestore(ref, targetTreeUri, password)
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
            addedAt = repo.localEngine.nowIso()
        )
        viewModelScope.launch {
            val current = uiPreferences.value.folderBookmarks
            if (current.none { it.uriOrPath == entry.uriOrPath }) {
                prefsRepo.saveFolderBookmarks(current + entry)
                repo.emitMessage("Added folder '$displayName'")
            } else {
                repo.emitMessage("Folder '$displayName' is already bookmarked")
            }
        }
    }

    fun removeFolderBookmark(id: String) {
        viewModelScope.launch {
            val updated = uiPreferences.value.folderBookmarks.filterNot { it.id == id }
            prefsRepo.saveFolderBookmarks(updated)
            repo.emitMessage("Removed bookmarked folder")
        }
    }

    fun backupBookmarkedFolder(bookmark: FolderBookmark, password: String) {
        if (bookmark.isSafUri) {
            repo.startSafPathBackup(Uri.parse(bookmark.uriOrPath), password)
            _showOpProgressOverlay.value = true
        } else {
            startPathBackup(bookmark.uriOrPath, "zstd:10", password)
        }
    }

    fun isDefaultSmsApp(): Boolean = repo.isDefaultSmsApp()

    fun loadMessagePreviews() {
        viewModelScope.launch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val items = repo.loadMessagePreviews(60)
            _systemState.update { it.copy(messagePreviews = items, isLoadingPreviews = false) }
        }
    }

    fun loadCallLogPreviews() {
        viewModelScope.launch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val items = repo.loadCallLogPreviews(60)
            _systemState.update { it.copy(callLogPreviews = items, isLoadingPreviews = false) }
        }
    }

    fun loadRootWifiNetworks() {
        viewModelScope.launch {
            _systemState.update { it.copy(isLoadingPreviews = true) }
            val nets = repo.loadRootWifiNetworks()
            _systemState.update { it.copy(wifiNetworks = nets, isLoadingPreviews = false) }
        }
    }

    fun browseAdbPath(path: String) {
        viewModelScope.launch {
            val nodes = repo.listAdbTree(path)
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
        viewModelScope.launch {
            val full = if (relPath.startsWith("/")) relPath else "/data/adb/$relPath"
            val sz = repo.measureAdbSubtree(full)
            _systemState.update { it.copy(adbSizeCache = it.adbSizeCache + (relPath to sz)) }
        }
    }

    fun loadAdbIndex(ref: String) {
        viewModelScope.launch {
            val lines = repo.loadAdbBackupIndex(ref)
            _systemState.update { it.copy(adbRestoreIndex = lines) }
        }
    }

    fun startAdbBackup(compression: String, encrypt: Boolean, password: String) {
        repo.startAdbBackup(_systemState.value.adbSelectedPaths.toList(), compression, encrypt, password)
    }

    fun startAdbRestore(ref: String, paths: List<String>, password: String) {
        repo.startAdbRestore(ref, paths, password)
    }

    fun mountInstalledApp(pkg: String, priv: Boolean) {
        viewModelScope.launch {
            repo.emitMessage(repo.mountInstalledApp(pkg, priv))
            refreshSystemTools()
        }
    }

    fun mountSideloadedApk(apkPath: String, splitsRaw: String, priv: Boolean, pkgName: String) {
        viewModelScope.launch {
            val splits = splitsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }
            repo.emitMessage(repo.mountSideloadedApk(apkPath, splits, priv, pkgName))
            refreshSystemTools()
        }
    }

    fun unmountApp(pkg: String) {
        viewModelScope.launch {
            repo.emitMessage(repo.unmountSystemApp(pkg))
            refreshSystemTools()
        }
    }

    fun runSysMountMaintenance(verb: String) {
        viewModelScope.launch {
            repo.emitMessage(repo.runSysMountMaintenance(verb))
            refreshSystemTools()
        }
    }

    // ---- Cloud, Rclone, Telegram, Migration ----

    fun refreshCloud() {
        viewModelScope.launch {
            val dests = repo.loadDestinations()
            val remotes = repo.loadRcloneRemotes()
            val tg = repo.checkTelegramSession()
            val tgBackups = if (tg.loggedIn) repo.listTelegramBackups() else emptyList()
            val binStatus = repo.loadCloudBinaryStatus()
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
        viewModelScope.launch {
            repo.emitMessage(repo.addDestination(dest, password))
            refreshCloud()
        }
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
            docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Cloud Folder" }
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
        viewModelScope.launch {
            val msg = repo.testDestination(id)
            repo.emitMessage(msg)
            _cloudState.update { st ->
                st.copy(destinations = st.destinations.map { if (it.id == id) it.copy(lastTestStatus = msg) else it })
            }
        }
    }

    fun deleteDestination(id: String) {
        viewModelScope.launch {
            if (repo.deleteDestination(id)) {
                repo.emitMessage("Deleted destination '$id'")
                refreshCloud()
            }
        }
    }

    fun addRcloneRemote(name: String, backend: String, params: Map<String, String>) {
        viewModelScope.launch {
            repo.emitMessage(repo.addRcloneRemote(name, backend, params, autoCreateDestination = true))
            _cloudState.update { it.copy(oauthTokenResult = "", oauthPendingUrl = "") }
            refreshCloud()
        }
    }

    fun fetchCloudBinaries() {
        repo.fetchCloudBinaries()
        if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
    }

    fun installGdriveCompanion() {
        viewModelScope.launch {
            repo.emitMessage(repo.installGdriveCompanion())
            refreshCloud()
        }
    }

    fun deleteRcloneRemote(name: String) {
        viewModelScope.launch {
            if (repo.deleteRcloneRemote(name)) {
                repo.emitMessage("Removed remote '$name'")
                refreshCloud()
            }
        }
    }

    fun startRcloneOAuth(backend: String) {
        viewModelScope.launch {
            repo.startRcloneOAuth(backend).onSuccess { url ->
                _cloudState.update { it.copy(oauthPendingUrl = url) }
                repo.emitMessage("Browser opened for $backend sign-in")
            }.onFailure {
                repo.emitMessage(it.message ?: "Sign-in failed")
            }
        }
    }

    fun pollRcloneOAuth() {
        viewModelScope.launch {
            val (done, token) = repo.pollRcloneOAuth()
            if (done) {
                _cloudState.update { it.copy(oauthTokenResult = token, oauthPendingUrl = "") }
                repo.emitMessage("Account signed in — tap Connect to finish!")
            } else {
                repo.emitMessage("Waiting for browser sign-in…")
            }
        }
    }

    fun cancelRcloneOAuth() {
        viewModelScope.launch {
            repo.cancelRcloneOAuth()
            _cloudState.update { it.copy(oauthPendingUrl = "") }
            repo.emitMessage("Cancelled browser sign-in")
        }
    }

    fun loadRcloneBackups(destId: String) {
        viewModelScope.launch {
            val list = repo.listRcloneBackups(destId)
            _cloudState.update { it.copy(activeRcloneDestId = destId, rcloneBackups = list) }
        }
    }

    fun pullRcloneBackup(destId: String, rref: String) = repo.pullRcloneBackup(destId, rref)

    fun deleteRcloneBackup(destId: String, rref: String) {
        viewModelScope.launch {
            if (repo.deleteRcloneBackup(destId, rref)) {
                repo.emitMessage("Deleted remote backup $rref")
                loadRcloneBackups(destId)
            }
        }
    }

    fun loadGdriveBackups(destId: String) {
        viewModelScope.launch {
            val list = repo.listGdriveBackups(destId)
            _cloudState.update { it.copy(activeGdriveDestId = destId, gdriveBackups = list) }
        }
    }

    fun pullGdriveBackup(entry: GdriveBackupEntry) = repo.pullGdriveBackup(entry)

    fun deleteGdriveBackup(entry: GdriveBackupEntry) {
        viewModelScope.launch {
            if (repo.deleteGdriveBackup(entry)) {
                repo.emitMessage("Deleted Drive backup ${entry.rref}")
                loadGdriveBackups(entry.destId)
            }
        }
    }

    fun detectTelegramChat(botToken: String) {
        viewModelScope.launch {
            repo.detectTelegramChat(botToken).onSuccess { (chatId, title) ->
                _cloudState.update {
                    it.copy(
                        telegram = it.telegram.copy(
                            detectedChatId = chatId,
                            detectedChatTitle = title
                        )
                    )
                }
                repo.emitMessage("Detected chat: $title ($chatId)")
            }.onFailure { err ->
                repo.emitMessage(err.message ?: "Could not detect Telegram chat")
            }
        }
    }

    fun connectTelegramBot(botToken: String, chatId: String) {
        viewModelScope.launch {
            repo.connectTelegramBot(botToken, chatId).onSuccess { session ->
                _cloudState.update { it.copy(telegram = session) }
                repo.emitMessage("Connected Telegram Cloud (${session.channelDisplay})")
                refreshCloud()
            }.onFailure { err ->
                repo.emitMessage(err.message ?: "Telegram connection failed")
            }
        }
    }

    fun logoutTelegram() {
        viewModelScope.launch {
            repo.telegramLogout()
            repo.emitMessage("Logged out of Telegram")
            refreshCloud()
        }
    }

    fun pullTelegramBackup(entry: TelegramBackupEntry) = repo.pullTelegramBackup(entry)

    fun deleteTelegramBackup(messageId: String) {
        viewModelScope.launch {
            if (repo.deleteTelegramBackup(messageId)) {
                repo.emitMessage("Deleted Telegram backup")
                refreshCloud()
            }
        }
    }

    fun updateImportConfig(source: ImportSourceType, path: String) {
        _cloudState.update { it.copy(importSource = source, importScanPath = path) }
    }

    fun scanImports() {
        viewModelScope.launch {
            val st = _cloudState.value
            _cloudState.update { it.copy(isScanningImport = true) }
            val candidates = repo.scanImportBackups(st.importSource, st.importScanPath)
            _cloudState.update { it.copy(isScanningImport = false, importCandidates = candidates) }
            repo.emitMessage("Found ${candidates.size} ${st.importSource.label} backup(s)")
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
        viewModelScope.launch {
            _cloudState.update { it.copy(isScanningImport = true, importSource = ImportSourceType.SWIFT_BACKUP) }
            val candidates = repo.scanSwiftSafTree(treeUri)
            _cloudState.update { it.copy(isScanningImport = false, importCandidates = candidates) }
            repo.emitMessage("Found ${candidates.size} Swift Backup item(s)")
        }
    }

    fun startImport(candidate: ImportCandidate, password: String, includeSsaid: Boolean) {
        repo.startImport(candidate, password, includeSsaid, _appsState.value.selectedUserId)
        _showOpProgressOverlay.value = true
    }

    // ---- Automate, Audit Log, Settings ----

    fun refreshAutomate() {
        viewModelScope.launch {
            val schedules = repo.loadSchedules()
            val logs = repo.loadAuditLog()
            val cfg = repo.loadConfig()
            val exports = repo.listConfigExports()
            val prov = repo.readProvenanceJson()
            val passStatus = repo.getPassphraseStatus()
            val verifier = repo.checkVerifierHealth()
            _automateState.update {
                it.copy(
                    schedules = schedules,
                    auditLogs = logs,
                    config = cfg,
                    globalPassSet = passStatus.globalSet,
                    verifierHealth = verifier,
                    configExports = exports,
                    provenanceJson = prov
                )
            }
        }
    }

    fun saveSchedule(job: ScheduleJob) {
        viewModelScope.launch {
            repo.emitMessage(repo.saveSchedule(job))
            refreshAutomate()
        }
    }

    fun deleteSchedule(id: String) {
        viewModelScope.launch {
            if (repo.deleteSchedule(id)) {
                repo.emitMessage("Deleted schedule")
                refreshAutomate()
            }
        }
    }

    fun runScheduleNow(job: ScheduleJob) {
        viewModelScope.launch {
            val msg = repo.runScheduleNow(job, uiPreferences.value.appTags)
            repo.emitMessage(msg)
            if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
            refreshAutomate()
        }
    }

    fun triggerSchedulerTick() {
        viewModelScope.launch {
            val msg = repo.runSchedulerTick()
            repo.emitMessage(msg)
            if (activeOps.value.any { !it.done }) _showOpProgressOverlay.value = true
            refreshAutomate()
        }
    }

    fun exportAuditReport() {
        viewModelScope.launch {
            repo.exportAuditLogFile().onSuccess { file ->
                _automateState.update { it.copy(exportedReportFile = file) }
                repo.emitMessage("Exported audit log to ${file.name}")
            }.onFailure {
                repo.emitMessage(it.message ?: "Log export failed")
            }
        }
    }

    fun clearAuditLogs() {
        viewModelScope.launch {
            if (repo.clearAuditLog()) {
                repo.emitMessage("Activity log cleared")
                refreshAutomate()
            } else {
                repo.emitMessage("Failed to clear log")
            }
        }
    }

    fun consumeExportedReportFile() {
        _automateState.update { it.copy(exportedReportFile = null) }
    }

    fun updateEngineConfig(transform: (AppEngineConfig) -> AppEngineConfig) {
        viewModelScope.launch {
            val updated = transform(_automateState.value.config)
            _automateState.update { it.copy(config = updated) }
            repo.saveConfig(updated)
            repo.emitMessage("Configuration saved")
        }
    }

    fun setGlobalPassphrase(passphrase: String) {
        viewModelScope.launch {
            val setNow = repo.setGlobalPassphrase(passphrase)
            val passStatus = repo.getPassphraseStatus()
            _automateState.update { it.copy(globalPassSet = passStatus.globalSet) }
            repo.emitMessage(
                if (passphrase.isBlank()) "Cleared global default password"
                else if (setNow) "Saved global default password"
                else "Could not save global password"
            )
        }
    }

    fun cleanVerifierHealth() {
        viewModelScope.launch {
            repo.emitMessage(repo.cleanVerifierHealth())
            refreshAutomate()
        }
    }

    fun checkModuleUpdate() {
        viewModelScope.launch {
            repo.checkModuleUpdate().onSuccess { info ->
                _automateState.update { it.copy(moduleUpdateInfo = info) }
                repo.emitMessage(
                    if (info.updateAvailable) "Update available: ${info.latestVersion}"
                    else "Engine is up to date (${info.currentVersion})"
                )
            }.onFailure {
                repo.emitMessage(it.message ?: "Update check failed")
            }
        }
    }

    fun resetEngineData(resetConfig: Boolean, resetBackups: Boolean) {
        viewModelScope.launch {
            repo.emitMessage(repo.resetEngineData(resetConfig, resetBackups))
            refreshAll()
        }
    }

    fun generateKeypair() {
        viewModelScope.launch {
            repo.emitMessage(repo.generateAgeKeypair())
            refreshAutomate()
        }
    }

    fun exportConfig(passphrase: String) {
        viewModelScope.launch {
            repo.emitMessage(repo.exportEncryptedConfig(passphrase))
            refreshAutomate()
        }
    }

    fun importConfig(ref: String, passphrase: String) {
        viewModelScope.launch {
            repo.emitMessage(repo.importEncryptedConfig(ref, passphrase))
            refreshAutomate()
            refreshCloud()
        }
    }

    fun runMaintenance(verb: String) {
        viewModelScope.launch {
            repo.emitMessage(repo.runMaintenanceVerb(verb))
            refreshAutomate()
        }
    }

    fun setThemePreference(theme: ThemePreference) {
        viewModelScope.launch { prefsRepo.setTheme(theme) }
    }

    fun setThemeStyle(style: AppThemeStyle) {
        viewModelScope.launch { prefsRepo.setThemeStyle(style) }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setDynamicColor(enabled) }
    }

    fun setAmoledBlack(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setAmoledBlack(enabled) }
    }

    fun setNotificationSounds(enabled: Boolean) {
        repo.setNotificationSoundsCached(enabled)
        viewModelScope.launch { prefsRepo.setNotificationSounds(enabled) }
    }

    fun completeOnboarding(accessMode: String) {
        viewModelScope.launch {
            prefsRepo.completeOnboarding(accessMode)
            refreshAll()
        }
    }

    fun setPreferredAccessMode(accessMode: String) {
        viewModelScope.launch {
            prefsRepo.completeOnboarding(accessMode)
            refreshAll()
        }
    }

    fun dismissSusfsHint() {
        viewModelScope.launch { prefsRepo.setSusfsHintDismissed(true) }
    }

    fun setAutoCloudUpload(enabled: Boolean) {
        viewModelScope.launch {
            prefsRepo.setAutoCloudUpload(enabled)
            repo.emitMessage(if (enabled) "New backups will auto-upload to cloud" else "Auto-upload paused")
        }
    }

    fun setAutoCloudWifiOnly(enabled: Boolean) {
        viewModelScope.launch { prefsRepo.setAutoCloudWifiOnly(enabled) }
    }

    fun saveBackupPreset(name: String, items: List<String>) {
        val cleanName = name.trim()
        if (cleanName.isBlank() || items.isEmpty()) return
        viewModelScope.launch {
            val curr = uiPreferences.value.backupPresets
            val next = curr + BackupPreset(
                id = "preset_${System.currentTimeMillis()}",
                name = cleanName,
                items = items.distinct()
            )
            prefsRepo.saveBackupPresets(next)
            repo.emitMessage("Saved backup preset '$cleanName'")
        }
    }

    fun deleteBackupPreset(id: String) {
        viewModelScope.launch {
            val next = uiPreferences.value.backupPresets.filterNot { it.id == id }
            prefsRepo.saveBackupPresets(next)
            repo.emitMessage("Removed backup preset")
        }
    }

    fun setAppTags(packageName: String, tagsRaw: String) {
        viewModelScope.launch {
            val parsed = tagsRaw.split(",").map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val curr = uiPreferences.value.appTags.toMutableMap()
            if (parsed.isEmpty()) curr.remove(packageName) else curr[packageName] = parsed
            prefsRepo.saveAppTags(curr)
            repo.emitMessage(if (parsed.isEmpty()) "Cleared app tags" else "Saved tags: ${parsed.joinToString(", ")}")
        }
    }

    fun selectAppsByTag(tag: String) {
        val pkgs = uiPreferences.value.appTags
            .filterValues { list -> list.any { it.equals(tag, ignoreCase = true) } }
            .keys
        if (pkgs.isEmpty()) {
            repo.emitMessage("No apps tagged #$tag")
            return
        }
        _appsState.update { st ->
            st.copy(
                filter = AppFilter.ALL,
                selectedPackages = pkgs.intersect(st.apps.map { it.packageName }.toSet())
            )
        }
        repo.emitMessage("Selected ${pkgs.size} app(s) tagged #$tag")
    }

    fun updateMessagesBackupSettings(
        includeMms: Boolean,
        includeRcs: Boolean,
        portableJson: Boolean,
        maxCount: Int,
        encrypt: Boolean
    ) {
        viewModelScope.launch {
            prefsRepo.updateMessagesBackupSettings(includeMms, includeRcs, portableJson, maxCount, encrypt)
        }
    }

    fun updateCallLogsBackupSettings(
        maxCount: Int,
        includeBlocked: Boolean,
        encrypt: Boolean
    ) {
        viewModelScope.launch {
            prefsRepo.updateCallLogsBackupSettings(maxCount, includeBlocked, encrypt)
        }
    }

    fun updateFolderBackupSettings(
        includeHidden: Boolean,
        skipCache: Boolean,
        preserveTimestamps: Boolean,
        encrypt: Boolean
    ) {
        viewModelScope.launch {
            prefsRepo.updateFolderBackupSettings(includeHidden, skipCache, preserveTimestamps, encrypt)
        }
    }
}
