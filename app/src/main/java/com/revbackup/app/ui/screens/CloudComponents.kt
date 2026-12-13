package com.revbackup.app.ui.screens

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
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.viewmodel.CloudUiState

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

internal val popularCloudProviders = listOf(
    CloudProviderOption("gdrive", "Google Drive", "1-tap Companion or Browser OAuth", Icons.Rounded.AddToDrive, CloudProviderFlow.GDRIVE, "drive", requiresRoot = false, badge = "Popular"),
    CloudProviderOption("dropbox", "Dropbox", "Sign in via browser (rclone)", Icons.Rounded.CloudQueue, CloudProviderFlow.RCLONE_OAUTH, "dropbox", requiresRoot = true),
    CloudProviderOption("onedrive", "Microsoft OneDrive", "Personal or Business via browser", Icons.Rounded.Cloud, CloudProviderFlow.RCLONE_OAUTH, "onedrive", requiresRoot = true),
    CloudProviderOption("mega", "MEGA", "End-to-end encrypted cloud storage", Icons.Rounded.CloudCircle, CloudProviderFlow.RCLONE_CREDS, "mega", requiresRoot = true),
    CloudProviderOption("pcloud", "pCloud", "Sign in via browser (rclone)", Icons.Rounded.CloudSync, CloudProviderFlow.RCLONE_OAUTH, "pcloud", requiresRoot = true),
    CloudProviderOption("box", "Box", "Sign in via browser (rclone)", Icons.Rounded.Inventory2, CloudProviderFlow.RCLONE_OAUTH, "box", requiresRoot = true),
    CloudProviderOption("protondrive", "Proton Drive", "Privacy-first encrypted cloud", Icons.Rounded.Shield, CloudProviderFlow.RCLONE_CREDS, "protondrive", requiresRoot = true),
    CloudProviderOption("yandex", "Yandex Disk", "Sign in via browser (rclone)", Icons.Rounded.CloudDone, CloudProviderFlow.RCLONE_OAUTH, "yandex", requiresRoot = true)
)

internal val privateCloudProviders = listOf(
    CloudProviderOption("telegram", "Telegram Cloud", "Private channel or bot vault · Bot API", Icons.AutoMirrored.Rounded.Send, CloudProviderFlow.TELEGRAM, "telegram", requiresRoot = false, badge = "No root"),
    CloudProviderOption("nextcloud", "Nextcloud / OwnCloud", "Self-hosted cloud · Works root & non-root", Icons.Rounded.Language, CloudProviderFlow.NEXTCLOUD, "webdav", requiresRoot = false, badge = "No root"),
    CloudProviderOption("webdav", "WebDAV Server", "Koofr, Hetzner Storage Box, custom DAV", Icons.Rounded.Public, CloudProviderFlow.WEBDAV, "webdav", requiresRoot = false, badge = "No root"),
    CloudProviderOption("local_folder", "Local / OTG / Synced Folder", "USB OTG, SD card, or Syncthing folder", Icons.Rounded.FolderShared, CloudProviderFlow.LOCAL_FOLDER, "local", requiresRoot = false, badge = "Direct")
)

internal val proNasProviders = listOf(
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

        fun launchProvider(opt: CloudProviderOption) = onLaunchProvider(opt)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            featuredServices.forEachIndexed { idx, opt ->
                val pos = groupPositionFor(idx, totalRows)
                val shape = connectedGroupShape(pos)
                val selected = selectedEmptyServiceId == opt.id
                val needsRootBadge = opt.requiresRoot && !isRooted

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
internal fun CloudEnginesCard(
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
                        else "All RevCore cloud transfer engines are ready",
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

