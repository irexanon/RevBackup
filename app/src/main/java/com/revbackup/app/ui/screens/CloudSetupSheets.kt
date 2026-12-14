package com.revbackup.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GoogleDriveSetupSheet(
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                ExpressiveIconBadge(
                    icon = Icons.Rounded.AddToDrive,
                    shape = ExpressiveBadgeShape.SQUIRCLE,
                    containerColor = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    size = 48.dp,
                    iconSize = 24.dp
                )
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Connect Google Drive",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "Sync backups using a synced folder on your phone",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            VaultCard(
                containerColor = cs.surfaceContainer,
                shape = RoundedCornerShape(22.dp),
                contentPadding = PaddingValues(18.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Synced Folder (Recommended)",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        )
                        StatusPill(
                            text = "Built-in",
                            color = vault.onVerifiedContainer,
                            containerColor = vault.verifiedContainer
                        )
                    }
                    Text(
                        text = "Pick your Google Drive, DriveSync, FolderSync, or Syncthing folder directly. Works smoothly on every phone with zero extra logins.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    Button(
                        onClick = onUseSafFolder,
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("gdrive_pick_folder_button")
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Choose synced folder", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (binaryStatus.rcloneAvailable) {
                ConnectedGroupItem(
                    title = "Advanced: Connect with rclone CLI",
                    subtitle = "Use your device's installed rclone binary with an OAuth token",
                    icon = Icons.Rounded.Terminal,
                    iconBg = cs.secondaryContainer,
                    iconTint = cs.onSecondaryContainer,
                    position = ConnectedGroupPosition.SINGLE,
                    trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                    onClick = onUseRcloneOAuth
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RcloneProviderSetupSheet(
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

            if (!rcloneAvailable) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.Info,
                        title = "rclone CLI not detected on this device",
                        subtitle = "To sync with ${option.title}, install rclone via Termux or use a built-in provider like WebDAV, Nextcloud, Telegram Cloud, or a Synced Folder instead.",
                        tint = vault.warning
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = accountName,
                    onValueChange = { accountName = it },
                    label = { Text("Display name") },
                    placeholder = { Text("My ${option.title}") },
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
                        label = { Text("rclone backend name") },
                        placeholder = { Text("e.g. drive, dropbox, koofr, jottacloud") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            when (option.flow) {
                CloudProviderFlow.RCLONE_OAUTH, CloudProviderFlow.CUSTOM_RCLONE -> {
                    item {
                        SecretTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = "rclone OAuth token JSON",
                            supportingText = "Generate with 'rclone authorize ${backend.ifBlank { option.backendKey }}' on a PC or Termux"
                        )
                    }
                }

                CloudProviderFlow.RCLONE_CREDS -> {
                    item {
                        OutlinedTextField(
                            value = emailOrKey,
                            onValueChange = { emailOrKey = it },
                            label = { Text("Email or username") },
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
                                label = { Text("Endpoint URL or region") },
                                placeholder = { Text("s3.us-east-1.amazonaws.com") },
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
                            label = { Text(if (option.backendKey == "b2") "Key ID" else "Access Key ID") },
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
                    Text("Save ${option.title}", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
