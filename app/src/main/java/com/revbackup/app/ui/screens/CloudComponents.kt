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
import com.revbackup.app.ui.theme.LocalIsM3Expressive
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

internal val googleDriveProvider = CloudProviderOption(
    id = "gdrive",
    title = "Google Drive / Synced Folder",
    subtitle = "Browser sign-in via rclone or a synced Drive folder",
    icon = Icons.Rounded.AddToDrive,
    flow = CloudProviderFlow.GDRIVE,
    backendKey = "drive",
    requiresRoot = false,
    badge = "Popular"
)

internal val privateCloudProviders = listOf(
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
    googleDriveProvider,
    CloudProviderOption("dropbox", "Dropbox", "Browser OAuth sign-in via rclone", Icons.Rounded.CloudQueue, CloudProviderFlow.RCLONE_OAUTH, "dropbox"),
    CloudProviderOption("onedrive", "Microsoft OneDrive", "Browser OAuth sign-in via rclone", Icons.Rounded.Cloud, CloudProviderFlow.RCLONE_OAUTH, "onedrive"),
    CloudProviderOption("mega", "MEGA", "Encrypted cloud drive via rclone", Icons.Rounded.CloudCircle, CloudProviderFlow.RCLONE_CREDS, "mega"),
    CloudProviderOption("pcloud", "pCloud", "OAuth sign-in or WebDAV", Icons.Rounded.CloudSync, CloudProviderFlow.RCLONE_OAUTH, "pcloud"),
    CloudProviderOption("box", "Box", "Cloud storage via rclone OAuth", Icons.Rounded.Inventory2, CloudProviderFlow.RCLONE_OAUTH, "box"),
    CloudProviderOption("protondrive", "Proton Drive", "End-to-end encrypted drive via rclone", Icons.Rounded.Shield, CloudProviderFlow.RCLONE_CREDS, "protondrive")
)

internal val proNasProviders = listOf(
    CloudProviderOption("sftp", "SFTP / SSH Server", "Home server, VPS, or Linux box", Icons.Rounded.Dns, CloudProviderFlow.SERVER_NAS, "sftp"),
    CloudProviderOption("smb", "SMB / Windows & NAS", "Synology, TrueNAS, or router USB share", Icons.Rounded.Router, CloudProviderFlow.SERVER_NAS, "smb"),
    CloudProviderOption("s3", "Amazon S3", "AWS S3 or S3-compatible bucket", Icons.Rounded.Storage, CloudProviderFlow.S3_COMPAT, "s3"),
    CloudProviderOption("r2", "Cloudflare R2", "Zero-egress object storage", Icons.Rounded.CloudUpload, CloudProviderFlow.S3_COMPAT, "s3"),
    CloudProviderOption("b2", "Backblaze B2", "Archive object storage", Icons.Rounded.Archive, CloudProviderFlow.S3_COMPAT, "b2"),
    CloudProviderOption("ftp", "FTP / FTPS Server", "Standard FTP file server", Icons.Rounded.SwapHoriz, CloudProviderFlow.SERVER_NAS, "ftp"),
    CloudProviderOption("custom_rclone", "Custom rclone remote", "Any rclone backend name & config", Icons.Rounded.Hub, CloudProviderFlow.CUSTOM_RCLONE, "drive")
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
    val featuredServices = listOf(googleDriveProvider) + privateCloudProviders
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

        // Bottom segment: All cloud drives & servers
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
                        imageVector = Icons.Rounded.Hub,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "More cloud drives & NAS",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                    Text(
                        text = "Dropbox, OneDrive, MEGA, S3, SFTP, SMB & more",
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
    isInstallingRclone: Boolean = false,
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
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Cloud sync engines",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = cs.onSurface
                )
                Text(
                    text = if (status.rcloneAvailable) {
                        "rclone engine is installed. Dropbox, OneDrive, Google Drive OAuth, MEGA & S3 remotes are ready."
                    } else {
                        "WebDAV, Nextcloud, Synced Folders & Telegram work out of the box. Install rclone for Dropbox, OneDrive, MEGA & S3."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }

            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    StatusPill(
                        text = if (status.rcloneAvailable) "rclone ready" else "rclone not installed",
                        icon = if (status.rcloneAvailable) Icons.Rounded.CheckCircle else Icons.Rounded.Download,
                        color = if (status.rcloneAvailable) vault.onVerifiedContainer else vault.onWarningContainer,
                        containerColor = if (status.rcloneAvailable) vault.verifiedContainer else vault.warningContainer
                    )
                }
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
                        text = "Telegram ready",
                        icon = Icons.Rounded.CheckCircle,
                        color = vault.onVerifiedContainer,
                        containerColor = vault.verifiedContainer
                    )
                }
            }

            if (!status.rcloneAvailable) {
                Button(
                    onClick = onFetchCloudBinaries,
                    enabled = !isInstallingRclone,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .testTag("cloud_fetch_binaries_button")
                ) {
                    if (isInstallingRclone) {
                        if (LocalIsM3Expressive.current) {
                            M3ExpressiveLoadingIndicator(size = 18.dp, indicatorColor = cs.onPrimary)
                        } else {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = cs.onPrimary
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text("Installing rclone…", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Install rclone engine", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
