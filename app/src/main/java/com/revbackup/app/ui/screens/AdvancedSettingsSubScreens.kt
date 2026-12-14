package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.core.model.*

/**
 * Backup Password & Previous Passwords Keyring screen (Material 3).
 * Changing the active password automatically saves the old password so older backups still restore seamlessly.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EncryptionKeyringScreen(
    globalPassSet: Boolean,
    oldPasswords: List<String>,
    config: AppEngineConfig,
    onSetGlobalPassphrase: (String) -> Unit,
    onAddOldPassword: (String) -> Unit,
    onRemoveOldPassword: (Int) -> Unit,
    onClearOldPasswords: () -> Unit,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var newGlobalPass by remember { mutableStateOf("") }
    var newOldPass by remember { mutableStateOf("") }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Password & keyring",
                subtitle = "Protect backups and unlock older ones",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                VaultCard(containerColor = cs.surfaceContainerLow) {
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
                                    .clip(CircleShape)
                                    .background(if (globalPassSet) vault.verifiedContainer else cs.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (globalPassSet) Icons.Rounded.VerifiedUser else Icons.Rounded.Key,
                                    contentDescription = null,
                                    tint = if (globalPassSet) vault.onVerifiedContainer else cs.onPrimaryContainer
                                )
                            }
                            Column {
                                Text(
                                    text = "Main backup password",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (globalPassSet) "Active · Old passwords are kept automatically" else "Not set yet",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                        StatusPill(
                            text = if (globalPassSet) "Active" else "Off",
                            color = if (globalPassSet) vault.onVerifiedContainer else cs.onSurfaceVariant,
                            containerColor = if (globalPassSet) vault.verifiedContainer else cs.surfaceContainerHighest
                        )
                    }

                    Text(
                        text = if (globalPassSet) {
                            "When you change your main password, your previous password is saved to the keyring below so older backups still restore without asking."
                        } else {
                            "Set a password to encrypt your backups with strong AES-256 protection."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )

                    SecretTextField(
                        value = newGlobalPass,
                        onValueChange = { newGlobalPass = it },
                        label = if (globalPassSet) "New backup password" else "Create backup password",
                        supportingText = "Choose a password you can remember",
                        modifier = Modifier.testTag("keyring_global_pass_input")
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = {
                                onSetGlobalPassphrase(newGlobalPass)
                                newGlobalPass = ""
                            },
                            enabled = newGlobalPass.isNotBlank(),
                            shape = CircleShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("keyring_save_global")
                        ) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (globalPassSet) "Update password" else "Save password")
                        }
                        if (globalPassSet) {
                            OutlinedButton(
                                onClick = { onSetGlobalPassphrase("") },
                                shape = CircleShape,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("Remove")
                            }
                        }
                    }

                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                "Encrypt new app backups automatically",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                "Lock app data with your main password on every backup",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        RevBackupSwitch(
                            checked = config.encryptDataDefault,
                            onCheckedChange = { checked -> onUpdateConfig { it.copy(encryptDataDefault = checked) } }
                        )
                    }
                }
            }

            item {
                SectionHeader(
                    title = "Previous passwords (${oldPasswords.size})",
                    trailing = if (oldPasswords.isNotEmpty()) {
                        {
                            TextButton(onClick = onClearOldPasswords) {
                                Text("Clear all")
                            }
                        }
                    } else null
                )
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Text(
                        text = "If an older backup was locked with an earlier password, RevBackup tries these automatically during restore.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SecretTextField(
                            value = newOldPass,
                            onValueChange = { newOldPass = it },
                            label = "Add an older password",
                            modifier = Modifier
                                .weight(1f)
                                .testTag("keyring_old_pass_input")
                        )
                        FilledTonalButton(
                            onClick = {
                                onAddOldPassword(newOldPass)
                                newOldPass = ""
                            },
                            enabled = newOldPass.isNotBlank(),
                            shape = CircleShape,
                            modifier = Modifier
                                .heightIn(min = 52.dp)
                                .testTag("keyring_add_old_btn")
                        ) {
                            Text("Add")
                        }
                    }
                }
            }

            if (oldPasswords.isEmpty()) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.VpnKey,
                        title = "No older passwords saved yet",
                        subtitle = "Whenever you update your main password, the old one will appear here automatically."
                    )
                }
            } else {
                itemsIndexed(oldPasswords) { index, pwd ->
                    val pos = when {
                        oldPasswords.size == 1 -> ConnectedGroupPosition.SINGLE
                        index == 0 -> ConnectedGroupPosition.TOP
                        index == oldPasswords.lastIndex -> ConnectedGroupPosition.BOTTOM
                        else -> ConnectedGroupPosition.MIDDLE
                    }
                    ConnectedGroupItem(
                        title = "Saved password #${index + 1}",
                        subtitle = "•••••• · ${pwd.length} characters",
                        icon = Icons.Rounded.VpnKey,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = pos,
                        trailing = {
                            IconButton(
                                onClick = { onRemoveOldPassword(index) },
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Icon(
                                    Icons.Rounded.DeleteOutline,
                                    contentDescription = "Remove saved password",
                                    tint = cs.error
                                )
                            }
                        }
                    )
                }
            }

            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }
}

/**
 * Backup Versions & Cleanup screen (Material 3).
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
    var showBulkDeleteSheet by remember { mutableStateOf(false) }
    var keepProtected by remember { mutableStateOf(true) }
    var keepLatest by remember { mutableStateOf(true) }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Backup versions & cleanup",
                subtitle = "How multiple backups per app are kept",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                SectionHeader(title = "When backing up an app again")
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MultipleBackupStrategy.entries.forEach { strat ->
                        val selected = config.multipleBackupStrategy == strat
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .clickable { onUpdateConfig { it.copy(multipleBackupStrategy = strat) } },
                            shape = RoundedCornerShape(20.dp),
                            color = if (selected) cs.primaryContainer else cs.surfaceContainerLow,
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) cs.primary else cs.outlineVariant.copy(alpha = 0.4f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strat.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) cs.onPrimaryContainer else cs.onSurface
                                    )
                                    Text(
                                        text = strat.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (selected) cs.onPrimaryContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                SectionHeader(title = "Automatic retention limits")
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Copies to keep per app", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        StatusPill(
                            text = "${config.autoBackupKeep} max",
                            color = cs.onPrimaryContainer,
                            containerColor = cs.primaryContainer
                        )
                    }
                    Slider(
                        value = config.autoBackupKeep.coerceIn(1, 20).toFloat(),
                        onValueChange = { v -> onUpdateConfig { it.copy(autoBackupKeep = v.toInt().coerceIn(1, 20)) } },
                        valueRange = 1f..20f,
                        steps = 18
                    )
                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Remove backups older than", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        StatusPill(
                            text = if (config.maxBackupAgeDays <= 0) "Never" else "${config.maxBackupAgeDays} days",
                            color = cs.onSecondaryContainer,
                            containerColor = cs.secondaryContainer
                        )
                    }
                    Slider(
                        value = config.maxBackupAgeDays.coerceIn(0, 90).toFloat(),
                        onValueChange = { v -> onUpdateConfig { it.copy(maxBackupAgeDays = v.toInt()) } },
                        valueRange = 0f..90f
                    )
                }
            }

            item {
                SectionHeader(title = "Clean up old copies")
                VaultCard(containerColor = vault.dangerContainer.copy(alpha = 0.42f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(vault.dangerContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null, tint = vault.onDangerContainer)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Safe bulk delete", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "$totalBackupsCount local app backup(s) found. Free space while keeping your latest and pinned backups safe.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = { showBulkDeleteSheet = true },
                        colors = ButtonDefaults.buttonColors(containerColor = cs.error),
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("open_bulk_delete_sheet")
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Clean up old backups")
                    }
                }
            }

            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }

    if (showBulkDeleteSheet) {
        ModalBottomSheet(
            onDismissRequest = { showBulkDeleteSheet = false },
            containerColor = cs.surfaceContainerLow,
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Clean up old backups", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "Choose what to protect before deleting older backup copies from storage.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
                ConnectedGroupItem(
                    title = "Keep protected & pinned backups",
                    subtitle = "Never delete locked or starred snapshots",
                    icon = Icons.Rounded.PushPin,
                    iconBg = vault.verifiedContainer,
                    iconTint = vault.onVerifiedContainer,
                    position = ConnectedGroupPosition.TOP,
                    trailing = {
                        RevBackupSwitch(checked = keepProtected, onCheckedChange = { keepProtected = it })
                    }
                )
                ConnectedGroupItem(
                    title = "Keep latest backup per app",
                    subtitle = "Only remove older historical versions",
                    icon = Icons.Rounded.History,
                    iconBg = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    trailing = {
                        RevBackupSwitch(checked = keepLatest, onCheckedChange = { keepLatest = it })
                    }
                )
                Button(
                    onClick = {
                        showBulkDeleteSheet = false
                        onBulkDelete(BulkDeleteOptions(keepProtected = keepProtected, keepLatest = keepLatest))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error),
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .testTag("confirm_bulk_delete")
                ) {
                    Text("Delete old backups")
                }
            }
        }
    }
}

/**
 * Restore Rules & Extra Data Catalog screen (Material 3).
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

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Restore rules & extra data",
                subtitle = "App restore behavior and system items",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                SectionHeader(title = "App restore options")
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Allow restoring older app versions",
                        subtitle = "Permit downgrading apps during batch restore",
                        icon = Icons.Rounded.History,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.allowBatchApkDowngrades,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(allowBatchApkDowngrades = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Downgrade without uninstalling",
                        subtitle = "Keeps existing app data safe when rolling back a version",
                        icon = Icons.Rounded.Restore,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.inPlaceApkDowngrades,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(inPlaceApkDowngrades = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Mark restored apps as Play Store",
                        subtitle = if (isRooted) "Helps apps that check whether they came from Google Play" else "Requires root access",
                        icon = Icons.Rounded.Shop,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.forcePlayStoreInstaller,
                                enabled = isRooted,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(forcePlayStoreInstaller = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Save Magisk DenyList state",
                        subtitle = if (isRooted) "Remember and restore root-hiding status per app" else "Requires root access",
                        icon = Icons.Rounded.Shield,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.includeMagiskDenyList,
                                enabled = isRooted,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(includeMagiskDenyList = v) } }
                            )
                        }
                    )
                }
            }

            item {
                SectionHeader(title = "Supported extra data (${SpecialDataCatalog.ALL_ITEMS.size})")
            }

            itemsIndexed(SpecialDataCatalog.ALL_ITEMS, key = { _, it -> it.id }) { idx, item ->
                val pos = when {
                    SpecialDataCatalog.ALL_ITEMS.size == 1 -> ConnectedGroupPosition.SINGLE
                    idx == 0 -> ConnectedGroupPosition.TOP
                    idx == SpecialDataCatalog.ALL_ITEMS.lastIndex -> ConnectedGroupPosition.BOTTOM
                    else -> ConnectedGroupPosition.MIDDLE
                }
                val available = !item.requiresRoot || isRooted
                ConnectedGroupItem(
                    title = item.title,
                    subtitle = item.description,
                    icon = if (item.requiresRoot) Icons.Rounded.AdminPanelSettings else Icons.Rounded.Tune,
                    iconBg = if (available) cs.primaryContainer else cs.surfaceContainerHighest,
                    iconTint = if (available) cs.onPrimaryContainer else cs.onSurfaceVariant,
                    position = pos,
                    trailing = {
                        StatusPill(
                            text = if (item.requiresRoot) "Root" else "Ready",
                            color = if (item.requiresRoot) {
                                if (isRooted) vault.onVerifiedContainer else cs.onSurfaceVariant
                            } else {
                                vault.onVerifiedContainer
                            },
                            containerColor = if (item.requiresRoot) {
                                if (isRooted) vault.verifiedContainer else cs.surfaceContainerHighest
                            } else {
                                vault.verifiedContainer
                            }
                        )
                    }
                )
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

    val saveAction = {
        onSaveLimits(
            PerPartSizeLimits(
                dataMb = dataMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                externalMb = externalMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                mediaMb = mediaMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                obbMb = obbMb.toIntOrNull()?.coerceAtLeast(0) ?: 0
            )
        )
        onBack()
    }

    Scaffold(
        containerColor = cs.surface,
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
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
