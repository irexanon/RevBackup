package com.revbackup.app.ui.screens

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.PlaylistAddCheck
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.viewmodel.AppFilter
import com.revbackup.app.ui.viewmodel.AppSortOrder
import com.revbackup.app.ui.viewmodel.AppsScreenMode
import com.revbackup.app.ui.viewmodel.AppsUiState
import com.revbackup.app.ui.viewmodel.CloudRestoreFilter
import com.revbackup.app.ui.viewmodel.CloudUiState
import androidx.compose.foundation.lazy.rememberLazyListState
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.data.preferences.CustomAppLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AppsScreen(
    state: AppsUiState,
    users: List<AndroidUser>,
    destinations: List<DestinationConfig>,
    isRooted: Boolean,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    presets: List<BackupPreset> = emptyList(),
    appTags: Map<String, List<String>> = emptyMap(),
    getCachedAppIcon: (String) -> Bitmap?,
    loadAppIconAsync: suspend (String) -> Bitmap?,
    onBackFromMode: () -> Unit,
    onWorkModeTabChange: (Int) -> Unit = {},
    onOpenCloudSyncedApps: () -> Unit = {},
    onSearchChange: (String) -> Unit,
    onSearchBarToggle: (Boolean) -> Unit,
    onFilterChange: (AppFilter) -> Unit,
    onSortChange: (AppSortOrder) -> Unit,
    onUserSelect: (Int) -> Unit,
    onRefresh: () -> Unit,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onSelectUnbacked: () -> Unit,
    onClearSelection: () -> Unit,
    onInspectApp: (AppEntry?) -> Unit,
    onStartBatchBackup: (BackupRequest) -> Unit,
    onStartBatchRestore: (
        passphrase: String,
        spoofInstaller: Boolean,
        includeSsaid: Boolean,
        ssaidPackages: List<String>,
        includeNetpolicy: Boolean,
        dataOnly: Boolean
    ) -> Unit,
    onToggleExclude: (String) -> Unit,
    onApplyInstallSource: (String, String) -> Unit,
    onMountApp: (String, Boolean) -> Unit,
    onSetAppTags: (String, String) -> Unit = { _, _ -> },
    onSelectAppsByTag: (String) -> Unit = {},
    onInstallApkBundle: (Uri) -> Unit = {},
    leftSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.BACKUP, AppSwipeAction.LABELS),
    rightSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.RESTORE, AppSwipeAction.FAVORITE),
    customLabels: List<CustomAppLabel> = emptyList(),
    onManageAppProcess: (String, String) -> Unit = { _, _ -> },
    onShareAppApk: (String) -> Unit = {},
    onOpenManageLabels: () -> Unit = {},
    onOpenSwipeActionsEditor: () -> Unit = {},
    onQuickSwipeBackup: (AppEntry) -> Unit = {},
    cloudState: CloudUiState = CloudUiState(),
    onRefreshCloudApps: () -> Unit = {},
    onSelectCloudDest: (String) -> Unit = {},
    onSelectCloudDeviceFolder: (String) -> Unit = {},
    onSelectCloudFilter: (CloudRestoreFilter) -> Unit = {},
    onToggleSelectCloudPackage: (String) -> Unit = {},
    onSelectAllCloudPackages: (Set<String>) -> Unit = {},
    onClearCloudSelection: () -> Unit = {},
    onOpenCloudSetup: () -> Unit = {},
    onStartCloudBatchRestore: (List<CloudAppBackupEntry>, CloudRestoreOptions) -> Unit = { _, _ -> },
    onDownloadCloudApps: (List<CloudAppBackupEntry>, Set<BackupItemType>) -> Unit = { _, _ -> },
    onDeleteCloudApps: (List<CloudAppBackupEntry>) -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val listState = rememberLazyListState()
    var isRefreshing by remember { mutableStateOf(false) }
    var showBatchBackupSheet by remember { mutableStateOf(false) }
    var showBatchRestoreDialog by remember { mutableStateOf(false) }
    var overflowExpanded by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var showModeMenu by remember { mutableStateOf(false) }
    var editingTagsForApp by remember { mutableStateOf<AppEntry?>(null) }
    var pendingSwipeChoice by remember { mutableStateOf<Pair<AppEntry, List<AppSwipeAction>>?>(null) }
    val activeLeftSwipes = remember(leftSwipeActions) {
        leftSwipeActions.filter { it != AppSwipeAction.NONE }.distinct()
    }
    val activeRightSwipes = remember(rightSwipeActions) {
        rightSwipeActions.filter { it != AppSwipeAction.NONE }.distinct()
    }
    fun executeSwipeAction(target: AppEntry, action: AppSwipeAction) {
        when (action) {
            AppSwipeAction.BACKUP -> onQuickSwipeBackup(target)
            AppSwipeAction.RESTORE -> onInspectApp(target)
            AppSwipeAction.LABELS -> editingTagsForApp = target
            AppSwipeAction.FAVORITE -> {
                val cur = appTags[target.packageName].orEmpty().toMutableList()
                if (cur.any { it.equals("Favorites", true) }) {
                    cur.removeAll { it.equals("Favorites", true) }
                } else {
                    cur.add("Favorites")
                }
                onSetAppTags(target.packageName, cur.joinToString(", "))
            }
            AppSwipeAction.LAUNCH -> {
                val launchIntent = runCatching {
                    appContext.packageManager.getLaunchIntentForPackage(target.packageName)
                }.getOrNull()
                if (launchIntent != null) {
                    runCatching { appContext.startActivity(launchIntent) }
                } else {
                    onInspectApp(target)
                }
            }
            AppSwipeAction.ENABLE_DISABLE -> {
                onManageAppProcess(target.packageName, if (target.isEnabled) "freeze" else "unfreeze")
            }
            AppSwipeAction.FORCE_STOP -> onManageAppProcess(target.packageName, "force_stop")
            AppSwipeAction.CLEAR_DATA -> onManageAppProcess(target.packageName, "clear_data")
            AppSwipeAction.UNINSTALL -> {
                runCatching {
                    val i = android.content.Intent(
                        android.content.Intent.ACTION_DELETE,
                        android.net.Uri.parse("package:${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }
            }
            AppSwipeAction.PLAY_STORE -> {
                runCatching {
                    val i = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("market://details?id=${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }.onFailure {
                    runCatching {
                        val web = android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://play.google.com/store/apps/details?id=${target.packageName}")
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        appContext.startActivity(web)
                    }
                }
            }
            AppSwipeAction.APP_INFO -> {
                runCatching {
                    val i = android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.parse("package:${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }
            }
            AppSwipeAction.SHARE_APK -> onShareAppApk(target.packageName)
            AppSwipeAction.DETAILS -> onInspectApp(target)
            AppSwipeAction.NONE -> Unit
        }
    }
    var explicitSelectMode by remember(state.screenMode) { mutableStateOf(false) }

    val apkBundlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onInstallApkBundle(uri)
    }

    val primaryFilters = remember {
        listOf(AppFilter.USER, AppFilter.BACKED_UP, AppFilter.NOT_BACKED_UP, AppFilter.SYSTEM)
    }
    val hasAdvancedFilter = state.filter !in primaryFilters || state.sortOrder != AppSortOrder.NAME || users.size > 1

    val allTags = remember(appTags) {
        appTags.values.flatten().distinct().sorted()
    }

    val inSelectionMode = state.screenMode != AppsScreenMode.LOCAL_APPS || state.selectedPackages.isNotEmpty() || explicitSelectMode
    val filtered = remember(state.apps, state.backups, state.filter, state.searchQuery, state.sortOrder, appTags) {
        state.filteredAppsWithTags(appTags)
    }
    val encryptedPackages = remember(state.backups) {
        state.backups.filter { it.encrypted }.map { it.packageName }.toSet()
    }
    val selectedEstimatedBytes = remember(state.selectedPackages, state.apps) {
        state.apps.filter { state.selectedPackages.contains(it.packageName) }.sumOf { it.apkSizeBytes }
    }

    BackHandler {
        when {
            drawerState.isOpen -> scope.launch { drawerState.close() }
            state.searchBarOpen && state.searchQuery.isNotEmpty() -> onSearchChange("")
            (state.selectedPackages.isNotEmpty() || explicitSelectMode) && state.screenMode == AppsScreenMode.LOCAL_APPS -> {
                explicitSelectMode = false
                onClearSelection()
            }
            else -> onBackFromMode()
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = false,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier
                    .widthIn(max = 300.dp)
                    .testTag("apps_filter_drawer")
            ) {
                LazyColumn(
                    contentPadding = PaddingValues(vertical = 12.dp, horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item {
                        Text(
                            text = "App Filters & Labels",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                    val drawerFilters = listOf(
                        Triple(AppFilter.USER, "User apps (${state.userAppsCount})", Icons.Rounded.Apps),
                        Triple(AppFilter.BACKED_UP, "Backed up (${state.backedUpAppsCount})", Icons.Rounded.CloudDone),
                        Triple(AppFilter.NOT_BACKED_UP, "Not backed up (${state.unbackedUserAppsCount})", Icons.Rounded.CloudOff),
                        Triple(AppFilter.UPDATED, "Updated (${state.updatedSinceBackupPackages.size})", Icons.Rounded.SystemUpdateAlt),
                        Triple(AppFilter.NOT_INSTALLED, "Not installed (${state.notInstalledBackedUpCount})", Icons.Rounded.DeleteOutline),
                        Triple(AppFilter.SYSTEM, "System apps", Icons.Rounded.Android),
                        Triple(AppFilter.SPLIT, "Split APKs", Icons.Rounded.Layers),
                        Triple(AppFilter.EXCLUDED, "Excluded / Blacklist", Icons.Rounded.Block)
                    )
                    items(drawerFilters) { (f, lbl, ic) ->
                        NavigationDrawerItem(
                            selected = state.filter == f,
                            onClick = {
                                onFilterChange(f)
                                scope.launch { drawerState.close() }
                            },
                            icon = { Icon(ic, contentDescription = null) },
                            label = { Text(lbl, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                    if (allTags.isNotEmpty()) {
                        item {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            Text(
                                text = "Labels",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                            )
                        }
                        items(allTags) { tag ->
                            NavigationDrawerItem(
                                selected = state.searchQuery.equals("#$tag", ignoreCase = true),
                                onClick = {
                                    onSearchChange("#$tag")
                                    onSearchBarToggle(true)
                                    scope.launch { drawerState.close() }
                                },
                                icon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
                                label = { Text("#$tag") }
                            )
                        }
                    }
                }
            }
        }
    ) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                val cs = MaterialTheme.colorScheme
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(cs.surface)
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            CircularIconButton(
                                icon = if (state.screenMode == AppsScreenMode.LOCAL_APPS && inSelectionMode) {
                                    Icons.Rounded.Close
                                } else {
                                    Icons.AutoMirrored.Rounded.ArrowBack
                                },
                                contentDescription = if (state.screenMode == AppsScreenMode.LOCAL_APPS && inSelectionMode) "Exit selection" else "Back",
                                onClick = {
                                    if (state.screenMode == AppsScreenMode.LOCAL_APPS && inSelectionMode) {
                                        explicitSelectMode = false
                                        onClearSelection()
                                    } else {
                                        onBackFromMode()
                                    }
                                },
                                containerColor = cs.surfaceContainerHigh,
                                contentColor = cs.onSurface,
                                size = 44.dp
                            )

                            val isRestoreMode = state.screenMode == AppsScreenMode.RESTORE_ALL_APPS
                            val isCloudMode = state.screenMode == AppsScreenMode.CLOUD_APPS
                            val canSwitchList = state.screenMode != AppsScreenMode.BACKUP_ALL_APPS
                            val cloudAppCount = remember(cloudState.deviceFilteredCloudApps) {
                                cloudState.deviceFilteredCloudApps.map { it.packageName }.distinct().size
                            }
                            val headerTitle = when (state.screenMode) {
                                AppsScreenMode.BACKUP_ALL_APPS -> "BACKUP ALL APPS"
                                AppsScreenMode.RESTORE_ALL_APPS -> "RESTORE APPS"
                                AppsScreenMode.CLOUD_APPS -> "CLOUD APPS"
                                AppsScreenMode.LOCAL_APPS -> "LOCAL APPS"
                            }
                            val headerSub = when {
                                isCloudMode && cloudState.selectedCloudPackages.isNotEmpty() ->
                                    "${cloudState.selectedCloudPackages.size} selected for cloud restore"
                                isCloudMode ->
                                    if (cloudState.isLoadingCloudApps) "Scanning cloud…"
                                    else "$cloudAppCount app${if (cloudAppCount == 1) "" else "s"} in cloud"
                                inSelectionMode || state.selectedPackages.isNotEmpty() -> {
                                        val shown = filtered.count { it.packageName in state.selectedPackages }
                                        val hidden = state.selectedPackages.size - shown
                                        "$shown/${filtered.size} selected" + if (hidden > 0) " · +$hidden hidden" else ""
                                }
                                isRestoreMode -> "${filtered.size} saved backup${if (filtered.size == 1) "" else "s"}"
                                else -> "${filtered.size} app${if (filtered.size == 1) "" else "s"}"
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(enabled = canSwitchList) {
                                        showModeMenu = true
                                    }
                                    .padding(vertical = 2.dp)
                                    .testTag("apps_mode_dropdown_trigger"),
                                verticalArrangement = Arrangement.spacedBy(1.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = headerTitle,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (canSwitchList) {
                                        Icon(
                                            imageVector = Icons.Rounded.ArrowDropDown,
                                            contentDescription = "Choose app list",
                                            tint = cs.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        // Swift-style list switcher: Local apps / Device backups / Cloud synced apps.
                                        DropdownMenu(expanded = showModeMenu, onDismissRequest = { showModeMenu = false }) {
                                            DropdownMenuItem(
                                                text = { Text("Local apps") },
                                                leadingIcon = {
                                                    Icon(
                                                        if (state.screenMode == AppsScreenMode.LOCAL_APPS) Icons.Rounded.Check else Icons.Rounded.Apps,
                                                        contentDescription = null
                                                    )
                                                },
                                                onClick = { showModeMenu = false; onWorkModeTabChange(0) }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Device backups (${state.backedUpAppsCount})") },
                                                leadingIcon = {
                                                    Icon(
                                                        if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) Icons.Rounded.Check else Icons.Rounded.PhoneAndroid,
                                                        contentDescription = null
                                                    )
                                                },
                                                onClick = { showModeMenu = false; onWorkModeTabChange(1) }
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        if (cloudAppCount > 0) "Cloud synced apps ($cloudAppCount)"
                                                        else "Cloud synced apps"
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        if (state.screenMode == AppsScreenMode.CLOUD_APPS) Icons.Rounded.Check else Icons.Rounded.CloudDone,
                                                        contentDescription = null
                                                    )
                                                },
                                                onClick = { showModeMenu = false; onOpenCloudSyncedApps() }
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = headerSub,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                    color = if (inSelectionMode || state.selectedPackages.isNotEmpty()) cs.primary
                                    else cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            CircularIconButton(
                                icon = Icons.Rounded.Search,
                                contentDescription = if (state.searchBarOpen) "Hide search" else "Search apps",
                                onClick = {
                                    if (state.searchBarOpen && state.searchQuery.isEmpty()) {
                                        onSearchBarToggle(false)
                                    } else if (state.searchBarOpen) {
                                        onSearchChange("")
                                        onSearchBarToggle(false)
                                    } else {
                                        onSearchBarToggle(true)
                                    }
                                },
                                containerColor = if (state.searchBarOpen) cs.primary else cs.surfaceContainerHigh,
                                contentColor = if (state.searchBarOpen) cs.onPrimary else cs.onSurface,
                                size = 40.dp,
                                modifier = Modifier.testTag("apps_toggle_search_button")
                            )

                            CircularIconButton(
                                icon = Icons.Rounded.FilterList,
                                contentDescription = "Filter and sort apps",
                                onClick = { showFilterSheet = true },
                                containerColor = if (hasAdvancedFilter) cs.primary else cs.surfaceContainerHigh,
                                contentColor = if (hasAdvancedFilter) cs.onPrimary else cs.onSurface,
                                size = 40.dp,
                                modifier = Modifier.testTag("apps_filter_sheet_button")
                            )

                            Box {
                                CircularIconButton(
                                    icon = Icons.Rounded.MoreVert,
                                    contentDescription = "Sort and options",
                                    onClick = { overflowExpanded = true },
                                    containerColor = cs.surfaceContainerHigh,
                                    contentColor = cs.onSurface,
                                    size = 40.dp,
                                    modifier = Modifier.testTag("apps_sort_button")
                                )
                                DropdownMenu(expanded = overflowExpanded, onDismissRequest = { overflowExpanded = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Install APK / Bundle (.apks/.xapk)") },
                                        leadingIcon = { Icon(Icons.Rounded.InstallMobile, contentDescription = null) },
                                        onClick = {
                                            overflowExpanded = false
                                            apkBundlePicker.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream", "*/*"))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) "Show installed apps"
                                                else "Show restore list (${state.backedUpAppsCount})"
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) Icons.Rounded.Apps else Icons.Rounded.Restore,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            overflowExpanded = false
                                            explicitSelectMode = false
                                            onWorkModeTabChange(if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) 0 else 1)
                                        }
                                    )
                                    HorizontalDivider()
                                    if (!inSelectionMode && filtered.isNotEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text("Select multiple apps") },
                                            leadingIcon = { Icon(Icons.Rounded.Checklist, contentDescription = null) },
                                            onClick = { overflowExpanded = false; explicitSelectMode = true }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Select not backed up") },
                                            leadingIcon = { Icon(Icons.Rounded.SelectAll, contentDescription = null) },
                                            onClick = { overflowExpanded = false; onSelectUnbacked() }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Filter & sort…") },
                                        leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                                        onClick = { overflowExpanded = false; showFilterSheet = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Customize swipe actions") },
                                        leadingIcon = { Icon(Icons.Rounded.Swipe, contentDescription = null) },
                                        onClick = { overflowExpanded = false; onOpenSwipeActionsEditor() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Refresh app list") },
                                        leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                                        onClick = { overflowExpanded = false; onRefresh() }
                                    )
                                }
                            }
                        }
                    }

                    // Expandable Search Pill (clean Swift-style header)
                    AnimatedVisibility(visible = state.searchBarOpen || state.searchQuery.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp)
                                .height(44.dp)
                                .testTag("apps_search_input"),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 16.dp, end = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(
                                    Icons.Rounded.Search,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp)
                                )
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (state.searchQuery.isEmpty()) {
                                        Text(
                                            text = "Search apps, package or #tag",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    BasicTextField(
                                        value = state.searchQuery,
                                        onValueChange = { onSearchChange(it) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                                            color = MaterialTheme.colorScheme.onSurface
                                        ),
                                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        onSearchChange("")
                                        onSearchBarToggle(false)
                                    },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Rounded.Clear, contentDescription = "Close search", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }

                    // Local Apps & Device Backups remain strictly separate from the dedicated CloudAppsScreen.

                    // Clean Horizontal Filter Chips (Contextual for Back up vs Restore)
                    if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) {
                        val restoreFilters = remember {
                            listOf(AppFilter.BACKED_UP, AppFilter.NOT_INSTALLED)
                        }
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            items(restoreFilters, key = { it.name }) { f ->
                                val selected = state.filter == f
                                val labelText = when (f) {
                                    AppFilter.BACKED_UP -> if (state.backedUpAppsCount > 0) "All saved (${state.backedUpAppsCount})" else "All saved"
                                    AppFilter.NOT_INSTALLED -> if (state.notInstalledBackedUpCount > 0) "Not installed (${state.notInstalledBackedUpCount})" else "Not installed"
                                    else -> f.label
                                }
                                FilterChip(
                                    selected = selected,
                                    onClick = { onFilterChange(f) },
                                    shape = RoundedCornerShape(10.dp),
                                    leadingIcon = if (selected) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    label = {
                                        Text(
                                            text = labelText,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    },
                                    modifier = Modifier.testTag("apps_restore_filter_${f.name.lowercase()}")
                                )
                            }
                        }
                    } else if (state.screenMode == AppsScreenMode.LOCAL_APPS) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            items(primaryFilters, key = { it.name }) { f ->
                                val selected = state.filter == f
                                val suffix = when (f) {
                                    AppFilter.USER -> if (state.userAppsCount > 0) " (${state.userAppsCount})" else ""
                                    AppFilter.BACKED_UP -> if (state.backedUpAppsCount > 0) " (${state.backedUpAppsCount})" else ""
                                    AppFilter.NOT_BACKED_UP -> if (state.unbackedUserAppsCount > 0) " (${state.unbackedUserAppsCount})" else ""
                                    else -> ""
                                }
                                FilterChip(
                                    selected = selected,
                                    onClick = { onFilterChange(f) },
                                    shape = RoundedCornerShape(10.dp),
                                    leadingIcon = if (selected) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    label = {
                                        Text(
                                            text = "${f.label}$suffix",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    },
                                    modifier = Modifier.testTag("apps_filter_${f.name.lowercase()}")
                                )
                            }
                        }

                        if (state.filter !in primaryFilters) {
                            val activeCount = when (state.filter) {
                                AppFilter.UPDATED -> " (${state.updatedSinceBackupPackages.size})"
                                AppFilter.NOT_INSTALLED -> " (${state.notInstalledBackedUpCount})"
                                else -> ""
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                InputChip(
                                    selected = true,
                                    onClick = { showFilterSheet = true },
                                    shape = CircleShape,
                                    leadingIcon = {
                                        Icon(Icons.Rounded.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    label = {
                                        Text("Filter: ${state.filter.label}$activeCount")
                                    },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Reset filter",
                                            modifier = Modifier
                                                .size(16.dp)
                                                .clickable { onFilterChange(AppFilter.USER) }
                                        )
                                    }
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
                )

                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = {
                        scope.launch {
                            isRefreshing = true
                            onRefresh()
                            delay(450)
                            isRefreshing = false
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    if (state.isLoading) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(7) {
                                AppRowSkeleton()
                            }
                        }
                    } else if (filtered.isEmpty()) {
                        val emptyTitle = when (state.filter) {
                            AppFilter.BACKED_UP -> "No saved backups yet"
                            AppFilter.NOT_BACKED_UP -> "Every user app is backed up"
                            AppFilter.UPDATED -> "All apps are up to date"
                            AppFilter.NOT_INSTALLED -> "No uninstalled app backups"
                            AppFilter.EXCLUDED -> "No skipped apps"
                            AppFilter.SPLIT -> "No split APK apps found"
                            else -> "No matching apps"
                        }
                        val emptySubtitle = when (state.filter) {
                            AppFilter.BACKED_UP -> "Select any app from User apps to create your first backup."
                            AppFilter.NOT_BACKED_UP -> "Nice! All your user apps already have a saved backup."
                            AppFilter.UPDATED -> "None of your backed-up apps have newer versions waiting."
                            AppFilter.NOT_INSTALLED -> "Apps you backed up and later uninstalled will appear here for 1-tap restore."
                            AppFilter.EXCLUDED -> "Apps you choose to skip from auto-backups appear here."
                            else -> "Try clearing the search query or switching filter."
                        }
                        val emptyCta = when (state.filter) {
                            AppFilter.BACKED_UP, AppFilter.UPDATED, AppFilter.NOT_INSTALLED, AppFilter.EXCLUDED -> "Show User Apps"
                            AppFilter.NOT_BACKED_UP -> "View Saved Backups"
                            else -> "Show All Apps"
                        }
                        EmptyVaultState(
                            icon = if (state.filter == AppFilter.NOT_BACKED_UP || state.filter == AppFilter.UPDATED) Icons.Rounded.Verified else Icons.Rounded.Apps,
                            title = emptyTitle,
                            subtitle = emptySubtitle,
                            actionLabel = emptyCta,
                            onAction = {
                                onSearchChange("")
                                onFilterChange(
                                    when (state.filter) {
                                        AppFilter.BACKED_UP, AppFilter.UPDATED, AppFilter.NOT_INSTALLED, AppFilter.EXCLUDED -> AppFilter.USER
                                        AppFilter.NOT_BACKED_UP -> AppFilter.BACKED_UP
                                        else -> AppFilter.ALL
                                    }
                                )
                            }
                        )
                    } else {
                        val cs = MaterialTheme.colorScheme
                        Box(modifier = Modifier.fillMaxSize()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("apps_lazy_list"),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = if (filtered.size >= 18) 30.dp else 16.dp,
                                top = 6.dp,
                                bottom = 104.dp
                            ),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            itemsIndexed(
                                items = filtered,
                                key = { _, it -> "${it.userId}:${it.packageName}" },
                                contentType = { _, _ -> "stitch_app_row" }
                            ) { index, app ->
                                val swipeState = rememberSwipeToDismissBoxState(
                                    confirmValueChange = { value ->
                                        when (value) {
                                            SwipeToDismissBoxValue.StartToEnd -> {
                                                if (activeRightSwipes.size == 1) {
                                                    executeSwipeAction(app, activeRightSwipes.first())
                                                } else if (activeRightSwipes.size > 1) {
                                                    pendingSwipeChoice = app to activeRightSwipes
                                                }
                                                false
                                            }
                                            SwipeToDismissBoxValue.EndToStart -> {
                                                if (activeLeftSwipes.size == 1) {
                                                    executeSwipeAction(app, activeLeftSwipes.first())
                                                } else if (activeLeftSwipes.size > 1) {
                                                    pendingSwipeChoice = app to activeLeftSwipes
                                                }
                                                false
                                            }
                                            SwipeToDismissBoxValue.Settled -> false
                                        }
                                    }
                                )
                                val isSelected = state.selectedPackages.contains(app.packageName)
                                val isEncrypted = encryptedPackages.contains(app.packageName)
                                val iconBmp by produceState(
                                    initialValue = getCachedAppIcon(app.packageName),
                                    key1 = app.packageName
                                ) {
                                    if (value == null) value = loadAppIconAsync(app.packageName)
                                }
                                var itemMenuOpen by remember { mutableStateOf(false) }

                                val segShape = RoundedCornerShape(18.dp)
                                val rowBg by animateColorAsState(
                                    targetValue = if (isSelected) cs.secondaryContainer else cs.surfaceContainer,
                                    animationSpec = tween(durationMillis = 140),
                                    label = "app_row_bg"
                                )
                                val metaColor = if (isSelected) cs.onSecondaryContainer else cs.onSurfaceVariant

                                SwipeToDismissBox(
                                    state = swipeState,
                                    enableDismissFromStartToEnd = !inSelectionMode && activeRightSwipes.isNotEmpty(),
                                    enableDismissFromEndToStart = !inSelectionMode && activeLeftSwipes.isNotEmpty(),
                                    backgroundContent = {
                                        val isStart = swipeState.dismissDirection == SwipeToDismissBoxValue.StartToEnd
                                        val acts = if (isStart) activeRightSwipes else activeLeftSwipes
                                        val fg = if (isStart) cs.onPrimaryContainer else cs.onSecondaryContainer
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(segShape)
                                                .background(if (isStart) cs.primaryContainer else cs.secondaryContainer)
                                                .padding(horizontal = 18.dp),
                                            contentAlignment = if (isStart) Alignment.CenterStart else Alignment.CenterEnd
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                acts.forEachIndexed { actIdx, act ->
                                                    if (actIdx > 0) {
                                                        Text("·", color = fg.copy(alpha = 0.6f), fontWeight = FontWeight.Bold)
                                                    }
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = swipeActionIcon(act),
                                                            contentDescription = null,
                                                            tint = fg,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                        Text(
                                                            text = act.label,
                                                            style = MaterialTheme.typography.labelLarge,
                                                            fontWeight = FontWeight.Bold,
                                                            color = fg
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                ) {
                                Surface(
                                    shape = segShape,
                                    color = rowBg,
                                    modifier = Modifier
                                        .animateItem()
                                        .fillMaxWidth()
                                        .clip(segShape)
                                        .combinedClickable(
                                            onClick = {
                                                if (inSelectionMode) {
                                                    onToggleSelect(app.packageName)
                                                } else {
                                                    onInspectApp(app)
                                                }
                                            },
                                            onLongClick = {
                                                explicitSelectMode = true
                                                onToggleSelect(app.packageName)
                                            }
                                        )
                                        .testTag("app_card_${app.packageName}")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(16.dp))
                                                .clickable {
                                                    explicitSelectMode = true
                                                    onToggleSelect(app.packageName)
                                                }
                                        ) {
                                            AppIconBadge(bitmap = iconBmp, label = app.label, size = 48.dp)
                                        }

                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            val metaStatus = when {
                                                !app.isEnabled -> "Disabled"
                                                app.excluded -> "Excluded"
                                                !app.isInstalled -> "Uninstalled"
                                                state.updatedSinceBackupPackages.contains(app.packageName) -> "Updated"
                                                else -> null
                                            }
                                            val statusColor = when (metaStatus) {
                                                "Disabled" -> Color(0xFFFFB74D)
                                                "Excluded" -> cs.error
                                                else -> cs.tertiary
                                            }
                                            Text(
                                                text = buildAnnotatedString {
                                                    if (metaStatus != null) {
                                                        withStyle(SpanStyle(color = statusColor, fontWeight = FontWeight.SemiBold)) {
                                                            append(metaStatus)
                                                        }
                                                        append(" • ")
                                                    }
                                                    append(app.packageName)
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = metaColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )

                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    text = app.label,
                                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                    color = cs.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false)
                                                )
                                                if (isEncrypted) {
                                                    Icon(
                                                        Icons.Rounded.Lock,
                                                        contentDescription = "Encrypted",
                                                        tint = vault.verified,
                                                        modifier = Modifier.size(14.dp)
                                                    )
                                                }
                                            }

                                            val friendlyDate = formatFriendlyTimestamp(app.latestBackupAt)
                                            val backupLine = when {
                                                app.backupCount > 0 && friendlyDate.isNotBlank() -> "Last backup: $friendlyDate"
                                                app.backupCount > 0 -> "Last backup: ${app.backupCount} saved"
                                                else -> "No backup on device"
                                            }
                                            Text(
                                                text = backupLine,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (app.backupCount > 0) vault.verified else metaColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )

                                            val tagsForApp = appTags[app.packageName].orEmpty()
                                            if (tagsForApp.isNotEmpty() || app.isSplitApk) {
                                                Row(
                                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    if (app.isSplitApk) {
                                                        Surface(
                                                            shape = CircleShape,
                                                            color = cs.surfaceContainerHigh
                                                        ) {
                                                            Text(
                                                                text = "Split APK",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = cs.onSurfaceVariant,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                                                            )
                                                        }
                                                    }
                                                    tagsForApp.take(2).forEach { tag ->
                                                        val lblDef = customLabels.firstOrNull { it.name.equals(tag, ignoreCase = true) }
                                                        val pillBg = lblDef?.let { Color(it.colorHex) } ?: cs.primaryContainer
                                                        val pillFg = if (lblDef != null) {
                                                            if (isLightColor(pillBg)) Color(0xFF121417) else Color.White
                                                        } else cs.onPrimaryContainer
                                                        Surface(
                                                            shape = RoundedCornerShape(6.dp),
                                                            color = pillBg
                                                        ) {
                                                            Text(
                                                                text = tag,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = pillFg,
                                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }

                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) {
                                                IconButton(
                                                    onClick = { onInspectApp(app) },
                                                    modifier = Modifier
                                                        .minimumInteractiveComponentSize()
                                                        .testTag("app_versions_${app.packageName}")
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.History,
                                                        contentDescription = "Choose backup version or options",
                                                        tint = cs.onSurfaceVariant,
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                }
                                            }
                                            if (inSelectionMode) {
                                                Icon(
                                                    imageVector = if (isSelected) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                                    contentDescription = if (isSelected) "Selected" else "Not selected",
                                                    tint = if (isSelected) cs.primary else cs.onSurfaceVariant,
                                                    modifier = Modifier.size(24.dp)
                                                )
                                            } else if (state.screenMode == AppsScreenMode.LOCAL_APPS) {
                                                Box {
                                                    IconButton(
                                                        onClick = { itemMenuOpen = true },
                                                        modifier = Modifier.minimumInteractiveComponentSize()
                                                    ) {
                                                        Icon(
                                                            Icons.Rounded.MoreVert,
                                                            contentDescription = "App actions",
                                                            tint = cs.onSurfaceVariant,
                                                            modifier = Modifier.size(20.dp)
                                                        )
                                                    }
                                                    DropdownMenu(
                                                        expanded = itemMenuOpen,
                                                        onDismissRequest = { itemMenuOpen = false }
                                                    ) {
                                                        DropdownMenuItem(
                                                            text = { Text("Open app backups") },
                                                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null) },
                                                            onClick = { itemMenuOpen = false; onInspectApp(app) }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text(if (isSelected) "Deselect" else "Select for batch") },
                                                            leadingIcon = { Icon(Icons.Rounded.CheckCircleOutline, contentDescription = null) },
                                                            onClick = { itemMenuOpen = false; onToggleSelect(app.packageName) }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text("Edit app tags") },
                                                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
                                                            onClick = { itemMenuOpen = false; editingTagsForApp = app }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text(if (app.excluded) "Include in auto backup" else "Skip in auto backup") },
                                                            leadingIcon = { Icon(Icons.Rounded.Block, contentDescription = null) },
                                                            onClick = { itemMenuOpen = false; onToggleExclude(app.packageName) }
                                                        )
                                                        if (isRooted && app.isInstalled) {
                                                            HorizontalDivider()
                                                            DropdownMenuItem(
                                                                text = { Text("Fix Play Store link") },
                                                                leadingIcon = { Icon(Icons.Rounded.Shop, contentDescription = null) },
                                                                onClick = { itemMenuOpen = false; onApplyInstallSource(app.packageName, "store") }
                                                            )
                                                            DropdownMenuItem(
                                                                text = { Text("Make System App") },
                                                                leadingIcon = { Icon(Icons.Rounded.Layers, contentDescription = null) },
                                                                onClick = { itemMenuOpen = false; onMountApp(app.packageName, false) }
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
                        AlphabetFastScroller(
                            listState = listState,
                            itemLabels = filtered.map { it.label }
                        )
                        }
                    }
                }
            }

            // Stitch Floating M3 Expressive Extended FAB / Batch Action Dock
            run {
            val csDock = MaterialTheme.colorScheme
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 16.dp, bottom = 20.dp)
            ) {
                if (state.selectedPackages.isEmpty()) {
                    if (inSelectionMode && filtered.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SmallFloatingActionButton(
                                onClick = {
                                    explicitSelectMode = false
                                    onClearSelection()
                                },
                                shape = CircleShape,
                                containerColor = csDock.surfaceContainerHighest,
                                contentColor = csDock.onSurface,
                                modifier = Modifier
                                    .size(48.dp)
                                    .testTag("apps_dock_cancel_select")
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Exit selection")
                            }
                            ExtendedFloatingActionButton(
                                onClick = onSelectAll,
                                shape = RoundedCornerShape(24.dp),
                                containerColor = csDock.primary,
                                contentColor = csDock.onPrimary,
                                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                                modifier = Modifier.testTag("apps_dock_select_all"),
                                icon = {
                                    Icon(
                                        imageVector = Icons.Rounded.DoneAll,
                                        contentDescription = null
                                    )
                                },
                                text = {
                                    Text("Select all (${filtered.size})", fontWeight = FontWeight.SemiBold)
                                }
                            )
                        }
                    } else if (state.screenMode == AppsScreenMode.LOCAL_APPS && filtered.isNotEmpty()) {
                        ExtendedFloatingActionButton(
                            onClick = { explicitSelectMode = true },
                            shape = RoundedCornerShape(24.dp),
                            containerColor = csDock.primary,
                            contentColor = csDock.onPrimary,
                            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                            icon = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.PlaylistAddCheck,
                                    contentDescription = null
                                )
                            },
                            text = {
                                Text("Batch actions", fontWeight = FontWeight.SemiBold)
                            }
                        )
                    }
                } else {
                    val count = state.selectedPackages.size
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SmallFloatingActionButton(
                            onClick = {
                                explicitSelectMode = false
                                onClearSelection()
                            },
                            shape = CircleShape,
                            containerColor = csDock.surfaceContainerHighest,
                            contentColor = csDock.onSurface,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("apps_dock_clear")
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Clear selection")
                        }
                        if (state.screenMode == AppsScreenMode.LOCAL_APPS) {
                            SmallFloatingActionButton(
                                onClick = { showBatchRestoreDialog = true },
                                shape = CircleShape,
                                containerColor = csDock.secondaryContainer,
                                contentColor = csDock.onSecondaryContainer,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(Icons.Rounded.Restore, contentDescription = "Restore $count selected apps")
                            }
                        }
                        ExtendedFloatingActionButton(
                            onClick = {
                                if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) {
                                    showBatchRestoreDialog = true
                                } else {
                                    showBatchBackupSheet = true
                                }
                            },
                            shape = RoundedCornerShape(24.dp),
                            containerColor = csDock.primary,
                            contentColor = csDock.onPrimary,
                            elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                            modifier = Modifier.testTag("batch_backup_button"),
                            icon = {
                                Icon(
                                    imageVector = if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) Icons.Rounded.Restore else Icons.Rounded.Edit,
                                    contentDescription = null
                                )
                            },
                            text = {
                                Text(
                                    text = if (state.screenMode == AppsScreenMode.RESTORE_ALL_APPS) "Restore options" else "Backup options",
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        )
                    }
                }
            }
            }
        }
    }
    }

    if (showFilterSheet) {
        ModalBottomSheet(
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            onDismissRequest = { showFilterSheet = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Filter & Sort",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    TextButton(
                        onClick = {
                            onFilterChange(AppFilter.USER)
                            onSortChange(AppSortOrder.NAME)
                            showFilterSheet = false
                        }
                    ) {
                        Text("Reset")
                    }
                }

                if (state.screenMode == AppsScreenMode.LOCAL_APPS) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "More views",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        val secondaryFilters = listOf(
                            AppFilter.ALL,
                            AppFilter.UPDATED,
                            AppFilter.NOT_INSTALLED,
                            AppFilter.SPLIT,
                            AppFilter.EXCLUDED
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            secondaryFilters.forEach { f ->
                                val selected = state.filter == f
                                val suffix = when (f) {
                                    AppFilter.UPDATED -> if (state.updatedSinceBackupPackages.isNotEmpty()) " (${state.updatedSinceBackupPackages.size})" else ""
                                    AppFilter.NOT_INSTALLED -> if (state.notInstalledBackedUpCount > 0) " (${state.notInstalledBackedUpCount})" else ""
                                    else -> ""
                                }
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        onFilterChange(f)
                                        showFilterSheet = false
                                    },
                                    shape = CircleShape,
                                    leadingIcon = if (selected) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    label = { Text("${f.label}$suffix") }
                                )
                            }
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Sort by",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AppSortOrder.entries.forEach { order ->
                            val selected = state.sortOrder == order
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    onSortChange(order)
                                    showFilterSheet = false
                                },
                                shape = CircleShape,
                                leadingIcon = if (selected) {
                                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                label = { Text(order.label) }
                            )
                        }
                    }
                }

                if (allTags.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Select by tag",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            allTags.forEach { tag ->
                                AssistChip(
                                    onClick = {
                                        onSelectAppsByTag(tag)
                                        showFilterSheet = false
                                    },
                                    shape = CircleShape,
                                    leadingIcon = {
                                        Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    label = { Text("#$tag") }
                                )
                            }
                        }
                    }
                }

                if (users.size > 1) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Phone user profile",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            users.forEach { u ->
                                val selected = u.id == state.selectedUserId
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        onUserSelect(u.id)
                                        showFilterSheet = false
                                    },
                                    shape = CircleShape,
                                    leadingIcon = if (selected) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                    } else null,
                                    label = { Text("${u.name} (${u.id})") }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBatchBackupSheet) {
        BatchBackupOptionsSheet(
            count = state.selectedPackages.size,
            estimatedSizeBytes = selectedEstimatedBytes,
            destinations = destinations,
            isRooted = isRooted,
            engineConfig = engineConfig,
            presets = presets,
            onOpenCloudSetup = {
                showBatchBackupSheet = false
                onOpenCloudSetup()
            },
            onConfirm = { template ->
                showBatchBackupSheet = false
                onStartBatchBackup(template)
            },
            onDismiss = { showBatchBackupSheet = false }
        )
    }

    pendingSwipeChoice?.let { (targetApp, actions) ->
        AlertDialog(
            onDismissRequest = { pendingSwipeChoice = null },
            title = {
                Text(
                    text = targetApp.label,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    actions.forEachIndexed { idx, act ->
                        val isPrimary = idx == 0
                        if (isPrimary) {
                            Button(
                                onClick = {
                                    pendingSwipeChoice = null
                                    executeSwipeAction(targetApp, act)
                                },
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("swipe_choice_primary_${act.name}")
                            ) {
                                Icon(swipeActionIcon(act), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(act.label, fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            FilledTonalButton(
                                onClick = {
                                    pendingSwipeChoice = null
                                    executeSwipeAction(targetApp, act)
                                },
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("swipe_choice_secondary_${act.name}")
                            ) {
                                Icon(swipeActionIcon(act), contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(act.label, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingSwipeChoice = null }) { Text("Cancel") }
            }
        )
    }

    editingTagsForApp?.let { targetApp ->
        var rawTags by remember(targetApp.packageName) {
            mutableStateOf(appTags[targetApp.packageName].orEmpty().joinToString(", "))
        }
        val activeSet = remember(rawTags) {
            rawTags.split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        }
        AlertDialog(
            onDismissRequest = { editingTagsForApp = null },
            title = { Text("Labels for ${targetApp.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (customLabels.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            customLabels.forEach { lbl ->
                                val picked = activeSet.contains(lbl.name.lowercase())
                                val bg = Color(lbl.colorHex)
                                val fg = if (isLightColor(bg)) Color(0xFF121417) else Color.White
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (picked) bg else bg.copy(alpha = 0.22f),
                                    border = if (picked) null else BorderStroke(1.dp, bg.copy(alpha = 0.6f)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable {
                                            val curr = rawTags.split(",").map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
                                            if (picked) {
                                                curr.removeAll { it.equals(lbl.name, ignoreCase = true) }
                                            } else {
                                                curr.add(lbl.name)
                                            }
                                            rawTags = curr.joinToString(", ")
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        if (picked) {
                                            Icon(Icons.Rounded.Check, null, tint = fg, modifier = Modifier.size(14.dp))
                                        }
                                        Text(
                                            text = lbl.name,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (picked) fg else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                    OutlinedTextField(
                        value = rawTags,
                        onValueChange = { rawTags = it },
                        label = { Text("Labels") },
                        placeholder = { Text("e.g. REY, Games, Banking") },
                        shape = RoundedCornerShape(14.dp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    TextButton(
                        onClick = {
                            editingTagsForApp = null
                            onOpenManageLabels()
                        },
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Icon(Icons.Rounded.Edit, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Manage app labels")
                    }
                }
            },
            confirmButton = {
                Button(
                    shape = CircleShape,
                    onClick = {
                        onSetAppTags(targetApp.packageName, rawTags)
                        editingTagsForApp = null
                    }
                ) { Text("Save tags") }
            },
            dismissButton = {
                TextButton(onClick = { editingTagsForApp = null }) { Text("Cancel") }
            }
        )
    }

    if (showBatchRestoreDialog) {
        var passphrase by remember { mutableStateOf("") }
        var spoofPlayStore by remember { mutableStateOf(engineConfig.spoofInstallerDefault) }
        var dataOnly by remember { mutableStateOf(false) }
        var includeNetpolicy by remember { mutableStateOf(false) }
        var includeSsaid by remember { mutableStateOf(false) }
        var ssaidAllSelected by remember { mutableStateOf(true) }
        var ssaidPackages by remember(state.selectedPackages) { mutableStateOf(state.selectedPackages) }
        val selectedAppList = remember(state.selectedPackages, state.apps) {
            state.apps.filter { state.selectedPackages.contains(it.packageName) }.sortedBy { it.label.lowercase() }
        }
        AlertDialog(
            onDismissRequest = { showBatchRestoreDialog = false },
            title = {
                val restorable = state.backups.map { it.packageName }.toSet().count { it in state.selectedPackages }
                Text("Restore $restorable app${if (restorable == 1) "" else "s"}")
            },
            text = {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 380.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item {
                        Text(
                            "Restores the newest saved backup for each selected app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    item {
                        SecretTextField(
                            value = passphrase,
                            onValueChange = { passphrase = it },
                            label = "Password (if encrypted)"
                        )
                    }
                    if (isRooted) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Set Play Store as installer", style = MaterialTheme.typography.bodyMedium)
                                    Switch(
                                        checked = spoofPlayStore,
                                        onCheckedChange = { spoofPlayStore = it },
                                        modifier = Modifier.testTag("batch_restore_spoof_switch")
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Data-only (keep current APK)", style = MaterialTheme.typography.bodyMedium)
                                    Switch(
                                        checked = dataOnly,
                                        onCheckedChange = { dataOnly = it },
                                        modifier = Modifier.testTag("batch_restore_data_only_switch")
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Restore Network Policy", style = MaterialTheme.typography.bodyMedium)
                                    Switch(
                                        checked = includeNetpolicy,
                                        onCheckedChange = { includeNetpolicy = it },
                                        modifier = Modifier.testTag("batch_restore_netpolicy_switch")
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Restore App Device ID (SSAID)", style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            "Requires reboot after restore",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = includeSsaid,
                                        onCheckedChange = { includeSsaid = it },
                                        modifier = Modifier.testTag("batch_restore_ssaid_switch")
                                    )
                                }
                            }
                        }
                        if (includeSsaid) {
                            item {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text("Apply SSAID to all selected", style = MaterialTheme.typography.bodySmall)
                                        Checkbox(
                                            checked = ssaidAllSelected,
                                            onCheckedChange = { ssaidAllSelected = it }
                                        )
                                    }
                                    if (!ssaidAllSelected) {
                                        selectedAppList.forEach { appItem ->
                                            val checked = ssaidPackages.contains(appItem.packageName)
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable {
                                                        ssaidPackages = if (checked) ssaidPackages - appItem.packageName else ssaidPackages + appItem.packageName
                                                    },
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    appItem.label,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Checkbox(
                                                    checked = checked,
                                                    onCheckedChange = {
                                                        ssaidPackages = if (checked) ssaidPackages - appItem.packageName else ssaidPackages + appItem.packageName
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        item {
                            Text(
                                "Installs saved APK/Split APKs via Android Installer and restores accessible Media/OBB files.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    shape = CircleShape,
                    onClick = {
                        showBatchRestoreDialog = false
                        val ssaidList = if (!isRooted || !includeSsaid || ssaidAllSelected) emptyList() else ssaidPackages.toList()
                        onStartBatchRestore(
                            passphrase,
                            isRooted && spoofPlayStore,
                            isRooted && includeSsaid,
                            ssaidList,
                            isRooted && includeNetpolicy,
                            isRooted && dataOnly
                        )
                    }
                ) { Text("Restore Now", fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { showBatchRestoreDialog = false }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BatchBackupOptionsSheet(
    count: Int,
    estimatedSizeBytes: Long,
    destinations: List<DestinationConfig>,
    isRooted: Boolean,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    presets: List<BackupPreset> = emptyList(),
    initialDestId: String = "",
    onOpenCloudSetup: () -> Unit = {},
    onConfirm: (BackupRequest) -> Unit,
    onDismiss: () -> Unit
) {
    var selectedMode by remember {
        mutableStateOf(
            BackupMode.entries.firstOrNull { it.apiKey == engineConfig.defaultBackupMode } ?: BackupMode.FULL
        )
    }
    var selectedCodec by remember {
        mutableStateOf(
            if (!isRooted) CompressionCodec.GZIP
            else CompressionCodec.entries.firstOrNull { it.apiKey == engineConfig.compression } ?: CompressionCodec.ZSTD
        )
    }
    var selectedItems by remember {
        mutableStateOf(
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        )
    }
    var encryptData by remember { mutableStateOf(engineConfig.encryptDataDefault) }
    var encryptApk by remember { mutableStateOf(engineConfig.encryptApkDefault) }
    var passphrase by remember { mutableStateOf("") }
    var dryRun by remember { mutableStateOf(false) }
    var includeSsaid by remember { mutableStateOf(isRooted && engineConfig.includeSsaidDefault) }
    var confirmSsaid by remember { mutableStateOf(false) }
    var includeNetpolicy by remember { mutableStateOf(isRooted && engineConfig.includeNetpolicyDefault) }
    var manualBackup by remember { mutableStateOf(true) }
    var destId by remember { mutableStateOf(initialDestId.ifBlank { destinations.firstOrNull()?.id ?: "local" }) }
    var showAdvanced by remember { mutableStateOf(false) }

    val availableCodecs = if (isRooted) CompressionCodec.entries else listOf(CompressionCodec.GZIP, CompressionCodec.NONE)

    var showHelp by remember { mutableStateOf(false) }
    val cs = MaterialTheme.colorScheme
    val availableParts = remember(isRooted) {
        if (isRooted) listOf(
            BackupItemType.APK to "APKs",
            BackupItemType.DATA to "Data",
            BackupItemType.EXTERNAL to "Ext. data",
            BackupItemType.OBB to "Expansion",
            BackupItemType.MEDIA to "Media"
        ) else listOf(
            BackupItemType.APK to "APKs",
            BackupItemType.EXTERNAL to "Ext. data",
            BackupItemType.OBB to "Expansion",
            BackupItemType.MEDIA to "Media"
        )
    }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = cs.surfaceContainerHigh,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 4.dp)
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(cs.outline)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Section 1: User app parts (Stitch revbackup_backup_options)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "User app parts",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface
                            )
                            Text(
                                text = "$count apps · ~${RevFormatters.formatBytes(estimatedSizeBytes)}",
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = cs.primary
                            )
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularIconButton(
                                icon = Icons.Rounded.HelpOutline,
                                contentDescription = "Help about user app parts",
                                onClick = { showHelp = !showHelp },
                                containerColor = cs.surfaceContainerHighest,
                                contentColor = cs.onSurfaceVariant,
                                size = 34.dp
                            )
                            val allSafe = availableParts.map { it.first }.toSet()
                            val allSelected = selectedItems.containsAll(allSafe)
                            CircularIconButton(
                                icon = Icons.Rounded.Check,
                                contentDescription = if (allSelected) "Select APKs only" else "Select all parts",
                                onClick = {
                                    selectedItems = if (allSelected) setOf(BackupItemType.APK) else allSafe
                                },
                                containerColor = if (allSelected) cs.primary else cs.surfaceContainerHighest,
                                contentColor = if (allSelected) cs.onPrimary else cs.onSurfaceVariant,
                                size = 34.dp
                            )
                        }
                    }

                    AnimatedVisibility(visible = showHelp) {
                        Text(
                            text = if (isRooted) {
                                "APKs saves installers, Data keeps logins & databases, and Ext. data/Expansion/Media save external files."
                            } else {
                                "Non-root mode saves installers, media, OBB game files, and public Android/data storage."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }

                    // Presets & niche root extras (Permissions, Protected data, Profiles) live neatly inside Advanced options.

                    // 2-Column Pill Toggle Grid matching Stitch
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        availableParts.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pair.forEach { (part, label) ->
                                    val checked = selectedItems.contains(part)
                                    Surface(
                                        onClick = {
                                            selectedItems = if (checked) selectedItems - part else selectedItems + part
                                        },
                                        shape = CircleShape,
                                        color = if (checked) cs.secondaryContainer else cs.surfaceContainer,
                                        contentColor = if (checked) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = if (checked) Icons.Rounded.Check else Icons.Rounded.Add,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                if (pair.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Select backup locations (2-Col Device / Cloud Pills)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Select backup locations",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )

                    val remoteDests = remember(destinations) { destinations.filter { it.id != "local" } }
                    val locationOptions = if (remoteDests.isEmpty()) {
                        listOf(Triple("local", "Device", true))
                    } else {
                        listOf(Triple("local", "Device", true)) + remoteDests.map {
                            Triple(it.id, if (remoteDests.size == 1) "Cloud" else it.name, true)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val rows = if (remoteDests.isEmpty()) {
                            listOf(listOf(Triple("local", "Device", true), Triple("__no_cloud__", "Cloud", false)))
                        } else {
                            locationOptions.chunked(2)
                        }
                        rows.forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { (id, label, enabled) ->
                                    val selected = destId == id
                                    Surface(
                                        onClick = {
                                            if (enabled) destId = id
                                            else onOpenCloudSetup()
                                        },
                                        shape = CircleShape,
                                        color = if (selected) cs.secondaryContainer else cs.surfaceContainer,
                                        contentColor = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = when {
                                                    selected -> Icons.Rounded.Check
                                                    id == "local" -> Icons.Rounded.Smartphone
                                                    else -> Icons.Rounded.CloudQueue
                                                },
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = if (!enabled) "Cloud +" else label,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                if (rowItems.size == 1) {
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
            }

            // Collapsible Encryption & Engine Options
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainer
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val isEncrypting = encryptData || encryptApk
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Lock with password", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text("Protects backups with AES-256", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                            }
                            RevBackupSwitch(
                                checked = isEncrypting,
                                onCheckedChange = { enable ->
                                    if (isRooted) {
                                        encryptData = enable
                                        encryptApk = enable
                                    } else {
                                        encryptApk = enable
                                        encryptData = false
                                    }
                                }
                            )
                        }

                        if (isEncrypting) {
                            SecretTextField(
                                value = passphrase,
                                onValueChange = { passphrase = it },
                                label = "Backup Password",
                                supportingText = "Leave blank only if a global/app password is saved"
                            )
                        }

                        TextButton(
                            onClick = { showAdvanced = !showAdvanced },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(
                                if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (showAdvanced) "Hide advanced options" else "Advanced options")
                        }

                        AnimatedVisibility(visible = showAdvanced) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (presets.isNotEmpty()) {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(presets, key = { it.id }) { preset ->
                                            val allowedNonRoot = setOf(BackupItemType.APK, BackupItemType.MEDIA, BackupItemType.OBB, BackupItemType.EXTERNAL)
                                            val mapped = preset.items.mapNotNull { key ->
                                                BackupItemType.entries.firstOrNull { it.apiKey == key }
                                            }.filter { isRooted || allowedNonRoot.contains(it) }.toSet().ifEmpty { setOf(BackupItemType.APK) }
                                            val active = selectedItems == mapped
                                            Surface(
                                                onClick = { selectedItems = mapped },
                                                shape = CircleShape,
                                                color = if (active) cs.primary else cs.surfaceContainerHigh,
                                                contentColor = if (active) cs.onPrimary else cs.onSurfaceVariant
                                            ) {
                                                Text(
                                                    text = preset.name,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.Medium,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                if (isRooted) {
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Save runtime permissions", style = MaterialTheme.typography.bodySmall)
                                        Switch(
                                            checked = BackupItemType.PERMISSIONS in selectedItems,
                                            onCheckedChange = { on -> selectedItems = if (on) selectedItems + BackupItemType.PERMISSIONS else selectedItems - BackupItemType.PERMISSIONS }
                                        )
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Save device-protected data", style = MaterialTheme.typography.bodySmall)
                                        Switch(
                                            checked = BackupItemType.DATA_DE in selectedItems,
                                            onCheckedChange = { on -> selectedItems = if (on) selectedItems + BackupItemType.DATA_DE else selectedItems - BackupItemType.DATA_DE }
                                        )
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Save ART compiler profiles", style = MaterialTheme.typography.bodySmall)
                                        Switch(
                                            checked = BackupItemType.PROFILES in selectedItems,
                                            onCheckedChange = { on -> selectedItems = if (on) selectedItems + BackupItemType.PROFILES else selectedItems - BackupItemType.PROFILES }
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val idx = availableCodecs.indexOf(selectedCodec)
                                            selectedCodec = availableCodecs[(idx + 1) % availableCodecs.size]
                                        },
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column {
                                        Text("Compression", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                        Text("Tap to switch speed vs size", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                    }
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = selectedCodec.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.primary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                        )
                                    }
                                }
                                if (isRooted) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        BackupMode.entries.forEach { m ->
                                            FilterChip(selected = selectedMode == m, onClick = { selectedMode = m }, label = { Text(m.label) })
                                        }
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Include Network Policy", style = MaterialTheme.typography.bodySmall)
                                        Switch(
                                            checked = includeNetpolicy,
                                            onCheckedChange = { includeNetpolicy = it },
                                            modifier = Modifier.testTag("batch_backup_netpolicy_switch")
                                        )
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Include App Device ID (SSAID)", style = MaterialTheme.typography.bodySmall)
                                        Switch(
                                            checked = includeSsaid,
                                            onCheckedChange = { want ->
                                                if (want) confirmSsaid = true else includeSsaid = false
                                            },
                                            modifier = Modifier.testTag("batch_backup_ssaid_switch")
                                        )
                                    }
                                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("Tag as manual backup", style = MaterialTheme.typography.bodySmall)
                                        Switch(checked = manualBackup, onCheckedChange = { manualBackup = it })
                                    }
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Check size only (no backup saved)", style = MaterialTheme.typography.bodySmall)
                                    Switch(checked = dryRun, onCheckedChange = { dryRun = it })
                                }
                            }
                        }
                    }
                }
            }

        }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

            // Pinned Primary CTA (+ BACKUP) — always visible on open without scrolling
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Button(
                    onClick = {
                        onConfirm(
                            BackupRequest(
                                packageName = "",
                                mode = selectedMode,
                                compression = selectedCodec,
                                items = selectedItems.ifEmpty { setOf(BackupItemType.APK) },
                                encryptData = encryptData,
                                encryptApk = encryptApk,
                                passphrase = passphrase,
                                destId = destId,
                                verify = engineConfig.verifyByDefault,
                                dryRun = dryRun,
                                includeSsaid = isRooted && includeSsaid,
                                includeNetpolicy = isRooted && includeNetpolicy,
                                manual = manualBackup
                            )
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("batch_backup_confirm_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (dryRun) "ESTIMATE SIZE ($count)" else "BACKUP",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }

    if (confirmSsaid) {
        DestructiveConfirmDialog(
            title = "Include Device SSAID?",
            message = "Restoring SSAID changes per-app Android IDs and requires a reboot. Include it in batch backup?",
            confirmLabel = "Enable SSAID",
            onConfirm = { includeSsaid = true; confirmSsaid = false },
            onDismiss = { confirmSsaid = false }
        )
    }
}
