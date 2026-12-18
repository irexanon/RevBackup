package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.core.model.*

/**
 * Unified "Set user password" screen matched 1:1 to Swift Backup v5.1.1 (Screenshot 8):
 * - Active password section (`No active password` / `Active password configured` + `New password` / `Remove`)
 * - Old passwords section (`Old passwords will be used to decrypt older backups...` + list + `Add old password`)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EncryptionKeyringScreen(
    globalPassSet: Boolean,
    oldPasswords: List<String>,
    @Suppress("UNUSED_PARAMETER") config: AppEngineConfig,
    onSetGlobalPassphrase: (String) -> Unit,
    onAddOldPassword: (String) -> Unit,
    onRemoveOldPassword: (Int) -> Unit,
    onClearOldPasswords: () -> Unit,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    var showActivePassDialog by remember { mutableStateOf(false) }
    var showAddOldPassDialog by remember { mutableStateOf(false) }
    var confirmRemoveActive by remember { mutableStateOf(false) }
    var revealedIndices by remember { mutableStateOf(setOf<Int>()) }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Set user password",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("set_user_password_screen"),
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            // 1. Active password section (Swift Screenshot 8)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "Active password",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.primary
                    )
                    Text(
                        text = if (globalPassSet) {
                            "Active user password configured. New backups will be encrypted with this password."
                        } else {
                            "No active password"
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (globalPassSet) cs.onSurface else cs.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { showActivePassDialog = true },
                            shape = CircleShape,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .testTag("active_password_new_btn")
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = if (globalPassSet) "Change password" else "New password",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                        if (globalPassSet) {
                            OutlinedButton(
                                onClick = { confirmRemoveActive = true },
                                shape = CircleShape,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("active_password_remove_btn")
                            ) {
                                Text("Remove", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                }
            }

            item {
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
            }

            // 2. Old passwords section (Swift Screenshot 8)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Old passwords",
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.primary
                        )
                        if (oldPasswords.size > 1) {
                            TextButton(onClick = onClearOldPasswords) {
                                Text("Clear all", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                    }
                    Text(
                        text = "Old passwords will be used to decrypt older backups if decryption fails with the active password.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                    FilledTonalButton(
                        onClick = { showAddOldPassDialog = true },
                        shape = CircleShape,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("keyring_add_old_btn")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Add old password",
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }

            if (oldPasswords.isNotEmpty()) {
                itemsIndexed(oldPasswords) { index, pwd ->
                    val revealed = index in revealedIndices
                    val pos = when {
                        oldPasswords.size == 1 -> ConnectedGroupPosition.SINGLE
                        index == 0 -> ConnectedGroupPosition.TOP
                        index == oldPasswords.lastIndex -> ConnectedGroupPosition.BOTTOM
                        else -> ConnectedGroupPosition.MIDDLE
                    }
                    ConnectedGroupItem(
                        title = if (revealed) pwd else "•".repeat(pwd.length.coerceIn(6, 16)),
                        subtitle = "Old password #${index + 1} · ${pwd.length} characters",
                        position = pos,
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        revealedIndices = if (revealed) revealedIndices - index else revealedIndices + index
                                    },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (revealed) "Hide password" else "Show password",
                                        tint = cs.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    onClick = { onRemoveOldPassword(index) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.DeleteOutline,
                                        contentDescription = "Remove old password",
                                        tint = cs.error
                                    )
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    if (showActivePassDialog) {
        var pass1 by remember { mutableStateOf("") }
        var pass2 by remember { mutableStateOf("") }
        val valid = pass1.length >= 4 && pass1 == pass2
        AlertDialog(
            onDismissRequest = { showActivePassDialog = false },
            title = { Text(if (globalPassSet) "Change active password" else "New password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (globalPassSet) {
                            "Your previous active password will automatically move to Old passwords so older backups continue restoring seamlessly."
                        } else {
                            "Enter a password (at least 4 characters). Remember it carefully — you will need it to restore backups on a new phone."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                    SecretTextField(
                        value = pass1,
                        onValueChange = { pass1 = it },
                        label = "Password",
                        modifier = Modifier.testTag("keyring_global_pass_input")
                    )
                    SecretTextField(
                        value = pass2,
                        onValueChange = { pass2 = it },
                        label = "Confirm password",
                        supportingText = when {
                            pass2.isNotEmpty() && pass1 != pass2 -> "Passwords do not match"
                            pass1.isNotEmpty() && pass1.length < 4 -> "Minimum 4 characters"
                            else -> null
                        }
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showActivePassDialog = false }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(
                    enabled = valid,
                    onClick = {
                        onSetGlobalPassphrase(pass1)
                        onUpdateConfig {
                            it.copy(encryptionPasswordStrategy = "advanced", encryptDataDefault = true)
                        }
                        showActivePassDialog = false
                    },
                    modifier = Modifier.testTag("keyring_save_global")
                ) {
                    Text("Save", fontWeight = FontWeight.Medium)
                }
            }
        )
    }

    if (showAddOldPassDialog) {
        var oldPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddOldPassDialog = false },
            title = { Text("Add old password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Enter an older backup password so RevBackup can unlock legacy backups automatically.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                    SecretTextField(
                        value = oldPass,
                        onValueChange = { oldPass = it },
                        label = "Old password",
                        modifier = Modifier.testTag("keyring_old_pass_input")
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddOldPassDialog = false }) { Text("Cancel") }
            },
            confirmButton = {
                TextButton(
                    enabled = oldPass.isNotBlank(),
                    onClick = {
                        onAddOldPassword(oldPass)
                        showAddOldPassDialog = false
                    }
                ) {
                    Text("Add", fontWeight = FontWeight.Medium)
                }
            }
        )
    }

    if (confirmRemoveActive) {
        DestructiveConfirmDialog(
            title = "Remove active password?",
            message = "Removes your custom active password and switches back to Standard portable encryption for future backups. Your previous password is saved under Old passwords so existing backups still restore.",
            confirmLabel = "Remove",
            onConfirm = {
                onSetGlobalPassphrase("")
                onUpdateConfig { it.copy(encryptionPasswordStrategy = "standard", encryptDataDefault = true) }
                confirmRemoveActive = false
            },
            onDismiss = { confirmRemoveActive = false }
        )
    }
}

/**
 * Multiple backups strategy screen (matches Swift Backup 18-59-06 / 18-59-08 / 18-59-10).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MultipleBackupsStrategyScreen(
    config: AppEngineConfig,
    totalBackupsCount: Int,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onBulkDelete: (BulkDeleteOptions) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val initialGroup = when (config.multipleBackupStrategy) {
        MultipleBackupStrategy.SINGLE -> 0
        MultipleBackupStrategy.DATED -> 1
        MultipleBackupStrategy.CONDITIONAL_APK,
        MultipleBackupStrategy.CONDITIONAL_DATA,
        MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA -> 2
    }
    var selectedGroup by remember(config.multipleBackupStrategy) { mutableIntStateOf(initialGroup) }
    var maxBackups by remember(config.autoBackupKeep) { mutableIntStateOf(config.autoBackupKeep.coerceIn(2, 20)) }
    var conditionStrategy by remember(config.multipleBackupStrategy) {
        mutableStateOf(
            when (config.multipleBackupStrategy) {
                MultipleBackupStrategy.CONDITIONAL_APK,
                MultipleBackupStrategy.CONDITIONAL_DATA,
                MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA -> config.multipleBackupStrategy
                else -> MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA
            }
        )
    }
    var showBulkDeleteSheet by remember { mutableStateOf(false) }
    var keepProtected by remember { mutableStateOf(true) }
    var keepLatest by remember { mutableStateOf(true) }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Multiple backups strategy",
                onBack = onBack,
                actions = {
                    if (totalBackupsCount > 0) {
                        TextButton(onClick = { showBulkDeleteSheet = true }) {
                            Text("Cleanup", color = cs.primary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    val resolved = when (selectedGroup) {
                        0 -> MultipleBackupStrategy.SINGLE
                        1 -> MultipleBackupStrategy.DATED
                        else -> conditionStrategy
                    }
                    onUpdateConfig {
                        it.copy(
                            multipleBackupStrategy = resolved,
                            autoBackupKeep = if (selectedGroup == 0) it.autoBackupKeep else maxBackups
                        )
                    }
                    onBack()
                },
                shape = CircleShape,
                containerColor = cs.primary,
                contentColor = cs.onPrimary,
                icon = { Icon(Icons.Rounded.Check, contentDescription = null) },
                text = { Text("Apply", fontWeight = FontWeight.SemiBold) },
                modifier = Modifier.testTag("multiple_backups_apply_fab")
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("multiple_backups_strategy_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                MultipleStrategyCard(
                    title = "Single backup",
                    description = "Keep a single backup and update/overwrite the changed parts when you perform a backup.",
                    selected = selectedGroup == 0,
                    onClick = { selectedGroup = 0 }
                )
            }

            item {
                MultipleStrategyCard(
                    title = "New backup each time",
                    description = "Create a new backup each time you perform a backup.",
                    selected = selectedGroup == 1,
                    onClick = { selectedGroup = 1 }
                ) {
                    MaxBackupsSliderBlock(
                        value = maxBackups,
                        onValueChange = { maxBackups = it }
                    )
                }
            }

            item {
                MultipleStrategyCard(
                    title = "Conditional new backups",
                    description = "Create a new backup only if any of the below conditions are fulfilled when you perform a backup. Otherwise, just update the latest backup.",
                    selected = selectedGroup == 2,
                    onClick = { selectedGroup = 2 }
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        MaxBackupsSliderBlock(
                            value = maxBackups,
                            onValueChange = { maxBackups = it }
                        )
                        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "New backup conditions",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface
                            )
                            val condOptions = listOf(
                                MultipleBackupStrategy.CONDITIONAL_APK to "APK changes",
                                MultipleBackupStrategy.CONDITIONAL_DATA to "Data changes",
                                MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA to "APK or Data changes"
                            )
                            Column(modifier = Modifier.selectableGroup()) {
                                condOptions.forEach { (trig, label) ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .selectable(
                                                selected = conditionStrategy == trig,
                                                onClick = { conditionStrategy = trig },
                                                role = Role.RadioButton
                                            )
                                            .padding(vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        RadioButton(
                                            selected = conditionStrategy == trig,
                                            onClick = null,
                                            colors = RadioButtonDefaults.colors(selectedColor = cs.primary)
                                        )
                                        Text(label, style = MaterialTheme.typography.bodyLarge)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (totalBackupsCount > 0) {
                item {
                    ConnectedGroupItem(
                        title = "Bulk cleanup older backups",
                        subtitle = "$totalBackupsCount total local app snapshot(s) · Keep latest & protected",
                        icon = Icons.Rounded.AutoDelete,
                        iconBg = vault.dangerContainer,
                        iconTint = vault.onDangerContainer,
                        position = ConnectedGroupPosition.SINGLE,
                        onClick = { showBulkDeleteSheet = true }
                    )
                }
            }
        }
    }

    if (showBulkDeleteSheet) {
        AlertDialog(
            onDismissRequest = { showBulkDeleteSheet = false },
            title = { Text("Bulk delete older backups") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Prune older app backup snapshots to reclaim storage space.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { keepLatest = !keepLatest },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Always keep latest snapshot per app", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Checkbox(checked = keepLatest, onCheckedChange = { keepLatest = it })
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { keepProtected = !keepProtected },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Skip locked / protected snapshots", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Checkbox(checked = keepProtected, onCheckedChange = { keepProtected = it })
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showBulkDeleteSheet = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        onBulkDelete(BulkDeleteOptions(keepLatest = keepLatest, keepProtected = keepProtected))
                        showBulkDeleteSheet = false
                    }
                ) { Text("Delete old backups", color = cs.error, fontWeight = FontWeight.SemiBold) }
            }
        )
    }
}

@Composable
private fun MultipleStrategyCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    expandedContent: (@Composable () -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) cs.primaryContainer.copy(alpha = 0.22f) else cs.surfaceContainerLow,
        border = BorderStroke(
            width = if (selected) 1.6.dp else 1.dp,
            color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.45f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton
            )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                RadioButton(
                    selected = selected,
                    onClick = null,
                    colors = RadioButtonDefaults.colors(selectedColor = cs.primary)
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface
                )
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(start = 12.dp, top = 4.dp)
            )
            if (expandedContent != null) {
                AnimatedVisibility(visible = selected) {
                    Box(modifier = Modifier.padding(top = 14.dp, start = 8.dp, end = 4.dp)) {
                        expandedContent()
                    }
                }
            }
        }
    }
}

@Composable
private fun MaxBackupsSliderBlock(
    value: Int,
    onValueChange: (Int) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Maximum number of backups to keep",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                color = cs.onSurface,
                modifier = Modifier.weight(1f)
            )
            Surface(
                shape = CircleShape,
                color = cs.primary,
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = value.toString(),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                        color = cs.onPrimary
                    )
                }
            }
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(it.toInt().coerceIn(2, 20)) },
            valueRange = 2f..20f,
            steps = 17,
            colors = SliderDefaults.colors(
                thumbColor = cs.primary,
                activeTrackColor = cs.primary
            )
        )
    }
}

private data class SpecialDataRestoreItem(
    val title: String,
    val description: String,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val containerColor: Color,
    val contentColor: Color
)

/**
 * Restore special data screen (matches Swift Backup 18-59-39).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpecialDataCatalogScreen(
    config: AppEngineConfig,
    isRooted: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current

    val items = listOf(
        SpecialDataRestoreItem("Notification settings and channels", "Per-channel sound, vibration, importance, and DND overrides", Icons.Rounded.NotificationsActive, cs.primaryContainer, cs.onPrimaryContainer),
        SpecialDataRestoreItem("Notification access", "Notification listener service bindings", Icons.Rounded.MarkChatRead, cs.secondaryContainer, cs.onSecondaryContainer),
        SpecialDataRestoreItem("Accessibility service", "Enabled accessibility service components", Icons.Rounded.AccessibilityNew, vault.verifiedContainer, vault.onVerifiedContainer),
        SpecialDataRestoreItem("Usage access", "AppOps GET_USAGE_STATS permission state", Icons.Rounded.Insights, cs.tertiaryContainer, cs.onTertiaryContainer),
        SpecialDataRestoreItem("Install unknown apps", "REQUEST_INSTALL_PACKAGES AppOp allowance", Icons.Rounded.InstallMobile, vault.warningContainer, vault.onWarningContainer),
        SpecialDataRestoreItem("Display over other apps", "SYSTEM_ALERT_WINDOW overlay permission", Icons.Rounded.Layers, cs.primaryContainer, cs.onPrimaryContainer),
        SpecialDataRestoreItem("Modify system settings", "WRITE_SETTINGS AppOp state", Icons.Rounded.SettingsSuggest, cs.secondaryContainer, cs.onSecondaryContainer),
        SpecialDataRestoreItem("Battery optimization mode", "Unrestricted / optimized Doze whitelist status", Icons.Rounded.BatteryChargingFull, vault.verifiedContainer, vault.onVerifiedContainer),
        SpecialDataRestoreItem("Network access modes", "Background data restriction & metered whitelist", Icons.Rounded.Wifi, cs.tertiaryContainer, cs.onTertiaryContainer),
        SpecialDataRestoreItem("All files access", "MANAGE_EXTERNAL_STORAGE AppOp grant", Icons.Rounded.FolderOpen, vault.warningContainer, vault.onWarningContainer),
        SpecialDataRestoreItem("Alarms and reminders", "SCHEDULE_EXACT_ALARM exact timing permission", Icons.Rounded.Alarm, cs.primaryContainer, cs.onPrimaryContainer),
        SpecialDataRestoreItem("Other system modes", "Picture-in-Picture, unrestricted data, and AppOps flags", Icons.Rounded.Tune, cs.secondaryContainer, cs.onSecondaryContainer),
        SpecialDataRestoreItem("Magisk Hide / DenyList mode", "Root hiding / DenyList package membership", Icons.Rounded.Shield, vault.dangerContainer, vault.onDangerContainer)
    )

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Restore special data",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("special_data_catalog_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Top toggle cards
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Restore special data",
                        subtitle = "Note: May work only on Pixel stock ROMs or AOSP based custom ROMs",
                        icon = Icons.Rounded.Tune,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        toggleChecked = config.restoreSpecialDataDefault,
                        onToggleChange = { enabled ->
                            onUpdateConfig { it.copy(restoreSpecialDataDefault = enabled) }
                        },
                        modifier = Modifier.testTag("switch_restore_special_data")
                    )
                    ConnectedGroupItem(
                        title = "Restore Magisk Hide / DenyList",
                        subtitle = if (isRooted) "Re-apply Magisk DenyList entries on restore"
                        else "Requires Root · Re-apply Magisk DenyList entries on restore",
                        icon = Icons.Rounded.Shield,
                        iconBg = vault.dangerContainer,
                        iconTint = vault.onDangerContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        enabled = isRooted,
                        toggleChecked = config.includeMagiskDenyList,
                        onToggleChange = { enabled ->
                            onUpdateConfig { it.copy(includeMagiskDenyList = enabled) }
                        },
                        modifier = Modifier.testTag("switch_restore_magisk_denylist")
                    )
                }
            }

            // WHAT GETS RESTORED card
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(vertical = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "WHAT GETS RESTORED",
                            style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.9.sp),
                            fontWeight = FontWeight.Bold,
                            color = cs.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                        items.forEachIndexed { idx, entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = entry.containerColor,
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = entry.icon,
                                            contentDescription = null,
                                            tint = entry.contentColor,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = entry.title,
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = entry.description,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                            if (idx < items.lastIndex) {
                                HorizontalDivider(
                                    color = cs.outlineVariant.copy(alpha = 0.25f),
                                    thickness = 0.5.dp,
                                    modifier = Modifier.padding(start = 68.dp, end = 16.dp)
                                )
                            }
                        }
                    }
                }
            }
            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }
}

/**
 * Per-part Backup Size Limits screen (Material 3).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun BackupSizeLimitsScreen(
    limits: PerPartSizeLimits,
    onSaveLimits: (PerPartSizeLimits) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    var dataMb by remember(limits) { mutableStateOf(if (limits.dataMb > 0) limits.dataMb.toString() else "") }
    var externalMb by remember(limits) { mutableStateOf(if (limits.externalMb > 0) limits.externalMb.toString() else "") }
    var mediaMb by remember(limits) { mutableStateOf(if (limits.mediaMb > 0) limits.mediaMb.toString() else "") }
    var obbMb by remember(limits) { mutableStateOf(if (limits.obbMb > 0) limits.obbMb.toString() else "") }

    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val saveAction = {
        onSaveLimits(
            PerPartSizeLimits(
                dataMb = dataMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                externalMb = externalMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                mediaMb = mediaMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                obbMb = obbMb.toIntOrNull()?.coerceAtLeast(0) ?: 0
            )
        )
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "App size limits",
                subtitle = "Skip oversized folders automatically",
                onBack = onBack,
                actions = {
                    FilledTonalButton(
                        onClick = saveAction,
                        shape = CircleShape,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .testTag("size_limits_save")
                    ) {
                        Text("Save")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                FriendlyInfoBanner(
                    icon = Icons.Rounded.DataUsage,
                    title = "Prevent huge backups from filling storage",
                    subtitle = "Any app data part larger than your limit is safely skipped during backup. Leave blank for no limit."
                )
            }

            item {
                SectionHeader(title = "Quick presets")
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(
                        "Unlimited" to "",
                        "250 MB" to "250",
                        "500 MB" to "500",
                        "1 GB" to "1024",
                        "2 GB" to "2048"
                    ).forEach { (label, valStr) ->
                        val active = dataMb == valStr && externalMb == valStr && mediaMb == valStr && obbMb == valStr
                        FilterChip(
                            selected = active,
                            onClick = {
                                dataMb = valStr
                                externalMb = valStr
                                mediaMb = valStr
                                obbMb = valStr
                            },
                            label = { Text(label) }
                        )
                    }
                }
            }

            item {
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    OutlinedTextField(
                        value = dataMb,
                        onValueChange = { dataMb = it.filter(Char::isDigit) },
                        label = { Text("Private app data limit (MB)") },
                        placeholder = { Text("Unlimited") },
                        leadingIcon = { Icon(Icons.Rounded.Storage, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = externalMb,
                        onValueChange = { externalMb = it.filter(Char::isDigit) },
                        label = { Text("External data (Android/data) limit (MB)") },
                        placeholder = { Text("Unlimited") },
                        leadingIcon = { Icon(Icons.Rounded.FolderOpen, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = mediaMb,
                        onValueChange = { mediaMb = it.filter(Char::isDigit) },
                        label = { Text("App media (Android/media) limit (MB)") },
                        placeholder = { Text("Unlimited") },
                        leadingIcon = { Icon(Icons.Rounded.PermMedia, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = obbMb,
                        onValueChange = { obbMb = it.filter(Char::isDigit) },
                        label = { Text("Game expansion files (OBB) limit (MB)") },
                        placeholder = { Text("Unlimited") },
                        leadingIcon = { Icon(Icons.Rounded.SportsEsports, contentDescription = null) },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = { dataMb = ""; externalMb = ""; mediaMb = ""; obbMb = "" },
                            shape = CircleShape,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Reset all")
                        }
                        Button(
                            onClick = saveAction,
                            shape = CircleShape,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Text("Save limits")
                        }
                    }
                }
            }

            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }
}
