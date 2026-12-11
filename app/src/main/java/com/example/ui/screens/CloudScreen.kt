package com.example.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.example.data.engine.LocalNativeEngine
import com.example.data.model.*
import com.example.ui.components.*
import com.example.ui.theme.LocalVaultColors
import com.example.ui.viewmodel.CloudUiState

private enum class CloudProviderFlow {
    GDRIVE,
    TELEGRAM,
    SAF_FOLDER,
    WEBDAV,
    NEXTCLOUD,
    RCLONE_OAUTH,
    RCLONE_CREDS,
    S3_COMPAT,
    SERVER_NAS,
    RESTIC,
    CUSTOM_RCLONE
}

private data class CloudProviderOption(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val flow: CloudProviderFlow,
    val backendKey: String,
    val requiresRoot: Boolean = false,
    val badge: String = ""
)

private val popularCloudProviders = listOf(
    CloudProviderOption("gdrive", "Google Drive", "1-tap Companion, Browser OAuth, or Folder", Icons.Rounded.AddToDrive, CloudProviderFlow.GDRIVE, "drive", requiresRoot = false, badge = "Popular"),
    CloudProviderOption("dropbox", "Dropbox", "Sign in via browser (rclone)", Icons.Rounded.CloudQueue, CloudProviderFlow.RCLONE_OAUTH, "dropbox", requiresRoot = true),
    CloudProviderOption("onedrive", "Microsoft OneDrive", "Personal or Business via browser", Icons.Rounded.Cloud, CloudProviderFlow.RCLONE_OAUTH, "onedrive", requiresRoot = true),
    CloudProviderOption("mega", "MEGA", "End-to-end encrypted cloud storage", Icons.Rounded.CloudCircle, CloudProviderFlow.RCLONE_CREDS, "mega", requiresRoot = true),
    CloudProviderOption("pcloud", "pCloud", "Sign in via browser (rclone)", Icons.Rounded.CloudSync, CloudProviderFlow.RCLONE_OAUTH, "pcloud", requiresRoot = true),
    CloudProviderOption("box", "Box", "Sign in via browser (rclone)", Icons.Rounded.Inventory2, CloudProviderFlow.RCLONE_OAUTH, "box", requiresRoot = true),
    CloudProviderOption("protondrive", "Proton Drive", "Privacy-first encrypted cloud", Icons.Rounded.Shield, CloudProviderFlow.RCLONE_CREDS, "protondrive", requiresRoot = true),
    CloudProviderOption("yandex", "Yandex Disk", "Sign in via browser (rclone)", Icons.Rounded.CloudDone, CloudProviderFlow.RCLONE_OAUTH, "yandex", requiresRoot = true)
)

private val privateCloudProviders = listOf(
    CloudProviderOption("telegram", "Telegram Cloud", "Private channel backups (MTProto)", Icons.AutoMirrored.Rounded.Send, CloudProviderFlow.TELEGRAM, "telegram", requiresRoot = true, badge = "Unlimited"),
    CloudProviderOption("nextcloud", "Nextcloud / OwnCloud", "Self-hosted cloud · Works root & non-root", Icons.Rounded.Language, CloudProviderFlow.NEXTCLOUD, "webdav", requiresRoot = false, badge = "No root"),
    CloudProviderOption("webdav", "WebDAV Server", "Koofr, Hetzner Storage Box, custom DAV", Icons.Rounded.Public, CloudProviderFlow.WEBDAV, "webdav", requiresRoot = false, badge = "No root"),
    CloudProviderOption("saf", "Cloud Folder (Files)", "Drive, OneDrive, Syncthing or USB OTG", Icons.Rounded.FolderShared, CloudProviderFlow.SAF_FOLDER, "saf", requiresRoot = false, badge = "No root")
)

private val proNasProviders = listOf(
    CloudProviderOption("sftp", "SFTP / SSH Server", "Home server, VPS, or Linux box", Icons.Rounded.Dns, CloudProviderFlow.SERVER_NAS, "sftp", requiresRoot = true),
    CloudProviderOption("smb", "SMB / Windows & NAS", "Synology, TrueNAS, router USB share", Icons.Rounded.Router, CloudProviderFlow.SERVER_NAS, "smb", requiresRoot = true),
    CloudProviderOption("s3", "Amazon S3", "AWS S3 or S3-compatible bucket", Icons.Rounded.Storage, CloudProviderFlow.S3_COMPAT, "s3", requiresRoot = true),
    CloudProviderOption("r2", "Cloudflare R2", "Zero-egress S3 object storage", Icons.Rounded.CloudUpload, CloudProviderFlow.S3_COMPAT, "s3", requiresRoot = true),
    CloudProviderOption("b2", "Backblaze B2", "Low-cost archive object storage", Icons.Rounded.Archive, CloudProviderFlow.S3_COMPAT, "b2", requiresRoot = true),
    CloudProviderOption("restic", "Restic Encrypted Repo", "Deduplicated incremental snapshots", Icons.Rounded.EnhancedEncryption, CloudProviderFlow.RESTIC, "restic", requiresRoot = true, badge = "Delta"),
    CloudProviderOption("ftp", "FTP / FTPS Server", "Standard FTP file server", Icons.Rounded.SwapHoriz, CloudProviderFlow.SERVER_NAS, "ftp", requiresRoot = true),
    CloudProviderOption("rsync", "Rsync over SSH", "Fast 1:1 mirror delta sync", Icons.Rounded.SyncAlt, CloudProviderFlow.SERVER_NAS, "rsync", requiresRoot = true),
    CloudProviderOption("custom_rclone", "Other rclone (70+)", "Any rclone backend name & config", Icons.Rounded.Hub, CloudProviderFlow.CUSTOM_RCLONE, "drive", requiresRoot = true)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudScreen(
    state: CloudUiState,
    isRooted: Boolean,
    onAddDestination: (DestinationConfig, String) -> Unit,
    onAddSafCloudDestination: (String, Uri) -> Unit = { _, _ -> },
    onTestDestination: (String) -> Unit,
    onDeleteDestination: (String) -> Unit,
    onAddRcloneRemote: (String, String, Map<String, String>) -> Unit,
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
    autoCloudUpload: Boolean = false,
    autoCloudWifiOnly: Boolean = true,
    onToggleAutoCloudUpload: (Boolean) -> Unit = {},
    onToggleAutoCloudWifiOnly: (Boolean) -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    var showProviderGallery by remember { mutableStateOf(false) }
    var activeProviderSetup by remember { mutableStateOf<CloudProviderOption?>(null) }
    var editingDestination by remember { mutableStateOf<DestinationConfig?>(null) }
    var pendingDeleteDest by remember { mutableStateOf<DestinationConfig?>(null) }
    var pendingDeleteRcloneEntry by remember { mutableStateOf<RcloneBackupEntry?>(null) }
    var pendingDeleteGdriveEntry by remember { mutableStateOf<GdriveBackupEntry?>(null) }
    var pendingDeleteRcloneRemote by remember { mutableStateOf<String?>(null) }
    var cloudBackupFilter by remember { mutableStateOf("") }
    var pendingSafCloudName by remember { mutableStateOf("") }
    var selectedEmptyServiceId by remember { mutableStateOf("gdrive") }

    val safCloudLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            onAddSafCloudDestination(pendingSafCloudName, uri)
            pendingSafCloudName = ""
        }
    }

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
                        text = if (hasAnyCloud) "Cloud" else "Select a cloud service",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                    Text(
                        text = if (hasAnyCloud) "Keep an off-device copy of your backups"
                        else "Tap any service to connect an off-device backup vault",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (hasAnyCloud) {
                    Spacer(Modifier.width(8.dp))
                    SwiftTonalPillButton(
                        text = "Add",
                        icon = Icons.Rounded.Add,
                        onClick = { showProviderGallery = true },
                        modifier = Modifier.testTag("cloud_add_button")
                    )
                }
            }
        }

        if (!hasAnyCloud) {
            // Stitch revbackup_select_cloud_service Expandable Segmented Stack
            item {
                val featuredServices = remember {
                    val map = (popularCloudProviders + privateCloudProviders).associateBy { it.id }
                    listOfNotNull(
                        map["gdrive"],
                        map["onedrive"],
                        map["dropbox"],
                        map["mega"],
                        map["nextcloud"],
                        map["webdav"],
                        map["saf"],
                        map["telegram"]
                    )
                }
                val totalRows = featuredServices.size + 1

                fun launchProvider(opt: CloudProviderOption) {
                    when (opt.flow) {
                        CloudProviderFlow.SAF_FOLDER -> {
                            pendingSafCloudName = ""
                            safCloudLauncher.launch(null)
                        }
                        CloudProviderFlow.TELEGRAM -> onOpenTelegram()
                        else -> activeProviderSetup = opt
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    featuredServices.forEachIndexed { idx, opt ->
                        val pos = groupPositionFor(idx, totalRows)
                        val shape = connectedGroupShape(pos)
                        val selected = selectedEmptyServiceId == opt.id
                        val needsRootBadge = opt.requiresRoot && !isRooted

                        Surface(
                            onClick = { selectedEmptyServiceId = opt.id },
                            shape = shape,
                            color = if (selected) cs.secondaryContainer else cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(48.dp)
                                            .clip(CircleShape)
                                            .background(if (selected) cs.surface else cs.surfaceContainerHigh),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = opt.icon,
                                            contentDescription = null,
                                            tint = if (selected) cs.primary else if (needsRootBadge) cs.onSurfaceVariant else cs.primary,
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = opt.title,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (selected) cs.onSecondaryContainer else cs.onSurface
                                        )
                                        if (selected) {
                                            Text(
                                                text = opt.subtitle,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSecondaryContainer.copy(alpha = 0.8f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (needsRootBadge) {
                                        StatusPill(
                                            text = "Root",
                                            color = vault.onWarningContainer,
                                            containerColor = vault.warningContainer
                                        )
                                    } else if (opt.badge.isNotBlank()) {
                                        StatusPill(
                                            text = opt.badge,
                                            color = vault.onVerifiedContainer,
                                            containerColor = vault.verifiedContainer
                                        )
                                    }
                                }

                                if (selected) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End
                                    ) {
                                        Button(
                                            onClick = { launchProvider(opt) },
                                            shape = CircleShape,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = cs.primary,
                                                contentColor = cs.onPrimary
                                            ),
                                            modifier = Modifier
                                                .height(42.dp)
                                                .testTag(if (opt.id == "gdrive") "cloud_empty_add_cta" else "cloud_connect_${opt.id}")
                                        ) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            Text("Connect service", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Bottom segment: Open full 70+ providers gallery
                    Surface(
                        onClick = { showProviderGallery = true },
                        shape = connectedGroupShape(ConnectedGroupPosition.BOTTOM),
                        color = cs.surfaceContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("cloud_more_providers_button")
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
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(cs.surfaceContainerHigh),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Hub,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "More providers (S3, NAS, rclone 70+)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "pCloud, Box, Proton Drive, SMB, SFTP, Restic & more",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Show compact Cloud Engines card if rooted and rclone/restic/companion aren't installed yet
            if (isRooted && (!state.binaryStatus.rcloneAvailable || !state.binaryStatus.resticAvailable)) {
                item {
                    CloudEnginesCard(
                        status = state.binaryStatus,
                        onFetchCloudBinaries = onFetchCloudBinaries,
                        onInstallGdriveCompanion = onInstallGdriveCompanion
                    )
                }
            }
        } else {
            // POPULATED STATE
            if (primaryCloud != null) {
                item {
                    val totalSyncedEntries = state.rcloneBackups.size + state.gdriveBackups.size + state.telegramBackups.size
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cs.surfaceContainerLow,
                        border = BorderStroke(0.75.dp, cs.outlineVariant.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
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
                                    Box(
                                        modifier = Modifier
                                            .size(44.dp)
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(cs.primary.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = destinationIcon(primaryCloud.type),
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = primaryCloud.name,
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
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
                                    onClick = {
                                        val isGdrive = primaryCloud.type in listOf("gdrive", "drive")
                                        if (isGdrive && state.binaryStatus.companionInstalled) {
                                            onListGdriveBackups(primaryCloud.id)
                                        } else if (primaryCloud.type in listOf("rclone", "gdrive", "drive", "s3", "webdav", "saf")) {
                                            onListRcloneBackups(primaryCloud.id)
                                        } else {
                                            onTestDestination(primaryCloud.id)
                                        }
                                    },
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
                                        Text(
                                            text = dest.name,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${destinationFriendlyType(dest.type)} · ${dest.pathOrRemote.ifBlank { dest.host }}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (dest.lastTestStatus.isNotBlank()) {
                                            Text(
                                                text = dest.lastTestStatus,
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
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(
                                            onClick = { onPullRcloneBackup(entry.destId, entry.rref) },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) { Text("Download") }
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
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(
                                            onClick = { onPullGdriveBackup(entry) },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) { Text("Download") }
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

            // Cloud Engines Status Card (Rooted)
            if (isRooted) {
                item {
                    CloudEnginesCard(
                        status = state.binaryStatus,
                        onFetchCloudBinaries = onFetchCloudBinaries,
                        onInstallGdriveCompanion = onInstallGdriveCompanion
                    )
                }
            }
        }
    }

    // Categorized Provider Gallery Bottom Sheet
    if (showProviderGallery) {
        CloudProviderGallerySheet(
            isRooted = isRooted,
            binaryStatus = state.binaryStatus,
            onFetchCloudBinaries = onFetchCloudBinaries,
            onSelectProvider = { option ->
                showProviderGallery = false
                when (option.flow) {
                    CloudProviderFlow.SAF_FOLDER -> {
                        pendingSafCloudName = ""
                        safCloudLauncher.launch(null)
                    }
                    CloudProviderFlow.TELEGRAM -> onOpenTelegram()
                    else -> activeProviderSetup = option
                }
            },
            onDismiss = { showProviderGallery = false }
        )
    }

    // Provider-Specific Setup Sheets
    activeProviderSetup?.let { option ->
        when (option.flow) {
            CloudProviderFlow.GDRIVE -> GoogleDriveSetupSheet(
                isRooted = isRooted,
                binaryStatus = state.binaryStatus,
                onInstallCompanion = onInstallGdriveCompanion,
                onAddCompanionDest = { folderName ->
                    onAddDestination(
                        DestinationConfig(
                            id = "gdrive_main",
                            name = "Google Drive",
                            type = "gdrive",
                            pathOrRemote = folderName.ifBlank { "RevBackup" }
                        ),
                        ""
                    )
                    activeProviderSetup = null
                },
                onUseRcloneOAuth = {
                    activeProviderSetup = option.copy(flow = CloudProviderFlow.RCLONE_OAUTH, backendKey = "drive")
                },
                onUseSafFolder = {
                    activeProviderSetup = null
                    pendingSafCloudName = "Google Drive Folder"
                    safCloudLauncher.launch(null)
                },
                onDismiss = { activeProviderSetup = null }
            )

            CloudProviderFlow.RCLONE_OAUTH,
            CloudProviderFlow.RCLONE_CREDS,
            CloudProviderFlow.S3_COMPAT,
            CloudProviderFlow.CUSTOM_RCLONE -> RcloneProviderSetupSheet(
                option = option,
                isRooted = isRooted,
                rcloneAvailable = state.binaryStatus.rcloneAvailable,
                oauthPendingUrl = state.oauthPendingUrl,
                oauthToken = state.oauthTokenResult,
                onFetchCloudBinaries = onFetchCloudBinaries,
                onStartOAuth = onStartOAuth,
                onPollOAuth = onPollOAuth,
                onCancelOAuth = onCancelOAuth,
                onConnect = { remoteName, backend, params ->
                    onAddRcloneRemote(remoteName, backend, params)
                    activeProviderSetup = null
                },
                onDismiss = { activeProviderSetup = null }
            )

            CloudProviderFlow.WEBDAV,
            CloudProviderFlow.NEXTCLOUD,
            CloudProviderFlow.SERVER_NAS,
            CloudProviderFlow.RESTIC -> ServerDestinationSetupSheet(
                option = option,
                isRooted = isRooted,
                resticAvailable = state.binaryStatus.resticAvailable,
                onFetchCloudBinaries = onFetchCloudBinaries,
                onSave = { dest, pass ->
                    onAddDestination(dest, pass)
                    activeProviderSetup = null
                },
                onDismiss = { activeProviderSetup = null }
            )

            else -> {
                activeProviderSetup = null
            }
        }
    }

    editingDestination?.let { existing ->
        val flow = when (existing.type.lowercase()) {
            "webdav" -> CloudProviderFlow.WEBDAV
            "restic" -> CloudProviderFlow.RESTIC
            else -> CloudProviderFlow.SERVER_NAS
        }
        val option = CloudProviderOption(
            id = existing.id,
            title = existing.name,
            subtitle = "Update server connection details",
            icon = destinationIcon(existing.type),
            flow = flow,
            backendKey = existing.type.lowercase()
        )
        ServerDestinationSetupSheet(
            option = option,
            existingDest = existing,
            isRooted = isRooted,
            resticAvailable = state.binaryStatus.resticAvailable,
            onFetchCloudBinaries = onFetchCloudBinaries,
            onSave = { updated, pass ->
                onAddDestination(updated, pass)
                editingDestination = null
            },
            onDismiss = { editingDestination = null }
        )
    }

    pendingDeleteDest?.let { dest ->
        DestructiveConfirmDialog(
            title = "Remove Storage?",
            message = "Remove '${dest.name}' from RevBackup? Remote files are not deleted.",
            confirmLabel = "Remove",
            onConfirm = { onDeleteDestination(dest.id); pendingDeleteDest = null },
            onDismiss = { pendingDeleteDest = null }
        )
    }

    pendingDeleteRcloneEntry?.let { entry ->
        DestructiveConfirmDialog(
            title = "Delete Cloud Backup?",
            message = "Permanently delete '${entry.packageName.ifBlank { entry.rref }}' from your cloud storage?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteRcloneBackup(entry.destId, entry.rref)
                pendingDeleteRcloneEntry = null
            },
            onDismiss = { pendingDeleteRcloneEntry = null }
        )
    }

    pendingDeleteGdriveEntry?.let { entry ->
        DestructiveConfirmDialog(
            title = "Delete Google Drive Backup?",
            message = "Permanently delete '${entry.packageName}' from Google Drive?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteGdriveBackup(entry)
                pendingDeleteGdriveEntry = null
            },
            onDismiss = { pendingDeleteGdriveEntry = null }
        )
    }

    pendingDeleteRcloneRemote?.let { remoteName ->
        DestructiveConfirmDialog(
            title = "Remove Cloud Remote?",
            message = "Unlink rclone remote '$remoteName' from RevBackup? Remote files are not deleted.",
            confirmLabel = "Remove",
            onConfirm = {
                onDeleteRcloneRemote(remoteName)
                pendingDeleteRcloneRemote = null
            },
            onDismiss = { pendingDeleteRcloneRemote = null }
        )
    }
}

private fun destinationIcon(type: String): ImageVector = when (type.lowercase()) {
    "gdrive", "drive" -> Icons.Rounded.AddToDrive
    "telegram" -> Icons.AutoMirrored.Rounded.Send
    "saf" -> Icons.Rounded.FolderShared
    "webdav" -> Icons.Rounded.Language
    "sftp", "scp", "rsync" -> Icons.Rounded.Dns
    "smb" -> Icons.Rounded.Router
    "restic" -> Icons.Rounded.EnhancedEncryption
    "s3", "b2", "r2" -> Icons.Rounded.Storage
    else -> Icons.Rounded.CloudQueue
}

private fun destinationFriendlyType(type: String): String = when (type.lowercase()) {
    "gdrive", "drive" -> "Google Drive"
    "saf" -> "Cloud Folder"
    "webdav" -> "WebDAV"
    "rclone" -> "Cloud Sync"
    "restic" -> "Encrypted Repo"
    "sftp" -> "SFTP / SSH"
    "smb" -> "NAS / SMB"
    "telegram" -> "Telegram Cloud"
    else -> type.uppercase()
}

@Composable
private fun CloudEnginesCard(
    status: CloudBinaryStatus,
    onFetchCloudBinaries: () -> Unit,
    onInstallGdriveCompanion: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val needsFetch = !status.rcloneAvailable || !status.resticAvailable

    VaultCard(
        containerColor = cs.surfaceContainer,
        shape = RoundedCornerShape(22.dp),
        contentPadding = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Cloud sync engines",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = if (needsFetch) "Download rclone & restic to unlock 70+ clouds & encrypted snapshots"
                        else "All VD-Backup cloud transfer engines are ready",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    StatusPill(
                        text = if (status.rcloneAvailable) "rclone ready" else "rclone missing",
                        icon = if (status.rcloneAvailable) Icons.Rounded.CheckCircle else Icons.Rounded.Download,
                        color = if (status.rcloneAvailable) vault.onVerifiedContainer else vault.onWarningContainer,
                        containerColor = if (status.rcloneAvailable) vault.verifiedContainer else vault.warningContainer
                    )
                }
                item {
                    StatusPill(
                        text = if (status.resticAvailable) "restic ready" else "restic missing",
                        icon = if (status.resticAvailable) Icons.Rounded.CheckCircle else Icons.Rounded.Download,
                        color = if (status.resticAvailable) vault.onVerifiedContainer else vault.onWarningContainer,
                        containerColor = if (status.resticAvailable) vault.verifiedContainer else vault.warningContainer
                    )
                }
                item {
                    StatusPill(
                        text = if (status.companionInstalled) "Drive Companion" else "Drive Companion off",
                        icon = if (status.companionInstalled) Icons.Rounded.AddToDrive else Icons.Rounded.CloudOff,
                        color = if (status.companionInstalled) vault.onVerifiedContainer else cs.onSurfaceVariant,
                        containerColor = if (status.companionInstalled) vault.verifiedContainer else cs.surfaceContainerHighest
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (needsFetch) {
                    Button(
                        onClick = onFetchCloudBinaries,
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .testTag("cloud_fetch_binaries_button")
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Install rclone & restic", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!status.companionInstalled && status.companionBundled) {
                    FilledTonalButton(
                        onClick = onInstallGdriveCompanion,
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(42.dp)
                            .testTag("cloud_install_companion_button")
                    ) {
                        Icon(Icons.Rounded.AddToDrive, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Install Drive Companion", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CloudProviderGallerySheet(
    isRooted: Boolean,
    binaryStatus: CloudBinaryStatus,
    onFetchCloudBinaries: () -> Unit,
    onSelectProvider: (CloudProviderOption) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var search by remember { mutableStateOf("") }

    fun filterList(list: List<CloudProviderOption>): List<CloudProviderOption> {
        if (search.isBlank()) return list
        return list.filter {
            it.title.contains(search, ignoreCase = true) ||
                it.subtitle.contains(search, ignoreCase = true) ||
                it.backendKey.contains(search, ignoreCase = true)
        }
    }

    val popular = remember(search) { filterList(popularCloudProviders) }
    val priv = remember(search) { filterList(privateCloudProviders) }
    val pro = remember(search) { filterList(proNasProviders) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Connect cloud storage",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Choose any cloud service, private server, or encrypted repo",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search Google Drive, Dropbox, S3, NAS…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (search.isNotBlank()) {
                            IconButton(onClick = { search = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (isRooted && !binaryStatus.rcloneAvailable) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = vault.warningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Cloud engine not downloaded yet",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = vault.onWarningContainer
                                )
                                Text(
                                    text = "Install rclone & restic once for Dropbox, OneDrive, S3 & more.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = vault.onWarningContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                onClick = onFetchCloudBinaries,
                                shape = CircleShape,
                                color = vault.onWarningContainer
                            ) {
                                Text(
                                    text = "Install",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = vault.warningContainer,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (priv.isNotEmpty() && !isRooted) {
                item {
                    ProviderGallerySection(
                        title = "Works without root",
                        items = priv.filter { !it.requiresRoot },
                        isRooted = false,
                        onSelect = onSelectProvider
                    )
                }
            }

            if (popular.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Popular cloud drives",
                        items = popular,
                        isRooted = isRooted,
                        onSelect = onSelectProvider
                    )
                }
            }

            if (priv.isNotEmpty()) {
                val list = if (isRooted) priv else priv.filter { it.requiresRoot }
                if (list.isNotEmpty()) {
                    item {
                        ProviderGallerySection(
                            title = "Private & self-hosted",
                            items = list,
                            isRooted = isRooted,
                            onSelect = onSelectProvider
                        )
                    }
                }
            }

            if (pro.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Home NAS, S3 buckets & pro storage",
                        items = pro,
                        isRooted = isRooted,
                        onSelect = onSelectProvider
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderGallerySection(
    title: String,
    items: List<CloudProviderOption>,
    isRooted: Boolean,
    onSelect: (CloudProviderOption) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items.forEachIndexed { idx, opt ->
                val pos = when {
                    items.size == 1 -> ConnectedGroupPosition.SINGLE
                    idx == 0 -> ConnectedGroupPosition.TOP
                    idx == items.lastIndex -> ConnectedGroupPosition.BOTTOM
                    else -> ConnectedGroupPosition.MIDDLE
                }
                val needsRootBadge = opt.requiresRoot && !isRooted
                ConnectedGroupItem(
                    title = opt.title,
                    subtitle = opt.subtitle,
                    icon = opt.icon,
                    iconBg = if (needsRootBadge) cs.surfaceContainerHighest else cs.primaryContainer,
                    iconTint = if (needsRootBadge) cs.onSurfaceVariant else cs.onPrimaryContainer,
                    position = pos,
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (needsRootBadge) {
                                StatusPill(
                                    text = "Root",
                                    color = vault.onWarningContainer,
                                    containerColor = vault.warningContainer
                                )
                            } else if (opt.badge.isNotBlank()) {
                                StatusPill(
                                    text = opt.badge,
                                    color = vault.onVerifiedContainer,
                                    containerColor = vault.verifiedContainer
                                )
                            }
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    },
                    onClick = { onSelect(opt) }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GoogleDriveSetupSheet(
    isRooted: Boolean,
    binaryStatus: CloudBinaryStatus,
    onInstallCompanion: () -> Unit,
    onAddCompanionDest: (String) -> Unit,
    onUseRcloneOAuth: () -> Unit,
    onUseSafFolder: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var folderName by remember { mutableStateOf("RevBackup") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                ExpressiveIconBadge(
                    icon = Icons.Rounded.AddToDrive,
                    shape = ExpressiveBadgeShape.SQUIRCLE,
                    containerColor = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    size = 46.dp,
                    iconSize = 22.dp
                )
                Column {
                    Text("Connect Google Drive", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                    Text("Pick the easiest way to connect your Drive", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                }
            }

            if (isRooted) {
                // Option 1: Native Drive Companion
                VaultCard(
                    containerColor = cs.surfaceContainer,
                    shape = RoundedCornerShape(22.dp),
                    contentPadding = PaddingValues(16.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Google Drive Companion", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
                            StatusPill(
                                text = if (binaryStatus.companionInstalled) "Installed" else "Recommended",
                                color = vault.onVerifiedContainer,
                                containerColor = vault.verifiedContainer
                            )
                        }
                        Text(
                            text = "Uses your phone's built-in Google account with zero OAuth setup.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = folderName,
                            onValueChange = { folderName = it },
                            label = { Text("Drive folder name") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (binaryStatus.companionInstalled) {
                            Button(
                                onClick = { onAddCompanionDest(folderName.trim()) },
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                            ) {
                                Text("Link Google Drive", fontWeight = FontWeight.SemiBold)
                            }
                        } else if (binaryStatus.companionBundled) {
                            Button(
                                onClick = onInstallCompanion,
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                            ) {
                                Icon(Icons.Rounded.InstallMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Install Drive Companion (1 tap)", fontWeight = FontWeight.SemiBold)
                            }
                        } else {
                            FilledTonalButton(
                                onClick = { onAddCompanionDest(folderName.trim()) },
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(46.dp)
                            ) {
                                Text("Save Google Drive destination")
                            }
                        }
                    }
                }

                // Option 2: rclone Browser Sign-In
                ConnectedGroupItem(
                    title = "Sign in via Browser (rclone)",
                    subtitle = "Full Google Drive sync via rclone OAuth",
                    icon = Icons.Rounded.OpenInBrowser,
                    iconBg = cs.secondaryContainer,
                    iconTint = cs.onSecondaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                    onClick = onUseRcloneOAuth
                )
            }

            // Option 3: Cloud Folder via Android Files (Zero-Root!)
            ConnectedGroupItem(
                title = "Pick a Google Drive Folder (No root)",
                subtitle = "Select your Google Drive folder in the Android Files picker",
                icon = Icons.Rounded.FolderShared,
                iconBg = vault.verifiedContainer,
                iconTint = vault.onVerifiedContainer,
                position = if (isRooted) ConnectedGroupPosition.BOTTOM else ConnectedGroupPosition.SINGLE,
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                onClick = onUseSafFolder
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RcloneProviderSetupSheet(
    option: CloudProviderOption,
    isRooted: Boolean,
    rcloneAvailable: Boolean,
    oauthPendingUrl: String,
    oauthToken: String,
    onFetchCloudBinaries: () -> Unit,
    onStartOAuth: (String) -> Unit,
    onPollOAuth: () -> Unit,
    onCancelOAuth: () -> Unit,
    onConnect: (String, String, Map<String, String>) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var accountName by remember(option) { mutableStateOf(option.title) }
    var backend by remember(option) { mutableStateOf(option.backendKey) }
    var emailOrKey by remember { mutableStateOf("") }
    var secretOrPass by remember { mutableStateOf("") }
    var endpoint by remember(option) {
        mutableStateOf(if (option.id == "r2") "https://<account_id>.r2.cloudflarestorage.com" else "")
    }
    var bucketOrFolder by remember { mutableStateOf("RevBackup") }
    var tokenInput by remember(oauthToken) { mutableStateOf(oauthToken) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 620.dp)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExpressiveIconBadge(
                        icon = option.icon,
                        shape = ExpressiveBadgeShape.SQUIRCLE,
                        containerColor = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        size = 46.dp,
                        iconSize = 22.dp
                    )
                    Column {
                        Text("Connect ${option.title}", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                        Text(option.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }

            if (!isRooted) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.Info,
                        title = "Root required for direct ${option.title} sync",
                        subtitle = "You can save this configuration now, or use Cloud Folder / Nextcloud / WebDAV without root.",
                        tint = vault.warning
                    )
                }
            } else if (!rcloneAvailable) {
                item {
                    VaultCard(containerColor = vault.warningContainer, contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Install rclone engine first",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = vault.onWarningContainer
                            )
                            Text(
                                text = "VD-Backup needs the rclone binary to sign in and upload to ${option.title}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = vault.onWarningContainer.copy(alpha = 0.85f)
                            )
                            Button(
                                onClick = onFetchCloudBinaries,
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Download & install rclone now")
                            }
                        }
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = accountName,
                    onValueChange = { accountName = it },
                    label = { Text("Account label") },
                    placeholder = { Text("e.g. My ${option.title}") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (option.flow == CloudProviderFlow.CUSTOM_RCLONE) {
                item {
                    OutlinedTextField(
                        value = backend,
                        onValueChange = { backend = it },
                        label = { Text("rclone backend type") },
                        placeholder = { Text("e.g. drive, dropbox, koofr, jottacloud, hidrive") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            when (option.flow) {
                CloudProviderFlow.RCLONE_OAUTH, CloudProviderFlow.CUSTOM_RCLONE -> {
                    item {
                        VaultCard(containerColor = cs.surfaceContainer, contentPadding = PaddingValues(14.dp)) {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Browser Sign-In", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold))
                                Text(
                                    text = if (tokenInput.isNotBlank()) "Signed in! Tap Connect below to finish."
                                    else "Tap below to sign in securely via your browser. RevBackup never sees your password.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (tokenInput.isNotBlank()) vault.verified else cs.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { onStartOAuth(backend.trim()) },
                                        enabled = isRooted && rcloneAvailable,
                                        shape = CircleShape,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Sign in")
                                    }
                                    if (oauthPendingUrl.isNotBlank()) {
                                        FilledTonalButton(
                                            onClick = onPollOAuth,
                                            shape = CircleShape,
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Verify sign-in") }
                                    }
                                }
                                if (oauthPendingUrl.isNotBlank()) {
                                    TextButton(
                                        onClick = onCancelOAuth,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("cancel_oauth_button")
                                    ) { Text("Cancel sign-in") }
                                }
                            }
                        }
                    }
                    item {
                        SecretTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = "OAuth token (auto-filled after sign-in)"
                        )
                    }
                }

                CloudProviderFlow.RCLONE_CREDS -> {
                    item {
                        OutlinedTextField(
                            value = emailOrKey,
                            onValueChange = { emailOrKey = it },
                            label = { Text("Email / Username") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        SecretTextField(
                            value = secretOrPass,
                            onValueChange = { secretOrPass = it },
                            label = "Password"
                        )
                    }
                }

                CloudProviderFlow.S3_COMPAT -> {
                    if (option.backendKey == "s3") {
                        item {
                            OutlinedTextField(
                                value = endpoint,
                                onValueChange = { endpoint = it },
                                label = { Text("Endpoint URL or Region") },
                                placeholder = { Text("e.g. s3.us-east-1.amazonaws.com") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    item {
                        OutlinedTextField(
                            value = bucketOrFolder,
                            onValueChange = { bucketOrFolder = it },
                            label = { Text("Bucket name") },
                            placeholder = { Text("my-revbackup-bucket") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        OutlinedTextField(
                            value = emailOrKey,
                            onValueChange = { emailOrKey = it },
                            label = { Text(if (option.backendKey == "b2") "Key ID (account)" else "Access Key ID") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        SecretTextField(
                            value = secretOrPass,
                            onValueChange = { secretOrPass = it },
                            label = if (option.backendKey == "b2") "Application Key" else "Secret Access Key"
                        )
                    }
                }

                else -> {}
            }

            item {
                Button(
                    onClick = {
                        val params = buildMap {
                            when (option.flow) {
                                CloudProviderFlow.RCLONE_OAUTH, CloudProviderFlow.CUSTOM_RCLONE -> {
                                    if (tokenInput.isNotBlank()) put("token", tokenInput.trim())
                                }
                                CloudProviderFlow.RCLONE_CREDS -> {
                                    if (emailOrKey.isNotBlank()) put("user", emailOrKey.trim())
                                    if (secretOrPass.isNotBlank()) put("pass", secretOrPass)
                                }
                                CloudProviderFlow.S3_COMPAT -> {
                                    if (option.backendKey == "b2") {
                                        if (emailOrKey.isNotBlank()) put("account", emailOrKey.trim())
                                        if (secretOrPass.isNotBlank()) put("key", secretOrPass)
                                    } else {
                                        put("provider", if (option.id == "r2") "Cloudflare" else "AWS")
                                        if (endpoint.isNotBlank()) put("endpoint", endpoint.trim())
                                        if (emailOrKey.isNotBlank()) put("access_key_id", emailOrKey.trim())
                                        if (secretOrPass.isNotBlank()) put("secret_access_key", secretOrPass)
                                    }
                                }
                                else -> {}
                            }
                        }
                        onConnect(accountName.trim().ifBlank { option.title }, backend.trim(), params)
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Connect ${option.title}", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ServerDestinationSetupSheet(
    option: CloudProviderOption,
    existingDest: DestinationConfig? = null,
    isRooted: Boolean,
    resticAvailable: Boolean,
    onFetchCloudBinaries: () -> Unit,
    onSave: (DestinationConfig, String) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val typeKey = existingDest?.type?.lowercase() ?: option.backendKey
    val isWebDav = option.flow in listOf(CloudProviderFlow.WEBDAV, CloudProviderFlow.NEXTCLOUD)
    val isRestic = option.flow == CloudProviderFlow.RESTIC

    var name by remember(option, existingDest) { mutableStateOf(existingDest?.name ?: option.title) }
    var host by remember(option, existingDest) { mutableStateOf(existingDest?.host.orEmpty()) }
    var port by remember(option, existingDest) {
        mutableStateOf(
            existingDest?.port?.takeIf { it > 0 }?.toString()
                ?: when (typeKey) {
                    "sftp", "rsync" -> "22"
                    "ftp" -> "21"
                    "smb" -> "445"
                    else -> ""
                }
        )
    }
    var path by remember(option, existingDest) {
        mutableStateOf(
            existingDest?.pathOrRemote ?: when {
                isRestic -> "sftp:user@192.168.1.10:/backups/restic"
                isWebDav -> "/RevBackup"
                else -> "/backups/revbackup"
            }
        )
    }
    var username by remember(existingDest) { mutableStateOf(existingDest?.username.orEmpty()) }
    var password by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    ExpressiveIconBadge(
                        icon = option.icon,
                        shape = ExpressiveBadgeShape.SQUIRCLE,
                        containerColor = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        size = 46.dp,
                        iconSize = 22.dp
                    )
                    Column {
                        Text(
                            text = if (existingDest != null) "Edit ${existingDest.name}" else "Connect ${option.title}",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(option.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }

            if (isRestic && isRooted && !resticAvailable) {
                item {
                    VaultCard(containerColor = vault.warningContainer, contentPadding = PaddingValues(14.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = "Install restic engine first",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = vault.onWarningContainer
                            )
                            Button(
                                onClick = onFetchCloudBinaries,
                                shape = CircleShape,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Download & install restic now")
                            }
                        }
                    }
                }
            }

            item {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Display name") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (!isRestic) {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host,
                            onValueChange = { host = it },
                            label = {
                                Text(
                                    when {
                                        option.flow == CloudProviderFlow.NEXTCLOUD -> "Nextcloud WebDAV URL"
                                        isWebDav -> "WebDAV Base URL"
                                        else -> "Server IP or Hostname"
                                    }
                                )
                            },
                            placeholder = {
                                Text(
                                    when {
                                        option.flow == CloudProviderFlow.NEXTCLOUD -> "https://cloud.domain.com/remote.php/dav/files/you"
                                        isWebDav -> "https://dav.example.com"
                                        else -> "192.168.1.10"
                                    }
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.weight(1f)
                        )
                        if (!isWebDav) {
                            OutlinedTextField(
                                value = port,
                                onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                                label = { Text("Port") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.width(88.dp)
                            )
                        }
                    }
                }
                item {
                    OutlinedTextField(
                        value = username,
                        onValueChange = { username = it },
                        label = { Text("Username") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text(if (isRestic) "Restic Repository URI" else "Remote folder path") },
                    placeholder = { Text(if (isRestic) "rclone:gdrive:restic-repo or /sdcard/restic" else "/RevBackup") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            item {
                SecretTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = if (isRestic) "Repository encryption password" else "Password / App password"
                )
            }

            item {
                Button(
                    enabled = (isRestic && path.isNotBlank()) || (!isRestic && host.isNotBlank()),
                    onClick = {
                        val slug = existingDest?.id ?: name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_").trim('_')
                            .ifBlank { "${typeKey}_${System.currentTimeMillis() % 1000}" }
                        onSave(
                            DestinationConfig(
                                id = slug,
                                name = name.trim().ifBlank { option.title },
                                type = typeKey,
                                pathOrRemote = path.trim(),
                                host = host.trim(),
                                port = port.toIntOrNull() ?: 0,
                                username = username.trim()
                            ),
                            password
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (existingDest != null) "Save changes" else "Save & connect", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/**
 * Full-screen Telegram MTProto Cloud Vault
 */
@Composable
fun TelegramCloudScreen(
    session: TelegramSessionState,
    backups: List<TelegramBackupEntry>,
    isRooted: Boolean,
    onBack: () -> Unit,
    onSendCode: (String) -> Unit,
    onSignIn: (String, String, String) -> Unit,
    onLogout: () -> Unit,
    onPull: (TelegramBackupEntry) -> Unit,
    onDelete: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val vault = LocalVaultColors.current
    var phone by remember { mutableStateOf(session.pendingPhone) }
    var code by remember { mutableStateOf("") }
    var twoFa by remember { mutableStateOf("") }
    var pendingDeleteTg by remember { mutableStateOf<TelegramBackupEntry?>(null) }

    BackHandler(onBack = onBack)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SubScreenTopBar(
                title = "Telegram Cloud",
                subtitle = "Private channel storage",
                onBack = onBack,
                actions = {
                    if (session.loggedIn) {
                        StatusPill(
                            text = "Linked",
                            color = vault.onVerifiedContainer,
                            containerColor = vault.verifiedContainer,
                            modifier = Modifier.padding(end = 12.dp)
                        )
                    } else if (!isRooted) {
                        StatusPill(
                            text = "Root",
                            color = vault.onWarningContainer,
                            containerColor = vault.warningContainer,
                            modifier = Modifier.padding(end = 12.dp)
                        )
                    }
                }
            )
        }
    ) { pad ->
        val tgNavBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = tgNavBottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (!isRooted && !session.loggedIn) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.Info,
                        title = "Root needed for Telegram Cloud",
                        subtitle = "Grant root via Magisk, KernelSU, or APatch to save and restore encrypted backups in a private Telegram channel.",
                        tint = vault.warning
                    )
                }
            }

            item {
                var codeRequested by remember(session.pendingPhone) {
                    mutableStateOf(session.pendingPhone.isNotBlank())
                }
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    if (!session.loggedIn) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatusPill(
                                text = if (!codeRequested) "Step 1 of 2 · Phone number" else "Step 2 of 2 · Enter code",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                containerColor = MaterialTheme.colorScheme.primaryContainer
                            )
                            Text(
                                text = if (!codeRequested) {
                                    "Enter your Telegram phone number. Telegram will send you a one-time login code."
                                } else {
                                    "Check your Telegram app for the login code and enter it below."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedTextField(
                                value = phone,
                                onValueChange = { phone = it },
                                label = { Text("Phone number (e.g. +1 555 019 4820)") },
                                shape = RoundedCornerShape(16.dp),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (!codeRequested) {
                                Button(
                                    onClick = {
                                        onSendCode(phone.trim())
                                        codeRequested = true
                                    },
                                    enabled = phone.trim().length >= 6,
                                    shape = CircleShape,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                ) {
                                    Text("Send login code", fontWeight = FontWeight.SemiBold)
                                }
                                TextButton(
                                    onClick = { codeRequested = true },
                                    modifier = Modifier.align(Alignment.CenterHorizontally)
                                ) {
                                    Text("Already have a code?")
                                }
                            } else {
                                OutlinedTextField(
                                    value = code,
                                    onValueChange = { code = it },
                                    label = { Text("Telegram login code") },
                                    shape = RoundedCornerShape(16.dp),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                SecretTextField(
                                    value = twoFa,
                                    onValueChange = { twoFa = it },
                                    label = "2FA password (only if enabled)"
                                )
                                ConnectedSplitButtons(
                                    leftText = "Resend code",
                                    leftIcon = Icons.Rounded.Refresh,
                                    onLeftClick = { onSendCode(phone.trim()) },
                                    rightText = "Connect channel",
                                    rightIcon = Icons.Rounded.Check,
                                    onRightClick = { onSignIn(phone.trim(), code.trim(), twoFa) },
                                    leftContainer = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    leftContent = MaterialTheme.colorScheme.onSurface,
                                    rightContainer = MaterialTheme.colorScheme.primary,
                                    rightContent = MaterialTheme.colorScheme.onPrimary,
                                    leftWeight = 0.85f,
                                    rightWeight = 1.25f,
                                    buttonHeight = 46.dp
                                )
                            }
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = session.userDisplay.ifBlank { "Telegram Account" },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = session.channelDisplay.ifBlank { "Private Backup Channel Linked" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(onClick = onLogout) {
                                Text("Log out", color = vault.danger)
                            }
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
                        text = "Saved in cloud",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Refresh",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable(onClick = onRefresh)
                    )
                }
            }

            if (backups.isEmpty()) {
                item {
                    VaultCard(contentPadding = PaddingValues(18.dp)) {
                        EmptyVaultState(
                            icon = Icons.AutoMirrored.Rounded.Send,
                            title = if (session.loggedIn) "No cloud backups yet" else "Connect your channel above",
                            subtitle = "Backups uploaded to your private Telegram channel will appear here for one-tap restore."
                        )
                    }
                }
            } else {
                items(backups, key = { it.messageId }) { entry ->
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${LocalNativeEngine.formatBytes(entry.sizeBytes)} · ${formatFriendlyTimestamp(entry.date).ifBlank { entry.date }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                SwiftTonalPillButton(
                                    text = "Download",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    onClick = { onPull(entry) }
                                )
                                IconButton(
                                    onClick = { pendingDeleteTg = entry },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = vault.danger)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDeleteTg?.let { tgEntry ->
        DestructiveConfirmDialog(
            title = "Delete Telegram Backup?",
            message = "Delete '${tgEntry.name}' from your private Telegram channel?",
            confirmLabel = "Delete",
            onConfirm = {
                onDelete(tgEntry.messageId)
                pendingDeleteTg = null
            },
            onDismiss = { pendingDeleteTg = null }
        )
    }
}
