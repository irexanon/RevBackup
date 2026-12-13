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
                title = "Pick a Synced / OTG Folder (Direct)",
                subtitle = "Browse directly to a local, SD card, USB OTG, or synced folder",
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
                                text = "RevBackup needs the rclone binary to sign in and upload to ${option.title}.",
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
