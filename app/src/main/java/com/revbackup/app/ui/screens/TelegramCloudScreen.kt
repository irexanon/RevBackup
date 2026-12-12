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

/**
 * Full-screen Telegram Bot API Cloud Vault (works on Standard, Shizuku, and Root).
 */
@Composable
fun TelegramCloudScreen(
    session: TelegramSessionState,
    backups: List<TelegramBackupEntry>,
    onBack: () -> Unit,
    onDetectChat: (String) -> Unit,
    onConnect: (String, String) -> Unit,
    onLogout: () -> Unit,
    onPull: (TelegramBackupEntry) -> Unit,
    onDelete: (String) -> Unit,
    onRefresh: () -> Unit
) {
    val vault = LocalVaultColors.current
    var botToken by remember { mutableStateOf("") }
    var chatId by remember(session.detectedChatId, session.chatId) {
        mutableStateOf(
            session.detectedChatId.ifBlank { session.chatId }
        )
    }
    var pendingDeleteTg by remember { mutableStateOf<TelegramBackupEntry?>(null) }

    BackHandler(onBack = onBack)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SubScreenTopBar(
                title = "Telegram Cloud",
                subtitle = "Bot API private vault",
                onBack = onBack,
                actions = {
                    if (session.loggedIn) {
                        StatusPill(
                            text = "Linked",
                            color = vault.onVerifiedContainer,
                            containerColor = vault.verifiedContainer,
                            modifier = Modifier.padding(end = 12.dp)
                        )
                    } else {
                        StatusPill(
                            text = "No root",
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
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
            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    if (!session.loggedIn) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            StatusPill(
                                text = "Telegram Bot API · Works root & non-root",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                containerColor = MaterialTheme.colorScheme.primaryContainer
                            )
                            Text(
                                text = "1) Create a bot via @BotFather (/newbot) and paste the token below.\n2) Add the bot as admin in a private channel (or send /start in DM), then tap Detect Chat or enter @channel / -100... ID.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            SecretTextField(
                                value = botToken,
                                onValueChange = { botToken = it },
                                label = "Bot Token (123456:ABC...)"
                            )
                            OutlinedTextField(
                                value = chatId,
                                onValueChange = { chatId = it },
                                label = { Text("Channel or Chat ID (optional if detected)") },
                                placeholder = { Text("@my_backup_channel or -1001234567890") },
                                shape = RoundedCornerShape(16.dp),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("telegram_chat_id_input")
                            )
                            if (session.detectedChatTitle.isNotBlank()) {
                                Text(
                                    text = "Detected: ${session.detectedChatTitle} (${session.detectedChatId})",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            ConnectedSplitButtons(
                                leftText = "Detect chat",
                                leftIcon = Icons.Rounded.Search,
                                onLeftClick = { onDetectChat(botToken.trim()) },
                                rightText = "Connect vault",
                                rightIcon = Icons.Rounded.Check,
                                onRightClick = { onConnect(botToken.trim(), chatId.trim()) },
                                leftContainer = MaterialTheme.colorScheme.surfaceContainerHighest,
                                leftContent = MaterialTheme.colorScheme.onSurface,
                                rightContainer = MaterialTheme.colorScheme.primary,
                                rightContent = MaterialTheme.colorScheme.onPrimary,
                                leftWeight = 0.9f,
                                rightWeight = 1.25f,
                                buttonHeight = 48.dp
                            )
                        }
                    } else {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = session.channelDisplay.ifBlank { "Telegram Cloud Vault" },
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = "${session.userDisplay.ifBlank { "Bot" }} · ${session.botTokenMask.ifBlank { session.chatId }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            TextButton(
                                onClick = onLogout,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("telegram_logout_button")
                            ) {
                                Text("Disconnect", color = vault.danger)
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
                        text = "Saved in cloud (${backups.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    TextButton(
                        onClick = onRefresh,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("telegram_refresh_button")
                    ) {
                        Text("Refresh")
                    }
                }
            }

            if (backups.isEmpty()) {
                item {
                    VaultCard(contentPadding = PaddingValues(18.dp)) {
                        EmptyVaultState(
                            icon = Icons.AutoMirrored.Rounded.Send,
                            title = if (session.loggedIn) "No cloud backups yet" else "Connect your bot above",
                            subtitle = "Backups synced to Telegram Cloud are indexed in your private channel for one-tap restore on any device."
                        )
                    }
                }
            } else {
                items(backups, key = { "${it.messageId}_${it.name}" }) { entry ->
                    VaultCard(contentPadding = PaddingValues(0.dp)) {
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
                                    text = "${RevFormatters.formatBytes(entry.sizeBytes)} · ${formatFriendlyTimestamp(entry.date).ifBlank { entry.date }}",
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
