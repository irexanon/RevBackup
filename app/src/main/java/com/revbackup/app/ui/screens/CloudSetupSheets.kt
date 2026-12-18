package com.revbackup.app.ui.screens

import android.content.Intent
import android.net.Uri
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GoogleDriveSetupSheet(
    isRooted: Boolean,
    binaryStatus: CloudBinaryStatus,
    isInstallingRclone: Boolean = false,
    onFetchCloudBinaries: () -> Unit = {},
    onInstallCompanion: () -> Unit,
    onAddCompanionDest: (String) -> Unit,
    onUseRcloneOAuth: () -> Unit,
    onUseSafFolder: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isM3Expressive = LocalIsM3Expressive.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            if (isM3Expressive) M3ExpressiveSheetDragHandle() else BottomSheetDefaults.DragHandle()
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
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
                        style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                        else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "Sign in with Google Drive OAuth or pick a synced Drive folder",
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
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Google Drive Sign-In (rclone)",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        )
                        StatusPill(
                            text = if (binaryStatus.rcloneAvailable) "Ready" else "Install needed",
                            color = if (binaryStatus.rcloneAvailable) vault.onVerifiedContainer else vault.onWarningContainer,
                            containerColor = if (binaryStatus.rcloneAvailable) vault.verifiedContainer else vault.warningContainer
                        )
                    }
                    Text(
                        text = "Direct cloud upload & restore with your Google account using rclone OAuth.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    if (binaryStatus.rcloneAvailable) {
                        Button(
                            onClick = onUseRcloneOAuth,
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("gdrive_rclone_oauth_button")
                        ) {
                            Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Continue with Google Drive", fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        Button(
                            onClick = onFetchCloudBinaries,
                            enabled = !isInstallingRclone,
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("gdrive_install_rclone_button")
                        ) {
                            if (isInstallingRclone) {
                                if (isM3Expressive) {
                                    M3ExpressiveLoadingIndicator(size = 18.dp, indicatorColor = cs.onPrimary)
                                } else {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(18.dp),
                                        strokeWidth = 2.dp,
                                        color = cs.onPrimary
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                Text("Installing rclone…", fontWeight = FontWeight.SemiBold)
                            } else {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Install rclone to sign in", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            ConnectedGroupItem(
                title = "Synced Folder (Built-in)",
                subtitle = "Pick a local DriveSync, FolderSync, or Syncthing folder with zero login",
                icon = Icons.Rounded.FolderOpen,
                iconBg = cs.secondaryContainer,
                iconTint = cs.onSecondaryContainer,
                position = ConnectedGroupPosition.SINGLE,
                trailing = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null) },
                onClick = onUseSafFolder,
                modifier = Modifier.testTag("gdrive_pick_folder_button")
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
    isInstallingRclone: Boolean = false,
    oauthPendingUrl: String,
    oauthToken: String,
    onFetchCloudBinaries: () -> Unit,
    onStartOAuth: (String) -> Unit,
    onPollOAuth: () -> Unit,
    onCancelOAuth: () -> Unit,
    onConnect: (String, String, Map<String, String>, String) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val context = LocalContext.current

    var accountName by remember(option) { mutableStateOf(option.title) }
    var backend by remember(option) { mutableStateOf(option.backendKey) }
    var emailOrKey by remember { mutableStateOf("") }
    var secretOrPass by remember { mutableStateOf("") }
    var endpoint by remember(option) {
        mutableStateOf(if (option.id == "r2") "https://<account_id>.r2.cloudflarestorage.com" else "")
    }
    var bucketOrFolder by remember { mutableStateOf("RevBackup") }
    var tokenInput by remember(oauthToken) { mutableStateOf(oauthToken) }

    LaunchedEffect(oauthPendingUrl) {
        if (oauthPendingUrl.isNotBlank()) {
            runCatching {
                context.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(oauthPendingUrl))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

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
                        containerColor = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        size = 46.dp,
                        iconSize = 22.dp
                    )
                    Column {
                        Text(
                            text = "Connect ${option.title}",
                            style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                            else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(option.subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                    }
                }
            }

            if (!rcloneAvailable) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = vault.warningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Install rclone engine first",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = vault.onWarningContainer
                            )
                            Text(
                                text = "RevBackup downloads the official rclone binary for your device so you can sign in and sync with ${option.title}.",
                                style = MaterialTheme.typography.bodySmall,
                                color = vault.onWarningContainer.copy(alpha = 0.85f)
                            )
                            Button(
                                onClick = onFetchCloudBinaries,
                                enabled = !isInstallingRclone,
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("rclone_sheet_install_button")
                            ) {
                                if (isInstallingRclone) {
                                    if (isM3Expressive) {
                                        M3ExpressiveLoadingIndicator(size = 18.dp, indicatorColor = cs.onPrimary)
                                    } else {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp,
                                            color = cs.onPrimary
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text("Downloading & installing…")
                                } else {
                                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Download & install rclone now")
                                }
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
                        label = { Text("rclone backend type") },
                        placeholder = { Text("e.g. drive, dropbox, koofr, jottacloud") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            if (option.flow != CloudProviderFlow.S3_COMPAT) {
                item {
                    OutlinedTextField(
                        value = bucketOrFolder,
                        onValueChange = { bucketOrFolder = it },
                        label = { Text("Remote folder path") },
                        placeholder = { Text("RevBackup") },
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
                                Text(
                                    text = "Browser Sign-In",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
                                )
                                Text(
                                    text = if (tokenInput.isNotBlank()) {
                                        "Signed in! Tap Connect below to save."
                                    } else if (oauthPendingUrl.isNotBlank()) {
                                        "Finish signing in inside your browser, then return here."
                                    } else {
                                        "Sign in securely via your browser using rclone OAuth."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (tokenInput.isNotBlank()) vault.verified else cs.onSurfaceVariant
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        onClick = { onStartOAuth(backend.trim()) },
                                        enabled = rcloneAvailable && !isInstallingRclone,
                                        shape = CircleShape,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("rclone_oauth_signin_button")
                                    ) {
                                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (oauthPendingUrl.isNotBlank()) "Restart sign-in" else "Sign in")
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
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(Intent.ACTION_VIEW, Uri.parse(oauthPendingUrl))
                                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) { Text("Open browser again") }
                                        TextButton(
                                            onClick = onCancelOAuth,
                                            modifier = Modifier
                                                .weight(1f)
                                                .testTag("cancel_oauth_button")
                                        ) { Text("Cancel") }
                                    }
                                }
                            }
                        }
                    }
                    item {
                        SecretTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = "OAuth token JSON (auto-filled after sign-in)",
                            supportingText = "Filled automatically after Browser Sign-In, or paste from rclone authorize"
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
                        onConnect(
                            accountName.trim().ifBlank { option.title },
                            backend.trim(),
                            params,
                            bucketOrFolder.trim().ifBlank { "RevBackup" }
                        )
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
