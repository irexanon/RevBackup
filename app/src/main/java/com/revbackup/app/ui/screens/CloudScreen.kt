package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.viewmodel.CloudUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudScreen(
    state: CloudUiState,
    isRooted: Boolean,
    onAddDestination: (DestinationConfig, String) -> Unit,
    volumes: List<StorageVolumeInfo> = emptyList(),
    currentBrowsePath: String = "/storage/emulated/0",
    parentBrowsePath: String? = null,
    directoryEntries: List<DirectoryEntry> = emptyList(),
    onBrowseDirectory: (String) -> Unit = {},
    onCreateDirectory: (String) -> Unit = {},
    onTestDestination: (String) -> Unit,
    onDeleteDestination: (String) -> Unit,
    onAddRcloneRemote: (String, String, Map<String, String>, String) -> Unit,
    onDeleteRcloneRemote: (String) -> Unit,
    onStartOAuth: (String) -> Unit,
    onPollOAuth: () -> Unit,
    onCancelOAuth: () -> Unit,
    onFetchCloudBinaries: () -> Unit = {},
    onInstallGdriveCompanion: () -> Unit = {},
    onListRcloneBackups: (String) -> Unit,
    onPullRcloneBackup: (String, String) -> Unit,
    onDeleteRcloneBackup: (String, String) -> Unit,
    onListGdriveBackups: (String) -> Unit,
    onPullGdriveBackup: (GdriveBackupEntry) -> Unit,
    onDeleteGdriveBackup: (GdriveBackupEntry) -> Unit,
    onOpenTelegram: () -> Unit,
    onOpenMigrate: () -> Unit,
    onOpenRestoreApps: () -> Unit = {},
    autoCloudUpload: Boolean = false,
    autoCloudWifiOnly: Boolean = true,
    onToggleAutoCloudUpload: (Boolean) -> Unit = {},
    onToggleAutoCloudWifiOnly: (Boolean) -> Unit = {},
    onRunCloudDiagnostics: (String) -> Unit = {},
    onClearCloudDiagnostics: () -> Unit = {},
    onScanCloudOrphans: (String) -> Unit = {},
    onDeleteCloudOrphans: (String, List<CloudOrphanEntry>) -> Unit = { _, _ -> },
    onClearCloudOrphans: () -> Unit = {},
    onDownloadAndRestoreRclone: (String, String, String) -> Unit = { destId, rref, _ -> onPullRcloneBackup(destId, rref) },
    onDownloadAndRestoreTelegram: (TelegramBackupEntry) -> Unit = {},
    onClearCloudStatus: () -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    var showProviderGallery by remember { mutableStateOf(false) }
    var activeProviderSetup by remember { mutableStateOf<CloudProviderOption?>(null) }
    var editingDestination by remember { mutableStateOf<DestinationConfig?>(null) }
    var pendingDeleteOrphan by remember { mutableStateOf<CloudOrphanEntry?>(null) }
    var pendingDeleteDest by remember { mutableStateOf<DestinationConfig?>(null) }
    var pendingDeleteRcloneEntry by remember { mutableStateOf<RcloneBackupEntry?>(null) }
    var pendingDeleteGdriveEntry by remember { mutableStateOf<GdriveBackupEntry?>(null) }
    var pendingDeleteRcloneRemote by remember { mutableStateOf<String?>(null) }
    var cloudBackupFilter by remember { mutableStateOf("") }
    var pendingLocalFolderDestName by remember { mutableStateOf<String?>(null) }

    val remoteDestinations = remember(state.destinations) {
        state.destinations.filter { it.id != "local" }
    }
    val hasAnyCloud = remoteDestinations.isNotEmpty() || state.telegram.loggedIn
    val primaryCloud = remoteDestinations.firstOrNull()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("cloud_screen_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cloud",
                        style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineMedium else MaterialTheme.typography.titleLarge.copy(fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    Text(
                        text = if (hasAnyCloud) "Keep an off-device copy of your backups"
                        else "Not connected · Link a cloud vault when ready",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                Spacer(Modifier.width(8.dp))
                if (isExpressive) {
                    M3ExpressiveButton(
                        text = "Add",
                        onClick = { showProviderGallery = true },
                        icon = Icons.Rounded.Add,
                        size = M3ButtonSize.SMALL,
                        containerColor = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer,
                        modifier = Modifier.testTag("cloud_add_button")
                    )
                } else {
                    SwiftTonalPillButton(
                        text = "Add",
                        icon = Icons.Rounded.Add,
                        onClick = { showProviderGallery = true },
                        modifier = Modifier.testTag("cloud_add_button")
                    )
                }
            }
        }

        if (state.cloudBusy || !state.cloudStatusMessage.isNullOrBlank()) {
            item {
                val bg = when {
                    state.cloudBusy -> cs.secondaryContainer
                    state.cloudStatusIsError -> cs.errorContainer
                    else -> vault.verifiedContainer
                }
                val fg = when {
                    state.cloudBusy -> cs.onSecondaryContainer
                    state.cloudStatusIsError -> cs.onErrorContainer
                    else -> vault.onVerifiedContainer
                }
                Surface(
                    shape = RoundedCornerShape(if (isExpressive) 28.dp else 20.dp),
                    color = bg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("cloud_live_status_banner")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (state.cloudBusy) {
                                if (isExpressive) {
                                    M3ExpressiveLoadingIndicator(
                                        contained = false,
                                        size = 24.dp,
                                        indicatorColor = fg
                                    )
                                } else {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.2.dp,
                                        color = fg
                                    )
                                }
                            } else {
                                Icon(
                                    imageVector = if (state.cloudStatusIsError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = fg,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Text(
                                text = state.cloudStatusMessage ?: "Working with cloud storage…",
                                style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                color = fg,
                                modifier = Modifier.weight(1f)
                            )
                            if (!state.cloudBusy) {
                                IconButton(
                                    onClick = onClearCloudStatus,
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Dismiss status",
                                        tint = fg,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                        if (state.cloudBusy) {
                            if (isExpressive) {
                                M3ExpressiveWavyLinearProgress(
                                    progress = null,
                                    color = fg,
                                    trackColor = fg.copy(alpha = 0.22f),
                                    strokeWidth = 3.5.dp,
                                    amplitude = 2.5.dp
                                )
                            } else {
                                LinearProgressIndicator(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(CircleShape),
                                    color = fg,
                                    trackColor = fg.copy(alpha = 0.2f)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (!hasAnyCloud) {
            item {
                Surface(
                    shape = RoundedCornerShape(if (isExpressive) 28.dp else 22.dp),
                    color = if (isExpressive) cs.surfaceContainerLow else cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 30.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (isExpressive) {
                            M3ExpressiveShapeBadge(
                                icon = Icons.Rounded.CloudOff,
                                shapeKind = M3ShapeKind.COOKIE_9_SIDED,
                                containerColor = cs.secondaryContainer,
                                iconTint = cs.onSecondaryContainer,
                                size = 76.dp,
                                iconSize = 34.dp
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(60.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(cs.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CloudOff,
                                    contentDescription = null,
                                    tint = cs.onSecondaryContainer,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                        }
                        Text(
                            text = "Not connected",
                            style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        Text(
                            text = "No cloud storage is linked yet. Tap below to connect Google Drive, WebDAV, Nextcloud, NAS, or Telegram for encrypted off-device backups.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        if (isExpressive) {
                            M3ExpressiveButton(
                                text = "Add cloud service",
                                onClick = { showProviderGallery = true },
                                icon = Icons.Rounded.Add,
                                size = M3ButtonSize.MEDIUM,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("cloud_empty_add_button")
                            )
                        } else {
                            Button(
                                onClick = { showProviderGallery = true },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("cloud_empty_add_button")
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Add cloud service", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        } else {
            // POPULATED STATE
            if (primaryCloud != null) {
                item {
                    val totalSyncedEntries = state.rcloneBackups.size + state.gdriveBackups.size + state.telegramBackups.size
                    Surface(
                        shape = RoundedCornerShape(if (isExpressive) 28.dp else 18.dp),
                        color = if (isExpressive) cs.surfaceContainerLow else cs.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(if (isExpressive) 20.dp else 16.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    if (isExpressive) {
                                        M3ExpressiveShapeBadge(
                                            icon = destinationIcon(primaryCloud.type),
                                            shapeKind = M3ShapeKind.COOKIE_7_SIDED,
                                            containerColor = cs.primaryContainer,
                                            iconTint = cs.onPrimaryContainer,
                                            size = 48.dp,
                                            iconSize = 22.dp
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(12.dp))
                                                .background(cs.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = destinationIcon(primaryCloud.type),
                                                contentDescription = null,
                                                tint = cs.onPrimaryContainer,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = primaryCloud.name,
                                            style = if (isExpressive) MaterialTheme.emphasizedTypography.titleMedium else MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = primaryCloud.lastTestStatus.ifBlank {
                                                primaryCloud.pathOrRemote.ifBlank { primaryCloud.host }.ifBlank { primaryCloud.type.uppercase() }
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Spacer(Modifier.width(8.dp))
                                StatusPill(
                                    text = if (totalSyncedEntries > 0) "$totalSyncedEntries synced" else "Connected",
                                    color = vault.verified,
                                    containerColor = vault.verifiedContainer
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                val browseAction = {
                                    val isGdrive = primaryCloud.type in listOf("gdrive", "drive")
                                    if (isGdrive && state.binaryStatus.companionInstalled) {
                                        onListGdriveBackups(primaryCloud.id)
                                    } else if (primaryCloud.type in listOf("rclone", "gdrive", "drive", "s3", "webdav", "saf")) {
                                        onListRcloneBackups(primaryCloud.id)
                                    } else {
                                        onTestDestination(primaryCloud.id)
                                    }
                                }
                                if (isExpressive) {
                                    M3ExpressiveButton(
                                        text = "Test",
                                        onClick = { onTestDestination(primaryCloud.id) },
                                        icon = Icons.Rounded.Sync,
                                        size = M3ButtonSize.DEFAULT,
                                        modifier = Modifier.weight(1f)
                                    )
                                    M3ExpressiveButton(
                                        text = "Browse",
                                        onClick = browseAction,
                                        icon = Icons.Rounded.FolderOpen,
                                        size = M3ButtonSize.DEFAULT,
                                        containerColor = cs.secondaryContainer,
                                        contentColor = cs.onSecondaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    Button(
                                        onClick = { onTestDestination(primaryCloud.id) },
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                    ) {
                                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Test")
                                    }
                                    FilledTonalButton(
                                        onClick = browseAction,
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = cs.surfaceContainerHigh,
                                            contentColor = cs.onSurface
                                        ),
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(44.dp)
                                    ) {
                                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Browse")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Automatic Cloud Upload after Backup
            if (primaryCloud != null) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        ConnectedGroupItem(
                            title = "Auto-upload after backup",
                            subtitle = "Upload new backups to ${primaryCloud.name} automatically",
                            icon = Icons.Rounded.CloudUpload,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = if (autoCloudUpload) ConnectedGroupPosition.TOP else ConnectedGroupPosition.SINGLE,
                            trailing = {
                                RevBackupSwitch(
                                    checked = autoCloudUpload,
                                    onCheckedChange = onToggleAutoCloudUpload,
                                    modifier = Modifier.testTag("cloud_auto_upload_switch")
                                )
                            }
                        )
                        if (autoCloudUpload) {
                            ConnectedGroupItem(
                                title = "Upload on Wi-Fi only",
                                subtitle = "Wait for Wi-Fi so mobile data isn't used",
                                icon = Icons.Rounded.Wifi,
                                iconBg = cs.secondaryContainer,
                                iconTint = cs.onSecondaryContainer,
                                position = ConnectedGroupPosition.BOTTOM,
                                trailing = {
                                    RevBackupSwitch(
                                        checked = autoCloudWifiOnly,
                                        onCheckedChange = onToggleAutoCloudWifiOnly,
                                        modifier = Modifier.testTag("cloud_wifi_only_switch")
                                    )
                                }
                            )
                        }
                    }
                }
            }

            // Connected Accounts List
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val totalLinked = remoteDestinations.size + (if (state.telegram.loggedIn) 1 else 0)
                    Text(
                        text = "Connected accounts ($totalLinked)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )

                    if (state.telegram.loggedIn) {
                        ConnectedGroupItem(
                            title = "Telegram Cloud",
                            subtitle = "${state.telegram.userDisplay.ifBlank { "Private channel" }} · ${state.telegramBackups.size} saved",
                            icon = Icons.AutoMirrored.Rounded.Send,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = ConnectedGroupPosition.SINGLE,
                            trailing = {
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                            },
                            onClick = onOpenTelegram
                        )
                    }

                    remoteDestinations.forEach { dest ->
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(RoundedCornerShape(13.dp))
                                            .background(cs.secondaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = destinationIcon(dest.type),
                                            contentDescription = null,
                                            tint = cs.onSecondaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = dest.name,
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            val liveStatus = state.destinationTestStatus[dest.id]
                                            val statusLower = (liveStatus?.second ?: dest.lastTestStatus).lowercase()
                                            val (stLabel, stFg, stBg) = when {
                                                liveStatus?.first == true || statusLower.contains("ok") || statusLower.contains("ready") || statusLower.contains("connected") ->
                                                    Triple("Connected", vault.onVerifiedContainer, vault.verifiedContainer)
                                                liveStatus?.first == false || statusLower.contains("fail") || statusLower.contains("error") ->
                                                    Triple("Failed", vault.onDangerContainer, vault.dangerContainer)
                                                else -> Triple("Ready", cs.onSecondaryContainer, cs.secondaryContainer)
                                            }
                                            StatusPill(text = stLabel, color = stFg, containerColor = stBg)
                                        }
                                        Text(
                                            text = "${destinationFriendlyType(dest.type)} · ${dest.pathOrRemote.ifBlank { dest.host }}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val detailText = state.destinationTestStatus[dest.id]?.second ?: dest.lastTestStatus
                                        if (detailText.isNotBlank()) {
                                            Text(
                                                text = detailText,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.primary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    FilledTonalButton(
                                        onClick = { onTestDestination(dest.id) },
                                        shape = CircleShape,
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                        modifier = Modifier
                                            .height(44.dp)
                                            .minimumInteractiveComponentSize()
                                    ) {
                                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text("Test", style = MaterialTheme.typography.labelMedium)
                                    }
                                    if (dest.type in listOf("rclone", "gdrive", "drive", "s3", "webdav", "saf")) {
                                        FilledTonalButton(
                                            onClick = {
                                                val isGdrive = dest.type in listOf("gdrive", "drive")
                                                if (isGdrive && state.binaryStatus.companionInstalled) {
                                                    onListGdriveBackups(dest.id)
                                                } else {
                                                    onListRcloneBackups(dest.id)
                                                }
                                            },
                                            shape = CircleShape,
                                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                            modifier = Modifier
                                                .height(44.dp)
                                                .minimumInteractiveComponentSize()
                                        ) {
                                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(5.dp))
                                            Text("Browse", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                    if (dest.type in listOf("webdav", "saf", "rclone", "gdrive", "drive", "s3")) {
                                        IconButton(
                                            onClick = { onRunCloudDiagnostics(dest.id) },
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("cloud_diagnose_${dest.id}")
                                        ) {
                                            Icon(
                                                Icons.Rounded.HealthAndSafety,
                                                contentDescription = "Diagnose ${dest.name}",
                                                tint = cs.primary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = { onScanCloudOrphans(dest.id) },
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("cloud_scan_orphans_${dest.id}")
                                        ) {
                                            Icon(
                                                Icons.Rounded.CleaningServices,
                                                contentDescription = "Clean orphans on ${dest.name}",
                                                tint = cs.secondary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.weight(1f))
                                    if (dest.type.lowercase() in listOf("webdav", "sftp", "smb", "ftp", "rsync", "restic")) {
                                        IconButton(
                                            onClick = { editingDestination = dest },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(Icons.Rounded.Edit, contentDescription = "Edit ${dest.name}", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = { pendingDeleteDest = dest },
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove ${dest.name}", tint = vault.danger, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            state.diagnosticReport?.let { report ->
                item {
                    val isHealthy = report.reachable && report.authenticated
                    val destLabel = state.destinations.firstOrNull { it.id == report.destId }?.name ?: report.destId
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = if (isHealthy) cs.secondaryContainer else cs.errorContainer,
                        modifier = Modifier.fillMaxWidth().testTag("cloud_diagnostics_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Diagnostics: $destLabel (${report.latencyMs} ms)",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = onClearCloudDiagnostics) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss diagnostics")
                                }
                            }
                            Text(
                                text = "${report.protocol.uppercase()} · Reachable: ${if (report.reachable) "Yes" else "No"} · Auth: ${if (report.authenticated) "OK" else "Failed"}",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                            if (report.serverBanner.isNotBlank()) {
                                Text(
                                    text = "Server: ${report.serverBanner}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            if (report.detail.isNotBlank()) {
                                Text(
                                    text = report.detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            if (state.cloudOrphans.isNotEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().testTag("cloud_orphans_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Cloud orphans (${state.cloudOrphans.size})",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSurface
                                )
                                IconButton(onClick = onClearCloudOrphans) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Close orphan cleaner")
                                }
                            }
                            state.cloudOrphans.take(8).forEach { orphan ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = orphan.remoteRef,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = orphan.reason,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    IconButton(
                                        onClick = { pendingDeleteOrphan = orphan },
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete ${orphan.remoteRef}", tint = vault.danger)
                                    }
                                }
                            }
                            Button(
                                onClick = {
                                    val destId = state.orphanScanDestId.ifBlank { state.cloudOrphans.first().destId }
                                    onDeleteCloudOrphans(destId, state.cloudOrphans)
                                },
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth().testTag("cloud_clean_all_orphans_btn")
                            ) {
                                Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Clean all ${state.cloudOrphans.size} orphan(s)")
                            }
                        }
                    }
                }
            }

            // Remote Rclone / WebDAV / SAF Archives if browsed
            if (state.rcloneBackups.isNotEmpty()) {
                val activeDestLabel = state.destinations.firstOrNull { it.id == state.activeRcloneDestId }?.name
                    ?: state.activeRcloneDestId.ifBlank { "Cloud" }
                val filteredRemote = state.rcloneBackups.filter { entry ->
                    cloudBackupFilter.isBlank() ||
                        entry.packageName.contains(cloudBackupFilter, ignoreCase = true) ||
                        entry.rref.contains(cloudBackupFilter, ignoreCase = true)
                }
                item { SectionHeader(title = "Saved in $activeDestLabel (${filteredRemote.size})") }
                if (state.rcloneBackups.size > 4) {
                    item {
                        OutlinedTextField(
                            value = cloudBackupFilter,
                            onValueChange = { cloudBackupFilter = it },
                            placeholder = { Text("Filter remote backups...") },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = {
                                if (cloudBackupFilter.isNotEmpty()) {
                                    IconButton(onClick = { cloudBackupFilter = "" }) {
                                        Icon(Icons.Rounded.Clear, contentDescription = "Clear filter")
                                    }
                                }
                            },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
                item {
                    GroupedListCard {
                        filteredRemote.forEachIndexed { idx, entry ->
                            val cleanTitle = entry.packageName.ifBlank {
                                entry.rref.substringAfterLast('/')
                            }
                            GroupedListRow(
                                title = cleanTitle,
                                subtitle = entry.rref.substringAfterLast('/'),
                                icon = Icons.Rounded.CloudDownload,
                                iconTint = vault.tintCloud,
                                trailing = {
                                    val isDownloading = state.downloadingCloudRrefs.contains(entry.rref)
                                    val isRestoring = state.restoringCloudRrefs.contains(entry.rref)
                                    val isBusyItem = isDownloading || isRestoring
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (isBusyItem) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.padding(horizontal = 8.dp)
                                            ) {
                                                if (isExpressive) {
                                                    M3ExpressiveLoadingIndicator(size = 20.dp)
                                                } else {
                                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                                }
                                                Text(
                                                    text = if (isRestoring) "Restoring…" else "Downloading…",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = cs.primary
                                                )
                                            }
                                        } else {
                                            SwiftTonalPillButton(
                                                text = "Restore",
                                                tint = cs.onPrimary,
                                                containerColor = cs.primary,
                                                onClick = { onDownloadAndRestoreRclone(entry.destId, entry.rref, entry.packageName) }
                                            )
                                            IconButton(
                                                onClick = { onPullRcloneBackup(entry.destId, entry.rref) },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) {
                                                Icon(
                                                    Icons.Rounded.Download,
                                                    contentDescription = "Save copy to phone",
                                                    tint = cs.onSurfaceVariant
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = { pendingDeleteRcloneEntry = entry },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete remote backup", tint = vault.danger)
                                        }
                                    }
                                }
                            )
                            if (idx < filteredRemote.lastIndex) SubtleRowDivider()
                        }
                    }
                }
            }

            // Telegram Cloud Backups with direct 1-tap Restore
            if (state.telegram.loggedIn && state.telegramBackups.isNotEmpty()) {
                item { SectionHeader(title = "Saved in Telegram Cloud (${state.telegramBackups.size})") }
                item {
                    GroupedListCard {
                        state.telegramBackups.forEachIndexed { idx, tgEntry ->
                            val isBusy = state.downloadingCloudRrefs.contains(tgEntry.messageId) ||
                                state.restoringCloudRrefs.contains(tgEntry.messageId)
                            GroupedListRow(
                                title = tgEntry.name.ifBlank { tgEntry.subFolder },
                                subtitle = buildString {
                                    if (tgEntry.date.isNotBlank()) append(tgEntry.date)
                                    if (tgEntry.sizeBytes > 0L) {
                                        if (isNotEmpty()) append(" · ")
                                        append(RevFormatters.formatBytes(tgEntry.sizeBytes))
                                    }
                                }.ifBlank { "Telegram backup" },
                                icon = Icons.AutoMirrored.Rounded.Send,
                                iconTint = vault.tintCloud,
                                trailing = {
                                    if (isBusy) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                            Text("Restoring…", style = MaterialTheme.typography.labelMedium, color = cs.primary)
                                        }
                                    } else {
                                        SwiftTonalPillButton(
                                            text = "Restore",
                                            tint = cs.onPrimary,
                                            containerColor = cs.primary,
                                            onClick = { onDownloadAndRestoreTelegram(tgEntry) }
                                        )
                                    }
                                }
                            )
                            if (idx < state.telegramBackups.lastIndex) SubtleRowDivider()
                        }
                    }
                }
            }

            // Google Drive Companion Backups if browsed
            if (state.gdriveBackups.isNotEmpty()) {
                val activeGdriveLabel = state.destinations.firstOrNull { it.id == state.activeGdriveDestId }?.name
                    ?: "Google Drive"
                item { SectionHeader(title = "$activeGdriveLabel (${state.gdriveBackups.size})") }
                item {
                    GroupedListCard {
                        state.gdriveBackups.forEachIndexed { idx, entry ->
                            GroupedListRow(
                                title = entry.packageName,
                                subtitle = formatFriendlyTimestamp(entry.timestampVersion).ifBlank {
                                    entry.timestampVersion.ifBlank { entry.rref }
                                },
                                icon = Icons.Rounded.AddToDrive,
                                iconTint = vault.tintCloud,
                                trailing = {
                                    val isDownloading = state.downloadingCloudRrefs.contains(entry.rref)
                                    val isDownloaded = state.downloadedCloudRrefs.contains(entry.rref)
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (isDownloaded) {
                                            SwiftTonalPillButton(
                                                text = "Restore now",
                                                tint = cs.onPrimary,
                                                containerColor = cs.primary,
                                                onClick = onOpenRestoreApps
                                            )
                                        } else {
                                            TextButton(
                                                enabled = !isDownloading,
                                                onClick = { onPullGdriveBackup(entry) },
                                                modifier = Modifier.minimumInteractiveComponentSize()
                                            ) { Text(if (isDownloading) "Downloading…" else "Download") }
                                        }
                                        IconButton(
                                            onClick = { pendingDeleteGdriveEntry = entry },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete Drive backup", tint = vault.danger)
                                        }
                                    }
                                }
                            )
                            if (idx < state.gdriveBackups.lastIndex) SubtleRowDivider()
                        }
                    }
                }
            }

            if (state.rcloneRemotes.isNotEmpty()) {
                item { SectionHeader(title = "Linked Cloud Remotes (${state.rcloneRemotes.size})") }
                item {
                    GroupedListCard {
                        state.rcloneRemotes.forEachIndexed { idx, r ->
                            GroupedListRow(
                                title = r.name,
                                subtitle = "Backend: ${r.backend.uppercase()}",
                                icon = Icons.Rounded.Hub,
                                iconTint = vault.tintCloud,
                                trailing = {
                                    IconButton(
                                        onClick = { pendingDeleteRcloneRemote = r.name },
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove remote", tint = vault.danger)
                                    }
                                }
                            )
                            if (idx < state.rcloneRemotes.lastIndex) SubtleRowDivider()
                        }
                    }
                }
            }

            // Advanced CLI engines (rclone / restic) live cleanly under Settings -> Advanced settings.
        }
    }

    pendingDeleteOrphan?.let { orphan ->
        DestructiveConfirmDialog(
            title = "Delete orphaned file?",
            message = "${orphan.remoteRef} will be permanently removed from cloud storage.",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteCloudOrphans(orphan.destId, listOf(orphan))
                pendingDeleteOrphan = null
            },
            onDismiss = { pendingDeleteOrphan = null }
        )
    }

    CloudScreenDialogs(
        state = state,
        isRooted = isRooted,
        showProviderGallery = showProviderGallery,
        onDismissProviderGallery = { showProviderGallery = false },
        activeProviderSetup = activeProviderSetup,
        onSetActiveProviderSetup = { activeProviderSetup = it },
        editingDestination = editingDestination,
        onClearEditingDestination = { editingDestination = null },
        pendingDeleteDest = pendingDeleteDest,
        onClearPendingDeleteDest = { pendingDeleteDest = null },
        pendingDeleteRcloneEntry = pendingDeleteRcloneEntry,
        onClearPendingDeleteRcloneEntry = { pendingDeleteRcloneEntry = null },
        pendingDeleteGdriveEntry = pendingDeleteGdriveEntry,
        onClearPendingDeleteGdriveEntry = { pendingDeleteGdriveEntry = null },
        pendingDeleteRcloneRemote = pendingDeleteRcloneRemote,
        onClearPendingDeleteRcloneRemote = { pendingDeleteRcloneRemote = null },
        onLaunchSafCloud = { name ->
            pendingLocalFolderDestName = name
        },
        onOpenTelegram = onOpenTelegram,
        onAddDestination = onAddDestination,
        onDeleteDestination = onDeleteDestination,
        onAddRcloneRemote = onAddRcloneRemote,
        onDeleteRcloneRemote = onDeleteRcloneRemote,
        onStartOAuth = onStartOAuth,
        onPollOAuth = onPollOAuth,
        onCancelOAuth = onCancelOAuth,
        onFetchCloudBinaries = onFetchCloudBinaries,
        onInstallGdriveCompanion = onInstallGdriveCompanion,
        onDeleteRcloneBackup = onDeleteRcloneBackup,
        onDeleteGdriveBackup = onDeleteGdriveBackup
    )

    pendingLocalFolderDestName?.let { labelPrefix ->
        RevNativeFolderPickerDialog(
            title = "Select Backup Folder",
            confirmLabel = "Use this folder",
            volumes = volumes,
            currentPath = currentBrowsePath,
            parentPath = parentBrowsePath,
            entries = directoryEntries,
            onBrowse = onBrowseDirectory,
            onCreateDir = onCreateDirectory,
            onConfirm = { pickedPath ->
                val folderName = pickedPath.trimEnd('/').substringAfterLast('/').ifBlank { "Folder" }
                val destName = if (labelPrefix.isNotBlank()) "$labelPrefix ($folderName)" else "Folder ($folderName)"
                onAddDestination(
                    DestinationConfig(
                        id = "folder_${System.currentTimeMillis()}",
                        name = destName,
                        type = "local",
                        pathOrRemote = pickedPath
                    ),
                    ""
                )
                pendingLocalFolderDestName = null
            },
            onDismiss = { pendingLocalFolderDestName = null }
        )
    }
}
