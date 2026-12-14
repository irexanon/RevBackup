package com.revbackup.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*

/**
 * Encryption & Historical Password Keyring management screen.
 * Rotated passwords are automatically archived so older encrypted backups decrypt transparently.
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
    var newGlobalPass by remember { mutableStateOf("") }
    var newOldPass by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Encryption & Keyring") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("keyring_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.Key, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("Active Encryption Passphrase", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            if (globalPassSet) "Active global passphrase is set. Changing it automatically saves the previous passphrase into the Old Passwords Keyring."
                            else "No global passphrase configured. Set one to encrypt backups with AES-256-GCM (RVB2).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedTextField(
                            value = newGlobalPass,
                            onValueChange = { newGlobalPass = it },
                            label = { Text("New global passphrase") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("keyring_global_pass_input")
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    onSetGlobalPassphrase(newGlobalPass)
                                    newGlobalPass = ""
                                },
                                enabled = newGlobalPass.isNotBlank(),
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("keyring_save_global")
                            ) {
                                Text("Save Passphrase")
                            }
                            if (globalPassSet) {
                                OutlinedButton(
                                    onClick = { onSetGlobalPassphrase("") },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Text("Clear")
                                }
                            }
                        }
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Encrypt app backups by default", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text("Automatically seal new backups using the active passphrase", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(
                                checked = config.encryptDataDefault,
                                onCheckedChange = { checked -> onUpdateConfig { it.copy(encryptDataDefault = checked) } }
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Old Passwords Keyring (${oldPasswords.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            if (oldPasswords.isNotEmpty()) {
                                TextButton(onClick = onClearOldPasswords) { Text("Clear All") }
                            }
                        }
                        Text(
                            "Tried automatically during restore and offline inspection if the active password does not match an older backup.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = newOldPass,
                                onValueChange = { newOldPass = it },
                                label = { Text("Add previous passphrase") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.weight(1f).testTag("keyring_old_pass_input")
                            )
                            FilledTonalButton(
                                onClick = {
                                    onAddOldPassword(newOldPass)
                                    newOldPass = ""
                                },
                                enabled = newOldPass.isNotBlank(),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("keyring_add_old_btn")
                            ) {
                                Text("Add")
                            }
                        }
                    }
                }
            }

            itemsIndexed(oldPasswords) { index, pwd ->
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column {
                            Text("Historical Key #${index + 1}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                            Text("•••••• (${pwd.length} chars)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { onRemoveOldPassword(index) }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove historical password")
                        }
                    }
                }
            }
        }
    }
}

/**
 * Multiple-Backup Strategy selector + Safe Bulk Delete screen.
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
    var showBulkDeleteSheet by remember { mutableStateOf(false) }
    var keepProtected by remember { mutableStateOf(true) }
    var keepLatest by remember { mutableStateOf(true) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Multiple Backups & Cleanup") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("multi_backup_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text("Snapshot Strategy", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            items(MultipleBackupStrategy.entries) { strat ->
                val selected = config.multipleBackupStrategy == strat
                Card(
                    onClick = { onUpdateConfig { it.copy(multipleBackupStrategy = strat) } },
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
                    )
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        RadioButton(selected = selected, onClick = null)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(strat.label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(strat.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Retention Limits", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("Max snapshots per app: ${config.autoBackupKeep}", style = MaterialTheme.typography.bodyMedium)
                        Slider(
                            value = config.autoBackupKeep.coerceIn(1, 20).toFloat(),
                            onValueChange = { v -> onUpdateConfig { it.copy(autoBackupKeep = v.toInt().coerceIn(1, 20)) } },
                            valueRange = 1f..20f,
                            steps = 18
                        )
                        Text(
                            if (config.maxBackupAgeDays <= 0) "Max snapshot age: Unlimited"
                            else "Prune older than: ${config.maxBackupAgeDays} day(s)",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = config.maxBackupAgeDays.coerceIn(0, 90).toFloat(),
                            onValueChange = { v -> onUpdateConfig { it.copy(maxBackupAgeDays = v.toInt()) } },
                            valueRange = 0f..90f
                        )
                    }
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Safe Bulk Backup Cleanup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "$totalBackupsCount local app snapshot(s) currently indexed. Safely delete older copies while keeping protected/pinned and latest snapshots.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(
                            onClick = { showBulkDeleteSheet = true },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("open_bulk_delete_sheet")
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Bulk Delete Backups…")
                        }
                    }
                }
            }
        }
    }

    if (showBulkDeleteSheet) {
        ModalBottomSheet(
            onDismissRequest = { showBulkDeleteSheet = false },
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Bulk Delete Options", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Keep protected & pinned backups", fontWeight = FontWeight.Medium)
                        Text("Never remove locked or starred snapshots", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = keepProtected, onCheckedChange = { keepProtected = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Keep latest backup per app", fontWeight = FontWeight.Medium)
                        Text("Only delete older historical snapshots", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = keepLatest, onCheckedChange = { keepLatest = it })
                }
                Button(
                    onClick = {
                        showBulkDeleteSheet = false
                        onBulkDelete(BulkDeleteOptions(keepProtected = keepProtected, keepLatest = keepLatest))
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("confirm_bulk_delete")
                ) {
                    Text("Run Bulk Delete")
                }
            }
        }
    }
}

/**
 * 13-item Special Data Catalog + Root Restore Controls (Downgrade, Play Store Installer, Magisk DenyList).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpecialDataCatalogScreen(
    config: AppEngineConfig,
    isRooted: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onBack: () -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Special Data & Restore Rules") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("special_catalog_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("Restore & Root Behavior", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        ToggleSettingRow(
                            title = "Allow batch APK downgrades",
                            subtitle = "Automatically permit restoring older app versions in batch restore",
                            checked = config.allowBatchApkDowngrades,
                            onCheckedChange = { v -> onUpdateConfig { it.copy(allowBatchApkDowngrades = v) } }
                        )
                        ToggleSettingRow(
                            title = "In-place APK downgrade (pm install -r -d)",
                            subtitle = "Attempts downgrade without uninstalling first; falls back with safety snapshot",
                            checked = config.inPlaceApkDowngrades,
                            onCheckedChange = { v -> onUpdateConfig { it.copy(inPlaceApkDowngrades = v) } }
                        )
                        ToggleSettingRow(
                            title = "Force Play Store installer metadata",
                            subtitle = "Sets installer package to com.android.vending on rooted restores",
                            checked = config.forcePlayStoreInstaller,
                            enabled = isRooted,
                            onCheckedChange = { v -> onUpdateConfig { it.copy(forcePlayStoreInstaller = v) } }
                        )
                        ToggleSettingRow(
                            title = "Include Magisk DenyList state",
                            subtitle = "Captures and restores Magisk DenyList membership per app",
                            checked = config.includeMagiskDenyList,
                            enabled = isRooted,
                            onCheckedChange = { v -> onUpdateConfig { it.copy(includeMagiskDenyList = v) } }
                        )
                    }
                }
            }

            item {
                Text(
                    "Special Data Catalog (${SpecialDataCatalog.ALL_ITEMS.size} items)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            items(SpecialDataCatalog.ALL_ITEMS, key = { it.id }) { item ->
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(
                            if (item.requiresRoot) Icons.Rounded.AdminPanelSettings else Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = if (item.requiresRoot && !isRooted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (item.requiresRoot) {
                                    AssistChip(onClick = {}, label = { Text("Root", style = MaterialTheme.typography.labelSmall) })
                                }
                            }
                            Text(item.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Per-part MiB Backup Size Limits screen (data, external, media, obb).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupSizeLimitsScreen(
    limits: PerPartSizeLimits,
    onSaveLimits: (PerPartSizeLimits) -> Unit,
    onBack: () -> Unit
) {
    var dataMb by remember(limits) { mutableStateOf(if (limits.dataMb > 0) limits.dataMb.toString() else "") }
    var externalMb by remember(limits) { mutableStateOf(if (limits.externalMb > 0) limits.externalMb.toString() else "") }
    var mediaMb by remember(limits) { mutableStateOf(if (limits.mediaMb > 0) limits.mediaMb.toString() else "") }
    var obbMb by remember(limits) { mutableStateOf(if (limits.obbMb > 0) limits.obbMb.toString() else "") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Backup Size Limits") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("size_limits_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            onSaveLimits(
                                PerPartSizeLimits(
                                    dataMb = dataMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                                    externalMb = externalMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                                    mediaMb = mediaMb.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                                    obbMb = obbMb.toIntOrNull()?.coerceAtLeast(0) ?: 0
                                )
                            )
                            onBack()
                        },
                        modifier = Modifier.testTag("size_limits_save")
                    ) {
                        Text("Save", fontWeight = FontWeight.SemiBold)
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                "Skip individual app data parts that exceed your MiB cap during backup. Leave blank or 0 for unlimited.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedTextField(
                value = dataMb,
                onValueChange = { dataMb = it.filter(Char::isDigit) },
                label = { Text("Private Data limit (MiB)") },
                placeholder = { Text("0 = Unlimited") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = externalMb,
                onValueChange = { externalMb = it.filter(Char::isDigit) },
                label = { Text("External Data (Android/data) limit (MiB)") },
                placeholder = { Text("0 = Unlimited") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = mediaMb,
                onValueChange = { mediaMb = it.filter(Char::isDigit) },
                label = { Text("Media (Android/media) limit (MiB)") },
                placeholder = { Text("0 = Unlimited") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = obbMb,
                onValueChange = { obbMb = it.filter(Char::isDigit) },
                label = { Text("OBB Expansion limit (MiB)") },
                placeholder = { Text("0 = Unlimited") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedButton(
                onClick = {
                    dataMb = ""; externalMb = ""; mediaMb = ""; obbMb = ""
                },
                modifier = Modifier.align(Alignment.End)
            ) {
                Text("Reset All to Unlimited")
            }
        }
    }
}

@Composable
private fun ToggleSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
    }
}
