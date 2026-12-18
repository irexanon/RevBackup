package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.revbackup.app.ui.components.DestructiveConfirmDialog
import com.revbackup.app.ui.components.M3ExpressiveSheetDragHandle
import com.revbackup.app.ui.components.RevNativeFolderPickerDialog
import com.revbackup.app.ui.components.VaultCard
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.DirectoryEntry
import com.revbackup.core.model.FolderBookmark
import com.revbackup.core.model.PathBackupRecord
import com.revbackup.core.model.StorageVolumeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class FolderScreenMode { LIST, NEW_SETUP, DETAIL, SELECT }

private data class LiveFolderStats(
    val lastModifiedMs: Long = 0L,
    val totalBytes: Long = 0L,
    val itemCount: Int = 0
)

private fun formatFolderDate(ms: Long): String {
    if (ms <= 0L) return "Unknown"
    return runCatching {
        SimpleDateFormat("EEEE, MMMM d, yyyy h:mm a", Locale.getDefault()).format(Date(ms))
    }.getOrDefault("Unknown")
}

private fun formatFolderRelAgo(iso: String): String {
    if (iso.isBlank()) return ""
    return runCatching {
        val parsed = java.time.Instant.parse(iso).toEpochMilli()
        val mins = ((System.currentTimeMillis() - parsed) / 60_000L).coerceAtLeast(0L)
        when {
            mins < 1L -> "0 minutes ago"
            mins < 60L -> "$mins minute${if (mins == 1L) "" else "s"} ago"
            mins < 1440L -> "${mins / 60L} hour${if (mins / 60L == 1L) "" else "s"} ago"
            else -> "${mins / 1440L} day${if (mins / 1440L == 1L) "" else "s"} ago"
        }
    }.getOrDefault("")
}

/**
 * Clean, Swift Backup-matched Folder Backups experience:
 * - 2-tab layout (`Local folder setups` | `Cloud backups`)
 * - Full-screen `New folder setup` with native folder picker (ZERO SAF!) + Display name (0/30)
 * - Clean `Folder Detail` screen (`Open folder` / `Delete setup` single-line pills, LAST MODIFIED,
 *   SIZE, `+ Backup`, `Device backups` with Base backup & `Restore`, `Cloud backups`)
 * - Swift-style `Backup strategy` & `Restore strategy` bottom sheets
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftFoldersScreen(
    volumes: List<StorageVolumeInfo>,
    currentPath: String,
    parentPath: String?,
    entries: List<DirectoryEntry>,
    backups: List<PathBackupRecord>,
    bookmarks: List<FolderBookmark>,
    initialTab: Int = 0,
    hasCloudConnected: Boolean = false,
    onOpenCloudSetup: () -> Unit = {},
    onBack: () -> Unit,
    onBrowse: (String) -> Unit,
    onCreateDir: (String) -> Unit,
    onStartBackup: (String, String, String, String) -> Unit,
    onStartRestore: (String, String, String) -> Unit,
    onDeleteBackup: (String) -> Unit = {},
    onShareBackup: (String) -> Unit = {},
    onAddLocalBookmark: (String) -> Unit = {},
    onRemoveBookmark: (String) -> Unit = {},
    onBackupBookmark: (FolderBookmark, String, String) -> Unit = { _, _, _ -> }
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current

    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }
    var screenMode by remember { mutableStateOf(FolderScreenMode.LIST) }
    var activeBookmark by remember { mutableStateOf<FolderBookmark?>(null) }

    // Swift-style quick actions / batch selection (0 = backup, 1 = restore, 2 = delete local backups)
    var showQuickSheet by remember { mutableStateOf(false) }
    var selectAction by remember { mutableIntStateOf(0) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var rowMenuId by remember { mutableStateOf<String?>(null) }
    var showSelOptions by remember { mutableStateOf(false) }
    var selFull by remember { mutableStateOf(true) }

    // New setup state
    var setupPickedPath by remember { mutableStateOf("") }
    var setupDisplayName by remember { mutableStateOf("") }
    var showNativePickerForSetup by remember { mutableStateOf(false) }

    // Detail screen strategy sheets
    var showBackupStrategySheet by remember { mutableStateOf(false) }
    var pendingRestoreRecord by remember { mutableStateOf<PathBackupRecord?>(null) }
    var customRestoreLocation by remember { mutableStateOf("") }
    var showNativePickerForRestore by remember { mutableStateOf(false) }
    var pendingDeleteBookmark by remember { mutableStateOf<FolderBookmark?>(null) }
    var pendingDeleteBackup by remember { mutableStateOf<PathBackupRecord?>(null) }

    val primaryRoot = remember(volumes) {
        volumes.firstOrNull()?.path?.trimEnd('/') ?: "/storage/emulated/0"
    }

    // Merge bookmarks + any backed-up folder paths not yet in bookmarks so user always sees their folders
    val localSetups = remember(bookmarks, backups) {
        val existingPaths = bookmarks.map { it.uriOrPath.trimEnd('/') }.toSet()
        val inferred = backups
            .map { it.sourcePath.trimEnd('/') }
            .filter { it.startsWith("/") && it !in existingPaths }
            .distinct()
            .map { path ->
                FolderBookmark(
                    id = "inferred:$path",
                    name = path.substringAfterLast('/').ifBlank { path },
                    uriOrPath = path,
                    isSafUri = false
                )
            }
        bookmarks + inferred
    }

    BackHandler(enabled = screenMode != FolderScreenMode.LIST) {
        screenMode = FolderScreenMode.LIST
        activeBookmark = null
    }

    when (screenMode) {
        FolderScreenMode.LIST -> {
            Scaffold(
                containerColor = cs.background,
                floatingActionButton = {
                    if (selectedTab == 0) {
                        androidx.compose.material3.ExtendedFloatingActionButton(
                            onClick = { showQuickSheet = true },
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary,
                            icon = { Icon(Icons.Rounded.Bolt, null) },
                            text = { Text("Quick actions", fontWeight = FontWeight.SemiBold) },
                            modifier = Modifier.testTag("folder_quick_actions_fab")
                        )
                    }
                },
                topBar = {
                    Column(modifier = Modifier.statusBarsPadding()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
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
                                        .minimumInteractiveComponentSize()
                                        .size(42.dp)
                                        .testTag("folder_back_button")
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                            contentDescription = "Back",
                                            tint = cs.onSurface,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "Folder backups",
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Surface(
                                onClick = {
                                    setupPickedPath = ""
                                    setupDisplayName = ""
                                    screenMode = FolderScreenMode.NEW_SETUP
                                },
                                shape = CircleShape,
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .size(40.dp)
                                    .testTag("folder_add_bookmark_button")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Rounded.Add,
                                        contentDescription = "New folder setup",
                                        tint = cs.onSurface,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                        }

                        TabRow(
                            selectedTabIndex = selectedTab,
                            containerColor = cs.background,
                            contentColor = cs.primary,
                            indicator = { tabPositions ->
                                TabRowDefaults.SecondaryIndicator(
                                    modifier = Modifier.tabIndicatorOffset(tabPositions[selectedTab]),
                                    color = cs.primary,
                                    height = 2.5.dp
                                )
                            },
                            divider = { HorizontalDivider(color = cs.outlineVariant) }
                        ) {
                            Tab(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                text = {
                                    Text(
                                        text = "Local folder setups",
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selectedTab == 0) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1
                                    )
                                },
                                selectedContentColor = cs.primary,
                                unselectedContentColor = cs.onSurfaceVariant
                            )
                            if (RevFeatureFlags.isCloudEnabled) {
                                Tab(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    text = {
                                        Text(
                                            text = "Cloud backups",
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (selectedTab == 1) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1
                                        )
                                    },
                                    selectedContentColor = cs.primary,
                                    unselectedContentColor = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            ) { pad ->
                if (selectedTab == 0) {
                    if (localSetups.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(pad)
                                .padding(horizontal = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                    modifier = Modifier.size(44.dp)
                                )
                                Text(
                                    text = "No folder setups yet",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface
                                )
                                Button(
                                    onClick = {
                                        setupPickedPath = ""
                                        setupDisplayName = ""
                                        screenMode = FolderScreenMode.NEW_SETUP
                                    },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = cs.primary,
                                        contentColor = cs.onPrimary
                                    ),
                                    modifier = Modifier
                                        .defaultMinSize(minHeight = 46.dp)
                                        .testTag("folder_new_setup_button")
                                ) {
                                    Icon(Icons.Rounded.CreateNewFolder, null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("New folder setup", fontWeight = FontWeight.SemiBold)
                                }
                                if (RevFeatureFlags.isCloudEnabled) {
                                    FilledTonalButton(
                                        onClick = onOpenCloudSetup,
                                        shape = CircleShape,
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = cs.primaryContainer,
                                            contentColor = cs.onPrimaryContainer
                                        ),
                                        modifier = Modifier.defaultMinSize(minHeight = 44.dp)
                                    ) {
                                        Icon(Icons.Rounded.CloudDownload, null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Copy folder setups from cloud", fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(pad),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(localSetups, key = { it.id }) { bm ->
                                val folderBackups = backups.filter {
                                    it.sourcePath.trimEnd('/') == bm.uriOrPath.trimEnd('/') ||
                                        it.sourcePath.endsWith("/${bm.name}")
                                }
                                Surface(
                                    onClick = {
                                        activeBookmark = bm
                                        screenMode = FolderScreenMode.DETAIL
                                    },
                                    shape = RoundedCornerShape(18.dp),
                                    color = cs.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(CircleShape)
                                                .background(cs.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Folder,
                                                contentDescription = null,
                                                tint = cs.onPrimaryContainer,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = bm.name,
                                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = bm.uriOrPath,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            val bCount = folderBackups.size
                                            Text(
                                                text = if (bCount == 0) "No backups yet" else "$bCount device backup${if (bCount == 1) "" else "s"}",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (bCount > 0) cs.primary else cs.onSurfaceVariant
                                            )
                                        }
                                        Box {
                                            androidx.compose.material3.IconButton(onClick = { rowMenuId = bm.id }) {
                                                Icon(Icons.Rounded.MoreVert, "Folder options", tint = cs.onSurfaceVariant)
                                            }
                                            DropdownMenu(expanded = rowMenuId == bm.id, onDismissRequest = { rowMenuId = null }) {
                                                DropdownMenuItem(
                                                    text = { Text("Edit folder setup") },
                                                    leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                                                    onClick = {
                                                        rowMenuId = null
                                                        activeBookmark = bm
                                                        screenMode = FolderScreenMode.DETAIL
                                                    }
                                                )
                                                DropdownMenuItem(
                                                    text = { Text("Delete local backup") },
                                                    leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null) },
                                                    enabled = folderBackups.isNotEmpty(),
                                                    onClick = {
                                                        rowMenuId = null
                                                        selectAction = 2
                                                        selectedIds = setOf(bm.id)
                                                        screenMode = FolderScreenMode.SELECT
                                                    }
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            item { Spacer(Modifier.height(72.dp)) }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = if (hasCloudConnected) Icons.Rounded.Cloud else Icons.Rounded.CloudOff,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(40.dp)
                            )
                            Text(
                                text = if (hasCloudConnected) {
                                    "Cloud storage connected"
                                } else {
                                    "No cloud storage configured"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = cs.onSurface
                            )
                            Text(
                                text = if (hasCloudConnected) {
                                    "Select Cloud in Backup strategy inside any folder setup to upload backups."
                                } else {
                                    "Connect a cloud destination in the Cloud tab to sync folder backups."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                            if (!hasCloudConnected) {
                                FilledTonalButton(
                                    onClick = onOpenCloudSetup,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.primaryContainer,
                                        contentColor = cs.onPrimaryContainer
                                    )
                                ) {
                                    Text("Connect cloud", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }
        }

        FolderScreenMode.SELECT -> {
            fun backupsFor(bm: FolderBookmark) = backups.filter {
                it.sourcePath.trimEnd('/') == bm.uriOrPath.trimEnd('/') || it.sourcePath.endsWith("/${bm.name}")
            }
            val candidates = if (selectAction == 0) localSetups else localSetups.filter { backupsFor(it).isNotEmpty() }
            val title = when (selectAction) { 0 -> "BACKUP"; 1 -> "RESTORE"; else -> "DELETE LOCAL BACKUP" }
            val allSelected = candidates.isNotEmpty() && candidates.all { it.id in selectedIds }
            val chosen = candidates.filter { it.id in selectedIds }
            var confirmSel by remember { mutableStateOf(false) }
            Scaffold(
                containerColor = cs.background,
                topBar = {
                    Row(
                        modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(onClick = { screenMode = FolderScreenMode.LIST }, shape = CircleShape, color = cs.surfaceContainerHigh, modifier = Modifier.size(42.dp)) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = cs.onSurface, modifier = Modifier.size(20.dp))
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = cs.onSurface)
                            Text("${chosen.size}/${candidates.size} selected", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                        }
                        androidx.compose.material3.Checkbox(
                            checked = allSelected,
                            onCheckedChange = { selectedIds = if (it) candidates.map { c -> c.id }.toSet() else emptySet() }
                        )
                    }
                },
                floatingActionButton = {
                    if (chosen.isNotEmpty()) {
                        androidx.compose.material3.ExtendedFloatingActionButton(
                            onClick = { if (selectAction == 0) showSelOptions = true else confirmSel = true },
                            containerColor = if (selectAction == 2) cs.error else cs.primary,
                            contentColor = if (selectAction == 2) cs.onError else cs.onPrimary,
                            icon = { Icon(if (selectAction == 2) Icons.Rounded.DeleteOutline else Icons.Rounded.CheckCircle, null) },
                            text = {
                                Text(
                                    when (selectAction) { 0 -> "Backup options"; 1 -> "Restore options"; else -> "Delete backup" },
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        )
                    }
                }
            ) { pad ->
                if (candidates.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                        Text("Nothing to select", color = cs.onSurfaceVariant)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(pad),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(candidates, key = { it.id }) { bm ->
                            val checked = bm.id in selectedIds
                            val n = backupsFor(bm).size
                            Surface(
                                onClick = { selectedIds = if (checked) selectedIds - bm.id else selectedIds + bm.id },
                                shape = RoundedCornerShape(18.dp),
                                color = if (checked) cs.primaryContainer.copy(alpha = 0.5f) else cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Icon(Icons.Rounded.Folder, null, tint = cs.primary)
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(bm.uriOrPath, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(bm.name, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        val last = backupsFor(bm).maxOfOrNull { it.createdAt }.orEmpty()
                                        Text(
                                            if (n == 0) "No backups yet" else "Last backup: ${formatFolderRelAgo(last).ifBlank { "unknown" }}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (n == 0) cs.onSurfaceVariant else cs.primary
                                        )
                                    }
                                    androidx.compose.material3.Checkbox(checked = checked, onCheckedChange = { selectedIds = if (it) selectedIds + bm.id else selectedIds - bm.id })
                                }
                            }
                        }
                        item { Spacer(Modifier.height(72.dp)) }
                    }
                }
            }

            if (showSelOptions) {
                val isM3Expressive = LocalIsM3Expressive.current
                ModalBottomSheet(
                    onDismissRequest = { showSelOptions = false },
                    containerColor = cs.surfaceContainer,
                    shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                    dragHandle = {
                        if (isM3Expressive) M3ExpressiveSheetDragHandle()
                        else androidx.compose.material3.BottomSheetDefaults.DragHandle()
                    },
                    sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "Backup strategy",
                            style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                            else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface,
                            modifier = Modifier.align(Alignment.CenterHorizontally)
                        )
                        Surface(
                            onClick = { selFull = true },
                            shape = RoundedCornerShape(18.dp),
                            color = Color.Transparent,
                            border = BorderStroke(if (selFull) 2.dp else 1.dp, if (selFull) cs.primary else cs.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Single backup", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = if (selFull) cs.primary else cs.onSurface)
                                if (selFull) Text("Always maintain one complete backup. New backups replace the previous one entirely when folder contents change.", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                            }
                        }
                        Surface(
                            onClick = { selFull = false },
                            shape = RoundedCornerShape(18.dp),
                            color = Color.Transparent,
                            border = BorderStroke(if (!selFull) 2.dp else 1.dp, if (!selFull) cs.primary else cs.outlineVariant),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Incremental backups", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = if (!selFull) cs.primary else cs.onSurface)
                                if (!selFull) Text("Keep a chain of backups; each one stores only what changed since the last.", style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                            }
                        }
                        Text("Select backup locations", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), color = cs.onSurface, modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp))
                        Surface(
                            onClick = {},
                            shape = CircleShape,
                            color = cs.primaryContainer,
                            border = BorderStroke(1.2.dp, cs.primary),
                            modifier = Modifier.fillMaxWidth().height(46.dp)
                        ) {
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Check, null, tint = cs.onPrimaryContainer, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Device", fontWeight = FontWeight.SemiBold, color = cs.onPrimaryContainer)
                            }
                        }
                        Button(
                            onClick = {
                                showSelOptions = false
                                val modeArg = if (selFull) "full" else "incremental"
                                chosen.forEach { onStartBackup(it.uriOrPath, "", "", modeArg) }
                                screenMode = FolderScreenMode.LIST
                            },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary),
                            modifier = Modifier.fillMaxWidth().height(50.dp)
                        ) {
                            Icon(Icons.Rounded.CheckCircle, null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("BACKUP", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
            if (confirmSel) {
                val isDelete = selectAction == 2
                val isM3Expressive = LocalIsM3Expressive.current
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { confirmSel = false },
                    shape = RoundedCornerShape(28.dp),
                    containerColor = if (isM3Expressive) cs.surfaceContainerHigh else androidx.compose.material3.AlertDialogDefaults.containerColor,
                    title = {
                        Text(
                            if (isDelete) "Delete local backups?" else "Restore latest backups?",
                            style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                        )
                    },
                    text = {
                        Text(
                            if (isDelete) "All local backups of ${chosen.size} selected folder setup(s) will be permanently deleted."
                            else "The latest backup of ${chosen.size} selected folder(s) will be restored to the original location."
                        )
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = {
                            confirmSel = false
                            chosen.forEach { bm ->
                                val recs = backupsFor(bm)
                                if (isDelete) recs.forEach { onDeleteBackup(it.ref) }
                                else recs.maxByOrNull { it.createdAt }?.let { onStartRestore(it.ref, bm.uriOrPath, "") }
                            }
                            screenMode = FolderScreenMode.LIST
                        }) { Text(if (isDelete) "Delete" else "Restore") }
                    },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { confirmSel = false }) { Text("Cancel") } }
                )
            }
        }

        FolderScreenMode.NEW_SETUP -> {
            Scaffold(
                containerColor = cs.background,
                topBar = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            onClick = { screenMode = FolderScreenMode.LIST },
                            shape = CircleShape,
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = cs.onSurface, modifier = Modifier.size(20.dp))
                            }
                        }
                        Text(
                            text = "New folder setup",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                    }
                },
                bottomBar = {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            onClick = { screenMode = FolderScreenMode.LIST },
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text("Cancel", style = MaterialTheme.typography.titleSmall)
                        }
                        Button(
                            onClick = {
                                if (setupPickedPath.isNotBlank()) {
                                    onAddLocalBookmark(setupPickedPath)
                                    val created = FolderBookmark(
                                        id = "local:$setupPickedPath",
                                        name = setupDisplayName.trim().ifBlank {
                                            setupPickedPath.substringAfterLast('/').ifBlank { "Folder" }
                                        },
                                        uriOrPath = setupPickedPath,
                                        isSafUri = false
                                    )
                                    activeBookmark = created
                                    screenMode = FolderScreenMode.DETAIL
                                }
                            },
                            enabled = setupPickedPath.isNotBlank(),
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.primary,
                                contentColor = cs.onPrimary
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("folder_save_setup_button")
                        ) {
                            Text("SAVE", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            ) { pad ->
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad)
                        .padding(horizontal = 20.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Folder to backup",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                            color = cs.onSurfaceVariant
                        )
                        Surface(
                            onClick = {
                                onBrowse(setupPickedPath.ifBlank { primaryRoot })
                                showNativePickerForSetup = true
                            },
                            shape = RoundedCornerShape(14.dp),
                            color = cs.surfaceContainer,
                            border = BorderStroke(1.dp, cs.outline),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("folder_pick_path_field")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = cs.primary
                                )
                                Text(
                                    text = setupPickedPath.ifBlank { "Tap to browse folders on device…" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = if (setupPickedPath.isBlank()) cs.onSurfaceVariant else cs.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Display name",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                            color = cs.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = setupDisplayName,
                            onValueChange = { if (it.length <= 30) setupDisplayName = it },
                            placeholder = { Text("e.g. Alarms, Documents, Photos") },
                            singleLine = true,
                            supportingText = {
                                Text(
                                    text = "${setupDisplayName.length}/30",
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.End
                                )
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        FolderScreenMode.DETAIL -> {
            val bm = activeBookmark ?: localSetups.firstOrNull()
            if (bm == null) {
                screenMode = FolderScreenMode.LIST
            } else {
                val folderBackups = remember(backups, bm) {
                    backups.filter {
                        it.sourcePath.trimEnd('/') == bm.uriOrPath.trimEnd('/') ||
                            it.sourcePath.endsWith("/${bm.name}")
                    }
                }
                var liveStats by remember(bm.uriOrPath) { mutableStateOf(LiveFolderStats()) }
                LaunchedEffect(bm.uriOrPath) {
                    liveStats = withContext(Dispatchers.IO) {
                        val dir = File(bm.uriOrPath)
                        if (!dir.exists()) LiveFolderStats()
                        else {
                            var bytes = 0L
                            var count = 0
                            runCatching {
                                dir.walkTopDown().maxDepth(4).forEach { f ->
                                    if (f.isFile) {
                                        bytes += f.length()
                                        count++
                                    }
                                }
                            }
                            LiveFolderStats(
                                lastModifiedMs = dir.lastModified(),
                                totalBytes = bytes,
                                itemCount = count
                            )
                        }
                    }
                }

                Scaffold(
                    containerColor = cs.background,
                    topBar = {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .statusBarsPadding()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Surface(
                                onClick = {
                                    screenMode = FolderScreenMode.LIST
                                    activeBookmark = null
                                },
                                shape = CircleShape,
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier.size(42.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = cs.onSurface, modifier = Modifier.size(20.dp))
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = bm.name,
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Backup and Restore",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                ) { pad ->
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // Folder Overview Card (Exact Swift Backup 21-47-10-60 / 21-47-28-32)
                        item {
                            VaultCard(
                                containerColor = cs.surfaceContainer,
                                contentPadding = PaddingValues(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .background(cs.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Folder,
                                                contentDescription = null,
                                                tint = cs.onPrimaryContainer,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = bm.name,
                                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = bm.uriOrPath,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }

                                    // Clean single-line pills (NEVER wrap awkwardly!)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        FilledTonalButton(
                                            onClick = {
                                                runCatching {
                                                    val f = File(bm.uriOrPath)
                                                    val uri = FileProvider.getUriForFile(
                                                        context,
                                                        "${context.packageName}.fileprovider",
                                                        f
                                                    )
                                                    val intent = Intent(Intent.ACTION_VIEW).apply {
                                                        setDataAndType(uri, "*/*")
                                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                    }
                                                    context.startActivity(intent)
                                                }
                                            },
                                            shape = CircleShape,
                                            colors = ButtonDefaults.filledTonalButtonColors(
                                                containerColor = cs.primaryContainer,
                                                contentColor = cs.onPrimaryContainer
                                            ),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(42.dp)
                                        ) {
                                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Open folder", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }

                                        FilledTonalButton(
                                            onClick = { pendingDeleteBookmark = bm },
                                            shape = CircleShape,
                                            colors = ButtonDefaults.filledTonalButtonColors(
                                                containerColor = cs.errorContainer,
                                                contentColor = cs.onErrorContainer
                                            ),
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(42.dp)
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Remove setup", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }

                                    HorizontalDivider(color = cs.outlineVariant)

                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = "LAST MODIFIED",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurfaceVariant
                                        )
                                        Text(
                                            text = formatFolderDate(liveStats.lastModifiedMs),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurface
                                        )
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = "SIZE",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurfaceVariant
                                        )
                                        Text(
                                            text = "${RevFormatters.formatBytes(liveStats.totalBytes)} (${liveStats.itemCount} item${if (liveStats.itemCount == 1) "" else "s"})",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurface
                                        )
                                    }

                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        Button(
                                            onClick = { showBackupStrategySheet = true },
                                            shape = CircleShape,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = cs.primary,
                                                contentColor = cs.onPrimary
                                            ),
                                            contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                                            modifier = Modifier
                                                .height(44.dp)
                                                .testTag("folder_detail_backup_button")
                                        ) {
                                            Icon(Icons.Rounded.Add, null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Backup", fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }

                        // Device Backups Card
                        item {
                            VaultCard(
                                containerColor = cs.surfaceContainer,
                                contentPadding = PaddingValues(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(
                                        text = "Device backups",
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    if (folderBackups.isEmpty()) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 10.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(Icons.Rounded.FolderOpen, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(28.dp))
                                            Text("No local backups on device", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                        }
                                    } else {
                                        folderBackups.forEachIndexed { idx, rec ->
                                            var menuOpen by remember(rec.ref) { mutableStateOf(false) }
                                            val rel = formatFolderRelAgo(rec.createdAt)
                                            val sizeLabel = RevFormatters.formatBytes(rec.sizeBytes)
                                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        text = "$rel ($sizeLabel)",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = cs.onSurfaceVariant
                                                    )
                                                    Box {
                                                        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(36.dp)) {
                                                            Icon(Icons.Rounded.MoreVert, "Backup options", tint = cs.onSurfaceVariant)
                                                        }
                                                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                                            DropdownMenuItem(
                                                                text = { Text("Share") },
                                                                leadingIcon = { Icon(Icons.Rounded.Share, null) },
                                                                onClick = {
                                                                    menuOpen = false
                                                                    onShareBackup(rec.ref)
                                                                }
                                                            )
                                                            DropdownMenuItem(
                                                                text = { Text("Delete", color = cs.error) },
                                                                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = cs.error) },
                                                                onClick = {
                                                                    menuOpen = false
                                                                    pendingDeleteBackup = rec
                                                                }
                                                            )
                                                        }
                                                    }
                                                }
                                                Surface(
                                                    shape = RoundedCornerShape(16.dp),
                                                    color = cs.primaryContainer.copy(alpha = 0.72f),
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                                    ) {
                                                        Box(
                                                            modifier = Modifier
                                                                .size(38.dp)
                                                                .clip(CircleShape)
                                                                .background(cs.primary.copy(alpha = 0.22f)),
                                                            contentAlignment = Alignment.Center
                                                        ) {
                                                            Icon(Icons.Rounded.Folder, null, tint = cs.primary, modifier = Modifier.size(20.dp))
                                                        }
                                                        Column(modifier = Modifier.weight(1f)) {
                                                            Text(
                                                                text = if (idx == 0) "Base backup" else "Backup #${folderBackups.size - idx}",
                                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                                color = cs.primary
                                                            )
                                                            Text(
                                                                text = "$rel ($sizeLabel)",
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = cs.onSurfaceVariant
                                                            )
                                                        }
                                                    }
                                                }
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.End
                                                ) {
                                                    Button(
                                                        onClick = {
                                                            customRestoreLocation = bm.uriOrPath
                                                            pendingRestoreRecord = rec
                                                        },
                                                        shape = CircleShape,
                                                        colors = ButtonDefaults.buttonColors(
                                                            containerColor = cs.primary,
                                                            contentColor = cs.onPrimary
                                                        ),
                                                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                                                        modifier = Modifier.height(44.dp)
                                                    ) {
                                                        Icon(Icons.Rounded.History, null, modifier = Modifier.size(18.dp))
                                                        Spacer(Modifier.width(6.dp))
                                                        Text("Restore", fontWeight = FontWeight.SemiBold)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Cloud Backups Card
                        if (RevFeatureFlags.isCloudEnabled) item {
                            VaultCard(
                                containerColor = cs.surfaceContainer,
                                contentPadding = PaddingValues(18.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "Cloud backups",
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface
                                    )
                                    Icon(
                                        imageVector = if (hasCloudConnected) Icons.Rounded.Cloud else Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Text(
                                        text = if (hasCloudConnected) "Select Cloud in Backup strategy to upload." else "No cloud storage configured",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }

                // Swift Backup Strategy Bottom Sheet (21-47-13-63)
                if (showBackupStrategySheet) {
                    var strategyIdx by remember { mutableIntStateOf(0) }
                    var toDevice by remember { mutableStateOf(true) }
                    var toCloud by remember { mutableStateOf(false) }

                    val isM3Expressive = LocalIsM3Expressive.current
                    ModalBottomSheet(
                        onDismissRequest = { showBackupStrategySheet = false },
                        containerColor = cs.surfaceContainerLow,
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                        dragHandle = {
                            if (isM3Expressive) M3ExpressiveSheetDragHandle()
                            else androidx.compose.material3.BottomSheetDefaults.DragHandle()
                        },
                        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 20.dp)
                                .padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Text(
                                text = "Backup strategy",
                                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                                else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Surface(
                                onClick = { strategyIdx = 0 },
                                shape = RoundedCornerShape(16.dp),
                                color = if (strategyIdx == 0) cs.primaryContainer.copy(alpha = 0.65f) else cs.surfaceContainer,
                                border = BorderStroke(if (strategyIdx == 0) 1.5.dp else 1.dp, if (strategyIdx == 0) cs.primary else cs.outlineVariant),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Single backup",
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (strategyIdx == 0) cs.primary else cs.onSurface
                                    )
                                    Text(
                                        text = "Always maintain one complete backup. New backups replace the previous one when folder contents change.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }

                            Surface(
                                onClick = { strategyIdx = 1 },
                                shape = RoundedCornerShape(16.dp),
                                color = if (strategyIdx == 1) cs.primaryContainer.copy(alpha = 0.65f) else cs.surfaceContainer,
                                border = BorderStroke(if (strategyIdx == 1) 1.5.dp else 1.dp, if (strategyIdx == 1) cs.primary else cs.outlineVariant),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = "Incremental backups",
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (strategyIdx == 1) cs.primary else cs.onSurface
                                        )
                                        if (strategyIdx == 1) {
                                            Text(
                                                text = "Keep versioned backup snapshots alongside your base backup.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSurfaceVariant
                                            )
                                        }
                                    }
                                    Icon(Icons.Rounded.Bolt, null, tint = vault.warning, modifier = Modifier.size(20.dp))
                                }
                            }

                            Text(
                                text = "Select backup locations",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Surface(
                                    onClick = { toDevice = !toDevice },
                                    shape = CircleShape,
                                    color = if (toDevice) cs.primaryContainer else cs.surfaceContainer,
                                    border = BorderStroke(1.2.dp, if (toDevice) cs.primary else cs.outlineVariant),
                                    modifier = Modifier.weight(1f).height(46.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(if (toDevice) Icons.Rounded.Check else Icons.Rounded.Smartphone, null, tint = if (toDevice) cs.onPrimaryContainer else cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Device", fontWeight = FontWeight.SemiBold, color = if (toDevice) cs.onPrimaryContainer else cs.onSurface)
                                    }
                                }
                                if (RevFeatureFlags.isCloudEnabled) {
                                    Surface(
                                        onClick = {
                                            if (hasCloudConnected) toCloud = !toCloud else {
                                                showBackupStrategySheet = false
                                                onOpenCloudSetup()
                                            }
                                        },
                                        shape = CircleShape,
                                        color = if (toCloud && hasCloudConnected) cs.primaryContainer else cs.surfaceContainer,
                                        border = BorderStroke(1.2.dp, if (toCloud && hasCloudConnected) cs.primary else cs.outlineVariant),
                                        modifier = Modifier.weight(1f).height(46.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxSize(),
                                            horizontalArrangement = Arrangement.Center,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(if (toCloud && hasCloudConnected) Icons.Rounded.Check else Icons.Rounded.Cloud, null, tint = if (toCloud && hasCloudConnected) cs.onPrimaryContainer else cs.onSurfaceVariant, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text("Cloud", fontWeight = FontWeight.SemiBold, color = if (toCloud && hasCloudConnected) cs.onPrimaryContainer else cs.onSurface)
                                        }
                                    }
                                }
                            }

                            Button(
                                onClick = {
                                    showBackupStrategySheet = false
                                    val dest = if (toCloud && hasCloudConnected) "auto" else "local"
                                    val modeArg = if (strategyIdx == 1) "incremental" else "full"
                                    onStartBackup(bm.uriOrPath, "", "", modeArg)
                                },
                                enabled = toDevice || (toCloud && hasCloudConnected),
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary),
                                modifier = Modifier.fillMaxWidth().height(50.dp)
                            ) {
                                Icon(Icons.Rounded.CheckCircle, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("BACKUP", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                // Swift Restore Strategy Bottom Sheet (21-47-31-36)
                pendingRestoreRecord?.let { rec ->
                    var restoreStrategyIdx by remember { mutableIntStateOf(0) }
                    val isM3Expressive = LocalIsM3Expressive.current
                    ModalBottomSheet(
                        onDismissRequest = { pendingRestoreRecord = null },
                        containerColor = cs.surfaceContainerLow,
                        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                        dragHandle = {
                            if (isM3Expressive) M3ExpressiveSheetDragHandle()
                            else androidx.compose.material3.BottomSheetDefaults.DragHandle()
                        },
                        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 20.dp)
                                .padding(bottom = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Restore strategy",
                                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                                else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )

                            val strategies = listOf(
                                "Restore missing files only" to "Only restore files that do not exist on your device. Do not modify existing files.",
                                "Overwrite changed files" to "Replace files that differ from the backup while keeping other files untouched.",
                                "Full restore" to "Restore all backed up files into the target folder."
                            )
                            strategies.forEachIndexed { idx, (label, desc) ->
                                val sel = restoreStrategyIdx == idx
                                Surface(
                                    onClick = { restoreStrategyIdx = idx },
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (sel) cs.primaryContainer.copy(alpha = 0.65f) else cs.surfaceContainer,
                                    border = BorderStroke(if (sel) 1.5.dp else 1.dp, if (sel) cs.primary else cs.outlineVariant),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (sel) cs.primary else cs.onSurface
                                        )
                                        if (sel) {
                                            Text(text = desc, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                        }
                                    }
                                }
                            }

                            Text(
                                text = "Restore location",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Surface(
                                onClick = {
                                    onBrowse(customRestoreLocation.ifBlank { primaryRoot })
                                    showNativePickerForRestore = true
                                },
                                shape = RoundedCornerShape(16.dp),
                                color = cs.surfaceContainer,
                                border = BorderStroke(1.dp, cs.outlineVariant),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = if (customRestoreLocation == bm.uriOrPath) "ORIGINAL LOCATION" else "CUSTOM LOCATION",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurfaceVariant
                                        )
                                        Text(
                                            text = customRestoreLocation.ifBlank { bm.uriOrPath },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurface,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Icon(Icons.Rounded.Edit, "Change location", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
                                }
                            }

                            if (restoreStrategyIdx == 2 && customRestoreLocation.isNotBlank() && customRestoreLocation != bm.uriOrPath) {
                                com.revbackup.app.ui.components.CustomLocationDestructiveWarningBanner(
                                    targetPath = customRestoreLocation,
                                    modifier = Modifier.testTag("folder_custom_restore_warning_banner")
                                )
                            }

                            Button(
                                onClick = {
                                    val target = customRestoreLocation.ifBlank { bm.uriOrPath }
                                    val ref = rec.ref
                                    pendingRestoreRecord = null
                                    onStartRestore(ref, target, "")
                                },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(containerColor = cs.primary, contentColor = cs.onPrimary),
                                modifier = Modifier.fillMaxWidth().height(50.dp)
                            ) {
                                Icon(Icons.Rounded.History, null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("RESTORE", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showNativePickerForSetup) {
        RevNativeFolderPickerDialog(
            title = "Select folder to backup",
            confirmLabel = "Select this folder",
            initialPath = setupPickedPath.ifBlank { primaryRoot },
            volumes = volumes,
            currentPath = currentPath,
            parentPath = parentPath,
            entries = entries,
            onBrowse = onBrowse,
            onCreateDir = onCreateDir,
            onConfirm = { picked ->
                setupPickedPath = picked
                if (setupDisplayName.isBlank()) {
                    setupDisplayName = picked.substringAfterLast('/').take(30)
                }
                showNativePickerForSetup = false
            },
            onDismiss = { showNativePickerForSetup = false }
        )
    }

    if (showNativePickerForRestore) {
        RevNativeFolderPickerDialog(
            title = "Select restore destination",
            confirmLabel = "Restore here",
            initialPath = customRestoreLocation.ifBlank { primaryRoot },
            volumes = volumes,
            currentPath = currentPath,
            parentPath = parentPath,
            entries = entries,
            onBrowse = onBrowse,
            onCreateDir = onCreateDir,
            onConfirm = { picked ->
                customRestoreLocation = picked
                showNativePickerForRestore = false
            },
            onDismiss = { showNativePickerForRestore = false }
        )
    }

    if (showQuickSheet) {
        val isM3Expressive = LocalIsM3Expressive.current
        ModalBottomSheet(
            onDismissRequest = { showQuickSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = cs.surfaceContainer,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            dragHandle = {
                if (isM3Expressive) M3ExpressiveSheetDragHandle()
                else androidx.compose.material3.BottomSheetDefaults.DragHandle()
            }
        ) {
            Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Quick actions",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                    else MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = cs.onSurface,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                @Composable
                fun QRow(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Icon(icon, null, tint = cs.primary)
                        Text(label, style = MaterialTheme.typography.bodyLarge, color = cs.onSurface)
                    }
                }
                QRow(Icons.Rounded.CreateNewFolder, "New folder setup") {
                    showQuickSheet = false
                    setupPickedPath = ""
                    setupDisplayName = ""
                    screenMode = FolderScreenMode.NEW_SETUP
                }
                QRow(Icons.Rounded.CheckCircle, "Backup") {
                    showQuickSheet = false
                    selectAction = 0
                    selectedIds = localSetups.map { it.id }.toSet()
                    screenMode = FolderScreenMode.SELECT
                }
                QRow(Icons.Rounded.History, "Restore") {
                    showQuickSheet = false
                    selectAction = 1
                    selectedIds = emptySet()
                    screenMode = FolderScreenMode.SELECT
                }
                QRow(Icons.Rounded.DeleteOutline, "Delete local backup") {
                    showQuickSheet = false
                    selectAction = 2
                    selectedIds = emptySet()
                    screenMode = FolderScreenMode.SELECT
                }
            }
        }
    }

    pendingDeleteBookmark?.let { bm ->
        DestructiveConfirmDialog(
            title = "Remove folder setup?",
            message = "Remove '${bm.name}' from folder setups? Your actual files on device are not deleted.",
            confirmLabel = "Remove",
            onConfirm = {
                onRemoveBookmark(bm.id)
                pendingDeleteBookmark = null
                activeBookmark = null
                screenMode = FolderScreenMode.LIST
            },
            onDismiss = { pendingDeleteBookmark = null }
        )
    }

    pendingDeleteBackup?.let { rec ->
        DestructiveConfirmDialog(
            title = "Delete folder backup?",
            message = "Permanently delete this local folder backup (${RevFormatters.formatBytes(rec.sizeBytes)})?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteBackup = null
            },
            onDismiss = { pendingDeleteBackup = null }
        )
    }
}
