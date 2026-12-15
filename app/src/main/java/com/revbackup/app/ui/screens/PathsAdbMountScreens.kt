package com.revbackup.app.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily

private enum class FolderPickerPurpose {
    ADD_SETUP,
    ONE_TIME_BACKUP,
    RESTORE_TARGET
}

@Composable
internal fun PathsExplorerScreen(
    volumes: List<StorageVolumeInfo>,
    currentPath: String,
    parentPath: String?,
    entries: List<DirectoryEntry>,
    backups: List<PathBackupRecord>,
    bookmarks: List<FolderBookmark> = emptyList(),
    isRooted: Boolean,
    initialTab: Int = 0,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    onBack: () -> Unit,
    onBrowse: (String) -> Unit,
    onCreateDir: (String) -> Unit,
    onStartBackup: (String, String, String, String, String) -> Unit,
    onStartRestore: (String, String, String) -> Unit,
    onDeleteBackup: (String) -> Unit = {},
    onShareBackup: (String) -> Unit = {},
    onAddLocalBookmark: (String) -> Unit = {},
    onRemoveBookmark: (String) -> Unit = {},
    onBackupBookmark: (FolderBookmark, String, String, String) -> Unit = { _, _, _, _ -> }
) {
    SwiftFoldersScreen(
        volumes = volumes,
        currentPath = currentPath,
        parentPath = parentPath,
        entries = entries,
        backups = backups,
        bookmarks = bookmarks,
        initialTab = initialTab,
        hasCloudConnected = hasCloudConnected,
        onOpenCloudSetup = onOpenCloudSetup,
        onBack = onBack,
        onBrowse = onBrowse,
        onCreateDir = onCreateDir,
        onStartBackup = onStartBackup,
        onStartRestore = onStartRestore,
        onDeleteBackup = onDeleteBackup,
        onShareBackup = onShareBackup,
        onAddLocalBookmark = onAddLocalBookmark,
        onRemoveBookmark = onRemoveBookmark,
        onBackupBookmark = onBackupBookmark
    )
    return
    @Suppress("UNREACHABLE_CODE")
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showBackupPathDialog by remember { mutableStateOf<String?>(null) }
    var pendingBookmarkBackup by remember { mutableStateOf<FolderBookmark?>(null) }
    var showInlineStorageBrowser by remember { mutableStateOf(false) }
    var activePickerPurpose by remember { mutableStateOf<FolderPickerPurpose?>(null) }
    var showHiddenEntries by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<PathBackupRecord?>(null) }
    var pendingDeleteBackup by remember { mutableStateOf<PathBackupRecord?>(null) }
    var pendingRestoreTargetPath by remember { mutableStateOf("") }
    var encryptedOnlyFilter by remember { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    val primaryRoot = remember(volumes) {
        volumes.firstOrNull()?.path?.trimEnd('/') ?: "/storage/emulated/0"
    }

    val breadcrumbs = remember(currentPath) {
        val clean = currentPath.trimEnd('/')
        if (clean.isBlank()) listOf("/" to "/")
        else {
            val parts = clean.split('/').filter { it.isNotBlank() }
            val list = mutableListOf<Pair<String, String>>()
            var acc = ""
            parts.forEach { p ->
                acc += "/$p"
                list.add(p to acc)
            }
            list.takeLast(4)
        }
    }

    BackHandler(onBack = onBack)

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
                            .testTag("folder_back_button")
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
                        text = "Folder backups",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        onClick = { activePickerPurpose = FolderPickerPurpose.ADD_SETUP },
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("folder_add_bookmark_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.CreateNewFolder,
                                contentDescription = "New folder setup",
                                tint = cs.onSurface,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Surface(
                        onClick = { encryptedOnlyFilter = !encryptedOnlyFilter },
                        shape = CircleShape,
                        color = if (encryptedOnlyFilter) cs.secondaryContainer else cs.surfaceContainerHigh,
                        modifier = Modifier
                            .size(40.dp)
                            .testTag("folder_filter_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.FilterList,
                                contentDescription = "Filter folder backups",
                                tint = if (encryptedOnlyFilter) cs.onSecondaryContainer else cs.onSurface,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    Box {
                        Surface(
                            onClick = { showMoreMenu = true },
                            shape = CircleShape,
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier
                                .size(40.dp)
                                .testTag("folder_more_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = "More options",
                                    tint = cs.onSurface,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        DropdownMenu(
                            expanded = showMoreMenu,
                            onDismissRequest = { showMoreMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("New folder setup") },
                                leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, contentDescription = null) },
                                onClick = {
                                    showMoreMenu = false
                                    activePickerPurpose = FolderPickerPurpose.ADD_SETUP
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("One-time folder backup") },
                                leadingIcon = { Icon(Icons.Rounded.Backup, contentDescription = null) },
                                onClick = {
                                    showMoreMenu = false
                                    activePickerPurpose = FolderPickerPurpose.ONE_TIME_BACKUP
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(if (showInlineStorageBrowser) "Hide inline storage browser" else "Browse storage") },
                                leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                                onClick = {
                                    showMoreMenu = false
                                    showInlineStorageBrowser = !showInlineStorageBrowser
                                }
                            )
                            if (showInlineStorageBrowser && parentPath != null) {
                                DropdownMenuItem(
                                    text = { Text("Up one level") },
                                    leadingIcon = { Icon(Icons.Rounded.ArrowUpward, contentDescription = null) },
                                    onClick = {
                                        showMoreMenu = false
                                        onBrowse(parentPath)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Stitch Expressive Pill Tabs
            item {
                Surface(
                    shape = CircleShape,
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val tab0Selected = selectedTab == 0
                        Surface(
                            onClick = { selectedTab = 0 },
                            shape = CircleShape,
                            color = if (tab0Selected) cs.primary else cs.surfaceContainer,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .testTag("paths_tab_backup")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "Local folder setups",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (tab0Selected) cs.onPrimary else cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        val tab1Selected = selectedTab == 1
                        Surface(
                            onClick = { selectedTab = 1 },
                            shape = CircleShape,
                            color = if (tab1Selected) cs.primary else cs.surfaceContainer,
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp)
                                .testTag("paths_tab_saved")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = if (backups.isNotEmpty()) "Cloud backups (${backups.size})" else "Cloud backups",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (tab1Selected) cs.onPrimary else cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            if (selectedTab == 0) {
                if (bookmarks.isEmpty() && !showInlineStorageBrowser) {
                    // Stitch revbackup_folder_backups Empty State
                    item {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 48.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(18.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(96.dp)
                                    .clip(CircleShape)
                                    .background(cs.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                            Text(
                                text = "No folder setup found on device. Click below to create one.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = 280.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = { activePickerPurpose = FolderPickerPurpose.ADD_SETUP },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = cs.primary,
                                        contentColor = cs.onPrimary
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("folder_empty_new_setup_button")
                                ) {
                                    Text("New folder setup", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                }
                                Button(
                                    onClick = {
                                        if (hasCloudConnected) selectedTab = 1 else onOpenCloudSetup()
                                    },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = cs.secondaryContainer,
                                        contentColor = cs.onSecondaryContainer
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("folder_copy_cloud_setup_button")
                                ) {
                                    Text(
                                        text = "Copy folder setups from cloud",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                TextButton(
                                    onClick = { activePickerPurpose = FolderPickerPurpose.ONE_TIME_BACKUP },
                                    modifier = Modifier.testTag("path_backup_current_button")
                                ) {
                                    Icon(Icons.Rounded.Backup, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("One-time folder backup")
                                }
                            }
                        }
                    }
                } else if (bookmarks.isNotEmpty()) {
                    // Quick actions bar + Bookmarked Folders List
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { activePickerPurpose = FolderPickerPurpose.ADD_SETUP },
                                shape = CircleShape,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                            ) {
                                Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("New folder setup", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                            }
                            FilledTonalButton(
                                onClick = { activePickerPurpose = FolderPickerPurpose.ONE_TIME_BACKUP },
                                shape = CircleShape,
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("path_backup_current_button")
                            ) {
                                Icon(Icons.Rounded.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("One-time", maxLines = 1)
                            }
                        }
                    }

                    item { SectionHeader(title = "Local folder setups (${bookmarks.size})") }
                    items(bookmarks, key = { it.id }) { bm ->
                        val addedTime = formatFriendlyTimestamp(bm.addedAt)
                        ElevatedCard(
                            shape = RoundedCornerShape(22.dp),
                            colors = CardDefaults.elevatedCardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            ),
                            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(cs.tertiaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Bookmark, contentDescription = null, tint = cs.onTertiaryContainer, modifier = Modifier.size(20.dp))
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = bm.name,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (addedTime.isNotBlank()) "Added $addedTime · Tap Back up" else "Ready for 1-tap backup",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                IconButton(
                                    onClick = { onRemoveBookmark(bm.id) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        Icons.Rounded.DeleteOutline,
                                        contentDescription = "Remove bookmark",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                                SwiftTonalPillButton(
                                    text = "Back up",
                                    onClick = { pendingBookmarkBackup = bm }
                                )
                            }
                        }
                    }
                }

                if (bookmarks.isNotEmpty()) {
                    val suggestions = listOf(
                        Triple("Downloads", "$primaryRoot/Download", Icons.Rounded.Download),
                        Triple("Documents", "$primaryRoot/Documents", Icons.Rounded.Description),
                        Triple("Pictures", "$primaryRoot/Pictures", Icons.Rounded.PhotoLibrary),
                        Triple("Camera (DCIM)", "$primaryRoot/DCIM/Camera", Icons.Rounded.PhotoCamera)
                    ).filter { (_, path, _) -> bookmarks.none { it.uriOrPath.trimEnd('/') == path.trimEnd('/') } }
                    if (suggestions.isNotEmpty()) {
                        item { SectionHeader(title = "Quick-add folders") }
                        item {
                            GroupedListCard {
                                suggestions.forEachIndexed { idx, (label, folderPath, icon) ->
                                    GroupedListRow(
                                        title = label,
                                        subtitle = folderPath,
                                        icon = icon,
                                        iconTint = vault.tintPaths,
                                        trailing = {
                                            SwiftTonalPillButton(
                                                text = "Add",
                                                onClick = { onAddLocalBookmark(folderPath) }
                                            )
                                        },
                                        onClick = { onAddLocalBookmark(folderPath) }
                                    )
                                    if (idx < suggestions.lastIndex) SubtleRowDivider()
                                }
                            }
                        }
                    }
                }
                if (volumes.isNotEmpty()) {
                    // Clean Device Storage Browser (clickable breadcrumbs + folders & files + hidden toggle)
                    item {
                        ConnectedGroupItem(
                            title = "Device storage browser",
                            subtitle = if (showInlineStorageBrowser) "Browsing $currentPath" else "Browse device folders directly & create incremental chains",
                            icon = Icons.Rounded.FolderOpen,
                            iconBg = MaterialTheme.colorScheme.secondaryContainer,
                            iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                            position = ConnectedGroupPosition.SINGLE,
                            trailing = {
                                Icon(
                                    if (showInlineStorageBrowser) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = if (showInlineStorageBrowser) "Collapse storage browser" else "Expand storage browser"
                                )
                            },
                            onClick = { showInlineStorageBrowser = !showInlineStorageBrowser }
                        )
                    }
                    if (showInlineStorageBrowser) {
                    // Clean Root-Mode File Browser
                    item {
                        val totalEntryBytes = remember(entries) { entries.filter { !it.isDirectory }.sumOf { it.sizeBytes } }
                        ElevatedCard(
                            shape = RoundedCornerShape(28.dp),
                            colors = CardDefaults.elevatedCardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            ),
                            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = currentPath.substringAfterLast('/').ifBlank { "Storage Root" },
                                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = currentPath,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = MonoFontFamily,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${entries.size} item(s) · ${RevFormatters.formatBytes(totalEntryBytes)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .size(46.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(MaterialTheme.colorScheme.tertiaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.Folder,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { showBackupPathDialog = currentPath },
                                        shape = CircleShape,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("path_backup_current_button")
                                    ) {
                                        Icon(Icons.Rounded.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Back up this folder", style = MaterialTheme.typography.labelLarge, maxLines = 1)
                                    }
                                    FilledTonalIconButton(
                                        onClick = { showNewFolderDialog = true },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(Icons.Rounded.CreateNewFolder, contentDescription = "New folder")
                                    }
                                    FilledTonalIconButton(
                                        onClick = { onAddLocalBookmark(currentPath) },
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("bookmark_current_folder_btn")
                                    ) {
                                        Icon(Icons.Rounded.BookmarkAdd, contentDescription = "Add to folder setups")
                                    }
                                }
                            }
                        }
                    }

                    // Volumes & Quick Jump Chips
                    item {
                        val primaryRoot = remember(volumes) {
                            volumes.firstOrNull()?.path?.trimEnd('/') ?: "/sdcard"
                        }
                        val quickFolders = remember(primaryRoot) {
                            listOf(
                                "Downloads" to "$primaryRoot/Download",
                                "Documents" to "$primaryRoot/Documents",
                                "Pictures" to "$primaryRoot/Pictures",
                                "Camera" to "$primaryRoot/DCIM/Camera"
                            )
                        }
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(volumes) { vol ->
                                FilterChip(
                                    selected = currentPath == vol.path,
                                    onClick = { onBrowse(vol.path) },
                                    shape = CircleShape,
                                    leadingIcon = { Icon(Icons.Rounded.SdStorage, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                    label = { Text(vol.label) }
                                )
                            }
                            items(quickFolders) { (label, folderPath) ->
                                FilterChip(
                                    selected = currentPath == folderPath,
                                    onClick = { onBrowse(folderPath) },
                                    shape = CircleShape,
                                    leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(15.dp)) },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }

                    if (breadcrumbs.isNotEmpty()) {
                        item {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                items(breadcrumbs.indices.toList()) { i ->
                                    val (label, path) = breadcrumbs[i]
                                    if (i > 0) {
                                        Icon(
                                            Icons.Rounded.ChevronRight,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    AssistChip(
                                        onClick = { onBrowse(path) },
                                        shape = CircleShape,
                                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Show hidden files (.*)",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurfaceVariant
                            )
                            RevBackupSwitch(
                                checked = showHiddenEntries,
                                onCheckedChange = { showHiddenEntries = it },
                                modifier = Modifier.testTag("paths_hidden_toggle")
                            )
                        }
                    }
                    val visibleEntries = entries.filter { showHiddenEntries || !it.name.startsWith(".") }
                    if (visibleEntries.isEmpty()) {
                        item {
                            EmptyVaultState(
                                icon = Icons.Rounded.FolderOpen,
                                title = "Empty folder",
                                subtitle = if (entries.isNotEmpty()) "Only hidden entries exist here. Enable 'Show hidden files' above." else "No files or subfolders inside this directory."
                            )
                        }
                    } else {
                        items(
                            count = visibleEntries.size,
                            key = { idx -> "dir_${visibleEntries[idx].path}" }
                        ) { idx ->
                            val entry = visibleEntries[idx]
                            ConnectedGroupItem(
                                title = entry.name,
                                subtitle = if (entry.isDirectory) "Folder · Tap to open" else RevFormatters.formatBytes(entry.sizeBytes),
                                icon = if (entry.isDirectory) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile,
                                iconBg = if (entry.isDirectory) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                                iconTint = if (entry.isDirectory) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                position = groupPositionFor(idx, visibleEntries.size),
                                trailing = {
                                    SwiftTonalPillButton(
                                        text = "Save",
                                        onClick = { showBackupPathDialog = entry.path }
                                    )
                                },
                                onClick = if (entry.isDirectory) { { onBrowse(entry.path) } } else null
                            )
                        }
                    }
                    }
                }
            } else {
                // Tab 1: Saved Folder Backups & Cloud Status
                val displayedBackups = if (encryptedOnlyFilter) backups.filter { it.encrypted } else backups
                if (!hasCloudConnected) {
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
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(68.dp)
                                        .clip(CircleShape)
                                        .background(cs.secondaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Cloud,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(30.dp)
                                    )
                                }
                                Text(
                                    text = "RevBackup is not connected with a cloud service",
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
                                    modifier = Modifier.height(44.dp)
                                ) {
                                    Text("Connect a cloud account", style = MaterialTheme.typography.labelLarge)
                                }
                            }
                        }
                    }
                }
                if (displayedBackups.isEmpty()) {
                    item {
                        EmptyVaultState(
                            icon = Icons.Rounded.FolderZip,
                            title = if (encryptedOnlyFilter) "No encrypted folder backups" else "No folder backups yet",
                            subtitle = if (encryptedOnlyFilter) "Disable the filter or create an encrypted folder backup."
                            else "Pick any folder in Local folder setups to save a compressed copy.",
                            actionLabel = "Go to Local setups",
                            onAction = { selectedTab = 0 }
                        )
                    }
                } else {
                    items(displayedBackups, key = { it.ref }) { rec ->
                        val title = rec.sourcePath.substringAfterLast("/").ifBlank { rec.sourcePath }
                        val friendlyTime = formatFriendlyTimestamp(rec.createdAt)
                        ElevatedCard(
                            shape = RoundedCornerShape(24.dp),
                            colors = CardDefaults.elevatedCardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                            ),
                            elevation = CardDefaults.elevatedCardElevation(defaultElevation = 1.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(cs.tertiaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (rec.encrypted) Icons.Rounded.Lock else Icons.Rounded.Inventory2,
                                            contentDescription = null,
                                            tint = cs.onTertiaryContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = title,
                                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            val modeUpper = rec.mode.lowercase()
                                            val (modeLabel, modeFg, modeBg) = when (modeUpper) {
                                                "base" -> Triple("BASE", cs.onPrimaryContainer, cs.primaryContainer)
                                                "incremental" -> Triple("INCREMENTAL", cs.onSecondaryContainer, cs.secondaryContainer)
                                                "mirror" -> Triple("MIRROR", cs.onTertiaryContainer, cs.tertiaryContainer)
                                                else -> Triple("FULL", cs.onSurfaceVariant, cs.surfaceContainerHighest)
                                            }
                                            StatusPill(text = modeLabel, color = modeFg, containerColor = modeBg)
                                            if (rec.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES) {
                                                StatusPill(
                                                    text = "Issues",
                                                    color = vault.onWarningContainer,
                                                    containerColor = vault.warningContainer
                                                )
                                            }
                                        }
                                        Text(
                                            text = buildString {
                                                append(RevFormatters.formatBytes(rec.sizeBytes))
                                                if (friendlyTime.isNotBlank()) append(" · $friendlyTime")
                                                if (rec.encrypted) append(" · Encrypted")
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = rec.sourcePath,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = MonoFontFamily,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilledTonalButton(
                                        onClick = { pendingRestore = rec },
                                        shape = CircleShape,
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                    ) {
                                        Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Restore", fontWeight = FontWeight.SemiBold)
                                    }
                                    FilledTonalIconButton(
                                        onClick = { onShareBackup(rec.ref) },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Share,
                                            contentDescription = "Share folder backup as ZIP",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    FilledTonalIconButton(
                                        onClick = { pendingDeleteBackup = rec },
                                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                                            containerColor = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                                        ),
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("path_delete_backup_${rec.ref}")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete folder backup",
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

    if (showNewFolderDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text("New Folder") },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Folder Name") }, shape = RoundedCornerShape(14.dp), singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { Button(enabled = name.isNotBlank(), onClick = { onCreateDir(name.trim()); showNewFolderDialog = false }) { Text("Create") } },
            dismissButton = { TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") } }
        )
    }

    showBackupPathDialog?.let { targetPath ->
        var pass by remember { mutableStateOf("") }
        var backupMode by remember { mutableStateOf("incremental") }
        var toDevice by remember { mutableStateOf(true) }
        var toCloud by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBackupPathDialog = null },
            title = { Text("Back Up Folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(targetPath, style = MaterialTheme.typography.labelSmall, fontFamily = MonoFontFamily)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = backupMode == "incremental",
                            onClick = { backupMode = "incremental" },
                            label = { Text("Incremental") }
                        )
                        FilterChip(
                            selected = backupMode == "full",
                            onClick = { backupMode = "full" },
                            label = { Text("Full archive") }
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = toDevice,
                            onClick = { toDevice = !toDevice || !toCloud },
                            label = { Text("Device") }
                        )
                        FilterChip(
                            selected = toCloud && hasCloudConnected,
                            onClick = {
                                if (!hasCloudConnected) {
                                    showBackupPathDialog = null
                                    onOpenCloudSetup()
                                } else {
                                    toCloud = !toCloud
                                }
                            },
                            label = { Text(if (hasCloudConnected) "Cloud" else "Cloud +") }
                        )
                    }
                    Text(
                        text = if (backupMode == "incremental") {
                            "Creates a BASE archive on first backup and compact INCREMENTAL deltas afterwards."
                        } else {
                            "Saves a standalone full archive of this folder."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    SecretTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = "Password (optional)",
                        supportingText = "Leave blank to use default vault settings"
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = toDevice || (toCloud && hasCloudConnected),
                    onClick = {
                        val dest = if (toCloud && hasCloudConnected) "auto" else "local"
                        onStartBackup(targetPath, "zstd:1", pass, backupMode, dest)
                        showBackupPathDialog = null
                    }
                ) { Text("Start Backup") }
            },
            dismissButton = { TextButton(onClick = { showBackupPathDialog = null }) { Text("Cancel") } }
        )
    }

    activePickerPurpose?.let { purpose ->
        val pickerTitle = when (purpose) {
            FolderPickerPurpose.ADD_SETUP -> "New folder setup"
            FolderPickerPurpose.ONE_TIME_BACKUP -> "Choose folder to back up"
            FolderPickerPurpose.RESTORE_TARGET -> "Choose restore destination"
        }
        val confirmText = when (purpose) {
            FolderPickerPurpose.ADD_SETUP -> "Add folder setup"
            FolderPickerPurpose.ONE_TIME_BACKUP -> "Select folder"
            FolderPickerPurpose.RESTORE_TARGET -> "Restore here"
        }
        RevNativeFolderPickerDialog(
            title = pickerTitle,
            confirmLabel = confirmText,
            volumes = volumes,
            currentPath = currentPath,
            parentPath = parentPath,
            entries = entries,
            onBrowse = onBrowse,
            onCreateDir = onCreateDir,
            onConfirm = { pickedPath ->
                activePickerPurpose = null
                when (purpose) {
                    FolderPickerPurpose.ADD_SETUP -> onAddLocalBookmark(pickedPath)
                    FolderPickerPurpose.ONE_TIME_BACKUP -> showBackupPathDialog = pickedPath
                    FolderPickerPurpose.RESTORE_TARGET -> pendingRestoreTargetPath = pickedPath
                }
            },
            onDismiss = { activePickerPurpose = null }
        )
    }

    pendingBookmarkBackup?.let { bm ->
        var pass by remember { mutableStateOf("") }
        var mode by remember { mutableStateOf("incremental") }
        AlertDialog(
            onDismissRequest = { pendingBookmarkBackup = null },
            title = { Text("Back up '${bm.name}'") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = bm.uriOrPath,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!bm.isSafUri) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = mode == "incremental",
                                onClick = { mode = "incremental" },
                                label = { Text("Incremental") }
                            )
                            FilterChip(
                                selected = mode == "full",
                                onClick = { mode = "full" },
                                label = { Text("Full archive") }
                            )
                        }
                    }
                    SecretTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = "Password (optional)",
                        supportingText = "Encrypts folder archive with AES-256"
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val target = bm
                    pendingBookmarkBackup = null
                    onBackupBookmark(target, pass, mode, "local")
                }) { Text("Start Backup") }
            },
            dismissButton = { TextButton(onClick = { pendingBookmarkBackup = null }) { Text("Cancel") } }
        )
    }

    pendingRestore?.let { rec ->
        var pass by remember { mutableStateOf("") }
        val destinationDisplay = pendingRestoreTargetPath.ifBlank { rec.sourcePath }
        AlertDialog(
            onDismissRequest = {
                pendingRestore = null
                pendingRestoreTargetPath = ""
            },
            title = { Text("Restore Folder") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Restores saved files to:", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    Text(
                        text = destinationDisplay,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = MonoFontFamily,
                        color = cs.onSurface
                    )
                    OutlinedButton(
                        onClick = { activePickerPurpose = FolderPickerPurpose.RESTORE_TARGET },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (pendingRestoreTargetPath.isNotBlank()) "Change target folder"
                            else "Choose different folder (optional)"
                        )
                    }
                    if (pendingRestoreTargetPath.isNotBlank()) {
                        TextButton(onClick = { pendingRestoreTargetPath = "" }) {
                            Text("Reset to original location")
                        }
                    }
                    if (rec.encrypted) {
                        SecretTextField(value = pass, onValueChange = { pass = it }, label = "Backup Password")
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val customTarget = pendingRestoreTargetPath
                    val ref = rec.ref
                    pendingRestore = null
                    pendingRestoreTargetPath = ""
                    onStartRestore(ref, pass, customTarget)
                }) { Text("Restore") }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingRestore = null
                    pendingRestoreTargetPath = ""
                }) { Text("Cancel") }
            }
        )
    }

    pendingDeleteBackup?.let { rec ->
        val folderTitle = rec.sourcePath.substringAfterLast("/").ifBlank { rec.sourcePath }
        DestructiveConfirmDialog(
            title = "Delete Folder Backup?",
            message = "Permanently delete the backup of '$folderTitle' (${RevFormatters.formatBytes(rec.sizeBytes)})?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteBackup = null
            },
            onDismiss = { pendingDeleteBackup = null }
        )
    }
}

@Composable
internal fun AdbTreeScreen(
    isRooted: Boolean,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    currentPath: String,
    nodes: List<AdbTreeNode>,
    selectedPaths: Set<String>,
    sizeCache: Map<String, Long>,
    backups: List<AdbBackupRecord>,
    restoreIndex: List<String>,
    onBack: () -> Unit,
    onBrowse: (String) -> Unit,
    onToggleSelect: (String) -> Unit,
    onMeasure: (String) -> Unit,
    onLoadIndex: (String) -> Unit,
    onStartBackup: (String, Boolean, String, String) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit
) {
    val vault = LocalVaultColors.current
    var activeTab by remember { mutableIntStateOf(0) }
    var showBackupDialog by remember { mutableStateOf(false) }
    var pendingRestore by remember { mutableStateOf<AdbBackupRecord?>(null) }

    BackHandler(onBack = onBack)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SubScreenTopBar(
                title = "System & Root",
                subtitle = "Modules & startup scripts",
                onBack = onBack,
                actions = {
                    if (isRooted && currentPath != "/data/adb") {
                        CircularIconButton(
                            icon = Icons.Rounded.ArrowUpward,
                            contentDescription = "Up to parent",
                            onClick = {
                                val parent = currentPath.substringBeforeLast("/", "/data/adb").ifBlank { "/data/adb" }
                                onBrowse(parent)
                            }
                        )
                    }
                    StatusPill(
                        text = if (isRooted) "Root" else "Standard",
                        color = if (isRooted) vault.onWarningContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = if (isRooted) vault.warningContainer else MaterialTheme.colorScheme.surfaceContainer
                    )
                }
            )
        },
        bottomBar = {
            if (isRooted && activeTab == 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Button(
                        onClick = { showBackupDialog = true },
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Text(
                            text = if (selectedPaths.isEmpty()) "Back up system files (/data/adb)"
                            else "Back up system files (${selectedPaths.size})",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (!isRooted) {
                item {
                    EmptyVaultState(
                        icon = Icons.Rounded.Terminal,
                        title = "Root Required",
                        subtitle = "Back up and restore Magisk, KernelSU, and APatch modules while keeping all file permissions intact."
                    )
                }
            } else {
                // Native M3 Back Up / Restore Segmented Control
                item {
                    VaultModeSegmentedBar(
                        selectedIndex = activeTab,
                        onSelect = { activeTab = it },
                        backupLabel = "Back up",
                        restoreLabel = if (backups.isNotEmpty()) "Restore (${backups.size})" else "Restore",
                        backupTag = "adb_tab_backup",
                        restoreTag = "adb_tab_restore"
                    )
                }
                if (activeTab == 0) {
                // Friendly Explanation Banner (matches system_files_data_adb_picker)
                item {
                    VaultCard(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(24.dp),
                        contentPadding = PaddingValues(18.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = currentPath,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "${nodes.size} item(s) · ${selectedPaths.size} selected",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Text(
                                text = "Pick which root modules and scripts to back up. Permissions and SELinux labels are kept automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Nodes checklist card
                item {
                    VaultCard(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(24.dp),
                        contentPadding = PaddingValues(18.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            nodes.forEach { node ->
                                val checked = selectedPaths.contains(node.relativePath)
                                val cachedSize = sizeCache[node.relativePath] ?: node.sizeBytes
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (node.isDirectory) onBrowse("/data/adb/${node.relativePath}")
                                            else onToggleSelect(node.relativePath)
                                        }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = node.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (cachedSize >= 0) {
                                            Text(
                                                text = RevFormatters.formatBytes(cachedSize),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        } else if (node.isDirectory) {
                                            Text(
                                                text = "Tap to open · Check size",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier
                                                    .clickable { onMeasure(node.relativePath) }
                                                    .padding(vertical = 2.dp)
                                            )
                                        } else {
                                            Text(
                                                text = "File",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                    ExpressiveCheckCircle(
                                        checked = checked,
                                        onToggle = { onToggleSelect(node.relativePath) }
                                    )
                                }
                            }
                        }
                    }
                }

                } else {
                item { SectionHeader(title = "Saved Root Backups (${backups.size})") }
                if (backups.isEmpty()) {
                    item {
                        EmptyVaultState(
                            icon = Icons.Rounded.Restore,
                            title = "No root backups yet",
                            subtitle = "Back up /data/adb modules first so you can restore them anytime.",
                            actionLabel = "Go to Back up",
                            onAction = { activeTab = 0 }
                        )
                    }
                } else {
                    item {
                        GroupedListCard {
                            backups.forEachIndexed { idx, rec ->
                                GroupedListRow(
                                    title = formatFriendlyTimestamp(rec.createdAt),
                                    subtitle = "${rec.mode} · ${if (rec.paths.isEmpty()) "All modules" else rec.paths.joinToString(", ")}",
                                    icon = Icons.Rounded.Restore,
                                    iconTint = vault.tintAdb,
                                    trailing = {
                                        SwiftTonalPillButton(
                                            text = "Restore",
                                            onClick = { onLoadIndex(rec.ref); pendingRestore = rec }
                                        )
                                    }
                                )
                                if (idx < backups.lastIndex) SubtleRowDivider()
                            }
                        }
                    }
                }
                }
            }
        }
    }

    if (showBackupDialog) {
        var encrypt by remember { mutableStateOf(false) }
        var pass by remember { mutableStateOf("") }
        var toDevice by remember { mutableStateOf(true) }
        var toCloud by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showBackupDialog = false },
            title = { Text("Back Up Root Modules") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Keeps all root file permissions and SELinux labels intact.", style = MaterialTheme.typography.bodySmall)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = toDevice,
                            onClick = { toDevice = !toDevice || !toCloud },
                            label = { Text("Device") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = toCloud && hasCloudConnected,
                            onClick = {
                                if (!hasCloudConnected) {
                                    showBackupDialog = false
                                    onOpenCloudSetup()
                                } else {
                                    toCloud = !toCloud
                                }
                            },
                            label = { Text(if (hasCloudConnected) "Cloud" else "Cloud +") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Protect with password", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = encrypt, onCheckedChange = { encrypt = it })
                    }
                    if (encrypt) {
                        SecretTextField(value = pass, onValueChange = { pass = it }, label = "Backup Password")
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = (toDevice || (toCloud && hasCloudConnected)) && (!encrypt || pass.isNotBlank()),
                    onClick = {
                        val dest = if (toCloud && hasCloudConnected) "auto" else "local"
                        showBackupDialog = false
                        onStartBackup("zstd:1", encrypt, pass, dest)
                    }
                ) { Text("Start Backup") }
            },
            dismissButton = { TextButton(onClick = { showBackupDialog = false }) { Text("Cancel") } }
        )
    }

    pendingRestore?.let { rec ->
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { pendingRestore = null },
            title = { Text("Restore Root Modules") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Restores /data/adb files while preserving exact permissions and SELinux labels.", style = MaterialTheme.typography.bodySmall)
                    if (restoreIndex.isNotEmpty()) {
                        Text("${restoreIndex.size} files inside backup", style = MaterialTheme.typography.labelSmall, fontFamily = MonoFontFamily)
                    }
                    if (rec.encrypted) {
                        SecretTextField(value = pass, onValueChange = { pass = it }, label = "Backup Password")
                    }
                }
            },
            confirmButton = { Button(onClick = { onStartRestore(rec.ref, rec.paths, pass); pendingRestore = null }) { Text("Restore") } },
            dismissButton = { TextButton(onClick = { pendingRestore = null }) { Text("Cancel") } }
        )
    }
}

@Composable
internal fun SysMountScreen(
    isRooted: Boolean,
    installedApps: List<AppEntry>,
    status: SysMountStatus,
    mounts: List<SysMountEntry>,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onMountInstalled: (String, Boolean) -> Unit,
    onMountApk: (String, String, Boolean, String) -> Unit,
    onUnmount: (String) -> Unit,
    onMaintenance: (String) -> Unit
) {
    val vault = LocalVaultColors.current
    var showMountSheet by remember { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SubScreenTopBar(
                title = "System & Stealth",
                subtitle = if (status.liveCapable) "System apps & banking hide" else "Changes apply after reboot",
                onBack = onBack,
                actions = {
                    StatusPill(
                        text = "${mounts.size} mounted",
                        color = vault.onWarningContainer,
                        containerColor = vault.warningContainer
                    )
                    CircularIconButton(
                        icon = Icons.Rounded.Refresh,
                        contentDescription = "Refresh",
                        onClick = onRefresh
                    )
                }
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Section header + Add app pill (matches system_mount_stealth_wizard)
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Mounted system apps",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Button(
                        enabled = isRooted,
                        onClick = { showMountSheet = true },
                        shape = CircleShape,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Text("+ Add app", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            if (mounts.isEmpty()) {
                item {
                    EmptyVaultState(
                        icon = Icons.Rounded.Layers,
                        title = if (isRooted) "No system apps mounted" else "Root Required",
                        subtitle = "Install apps into /system/app or /system/priv-app without modifying system partitions."
                    )
                }
            } else {
                item {
                    VaultCard(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(24.dp),
                        contentPadding = PaddingValues(18.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            mounts.forEach { m ->
                                val statusSummary = buildString {
                                    append("/system/${m.sub}")
                                    append(if (m.ctxOk) " · SELinux OK" else " · SELinux Issue")
                                    m.hmaHidden?.let { hidden ->
                                        append(if (hidden) " · Hidden in HMA" else " · Needs stealth setup")
                                    }
                                    if (m.rebootPending) append(" · Reboot needed")
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = m.packageName,
                                            style = MaterialTheme.typography.titleMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = statusSummary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = when {
                                                !m.ctxOk -> vault.danger
                                                m.hmaHidden == false || m.rebootPending -> vault.warning
                                                else -> vault.verified
                                            }
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        onClick = { onUnmount(m.packageName) },
                                        shape = CircleShape,
                                        color = MaterialTheme.colorScheme.errorContainer,
                                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                                    ) {
                                        Text(
                                            text = "Remove",
                                            style = MaterialTheme.typography.labelSmall,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Friendly Stealth Wizard Card
            item {
                VaultCard(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(24.dp),
                    contentPadding = PaddingValues(18.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "Keep apps hidden",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("1", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Hide from app list", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    "Banking & payment apps won't see mounted tools when HMA stealth is active.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("2", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Hide system mount", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    "Keeps /system folder changes and SELinux contexts consistent across reboots.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            // Maintenance actions wired directly to backend sysmount verbs
            if (isRooted) {
                item {
                    GroupedListCard {
                        GroupedListRow(
                            title = "Clean unused mounts",
                            subtitle = "Remove orphaned system mount directories",
                            icon = Icons.Rounded.CleaningServices,
                            iconTint = MaterialTheme.colorScheme.primary,
                            trailing = {
                                SwiftTonalPillButton(text = "Clean", onClick = { onMaintenance("sysmount-gc") })
                            }
                        )
                        SubtleRowDivider()
                        GroupedListRow(
                            title = "Migrate older mounts",
                            subtitle = "Update legacy module mount metadata",
                            icon = Icons.Rounded.Upgrade,
                            iconTint = MaterialTheme.colorScheme.secondary,
                            trailing = {
                                SwiftTonalPillButton(text = "Migrate", onClick = { onMaintenance("sysmount-migrate") })
                            }
                        )
                    }
                }
            }
        }
    }

    if (showMountSheet) {
        var mode by remember { mutableIntStateOf(0) }
        var pkg by remember { mutableStateOf("") }
        var apk by remember { mutableStateOf("") }
        var splits by remember { mutableStateOf("") }
        var priv by remember { mutableStateOf(false) }
        var showAppPicker by remember { mutableStateOf(false) }

        AlertDialog(
            onDismissRequest = { showMountSheet = false },
            title = { Text("Add App to /system") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = mode == 0, onClick = { mode = 0 }, label = { Text("Installed App") })
                        FilterChip(selected = mode == 1, onClick = { mode = 1 }, label = { Text("APK File") })
                    }
                    if (mode == 0 && installedApps.isNotEmpty()) {
                        FilledTonalButton(
                            onClick = { showAppPicker = true },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (pkg.isBlank()) "Pick an Installed App" else pkg)
                        }
                    }
                    OutlinedTextField(value = pkg, onValueChange = { pkg = it }, label = { Text("Package Name") }, shape = RoundedCornerShape(14.dp), singleLine = true, modifier = Modifier.fillMaxWidth())
                    if (mode == 1) {
                        OutlinedTextField(value = apk, onValueChange = { apk = it }, label = { Text("APK File Path") }, shape = RoundedCornerShape(14.dp), singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = splits, onValueChange = { splits = it }, label = { Text("Split APKs (comma-separated)") }, shape = RoundedCornerShape(14.dp), singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Privileged (/system/priv-app)", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = priv, onCheckedChange = { priv = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (mode == 0) onMountInstalled(pkg.trim(), priv)
                        else onMountApk(apk.trim(), splits, priv, pkg.trim())
                        showMountSheet = false
                    },
                    enabled = if (mode == 0) pkg.isNotBlank() else apk.isNotBlank()
                ) { Text("Install") }
            },
            dismissButton = { TextButton(onClick = { showMountSheet = false }) { Text("Cancel") } }
        )

        if (showAppPicker) {
            AppPickerDialog(
                apps = installedApps,
                singleSelect = true,
                initialSelection = if (pkg.isBlank()) emptySet() else setOf(pkg),
                onConfirm = { picked ->
                    pkg = picked.firstOrNull().orEmpty()
                    showAppPicker = false
                },
                onDismiss = { showAppPicker = false }
            )
        }
    }
}
