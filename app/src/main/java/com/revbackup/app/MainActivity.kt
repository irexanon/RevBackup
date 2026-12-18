package com.revbackup.app

import androidx.compose.foundation.shape.RoundedCornerShape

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
import androidx.compose.foundation.background
import com.revbackup.app.ui.theme.RevMotion
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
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
import com.revbackup.app.ui.components.FullWidthBottomNavBar
import com.revbackup.app.ui.components.M3ButtonSize
import com.revbackup.app.ui.components.M3ButtonStyle
import com.revbackup.app.ui.components.M3ExpressiveButton
import com.revbackup.app.ui.components.M3ExpressiveShapeBadge
import com.revbackup.app.ui.components.M3ExpressiveSnackbarHost
import com.revbackup.app.ui.components.M3ShapeKind
import com.revbackup.app.ui.screens.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.ThemePreference
import com.revbackup.app.ui.theme.RevBackupTheme
import com.revbackup.app.ui.theme.emphasizedTypography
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
    ADVANCED_SETTINGS,
    UPDATES_ABOUT,
    SETTINGS_APPS,
    SETTINGS_MESSAGES,
    SETTINGS_CALL_LOGS,
    SETTINGS_FOLDERS,
    SETTINGS_ENCRYPTION,
    SETTINGS_MANAGE_SPACE,
    SETTINGS_HEALTH,
    SWIPE_ACTIONS,
    OFFLINE_MESSAGES,
    WALLPAPER_VIEWER,
    ENCRYPTION_KEYRING,
    MULTIPLE_BACKUPS,
    SPECIAL_DATA_CATALOG,
    BACKUP_SIZE_LIMITS,
    APP_LABEL_CONFIGS,
    DIAGNOSTIC_LOGS,
    LABS_TOOLS,
    MANAGE_APP_LABELS,
    BLACKLIST_SETTINGS
}

private enum class ShellLayer {
    MAIN_TABS,
    SUB_SCREEN,
    APP_DETAIL,
    OP_PROGRESS
}

class MainActivity : ComponentActivity() {
    private var pendingLaunchIntent by mutableStateOf<Intent?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingLaunchIntent = intent
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val crashFile = java.io.File(filesDir, RevBackupApplication.CRASH_FILE_NAME)
        super.onCreate(savedInstanceState)
        pendingLaunchIntent = intent
        runCatching {
            enableEdgeToEdge(
                statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
                navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
            )
        }
        setContent {
            var crashText by remember {
                mutableStateOf(
                    runCatching { crashFile.takeIf { it.exists() }?.readText()?.takeIf { it.isNotBlank() } }.getOrNull()
                )
            }
            if (crashText != null) {
                val trace = crashText.orEmpty()
                val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                val recoveryScope = rememberCoroutineScope()
                var copied by remember { mutableStateOf(false) }
                RevBackupTheme(
                    themePreference = ThemePreference.DARK,
                    dynamicColor = false
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize().testTag("crash_recovery_screen"),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .statusBarsPadding()
                                .navigationBarsPadding()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                M3ExpressiveShapeBadge(
                                    icon = androidx.compose.material.icons.Icons.Rounded.Settings,
                                    shapeKind = M3ShapeKind.SOFT_BURST,
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    iconTint = MaterialTheme.colorScheme.onErrorContainer,
                                    size = 52.dp,
                                    iconSize = 24.dp
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "RevBackup recovered from a crash",
                                        style = MaterialTheme.emphasizedTypography.headlineSmall,
                                        color = MaterialTheme.colorScheme.error
                                    )
                                    Text(
                                        text = "Copy this error log to report the issue, or continue launching RevBackup.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Surface(
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                shape = RoundedCornerShape(24.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow
                            ) {
                                androidx.compose.foundation.lazy.LazyColumn(
                                    modifier = Modifier.fillMaxSize().padding(14.dp)
                                ) {
                                    item {
                                        Text(
                                            text = trace.take(8000),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                M3ExpressiveButton(
                                    text = if (copied) "Copied" else "Copy error",
                                    onClick = {
                                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(trace))
                                        copied = true
                                    },
                                    style = M3ButtonStyle.OUTLINED,
                                    size = M3ButtonSize.DEFAULT,
                                    modifier = Modifier.weight(1f).testTag("crash_copy_button")
                                )
                                M3ExpressiveButton(
                                    text = "Continue",
                                    onClick = {
                                        runCatching { crashFile.delete() }
                                        crashText = null
                                    },
                                    style = M3ButtonStyle.FILLED,
                                    size = M3ButtonSize.DEFAULT,
                                    modifier = Modifier.weight(1f).testTag("crash_continue_button")
                                )
                            }
                            TextButton(
                                onClick = {
                                    recoveryScope.launch {
                                        runCatching {
                                            com.revbackup.app.data.preferences.AppPreferencesRepository(applicationContext)
                                                .resetAllPreferences()
                                        }
                                        runCatching { crashFile.delete() }
                                        crashText = null
                                    }
                                },
                                modifier = Modifier.align(Alignment.CenterHorizontally).testTag("crash_reset_prefs_button")
                            ) {
                                Text("Reset UI preferences & launch")
                            }
                        }
                    }
                }
                return@setContent
            }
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
                amoledBlack = uiPrefs.amoledBlack,
                reduceMotion = uiPrefs.reduceMotion,
                hapticsEnabled = uiPrefs.hapticsEnabled
            ) {
                RevBackupAppShell(
                    vm = vm,
                    launchIntent = pendingLaunchIntent,
                    onConsumeLaunchIntent = { pendingLaunchIntent = null }
                )
            }
        }
    }
}

@Composable
private fun RevBackupAppShell(
    vm: RevBackupViewModel,
    launchIntent: Intent? = null,
    onConsumeLaunchIntent: () -> Unit = {}
) {
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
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
    val diagnosticLogs by vm.diagnosticLogs.collectAsStateWithLifecycle()
    val persistedTaskErrors by vm.persistedTaskErrors.collectAsStateWithLifecycle()
    var inspectedWallpaperBitmap by remember { mutableStateOf<android.graphics.Bitmap?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }
    // Navigation state is saveable so returning from a system settings screen (battery,
    // all-files, notifications) or an activity recreation does not replay the splash or
    // reset onboarding / tab / sub-screen.
    var showSplash by rememberSaveable { mutableStateOf(true) }
    var onboardingStep by rememberSaveable { mutableIntStateOf(0) }
    var currentTab by rememberSaveable { mutableIntStateOf(0) }
    if (!RevFeatureFlags.isCloudEnabled && currentTab == 1) {
        currentTab = 0
    }
    // Back stack of sub screens, so Back returns to where the user actually came from.
    var subStack by rememberSaveable { mutableStateOf(ArrayList<ActiveSubScreen>()) }
    val activeSubScreen = subStack.lastOrNull()
    fun navigate(sub: ActiveSubScreen) {
        if (!RevFeatureFlags.isCloudEnabled && sub == ActiveSubScreen.TELEGRAM) return
        val at = subStack.indexOf(sub)
        subStack = ArrayList(if (at >= 0) subStack.take(at + 1) else subStack + sub)
    }
    fun popSub() { subStack = ArrayList(subStack.dropLast(1)) }
    fun clearSubs() { subStack = ArrayList() }
    var specialFocus by rememberSaveable { mutableStateOf(SpecialFocusPreset.ALL) }
    var toolInitialTab by rememberSaveable { mutableIntStateOf(0) }
    // Keeps scroll positions / per-screen rememberSaveable state alive while a screen is
    // off-composition (e.g. Settings -> sub page -> back).
    val saveableHolder = rememberSaveableStateHolder()
    // Keeps the outgoing layer drawing its own screen while the back transition runs
    // (activeSubScreen is already null by then).
    var lastSubScreen by remember { mutableStateOf(ActiveSubScreen.APPS) }
    activeSubScreen?.let { if (lastSubScreen != it) lastSubScreen = it }
    var lastPausedMs by remember { mutableLongStateOf(0L) }

    fun handleHomeDestination(dest: HomeDestination) {
        when (dest) {
            HomeDestination.APPS -> {
                vm.updateAppFilter(if (uiPrefs.showSystemAppsByDefault) AppFilter.ALL else AppFilter.USER)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.APPS_QUICK_ACTIONS -> {
                navigate(ActiveSubScreen.APPS_QUICK_ACTIONS)
            }
            HomeDestination.APPS_SEARCH -> {
                vm.updateAppFilter(AppFilter.USER)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = true)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.APPS_UPDATED -> {
                vm.updateAppFilter(AppFilter.UPDATED)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.APPS_UNBACKED -> {
                vm.updateAppFilter(AppFilter.NOT_BACKED_UP)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.APPS_NOT_INSTALLED -> {
                vm.updateAppFilter(AppFilter.NOT_INSTALLED)
                vm.enterAppsMode(AppsScreenMode.LOCAL_APPS, openSearch = false)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.GLOBAL_SEARCH -> {
                navigate(ActiveSubScreen.GLOBAL_SEARCH)
            }
            HomeDestination.BACKUP_ALL_APPS -> {
                vm.enterAppsMode(AppsScreenMode.BACKUP_ALL_APPS)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.RESTORE_ALL_DEVICE -> {
                vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                navigate(ActiveSubScreen.APPS)
            }
            HomeDestination.RESTORE_ALL_CLOUD -> {
                if (RevFeatureFlags.isCloudEnabled) {
                    clearSubs()
                    currentTab = 1
                } else {
                    vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                    navigate(ActiveSubScreen.APPS)
                }
            }
            HomeDestination.CLOUD -> {
                if (RevFeatureFlags.isCloudEnabled) {
                    clearSubs()
                    currentTab = 1
                }
            }
            HomeDestination.SPECIAL_MESSAGES -> {
                specialFocus = SpecialFocusPreset.MESSAGES
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.SPECIAL_CONTACTS -> {
                specialFocus = SpecialFocusPreset.CONTACTS
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.SPECIAL_CALENDAR -> {
                specialFocus = SpecialFocusPreset.CALENDAR
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.SPECIAL_WALLPAPER -> {
                specialFocus = SpecialFocusPreset.WALLPAPERS
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.SPECIAL_WIFI -> {
                specialFocus = SpecialFocusPreset.WIFI
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.SPECIAL_DEVICE_BT -> {
                specialFocus = SpecialFocusPreset.DEVICE_BT
                toolInitialTab = 0
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.RESTORE_MESSAGES -> {
                specialFocus = SpecialFocusPreset.MESSAGES
                toolInitialTab = 1
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.RESTORE_CONTACTS -> {
                specialFocus = SpecialFocusPreset.CONTACTS
                toolInitialTab = 1
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.RESTORE_WALLPAPER -> {
                specialFocus = SpecialFocusPreset.WALLPAPERS
                toolInitialTab = 1
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.RESTORE_WIFI -> {
                specialFocus = SpecialFocusPreset.WIFI
                toolInitialTab = 1
                navigate(ActiveSubScreen.SPECIAL)
            }
            HomeDestination.PATHS -> {
                toolInitialTab = 0
                navigate(ActiveSubScreen.PATHS)
            }
            HomeDestination.RESTORE_FOLDERS -> {
                // Folders page: tab 0 = local folder setups (restore from device), tab 1 = Cloud backups.
                toolInitialTab = 0
                navigate(ActiveSubScreen.PATHS)
            }
            HomeDestination.ADB_TREE -> navigate(ActiveSubScreen.ADB)
            HomeDestination.SYS_MOUNT -> navigate(ActiveSubScreen.SYS_MOUNT)
            HomeDestination.MIGRATE -> navigate(ActiveSubScreen.MIGRATE)
            HomeDestination.STORAGE_LOCATION -> navigate(ActiveSubScreen.STORAGE_LOCATION)
            HomeDestination.ACTIVITY_LOG -> navigate(ActiveSubScreen.ACTIVITY_LOG)
            HomeDestination.SETTINGS -> {
                clearSubs()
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
            activeSubScreen != null -> popSub()
            currentTab != 0 -> currentTab = 0
        }
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* graceful handling */ }

    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.revbackup.app.service.FgsTimeoutOverrideManager.revertIfActive(context) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(snackbarMsg, showOpOverlay) {
        snackbarMsg?.let { msg ->
            if (showOpOverlay) {
                // OperationProgressScreen already shows live status & completion cleanly.
                vm.clearMessage()
            } else {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
                vm.clearMessage()
            }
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
            val mime = when (file.extension.lowercase()) {
                "apk" -> "application/vnd.android.package-archive"
                "json" -> "application/json"
                "csv" -> "text/csv"
                "txt" -> "text/plain"
                else -> "application/zip"
            }
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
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
                clearSubs()
            }
        }
    }

    val tabs = remember {
        buildList {
            add(FloatingNavTab(0, "Backups", Icons.Rounded.Home, Icons.Outlined.Home, "nav_home"))
            if (RevFeatureFlags.isCloudEnabled) {
                add(FloatingNavTab(1, "Cloud", Icons.Rounded.Cloud, Icons.Outlined.CloudQueue, "nav_cloud"))
            }
            add(FloatingNavTab(2, "Schedules", Icons.Rounded.Schedule, Icons.Outlined.Schedule, "nav_schedules"))
            add(FloatingNavTab(3, "Settings", Icons.Rounded.Settings, Icons.Outlined.Settings, "nav_settings"))
        }
    }

    val licenseText = remember { vm.licenseText() }
    val latestBackupAt = remember(appsState.backups, automateState.auditLogs) {
        appsState.backups.maxByOrNull { it.createdAt }?.createdAt
            ?: automateState.auditLogs.firstOrNull { it.status == "ok" }?.timestamp
    }

    LaunchedEffect(launchIntent) {
        val intent = launchIntent ?: return@LaunchedEffect
        val openProgress = intent.getBooleanExtra(ShortcutsActivity.EXTRA_OPEN_PROGRESS, false)
        val shortcutAction = intent.getStringExtra(ShortcutsActivity.EXTRA_SHORTCUT_ACTION).orEmpty()
        if (openProgress) {
            showSplash = false
            vm.openOperationProgressOverlay()
            onConsumeLaunchIntent()
        } else if (shortcutAction.isNotBlank()) {
            showSplash = false
            when (shortcutAction) {
                "backup_all" -> handleHomeDestination(HomeDestination.BACKUP_ALL_APPS)
                "backup_unbacked" -> handleHomeDestination(HomeDestination.APPS_UNBACKED)
                "restore_apps" -> handleHomeDestination(HomeDestination.RESTORE_ALL_DEVICE)
                "messages" -> handleHomeDestination(HomeDestination.SPECIAL_MESSAGES)
                "folders" -> handleHomeDestination(HomeDestination.PATHS)
                "search" -> handleHomeDestination(HomeDestination.GLOBAL_SEARCH)
                "diagnostics" -> navigate(ActiveSubScreen.DIAGNOSTIC_LOGS)
                else -> Unit
            }
            onConsumeLaunchIntent()
        }
    }

    if (showSplash) {
        SplashScreen(onFinished = { showSplash = false })
        return
    }

    if (uiPrefs.loaded && !uiPrefs.onboardingCompleted) {
        if (onboardingStep == 0) {
            GettingStartedScreen(
                onGetStarted = { onboardingStep = 1 },
                onSkip = { vm.completeOnboarding("auto") }
            )
        } else {
            AccessModeVerificationScreen(
                overview = overview,
                shizukuStatus = shizukuStatus,
                onRequestShizukuPermission = vm::requestShizukuPermission,
                onSelectMode = vm::previewAccessMode,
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
            when {
                targetState == ShellLayer.OP_PROGRESS -> RevMotion.riseIn()
                initialState == ShellLayer.OP_PROGRESS -> RevMotion.sinkOut()
                else -> RevMotion.sharedAxisX(forward = targetState.ordinal > initialState.ordinal)
            }
        },
        modifier = Modifier.background(MaterialTheme.colorScheme.background),
        label = "shell_layer_transition"
    ) { layer ->
        saveableHolder.SaveableStateProvider(
            when (layer) {
            ShellLayer.OP_PROGRESS -> "layer_op"
            ShellLayer.APP_DETAIL -> "layer_app_" + (appsState.inspectedApp?.packageName ?: "")
            ShellLayer.SUB_SCREEN -> "layer_sub"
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
                                diagnosticLogs = diagnosticLogs,
                                persistedErrors = persistedTaskErrors,
                                onDismissPersistedError = vm::dismissPersistedTaskError,
                                onClearPersistedErrors = vm::clearPersistedTaskErrors,
                                onCancel = vm::cancelOperation,
                                onCancelAll = vm::cancelAllOperations,
                                onRetryFailed = vm::retryLastFailedBatch,
                                onDone = {
                                    activeOps.filter { it.done }.forEach { vm.dismissCompletedOp(it.opid) }
                                    vm.closeOperationProgressOverlay()
                                },
                                onOpenLogs = {
                                    vm.closeOperationProgressOverlay()
                                    navigate(ActiveSubScreen.DIAGNOSTIC_LOGS)
                                }
                            )
                        }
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
                                        clearSubs()
                                        currentTab = 1
                                    }
                                )
                            }
                            if (LocalIsM3Expressive.current) {
                                M3ExpressiveSnackbarHost(
                                    hostState = snackbarHostState,
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .navigationBarsPadding()
                                )
                            } else {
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
            }

            ShellLayer.SUB_SCREEN -> {
                val sub = activeSubScreen ?: lastSubScreen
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
                            AnimatedContent(
                                targetState = sub to subStack.size,
                                transitionSpec = { RevMotion.sharedAxisX(forward = targetState.second >= initialState.second) },
                                contentKey = { it.first },
                                label = "sub_screen_transition"
                            ) { (sub, _) ->
                            saveableHolder.SaveableStateProvider("sub_" + sub.name) {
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
                            onBack = { popSub() },
                            onInspectApp = { app ->
                                vm.inspectApp(app)
                            },
                            onNavigateHomeDest = ::handleHomeDestination,
                            onOpenSchedules = {
                                clearSubs()
                                currentTab = 2
                            }
                        )
                        ActiveSubScreen.APPS -> AppsScreen(
                            onOpenCloudSyncedApps = { clearSubs(); currentTab = 1 },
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
                                popSub()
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
                            onApplySortAndFilters = vm::applyAppsSortAndFilters,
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
                            onInstallApkBundle = vm::installApkBundleUri,
                            leftSwipeActions = uiPrefs.leftSwipeActions,
                            rightSwipeActions = uiPrefs.rightSwipeActions,
                            customLabels = uiPrefs.customLabels,
                            onManageAppProcess = vm::manageAppProcess,
                            onShareAppApk = vm::shareInstalledApk,
                            onOpenManageLabels = { navigate(ActiveSubScreen.MANAGE_APP_LABELS) },
                            onOpenSwipeActionsEditor = { navigate(ActiveSubScreen.SWIPE_ACTIONS) },
                            onQuickSwipeBackup = { app ->
                                vm.startSingleBackup(
                                    app,
                                    com.revbackup.core.model.BackupRequest(
                                        packageName = app.packageName,
                                        userId = app.userId,
                                        items = if (overview.isRooted) {
                                            setOf(
                                                com.revbackup.core.model.BackupItemType.APK,
                                                com.revbackup.core.model.BackupItemType.DATA
                                            )
                                        } else {
                                            setOf(com.revbackup.core.model.BackupItemType.APK)
                                        }
                                    )
                                )
                            },
                            showAlphabetFastScroller = uiPrefs.showAlphabetFastScroller,
                            hasCloudConnected = cloudState.destinations.any { it.id != "local" } || cloudState.telegram.loggedIn,
                            onOpenCloudSetup = {
                                clearSubs()
                                currentTab = 1
                            },
                            onEnterBatchMode = { mode ->
                                vm.enterAppsMode(mode, fromBatchMenu = true)
                            },
                            onQuickSelectPackage = vm::startQuickSelectionWithPackage,
                            onExitBatchModeToLocal = vm::exitBatchModeToLocalApps,
                            onDeselectAll = vm::deselectAllFiltered,
                            onStartSwiftBatchRestore = vm::startSwiftBatchRestore,
                            onBatchDeleteLocalBackups = vm::deleteSelectedAppBackups,
                            onBatchUpdateAppLabels = vm::batchUpdateSelectedAppLabels,
                            onBatchSetAppsEnabled = vm::batchSetSelectedAppsEnabled,
                            onBatchUninstallApps = vm::batchUninstallSelectedApps,
                            onExportAppsList = vm::exportSelectedAppsList
                        )
                        ActiveSubScreen.APPS_QUICK_ACTIONS -> AppsQuickActionsScreen(
                            isRooted = overview.isRooted,
                            shizukuReady = shizukuStatus.permissionGranted,
                            destinations = cloudState.destinations,
                            engineConfig = automateState.config,
                            presets = uiPrefs.backupPresets,
                            unbackedCount = appsState.unbackedUserAppsCount,
                            updatedCount = appsState.updatedSinceBackupPackages.size,
                            backedUpCount = appsState.backedUpAppsCount,
                            missingBackedUpCount = appsState.notInstalledBackedUpCount,
                            onBack = { popSub() },
                            onOpenBackupAllApps = { handleHomeDestination(HomeDestination.BACKUP_ALL_APPS) },
                            onRunQuickBackup = { scope, destId, template ->
                                vm.startQuickAppActionBackup(scope, destId, template)
                            },
                            onOpenQuickBackupSelection = { scope, destId, asCloudSync ->
                                val count = vm.prepareQuickBackupApps(scope, destId, asCloudSync)
                                if (count == 0) {
                                    val msg = when {
                                        asCloudSync -> "No local app backups found to sync to cloud."
                                        scope == QuickAppsActionScope.PENDING -> "All user apps already have backups on this device."
                                        scope == QuickAppsActionScope.UPDATED -> "No apps have newer installed versions since their last backup."
                                        scope == QuickAppsActionScope.REDO_EXISTING -> "No existing app backups found to redo."
                                        else -> "No matching apps found."
                                    }
                                    vm.emitMessage(msg)
                                } else {
                                    navigate(ActiveSubScreen.APPS)
                                }
                            },
                            onRunQuickRestore = { scope, fromCloud ->
                                if (fromCloud && RevFeatureFlags.isCloudEnabled) {
                                    clearSubs()
                                    currentTab = 1
                                } else {
                                    if (vm.prepareQuickRestoreApps(scope) == 0) {
                                        vm.emitMessage("No matching backups found on this device.")
                                    } else {
                                        navigate(ActiveSubScreen.APPS)
                                    }
                                }
                            },
                            onDeleteMissingBackups = { fromCloud ->
                                if (fromCloud && RevFeatureFlags.isCloudEnabled) {
                                    clearSubs()
                                    currentTab = 1
                                } else {
                                    vm.deleteMissingAppBackups()
                                }
                            },
                            onOpenAppsList = { handleHomeDestination(HomeDestination.APPS) },
                            onOpenEnableDisableApps = {
                                vm.enterAppsMode(AppsScreenMode.ENABLE_DISABLE_APPS, fromBatchMenu = false)
                                navigate(ActiveSubScreen.APPS)
                            },
                            onOpenCloudSetup = {
                                clearSubs()
                                currentTab = 1
                            },
                            pinnedKeys = uiPrefs.pinnedQuickActions,
                            onTogglePin = vm::togglePinnedQuickAction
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
                                    clearSubs()
                                    currentTab = 1
                                },
                                onBack = { popSub() },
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
                                onAddLocalBookmark = vm::addLocalFolderBookmark,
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
                                loadWallpaperPreview = vm::loadWallpaperPreview,
                                wifiBatchNoticeDismissed = uiPrefs.wifiBatchNoticeDismissed,
                                onDismissWifiBatchNotice = vm::dismissWifiBatchNotice,
                                onGrantRcsAppOp = vm::grantReadRestrictedMessagesAppOp,
                                onOpenOfflineMessages = { navigate(ActiveSubScreen.OFFLINE_MESSAGES) },
                                onOpenWallpaperViewer = { bmp ->
                                    inspectedWallpaperBitmap = bmp
                                    navigate(ActiveSubScreen.WALLPAPER_VIEWER)
                                }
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
                                onBack = { popSub() },
                                onOpenRestoreApps = {
                                    vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                                    navigate(ActiveSubScreen.APPS)
                                },
                                onOpenUninstalledApps = { handleHomeDestination(HomeDestination.APPS_NOT_INSTALLED) },
                                onOpenRestoreMessages = { handleHomeDestination(HomeDestination.RESTORE_MESSAGES) },
                                onOpenRestoreContacts = { handleHomeDestination(HomeDestination.RESTORE_CONTACTS) },
                                onOpenRestoreFolders = { handleHomeDestination(HomeDestination.RESTORE_FOLDERS) },
                                onOpenCloud = {
                                    clearSubs()
                                    currentTab = 1
                                },
                                onOpenPhoneData = {
                                    specialFocus = SpecialFocusPreset.ALL
                                    toolInitialTab = 1
                                    navigate(ActiveSubScreen.SPECIAL)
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
                                    clearSubs()
                                },
                                onUpdateConfig = vm::updateImportConfig,
                                onScan = vm::scanImports,
                                onStartImport = vm::startImport,
                                onInstallApkBundle = vm::installApkBundleUri,
                                volumes = systemState.volumes,
                                currentBrowsePath = systemState.currentBrowsePath,
                                parentBrowsePath = systemState.parentBrowsePath,
                                directoryEntries = systemState.directoryEntries,
                                onBrowseDirectory = vm::browseDirectory,
                                onCreateDirectory = vm::createDirectory
                            )
                        }
                        ActiveSubScreen.ACTIVITY_LOG -> ActivityLogScreen(
                            logs = automateState.auditLogs,
                            onBack = { popSub() },
                            onExport = vm::exportAuditReport,
                            onPrune = { vm.runMaintenance("log-prune") },
                            onClearLogs = vm::clearAuditLogs,
                            onOpenDiagnosticLogs = { navigate(ActiveSubScreen.DIAGNOSTIC_LOGS) }
                        )
                        ActiveSubScreen.TELEGRAM -> TelegramCloudScreen(
                            session = cloudState.telegram,
                            backups = cloudState.telegramBackups,
                            onBack = { popSub() },
                            onDetectChat = vm::detectTelegramChat,
                            onConnect = vm::connectTelegramBot,
                            onLogout = vm::logoutTelegram,
                            onPull = vm::pullTelegramBackup,
                            onDelete = vm::deleteTelegramBackup,
                            onRefresh = vm::refreshCloud
                        )
                        ActiveSubScreen.STORAGE_LOCATION -> StorageLocationScreen(
                            currentPath = automateState.config.backupsDir.ifBlank { overview.backupsDirectory },
                            freeBytes = overview.freeStorageBytes,
                            volumes = systemState.volumes,
                            currentBrowsePath = systemState.currentBrowsePath,
                            parentBrowsePath = systemState.parentBrowsePath,
                            directoryEntries = systemState.directoryEntries,
                            onBrowseDirectory = vm::browseDirectory,
                            onCreateDirectory = vm::createDirectory,
                            onBack = { popSub() },
                            onSelectPath = { path ->
                                vm.updateEngineConfig { it.copy(backupsDir = path) }
                            },
                            vaultSizeBytes = overview.backupsSizeBytes,
                            totalBytes = overview.totalStorageBytes
                        )
                        ActiveSubScreen.ADVANCED_SETTINGS -> AdvancedSettingsScreen(
                            overview = overview,
                            config = automateState.config,
                            mountsCount = systemState.sysMounts.size,
                            binaryStatus = cloudState.binaryStatus,
                            isInstallingRclone = cloudState.isInstallingRclone,
                            verifierHealth = automateState.verifierHealth,
                            onBack = { popSub() },
                            onOpenSysMount = { navigate(ActiveSubScreen.SYS_MOUNT) },
                            onOpenAdbTree = { navigate(ActiveSubScreen.ADB) },
                            onOpenDeviceBt = {
                                toolInitialTab = 0
                                specialFocus = SpecialFocusPreset.DEVICE_BT
                                navigate(ActiveSubScreen.SPECIAL)
                            },
                            onOpenStoragePicker = { navigate(ActiveSubScreen.STORAGE_LOCATION) },
                            onFetchCloudBinaries = vm::fetchCloudBinaries,
                            onInstallGdriveCompanion = vm::installGdriveCompanion,
                            onCleanVerifier = vm::cleanVerifierHealth,
                            onVerifyAllBackups = vm::startVerifyAllBackups
                        )
                        ActiveSubScreen.UPDATES_ABOUT -> UpdatesAboutScreen(
                            overview = overview,
                            verifierHealth = automateState.verifierHealth,
                            moduleUpdateInfo = automateState.moduleUpdateInfo,
                            provenanceJson = automateState.provenanceJson,
                            licenseText = licenseText,
                            onBack = { popSub() },
                            onCheckUpdate = vm::checkModuleUpdate,
                            onCleanVerifier = vm::cleanVerifierHealth
                        )
                        ActiveSubScreen.SETTINGS_APPS -> AppBackupSettingsScreen(
                            overview = overview,
                            config = automateState.config,
                            presets = uiPrefs.backupPresets,
                            showSystemApps = uiPrefs.showSystemAppsByDefault,
                            showAlphabetFastScroller = uiPrefs.showAlphabetFastScroller,
                            leftSwipeActions = uiPrefs.leftSwipeActions,
                            rightSwipeActions = uiPrefs.rightSwipeActions,
                            onSetShowSystemApps = vm::setShowSystemAppsByDefault,
                            onSetShowAlphabetFastScroller = vm::setShowAlphabetFastScroller,
                            onOpenSwipeActions = { navigate(ActiveSubScreen.SWIPE_ACTIONS) },
                            onOpenManageLabels = { navigate(ActiveSubScreen.MANAGE_APP_LABELS) },
                            onOpenCustomConfigs = { navigate(ActiveSubScreen.APP_LABEL_CONFIGS) },
                            onOpenBlacklist = { navigate(ActiveSubScreen.BLACKLIST_SETTINGS) },
                            onOpenMultipleBackups = { navigate(ActiveSubScreen.MULTIPLE_BACKUPS) },
                            onOpenEncryption = { navigate(ActiveSubScreen.SETTINGS_ENCRYPTION) },
                            onOpenRestoreSpecialData = { navigate(ActiveSubScreen.SPECIAL_DATA_CATALOG) },
                            onOpenSizeLimits = { navigate(ActiveSubScreen.BACKUP_SIZE_LIMITS) },
                            onUpdateConfig = vm::updateEngineConfig,
                            onSavePreset = vm::saveBackupPreset,
                            onDeletePreset = vm::deleteBackupPreset,
                            onSaveProfile = vm::saveBackupConfigProfile,
                            onDeleteProfile = vm::deleteBackupConfigProfile,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SETTINGS_MESSAGES -> MessagesBackupSettingsScreen(
                            includeMms = automateState.config.messagesIncludeMms,
                            includeRcs = automateState.config.messagesIncludeRcs,
                            portableJson = automateState.config.messagesPortableJson,
                            maxCount = automateState.config.messagesMaxBackups,
                            encrypt = true,
                            isRooted = overview.isRooted,
                            encryptionStrategy = automateState.config.encryptionPasswordStrategy,
                            onOpenEncryption = { navigate(ActiveSubScreen.SETTINGS_ENCRYPTION) },
                            onSave = vm::updateMessagesBackupSettings,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SETTINGS_CALL_LOGS -> CallLogsBackupSettingsScreen(
                            maxCount = automateState.config.callLogsMaxBackups,
                            includeBlocked = automateState.config.callLogsIncludeBlocked,
                            encrypt = true,
                            encryptionStrategy = automateState.config.encryptionPasswordStrategy,
                            onOpenEncryption = { navigate(ActiveSubScreen.SETTINGS_ENCRYPTION) },
                            onSave = vm::updateCallLogsBackupSettings,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SETTINGS_FOLDERS -> FolderBackupSettingsScreen(
                            config = automateState.config,
                            includeHidden = automateState.config.foldersIncludeHidden,
                            skipCache = automateState.config.foldersSkipCache,
                            preserveTimestamps = automateState.config.foldersPreserveTimestamps,
                            encrypt = true,
                            onOpenEncryption = { navigate(ActiveSubScreen.SETTINGS_ENCRYPTION) },
                            onUpdateConfig = vm::updateEngineConfig,
                            onSave = vm::updateFolderBackupSettings,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SETTINGS_ENCRYPTION -> EncryptionSettingsScreen(
                            isRooted = overview.isRooted,
                            config = automateState.config,
                            globalPassSet = automateState.globalPassSet,
                            onUpdateConfig = vm::updateEngineConfig,
                            onSetGlobalPassphrase = vm::setGlobalPassphrase,
                            onGenerateKeypair = vm::generateKeypair,
                            onOpenKeyring = { navigate(ActiveSubScreen.ENCRYPTION_KEYRING) },
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SETTINGS_MANAGE_SPACE -> {
                            val spaceBreakdown = remember(
                                overview,
                                appsState.backups,
                                systemState.specialBackups,
                                systemState.pathBackups
                            ) {
                                vm.computeStorageBreakdown()
                            }
                            ManageSpaceScreen(
                                overview = overview,
                                config = automateState.config,
                                susfsHintDismissed = uiPrefs.susfsHintDismissed,
                                onDismissSusfsHint = vm::dismissSusfsHint,
                                onRunMaintenance = vm::runMaintenance,
                                onResetEngineData = vm::resetEngineData,
                                onBack = { popSub() },
                                breakdown = spaceBreakdown,
                                onCleanCategory = vm::cleanSpaceCategory,
                                onOpenBulkDelete = { navigate(ActiveSubScreen.MULTIPLE_BACKUPS) }
                            )
                        }
                        ActiveSubScreen.SETTINGS_HEALTH -> BackupHealthScreen(
                            report = healthReport,
                            isScanning = isScanningHealth,
                            onRescan = vm::runBackupHealthScan,
                            onActionFix = { route ->
                                popSub()
                                when (route) {
                                    "backup_missing" -> handleHomeDestination(HomeDestination.APPS_UNBACKED)
                                    "open_install_settings" -> {
                                        runCatching {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                context.startActivity(
                                                    Intent(
                                                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                        android.net.Uri.parse("package:${context.packageName}")
                                                    )
                                                )
                                            }
                                        }
                                    }
                                    "open_battery_settings" -> {
                                        runCatching {
                                            context.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                        }
                                    }
                                    "request_shizuku" -> {
                                        if (shizukuStatus.running && !shizukuStatus.permissionGranted) vm.requestShizukuPermission()
                                    }
                                    "open_storage_location" -> navigate(ActiveSubScreen.STORAGE_LOCATION)
                                    "open_cloud" -> {
                                        if (RevFeatureFlags.isCloudEnabled) {
                                            clearSubs()
                                            currentTab = 1
                                        }
                                    }
                                    else -> Unit
                                }
                            },
                            onCopyReport = {
                                healthReport?.let { rep ->
                                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(vm.buildShareableHealthReport(rep)))
                                    vm.emitMessage("Health report copied to clipboard")
                                }
                            },
                            onShareReport = {
                                healthReport?.let { rep ->
                                    val text = vm.buildShareableHealthReport(rep)
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "RevBackup Health Report")
                                        putExtra(Intent.EXTRA_TEXT, text)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(send, "Share diagnostic report")) }
                                }
                            },
                            onOpenStorageLocation = { navigate(ActiveSubScreen.STORAGE_LOCATION) },
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SWIPE_ACTIONS -> SwipeActionsEditorScreen(
                            leftActions = uiPrefs.leftSwipeActions,
                            rightActions = uiPrefs.rightSwipeActions,
                            onSave = { left, right ->
                                vm.setSwipeActions(left, right)
                            },
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.OFFLINE_MESSAGES -> OfflineMessagesViewerScreen(
                            specialBackups = systemState.specialBackups,
                            threads = automateState.offlineMessageThreads,
                            messagesByThread = automateState.offlineMessagesByThread,
                            isLoading = automateState.offlineMessagesLoading,
                            error = automateState.offlineMessagesError,
                            onLoadBackup = vm::loadOfflineMessagesFromBackup,
                            onBack = { popSub() },
                            onExportThread = vm::exportOfflineThread
                        )
                        ActiveSubScreen.WALLPAPER_VIEWER -> WallpaperViewerScreen(
                            bitmap = inspectedWallpaperBitmap,
                            title = "Wallpaper Preview",
                            onBack = { popSub() },
                            onApplyWallpaper = vm::applyWallpaperFromBackup
                        )
                        ActiveSubScreen.ENCRYPTION_KEYRING -> EncryptionKeyringScreen(
                            globalPassSet = automateState.globalPassSet,
                            oldPasswords = automateState.oldPasswords,
                            config = automateState.config,
                            onSetGlobalPassphrase = vm::setGlobalPassphrase,
                            onAddOldPassword = vm::addOldPassword,
                            onRemoveOldPassword = vm::removeOldPassword,
                            onClearOldPasswords = vm::clearOldPasswords,
                            onUpdateConfig = vm::updateEngineConfig,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.MULTIPLE_BACKUPS -> MultipleBackupsStrategyScreen(
                            config = automateState.config,
                            totalBackupsCount = appsState.backups.size,
                            onUpdateConfig = vm::updateEngineConfig,
                            onBulkDelete = vm::bulkDeleteBackups,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.SPECIAL_DATA_CATALOG -> SpecialDataCatalogScreen(
                            config = automateState.config,
                            isRooted = overview.isRooted,
                            onUpdateConfig = vm::updateEngineConfig,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.BACKUP_SIZE_LIMITS -> BackupSizeLimitsScreen(
                            limits = automateState.config.perPartSizeLimits,
                            onSaveLimits = { lim ->
                                vm.updateEngineConfig { it.copy(perPartSizeLimits = lim) }
                                popSub()
                            },
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.APP_LABEL_CONFIGS -> AppLabelConfigsScreen(
                            configs = automateState.config.appLabelConfigs,
                            availableLabels = (uiPrefs.customLabels.map { it.name } + uiPrefs.appTags.values.flatten())
                                .map { it.trim() }
                                .filter { it.isNotBlank() }
                                .distinctBy { it.lowercase() }
                                .sorted(),
                            isRooted = overview.isRooted,
                            onSaveConfig = vm::saveAppLabelConfig,
                            onDeleteConfig = vm::deleteAppLabelConfig,
                            onRunConfig = vm::runAppLabelConfig,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.DIAGNOSTIC_LOGS -> DiagnosticLogsScreen(
                            logs = diagnosticLogs,
                            fgsQuota = automateState.fgsQuota,
                            persistedErrors = persistedTaskErrors,
                            onClearLogs = vm::clearDiagnosticLogs,
                            onExportLogs = vm::exportDiagnosticLogsForShare,
                            onDismissTaskError = vm::dismissPersistedTaskError,
                            onClearTaskErrors = vm::clearPersistedTaskErrors,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.LABS_TOOLS -> LabsToolsScreen(
                            isRooted = overview.isRooted,
                            config = automateState.config,
                            apps = appsState.apps,
                            savedApks = automateState.savedApks,
                            visibilityReport = automateState.packageVisibilityReport,
                            localScanReport = automateState.localBackupScanReport,
                            onUpdateConfig = vm::updateEngineConfig,
                            onRunVisibilityCheck = vm::runRawPackageVisibilityDiagnostic,
                            onScanLocalBackups = vm::runScanLocalAppBackups,
                            onClearLocalScanReport = vm::clearLocalBackupScanReport,
                            onDeleteGmsForApps = vm::deleteGmsFilesForApps,
                            onSaveApkBundle = vm::saveImportedApkBundle,
                            onInstallApkUri = vm::installApkBundleUri,
                            onDeleteSavedApk = vm::deleteSavedApk,
                            onExportSettingsJson = vm::exportPortableSettingsJson,
                            onImportSettingsJson = vm::importPortableSettingsJson,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.MANAGE_APP_LABELS -> ManageAppLabelsScreen(
                            customLabels = uiPrefs.customLabels,
                            appTags = uiPrefs.appTags,
                            apps = appsState.apps,
                            onSaveLabel = vm::saveCustomLabel,
                            onAssignAppsToLabel = vm::assignAppsToLabel,
                            onDeleteLabel = vm::deleteCustomLabel,
                            onDeleteAllLabels = vm::clearAllCustomLabels,
                            onBack = { popSub() }
                        )
                        ActiveSubScreen.BLACKLIST_SETTINGS -> BlacklistSettingsScreen(
                            apps = appsState.apps,
                            excludedPackages = automateState.config.excludedPackages,
                            onToggleExcluded = vm::toggleExcludeApp,
                            onBack = { popSub() }
                        )
                            }
                            }
                            }
                        }
                        if (LocalIsM3Expressive.current) {
                            M3ExpressiveSnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                            )
                        } else {
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .navigationBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            ) { data ->
                                Snackbar(
                                    snackbarData = data,
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    contentColor = MaterialTheme.colorScheme.onSurface,
                                    shape = RoundedCornerShape(14.dp)
                                )
                            }
                        }
                    }
                }
            }

            ShellLayer.MAIN_TABS -> {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useRail = maxWidth >= 600.dp

                    Scaffold(
                        containerColor = MaterialTheme.colorScheme.background,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        bottomBar = {
                            if (!useRail) {
                                FullWidthBottomNavBar(
                                    tabs = tabs,
                                    selectedIndex = currentTab,
                                    onSelect = { currentTab = it }
                                )
                            }
                        },
                        snackbarHost = {
                            if (LocalIsM3Expressive.current) {
                                M3ExpressiveSnackbarHost(hostState = snackbarHostState)
                            } else {
                                SnackbarHost(hostState = snackbarHostState) { data ->
                                    Snackbar(
                                        snackbarData = data,
                                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        contentColor = MaterialTheme.colorScheme.onSurface,
                                        shape = RoundedCornerShape(14.dp)
                                    )
                                }
                            }
                        }
                    ) { innerPadding ->
                        val isExpressiveShell = LocalIsM3Expressive.current
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(innerPadding)
                                .statusBarsPadding()
                        ) {
                            if (useRail) {
                                NavigationRail(
                                    containerColor = if (isExpressiveShell) {
                                        MaterialTheme.colorScheme.surfaceContainerLow
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainer
                                    }
                                ) {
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
                                            label = {
                                                Text(
                                                    text = tab.label,
                                                    style = if (isExpressiveShell && selected) {
                                                        MaterialTheme.emphasizedTypography.labelMedium
                                                    } else {
                                                        MaterialTheme.typography.labelMedium
                                                    }
                                                )
                                            },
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
                                            AnimatedContent(
                                                targetState = currentTab,
                                                transitionSpec = { RevMotion.fadeThrough() },
                                                label = "tab_fade_through"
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
                                                        onNavigate = ::handleHomeDestination,
                                                        onCancelOp = vm::cancelOperation,
                                                        onDismissOp = vm::dismissCompletedOp,
                                                        onInspectProgress = vm::openOperationProgressOverlay,
                                                        onVerifyAllBackups = vm::startVerifyAllBackups,
                                                        pinnedQuickActions = uiPrefs.pinnedQuickActions,
                                                        onRunPinnedAction = { key ->
                                                            when (key) {
                                                                "backup_pending" -> handleHomeDestination(HomeDestination.APPS_UNBACKED)
                                                                "backup_updated" -> handleHomeDestination(HomeDestination.APPS_UPDATED)
                                                                "restore_missing" -> handleHomeDestination(HomeDestination.APPS_NOT_INSTALLED)
                                                                "delete_missing" -> vm.deleteMissingAppBackups()
                                                                "sync_cloud" -> { if (RevFeatureFlags.isCloudEnabled) currentTab = 1 }
                                                                else -> navigate(ActiveSubScreen.APPS_QUICK_ACTIONS)
                                                            }
                                                        }
                                                    )
                                                    1 -> if (RevFeatureFlags.isCloudEnabled) CloudScreen(
                                                        state = cloudState,
                                                        isRooted = overview.isRooted,
                                                        onAddDestination = vm::addDestination,
                                                        volumes = systemState.volumes,
                                                        currentBrowsePath = systemState.currentBrowsePath,
                                                        parentBrowsePath = systemState.parentBrowsePath,
                                                        directoryEntries = systemState.directoryEntries,
                                                        onBrowseDirectory = vm::browseDirectory,
                                                        onCreateDirectory = vm::createDirectory,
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
                                                        onOpenTelegram = { navigate(ActiveSubScreen.TELEGRAM) },
                                                        onOpenMigrate = { navigate(ActiveSubScreen.MIGRATE) },
                                                        onOpenRestoreApps = {
                                                            vm.enterAppsMode(AppsScreenMode.RESTORE_ALL_APPS)
                                                            navigate(ActiveSubScreen.APPS)
                                                        },
                                                        autoCloudUpload = uiPrefs.autoCloudUpload,
                                                        autoCloudWifiOnly = uiPrefs.autoCloudWifiOnly,
                                                        onToggleAutoCloudUpload = vm::setAutoCloudUpload,
                                                        onToggleAutoCloudWifiOnly = vm::setAutoCloudWifiOnly,
                                                        onRunCloudDiagnostics = vm::runCloudDiagnostics,
                                                        onClearCloudDiagnostics = vm::clearCloudDiagnostics,
                                                        onScanCloudOrphans = vm::scanCloudOrphans,
                                                        onDeleteCloudOrphans = vm::deleteCloudOrphans,
                                                        onClearCloudOrphans = vm::clearCloudOrphans,
                                                        onDownloadAndRestoreRclone = vm::downloadAndRestoreCloudBackup,
                                                        onDownloadAndRestoreTelegram = vm::downloadAndRestoreTelegramBackup,
                                                        onClearCloudStatus = vm::clearCloudStatus
                                                    )
                                                    2 -> SchedulesScreen(
                                                        schedules = automateState.schedules,
                                                        scheduleNotices = automateState.scheduleNotices,
                                                        destinations = cloudState.destinations,
                                                        installedApps = appsState.apps,
                                                        appTags = uiPrefs.appTags,
                                                        appLabelConfigs = automateState.config.appLabelConfigs,
                                                        users = overview.users,
                                                        isRooted = overview.isRooted,
                                                        config = automateState.config,
                                                        onSave = vm::saveSchedule,
                                                        onDelete = vm::deleteSchedule,
                                                        onRunNow = vm::runScheduleNow,
                                                        onReorderSchedules = vm::reorderSchedules,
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
                                                        onOpenMigrate = { navigate(ActiveSubScreen.MIGRATE) },
                                                        onOpenDeviceBt = {
                                                            toolInitialTab = 0
                                                            specialFocus = SpecialFocusPreset.DEVICE_BT
                                                            navigate(ActiveSubScreen.SPECIAL)
                                                        },
                                                        onOpenAdbTree = { navigate(ActiveSubScreen.ADB) },
                                                        onOpenUnbackedApps = { handleHomeDestination(HomeDestination.APPS_UNBACKED) },
                                                        onOpenCloud = { currentTab = 1 },
                                                        onRequestShizuku = vm::requestShizukuPermission,
                                                        onSetPreferredAccessMode = vm::setPreferredAccessMode,
                                                        onOpenStoragePicker = { navigate(ActiveSubScreen.STORAGE_LOCATION) },
                                                        onOpenActivityLog = { navigate(ActiveSubScreen.ACTIVITY_LOG) },
                                                        onOpenSysMount = { navigate(ActiveSubScreen.SYS_MOUNT) },
                                                        onOpenAppsSettings = { navigate(ActiveSubScreen.SETTINGS_APPS) },
                                                        onOpenMessagesSettings = { navigate(ActiveSubScreen.SETTINGS_MESSAGES) },
                                                        onOpenCallLogsSettings = { navigate(ActiveSubScreen.SETTINGS_CALL_LOGS) },
                                                        onOpenFolderSettings = { navigate(ActiveSubScreen.SETTINGS_FOLDERS) },
                                                        onOpenEncryptionSettings = { navigate(ActiveSubScreen.SETTINGS_ENCRYPTION) },
                                                        onOpenManageSpace = { navigate(ActiveSubScreen.SETTINGS_MANAGE_SPACE) },
                                                        onOpenHealthCheck = { navigate(ActiveSubScreen.SETTINGS_HEALTH) },
                                                        onOpenAdvancedSettings = { navigate(ActiveSubScreen.ADVANCED_SETTINGS) },
                                                        onOpenUpdatesAbout = { navigate(ActiveSubScreen.UPDATES_ABOUT) },
                                                        onOpenMessagesBackup = {
                                                            toolInitialTab = 0
                                                            specialFocus = SpecialFocusPreset.MESSAGES
                                                            navigate(ActiveSubScreen.SPECIAL)
                                                        },
                                                        onOpenFoldersBackup = {
                                                            toolInitialTab = 0
                                                            navigate(ActiveSubScreen.PATHS)
                                                        },
                                                        onOpenTelegramCloud = { navigate(ActiveSubScreen.TELEGRAM) },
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
                                                        },
                                                        onOpenSwipeActions = { navigate(ActiveSubScreen.SWIPE_ACTIONS) },
                                                        onOpenAppLabelConfigs = { navigate(ActiveSubScreen.APP_LABEL_CONFIGS) },
                                                        onOpenMultipleBackups = { navigate(ActiveSubScreen.MULTIPLE_BACKUPS) },
                                                        onOpenBackupSizeLimits = { navigate(ActiveSubScreen.BACKUP_SIZE_LIMITS) },
                                                        onOpenSpecialDataCatalog = { navigate(ActiveSubScreen.SPECIAL_DATA_CATALOG) },
                                                        onOpenEncryptionKeyring = { navigate(ActiveSubScreen.ENCRYPTION_KEYRING) },
                                                        onOpenDiagnosticLogs = { navigate(ActiveSubScreen.DIAGNOSTIC_LOGS) },
                                                        onOpenLabsTools = { navigate(ActiveSubScreen.LABS_TOOLS) },
                                                        onSetReduceMotion = vm::setReduceMotion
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

