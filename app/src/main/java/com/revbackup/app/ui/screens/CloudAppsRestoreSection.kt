package com.revbackup.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.ui.components.AppIconBadge
import com.revbackup.app.ui.components.CircularIconButton
import com.revbackup.app.ui.components.EmptyVaultState
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.viewmodel.CloudRestoreFilter
import com.revbackup.app.ui.viewmodel.CloudUiState
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*

/**
 * Dedicated full-screen Cloud Synced Apps & Cloud Restore page (matching Swift Backup's
 * separate Cloud Apps destination rather than mixing Device/Cloud tabs inside Local Apps).
 */
@Composable
fun CloudAppsScreen(
    cloudState: CloudUiState,
    installedApps: List<AppEntry>,
    localBackedUpCount: Int,
    appTags: Map<String, List<String>>,
    isRooted: Boolean,
    getCachedAppIcon: (String) -> Bitmap?,
    loadAppIconAsync: suspend (String) -> Bitmap?,
    onBack: () -> Unit,
    onOpenLocalApps: () -> Unit,
    onOpenDeviceBackups: () -> Unit,
    onRefreshCloud: () -> Unit,
    onSelectCloudDest: (String) -> Unit,
    onSelectDeviceFolder: (String) -> Unit,
    onSelectFilter: (CloudRestoreFilter) -> Unit,
    onToggleSelectPackage: (String) -> Unit,
    onSelectAllVisible: (Set<String>) -> Unit,
    onClearSelection: () -> Unit,
    onOpenCloudSetup: () -> Unit,
    onInspectCloudApp: (AppEntry) -> Unit,
    onStartCloudRestore: (List<CloudAppBackupEntry>, CloudRestoreOptions) -> Unit,
    onDownloadCloudApps: (List<CloudAppBackupEntry>, Set<BackupItemType>) -> Unit,
    onDeleteCloudApps: (List<CloudAppBackupEntry>) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var searchOpen by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var showModeMenu by remember { mutableStateOf(false) }

    val cloudAppCount = remember(cloudState.deviceFilteredCloudApps) {
        cloudState.deviceFilteredCloudApps.map { it.packageName }.distinct().size
    }

    BackHandler {
        if (searchOpen) {
            searchOpen = false
            searchQuery = ""
        } else if (cloudState.selectedCloudPackages.isNotEmpty()) {
            onClearSelection()
        } else {
            onBack()
        }
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(cs.surface)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        onClick = onBack,
                        containerColor = cs.surfaceContainerHigh,
                        contentColor = cs.onSurface,
                        size = 40.dp,
                        modifier = Modifier.testTag("cloud_apps_back_button")
                    )

                    Box(modifier = Modifier.weight(1f)) {
                        Column(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { showModeMenu = true }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("cloud_apps_mode_dropdown_trigger"),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = "CLOUD APPS",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(
                                    imageVector = Icons.Rounded.ArrowDropDown,
                                    contentDescription = "Switch app backups view",
                                    tint = cs.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Text(
                                text = when {
                                    cloudState.selectedCloudPackages.isNotEmpty() ->
                                        "${cloudState.selectedCloudPackages.size} selected for restore"
                                    cloudState.isLoadingCloudApps -> "Scanning cloud…"
                                    else -> "$cloudAppCount app${if (cloudAppCount == 1) "" else "s"} in cloud"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                color = if (cloudState.selectedCloudPackages.isNotEmpty()) cs.primary else cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        DropdownMenu(
                            expanded = showModeMenu,
                            onDismissRequest = { showModeMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Local apps") },
                                leadingIcon = { Icon(Icons.Rounded.Apps, contentDescription = null) },
                                onClick = {
                                    showModeMenu = false
                                    onOpenLocalApps()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Device backups ($localBackedUpCount)") },
                                leadingIcon = { Icon(Icons.Rounded.PhoneAndroid, contentDescription = null) },
                                onClick = {
                                    showModeMenu = false
                                    onOpenDeviceBackups()
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (cloudAppCount > 0) "Cloud synced apps ($cloudAppCount)"
                                        else "Cloud synced apps"
                                    )
                                },
                                leadingIcon = { Icon(Icons.Rounded.Check, contentDescription = null, tint = cs.primary) },
                                onClick = { showModeMenu = false }
                            )
                        }
                    }

                    CircularIconButton(
                        icon = if (searchOpen) Icons.Rounded.Close else Icons.Rounded.Search,
                        contentDescription = if (searchOpen) "Close search" else "Search cloud apps",
                        onClick = {
                            if (searchOpen) {
                                searchOpen = false
                                searchQuery = ""
                            } else {
                                searchOpen = true
                            }
                        },
                        containerColor = if (searchOpen) cs.primary else cs.surfaceContainerHigh,
                        contentColor = if (searchOpen) cs.onPrimary else cs.onSurface,
                        size = 40.dp,
                        modifier = Modifier.testTag("cloud_apps_search_button")
                    )

                    CircularIconButton(
                        icon = Icons.Rounded.Refresh,
                        contentDescription = "Refresh cloud apps",
                        onClick = onRefreshCloud,
                        containerColor = cs.surfaceContainerHigh,
                        contentColor = cs.onSurface,
                        size = 40.dp,
                        modifier = Modifier.testTag("cloud_apps_refresh_button")
                    )
                }

                if (searchOpen) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("Search cloud apps, package or device…") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Rounded.Clear, contentDescription = "Clear search")
                                }
                            }
                        },
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 10.dp)
                            .testTag("cloud_apps_search_field")
                    )
                }

                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = cs.outlineVariant.copy(alpha = 0.35f)
                )
            }
        }
    ) { innerPadding ->
        CloudAppsRestoreBody(
            cloudState = cloudState,
            installedApps = installedApps,
            searchQuery = searchQuery,
            appTags = appTags,
            isRooted = isRooted,
            getCachedAppIcon = getCachedAppIcon,
            loadAppIconAsync = loadAppIconAsync,
            onRefreshCloud = onRefreshCloud,
            onSelectCloudDest = onSelectCloudDest,
            onSelectDeviceFolder = onSelectDeviceFolder,
            onSelectFilter = onSelectFilter,
            onToggleSelectPackage = onToggleSelectPackage,
            onSelectAllVisible = onSelectAllVisible,
            onClearSelection = onClearSelection,
            onOpenCloudSetup = onOpenCloudSetup,
            onInspectCloudApp = onInspectCloudApp,
            onStartCloudRestore = onStartCloudRestore,
            onDownloadCloudApps = onDownloadCloudApps,
            onDeleteCloudApps = onDeleteCloudApps,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        )
    }
}

/**
 * Grouped view-model representation of an app backed up in cloud storage.
 */
data class GroupedCloudApp(
    val packageName: String,
    val latest: CloudAppBackupEntry,
    val snapshotCount: Int,
    val installedApp: AppEntry?,
    val isMissing: Boolean,
    val isNewerInCloud: Boolean
)

/**
 * Computes grouped & filtered cloud app entries matching search query, device folder, and scope.
 */
fun computeGroupedCloudApps(
    cloudState: CloudUiState,
    installedApps: List<AppEntry>,
    searchQuery: String,
    appTags: Map<String, List<String>>
): List<GroupedCloudApp> {
    val installedByPkg = installedApps.filter { it.isInstalled }.associateBy { it.packageName }
    val grouped = cloudState.deviceFilteredCloudApps
        .groupBy { it.packageName }
        .map { (pkg, list) ->
            val sorted = list.sortedByDescending { it.timestampVersion }
            val latest = sorted.first()
            val inst = installedByPkg[pkg]
            val missing = inst == null
            val newer = inst != null && latest.versionCode > 0L && latest.versionCode > inst.versionCode
            GroupedCloudApp(
                packageName = pkg,
                latest = if (latest.appLabel.isBlank() && inst != null) latest.copy(appLabel = inst.label) else latest,
                snapshotCount = sorted.size,
                installedApp = inst,
                isMissing = missing,
                isNewerInCloud = newer
            )
        }

    val q = searchQuery.trim()
    return grouped.filter { item ->
        val matchesFilter = when (cloudState.cloudRestoreFilter) {
            CloudRestoreFilter.ALL -> true
            CloudRestoreFilter.MISSING -> item.isMissing
            CloudRestoreFilter.NEW_VERSIONS -> item.isNewerInCloud
            CloudRestoreFilter.INSTALLED -> !item.isMissing
        }
        val matchesQuery = q.isEmpty() ||
            item.latest.appLabel.contains(q, ignoreCase = true) ||
            item.packageName.contains(q, ignoreCase = true) ||
            item.latest.destName.contains(q, ignoreCase = true) ||
            item.latest.deviceFolder.contains(q, ignoreCase = true) ||
            appTags[item.packageName]?.any { it.contains(q, ignoreCase = true) } == true
        matchesFilter && matchesQuery
    }.sortedBy { item ->
        item.latest.appLabel.ifBlank { item.packageName }.lowercase()
    }
}

/**
 * Full Swift-style Cloud Apps & Cloud Restore body rendered inside AppsScreen when
 * [AppsScreenMode.CLOUD_APPS] is active.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CloudAppsRestoreBody(
    cloudState: CloudUiState,
    installedApps: List<AppEntry>,
    searchQuery: String,
    appTags: Map<String, List<String>>,
    isRooted: Boolean,
    getCachedAppIcon: (String) -> Bitmap?,
    loadAppIconAsync: suspend (String) -> Bitmap?,
    onRefreshCloud: () -> Unit,
    onSelectCloudDest: (String) -> Unit,
    onSelectDeviceFolder: (String) -> Unit,
    onSelectFilter: (CloudRestoreFilter) -> Unit,
    onToggleSelectPackage: (String) -> Unit,
    onSelectAllVisible: (Set<String>) -> Unit,
    onClearSelection: () -> Unit,
    onOpenCloudSetup: () -> Unit,
    onInspectCloudApp: (AppEntry) -> Unit,
    onStartCloudRestore: (List<CloudAppBackupEntry>, CloudRestoreOptions) -> Unit,
    onDownloadCloudApps: (List<CloudAppBackupEntry>, Set<BackupItemType>) -> Unit,
    onDeleteCloudApps: (List<CloudAppBackupEntry>) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val remoteDests = cloudState.remoteDestinations
    var restoreSheetEntries by remember { mutableStateOf<List<CloudAppBackupEntry>?>(null) }
    var deleteConfirmEntries by remember { mutableStateOf<List<CloudAppBackupEntry>?>(null) }
    var showDeviceFolderMenu by remember { mutableStateOf(false) }

    val allGrouped = remember(cloudState.deviceFilteredCloudApps, installedApps) {
        val installedByPkg = installedApps.filter { it.isInstalled }.associateBy { it.packageName }
        cloudState.deviceFilteredCloudApps.groupBy { it.packageName }.map { (pkg, list) ->
            val latest = list.maxByOrNull { it.timestampVersion }!!
            val inst = installedByPkg[pkg]
            GroupedCloudApp(
                packageName = pkg,
                latest = if (latest.appLabel.isBlank() && inst != null) latest.copy(appLabel = inst.label) else latest,
                snapshotCount = list.size,
                installedApp = inst,
                isMissing = inst == null,
                isNewerInCloud = inst != null && latest.versionCode > 0L && latest.versionCode > inst.versionCode
            )
        }
    }
    val visibleItems = remember(cloudState.deviceFilteredCloudApps, cloudState.cloudRestoreFilter, installedApps, searchQuery, appTags) {
        computeGroupedCloudApps(cloudState, installedApps, searchQuery, appTags)
    }

    val missingCount = remember(allGrouped) { allGrouped.count { it.isMissing } }
    val newerCount = remember(allGrouped) { allGrouped.count { it.isNewerInCloud } }
    val installedCount = remember(allGrouped) { allGrouped.count { !it.isMissing } }
    val deviceFolders = remember(cloudState.destFilteredCloudApps) { cloudState.deviceFolders }
    val activeDeviceFolder = deviceFolders.firstOrNull { it.id == cloudState.selectedDeviceFolder }
        ?: deviceFolders.firstOrNull()

    val selectedEntries = remember(visibleItems, allGrouped, cloudState.selectedCloudPackages) {
        val byPkg = allGrouped.associateBy { it.packageName }
        cloudState.selectedCloudPackages.mapNotNull { byPkg[it]?.latest }
    }

    if (remoteDests.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
                modifier = Modifier.widthIn(max = 360.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(cs.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CloudOff,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(34.dp)
                    )
                }
                Text(
                    text = "No cloud storage connected",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Connect Google Drive, WebDAV, rclone, Telegram, or a synced folder to browse and restore cloud app backups directly.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                Button(
                    onClick = onOpenCloudSetup,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 14.dp),
                    modifier = Modifier.testTag("cloud_apps_connect_button")
                ) {
                    Icon(Icons.Rounded.CloudQueue, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Connect a cloud account", fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Provider + Refresh + Device Folder selector strip
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (remoteDests.size > 1) {
                            item(key = "dest_all") {
                                FilterChip(
                                    selected = cloudState.selectedCloudDestId.isBlank(),
                                    onClick = { onSelectCloudDest("") },
                                    label = { Text("All clouds (${remoteDests.size})", maxLines = 1) },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Cloud, contentDescription = null, modifier = Modifier.size(16.dp))
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.testTag("cloud_dest_chip_all")
                                )
                            }
                        }
                        items(remoteDests, key = { it.id }) { dest ->
                            val sel = cloudState.selectedCloudDestId == dest.id ||
                                (remoteDests.size == 1 && cloudState.selectedCloudDestId.isBlank())
                            FilterChip(
                                selected = sel,
                                onClick = { onSelectCloudDest(if (remoteDests.size == 1) "" else dest.id) },
                                label = { Text(dest.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = when (dest.type) {
                                            "telegram" -> Icons.AutoMirrored.Rounded.Send
                                            "saf" -> Icons.Rounded.FolderShared
                                            else -> Icons.Rounded.CloudDone
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.testTag("cloud_dest_chip_${dest.id}")
                            )
                        }
                    }

                    CircularIconButton(
                        icon = Icons.Rounded.Refresh,
                        contentDescription = "Refresh cloud backups",
                        onClick = onRefreshCloud,
                        containerColor = cs.surfaceContainerHigh,
                        contentColor = cs.onSurface,
                        size = 44.dp,
                        modifier = Modifier.testTag("cloud_apps_refresh_button")
                    )
                }

                // Device folder profile switcher ("This device" vs "Other devices")
                if (deviceFolders.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Box {
                            Surface(
                                onClick = { if (deviceFolders.size > 1) showDeviceFolderMenu = true },
                                shape = RoundedCornerShape(12.dp),
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier
                                    .heightIn(min = 40.dp)
                                    .testTag("cloud_device_folder_selector")
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = if (activeDeviceFolder?.isCurrentDevice == true) {
                                            Icons.Rounded.PhoneAndroid
                                        } else {
                                            Icons.Rounded.DevicesOther
                                        },
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = activeDeviceFolder?.displayName ?: "All devices",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "· ${activeDeviceFolder?.appCount ?: allGrouped.size} apps",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                        color = cs.onSurfaceVariant
                                    )
                                    if (deviceFolders.size > 1) {
                                        Icon(
                                            imageVector = Icons.Rounded.ArrowDropDown,
                                            contentDescription = "Switch device folder",
                                            tint = cs.onSurfaceVariant,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                            DropdownMenu(
                                expanded = showDeviceFolderMenu,
                                onDismissRequest = { showDeviceFolderMenu = false }
                            ) {
                                deviceFolders.forEach { folder ->
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(folder.displayName, fontWeight = FontWeight.Medium)
                                                Text(
                                                    "${folder.appCount} app(s) · ${folder.backupCount} snapshot(s)",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onSurfaceVariant
                                                )
                                            }
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (folder.id == cloudState.selectedDeviceFolder) {
                                                    Icons.Rounded.Check
                                                } else if (folder.isCurrentDevice) {
                                                    Icons.Rounded.PhoneAndroid
                                                } else {
                                                    Icons.Rounded.DevicesOther
                                                },
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            showDeviceFolderMenu = false
                                            onSelectDeviceFolder(folder.id)
                                        }
                                    )
                                }
                            }
                        }

                        if (visibleItems.isNotEmpty()) {
                            val allVisibleSelected = visibleItems.all { it.packageName in cloudState.selectedCloudPackages }
                            TextButton(
                                onClick = {
                                    if (allVisibleSelected) onClearSelection()
                                    else onSelectAllVisible(visibleItems.map { it.packageName }.toSet())
                                },
                                modifier = Modifier.testTag("cloud_select_all_button")
                            ) {
                                Text(
                                    text = if (allVisibleSelected) "Clear" else "Select all (${visibleItems.size})",
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }

                // Scope filter chips: All, Not installed (Missing), Newer in cloud, Installed
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val chips = listOf(
                        Triple(CloudRestoreFilter.ALL, "All", allGrouped.size),
                        Triple(CloudRestoreFilter.MISSING, "Missing", missingCount),
                        Triple(CloudRestoreFilter.NEW_VERSIONS, "New versions", newerCount),
                        Triple(CloudRestoreFilter.INSTALLED, "Installed", installedCount)
                    )
                    items(chips, key = { it.first.name }) { (filter, label, count) ->
                        val selected = cloudState.cloudRestoreFilter == filter
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectFilter(filter) },
                            shape = RoundedCornerShape(10.dp),
                            leadingIcon = if (selected) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = {
                                Text(
                                    text = if (count > 0) "$label ($count)" else label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1
                                )
                            },
                            modifier = Modifier.testTag("cloud_restore_filter_${filter.name.lowercase()}")
                        )
                    }
                }
            }

            HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.35f))

            if (cloudState.isLoadingCloudApps && visibleItems.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = "Fetching cloud app backups…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            } else if (visibleItems.isEmpty()) {
                Box(modifier = Modifier.weight(1f)) {
                    EmptyVaultState(
                        icon = Icons.Rounded.CloudDone,
                        title = when (cloudState.cloudRestoreFilter) {
                            CloudRestoreFilter.MISSING -> "No missing cloud apps"
                            CloudRestoreFilter.NEW_VERSIONS -> "No newer cloud versions"
                            CloudRestoreFilter.INSTALLED -> "No installed apps found in cloud"
                            CloudRestoreFilter.ALL -> "No cloud app backups found"
                        },
                        subtitle = when (cloudState.cloudRestoreFilter) {
                            CloudRestoreFilter.MISSING -> "Every backed-up app from this cloud folder is already installed on your phone."
                            CloudRestoreFilter.NEW_VERSIONS -> "None of your cloud backups have a newer version code than the installed apps."
                            else -> "Tap Refresh to scan connected cloud folders, or back up apps with cloud sync enabled."
                        },
                        actionLabel = if (cloudState.cloudRestoreFilter != CloudRestoreFilter.ALL) "Show all cloud apps" else "Refresh cloud",
                        onAction = {
                            if (cloudState.cloudRestoreFilter != CloudRestoreFilter.ALL) {
                                onSelectFilter(CloudRestoreFilter.ALL)
                            } else {
                                onRefreshCloud()
                            }
                        }
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("cloud_apps_list"),
                    contentPadding = PaddingValues(
                        start = 12.dp,
                        end = 12.dp,
                        top = 10.dp,
                        bottom = if (selectedEntries.isNotEmpty()) 112.dp else 28.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (cloudState.isLoadingCloudApps) {
                        item(key = "cloud_refreshing_indicator") {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(CircleShape)
                            )
                        }
                    }
                    items(visibleItems, key = { it.packageName }) { item ->
                        val isSelected = item.packageName in cloudState.selectedCloudPackages
                        var iconBmp by remember(item.packageName) { mutableStateOf(getCachedAppIcon(item.packageName)) }
                        LaunchedEffect(item.packageName, item.isMissing) {
                            if (!item.isMissing && iconBmp == null) {
                                iconBmp = loadAppIconAsync(item.packageName)
                            }
                        }
                        var rowMenuOpen by remember { mutableStateOf(false) }

                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = if (isSelected) cs.primaryContainer.copy(alpha = 0.45f) else cs.surfaceContainerLow,
                            border = if (isSelected) BorderStroke(1.5.dp, cs.primary) else null,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .combinedClickable(
                                    onClick = { onToggleSelectPackage(item.packageName) },
                                    onLongClick = {
                                        onInspectCloudApp(
                                            item.installedApp ?: syntheticUninstalledAppEntry(item.latest)
                                        )
                                    }
                                )
                                .testTag("cloud_app_card_${item.packageName}")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Checkbox(
                                    checked = isSelected,
                                    onCheckedChange = { onToggleSelectPackage(item.packageName) },
                                    modifier = Modifier.testTag("cloud_app_checkbox_${item.packageName}")
                                )

                                AppIconBadge(
                                    bitmap = iconBmp,
                                    label = item.latest.appLabel.ifBlank { item.packageName },
                                    size = 44.dp
                                )

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Text(
                                            text = item.latest.appLabel.ifBlank { item.packageName },
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f, fill = false)
                                        )
                                        if (item.latest.encrypted) {
                                            Icon(
                                                imageVector = Icons.Rounded.Lock,
                                                contentDescription = "Encrypted backup",
                                                tint = cs.primary,
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    }

                                    // Status & version badge row
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        val (statusText, statusBg, statusFg) = when {
                                            item.isMissing -> Triple("Not installed", cs.tertiaryContainer, cs.onTertiaryContainer)
                                            item.isNewerInCloud -> Triple("Newer in cloud", cs.primaryContainer, cs.onPrimaryContainer)
                                            else -> Triple("Installed", cs.secondaryContainer, cs.onSecondaryContainer)
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = statusBg
                                        ) {
                                            Text(
                                                text = statusText,
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                color = statusFg,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                        if (item.latest.versionName.isNotBlank()) {
                                            Text(
                                                text = "v${item.latest.versionName}",
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }
                                        if (item.snapshotCount > 1) {
                                            Text(
                                                text = "· ${item.snapshotCount} snaps",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant
                                            )
                                        }
                                    }

                                    val metaParts = buildList {
                                        add(item.latest.destName)
                                        if (item.latest.deviceFolder.isNotBlank()) {
                                            add(CloudPathParser.formatDeviceFolderLabel(item.latest.deviceFolder))
                                        }
                                        if (item.latest.sizeBytes > 0L) {
                                            add(RevFormatters.formatBytes(item.latest.sizeBytes))
                                        }
                                        if (item.latest.timestampVersion.isNotBlank()) {
                                            add(item.latest.timestampVersion)
                                        }
                                    }
                                    Text(
                                        text = metaParts.joinToString(" · "),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                Box {
                                    IconButton(
                                        onClick = { rowMenuOpen = true },
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("cloud_app_menu_${item.packageName}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.MoreVert,
                                            contentDescription = "Cloud backup actions for ${item.latest.appLabel.ifBlank { item.packageName }}"
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = rowMenuOpen,
                                        onDismissRequest = { rowMenuOpen = false }
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("Restore from cloud…") },
                                            leadingIcon = { Icon(Icons.Rounded.CloudDownload, contentDescription = null) },
                                            onClick = {
                                                rowMenuOpen = false
                                                restoreSheetEntries = listOf(item.latest)
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Download to device backups") },
                                            leadingIcon = { Icon(Icons.Rounded.DownloadForOffline, contentDescription = null) },
                                            onClick = {
                                                rowMenuOpen = false
                                                onDownloadCloudApps(listOf(item.latest), emptySet())
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("App details & all snapshots") },
                                            leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                                            onClick = {
                                                rowMenuOpen = false
                                                onInspectCloudApp(
                                                    item.installedApp ?: syntheticUninstalledAppEntry(item.latest)
                                                )
                                            }
                                        )
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = { Text("Delete from cloud", color = cs.error) },
                                            leadingIcon = {
                                                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = cs.error)
                                            },
                                            onClick = {
                                                rowMenuOpen = false
                                                deleteConfirmEntries = listOf(item.latest)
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

        // Sticky Bottom Action Bar when one or more cloud apps are selected
        if (selectedEntries.isNotEmpty()) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                shape = RoundedCornerShape(22.dp),
                color = cs.surfaceContainerHighest,
                tonalElevation = 6.dp,
                shadowElevation = 8.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(
                        onClick = onClearSelection,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("cloud_batch_clear_button")
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Clear cloud selection")
                    }

                    IconButton(
                        onClick = { deleteConfirmEntries = selectedEntries },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("cloud_batch_delete_button")
                    ) {
                        Icon(
                            Icons.Rounded.DeleteOutline,
                            contentDescription = "Delete selected cloud backups",
                            tint = cs.error
                        )
                    }

                    FilledTonalButton(
                        onClick = { onDownloadCloudApps(selectedEntries, emptySet()) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                        modifier = Modifier.testTag("cloud_batch_download_button")
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save", fontWeight = FontWeight.Medium)
                    }

                    Button(
                        onClick = { restoreSheetEntries = selectedEntries },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("cloud_batch_restore_button")
                    ) {
                        Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Restore (${selectedEntries.size})",
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }

    restoreSheetEntries?.let { targets ->
        CloudRestoreOptionsSheet(
            entries = targets,
            isRooted = isRooted,
            onDismiss = { restoreSheetEntries = null },
            onConfirmRestore = { opts ->
                restoreSheetEntries = null
                onStartCloudRestore(targets, opts)
            },
            onDownloadOnly = { selectedParts ->
                restoreSheetEntries = null
                onDownloadCloudApps(targets, selectedParts)
            }
        )
    }

    deleteConfirmEntries?.let { targets ->
        AlertDialog(
            onDismissRequest = { deleteConfirmEntries = null },
            icon = { Icon(Icons.Rounded.DeleteForever, contentDescription = null, tint = cs.error) },
            title = {
                Text(
                    if (targets.size == 1) "Delete cloud backup?"
                    else "Delete ${targets.size} cloud backups?"
                )
            },
            text = {
                Text(
                    if (targets.size == 1) {
                        "This permanently removes ${targets.first().appLabel.ifBlank { targets.first().packageName }} (${targets.first().timestampVersion}) from ${targets.first().destName}."
                    } else {
                        "This permanently removes ${targets.size} selected backup snapshot(s) from cloud storage. Local device backups are not affected."
                    }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val toRemove = targets
                        deleteConfirmEntries = null
                        onDeleteCloudApps(toRemove)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmEntries = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

private fun syntheticUninstalledAppEntry(entry: CloudAppBackupEntry): AppEntry = AppEntry(
    packageName = entry.packageName,
    label = entry.appLabel.ifBlank { entry.packageName },
    versionName = entry.versionName,
    versionCode = entry.versionCode,
    apkSizeBytes = entry.sizeBytes,
    isSystem = false,
    isSplitApk = false,
    isInstalled = false,
    isEnabled = true,
    backupCount = 0
)

/**
 * Swift-style upfront Cloud Restore Options bottom sheet.
 * Presented BEFORE downloading from cloud so the user picks parts to download,
 * chooses whether to keep a local copy on device (default OFF to save space),
 * and enters decryption / root flags.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CloudRestoreOptionsSheet(
    entries: List<CloudAppBackupEntry>,
    isRooted: Boolean,
    onDismiss: () -> Unit,
    onConfirmRestore: (CloudRestoreOptions) -> Unit,
    onDownloadOnly: ((Set<BackupItemType>) -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    val anyEncrypted = remember(entries) { entries.any { it.encrypted } }
    val totalKnownBytes = remember(entries) { entries.sumOf { it.sizeBytes } }
    val singleEntry = entries.singleOrNull()

    val selectableParts = remember(isRooted) {
        buildList {
            add(BackupItemType.APK to "APKs")
            if (isRooted) {
                add(BackupItemType.DATA to "Data")
            }
            add(BackupItemType.EXTERNAL to "Ext. data")
            add(BackupItemType.OBB to "Expansion")
            add(BackupItemType.MEDIA to "Media")
        }
    }

    var selectedParts by remember(entries, isRooted) {
        mutableStateOf(
            if (isRooted) {
                setOf(
                    BackupItemType.APK,
                    BackupItemType.DATA,
                    BackupItemType.EXTERNAL,
                    BackupItemType.OBB,
                    BackupItemType.MEDIA,
                    BackupItemType.PERMISSIONS
                )
            } else {
                setOf(BackupItemType.APK, BackupItemType.EXTERNAL, BackupItemType.OBB, BackupItemType.MEDIA)
            }
        )
    }
    var keepLocalCopy by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var showPassphraseField by remember(anyEncrypted) { mutableStateOf(anyEncrypted) }
    var showAdvancedRoot by remember { mutableStateOf(false) }
    var allowDowngrade by remember { mutableStateOf(false) }
    var inPlaceDowngrade by remember { mutableStateOf(false) }
    var includeSsaid by remember { mutableStateOf(false) }
    var includeNetpolicy by remember { mutableStateOf(false) }
    var deepSpoof by remember { mutableStateOf(false) }
    var includeMagiskDenyList by remember { mutableStateOf(false) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = cs.surfaceContainerLow,
        modifier = Modifier.testTag("cloud_restore_options_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = if (singleEntry != null) {
                        "Restore ${singleEntry.appLabel.ifBlank { singleEntry.packageName }}"
                    } else {
                        "Restore ${entries.size} apps from cloud"
                    },
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = cs.onSurface
                )
                val subtitle = buildList {
                    if (singleEntry != null) {
                        add(singleEntry.destName)
                        if (singleEntry.deviceFolder.isNotBlank()) {
                            add(CloudPathParser.formatDeviceFolderLabel(singleEntry.deviceFolder))
                        }
                        if (singleEntry.versionName.isNotBlank()) add("v${singleEntry.versionName}")
                    } else {
                        add("${entries.size} selected")
                    }
                    if (totalKnownBytes > 0L) add(RevFormatters.formatBytes(totalKnownBytes))
                }.joinToString(" · ")
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            // Selective parts section
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Parts to download & restore",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface
                )
                Text(
                    text = "Unchecked parts are skipped during cloud download to save data and time.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    selectableParts.forEach { (part, label) ->
                        val checked = part in selectedParts
                        FilterChip(
                            selected = checked,
                            onClick = {
                                selectedParts = if (checked) {
                                    if (selectedParts.size > 1) selectedParts - part else selectedParts
                                } else {
                                    selectedParts + part
                                }
                            },
                            leadingIcon = if (checked) {
                                { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            } else null,
                            label = { Text(label) },
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.testTag("cloud_restore_part_${part.apiKey}")
                        )
                    }
                }
            }

            // Keep downloaded copy toggle (Swift-parity sequential staging & temp cleanup)
            Surface(
                onClick = { keepLocalCopy = !keepLocalCopy },
                shape = RoundedCornerShape(16.dp),
                color = cs.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("cloud_restore_keep_local_toggle")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SaveAlt,
                        contentDescription = null,
                        tint = cs.primary
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Keep downloaded copy on device",
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            color = cs.onSurface
                        )
                        Text(
                            text = if (keepLocalCopy) {
                                "Saved permanently into Device backups after restoring."
                            } else {
                                "Recommended: restores one app at a time and deletes temp cache immediately."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = keepLocalCopy,
                        onCheckedChange = { keepLocalCopy = it }
                    )
                }
            }

            // Encryption passphrase (auto-expanded if encrypted)
            if (showPassphraseField) {
                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = { Text(if (anyEncrypted) "Backup passphrase (encrypted)" else "Passphrase (optional)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_restore_passphrase_input")
                )
            } else {
                TextButton(
                    onClick = { showPassphraseField = true },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                ) {
                    Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Enter decryption passphrase")
                }
            }

            // Advanced / Root options
            if (isRooted) {
                Surface(
                    onClick = { showAdvancedRoot = !showAdvancedRoot },
                    shape = RoundedCornerShape(14.dp),
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Rounded.AdminPanelSettings, contentDescription = null, tint = cs.primary, modifier = Modifier.size(18.dp))
                            Text("Advanced root restore options", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        }
                        Icon(
                            imageVector = if (showAdvancedRoot) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = null
                        )
                    }
                }
                if (showAdvancedRoot) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CloudOptionCheckRow("Restore runtime permissions", BackupItemType.PERMISSIONS in selectedParts) { on ->
                            selectedParts = if (on) selectedParts + BackupItemType.PERMISSIONS else selectedParts - BackupItemType.PERMISSIONS
                        }
                        CloudOptionCheckRow("Restore device-protected data", BackupItemType.DATA_DE in selectedParts) { on ->
                            selectedParts = if (on) selectedParts + BackupItemType.DATA_DE else selectedParts - BackupItemType.DATA_DE
                        }
                        CloudOptionCheckRow("Restore ART profiles", BackupItemType.PROFILES in selectedParts) { on ->
                            selectedParts = if (on) selectedParts + BackupItemType.PROFILES else selectedParts - BackupItemType.PROFILES
                        }
                        CloudOptionCheckRow("Allow APK downgrade", allowDowngrade) { allowDowngrade = it }
                        CloudOptionCheckRow("In-place APK downgrade (keep data)", inPlaceDowngrade) { inPlaceDowngrade = it }
                        CloudOptionCheckRow("Restore SSAID (device ID)", includeSsaid) { includeSsaid = it }
                        CloudOptionCheckRow("Restore network policy", includeNetpolicy) { includeNetpolicy = it }
                        CloudOptionCheckRow("Deep Play Store installer spoof", deepSpoof) { deepSpoof = it }
                        CloudOptionCheckRow("Restore Magisk DenyList entry", includeMagiskDenyList) { includeMagiskDenyList = it }
                    }
                }
            }
        }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.4f))

            // Sticky Action Footer (always visible without scrolling)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (onDownloadOnly != null) {
                    OutlinedButton(
                        onClick = { onDownloadOnly(selectedParts) },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                        modifier = Modifier.testTag("cloud_restore_download_only_button")
                    ) {
                        Icon(Icons.Rounded.DownloadForOffline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download")
                    }
                }
                Button(
                    onClick = {
                        onConfirmRestore(
                            CloudRestoreOptions(
                                items = selectedParts,
                                passphrase = passphrase,
                                keepLocalCopy = keepLocalCopy,
                                includeSsaid = includeSsaid,
                                includeNetpolicy = includeNetpolicy,
                                deepSpoof = deepSpoof,
                                allowDowngrade = allowDowngrade,
                                inPlaceDowngrade = inPlaceDowngrade,
                                includeMagiskDenyList = includeMagiskDenyList
                            )
                        )
                    },
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .testTag("cloud_restore_confirm_button")
                ) {
                    Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (entries.size == 1) "Download & Restore" else "Restore (${entries.size})",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun CloudOptionCheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Checkbox(checked = checked, onCheckedChange = onCheckedChange)
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
    }
}
