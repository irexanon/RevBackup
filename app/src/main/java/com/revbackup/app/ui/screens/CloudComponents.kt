package com.revbackup.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors

internal enum class CloudProviderFlow {
    GDRIVE,
    TELEGRAM,
    LOCAL_FOLDER,
    WEBDAV,
    NEXTCLOUD,
    RCLONE_OAUTH,
    RCLONE_CREDS,
    S3_COMPAT,
    SERVER_NAS,
    RESTIC,
    CUSTOM_RCLONE
}

internal data class CloudProviderOption(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val flow: CloudProviderFlow,
    val backendKey: String,
    val requiresRoot: Boolean = false,
    val badge: String = ""
)

internal val privateCloudProviders = listOf(
    CloudProviderOption(
        id = "gdrive",
        title = "Google Drive / Synced Folder",
        subtitle = "Pick a Google Drive, OneDrive, or synced folder",
        icon = Icons.Rounded.AddToDrive,
        flow = CloudProviderFlow.GDRIVE,
        backendKey = "saf",
        requiresRoot = false,
        badge = "Built-in"
    ),
    CloudProviderOption(
        id = "nextcloud",
        title = "Nextcloud / OwnCloud",
        subtitle = "Direct encrypted sync to your private cloud",
        icon = Icons.Rounded.Language,
        flow = CloudProviderFlow.NEXTCLOUD,
        backendKey = "webdav",
        requiresRoot = false,
        badge = "Built-in"
    ),
    CloudProviderOption(
        id = "webdav",
        title = "WebDAV Server",
        subtitle = "Koofr, Hetzner Storage Box, Synology, or custom DAV",
        icon = Icons.Rounded.Public,
        flow = CloudProviderFlow.WEBDAV,
        backendKey = "webdav",
        requiresRoot = false,
        badge = "Built-in"
    ),
    CloudProviderOption(
        id = "telegram",
        title = "Telegram Cloud",
        subtitle = "Save encrypted backups to a private Telegram channel",
        icon = Icons.AutoMirrored.Rounded.Send,
        flow = CloudProviderFlow.TELEGRAM,
        backendKey = "telegram",
        requiresRoot = false,
        badge = "Built-in"
    ),
    CloudProviderOption(
        id = "local_folder",
        title = "SD Card / USB OTG / Syncthing",
        subtitle = "Back up directly to removable storage or a synced folder",
        icon = Icons.Rounded.FolderShared,
        flow = CloudProviderFlow.LOCAL_FOLDER,
        backendKey = "local",
        requiresRoot = false,
        badge = "Direct"
    )
)

internal val popularCloudProviders = listOf(
    CloudProviderOption("dropbox", "Dropbox", "Requires rclone CLI installed on device", Icons.Rounded.CloudQueue, CloudProviderFlow.RCLONE_OAUTH, "dropbox", requiresRoot = false),
    CloudProviderOption("onedrive", "Microsoft OneDrive", "Requires rclone CLI installed on device", Icons.Rounded.Cloud, CloudProviderFlow.RCLONE_OAUTH, "onedrive", requiresRoot = false),
    CloudProviderOption("mega", "MEGA", "Requires rclone CLI installed on device", Icons.Rounded.CloudCircle, CloudProviderFlow.RCLONE_CREDS, "mega", requiresRoot = false),
    CloudProviderOption("pcloud", "pCloud", "Tip: pCloud also works via WebDAV above", Icons.Rounded.CloudSync, CloudProviderFlow.RCLONE_OAUTH, "pcloud", requiresRoot = false),
    CloudProviderOption("box", "Box", "Requires rclone CLI installed on device", Icons.Rounded.Inventory2, CloudProviderFlow.RCLONE_OAUTH, "box", requiresRoot = false),
    CloudProviderOption("protondrive", "Proton Drive", "Requires rclone CLI installed on device", Icons.Rounded.Shield, CloudProviderFlow.RCLONE_CREDS, "protondrive", requiresRoot = false)
)

internal val proNasProviders = listOf(
    CloudProviderOption("sftp", "SFTP / SSH Server", "Home server, VPS, or Linux box", Icons.Rounded.Dns, CloudProviderFlow.SERVER_NAS, "sftp", requiresRoot = false),
    CloudProviderOption("smb", "SMB / Windows & NAS", "Synology, TrueNAS, or router USB share", Icons.Rounded.Router, CloudProviderFlow.SERVER_NAS, "smb", requiresRoot = false),
    CloudProviderOption("s3", "Amazon S3", "AWS S3 or S3-compatible bucket (rclone)", Icons.Rounded.Storage, CloudProviderFlow.S3_COMPAT, "s3", requiresRoot = false),
    CloudProviderOption("r2", "Cloudflare R2", "Zero-egress object storage (rclone)", Icons.Rounded.CloudUpload, CloudProviderFlow.S3_COMPAT, "s3", requiresRoot = false),
    CloudProviderOption("b2", "Backblaze B2", "Archive object storage (rclone)", Icons.Rounded.Archive, CloudProviderFlow.S3_COMPAT, "b2", requiresRoot = false),
    CloudProviderOption("ftp", "FTP / FTPS Server", "Standard FTP file server", Icons.Rounded.SwapHoriz, CloudProviderFlow.SERVER_NAS, "ftp", requiresRoot = false),
    CloudProviderOption("custom_rclone", "Custom rclone remote", "Any rclone backend name & config", Icons.Rounded.Hub, CloudProviderFlow.CUSTOM_RCLONE, "drive", requiresRoot = false)
)

@Composable
internal fun CloudEmptyStateStack(
    isRooted: Boolean,
    selectedEmptyServiceId: String,
    onSelectEmptyServiceId: (String) -> Unit,
    onLaunchProvider: (CloudProviderOption) -> Unit,
    onOpenGallery: () -> Unit
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val featuredServices = privateCloudProviders
    val totalRows = featuredServices.size + 1

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        featuredServices.forEachIndexed { idx, opt ->
            val pos = groupPositionFor(idx, totalRows)
            val shape = connectedGroupShape(pos)
            val selected = selectedEmptyServiceId == opt.id

            Surface(
                onClick = { onSelectEmptyServiceId(opt.id) },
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
                                .size(46.dp)
                                .clip(CircleShape)
                                .background(if (selected) cs.surface else cs.surfaceContainerHigh),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = opt.icon,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = opt.title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = opt.subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (selected) cs.onSecondaryContainer.copy(alpha = 0.8f) else cs.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (opt.badge.isNotBlank()) {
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
                                onClick = { onLaunchProvider(opt) },
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = cs.primary,
                                    contentColor = cs.onPrimary
                                ),
                                modifier = Modifier
                                    .height(44.dp)
                                    .testTag(if (opt.id == "gdrive") "cloud_empty_add_cta" else "cloud_connect_${opt.id}")
                            ) {
                                Icon(Icons.Rounded.AddLink, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Connect", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }

        // Bottom segment: NAS / Servers & Optional CLI providers
        Surface(
            onClick = { onOpenGallery() },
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
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(cs.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Dns,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "More servers & NAS",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                    Text(
                        text = "SFTP, SMB/NAS, S3, and optional rclone remotes",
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

internal fun destinationIcon(type: String): ImageVector = when (type.lowercase()) {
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

internal fun destinationFriendlyType(type: String): String = when (type.lowercase()) {
    "gdrive", "drive" -> "Google Drive"
    "saf" -> "Synced Folder"
    "webdav" -> "WebDAV"
    "rclone" -> "Cloud Sync"
    "restic" -> "Encrypted Repo"
    "sftp" -> "SFTP / SSH"
    "smb" -> "NAS / SMB"
    "telegram" -> "Telegram Cloud"
    else -> type.uppercase()
}

@Composable
internal fun CloudEnginesCard(
    status: CloudBinaryStatus,
    onFetchCloudBinaries: () -> Unit,
    onInstallGdriveCompanion: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current

    VaultCard(
        containerColor = cs.surfaceContainer,
        shape = RoundedCornerShape(22.dp),
        contentPadding = PaddingValues(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Cloud sync transports",
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                color = cs.onSurface
            )
            Text(
                text = "WebDAV, Nextcloud, Synced Folders, and Telegram Cloud are built into RevBackup and work with zero extra downloads.",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant
            )

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    StatusPill(
                        text = "WebDAV & Nextcloud ready",
                        icon = Icons.Rounded.CheckCircle,
                        color = vault.onVerifiedContainer,
                        containerColor = vault.verifiedContainer
                    )
                }
                item {
                    StatusPill(
                        text = "Telegram Bot API ready",
                        icon = Icons.Rounded.CheckCircle,
                        color = vault.onVerifiedContainer,
                        containerColor = vault.verifiedContainer
                    )
                }
                if (status.rcloneAvailable) {
                    item {
                        StatusPill(
                            text = "rclone CLI detected",
                            icon = Icons.Rounded.Terminal,
                            color = cs.onPrimaryContainer,
                            containerColor = cs.primaryContainer
                        )
                    }
                }
            }
        }
    }
}
