package com.revbackup.app.ui.screens

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.PlaylistAddCheck
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.app.RevFeatureFlags
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.data.preferences.CustomAppLabel
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.RevMotion
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.tabular
import com.revbackup.app.ui.viewmodel.AppFilter
import com.revbackup.app.ui.viewmodel.AppSortOrder
import com.revbackup.app.ui.viewmodel.AppsScreenMode
import com.revbackup.app.ui.viewmodel.AppsUiState
import com.revbackup.app.ui.viewmodel.BatchLabelUpdateMode
import com.revbackup.app.ui.viewmodel.FavoritesFilter
import com.revbackup.app.ui.viewmodel.LabelsFilter
import com.revbackup.core.model.*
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
    onApplySortAndFilters: (
        filter: AppFilter,
        sortOrder: AppSortOrder,
        sortAscending: Boolean,
        favoritesFilter: FavoritesFilter,
        labelsFilter: LabelsFilter,
        selectedLabels: Set<String>,
        selectedUserId: Int
    ) -> Unit = { filter, sort, _, _, _, _, userId ->
        onFilterChange(filter)
        onSortChange(sort)
        onUserSelect(userId)
    },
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
    ) -> Unit = { _, _, _, _, _, _ -> },
    onToggleExclude: (String) -> Unit,
    onApplyInstallSource: (String, String) -> Unit,
    onMountApp: (String, Boolean) -> Unit,
    onSetAppTags: (String, String) -> Unit = { _, _ -> },
    onSelectAppsByTag: (String) -> Unit = {},
    onInstallApkBundle: (Uri) -> Unit = {},
    leftSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.NONE),
    rightSwipeActions: List<AppSwipeAction> = listOf(AppSwipeAction.NONE),
    customLabels: List<CustomAppLabel> = emptyList(),
    onManageAppProcess: (String, String) -> Unit = { _, _ -> },
    onShareAppApk: (String) -> Unit = {},
    onOpenManageLabels: () -> Unit = {},
    onOpenSwipeActionsEditor: () -> Unit = {},
    onQuickSwipeBackup: (AppEntry) -> Unit = {},
    showAlphabetFastScroller: Boolean = false,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    onEnterBatchMode: (AppsScreenMode) -> Unit = {},
    onQuickSelectPackage: (String) -> Unit = {},
    onExitBatchModeToLocal: () -> Unit = {},
    onDeselectAll: () -> Unit = {},
    onStartSwiftBatchRestore: (Set<BackupItemType>) -> Unit = {},
    onBatchDeleteLocalBackups: (Boolean) -> Unit = {},
    onBatchUpdateAppLabels: (BatchLabelUpdateMode, List<String>) -> Unit = { _, _ -> },
    onBatchSetAppsEnabled: (Boolean) -> Unit = {},
    onBatchUninstallApps: () -> Unit = {},
    onExportAppsList: (String) -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val appContext = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var isRefreshing by remember { mutableStateOf(false) }

    var showBatchActionsMenu by remember { mutableStateOf(false) }
    var showBatchBackupSheet by remember { mutableStateOf(false) }
    var showBatchRestoreSheet by remember { mutableStateOf(false) }
    var showDeleteBackupSheet by remember { mutableStateOf(false) }
    var showSetLabelsSheet by remember { mutableStateOf(false) }
    var showEnableDisableSheet by remember { mutableStateOf(false) }
    var showUninstallSheet by remember { mutableStateOf(false) }
    var showExportListSheet by remember { mutableStateOf(false) }

    var overflowExpanded by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var actionMenuApp by remember { mutableStateOf<AppEntry?>(null) }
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
                        Uri.parse("package:${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }
            }
            AppSwipeAction.PLAY_STORE -> {
                runCatching {
                    val i = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }.onFailure {
                    runCatching {
                        val web = android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            Uri.parse("https://play.google.com/store/apps/details?id=${target.packageName}")
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        appContext.startActivity(web)
                    }
                }
            }
            AppSwipeAction.APP_INFO -> {
                runCatching {
                    val i = android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${target.packageName}")
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(i)
                }
            }
            AppSwipeAction.SHARE_APK -> onShareAppApk(target.packageName)
            AppSwipeAction.DETAILS -> onInspectApp(target)
            AppSwipeAction.NONE -> Unit
        }
    }

    val apkBundlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onInstallApkBundle(uri)
    }

    val allTags = remember(appTags, customLabels) {
        (customLabels.map { it.name } + appTags.values.flatten())
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .sorted()
    }

    val inSelectionMode = state.screenMode.isSelectionMode
    val isDestructiveMode = state.screenMode.isDestructiveRedFab
    val filtered = remember(
        state.apps,
        state.backups,
        state.filter,
        state.searchQuery,
        state.sortOrder,
        state.sortAscending,
        state.favoritesFilter,
        state.labelsFilter,
        state.selectedFilterLabels,
        appTags
    ) {
        state.filteredAppsWithTags(appTags)
    }
    val shownSelectedCount = remember(filtered, state.selectedPackages) {
        filtered.count { it.packageName in state.selectedPackages }
    }
    val allVisibleSelected = filtered.isNotEmpty() && shownSelectedCount == filtered.size
    val hasActiveNonDefaultFilter = state.filter != AppFilter.USER ||
        state.sortOrder != AppSortOrder.NAME ||
        !state.sortAscending ||
        state.favoritesFilter != FavoritesFilter.ALL ||
        state.labelsFilter != LabelsFilter.ALL
    val encryptedPackages = remember(state.backups) {
        state.backups.filter { it.encrypted }.map { it.packageName }.toSet()
    }
    val selectedEstimatedBytes = remember(state.selectedPackages, state.apps) {
        state.apps.filter { state.selectedPackages.contains(it.packageName) }.sumOf { it.apkSizeBytes }
    }

    val handleBackNavigation: () -> Unit = {
        when {
            state.searchBarOpen && state.searchQuery.isNotEmpty() -> onSearchChange("")
            state.searchBarOpen -> onSearchBarToggle(false)
            state.screenMode != AppsScreenMode.LOCAL_APPS && state.enteredFromBatchMenu -> onExitBatchModeToLocal()
            else -> onBackFromMode()
        }
    }

    BackHandler(onBack = handleBackNavigation)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            val cs = MaterialTheme.colorScheme
            val isExpressive = LocalIsM3Expressive.current
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Bar (Swift 1:1 when Swift theme; clean borderless M3E tonal header otherwise)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(if (isExpressive) cs.background else cs.surface)
                        .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            CircularIconButton(
                                icon = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = if (state.screenMode != AppsScreenMode.LOCAL_APPS && state.enteredFromBatchMenu) {
                                    "Back to Local apps"
                                } else {
                                    "Back"
                                },
                                onClick = handleBackNavigation,
                                containerColor = cs.surfaceContainerHigh,
                                contentColor = cs.onSurface,
                                size = 40.dp
                            )

                            val headerTitle = state.screenMode.headerTitle
                            val headerSub = if (inSelectionMode) {
                                val hidden = (state.selectedPackages.size - shownSelectedCount).coerceAtLeast(0)
                                "$shownSelectedCount/${filtered.size} selected" + if (hidden > 0) " · +$hidden hidden" else ""
                            } else {
                                val baseCount = "${filtered.size} app${if (filtered.size == 1) "" else "s"}"
                                if (state.filter != AppFilter.USER) "$baseCount · ${state.filter.label}" else baseCount
                            }
                            val subColor = when {
                                inSelectionMode && isDestructiveMode && state.selectedPackages.isNotEmpty() -> cs.error
                                inSelectionMode -> cs.primary
                                else -> cs.onSurfaceVariant
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(enabled = state.screenMode == AppsScreenMode.LOCAL_APPS && RevFeatureFlags.isCloudEnabled) {
                                        showModeMenu = true
                                    }
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalArrangement = Arrangement.spacedBy(1.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = headerTitle,
                                        style = MaterialTheme.typography.titleLarge.copy(
                                            fontSize = 17.sp,
                                            lineHeight = 20.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 0.2.sp
                                        ),
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (state.screenMode == AppsScreenMode.LOCAL_APPS && RevFeatureFlags.isCloudEnabled) {
                                        Icon(
                                            imageVector = Icons.Rounded.ArrowDropDown,
                                            contentDescription = "Choose app list",
                                            tint = cs.primary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        DropdownMenu(
                                            expanded = showModeMenu,
                                            onDismissRequest = { showModeMenu = false }
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text("Local apps") },
                                                leadingIcon = { Icon(Icons.Rounded.Check, contentDescription = null) },
                                                onClick = { showModeMenu = false }
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Cloud synced apps") },
                                                onClick = {
                                                    showModeMenu = false
                                                    onOpenCloudSyncedApps()
                                                }
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = headerSub,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = 13.5.sp,
                                        lineHeight = 16.sp
                                    ),
                                    color = subColor,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            CircularIconButton(
                                icon = Icons.Rounded.Search,
                                contentDescription = if (state.searchBarOpen) "Hide search" else "Search apps",
                                onClick = {
                                    if (state.searchBarOpen) {
                                        onSearchChange("")
                                        onSearchBarToggle(false)
                                    } else {
                                        onSearchBarToggle(true)
                                    }
                                },
                                containerColor = if (state.searchBarOpen) cs.primary else Color.Transparent,
                                contentColor = if (state.searchBarOpen) cs.onPrimary else cs.onSurface,
                                size = 38.dp,
                                modifier = Modifier.testTag("apps_toggle_search_button")
                            )

                            CircularIconButton(
                                icon = Icons.Rounded.FilterList,
                                contentDescription = "Sort and filter apps",
                                onClick = { showFilterSheet = true },
                                containerColor = if (hasActiveNonDefaultFilter) cs.primary.copy(alpha = 0.16f) else Color.Transparent,
                                contentColor = if (hasActiveNonDefaultFilter) cs.primary else cs.onSurface,
                                size = 38.dp,
                                modifier = Modifier.testTag("apps_filter_sheet_button")
                            )

                            if (inSelectionMode) {
                                Checkbox(
                                    checked = allVisibleSelected,
                                    onCheckedChange = {
                                        if (allVisibleSelected) onDeselectAll() else onSelectAll()
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = if (isDestructiveMode) cs.error else cs.primary,
                                        checkmarkColor = if (isDestructiveMode) cs.onError else cs.onPrimary
                                    ),
                                    modifier = Modifier.testTag("apps_top_select_all_checkbox")
                                )
                            } else {
                                Box {
                                    CircularIconButton(
                                        icon = Icons.Rounded.MoreVert,
                                        contentDescription = "More options",
                                        onClick = { overflowExpanded = true },
                                        containerColor = Color.Transparent,
                                        contentColor = cs.onSurface,
                                        size = 38.dp,
                                        modifier = Modifier.testTag("apps_sort_button")
                                    )
                                    DropdownMenu(
                                        expanded = overflowExpanded,
                                        onDismissRequest = { overflowExpanded = false }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("Install APK / Bundle (.apks/.xapk)") },
                                            leadingIcon = { Icon(Icons.Rounded.InstallMobile, contentDescription = null) },
                                            onClick = {
                                                overflowExpanded = false
                                                apkBundlePicker.launch(
                                                    arrayOf(
                                                        "application/vnd.android.package-archive",
                                                        "application/zip",
                                                        "application/octet-stream",
                                                        "*/*"
                                                    )
                                                )
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Customize swipe actions") },
                                            leadingIcon = { Icon(Icons.Rounded.Swipe, contentDescription = null) },
                                            onClick = {
                                                overflowExpanded = false
                                                onOpenSwipeActionsEditor()
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Manage app labels") },
                                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
                                            onClick = {
                                                overflowExpanded = false
                                                onOpenManageLabels()
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Refresh app list") },
                                            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                                            onClick = {
                                                overflowExpanded = false
                                                onRefresh()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Expandable Search Pill (M3E 52dp CircleShape contained bar vs Swift 48dp rounded)
                    AnimatedVisibility(visible = state.searchBarOpen || state.searchQuery.isNotEmpty()) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .height(if (isExpressive) 52.dp else 48.dp)
                                .testTag("apps_search_input"),
                            shape = if (isExpressive) CircleShape else RoundedCornerShape(14.dp),
                            color = if (isExpressive) cs.surfaceContainerHighest else cs.surfaceContainerHigh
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
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(19.dp)
                                )
                                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (state.searchQuery.isEmpty()) {
                                        Text(
                                            text = "Search apps, package or label",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    BasicTextField(
                                        value = state.searchQuery,
                                        onValueChange = onSearchChange,
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = cs.onSurface),
                                        cursorBrush = SolidColor(cs.primary),
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        onSearchChange("")
                                        onSearchBarToggle(false)
                                    }
                                ) {
                                    Icon(
                                        Icons.Rounded.Clear,
                                        contentDescription = "Close search",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                if (!isExpressive) {
                    HorizontalDivider(
                        thickness = 0.5.dp,
                        color = cs.outlineVariant.copy(alpha = 0.35f)
                    )
                }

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
                    val listUiState = when {
                        state.isLoading -> 0
                        filtered.isEmpty() -> 1
                        else -> 2
                    }
                    AnimatedContent(
                        targetState = listUiState,
                        transitionSpec = { RevMotion.fadeThrough() },
                        label = "apps_list_state_transition"
                    ) { uiState ->
                        if (uiState == 0) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(if (isExpressive) 4.dp else 10.dp)
                            ) {
                                if (isExpressive) {
                                    item {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 12.dp),
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            M3ExpressiveLoadingIndicator(size = 44.dp, contained = true)
                                            Spacer(Modifier.width(12.dp))
                                            Text(
                                                text = "Scanning installed apps…",
                                                style = MaterialTheme.emphasizedTypography.titleSmall,
                                                color = cs.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                                items(7) {
                                    AppRowSkeleton()
                                }
                            }
                        } else if (uiState == 1) {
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
                                AppFilter.BACKED_UP -> "Use Batch actions or open any app to create your first backup."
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
                            Box(modifier = Modifier.fillMaxSize()) {
                                LazyColumn(
                                    state = listState,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("apps_lazy_list"),
                                    contentPadding = PaddingValues(
                                        start = 16.dp,
                                        end = if (showAlphabetFastScroller && filtered.size >= 18) 30.dp else 16.dp,
                                        top = 8.dp,
                                        bottom = 112.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(if (isExpressive) 2.dp else 6.dp)
                                ) {
                                    itemsIndexed(
                                        items = filtered,
                                        key = { _, it -> "${it.userId}:${it.packageName}" },
                                        contentType = { _, _ -> "swift_app_row" }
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

                                        val segShape = if (isExpressive) {
                                            connectedGroupShape(groupPositionFor(index, filtered.size))
                                        } else {
                                            RoundedCornerShape(18.dp)
                                        }
                                        val selectedContainer = if (isDestructiveMode) {
                                            cs.errorContainer.copy(alpha = if (isExpressive) 0.72f else 0.45f)
                                        } else {
                                            cs.secondaryContainer
                                        }
                                        val rowBg by animateColorAsState(
                                            targetValue = if (isSelected) selectedContainer else if (isExpressive) cs.surfaceContainerLow else cs.surfaceContainer,
                                            animationSpec = RevMotion.fastEffects(),
                                            label = "app_row_bg"
                                        )
                                        val metaColor = cs.onSurfaceVariant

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
                                                            if (inSelectionMode) {
                                                                onToggleSelect(app.packageName)
                                                            } else {
                                                                actionMenuApp = app
                                                            }
                                                        }
                                                    )
                                                    .testTag("app_card_${app.packageName}")
                                            ) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .padding(
                                                            start = 16.dp,
                                                            end = if (inSelectionMode) 16.dp else 4.dp,
                                                            top = 13.dp,
                                                            bottom = 13.dp
                                                        ),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .clip(RoundedCornerShape(14.dp))
                                                            .clickable {
                                                                if (inSelectionMode) {
                                                                    onToggleSelect(app.packageName)
                                                                } else {
                                                                    onQuickSelectPackage(app.packageName)
                                                                }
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
                                                                style = MaterialTheme.typography.titleMedium,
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
                                                                tagsForApp.take(3).forEach { tag ->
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

                                                    if (inSelectionMode) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                                                        ) {
                                                            if (state.screenMode.isRestoreFamily && app.backupCount > 1) {
                                                                IconButton(
                                                                    onClick = { onInspectApp(app) },
                                                                    modifier = Modifier.testTag("app_versions_${app.packageName}")
                                                                ) {
                                                                    Icon(
                                                                        imageVector = Icons.Rounded.History,
                                                                        contentDescription = "Choose backup version",
                                                                        tint = cs.onSurfaceVariant,
                                                                        modifier = Modifier.size(20.dp)
                                                                    )
                                                                }
                                                            }
                                                            Icon(
                                                                imageVector = if (isSelected) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                                                                contentDescription = if (isSelected) "Selected" else "Not selected",
                                                                tint = when {
                                                                    !isSelected -> cs.onSurfaceVariant
                                                                    isDestructiveMode -> cs.error
                                                                    else -> cs.primary
                                                                },
                                                                modifier = Modifier.size(24.dp)
                                                            )
                                                        }
                                                    } else {
                                                        IconButton(
                                                            onClick = { actionMenuApp = app },
                                                            modifier = Modifier
                                                                .minimumInteractiveComponentSize()
                                                                .testTag("app_row_menu_${app.packageName}")
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Rounded.MoreVert,
                                                                contentDescription = "App actions for ${app.label}",
                                                                tint = cs.onSurfaceVariant,
                                                                modifier = Modifier.size(20.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                if (showAlphabetFastScroller) {
                                    AlphabetFastScroller(
                                        listState = listState,
                                        itemLabels = filtered.map { it.label }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Contextual Action Dock (M3E Floating Toolbar in selection mode + spring FAB; Swift 1:1 untouched)
            val csDock = MaterialTheme.colorScheme
            Box(
                modifier = Modifier
                    .align(if (isExpressive && state.screenMode != AppsScreenMode.LOCAL_APPS) Alignment.BottomCenter else Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(
                        horizontal = 16.dp,
                        vertical = 20.dp
                    )
            ) {
                if (state.screenMode == AppsScreenMode.LOCAL_APPS) {
                    if (filtered.isNotEmpty()) {
                        if (isExpressive) {
                            M3ExpressiveButton(
                                text = "Batch actions",
                                onClick = { showBatchActionsMenu = true },
                                icon = Icons.AutoMirrored.Rounded.PlaylistAddCheck,
                                style = M3ButtonStyle.FILLED,
                                size = M3ButtonSize.MEDIUM,
                                modifier = Modifier.testTag("apps_batch_actions_fab")
                            )
                        } else {
                            ExtendedFloatingActionButton(
                                onClick = { showBatchActionsMenu = true },
                                shape = RoundedCornerShape(24.dp),
                                containerColor = csDock.primary,
                                contentColor = csDock.onPrimary,
                                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                                modifier = Modifier.testTag("apps_batch_actions_fab"),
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
                    }
                } else {
                    AnimatedVisibility(
                        visible = state.selectedPackages.isNotEmpty(),
                        enter = fadeIn(RevMotion.fastEffects()) + slideInVertically(RevMotion.defaultSpatial()) { it / 2 },
                        exit = fadeOut(RevMotion.fastEffects()) + slideOutVertically(RevMotion.fastSpatial()) { it / 2 }
                    ) {
                        val fabContainer = if (isDestructiveMode) csDock.error else csDock.primary
                        val fabContent = if (isDestructiveMode) csDock.onError else csDock.onPrimary
                        val (fabLabel, fabIcon) = when {
                            state.screenMode.isBackupFamily -> "Backup options" to Icons.Rounded.Backup
                            state.screenMode.isRestoreFamily -> "Restore options" to Icons.Rounded.Restore
                            state.screenMode == AppsScreenMode.DELETE_LOCAL_BACKUP -> "Delete backup" to Icons.Rounded.DeleteOutline
                            state.screenMode == AppsScreenMode.SET_APP_LABELS -> "Batch actions" to Icons.AutoMirrored.Rounded.Label
                            state.screenMode == AppsScreenMode.ENABLE_DISABLE_APPS -> "Batch actions" to Icons.Rounded.ToggleOn
                            state.screenMode == AppsScreenMode.UNINSTALL_USER_APPS -> "Uninstall" to Icons.Rounded.DeleteForever
                            state.screenMode == AppsScreenMode.EXPORT_APPS_LIST -> "Export list" to Icons.Rounded.IosShare
                            else -> "Batch actions" to Icons.AutoMirrored.Rounded.PlaylistAddCheck
                        }
                        val triggerPrimaryBatch: () -> Unit = {
                            when {
                                state.screenMode.isBackupFamily -> showBatchBackupSheet = true
                                state.screenMode.isRestoreFamily -> showBatchRestoreSheet = true
                                state.screenMode == AppsScreenMode.DELETE_LOCAL_BACKUP -> showDeleteBackupSheet = true
                                state.screenMode == AppsScreenMode.SET_APP_LABELS -> showSetLabelsSheet = true
                                state.screenMode == AppsScreenMode.ENABLE_DISABLE_APPS -> showEnableDisableSheet = true
                                state.screenMode == AppsScreenMode.UNINSTALL_USER_APPS -> showUninstallSheet = true
                                state.screenMode == AppsScreenMode.EXPORT_APPS_LIST -> showExportListSheet = true
                            }
                        }
                        if (isExpressive) {
                            M3ExpressiveFloatingToolbar(
                                containerColor = if (isDestructiveMode) csDock.errorContainer else csDock.surfaceContainerHigh
                            ) {
                                IconButton(
                                    onClick = onClearSelection,
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Clear selection",
                                        tint = if (isDestructiveMode) csDock.onErrorContainer else csDock.onSurface
                                    )
                                }
                                Surface(
                                    shape = CircleShape,
                                    color = if (isDestructiveMode) csDock.error.copy(alpha = 0.16f) else csDock.secondaryContainer
                                ) {
                                    Text(
                                        text = "${state.selectedPackages.size} selected",
                                        style = MaterialTheme.emphasizedTypography.labelLarge.tabular(),
                                        color = if (isDestructiveMode) csDock.onErrorContainer else csDock.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                    )
                                }
                                M3ExpressiveButton(
                                    text = fabLabel,
                                    onClick = triggerPrimaryBatch,
                                    icon = fabIcon,
                                    style = if (isDestructiveMode) M3ButtonStyle.DESTRUCTIVE else M3ButtonStyle.FILLED,
                                    size = M3ButtonSize.DEFAULT,
                                    modifier = Modifier.testTag("batch_backup_button")
                                )
                            }
                        } else {
                            ExtendedFloatingActionButton(
                                onClick = triggerPrimaryBatch,
                                shape = RoundedCornerShape(24.dp),
                                containerColor = fabContainer,
                                contentColor = fabContent,
                                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 8.dp),
                                modifier = Modifier.testTag("batch_backup_button"),
                                icon = {
                                    Icon(imageVector = fabIcon, contentDescription = null)
                                },
                                text = {
                                    Text(
                                        text = fabLabel,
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

    // Swift 1:1 Combined Sort + Filter Bottom Sheet
    if (showFilterSheet) {
        SwiftSortFilterBottomSheet(
            state = state,
            allTags = allTags,
            users = users,
            onApply = onApplySortAndFilters,
            onDismiss = { showFilterSheet = false }
        )
    }

    // Swift 1:1 Per-App 3-Dot & Long-Press Action Sheet
    actionMenuApp?.let { target ->
        val tagsForTarget = appTags[target.packageName].orEmpty()
        val isFav = tagsForTarget.any { it.equals("Favorites", ignoreCase = true) }
        val iconBmp = remember(target.packageName) { getCachedAppIcon(target.packageName) }
        SwiftAppRowActionSheet(
            app = target,
            iconBitmap = iconBmp,
            isFavorite = isFav,
            onToggleFavorite = { executeSwipeAction(target, AppSwipeAction.FAVORITE) },
            onOpenBackupRestore = { onInspectApp(target) },
            onSetLabels = { editingTagsForApp = target },
            onToggleBlacklist = { onToggleExclude(target.packageName) },
            onToggleEnableDisable = { executeSwipeAction(target, AppSwipeAction.ENABLE_DISABLE) },
            onShareApk = { onShareAppApk(target.packageName) },
            onDismiss = { actionMenuApp = null }
        )
    }

    // Swift Action-First Batch Menu & Contextual Bottom Sheets
    if (showBatchActionsMenu) {
        SwiftBatchActionsMenuSheet(
            hasCloudConnected = hasCloudConnected,
            onSelectMode = { mode ->
                showBatchActionsMenu = false
                onEnterBatchMode(mode)
            },
            onOpenCloudSetup = {
                showBatchActionsMenu = false
                onOpenCloudSetup()
            },
            onDismiss = { showBatchActionsMenu = false }
        )
    }

    if (showBatchBackupSheet) {
        BatchBackupOptionsSheet(
            count = state.selectedPackages.size,
            estimatedSizeBytes = selectedEstimatedBytes,
            destinations = destinations,
            isRooted = isRooted,
            engineConfig = engineConfig,
            presets = presets,
            initialDestId = state.batchTargetDestId,
            onConfirm = { template ->
                showBatchBackupSheet = false
                onStartBatchBackup(template)
            },
            onDismiss = { showBatchBackupSheet = false }
        )
    }

    if (showBatchRestoreSheet) {
        SwiftBatchRestoreOptionsSheet(
            count = state.selectedPackages.size,
            isRooted = isRooted,
            onConfirm = { parts ->
                showBatchRestoreSheet = false
                onStartSwiftBatchRestore(parts)
            },
            onDismiss = { showBatchRestoreSheet = false }
        )
    }

    if (showDeleteBackupSheet) {
        SwiftDeleteLocalBackupSheet(
            selectedAppsCount = state.selectedPackages.size,
            onConfirmDelete = { keepLatest ->
                showDeleteBackupSheet = false
                onBatchDeleteLocalBackups(keepLatest)
            },
            onDismiss = { showDeleteBackupSheet = false }
        )
    }

    if (showSetLabelsSheet) {
        SwiftSetAppLabelsSheet(
            selectedPackages = state.selectedPackages,
            appTags = appTags,
            customLabels = customLabels,
            onApplyLabels = { mode, labels ->
                showSetLabelsSheet = false
                onBatchUpdateAppLabels(mode, labels)
            },
            onOpenManageLabels = {
                showSetLabelsSheet = false
                onOpenManageLabels()
            },
            onDismiss = { showSetLabelsSheet = false }
        )
    }

    if (showEnableDisableSheet) {
        SwiftEnableDisableAppsSheet(
            selectedCount = state.selectedPackages.size,
            onSetEnabled = { enable ->
                showEnableDisableSheet = false
                onBatchSetAppsEnabled(enable)
            },
            onDismiss = { showEnableDisableSheet = false }
        )
    }

    if (showUninstallSheet) {
        SwiftUninstallUserAppsSheet(
            selectedCount = state.selectedPackages.size,
            onConfirmUninstall = {
                showUninstallSheet = false
                onBatchUninstallApps()
            },
            onDismiss = { showUninstallSheet = false }
        )
    }

    if (showExportListSheet) {
        SwiftExportAppsListSheet(
            selectedCount = state.selectedPackages.size,
            onExportFormat = { fmt ->
                showExportListSheet = false
                onExportAppsList(fmt)
            },
            onDismiss = { showExportListSheet = false }
        )
    }

    pendingSwipeChoice?.let { (targetApp, actions) ->
        val isExpressiveDialog = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { pendingSwipeChoice = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isExpressiveDialog) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    text = targetApp.label,
                    style = if (isExpressiveDialog) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    actions.forEachIndexed { idx, act ->
                        val isPrimary = idx == 0
                        if (isExpressiveDialog) {
                            M3ExpressiveButton(
                                text = act.label,
                                onClick = {
                                    pendingSwipeChoice = null
                                    executeSwipeAction(targetApp, act)
                                },
                                icon = swipeActionIcon(act),
                                style = if (isPrimary) M3ButtonStyle.FILLED else M3ButtonStyle.TONAL,
                                size = M3ButtonSize.DEFAULT,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag(if (isPrimary) "swipe_choice_primary_${act.name}" else "swipe_choice_secondary_${act.name}")
                            )
                        } else if (isPrimary) {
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
        val isExpressiveDialog = LocalIsM3Expressive.current
        var rawTags by remember(targetApp.packageName) {
            mutableStateOf(appTags[targetApp.packageName].orEmpty().joinToString(", "))
        }
        val activeSet = remember(rawTags) {
            rawTags.split(",").map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        }
        AlertDialog(
            onDismissRequest = { editingTagsForApp = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isExpressiveDialog) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    text = "Labels for ${targetApp.label}",
                    style = if (isExpressiveDialog) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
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
                                    shape = if (isExpressiveDialog && picked) CircleShape else RoundedCornerShape(10.dp),
                                    color = if (picked) bg else bg.copy(alpha = 0.22f),
                                    border = if (picked) null else BorderStroke(1.dp, bg.copy(alpha = 0.6f)),
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clip(if (isExpressiveDialog && picked) CircleShape else RoundedCornerShape(10.dp))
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
                        placeholder = { Text("e.g. Work, Games, Banking") },
                        shape = RoundedCornerShape(16.dp),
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
                if (isExpressiveDialog) {
                    M3ExpressiveButton(
                        text = "Save labels",
                        onClick = {
                            onSetAppTags(targetApp.packageName, rawTags)
                            editingTagsForApp = null
                        },
                        size = M3ButtonSize.SMALL
                    )
                } else {
                    Button(
                        shape = CircleShape,
                        onClick = {
                            onSetAppTags(targetApp.packageName, rawTags)
                            editingTagsForApp = null
                        }
                    ) { Text("Save labels") }
                }
            },
            dismissButton = {
                TextButton(onClick = { editingTagsForApp = null }) { Text("Cancel") }
            }
        )
    }
}
