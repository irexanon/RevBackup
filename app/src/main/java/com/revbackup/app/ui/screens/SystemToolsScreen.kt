package com.revbackup.app.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Telephony
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.*
import com.revbackup.app.ui.viewmodel.SystemToolsUiState

enum class SystemToolPage {
    SPECIAL,
    PATHS,
    ADB,
    SYS_MOUNT
}

enum class SpecialFocusPreset(
    val title: String,
    val subtitle: String,
    val scopedIds: Set<String>,
    val preselectedIds: Set<String>
) {
    ALL(
        title = "Phone Data",
        subtitle = "Messages, contacts, call logs & more",
        scopedIds = emptySet(),
        preselectedIds = setOf("contacts", "call_logs", "messages")
    ),
    MESSAGES(
        title = "Messages",
        subtitle = "SMS, MMS & RCS chats",
        scopedIds = setOf("messages", "rcs"),
        preselectedIds = setOf("messages", "rcs")
    ),
    CONTACTS(
        title = "Contacts & Call Logs",
        subtitle = "Phonebook, call history & calendar",
        scopedIds = setOf("contacts", "call_logs", "calendar"),
        preselectedIds = setOf("contacts", "call_logs", "calendar")
    ),
    CALENDAR(
        title = "Calendar",
        subtitle = "On-device calendars & events",
        scopedIds = setOf("calendar"),
        preselectedIds = setOf("calendar")
    ),
    WALLPAPERS(
        title = "Wallpapers",
        subtitle = "Home & lock screen look",
        scopedIds = setOf("wallpaper"),
        preselectedIds = setOf("wallpaper")
    ),
    WIFI(
        title = "Wi-Fi & Wallpapers",
        subtitle = "Saved networks & personalization",
        scopedIds = setOf("wifi", "wallpaper"),
        preselectedIds = setOf("wifi", "wallpaper")
    ),
    DEVICE_BT(
        title = "Device Settings",
        subtitle = "Bluetooth, DNS & system preferences",
        scopedIds = setOf("bluetooth", "dns", "system_settings"),
        preselectedIds = setOf("bluetooth", "dns")
    )
}

private fun friendlySpecialCategoryLabel(id: String): String = when (id) {
    "messages" -> "Messages (SMS)"
    "rcs" -> "RCS Chats"
    "call_logs" -> "Call History"
    "contacts" -> "Contacts"
    "calendar" -> "Calendar Events"
    "wallpaper" -> "Wallpapers"
    "wifi" -> "Saved Wi-Fi"
    "bluetooth" -> "Bluetooth"
    "dns" -> "Private DNS"
    "system_settings" -> "System Settings"
    else -> id.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
fun SystemToolHostScreen(
    page: SystemToolPage,
    specialFocus: SpecialFocusPreset = SpecialFocusPreset.ALL,
    initialTab: Int = 0,
    installedApps: List<AppEntry> = emptyList(),
    state: SystemToolsUiState,
    bookmarks: List<FolderBookmark> = emptyList(),
    isRooted: Boolean,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onStartSpecialBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartSpecialRestore: (String, List<String>, String) -> Unit,
    onDeleteSpecialBackup: (String) -> Unit = {},
    onShareSpecialBackup: (String) -> Unit = {},
    onBrowseDirectory: (String) -> Unit,
    onCreateDirectory: (String) -> Unit,
    onStartPathBackup: (String, String, String, String, String) -> Unit,
    onStartPathRestore: (String, String, String) -> Unit,
    onDeletePathBackup: (String) -> Unit = {},
    onSharePathBackup: (String) -> Unit = {},
    onAddLocalBookmark: (String) -> Unit = {},
    onRemoveBookmark: (String) -> Unit = {},
    onBackupBookmark: (FolderBookmark, String, String, String) -> Unit = { _, _, _, _ -> },
    onLoadMessagePreviews: () -> Unit = {},
    onLoadCallLogPreviews: () -> Unit = {},
    onLoadWifiNetworks: () -> Unit = {},
    isDefaultSmsApp: () -> Boolean = { false },
    onBrowseAdb: (String) -> Unit,
    onToggleAdbSelection: (String) -> Unit,
    onMeasureAdbPath: (String) -> Unit,
    onLoadAdbIndex: (String) -> Unit,
    onStartAdbBackup: (String, Boolean, String, String) -> Unit,
    onStartAdbRestore: (String, List<String>, String) -> Unit,
    onMountInstalledApp: (String, Boolean) -> Unit,
    onMountSideloadedApk: (String, String, Boolean, String) -> Unit,
    onUnmountApp: (String) -> Unit,
    onSysMountMaintenance: (String) -> Unit,
    loadWallpaperPreview: suspend () -> Bitmap? = { null },
    wifiBatchNoticeDismissed: Boolean = false,
    onDismissWifiBatchNotice: () -> Unit = {},
    onGrantRcsAppOp: () -> Unit = {},
    onOpenOfflineMessages: () -> Unit = {},
    onOpenWallpaperViewer: (Bitmap?) -> Unit = {}
) {
    when (page) {
        SystemToolPage.SPECIAL -> SpecialDataScreen(
            focusPreset = specialFocus,
            initialTab = initialTab,
            categories = state.specialCategories,
            backups = state.specialBackups,
            messagePreviews = state.messagePreviews,
            callLogPreviews = state.callLogPreviews,
            wifiNetworks = state.wifiNetworks,
            isLoadingPreviews = state.isLoadingPreviews,
            isRooted = isRooted,
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onBack = onBack,
            onRefresh = onRefresh,
            loadWallpaperPreview = loadWallpaperPreview,
            onLoadMessagePreviews = onLoadMessagePreviews,
            onLoadCallLogPreviews = onLoadCallLogPreviews,
            onLoadWifiNetworks = onLoadWifiNetworks,
            isDefaultSmsApp = isDefaultSmsApp,
            onStartBackup = onStartSpecialBackup,
            onStartRestore = onStartSpecialRestore,
            onDeleteBackup = onDeleteSpecialBackup,
            onShareBackup = onShareSpecialBackup,
            wifiBatchNoticeDismissed = wifiBatchNoticeDismissed,
            onDismissWifiBatchNotice = onDismissWifiBatchNotice,
            onGrantRcsAppOp = onGrantRcsAppOp,
            onOpenOfflineMessages = onOpenOfflineMessages,
            onOpenWallpaperViewer = onOpenWallpaperViewer
        )
        SystemToolPage.PATHS -> PathsExplorerScreen(
            initialTab = initialTab,
            volumes = state.volumes,
            currentPath = state.currentBrowsePath,
            parentPath = state.parentBrowsePath,
            entries = state.directoryEntries,
            backups = state.pathBackups,
            bookmarks = bookmarks,
            isRooted = isRooted,
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onBack = onBack,
            onBrowse = onBrowseDirectory,
            onCreateDir = onCreateDirectory,
            onStartBackup = onStartPathBackup,
            onStartRestore = onStartPathRestore,
            onDeleteBackup = onDeletePathBackup,
            onShareBackup = onSharePathBackup,
            onAddLocalBookmark = onAddLocalBookmark,
            onRemoveBookmark = onRemoveBookmark,
            onBackupBookmark = onBackupBookmark
        )
        SystemToolPage.ADB -> AdbTreeScreen(
            isRooted = isRooted,
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            currentPath = state.adbCurrentPath,
            nodes = state.adbNodes,
            selectedPaths = state.adbSelectedPaths,
            sizeCache = state.adbSizeCache,
            backups = state.adbBackups,
            restoreIndex = state.adbRestoreIndex,
            onBack = onBack,
            onBrowse = onBrowseAdb,
            onToggleSelect = onToggleAdbSelection,
            onMeasure = onMeasureAdbPath,
            onLoadIndex = onLoadAdbIndex,
            onStartBackup = onStartAdbBackup,
            onStartRestore = onStartAdbRestore
        )
        SystemToolPage.SYS_MOUNT -> SysMountScreen(
            isRooted = isRooted,
            installedApps = installedApps,
            status = state.sysMountStatus,
            mounts = state.sysMounts,
            onBack = onBack,
            onRefresh = onRefresh,
            onMountInstalled = onMountInstalledApp,
            onMountApk = onMountSideloadedApk,
            onUnmount = onUnmountApp,
            onMaintenance = onSysMountMaintenance
        )
    }
}

@Composable
private fun SpecialDataScreen(
    focusPreset: SpecialFocusPreset,
    initialTab: Int = 0,
    categories: List<SpecialCategoryInfo>,
    backups: List<SpecialBackupRecord>,
    messagePreviews: List<MessagePreviewItem> = emptyList(),
    callLogPreviews: List<CallLogPreviewItem> = emptyList(),
    wifiNetworks: List<WifiNetworkEntry> = emptyList(),
    isLoadingPreviews: Boolean = false,
    isRooted: Boolean,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    loadWallpaperPreview: suspend () -> Bitmap?,
    onLoadMessagePreviews: () -> Unit = {},
    onLoadCallLogPreviews: () -> Unit = {},
    onLoadWifiNetworks: () -> Unit = {},
    isDefaultSmsApp: () -> Boolean = { false },
    onStartBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit,
    onDeleteBackup: (String) -> Unit = {},
    onShareBackup: (String) -> Unit = {},
    wifiBatchNoticeDismissed: Boolean = false,
    onDismissWifiBatchNotice: () -> Unit = {},
    onGrantRcsAppOp: () -> Unit = {},
    onOpenOfflineMessages: () -> Unit = {},
    onOpenWallpaperViewer: (Bitmap?) -> Unit = {}
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val listState = rememberLazyListState()
    var showOverflowMenu by remember { mutableStateOf(false) }
    val scopedCategories = remember(categories, focusPreset) {
        val filtered = if (focusPreset.scopedIds.isEmpty()) {
            categories
        } else {
            categories.filter { it.id in focusPreset.scopedIds }
        }
        filtered.sortedByDescending { focusPreset.preselectedIds.contains(it.id) }
    }
    val unlockedCategories = remember(scopedCategories, isRooted) {
        scopedCategories.filter { isRooted || it.available }
    }
    val lockedRootCategories = remember(scopedCategories, isRooted) {
        if (isRooted) emptyList() else scopedCategories.filter { !it.available }
    }
    val availableIds = remember(unlockedCategories) {
        unlockedCategories.map { it.id }.toSet()
    }
    val scopedBackups = remember(backups, focusPreset) {
        if (focusPreset.scopedIds.isEmpty()) {
            backups
        } else {
            backups.filter { rec -> rec.categories.any { it in focusPreset.scopedIds } }
        }
    }
    val showPortableJsonOption = remember(unlockedCategories) {
        unlockedCategories.any { it.supportsPortableJson }
    }

    var selectedIds by remember(focusPreset, availableIds) {
        val initial = focusPreset.preselectedIds.filter { availableIds.isEmpty() || availableIds.contains(it) }.toSet()
        val fallback = unlockedCategories.filter { !it.destructiveOptIn }.map { it.id }.toSet()
        mutableStateOf(initial.ifEmpty { fallback })
    }
    var confirmSystemSettings by remember { mutableStateOf(false) }
    var showBackupOptionsDialog by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<SpecialBackupRecord?>(null) }
    var pendingDeleteBackup by remember { mutableStateOf<SpecialBackupRecord?>(null) }
    var wallpaperPickUri by remember { mutableStateOf<Uri?>(null) }
    var pendingActionAfterPerms by remember { mutableStateOf<(() -> Unit)?>(null) }
    var portableJson by remember { mutableStateOf(true) }
    var showRootOnlyCategories by remember { mutableStateOf(false) }
    var showMessagePreviewSheet by remember { mutableStateOf(false) }
    var showCallLogPreviewSheet by remember { mutableStateOf(false) }
    var showWifiNetworksSheet by remember { mutableStateOf(false) }
    var showPermissionHelp by remember { mutableStateOf(false) }
    var showRootRequiredNotice by remember { mutableStateOf(false) }
    var afterSmsRole by remember { mutableStateOf<(() -> Unit)?>(null) }
    val restoreSmsRoleLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val next = afterSmsRole
        afterSmsRole = null
        next?.invoke()
    }

    LaunchedEffect(focusPreset) {
        if (focusPreset == SpecialFocusPreset.WIFI) {
            onLoadWifiNetworks()
        }
    }

    val wallpaperPreview by produceState<Bitmap?>(initialValue = null, key1 = focusPreset) {
        if (focusPreset == SpecialFocusPreset.WALLPAPERS || focusPreset == SpecialFocusPreset.WIFI) {
            value = loadWallpaperPreview()
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.isNotEmpty() && grants.values.all { it }) {
            onRefresh()
            pendingActionAfterPerms?.invoke()
        } else if (isRooted) {
            // Root can lift the "restricted settings" block and grant the permission itself
            // (done in the engine), so continue instead of stopping the user.
            onRefresh()
            pendingActionAfterPerms?.invoke()
        } else {
            // Denied (or blocked by Android's "restricted settings" for sideloaded apps):
            // tell the user exactly where to allow it instead of failing silently.
            showPermissionHelp = true
        }
        pendingActionAfterPerms = null
    }

    val wallpaperPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) wallpaperPickUri = uri
    }

    fun runWithPermissions(cats: Collection<String>, action: () -> Unit) {
        // Root does not exempt RevBackup from runtime permissions: contacts/SMS/call-log/calendar
        // are read through ContentProviders, which still check the app's own grants.
        val needed = buildList {
            if ("contacts" in cats) {
                add(Manifest.permission.READ_CONTACTS)
                add(Manifest.permission.WRITE_CONTACTS)
            }
            if ("calendar" in cats) {
                add(Manifest.permission.READ_CALENDAR)
                add(Manifest.permission.WRITE_CALENDAR)
            }
            if ("messages" in cats) {
                add(Manifest.permission.READ_SMS)
            }
            if ("call_logs" in cats) {
                add(Manifest.permission.READ_CALL_LOG)
                add(Manifest.permission.WRITE_CALL_LOG)
            }
        }.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (needed.isEmpty()) {
            action()
        } else {
            pendingActionAfterPerms = action
            permLauncher.launch(needed.toTypedArray())
        }
    }

    if (showPermissionHelp) {
        AlertDialog(
            onDismissRequest = { showPermissionHelp = false },
            title = { Text("Permission needed") },
            text = {
                Text(
                    "Android didn't allow this permission, so the backup can't read it.\n\n" +
                        "1. Tap \"Open app settings\" below.\n" +
                        "2. Open \"Permissions\" and allow Contacts, Calendar, SMS and Call logs as needed.\n" +
                        "3. If a permission is greyed out: tap the ⋮ menu (top right) and choose " +
                        "\"Allow restricted settings\", then try again.\n\n" +
                        "Then come back and tap Backup again."
                )
            },
            confirmButton = {
                Button(onClick = {
                    showPermissionHelp = false
                    runCatching {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(Uri.fromParts("package", context.packageName, null))
                        )
                    }
                }) { Text("Open app settings") }
            },
            dismissButton = { TextButton(onClick = { showPermissionHelp = false }) { Text("Not now") } }
        )
    }

    BackHandler(onBack = onBack)

    val stitchHeaderTitle = when (focusPreset) {
        SpecialFocusPreset.MESSAGES -> "Messages backup"
        SpecialFocusPreset.CONTACTS -> "Call logs backup"
        SpecialFocusPreset.WIFI -> "WiFi networks backup"
        SpecialFocusPreset.WALLPAPERS -> "Wallpapers backup"
        SpecialFocusPreset.CALENDAR -> "Calendar backup"
        SpecialFocusPreset.DEVICE_BT -> "Device settings"
        SpecialFocusPreset.ALL -> "Phone data backup"
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        onClick = onBack,
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("special_back_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = cs.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                    Text(
                        text = stitchHeaderTitle,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Box {
                    Surface(
                        onClick = { showOverflowMenu = true },
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("special_more_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More options",
                                tint = cs.onSurface,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showOverflowMenu,
                        onDismissRequest = { showOverflowMenu = false }
                    ) {
                        val safeAll = unlockedCategories.filter { !it.destructiveOptIn }.map { it.id }.toSet()
                        if (safeAll.size > 1) {
                            val allSelected = selectedIds.size >= safeAll.size
                            DropdownMenuItem(
                                text = { Text(if (allSelected) "Clear selection" else "Select all items") },
                                leadingIcon = {
                                    Icon(
                                        if (allSelected) Icons.Rounded.Deselect else Icons.Rounded.SelectAll,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    selectedIds = if (allSelected) emptySet() else safeAll
                                    showOverflowMenu = false
                                }
                            )
                        }
                        if (focusPreset == SpecialFocusPreset.MESSAGES || focusPreset == SpecialFocusPreset.ALL) {
                            DropdownMenuItem(
                                text = { Text("Preview live messages") },
                                leadingIcon = { Icon(Icons.Rounded.Visibility, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    runWithPermissions(listOf("messages")) {
                                        onLoadMessagePreviews()
                                        showMessagePreviewSheet = true
                                    }
                                }
                            )
                        }
                        if (focusPreset == SpecialFocusPreset.CONTACTS || focusPreset == SpecialFocusPreset.ALL) {
                            DropdownMenuItem(
                                text = { Text("Preview recent calls") },
                                leadingIcon = { Icon(Icons.Rounded.History, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    runWithPermissions(listOf("call_logs")) {
                                        onLoadCallLogPreviews()
                                        showCallLogPreviewSheet = true
                                    }
                                }
                            )
                        }
                        if (focusPreset == SpecialFocusPreset.WIFI) {
                            DropdownMenuItem(
                                text = { Text("View Wi-Fi passwords") },
                                leadingIcon = { Icon(Icons.Rounded.WifiLock, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    onLoadWifiNetworks()
                                    showWifiNetworksSheet = true
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Refresh counts") },
                            leadingIcon = { Icon(Icons.Rounded.Refresh, contentDescription = null) },
                            onClick = {
                                showOverflowMenu = false
                                onRefresh()
                                if (focusPreset == SpecialFocusPreset.WIFI) onLoadWifiNetworks()
                            }
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            if (focusPreset != SpecialFocusPreset.WIFI) {
                ExtendedFloatingActionButton(
                    onClick = {
                        if (selectedIds.isEmpty() && unlockedCategories.isNotEmpty()) {
                            selectedIds = unlockedCategories.filter { !it.destructiveOptIn }.map { it.id }.toSet()
                        }
                        if (selectedIds.isNotEmpty()) {
                            showBackupOptionsDialog = true
                        } else if (!isRooted && lockedRootCategories.isNotEmpty()) {
                            showRootRequiredNotice = true
                        }
                    },
                    shape = RoundedCornerShape(22.dp),
                    containerColor = cs.primary,
                    contentColor = cs.onPrimary,
                    modifier = Modifier
                        .navigationBarsPadding()
                        .testTag("special_backup_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Create backup",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    ) { pad ->
        // "Restore ..." entry points open this page scrolled to the saved backups.
        LaunchedEffect(initialTab, focusPreset) {
            if (initialTab == 1) {
                val cardsAbove = listOf(
                    focusPreset == SpecialFocusPreset.WIFI,
                    focusPreset == SpecialFocusPreset.WALLPAPERS ||
                        (focusPreset == SpecialFocusPreset.WIFI && wallpaperPreview != null),
                    focusPreset == SpecialFocusPreset.DEVICE_BT,
                    focusPreset == SpecialFocusPreset.MESSAGES && !isDefaultSmsApp()
                ).count { it }
                listState.animateScrollToItem(cardsAbove)
            }
        }
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 104.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // WiFi Networks Grid Card (Stitch revbackup_wifi_networks_backup)
            if (focusPreset == SpecialFocusPreset.WIFI) {
                item {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = cs.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "WiFi networks on device (${wifiNetworks.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface
                                )
                                IconButton(
                                    onClick = {
                                        onLoadWifiNetworks()
                                        showWifiNetworksSheet = true
                                    },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("wifi_view_passwords_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.WifiLock,
                                        contentDescription = "View saved Wi-Fi networks and passwords",
                                        tint = cs.primary
                                    )
                                }
                            }

                            if (wifiNetworks.isNotEmpty()) {
                                val rows = wifiNetworks.take(8).chunked(4)
                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    rows.forEach { rowItems ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                                        ) {
                                            rowItems.forEach { entry ->
                                                Column(
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .clip(RoundedCornerShape(14.dp))
                                                        .clickable { showWifiNetworksSheet = true }
                                                        .padding(vertical = 4.dp),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(56.dp)
                                                            .clip(CircleShape)
                                                            .background(cs.secondaryContainer),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.Wifi,
                                                            contentDescription = entry.ssid,
                                                            tint = cs.primary,
                                                            modifier = Modifier.size(26.dp)
                                                        )
                                                    }
                                                    Text(
                                                        text = entry.ssid,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontFamily = MonoFontFamily,
                                                        color = cs.onSurfaceVariant,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                        textAlign = TextAlign.Center
                                                    )
                                                }
                                            }
                                            repeat(4 - rowItems.size) {
                                                Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(cs.surfaceContainerHigh)
                                        .clickable {
                                            onLoadWifiNetworks()
                                            showWifiNetworksSheet = true
                                        }
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .background(cs.secondaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Wifi,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (isRooted) "Tap to inspect saved Wi-Fi networks" else "Root unlocks saved Wi-Fi passwords",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = cs.onSurface
                                        )
                                        Text(
                                            text = "Includes SSIDs, security keys & wallpapers",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                }
                            }

                            Button(
                                onClick = {
                                    if (selectedIds.isEmpty()) {
                                        selectedIds = unlockedCategories.filter { !it.destructiveOptIn }.map { it.id }.toSet()
                                    }
                                    if (selectedIds.isNotEmpty()) {
                                        showBackupOptionsDialog = true
                                    } else if (!isRooted && lockedRootCategories.isNotEmpty()) {
                                        showRootRequiredNotice = true
                                    }
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = cs.secondaryContainer,
                                    contentColor = cs.onSecondaryContainer
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("special_backup_button")
                            ) {
                                Text(
                                    text = "Backup all",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Wallpapers Preview Card when WALLPAPERS or WIFI is selected
            if (focusPreset == SpecialFocusPreset.WALLPAPERS || (focusPreset == SpecialFocusPreset.WIFI && wallpaperPreview != null)) {
                item {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = cs.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Wallpapers",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(104.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(cs.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (wallpaperPreview != null) {
                                        Image(
                                            bitmap = wallpaperPreview!!.asImageBitmap(),
                                            contentDescription = "Current home screen wallpaper preview",
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomStart)
                                                .padding(8.dp)
                                                .clip(CircleShape)
                                                .background(cs.surface)
                                                .padding(horizontal = 10.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = "Home screen",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurface
                                            )
                                        }
                                    } else {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Icon(Icons.Rounded.Wallpaper, contentDescription = null, tint = cs.primary, modifier = Modifier.size(22.dp))
                                            Text("Home screen", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                        }
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(104.dp)
                                        .clip(RoundedCornerShape(18.dp))
                                        .background(cs.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(Icons.Rounded.Lock, contentDescription = null, tint = cs.tertiary, modifier = Modifier.size(22.dp))
                                        Text(
                                            text = if (wallpaperPickUri != null) "Custom photo ready" else "Lock screen",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                            if (!isRooted) {
                                FilledTonalButton(
                                    onClick = {
                                        wallpaperPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    },
                                    shape = CircleShape,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("pick_wallpaper_photo_button")
                                ) {
                                    Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (wallpaperPickUri != null) "Wallpaper photo selected" else "Pick wallpaper image")
                                }
                            }
                        }
                    }
                }
            }

            // Warning banner for Device Settings
            if (focusPreset == SpecialFocusPreset.DEVICE_BT) {
                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = vault.warningContainer,
                        contentColor = vault.onWarningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(Icons.Rounded.WarningAmber, contentDescription = null, modifier = Modifier.size(20.dp))
                            Text(
                                text = "Only restore system preferences on the same Android version and ROM to avoid layout or theme glitches.",
                                style = MaterialTheme.typography.bodySmall,
                                color = vault.onWarningContainer
                            )
                        }
                    }
                }
            }

            // Non-root SMS default helper banner
            if (focusPreset == SpecialFocusPreset.MESSAGES && !isDefaultSmsApp()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = vault.warningContainer,
                        contentColor = vault.onWarningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Temporary SMS role for restore",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = vault.onWarningContainer
                                )
                                Text(
                                    text = "Android requires setting RevBackup as default SMS app temporarily to restore messages.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = vault.onWarningContainer.copy(alpha = 0.86f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            SwiftTonalPillButton(
                                text = "Set default",
                                containerColor = vault.onWarningContainer,
                                tint = vault.warningContainer,
                                onClick = {
                                    runCatching {
                                        val intent = com.revbackup.app.service.DefaultSmsRoleHelper.createRequestRoleIntent(context)
                                        if (intent != null) {
                                            afterSmsRole = { onRefresh() }
                                            restoreSmsRoleLauncher.launch(intent)
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }

            // Card: Device backups (Stitch revbackup_messages_backup / revbackup_call_logs_backup / revbackup_wifi_networks_backup)
            item {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (scopedBackups.isEmpty()) "Device backups" else "Device backups (${scopedBackups.size})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface
                            )
                            if (focusPreset == SpecialFocusPreset.MESSAGES || focusPreset == SpecialFocusPreset.ALL) {
                                TextButton(
                                    onClick = {
                                        runWithPermissions(listOf("messages")) {
                                            onLoadMessagePreviews()
                                            showMessagePreviewSheet = true
                                        }
                                    },
                                    modifier = Modifier.testTag("messages_preview_button")
                                ) {
                                    Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Preview", style = MaterialTheme.typography.labelMedium)
                                }
                            } else if (focusPreset == SpecialFocusPreset.CONTACTS) {
                                TextButton(
                                    onClick = {
                                        runWithPermissions(listOf("call_logs")) {
                                            onLoadCallLogPreviews()
                                            showCallLogPreviewSheet = true
                                        }
                                    },
                                    modifier = Modifier.testTag("call_logs_preview_button")
                                ) {
                                    Icon(Icons.Rounded.History, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Preview", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }

                        if (scopedBackups.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(80.dp)
                                        .clip(CircleShape)
                                        .background(cs.secondaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CreateNewFolder,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(36.dp)
                                    )
                                }
                                Text(
                                    text = "No local backups on device",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                scopedBackups.forEachIndexed { idx, rec ->
                                    val relevantCats = if (focusPreset.scopedIds.isEmpty()) {
                                        rec.categories
                                    } else {
                                        rec.categories.filter { it in focusPreset.scopedIds }.ifEmpty { rec.categories }
                                    }
                                    val friendlyTime = formatFriendlyTimestamp(rec.createdAt).ifBlank { rec.createdAt.ifBlank { "Saved backup" } }
                                    val subtitleText = buildString {
                                        append(relevantCats.joinToString(", ") { friendlySpecialCategoryLabel(it) })
                                        if (rec.encrypted) append(" · Encrypted")
                                    }
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = cs.surfaceContainerHigh,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(14.dp),
                                            verticalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(42.dp)
                                                        .clip(RoundedCornerShape(12.dp))
                                                        .background(cs.secondaryContainer),
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    Icon(
                                                        imageVector = if (rec.encrypted) Icons.Rounded.Lock else Icons.Rounded.Restore,
                                                        contentDescription = null,
                                                        tint = cs.onSecondaryContainer,
                                                        modifier = Modifier.size(21.dp)
                                                    )
                                                }
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                                ) {
                                                    Text(
                                                        text = friendlyTime,
                                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                        color = cs.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = subtitleText,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = cs.onSurfaceVariant,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Button(
                                                    onClick = { pendingRestore = rec },
                                                    shape = CircleShape,
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .height(44.dp)
                                                        .testTag("special_restore_backup_${idx}")
                                                ) {
                                                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text("Restore", fontWeight = FontWeight.SemiBold)
                                                }
                                                FilledTonalIconButton(
                                                    onClick = { onShareBackup(rec.ref) },
                                                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                                                        containerColor = cs.surfaceContainerHighest,
                                                        contentColor = cs.onSurface
                                                    ),
                                                    modifier = Modifier
                                                        .size(48.dp)
                                                        .testTag("special_share_backup_${idx}")
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Share,
                                                        contentDescription = "Export or share backup ZIP",
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                }
                                                FilledTonalIconButton(
                                                    onClick = { pendingDeleteBackup = rec },
                                                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                                                        containerColor = cs.errorContainer,
                                                        contentColor = cs.onErrorContainer
                                                    ),
                                                    modifier = Modifier
                                                        .size(48.dp)
                                                        .testTag("special_delete_backup_${idx}")
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.DeleteOutline,
                                                        contentDescription = "Delete backup snapshot",
                                                        modifier = Modifier.size(20.dp)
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

            // Card: Cloud backups (Stitch revbackup_messages_backup / revbackup_call_logs_backup / revbackup_wifi_networks_backup)
            item {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "Cloud backups",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 14.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(80.dp)
                                    .clip(CircleShape)
                                    .background(cs.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (hasCloudConnected) Icons.Rounded.CloudDone else Icons.Rounded.Cloud,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(36.dp)
                                )
                            }
                            Text(
                                text = if (hasCloudConnected) {
                                    "Cloud service connected for off-device backup sync"
                                } else {
                                    "RevBackup is not connected with a cloud service"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                            Button(
                                onClick = onOpenCloudSetup,
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = cs.secondaryContainer,
                                    contentColor = cs.onSecondaryContainer
                                ),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("special_connect_cloud_button")
                            ) {
                                Text(
                                    text = if (hasCloudConnected) "Manage cloud accounts" else "Connect a cloud account",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // Choose what to save checklist + JSON format card
            item {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Choose what to save",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        unlockedCategories.forEach { cat ->
                            val checked = selectedIds.contains(cat.id)
                            val countLabel = cat.itemCount?.let { count ->
                                when (cat.id) {
                                    "contacts" -> "$count contact${if (count == 1) "" else "s"}"
                                    "messages" -> "$count message${if (count == 1) "" else "s"}"
                                    "call_logs" -> "$count call${if (count == 1) "" else "s"}"
                                    "calendar" -> "$count event${if (count == 1) "" else "s"}"
                                    else -> "$count item${if (count == 1) "" else "s"}"
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        if (cat.destructiveOptIn && !checked) confirmSystemSettings = true
                                        else selectedIds = if (checked) selectedIds - cat.id else selectedIds + cat.id
                                    }
                                    .padding(vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = cat.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = if (cat.destructiveOptIn) vault.danger else cs.onSurface
                                        )
                                        if (countLabel != null) {
                                            StatusPill(
                                                text = countLabel,
                                                color = cs.onSecondaryContainer,
                                                containerColor = cs.secondaryContainer
                                            )
                                        }
                                    }
                                    Text(
                                        text = cat.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                ExpressiveCheckCircle(checked = checked)
                            }
                        }

                        if (lockedRootCategories.isNotEmpty()) {
                            SubtleRowDivider(startIndent = 0.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable { showRootOnlyCategories = !showRootOnlyCategories }
                                    .padding(vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "More with Root (${lockedRootCategories.size})",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurfaceVariant
                                )
                                Icon(
                                    imageVector = if (showRootOnlyCategories) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = if (showRootOnlyCategories) "Hide root items" else "Show root items",
                                    tint = cs.onSurfaceVariant
                                )
                            }
                            AnimatedVisibility(visible = showRootOnlyCategories) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    lockedRootCategories.forEach { cat ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 4.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp)
                                            ) {
                                                Text(
                                                    text = cat.title,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = cs.onSurfaceVariant
                                                )
                                                Text(
                                                    text = cat.subtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = cs.onSurfaceVariant.copy(alpha = 0.8f)
                                                )
                                            }
                                            Spacer(Modifier.width(8.dp))
                                            StatusPill(
                                                text = "Root",
                                                color = vault.onWarningContainer,
                                                containerColor = vault.warningContainer,
                                                icon = Icons.Rounded.Lock
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (showPortableJsonOption) {
                            SubtleRowDivider(startIndent = 0.dp)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text("Universal format (JSON)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        "Safe cross-ROM restore & duplicate prevention",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                RevBackupSwitch(checked = portableJson, onCheckedChange = { portableJson = it })
                            }
                        }
                    }
                }
            }
        }
    }

    when (focusPreset) {
        SpecialFocusPreset.MESSAGES -> {
            SwiftMessagesFlowScreen(
                categories = scopedCategories,
                backups = scopedBackups,
                messagePreviews = messagePreviews,
                isLoadingPreviews = isLoadingPreviews,
                isRooted = isRooted,
                hasCloudConnected = hasCloudConnected,
                onOpenCloudSetup = onOpenCloudSetup,
                onBack = onBack,
                onLoadMessagePreviews = onLoadMessagePreviews,
                isDefaultSmsApp = isDefaultSmsApp,
                runWithPermissions = ::runWithPermissions,
                onStartBackup = onStartBackup,
                onStartRestore = onStartRestore,
                onDeleteBackup = onDeleteBackup,
                onShareBackup = onShareBackup,
                onGrantRcsAppOp = onGrantRcsAppOp,
                onOpenOfflineMessages = onOpenOfflineMessages
            )
            return
        }
        SpecialFocusPreset.CONTACTS -> {
            SwiftCallLogsFlowScreen(
                categories = scopedCategories,
                backups = scopedBackups,
                callLogPreviews = callLogPreviews,
                isLoadingPreviews = isLoadingPreviews,
                hasCloudConnected = hasCloudConnected,
                onOpenCloudSetup = onOpenCloudSetup,
                onBack = onBack,
                onLoadCallLogPreviews = onLoadCallLogPreviews,
                runWithPermissions = ::runWithPermissions,
                onStartBackup = onStartBackup,
                onStartRestore = onStartRestore,
                onDeleteBackup = onDeleteBackup,
                onShareBackup = onShareBackup
            )
            return
        }
        SpecialFocusPreset.WALLPAPERS -> {
            SwiftWallpapersFlowScreen(
                backups = scopedBackups,
                wallpaperPreview = wallpaperPreview,
                isRooted = isRooted,
                hasCloudConnected = hasCloudConnected,
                onOpenCloudSetup = onOpenCloudSetup,
                onBack = onBack,
                onRefresh = onRefresh,
                onStartBackup = onStartBackup,
                onStartRestore = onStartRestore,
                onDeleteBackup = onDeleteBackup,
                onOpenWallpaperViewer = onOpenWallpaperViewer
            )
            return
        }
        SpecialFocusPreset.WIFI -> {
            SwiftWifiFlowScreen(
                backups = scopedBackups,
                wifiNetworks = wifiNetworks,
                isRooted = isRooted,
                hasCloudConnected = hasCloudConnected,
                wifiBatchNoticeDismissed = wifiBatchNoticeDismissed,
                onDismissWifiBatchNotice = onDismissWifiBatchNotice,
                onOpenCloudSetup = onOpenCloudSetup,
                onBack = onBack,
                onLoadWifiNetworks = onLoadWifiNetworks,
                onStartBackup = onStartBackup,
                onStartRestore = onStartRestore,
                onDeleteBackup = onDeleteBackup
            )
            return
        }
        else -> Unit
    }

    if (showRootRequiredNotice) {
        AlertDialog(
            onDismissRequest = { showRootRequiredNotice = false },
            title = { Text("Root access required") },
            text = {
                Text(
                    "Android blocks reading ${focusPreset.title} without Root privileges. Grant Root in Magisk/KernelSU or switch to Root mode in Settings -> Privilege Mode.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(shape = CircleShape, onClick = { showRootRequiredNotice = false }) { Text("Got it") }
            }
        )
    }

    if (confirmSystemSettings) {
        DestructiveConfirmDialog(
            title = "Include Device Settings?",
            message = "Restoring device settings replaces your current system settings and requires a reboot. Include it anyway?",
            confirmLabel = "Include",
            onConfirm = { selectedIds = selectedIds + "system_settings"; confirmSystemSettings = false },
            onDismiss = { confirmSystemSettings = false }
        )
    }

    if (showBackupOptionsDialog) {
        var passphrase by remember { mutableStateOf("") }
        var toDevice by remember { mutableStateOf(true) }
        var toCloud by remember { mutableStateOf(false) }
        val selectedNames = remember(selectedIds) {
            selectedIds.joinToString(", ") { friendlySpecialCategoryLabel(it) }
        }
        AlertDialog(
            onDismissRequest = { showBackupOptionsDialog = false },
            title = { Text("Back up ${focusPreset.title}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = buildString {
                            append("Saving: $selectedNames.")
                            if (showPortableJsonOption) {
                                append(if (portableJson) " Using universal JSON format for safe cross-ROM restore." else " Using raw database format.")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "Select backup locations",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = toDevice,
                            onClick = { toDevice = !toDevice || !toCloud },
                            label = { Text("Device") },
                            leadingIcon = {
                                Icon(
                                    if (toDevice) Icons.Rounded.Check else Icons.Rounded.PhoneAndroid,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = toCloud && hasCloudConnected,
                            onClick = {
                                if (!hasCloudConnected) {
                                    showBackupOptionsDialog = false
                                    onOpenCloudSetup()
                                } else {
                                    toCloud = !toCloud
                                }
                            },
                            label = { Text(if (hasCloudConnected) "Cloud" else "Cloud +") },
                            leadingIcon = {
                                Icon(
                                    if (toCloud && hasCloudConnected) Icons.Rounded.Check else Icons.Rounded.Cloud,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    SecretTextField(
                        value = passphrase,
                        onValueChange = { passphrase = it },
                        label = "Password (optional)"
                    )
                }
            },
            confirmButton = {
                Button(
                    shape = CircleShape,
                    enabled = toDevice || (toCloud && hasCloudConnected),
                    onClick = {
                        val cats = selectedIds.toList()
                        val pick = wallpaperPickUri
                        val destId = if (toCloud && hasCloudConnected) "auto" else "local"
                        showBackupOptionsDialog = false
                        runWithPermissions(cats) {
                            onStartBackup(cats, passphrase, destId, if (showPortableJsonOption) portableJson else false, pick)
                        }
                    }
                ) { Text("Start Backup") }
            },
            dismissButton = { TextButton(onClick = { showBackupOptionsDialog = false }) { Text("Cancel") } }
        )
    }

    pendingRestore?.let { rec ->
        var pass by remember { mutableStateOf("") }
        val restoreCats = remember(rec, focusPreset) {
            if (focusPreset.scopedIds.isEmpty()) rec.categories
            else rec.categories.filter { it in focusPreset.scopedIds }.ifEmpty { rec.categories }
        }
        val restoreLabels = remember(restoreCats) {
            restoreCats.joinToString(", ") { friendlySpecialCategoryLabel(it) }
        }
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Restore ${focusPreset.title}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Restores $restoreLabels cleanly without creating duplicates.${if (isRooted) " A reboot is recommended afterwards." else ""}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    if (rec.encrypted) {
                        SecretTextField(value = pass, onValueChange = { pass = it }, label = "Backup Password")
                    }
                }
            },
            confirmButton = {
                Button(
                    shape = CircleShape,
                    onClick = {
                        val targetRef = rec.ref
                        val cats = restoreCats
                        val enteredPass = pass
                        pendingRestore = null
                        val go = { runWithPermissions(cats) { onStartRestore(targetRef, cats, enteredPass) } }
                        val needsSmsRole = "messages" in cats && !isDefaultSmsApp()
                        val roleIntent = if (needsSmsRole) {
                            runCatching { com.revbackup.app.service.DefaultSmsRoleHelper.createRequestRoleIntent(context) }.getOrNull()
                        } else null
                        if (roleIntent != null) {
                            // Android only lets the default SMS app write messages: ask for the role first,
                            // then continue the restore automatically.
                            afterSmsRole = go
                            runCatching { restoreSmsRoleLauncher.launch(roleIntent) }.onFailure { afterSmsRole = null; go() }
                        } else go()
                    }
                ) { Text("Restore") }
            },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } }
        )
    }

    pendingDeleteBackup?.let { rec ->
        val labels = rec.categories.joinToString(", ") { friendlySpecialCategoryLabel(it) }
        DestructiveConfirmDialog(
            title = "Delete Backup?",
            message = "Permanently remove the $labels backup from ${formatFriendlyTimestamp(rec.createdAt)}?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteBackup = null
            },
            onDismiss = { pendingDeleteBackup = null }
        )
    }

    if (showMessagePreviewSheet) {
        MessagePreviewBottomSheet(
            messages = messagePreviews,
            isLoading = isLoadingPreviews,
            onDismiss = { showMessagePreviewSheet = false }
        )
    }

    if (showCallLogPreviewSheet) {
        CallLogPreviewBottomSheet(
            calls = callLogPreviews,
            isLoading = isLoadingPreviews,
            onDismiss = { showCallLogPreviewSheet = false }
        )
    }

    if (showWifiNetworksSheet) {
        WifiNetworksModalSheet(
            networks = wifiNetworks,
            isLoading = isLoadingPreviews,
            isRooted = isRooted,
            onDismiss = { showWifiNetworksSheet = false }
        )
    }
}
