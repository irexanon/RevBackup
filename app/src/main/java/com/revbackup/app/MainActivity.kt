package com.revbackup.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.revbackup.app.ui.components.ActiveOperationsBanner
import com.revbackup.app.ui.components.FloatingNavTab
import com.revbackup.app.ui.components.FloatingPillBottomBar
import com.revbackup.app.ui.screens.*
import com.revbackup.app.ui.theme.ThemePreference
import com.revbackup.app.ui.theme.RevBackupTheme
import com.revbackup.app.ui.viewmodel.AppFilter
import com.revbackup.app.ui.viewmodel.AppsScreenMode
import com.revbackup.app.ui.viewmodel.RevBackupViewModel

private enum class ActiveSubScreen {
    APPS,
    APPS_QUICK_ACTIONS,
    GLOBAL_SEARCH,
    SPECIAL,
    PATHS,
    ADB,
    SYS_MOUNT,
    MIGRATE,
    ACTIVITY_LOG,
    TELEGRAM,
    STORAGE_LOCATION,
    UPDATES_ABOUT
}

private enum class ShellLayer {
    MAIN_TABS,
    SUB_SCREEN,
    APP_DETAIL,
    OP_PROGRESS
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        setContent {
            val vm: RevBackupViewModel = viewModel()
            val uiPrefs by vm.uiPreferences.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val useDark = when (uiPrefs.theme) {
                ThemePreference.DARK -> true
                ThemePreference.LIGHT -> false
                ThemePreference.SYSTEM -> systemDark
            }

            DisposableEffect(useDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                )
                onDispose {}
            }

            RevBackupTheme(
                themePreference = uiPrefs.theme,
                themeStyle = uiPrefs.themeStyle,
                dynamicColor = uiPrefs.dynamicColor,
                amoledBlack = uiPrefs.amoledBlack
            ) {
                RevBackupAppShell(vm = vm)
            }
        }
    }
}

@Composable
private fun RevBackupAppShell(vm: RevBackupViewModel) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val overview by vm.overview.collectAsStateWithLifecycle()
    val activeOps by vm.activeOps.collectAsStateWithLifecycle()
    val showOpOverlay by vm.showOpProgressOverlay.collectAsStateWithLifecycle()
    val snackbarMsg by vm.snackbarMessage.collectAsStateWithLifecycle()
    val appsState by vm.appsState.collectAsStateWithLifecycle()
    val systemState by vm.systemState.collectAsStateWithLifecycle()
    val cloudState by vm.cloudState.collectAsStateWithLifecycle()
    val automateState by vm.automateState.collectAsStateWithLifecycle()
    val uiPrefs by vm.uiPreferences.collectAsStateWithLifecycle()
    val shareableBackupFile by vm.shareableBackupFile.collectAsStateWithLifecycle()
    val lastFailedBatchApps by vm.lastFailedBatchApps.collectAsStateWithLifecycle()
    val shizukuStatus by vm.shizukuStatus.collectAsStateWithLifecycle()
    val healthReport by vm.healthReport.collectAsStateWithLifecycle()
    val isScanningHealth by vm.isScanningHealth.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    // Navigation state is saveable so returning from a system settings screen (battery,
    // all-files, notifications) or an activity recreation does not replay the splash or
    // reset onboarding / tab / sub-screen.
    var showSplash by rememberSaveable { mutableStateOf(true) }
    var onboardingStep by rememberSaveable { mutableIntStateOf(0) }
    var currentTab by rememberSaveable { mutableIntStateOf(0) }
    var activeSubScreen by rememberSaveable { mutableStateOf<ActiveSubScreen?>(null) }
    var specialFocus by rememberSaveable { mutableStateOf(SpecialFocusPreset.ALL) }
    var toolInitialTab by rememberSaveable { mutableIntStateOf(0) }
    // Keeps scroll positions / per-screen rememberSaveable state alive while a screen is
    // off-composition (e.g. Settings -> sub page -> back).
    val saveableHolder = rememberSaveableStateHolder()
    // Remember the last real sub-screen so the exiting layer keeps saving under its own key
    // while the transition animates (activeSubScreen is already null by then).
    var lastSubScreen by remember { mutableStateOf(ActiveSubScreen.APPS) }
    activeSubScreen?.let { if (lastSubScreen != it) lastSubScreen = it }
    var lastPausedMs by remember { mutableLongStateOf(0L) }

    fun handleHomeDestination(dest: HomeDestination) {
        when (dest) {
            HomeDestination.APPS -> {
                vm.updateAppFilter(AppFilter.USER)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.APPS_QUICK_ACTIONS -> {
                activeSubScreen = ActiveSubScreen.APPS_QUICK_ACTIONS
            }
            HomeDestination.APPS_SEARCH -> {
                vm.updateAppFilter(AppFilter.USER)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = true)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.APPS_UPDATED -> {
                vm.updateAppFilter(AppFilter.UPDATED)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.APPS_UNBACKED -> {
                vm.updateAppFilter(AppFilter.NOT_BACKED_UP)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.APPS_NOT_INSTALLED -> {
                vm.updateAppFilter(AppFilter.NOT_INSTALLED)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.GLOBAL_SEARCH -> {
                activeSubScreen = ActiveSubScreen.GLOBAL_SEARCH
            }
            HomeDestination.BACKUP_ALL_APPS -> {
                vm.enterAppsMode(AppsScreenMode.BACKUP_ALL_APPS)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.RESTORE_ALL_DEVICE -> {
                vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                activeSubScreen = ActiveSubScreen.APPS
            }
            HomeDestination.RESTORE_ALL_CLOUD, HomeDestination.CLOUD -> {
                activeSubScreen = null
                currentTab = 1
            }
            HomeDestination.SPECIAL_MESSAGES -> {
                specialFocus = SpecialFocusPreset.MESSAGES
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.SPECIAL_CONTACTS -> {
                specialFocus = SpecialFocusPreset.CONTACTS
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.SPECIAL_CALENDAR -> {
                specialFocus = SpecialFocusPreset.CALENDAR
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.SPECIAL_WALLPAPER -> {
                specialFocus = SpecialFocusPreset.WALLPAPERS
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.SPECIAL_WIFI -> {
                specialFocus = SpecialFocusPreset.WIFI
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.SPECIAL_DEVICE_BT -> {
                specialFocus = SpecialFocusPreset.DEVICE_BT
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.RESTORE_MESSAGES -> {
                specialFocus = SpecialFocusPreset.MESSAGES
                toolInitialTab = 1
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.RESTORE_CONTACTS -> {
                specialFocus = SpecialFocusPreset.CONTACTS
                toolInitialTab = 1
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.RESTORE_WALLPAPER -> {
                specialFocus = SpecialFocusPreset.WALLPAPERS
                toolInitialTab = 1
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.RESTORE_WIFI -> {
                specialFocus = SpecialFocusPreset.WIFI
                toolInitialTab = 1
                activeSubScreen = ActiveSubScreen.SPECIAL
            }
            HomeDestination.PATHS -> {
                toolInitialTab = 0
                activeSubScreen = ActiveSubScreen.PATHS
            }
            HomeDestination.RESTORE_FOLDERS -> {
                toolInitialTab = 1
                activeSubScreen = ActiveSubScreen.PATHS
            }
            HomeDestination.ADB_TREE -> activeSubScreen = ActiveSubScreen.ADB
            HomeDestination.SYS_MOUNT -> activeSubScreen = ActiveSubScreen.SYS_MOUNT
            HomeDestination.MIGRATE -> activeSubScreen = ActiveSubScreen.MIGRATE
            HomeDestination.STORAGE_LOCATION -> activeSubScreen = ActiveSubScreen.STORAGE_LOCATION
            HomeDestination.ACTIVITY_LOG -> activeSubScreen = ActiveSubScreen.ACTIVITY_LOG
            HomeDestination.SETTINGS -> {
                activeSubScreen = null
                currentTab = 3
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> lastPausedMs = System.currentTimeMillis()
                Lifecycle.Event.ON_RESUME -> {
                    val elapsed = System.currentTimeMillis() - lastPausedMs
                    if (lastPausedMs > 0L && elapsed > 1200L) {
                        vm.refreshAll()
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BackHandler(enabled = activeSubScreen != null || appsState.inspectedApp != null || currentTab != 0) {
        when {
            appsState.inspectedApp != null -> vm.inspectApp(null)
            activeSubScreen != null -> activeSubScreen = null
            currentTab != 0 -> currentTab = 0
        }
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* graceful handling */ }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(snackbarMsg) {
        snackbarMsg?.let { msg ->
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
            vm.clearMessage()
        }
    }

    LaunchedEffect(automateState.exportedReportFile) {
        val file = automateState.exportedReportFile ?: return@LaunchedEffect
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share RevBackup Report"))
        }
        vm.consumeExportedReportFile()
    }

    LaunchedEffect(shareableBackupFile) {
        val file = shareableBackupFile ?: return@LaunchedEffect
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Share Backup Bundle"))
        }
        vm.consumeShareableBackupFile()
    }

    LaunchedEffect(overview.isRooted) {
        if (!overview.isRooted) {
            if (activeSubScreen in setOf(ActiveSubScreen.ADB, ActiveSubScreen.SYS_MOUNT)) {
                activeSubScreen = null
            }
        }
    }

    val tabs = remember {
        listOf(
            FloatingNavTab(0, "Backups", Icons.Rounded.Home, Icons.Outlined.Home, "nav_home"),
            FloatingNavTab(1, "Cloud", Icons.Rounded.Cloud, Icons.Outlined.CloudQueue, "nav_cloud"),
            FloatingNavTab(2, "Schedules", Icons.Rounded.Schedule, Icons.Outlined.Schedule, "nav_schedules"),
            FloatingNavTab(3, "Settings", Icons.Rounded.Settings, Icons.Outlined.Settings, "nav_settings")
        )
    }

    val licenseText = remember { vm.licenseText() }
    val latestBackupAt = remember(appsState.backups, automateState.auditLogs) {
        appsState.backups.maxByOrNull { it.createdAt }?.createdAt
            ?: automateState.auditLogs.firstOrNull { it.status == "ok" }?.timestamp
    }

    if (showSplash) {
        SplashScreen(onFinished = { showSplash = false })
        return
    }

    if (uiPrefs.loaded && !uiPrefs.onboardingCompleted) {
        if (onboardingStep == 0) {
            GettingStartedScreen(
                onGetStarted = { onboardingStep = 1 },
                onSkip = { vm.completeOnboarding(if (overview.isRooted) "root" else "standard") }
            )
        } else {
            AccessModeVerificationScreen(
                overview = overview,
                shizukuStatus = shizukuStatus,
                onRequestShizukuPermission = vm::requestShizukuPermission,
                onRecheck = {
                    vm.refreshAll()
                    vm.refreshShizukuStatus()
                },
                onBack = { onboardingStep = 0 },
                onComplete = { mode -> vm.completeOnboarding(mode) }
            )
        }
        return
    }

    val activeLayer = when {
        showOpOverlay && activeOps.isNotEmpty() -> ShellLayer.OP_PROGRESS
        appsState.inspectedApp != null -> ShellLayer.APP_DETAIL
        activeSubScreen != null -> ShellLayer.SUB_SCREEN
        else -> ShellLayer.MAIN_TABS
    }

    AnimatedContent(
        targetState = activeLayer,
        transitionSpec = {
            fadeIn(animationSpec = tween(180)) togetherWith fadeOut(animationSpec = tween(140))
        },
        label = "shell_layer_transition"
    ) { layer ->
        saveableHolder.SaveableStateProvider(
            when (layer) {
            ShellLayer.OP_PROGRESS -> "layer_op"
            ShellLayer.APP_DETAIL -> "layer_app_" + (appsState.inspectedApp?.packageName ?: "")
            ShellLayer.SUB_SCREEN -> "layer_sub_" + (activeSubScreen ?: lastSubScreen).name
            else -> "layer_main"
        }
        ) {
        when (layer) {
            ShellLayer.OP_PROGRESS -> {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .widthIn(max = 840.dp)
                                .fillMaxWidth()
                        ) {
                            OperationProgressScreen(
                                ops = activeOps,
                                failedBatchCount = lastFailedBatchApps.size,
                                onCancel = vm::cancelOperation,
                                onCancelAll = vm::cancelAllOperations,
                                onRetryFailed = vm::retryLastFailedBatch,
                                onDone = {
                                    activeOps.filter { it.done }.forEach { vm.dismissCompletedOp(it.opid) }
                                    vm.closeOperationProgressOverlay()
                                },
                                onOpenLogs = {
                                    vm.closeOperationProgressOverlay()
                                    activeSubScreen = ActiveSubScreen.ACTIVITY_LOG
                                }
                            )
                        }
                        SnackbarHost(
                            hostState = snackbarHostState,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                        )
                    }
                }
            }

            ShellLayer.APP_DETAIL -> {
                val app = appsState.inspectedApp
                if (app != null) {
                    val appBackups = remember(appsState.backups, app.packageName) {
                        appsState.backups.filter { it.packageName == app.packageName }
                    }
                    val iconBmp by produceState(
                        initialValue = vm.getCachedAppIcon(app.packageName),
                        key1 = app.packageName
                    ) {
                        if (value == null) value = vm.loadAppIconAsync(app.packageName)
                    }
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .widthIn(max = 840.dp)
                                    .fillMaxWidth()
                            ) {
                                AppDetailScreen(
                                    app = app,
                                    backups = appBackups,
                                    installSource = appsState.inspectedInstallSource,
                                    destinations = cloudState.destinations,
                                    isRooted = overview.isRooted,
                                    engineConfig = automateState.config,
                                    presets = uiPrefs.backupPresets,
                                    appTags = uiPrefs.appTags[app.packageName].orEmpty(),
                                    passStatus = appsState.inspectedPassStatus,
                                    inspectedBackupInfo = appsState.inspectedBackupInfo,
                                    inspectedBackupInfoError = appsState.inspectedBackupInfoError,
                                    sizeBreakdown = appsState.inspectedSizeBreakdown,
                                    icon = iconBmp,
                                    onBack = { vm.inspectApp(null) },
                                    onStartBackup = { req -> vm.startSingleBackup(app, req) },
                                    onStartRestore = vm::startSingleRestore,
                                    onToggleExclude = { vm.toggleExcludeApp(app.packageName) },
                                    onTogglePin = vm::toggleBackupPinned,
                                    onToggleLock = vm::toggleBackupLocked,
                                    onSaveAppBackupRules = vm::saveAppBackupRules,
                                    onInspectBackup = vm::inspectBackupDetails,
                                    onClearInspectedBackup = vm::clearInspectedBackupDetails,
                                    onSaveAppDefaultItems = vm::saveAppDefaultItems,
                                    onSetAppPassphrase = vm::setAppDefaultPassphrase,
                                    onSetAppTags = { raw -> vm.setAppTags(app.packageName, raw) },
                                    onUpdateNote = vm::updateBackupNote,
                                    onDeleteBackup = vm::deleteBackup,
                                    onPrune = { keep -> vm.prunePackage(app.packageName, keep) },
                                    onApplyInstallSource = { mode -> vm.applyInstallSource(app.packageName, mode) },
                                    onMountApp = { priv -> vm.mountInstalledApp(app.packageName, priv) },
                                    onShareBackupBundle = vm::exportBackupForShare,
                                    onOpenCloudSetup = {
                                        vm.inspectApp(null)
                                        activeSubScreen = null
                                        currentTab = 1
                                    }
                                )
                            }
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                            )
                        }
                    }
                }
            }

            ShellLayer.SUB_SCREEN -> {
                val sub = activeSubScreen ?: ActiveSubScreen.APPS
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .widthIn(max = 840.dp)
                                .fillMaxWidth()
                        ) {
                            when (sub) {
                        ActiveSubScreen.GLOBAL_SEARCH -> GlobalSearchScreen(
                            apps = appsState.apps,
                            backups = appsState.backups,
                            pathBackups = systemState.pathBackups,
                            specialBackups = systemState.specialBackups,
                            destinations = cloudState.destinations,
                            schedules = automateState.schedules,
                            appTags = uiPrefs.appTags,
                            isRooted = overview.isRooted,
                            getCachedAppIcon = vm::getCachedAppIcon,
                            loadAppIconAsync = vm::loadAppIconAsync,
                            onBack = { activeSubScreen = null },
                            onInspectApp = { app ->
                                vm.inspectApp(app)
                            },
                            onNavigateHomeDest = ::handleHomeDestination,
                            onOpenSchedules = {
                                activeSubScreen = null
                                currentTab = 2
                            }
                        )
                        ActiveSubScreen.APPS -> AppsScreen(
                            state = appsState,
                            users = overview.users,
                            destinations = cloudState.destinations,
                            isRooted = overview.isRooted,
                            engineConfig = automateState.config,
                            presets = uiPrefs.backupPresets,
                            appTags = uiPrefs.appTags,
                            getCachedAppIcon = vm::getCachedAppIcon,
                            loadAppIconAsync = vm::loadAppIconAsync,
                            onBackFromMode = {
                                vm.clearSelection()
                                activeSubScreen = null
                            },
                            onWorkModeTabChange = { tab ->
                                if (tab == 0) {
                                    vm.updateAppFilter(AppFilter.USER)
                                    vm.enterAppsMode(AppsScreenMode.LOCAL_APPS)
                                } else {
                                    vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                                }
                            },
                            onSearchChange = vm::updateSearchQuery,
                            onSearchBarToggle = vm::setSearchBarOpen,
                            onFilterChange = vm::updateAppFilter,
                            onSortChange = vm::updateSortOrder,
                            onUserSelect = vm::refreshApps,
                            onRefresh = { vm.refreshApps() },
                            onToggleSelect = vm::toggleSelectPackage,
                            onSelectAll = vm::selectAllFiltered,
                            onSelectUnbacked = vm::selectUnbackedUpApps,
                            onClearSelection = vm::clearSelection,
                            onInspectApp = vm::inspectApp,
                            onStartBatchBackup = vm::startBatchBackup,
                            onStartBatchRestore = vm::startBatchRestoreForSelected,
                            onToggleExclude = vm::toggleExcludeApp,
                            onApplyInstallSource = vm::applyInstallSource,
                            onMountApp = vm::mountInstalledApp,
                            onSetAppTags = vm::setAppTags,
                            onSelectAppsByTag = vm::selectAppsByTag,
                            onInstallApkBundle = vm::installApkBundleUri
                        )
                        ActiveSubScreen.APPS_QUICK_ACTIONS -> AppsQuickActionsScreen(
                            isRooted = overview.isRooted,
                            shizukuReady = shizukuStatus.permissionGranted,
                            destinations = cloudState.destinations,
                            unbackedCount = appsState.unbackedUserAppsCount,
                            updatedCount = appsState.updatedSinceBackupPackages.size,
                            backedUpCount = appsState.backedUpAppsCount,
                            missingBackedUpCount = appsState.notInstalledBackedUpCount,
                            onBack = { activeSubScreen = null },
                            onOpenBackupAllApps = { handleHomeDestination(HomeDestination.BACKUP_ALL_APPS) },
                            onRunQuickBackup = { scope, destId ->
                                vm.startQuickAppActionBackup(scope, destId)
                            },
                            onRunQuickRestore = { scope, fromCloud ->
                                if (fromCloud) {
                                    activeSubScreen = null
                                    currentTab = 1
                                } else {
                                    val count = vm.prepareQuickRestoreApps(scope)
                                    if (count == 0) {
                                        vm.emitMessage("No matching backups found on this device.")
                                    }
                                    activeSubScreen = ActiveSubScreen.APPS
                                }
                            },
                            onDeleteMissingBackups = { fromCloud ->
                                if (fromCloud) {
                                    activeSubScreen = null
                                    currentTab = 1
                                } else {
                                    vm.deleteMissingAppBackups()
                                }
                            },
                            onOpenAppsList = { handleHomeDestination(HomeDestination.APPS) },
                            onOpenCloudSetup = {
                                activeSubScreen = null
                                currentTab = 1
                            }
                        )
                        ActiveSubScreen.SPECIAL,
                        ActiveSubScreen.PATHS,
                        ActiveSubScreen.ADB,
                        ActiveSubScreen.SYS_MOUNT -> {
                            val toolPage = when (sub) {
                                ActiveSubScreen.SPECIAL -> SystemToolPage.SPECIAL
                                ActiveSubScreen.PATHS -> SystemToolPage.PATHS
                                ActiveSubScreen.ADB -> SystemToolPage.ADB
                                else -> SystemToolPage.SYS_MOUNT
                            }
                            SystemToolHostScreen(
                                page = toolPage,
                                specialFocus = specialFocus,
                                initialTab = toolInitialTab,
                                installedApps = appsState.apps,
                                state = systemState,
                                bookmarks = uiPrefs.folderBookmarks,
                                isRooted = overview.isRooted,
                                hasCloudConnected = cloudState.destinations.any { it.id != "local" } || cloudState.telegram.loggedIn,
                                onOpenCloudSetup = {
                                    activeSubScreen = null
                                    currentTab = 1
                                },
                                onBack = { activeSubScreen = null },
                                onRefresh = vm::refreshSystemTools,
                                onStartSpecialBackup = vm::startSpecialBackup,
                                onStartSpecialRestore = vm::startSpecialRestore,
                                onDeleteSpecialBackup = vm::deleteSpecialBackup,
                                onShareSpecialBackup = { ref -> vm.exportDirectoryForShare(ref, "phone_data") },
                                onBrowseDirectory = vm::browseDirectory,
                                onCreateDirectory = vm::createDirectory,
                                onStartPathBackup = vm::startPathBackup,
                                onStartPathRestore = vm::startPathRestore,
                                onDeletePathBackup = vm::deletePathBackup,
                                onSharePathBackup = { ref -> vm.exportDirectoryForShare(ref, "folder_backup") },
                                onStartSafPathBackup = vm::startSafPathBackup,
                                onStartSafPathRestore = vm::startSafPathRestore,
                                onAddBookmark = vm::addFolderBookmark,
                                onRemoveBookmark = vm::removeFolderBookmark,
                                onBackupBookmark = vm::backupBookmarkedFolder,
                                onLoadMessagePreviews = vm::loadMessagePreviews,
                                onLoadCallLogPreviews = vm::loadCallLogPreviews,
                                onLoadWifiNetworks = vm::loadRootWifiNetworks,
                                isDefaultSmsApp = vm::isDefaultSmsApp,
                                onBrowseAdb = vm::browseAdbPath,
                                onToggleAdbSelection = vm::toggleAdbSelection,
                                onMeasureAdbPath = vm::measureAdbPath,
                                onLoadAdbIndex = vm::loadAdbIndex,
                                onStartAdbBackup = vm::startAdbBackup,
                                onStartAdbRestore = vm::startAdbRestore,
                                onMountInstalledApp = vm::mountInstalledApp,
                                onMountSideloadedApk = vm::mountSideloadedApk,
                                onUnmountApp = vm::unmountApp,
                                onSysMountMaintenance = vm::runSysMountMaintenance,
                                loadWallpaperPreview = vm::loadWallpaperPreview
                            )
                        }
                        ActiveSubScreen.MIGRATE -> {
                            val messagesBackupsCount = systemState.specialBackups.count { rec ->
                                rec.categories.any { it == "messages" || it == "rcs" }
                            }
                            val contactsBackupsCount = systemState.specialBackups.count { rec ->
                                rec.categories.any { it == "contacts" || it == "call_logs" || it == "calendar" }
                            }
                            MigrateScreen(
                                source = cloudState.importSource,
                                scanPath = cloudState.importScanPath,
                                candidates = cloudState.importCandidates,
                                isScanning = cloudState.isScanningImport,
                                backups = appsState.backups,
                                specialBackupsCount = systemState.specialBackups.size,
                                pathBackupsCount = systemState.pathBackups.size,
                                messagesBackupsCount = messagesBackupsCount,
                                contactsBackupsCount = contactsBackupsCount,
                                notInstalledCount = appsState.notInstalledBackedUpCount,
                                isRooted = overview.isRooted,
                                onBack = { activeSubScreen = null },
                                onOpenRestoreApps = {
                                    vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                                    activeSubScreen = ActiveSubScreen.APPS
                                },
                                onOpenUninstalledApps = { handleHomeDestination(HomeDestination.APPS_NOT_INSTALLED) },
                                onOpenRestoreMessages = { handleHomeDestination(HomeDestination.RESTORE_MESSAGES) },
                                onOpenRestoreContacts = { handleHomeDestination(HomeDestination.RESTORE_CONTACTS) },
                                onOpenRestoreFolders = { handleHomeDestination(HomeDestination.RESTORE_FOLDERS) },
                                onOpenCloud = {
                                    activeSubScreen = null
                                    currentTab = 1
                                },
                                onOpenPhoneData = {
                                    specialFocus = SpecialFocusPreset.ALL
                                    toolInitialTab = 1
                                    activeSubScreen = ActiveSubScreen.SPECIAL
                                },
                                onBatchRestoreLatest = { pass, spoof, newPhoneSafe ->
                                    val backedPkgs = appsState.backups.map { it.packageName }.toSet()
                                    backedPkgs.forEach { if (!appsState.selectedPackages.contains(it)) vm.toggleSelectPackage(it) }
                                    vm.startBatchRestoreForSelected(
                                        passphrase = pass,
                                        spoofInstaller = spoof,
                                        includeSsaid = overview.isRooted && !newPhoneSafe,
                                        includeNetpolicy = overview.isRooted && !newPhoneSafe
                                    )
                                    activeSubScreen = null
                                },
                                onUpdateConfig = vm::updateImportConfig,
                                onScan = vm::scanImports,
                                onStartImport = vm::startImport,
                                onScanSwiftSafTree = vm::scanSwiftSafTree,
                                onInstallApkBundle = vm::installApkBundleUri
                            )
                        }
                        ActiveSubScreen.ACTIVITY_LOG -> ActivityLogScreen(
                            logs = automateState.auditLogs,
                            onBack = { activeSubScreen = null },
                            onExport = vm::exportAuditReport,
                            onPrune = { vm.runMaintenance("log-prune") },
                            onClearLogs = vm::clearAuditLogs
                        )
                        ActiveSubScreen.TELEGRAM -> TelegramCloudScreen(
                            session = cloudState.telegram,
                            backups = cloudState.telegramBackups,
                            onBack = { activeSubScreen = null },
                            onDetectChat = vm::detectTelegramChat,
                            onConnect = vm::connectTelegramBot,
                            onLogout = vm::logoutTelegram,
                            onPull = vm::pullTelegramBackup,
                            onDelete = vm::deleteTelegramBackup,
                            onRefresh = vm::refreshCloud
                        )
                        ActiveSubScreen.STORAGE_LOCATION -> StorageLocationScreen(
                            currentPath = automateState.config.backupsDir,
                            freeBytes = overview.freeStorageBytes,
                            volumes = systemState.volumes,
                            onBack = { activeSubScreen = null },
                            onSelectPath = { path ->
                                vm.updateEngineConfig { it.copy(backupsDir = path) }
                            }
                        )
                        ActiveSubScreen.UPDATES_ABOUT -> UpdatesAboutScreen(
                            overview = overview,
                            verifierHealth = automateState.verifierHealth,
                            moduleUpdateInfo = automateState.moduleUpdateInfo,
                            provenanceJson = automateState.provenanceJson,
                            licenseText = licenseText,
                            onBack = { activeSubScreen = null },
                            onCheckUpdate = vm::checkModuleUpdate,
                            onCleanVerifier = vm::cleanVerifierHealth
                        )
                            }
                        }
                        SnackbarHost(
                            hostState = snackbarHostState,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .navigationBarsPadding()
                        )
                    }
                }
            }

            ShellLayer.MAIN_TABS -> {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useRail = maxWidth >= 680.dp

                    Scaffold(
                        containerColor = MaterialTheme.colorScheme.background,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        bottomBar = {
                            if (!useRail) {
                                FloatingPillBottomBar(
                                    tabs = tabs,
                                    selectedIndex = currentTab,
                                    onSelect = { currentTab = it }
                                )
                            }
                        },
                        snackbarHost = {
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            ) { data ->
                                Surface(
                                    shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                                    ),
                                    shadowElevation = 6.dp,
                                    modifier = Modifier.widthIn(max = 460.dp)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircleOutline,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(19.dp)
                                        )
                                        Text(
                                            text = data.visuals.message,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.weight(1f)
                                        )
                                        val actionLabel = data.visuals.actionLabel
                                        if (actionLabel != null) {
                                            TextButton(onClick = { data.performAction() }) {
                                                Text(
                                                    text = actionLabel,
                                                    color = MaterialTheme.colorScheme.primary,
                                                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    ) { innerPadding ->
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .statusBarsPadding()
                        ) {
                            if (useRail) {
                                NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                                    Spacer(Modifier.height(12.dp))
                                    tabs.forEach { tab ->
                                        val selected = currentTab == tab.index
                                        NavigationRailItem(
                                            selected = selected,
                                            onClick = { currentTab = tab.index },
                                            icon = {
                                                Icon(
                                                    imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                                    contentDescription = tab.label
                                                )
                                            },
                                            label = { Text(tab.label) },
                                            modifier = Modifier.testTag(tab.tag)
                                        )
                                    }
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                contentAlignment = Alignment.TopCenter
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxHeight()
                                        .widthIn(max = 840.dp)
                                        .fillMaxWidth()
                                ) {
                                        if (currentTab != 0 && activeOps.isNotEmpty()) {
                                            ActiveOperationsBanner(
                                                ops = activeOps,
                                                onCancel = vm::cancelOperation,
                                                onDismiss = vm::dismissCompletedOp,
                                                onInspectProgress = vm::openOperationProgressOverlay
                                            )
                                        }

                                        Box(modifier = Modifier.weight(1f)) {
                                            Crossfade(
                                                targetState = currentTab,
                                                animationSpec = androidx.compose.animation.core.tween(durationMillis = 220),
                                                label = "tab_crossfade"
                                            ) { tab ->
                                                saveableHolder.SaveableStateProvider("tab_$tab") {
when (tab) {
                                                    0 -> HomeScreen(
                                                        overview = overview,
                                                        userAppsCount = appsState.userAppsCount,
                                                        backedUpAppsCount = appsState.backedUpAppsCount,
                                                        unbackedUserAppsCount = appsState.unbackedUserAppsCount,
                                                        notInstalledBackedUpCount = appsState.notInstalledBackedUpCount,
                                                        updatedAppsCount = appsState.updatedSinceBackupPackages.size,
                                                        destinationsCount = cloudState.destinations.size,
                                                        mountsCount = systemState.sysMounts.size,
                                                        specialCategories = systemState.specialCategories,
                                                        specialBackups = systemState.specialBackups,
                                                        lastBackupAt = latestBackupAt,
                                                        activeOps = activeOps,
                                                        shizukuStatus = shizukuStatus,
                                                        healthReport = healthReport,
                                                        isScanningHealth = isScanningHealth,
                                                        onRunHealthScan = vm::runBackupHealthScan,
                                                        onClearHealthReport = vm::clearHealthReport,
                                                        onRequestShizuku = vm::requestShizukuPermission,
                                                        onRefresh = vm::refreshAll,
                                                        onQuickBackup = vm::startQuickBackupUserApps,
                                                        onSetPreferredAccessMode = vm::setPreferredAccessMode,
                                                        onNavigate = ::handleHomeDestination,
                                                        onCancelOp = vm::cancelOperation,
                                                        onDismissOp = vm::dismissCompletedOp,
                                                        onInspectProgress = vm::openOperationProgressOverlay,
                                                        onVerifyAllBackups = vm::startVerifyAllBackups
                                                    )
                                                    1 -> CloudScreen(
                                                        state = cloudState,
                                                        isRooted = overview.isRooted,
                                                        onAddDestination = vm::addDestination,
                                                        onAddSafCloudDestination = vm::addSafCloudDestination,
                                                        onTestDestination = vm::testDestination,
                                                        onDeleteDestination = vm::deleteDestination,
                                                        onAddRcloneRemote = vm::addRcloneRemote,
                                                        onDeleteRcloneRemote = vm::deleteRcloneRemote,
                                                        onStartOAuth = vm::startRcloneOAuth,
                                                        onPollOAuth = vm::pollRcloneOAuth,
                                                        onCancelOAuth = vm::cancelRcloneOAuth,
                                                        onFetchCloudBinaries = vm::fetchCloudBinaries,
                                                        onInstallGdriveCompanion = vm::installGdriveCompanion,
                                                        onListRcloneBackups = vm::loadRcloneBackups,
                                                        onPullRcloneBackup = vm::pullRcloneBackup,
                                                        onDeleteRcloneBackup = vm::deleteRcloneBackup,
                                                        onListGdriveBackups = vm::loadGdriveBackups,
                                                        onPullGdriveBackup = vm::pullGdriveBackup,
                                                        onDeleteGdriveBackup = vm::deleteGdriveBackup,
                                                        onOpenTelegram = { activeSubScreen = ActiveSubScreen.TELEGRAM },
                                                        onOpenMigrate = { activeSubScreen = ActiveSubScreen.MIGRATE },
                                                        autoCloudUpload = uiPrefs.autoCloudUpload,
                                                        autoCloudWifiOnly = uiPrefs.autoCloudWifiOnly,
                                                        onToggleAutoCloudUpload = vm::setAutoCloudUpload,
                                                        onToggleAutoCloudWifiOnly = vm::setAutoCloudWifiOnly,
                                                        onRunCloudDiagnostics = vm::runCloudDiagnostics,
                                                        onClearCloudDiagnostics = vm::clearCloudDiagnostics,
                                                        onScanCloudOrphans = vm::scanCloudOrphans,
                                                        onDeleteCloudOrphans = vm::deleteCloudOrphans,
                                                        onClearCloudOrphans = vm::clearCloudOrphans
                                                    )
                                                    2 -> SchedulesScreen(
                                                        schedules = automateState.schedules,
                                                        scheduleNotices = automateState.scheduleNotices,
                                                        destinations = cloudState.destinations,
                                                        installedApps = appsState.apps,
                                                        appTags = uiPrefs.appTags,
                                                        users = overview.users,
                                                        isRooted = overview.isRooted,
                                                        config = automateState.config,
                                                        onSave = vm::saveSchedule,
                                                        onDelete = vm::deleteSchedule,
                                                        onRunNow = vm::runScheduleNow,
                                                        onOpenCloud = { currentTab = 1 },
                                                        onTriggerTick = vm::triggerSchedulerTick
                                                    )
                                                    3 -> SettingsScreen(
                                                        overview = overview,
                                                        config = automateState.config,
                                                        auditLogs = automateState.auditLogs,
                                                        globalPassSet = automateState.globalPassSet,
                                                        configExports = automateState.configExports,
                                                        uiPreferences = uiPrefs,
                                                        showBackButton = false,
                                                        healthReport = healthReport,
                                                        isScanningHealth = isScanningHealth,
                                                        backedUpAppsCount = appsState.backedUpAppsCount,
                                                        mountsCount = systemState.sysMounts.size,
                                                        shizukuStatus = shizukuStatus,
                                                        onRunHealthScan = vm::runBackupHealthScan,
                                                        onClearHealthReport = vm::clearHealthReport,
                                                        onVerifyAllBackups = vm::startVerifyAllBackups,
                                                        onOpenMigrate = { activeSubScreen = ActiveSubScreen.MIGRATE },
                                                        onOpenDeviceBt = {
                                                            specialFocus = SpecialFocusPreset.DEVICE_BT
                                                            activeSubScreen = ActiveSubScreen.SPECIAL
                                                        },
                                                        onOpenAdbTree = { activeSubScreen = ActiveSubScreen.ADB },
                                                        onOpenUnbackedApps = { handleHomeDestination(HomeDestination.APPS_UNBACKED) },
                                                        onOpenCloud = { currentTab = 1 },
                                                        onRequestShizuku = vm::requestShizukuPermission,
                                                        onOpenStoragePicker = { activeSubScreen = ActiveSubScreen.STORAGE_LOCATION },
                                                        onOpenActivityLog = { activeSubScreen = ActiveSubScreen.ACTIVITY_LOG },
                                                        onOpenSysMount = { activeSubScreen = ActiveSubScreen.SYS_MOUNT },
                                                        onOpenUpdatesAbout = { activeSubScreen = ActiveSubScreen.UPDATES_ABOUT },
                                                        onOpenMessagesBackup = {
                                                            specialFocus = SpecialFocusPreset.MESSAGES
                                                            activeSubScreen = ActiveSubScreen.SPECIAL
                                                        },
                                                        onOpenFoldersBackup = { activeSubScreen = ActiveSubScreen.PATHS },
                                                        onOpenTelegramCloud = { activeSubScreen = ActiveSubScreen.TELEGRAM },
                                                        onUpdateConfig = vm::updateEngineConfig,
                                                        onSetGlobalPassphrase = vm::setGlobalPassphrase,
                                                        onGenerateKeypair = vm::generateKeypair,
                                                        onExportConfig = vm::exportConfig,
                                                        onImportConfig = vm::importConfig,
                                                        onRunMaintenance = vm::runMaintenance,
                                                        onResetEngineData = vm::resetEngineData,
                                                        onSetTheme = vm::setThemePreference,
                                                        onSetThemeStyle = vm::setThemeStyle,
                                                        onSetDynamicColor = vm::setDynamicColor,
                                                        onSetAmoledBlack = vm::setAmoledBlack,
                                                        onSetNotificationSounds = vm::setNotificationSounds,
                                                        onSaveBackupPreset = vm::saveBackupPreset,
                                                        onDeleteBackupPreset = vm::deleteBackupPreset,
                                                        onSaveBackupConfigProfile = vm::saveBackupConfigProfile,
                                                        onDeleteBackupConfigProfile = vm::deleteBackupConfigProfile,
                                                        onUpdateMessagesSettings = vm::updateMessagesBackupSettings,
                                                        onUpdateCallLogsSettings = vm::updateCallLogsBackupSettings,
                                                        onUpdateFolderSettings = vm::updateFolderBackupSettings,
                                                        onDismissSusfsHint = vm::dismissSusfsHint,
                                                        onRestartApp = {
                                                            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
                                                            if (launch != null) {
                                                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                                                                context.startActivity(launch)
                                                            }
                                                        }
                                                    )
                                                }
}
                                            }
                                        }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
    }
}

