package com.revbackup.core.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import com.revbackup.core.api.*
import com.revbackup.core.cloud.SwiftBackupImporter
import com.revbackup.core.cloud.TelegramCloudClient
import com.revbackup.core.cloud.WebDavCloudClient
import com.revbackup.core.installer.ApkBundleImporter
import com.revbackup.core.installer.LocalPackageInstaller
import com.revbackup.core.model.*
import com.revbackup.core.phonedata.RevPhoneDataEngine
import com.revbackup.core.crypto.RevVaultCrypto
import com.revbackup.core.daemon.RevDaemonClient
import com.revbackup.core.index.ScheduleNoticeEntity
import com.revbackup.core.privilege.PrivilegeManager
import kotlinx.coroutines.flow.Flow
import com.revbackup.core.privilege.RootShell
import com.revbackup.core.privilege.ShizukuBridge
import com.revbackup.core.system.RevSystemManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Default [RevEngine] implementation wired entirely inside `:revcore`.
 */
internal class RevEngineImpl(private val env: EngineEnvironment) : RevEngine, RevVaultFacade {

    private val store = RevVaultStore(env)
    private val browser = RevVaultBrowserEngine(store)
    private val inspector = RevAppInspectorEngine(store, browser)
    private val appEngine = RevAppBackupEngine(store, browser)
    private val privilegedAppEngine = RevPrivilegedAppEngine(store, appEngine)
    private val systemManager = RevSystemManager(env.appContext, store)
    private val installer = LocalPackageInstaller(env)
    private val phoneDataEngine = RevPhoneDataEngine(env.appContext, store)
    private val webDavClient = WebDavCloudClient(env.appContext)
    private val telegramClient = TelegramCloudClient(env.appContext)
    private val apkBundleImporter = ApkBundleImporter(env.appContext, installer)
    private val swiftImporter = SwiftBackupImporter(env.appContext, store, installer, phoneDataEngine)
    private val labsEngine = RevLabsToolsEngine(store)
    private val tracker = RevOperationTracker(
        env = env,
        isExtraLoggingEnabled = { store.isExtraLoggingEnabledSync() }
    ) { level, category, tag, message, detail ->
        store.indexRepository.logDiagnostic(level, category, tag, message, detail)
    }

    private val _overview = MutableStateFlow(EnvironmentOverview())
    override val overview: StateFlow<EnvironmentOverview> = _overview.asStateFlow()
    override val lastMessage: StateFlow<String?> = tracker.lastMessage
    override val lastFailedBatchApps: StateFlow<List<AppEntry>> = tracker.lastFailedBatchApps.asStateFlow()

    private val iconCache = ConcurrentHashMap<String, Bitmap>()
    private val isRooted: Boolean get() = _overview.value.isRooted

    private val cloudCoordinator = RevCloudCoordinator(
        store = store,
        systemManager = systemManager,
        webDavClient = webDavClient,
        telegramClient = telegramClient,
        swiftImporter = swiftImporter,
        tracker = tracker,
        isRootedProvider = { isRooted },
        onRefreshVault = { probeEnvironment(reattachOps = false) }
    )

    private val backupCoordinator = RevBackupRestoreCoordinator(
        env = env,
        store = store,
        browser = browser,
        inspector = inspector,
        appEngine = appEngine,
        privilegedAppEngine = privilegedAppEngine,
        phoneDataEngine = phoneDataEngine,
        systemManager = systemManager,
        installer = installer,
        cloudCoordinator = cloudCoordinator,
        tracker = tracker,
        isRootedProvider = { isRooted },
        onRefreshVault = { probeEnvironment(reattachOps = false) }
    )

    private val specialCoordinator = RevSpecialAndPathCoordinator(
        env = env,
        store = store,
        browser = browser,
        phoneDataEngine = phoneDataEngine,
        systemManager = systemManager,
        cloudCoordinator = cloudCoordinator,
        tracker = tracker,
        isRootedProvider = { isRooted },
        onRefreshVault = { probeEnvironment(reattachOps = false) }
    )

    private val systemCoordinator = RevSystemCoordinator(
        store = store,
        browser = browser,
        appEngine = appEngine,
        systemManager = systemManager,
        labsEngine = labsEngine,
        backupCoordinator = backupCoordinator,
        tracker = tracker,
        loadAppsProvider = { uid -> listAppsInternal(uid) },
        isRootedProvider = { isRooted },
        onRefreshVault = { probeEnvironment(reattachOps = false) }
    )

    private val scheduleRunner = RevScheduleRunner(
        env = env,
        store = store,
        browser = browser,
        appEngine = appEngine,
        phoneDataEngine = phoneDataEngine,
        systemManager = systemManager,
        cloudCoordinator = cloudCoordinator,
        backupCoordinator = backupCoordinator,
        specialCoordinator = specialCoordinator,
        tracker = tracker,
        loadAppsProvider = { uid -> listAppsInternal(uid) },
        isRootedProvider = { isRooted }
    )

    override val vault: RevVaultFacade get() = this
    override val cloud: RevCloudFacade get() = cloudCoordinator
    override val system: RevSystemFacade get() = systemCoordinator
    override val schedules: RevScheduleFacade get() = scheduleRunner

    override fun observeProgress(): StateFlow<List<OperationProgress>> = tracker.activeOps

    override suspend fun capabilities(): RevResult<EngineCapabilities> = RevResult.catching {
        val prefs = runCatching { env.readHostPrefs() }.getOrNull()
        if (prefs != null) PrivilegeManager.setPreferredMode(prefs.preferredAccessMode)
        val state = PrivilegeManager.resolveState(env.appContext, forceRefresh = false, verifyDaemonPing = false)
        val shizuku = state.shizukuStatus
        val provider = PrivilegeManager.providerForState(env.appContext, state)
        EngineCapabilities(
            privilegeMode = state.activeMode,
            isRooted = state.isRootActive,
            shizukuReady = shizuku.running && shizuku.permissionGranted,
            capabilities = provider.capabilities(),
            rootBackendName = state.rootBackend.displayName
        )
    }

    override suspend fun probeEnvironment(reattachOps: Boolean): RevResult<EnvironmentOverview> = RevResult.catching {
        withContext(Dispatchers.IO) {
            val prefs = runCatching { env.readHostPrefs() }.getOrNull()
            if (prefs != null) PrivilegeManager.setPreferredMode(prefs.preferredAccessMode)
            val privState = PrivilegeManager.resolveState(
                env.appContext,
                forceRefresh = reattachOps,
                verifyDaemonPing = reattachOps
            )
            val backend = privState.rootBackend
            val rooted = privState.isRootActive
            val tools = RootShell.discoverTools(rooted, forceRefresh = false)
            if (reattachOps && tracker.runningJobs.isEmpty()) {
                runCatching { store.unifiedStore.cleanupIncompleteBackups() }
            }
            val backups = browser.listLocalBackups()
            val pathBackups = browser.listPathBackups()
            val specialBackups = runCatching { phoneDataEngine.listSpecialBackupsLocal() }.getOrDefault(emptyList())
            val schedules = store.readSchedules()
            val (freeBytes, totalBytes) = store.getStorageStats()
            // Fast O(N) indexed size calculation instead of recursive stat() of every file in the vault
            val indexedBytes = backups.sumOf { it.sizeBytes.coerceAtLeast(0L) } +
                pathBackups.sumOf { it.sizeBytes.coerceAtLeast(0L) } +
                specialBackups.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val usedBytes = if (indexedBytes > 0L || (backups.isEmpty() && pathBackups.isEmpty() && specialBackups.isEmpty())) {
                indexedBytes
            } else {
                store.allBackupRoots().sumOf { store.calculateDirectorySize(it) }
            }
            val prevUsers = _overview.value.users
            val users = when {
                !rooted -> listOf(AndroidUser(0, "Owner (User 0)"))
                !reattachOps && prevUsers.isNotEmpty() -> prevUsers
                else -> systemManager.listUsers()
            }
            val cfg = store.readConfig()

            val result = EnvironmentOverview(
                rootBackend = backend,
                isRooted = rooted,
                rootBinaryDenied = privState.rootBinaryDenied,
                rootBinaryPath = privState.resolvedSuPath,
                engineVersion = "RevCore 2.0.0",
                abi = RootShell.primaryAbi(),
                appsWithBackups = backups.map { it.packageName }.distinct().size,
                backupInstances = backups.size,
                pathBackupsCount = pathBackups.size,
                scheduledJobsCount = schedules.count { it.enabled },
                backupsSizeBytes = usedBytes,
                freeStorageBytes = freeBytes,
                totalStorageBytes = totalBytes,
                backupsDirectory = cfg.backupsDir.ifBlank { store.backupsRoot.absolutePath },
                engineDirectory = store.stateDir.absolutePath,
                tools = tools,
                users = users,
                hasVdModuleInstalled = rooted && File("/data/adb/modules/revbackup").exists(),
                hasAllFilesAccess = store.hasAllFilesAccess(),
                kdfAlgorithm = RevVaultCrypto.activeKdfAlgorithm().label
            )
            _overview.value = result
            result
        }
    }

    private suspend fun listAppsInternal(userId: Int): Pair<List<AppEntry>, List<BackupRecord>> = withContext(Dispatchers.IO) {
        val cfg = store.readConfig()
        val backups = browser.listLocalBackups()
        val backupCounts = backups.groupBy { it.packageName }.mapValues { (_, list) ->
            list.size to list.maxByOrNull { it.createdAt }?.createdAt
        }
        val cachedByPkg = runCatching { store.indexRepository.getCachedApps(userId).associateBy { it.packageName } }.getOrDefault(emptyMap())
        val installed = if (userId == 0) {
            inspector.listInstalledApps(cfg.excludedPackages, backupCounts, cachedByPkg)
        } else {
            inspector.listInstalledAppsForUser(userId, cfg.excludedPackages, backupCounts)
        }
        val installedPkgs = installed.map { it.packageName }.toSet()
        val uninstalledFromBackups = backups
            .filter { it.packageName !in installedPkgs }
            .groupBy { it.packageName }
            .map { (pkg, recs) ->
                val latest = recs.maxByOrNull { it.createdAt }!!
                AppEntry(
                    packageName = pkg,
                    label = latest.label.ifBlank { pkg },
                    versionName = latest.versionName,
                    versionCode = latest.versionCode,
                    isSystem = false,
                    isSplitApk = false,
                    isInstalled = false,
                    apkSizeBytes = latest.sizeBytes,
                    backupCount = recs.size,
                    latestBackupAt = latest.createdAt,
                    excluded = cfg.excludedPackages.contains(pkg),
                    userId = userId
                )
            }
        val combined = (installed + uninstalledFromBackups).sortedBy { it.label.lowercase() }
        runCatching { store.indexRepository.syncApps(userId, combined) }
        combined to backups
    }

    override suspend fun listApps(userId: Int): RevResult<Pair<List<AppEntry>, List<BackupRecord>>> =
        RevResult.catching { listAppsInternal(userId) }

    override suspend fun loadCachedApps(userId: Int): RevResult<Pair<List<AppEntry>, List<BackupRecord>>> =
        RevResult.catching {
            withContext(Dispatchers.IO) {
                val cachedApps = store.indexRepository.getCachedApps(userId)
                val cachedBackups = store.indexRepository.getCachedSnapshots()
                cachedApps to cachedBackups
            }
        }

    override suspend fun plan(request: BackupPlanRequest): RevResult<BackupPlan> = RevResult.catching {
        val state = PrivilegeManager.resolveState(env.appContext, forceRefresh = false, verifyDaemonPing = false)
        val provider = PrivilegeManager.providerForState(env.appContext, state)
        BackupPlanner.planAppBackup(request.app, request.requestedItems, provider, request.latestBackup)
    }

    override suspend fun startBackup(request: EngineBackupRequest): RevResult<String> = RevResult.catching {
        when (request) {
            is EngineBackupRequest.SingleApp ->
                backupCoordinator.startAppBackup(request.app, request.request, request.autoCloudUpload, request.autoCloudWifiOnly)
            is EngineBackupRequest.BatchApps ->
                backupCoordinator.startBatchBackup(request.apps, request.template, request.autoCloudUpload, request.autoCloudWifiOnly)
            is EngineBackupRequest.SpecialPhoneData ->
                specialCoordinator.startSpecialBackup(request.categories, request.password, request.destId, request.wallpaperPickUri, request.portableJson)
            is EngineBackupRequest.LocalPath ->
                specialCoordinator.startPathBackup(request.sourcePath, request.compression, request.password, request.destId, request.mode, request.dryRun)
            is EngineBackupRequest.SafTree ->
                specialCoordinator.startSafPathBackup(request.treeUri, request.password, request.destId)
            is EngineBackupRequest.AdbTree ->
                specialCoordinator.startAdbBackup(request.paths, request.compression, request.encrypt, request.password)
        }
    }

    override suspend fun startRestore(request: EngineRestoreRequest): RevResult<String> = RevResult.catching {
        when (request) {
            is EngineRestoreRequest.SingleApp -> backupCoordinator.startAppRestore(request.request)
            is EngineRestoreRequest.BatchApps ->
                backupCoordinator.startBatchRestore(
                    request.backups, request.items, request.password,
                    request.userId, request.includeSsaid, request.includeNetpolicy, request.deepSpoof,
                    request.allowDowngrade, request.inPlaceDowngrade, request.includeMagiskDenyList,
                    request.ssaidPackages
                )
            is EngineRestoreRequest.SpecialPhoneData ->
                specialCoordinator.startSpecialRestore(request.ref, request.categories, request.password)
            is EngineRestoreRequest.LocalPath ->
                specialCoordinator.startPathRestore(request.ref, request.password, request.customTargetPath, request.strategy)
            is EngineRestoreRequest.SafTree ->
                specialCoordinator.startSafPathRestore(request.ref, request.targetTreeUri, request.password, request.strategy)
            is EngineRestoreRequest.AdbTree ->
                specialCoordinator.startAdbRestore(request.ref, request.paths, request.password)
            is EngineRestoreRequest.ExternalImport ->
                cloudCoordinator.startImport(request.candidate, request.password, request.includeSsaid, request.userId)
        }
    }

    override suspend fun verify(packageName: String?): RevResult<String> = RevResult.catching {
        if (packageName.isNullOrBlank()) {
            backupCoordinator.startVerifyAllBackups()
        } else {
            val latest = browser.listLocalBackups(packageName).firstOrNull()
                ?: return RevResult.Err(RevError.NotFound("No backup found for $packageName"))
            backupCoordinator.startAppRestore(
                RestoreRequest(ref = latest.ref, packageName = packageName, testOnly = true)
            )
        }
    }

    override suspend fun cancel(opId: String?): RevResult<Unit> = RevResult.catching {
        if (opId.isNullOrBlank()) tracker.cancelAllOperations()
        else tracker.cancelOperation(opId)
    }

    override fun dismissCompletedOp(opId: String) = tracker.dismissCompletedOp(opId)
    override fun retryLastFailedBatch() = backupCoordinator.retryLastFailedBatch()
    override fun emitMessage(message: String) = tracker.emitMessage(message)
    override fun clearMessage() = tracker.clearMessage()
    override fun setNotificationSoundsCached(enabled: Boolean) { tracker.notificationSoundsEnabled = enabled }
    override suspend fun awaitRunningOperations(timeoutMs: Long) = tracker.awaitRunningOperations(timeoutMs)

    override fun getCachedAppIcon(packageName: String): Bitmap? = iconCache[packageName]

    override fun getAppIcon(packageName: String): Bitmap? {
        iconCache[packageName]?.let { return it }
        return runCatching {
            val d = env.packageManager.getApplicationIcon(packageName)
            val bmp = if (d is BitmapDrawable && d.bitmap != null) {
                d.bitmap
            } else {
                val w = d.intrinsicWidth.coerceIn(48, 128)
                val h = d.intrinsicHeight.coerceIn(48, 128)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                    val c = Canvas(b)
                    d.setBounds(0, 0, c.width, c.height)
                    d.draw(c)
                }
            }
            iconCache[packageName] = bmp
            bmp
        }.getOrNull()
    }

    override suspend fun loadBackupIconBitmap(ref: String): Bitmap? = withContext(Dispatchers.IO) {
        val f = File(ref, "icon.png")
        if (f.exists() && f.isFile) runCatching { BitmapFactory.decodeFile(f.absolutePath) }.getOrNull() else null
    }

    // ---- RevVaultFacade implementation ----

    override suspend fun loadBackups(packageFilter: String?): RevResult<List<BackupRecord>> =
        RevResult.catching { browser.listLocalBackups(packageFilter) }

    override suspend fun estimateAppSizes(app: AppEntry): RevResult<AppSizeBreakdown> =
        RevResult.catching { inspector.estimateAppBackupSizes(app, isRooted) }

    override suspend fun loadBackupDetailInfo(ref: String, passphrase: String): RevResult<BackupDetailInfo> =
        RevResult.catching {
            browser.getLocalBackupDetailInfo(ref, passphrase)
                ?: return RevResult.Err(RevError.NotFound("Backup manifest not found for $ref"))
        }

    override suspend fun setBackupNote(ref: String, note: String, tags: List<String>): RevResult<Boolean> =
        RevResult.catching { browser.updateBackupNote(ref, note, tags) }

    override fun observeCachedBackups(): Flow<List<BackupRecord>> = store.indexRepository.snapshotsFlow

    override fun observeScheduleNotices(): Flow<List<ScheduleNoticeEntity>> = store.indexRepository.noticesFlow

    override suspend fun setBackupPinned(ref: String, pinned: Boolean): RevResult<Boolean> =
        RevResult.catching { browser.setBackupPinned(ref, pinned) }

    override suspend fun setBackupLocked(ref: String, locked: Boolean): RevResult<Boolean> =
        RevResult.catching { browser.setBackupLocked(ref, locked) }

    override suspend fun deleteBackup(ref: String): RevResult<Boolean> = RevResult.catching {
        val ok = appEngine.deleteBackup(ref)
        if (ok) probeEnvironment(reattachOps = false)
        ok
    }

    override suspend fun prunePackage(packageName: String, keep: Int): RevResult<String> = RevResult.catching {
        val deleted = appEngine.prunePackageBackups(packageName, keep)
        probeEnvironment(reattachOps = false)
        if (deleted > 0) "Pruned $deleted old backup(s) for $packageName (kept $keep)"
        else "Nothing to prune for $packageName"
    }

    override suspend fun exportBackupBundle(ref: String): RevResult<File> =
        browser.exportAppBackupBundle(ref).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_EXPORT")) }
        )

    override suspend fun exportDirectoryForShare(ref: String, prefix: String): RevResult<File> =
        browser.exportDirectoryAsZip(ref, prefix).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_EXPORT")) }
        )

    override suspend fun getPassphraseStatus(packageName: String): RevResult<PassphraseStatus> =
        RevResult.catching { store.getLocalPassphraseStatus(packageName) }

    override suspend fun setGlobalPassphrase(password: String): RevResult<Boolean> =
        RevResult.catching { store.setLocalGlobalPassphrase(password) }

    override suspend fun setAppPassphrase(packageName: String, password: String): RevResult<Boolean> =
        RevResult.catching { store.setLocalAppPassphrase(packageName, password) }

    override suspend fun loadSpecialCategories(): RevResult<List<SpecialCategoryInfo>> = RevResult.catching {
        val counts = phoneDataEngine.loadLivePhoneDataCounts()
        val wifiCount = if (isRooted) phoneDataEngine.loadRootWifiNetworks().size else null
        listOf(
            SpecialCategoryInfo("contacts", "Contacts", "Names, phone numbers, emails & notes", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["contacts"]),
            SpecialCategoryInfo("messages", "Messages (SMS)", if (isRooted) "SMS & MMS conversations" else "Export text messages cleanly without root", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["messages"]),
            SpecialCategoryInfo("call_logs", "Call History", "Incoming, outgoing & missed calls", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["call_logs"]),
            SpecialCategoryInfo("calendar", "Calendar Events", "On-device calendars and events", true, supportsPortableJson = true, rebootRequiredOnRestore = false, itemCount = counts["calendar"]),
            SpecialCategoryInfo("wallpaper", "Wallpapers", "Save or apply Home & Lock wallpapers", true),
            SpecialCategoryInfo("wifi", "Saved Wi-Fi Networks", "Saved Wi-Fi names and passwords", isRooted, rebootRequiredOnRestore = true, itemCount = wifiCount),
            SpecialCategoryInfo("rcs", "RCS Chats (Google Messages)", "Google Messages RCS chat database", isRooted, supportsPortableJson = true, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("bluetooth", "Bluetooth Devices", "Paired headphones, watches, and car kits", isRooted, rebootRequiredOnRestore = true),
            SpecialCategoryInfo("dns", "Private DNS", "Saved Private DNS hostname setting", isRooted),
            SpecialCategoryInfo("system_settings", "Device System Settings", "Advanced: replaces phone-wide settings on restore", isRooted, destructiveOptIn = true, rebootRequiredOnRestore = true)
        )
    }

    override suspend fun loadSpecialBackups(): RevResult<List<SpecialBackupRecord>> =
        RevResult.catching { phoneDataEngine.listSpecialBackupsLocal() }

    override suspend fun loadWallpaperPreview(): RevResult<Bitmap?> =
        RevResult.catching { phoneDataEngine.loadWallpaperPreviewBitmap() }

    override suspend fun loadMessagePreviews(limit: Int): RevResult<List<MessagePreviewItem>> =
        RevResult.catching { phoneDataEngine.loadMessagePreviews(limit) }

    override suspend fun loadCallLogPreviews(limit: Int): RevResult<List<CallLogPreviewItem>> =
        RevResult.catching { phoneDataEngine.loadCallLogPreviews(limit) }

    override suspend fun loadRootWifiNetworks(): RevResult<List<WifiNetworkEntry>> =
        RevResult.catching { if (isRooted) phoneDataEngine.loadRootWifiNetworks() else emptyList() }

    override fun isDefaultSmsApp(): Boolean = phoneDataEngine.isDefaultSmsApp()

    override suspend fun loadVolumes(): RevResult<List<StorageVolumeInfo>> =
        RevResult.catching { browser.listLocalVolumes() }

    override suspend fun listDirectory(path: String, includeHidden: Boolean): RevResult<Pair<String?, List<DirectoryEntry>>> =
        RevResult.catching { browser.listLocalDirectory(path, includeHidden) }

    override suspend fun makeDirectory(parentPath: String, name: String): RevResult<String> = RevResult.catching {
        val dir = File(parentPath, name.trim())
        if (dir.exists() || dir.mkdirs()) dir.absolutePath
        else return RevResult.Err(RevError.IoError("Could not create folder $name"))
    }

    override suspend fun loadPathBackups(): RevResult<List<PathBackupRecord>> =
        RevResult.catching { browser.listPathBackups() }

    override suspend fun listFolderItems(): RevResult<List<com.revbackup.core.store.FolderItemSetup>> =
        RevResult.catching { store.unifiedStore.listFolderItems() }

    override suspend fun detectChangedPackages(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        checkDataDirs: Boolean
    ): RevResult<Set<String>> = RevResult.catching {
        withContext(Dispatchers.IO) {
            val latestByPkg = backups.groupBy { it.packageName }
                .mapValues { (_, list) -> list.maxByOrNull { it.createdAt } }
            val changed = LinkedHashSet<String>()
            val deepDataCandidates = ArrayList<Triple<String, String, String>>()

            for (app in apps) {
                if (!app.isInstalled || app.excluded) continue
                val latest = latestByPkg[app.packageName] ?: continue
                if (app.versionCode > latest.versionCode && latest.versionCode > 0L) {
                    changed.add(app.packageName)
                    continue
                }
                val latestMs = com.revbackup.core.store.UnifiedManifestCodec.parseIsoToMs(latest.createdAt)
                if (latestMs > 0L) {
                    val apkMtime = File(app.sourceDir).takeIf { it.exists() }?.lastModified() ?: 0L
                    if (apkMtime > latestMs) {
                        changed.add(app.packageName)
                        continue
                    }
                    val splitUpdated = app.splitSourceDirs.any { sp ->
                        File(sp).takeIf(File::exists)?.lastModified()?.let { m -> m > latestMs } == true
                    }
                    if (splitUpdated) {
                        changed.add(app.packageName)
                        continue
                    }
                }
                if (checkDataDirs && isRooted) {
                    val marker = File(
                        store.unifiedStore.scopeRoot(com.revbackup.core.store.BackupKind.APP, app.packageName),
                        ".scan_marker"
                    )
                    if (!marker.exists()) {
                        changed.add(app.packageName)
                    } else {
                        deepDataCandidates.add(
                            Triple(app.packageName, "/data/user/${app.userId}/${app.packageName}", marker.absolutePath)
                        )
                    }
                }
            }

            if (deepDataCandidates.isNotEmpty()) {
                changed.addAll(RootShell.detectChangedDataDirsBatch(deepDataCandidates))
            }
            changed
        }
    }

    override suspend fun runBackupHealthScan(
        apps: List<AppEntry>,
        backups: List<BackupRecord>,
        destinations: List<DestinationConfig>,
        shizukuStatus: ShizukuStatus
    ): RevResult<BackupHealthReport> = RevResult.catching {
        BackupHealthScanner.scan(
            context = env.appContext,
            overview = _overview.value,
            shizukuStatus = shizukuStatus,
            apps = apps,
            backups = backups,
            destinations = destinations,
            installer = installer,
            store = store,
            inspector = inspector
        )
    }

    override fun buildShareableHealthReport(report: BackupHealthReport): String =
        BackupHealthScanner.buildShareableReport(report, store.backupsRoot.absolutePath)

    override suspend fun bulkDeleteBackups(options: BulkDeleteOptions): RevResult<BulkDeleteResult> =
        RevResult.catching {
            val res = com.revbackup.core.store.RevMultipleBackupEngine.bulkDeleteBackups(store.unifiedStore, options)
            if (res.deletedCount > 0) {
                store.appendAudit(
                    op = "bulk-delete",
                    target = "${res.deletedCount} snapshot(s)",
                    status = "ok",
                    detail = "Freed ${RevVaultStore.formatBytes(res.freedBytes)} (kept ${res.keptLatestCount} latest, ${res.skippedProtectedCount} protected)",
                    code = "ERR_NONE"
                )
                probeEnvironment(reattachOps = false)
            }
            res
        }

    override suspend fun readOldPasswords(): RevResult<List<String>> = RevResult.catching {
        store.readOldPasswords()
    }

    override suspend fun addOldPassword(password: String): RevResult<List<String>> = RevResult.catching {
        store.addOldPassword(password)
    }

    override suspend fun removeOldPassword(index: Int): RevResult<List<String>> = RevResult.catching {
        store.removeOldPassword(index)
    }

    override suspend fun clearOldPasswords(): RevResult<Boolean> = RevResult.catching {
        store.clearOldPasswords()
    }

    override suspend fun installApkBundleUri(uri: Uri): RevResult<String> = RevResult.catching {
        val opid = "apkimp-${UUID.randomUUID().toString().take(8)}"
        val title = "Install APK Bundle"
        tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "apk-install", percent = 10, phase = "reading"))
        tracker.notifyForegroundStart(title)
        tracker.scope.launch {
            val res = apkBundleImporter.installFromUri(uri) { pct, phase, item ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "apk-install", percent = pct, phase = phase, item = item))
            }
            res.onSuccess { msg ->
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "apk-install", percent = 100, phase = "committed", done = true, ok = true, summaryDetail = msg))
                tracker.emitMessage(msg)
            }.onFailure { err ->
                val friendly = FriendlyErrorTranslator.humanize("ERR_INSTALL", err.message.orEmpty())
                tracker.upsertOp(OperationProgress(opid = opid, title = title, type = "apk-install", percent = 100, phase = "failed", done = true, ok = false, errorMessage = friendly))
                tracker.emitMessage(friendly)
            }
            tracker.notifyForegroundStopIfIdle()
        }
        opid
    }

    override suspend fun saveImportedApkBundle(uri: Uri): RevResult<SavedApkEntry> =
        labsEngine.saveImportedApkBundle(uri).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_SAVE_APK")) }
        )

    override suspend fun listSavedApks(): RevResult<List<SavedApkEntry>> =
        RevResult.catching { labsEngine.listSavedApks() }

    override suspend fun deleteSavedApk(absolutePath: String): RevResult<Boolean> =
        RevResult.catching { labsEngine.deleteSavedApk(absolutePath) }

    override suspend fun loadOfflineMessagesFromBackup(
        backupRef: String,
        passphrase: String
    ): RevResult<Pair<List<OfflineConversationSummary>, Map<String, List<OfflineChatMessage>>>> =
        labsEngine.loadOfflineMessagesFromBackup(backupRef, passphrase).fold(
            onSuccess = { RevResult.Ok(it) },
            onFailure = { RevResult.Err(RevError.fromThrowable(it, "ERR_OFFLINE_MSG")) }
        )
}

