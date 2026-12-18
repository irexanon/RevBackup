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
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.viewmodel.CloudUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ServerDestinationSetupSheet(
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

    val isM3Expressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            if (isM3Expressive) M3ExpressiveSheetDragHandle() else BottomSheetDefaults.DragHandle()
        },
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
                            style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                            else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(option.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }

            if (isRestic && !resticAvailable) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.Info,
                        title = "restic CLI not detected",
                        subtitle = "Install restic via Termux or use built-in WebDAV / Nextcloud for encrypted backups with zero extra setup.",
                        tint = vault.warning
                    )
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

@Composable
internal fun CloudScreenDialogs(
    state: CloudUiState,
    isRooted: Boolean,
    showProviderGallery: Boolean,
    onDismissProviderGallery: () -> Unit,
    activeProviderSetup: CloudProviderOption?,
    onSetActiveProviderSetup: (CloudProviderOption?) -> Unit,
    editingDestination: DestinationConfig?,
    onClearEditingDestination: () -> Unit,
    pendingDeleteDest: DestinationConfig?,
    onClearPendingDeleteDest: () -> Unit,
    pendingDeleteRcloneEntry: RcloneBackupEntry?,
    onClearPendingDeleteRcloneEntry: () -> Unit,
    pendingDeleteGdriveEntry: GdriveBackupEntry?,
    onClearPendingDeleteGdriveEntry: () -> Unit,
    pendingDeleteRcloneRemote: String?,
    onClearPendingDeleteRcloneRemote: () -> Unit,
    onLaunchSafCloud: (String) -> Unit,
    onOpenTelegram: () -> Unit,
    onAddDestination: (DestinationConfig, String) -> Unit,
    onDeleteDestination: (String) -> Unit,
    onAddRcloneRemote: (String, String, Map<String, String>, String) -> Unit,
    onDeleteRcloneRemote: (String) -> Unit,
    onStartOAuth: (String) -> Unit,
    onPollOAuth: () -> Unit,
    onCancelOAuth: () -> Unit,
    onFetchCloudBinaries: () -> Unit,
    onInstallGdriveCompanion: () -> Unit,
    onDeleteRcloneBackup: (String, String) -> Unit,
    onDeleteGdriveBackup: (GdriveBackupEntry) -> Unit
) {
    if (showProviderGallery) {
        CloudProviderGallerySheet(
            isRooted = isRooted,
            binaryStatus = state.binaryStatus,
            isInstallingRclone = state.isInstallingRclone,
            onFetchCloudBinaries = onFetchCloudBinaries,
            onSelectProvider = { option ->
                onDismissProviderGallery()
                when (option.flow) {
                    CloudProviderFlow.LOCAL_FOLDER -> onLaunchSafCloud("")
                    CloudProviderFlow.TELEGRAM -> onOpenTelegram()
                    else -> onSetActiveProviderSetup(option)
                }
            },
            onDismiss = onDismissProviderGallery
        )
    }

    activeProviderSetup?.let { option ->
        when (option.flow) {
            CloudProviderFlow.GDRIVE -> GoogleDriveSetupSheet(
                isRooted = isRooted,
                binaryStatus = state.binaryStatus,
                isInstallingRclone = state.isInstallingRclone,
                onFetchCloudBinaries = onFetchCloudBinaries,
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
                    onSetActiveProviderSetup(null)
                },
                onUseRcloneOAuth = {
                    onSetActiveProviderSetup(option.copy(flow = CloudProviderFlow.RCLONE_OAUTH, backendKey = "drive"))
                },
                onUseSafFolder = {
                    onSetActiveProviderSetup(null)
                    onLaunchSafCloud("Synced Folder")
                },
                onDismiss = { onSetActiveProviderSetup(null) }
            )

            CloudProviderFlow.RCLONE_OAUTH,
            CloudProviderFlow.RCLONE_CREDS,
            CloudProviderFlow.S3_COMPAT,
            CloudProviderFlow.CUSTOM_RCLONE -> RcloneProviderSetupSheet(
                option = option,
                isRooted = isRooted,
                rcloneAvailable = state.binaryStatus.rcloneAvailable,
                isInstallingRclone = state.isInstallingRclone,
                oauthPendingUrl = state.oauthPendingUrl,
                oauthToken = state.oauthTokenResult,
                onFetchCloudBinaries = onFetchCloudBinaries,
                onStartOAuth = onStartOAuth,
                onPollOAuth = onPollOAuth,
                onCancelOAuth = onCancelOAuth,
                onConnect = { remoteName, backend, params, folderPath ->
                    onAddRcloneRemote(remoteName, backend, params, folderPath)
                    onSetActiveProviderSetup(null)
                },
                onDismiss = { onSetActiveProviderSetup(null) }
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
                    onSetActiveProviderSetup(null)
                },
                onDismiss = { onSetActiveProviderSetup(null) }
            )

            else -> onSetActiveProviderSetup(null)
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
                onClearEditingDestination()
            },
            onDismiss = onClearEditingDestination
        )
    }

    pendingDeleteDest?.let { dest ->
        DestructiveConfirmDialog(
            title = "Remove Storage?",
            message = "Remove '${dest.name}' from RevBackup? Remote files are not deleted.",
            confirmLabel = "Remove",
            onConfirm = { onDeleteDestination(dest.id); onClearPendingDeleteDest() },
            onDismiss = onClearPendingDeleteDest
        )
    }

    pendingDeleteRcloneEntry?.let { entry ->
        DestructiveConfirmDialog(
            title = "Delete Cloud Backup?",
            message = "Permanently delete '${entry.packageName.ifBlank { entry.rref }}' from your cloud storage?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteRcloneBackup(entry.destId, entry.rref)
                onClearPendingDeleteRcloneEntry()
            },
            onDismiss = onClearPendingDeleteRcloneEntry
        )
    }

    pendingDeleteGdriveEntry?.let { entry ->
        DestructiveConfirmDialog(
            title = "Delete Google Drive Backup?",
            message = "Permanently delete '${entry.packageName}' from Google Drive?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteGdriveBackup(entry)
                onClearPendingDeleteGdriveEntry()
            },
            onDismiss = onClearPendingDeleteGdriveEntry
        )
    }

    pendingDeleteRcloneRemote?.let { remoteName ->
        DestructiveConfirmDialog(
            title = "Remove Cloud Remote?",
            message = "Unlink rclone remote '$remoteName' from RevBackup? Remote files are not deleted.",
            confirmLabel = "Remove",
            onConfirm = {
                onDeleteRcloneRemote(remoteName)
                onClearPendingDeleteRcloneRemote()
            },
            onDismiss = onClearPendingDeleteRcloneRemote
        )
    }
}
