package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PhoneCallback
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily

@Composable
fun AppBackupSettingsScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    presets: List<BackupPreset>,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSavePreset: (String, List<String>) -> Unit,
    onDeletePreset: (String) -> Unit,
    onSaveProfile: (BackupConfigProfile) -> Unit = {},
    onDeleteProfile: (String) -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var newPresetName by remember { mutableStateOf("") }
    var newPresetItems by remember { mutableStateOf(setOf("apk", "data", "permissions")) }
    var newProfileName by remember { mutableStateOf("") }
    // (name, delete action) awaiting confirmation
    var pendingDelete by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var showSpoofPkgDialog by remember { mutableStateOf(false) }
    val onOpenSpoofPkgDialog: () -> Unit = { showSpoofPkgDialog = true }

    pendingDelete?.let { (name, delete) ->
        DestructiveConfirmDialog(
            title = "Delete $name?",
            message = "This cannot be undone. Your backups are not affected.",
            confirmLabel = "Delete",
            onConfirm = {
                delete()
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }

    if (showSpoofPkgDialog) {
        var spoofPkg by remember(config.spoofInstallerPkg) { mutableStateOf(config.spoofInstallerPkg) }
        AlertDialog(
            onDismissRequest = { showSpoofPkgDialog = false },
            title = { Text("Installer package ID") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("com.android.vending" to "Play Store", "com.aurora.store" to "Aurora Store").forEach { (pkg, lbl) ->
                            item { FilterChip(selected = spoofPkg == pkg, onClick = { spoofPkg = pkg }, label = { Text(lbl) }) }
                        }
                    }
                    OutlinedTextField(
                        value = spoofPkg,
                        onValueChange = { spoofPkg = it },
                        label = { Text("Package ID") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = spoofPkg.isNotBlank(),
                    onClick = {
                        onUpdateConfig { it.copy(spoofInstallerPkg = spoofPkg.trim()) }
                        showSpoofPkgDialog = false
                    }
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showSpoofPkgDialog = false }) { Text("Cancel") } }
        )
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Apps backups",
                subtitle = "Defaults, compression, presets & retention",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_apps_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {

            // Default Backup Mode (RevCore parity)
            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Default backup mode", style = MaterialTheme.typography.titleSmall)
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            val modes = listOf("full" to "Full", "snapshot" to "Snapshot", "mirror" to "Mirror")
                            modes.forEachIndexed { idx, (key, lbl) ->
                                SegmentedButton(
                                    selected = config.defaultBackupMode == key,
                                    onClick = { onUpdateConfig { it.copy(defaultBackupMode = key) } },
                                    shape = SegmentedButtonDefaults.itemShape(idx, modes.size)
                                ) { Text(lbl, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }

                        Text("Compression level", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(CompressionCodec.entries) { codec ->
                                FilterChip(
                                    selected = config.compression.equals(codec.apiKey, ignoreCase = true),
                                    onClick = { onUpdateConfig { it.copy(compression = codec.apiKey) } },
                                    label = { Text(codec.label) }
                                )
                            }
                        }

                        Text("Cloud transfer network", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 4.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val policies = listOf("any" to "Wi-Fi & Mobile", "wifi" to "Wi-Fi only", "mobile" to "Mobile only", "off" to "Offline only")
                            items(policies) { (k, lbl) ->
                                FilterChip(
                                    selected = config.networkPolicy == k,
                                    onClick = { onUpdateConfig { it.copy(networkPolicy = k) } },
                                    label = { Text(lbl) }
                                )
                            }
                        }
                    }
                }
            }

            // Reusable Backup Config Profiles (mode + compression + encryption + retention)
            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Reusable backup profiles", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Save current mode (${config.defaultBackupMode}), compression (${config.compression}), retention (${config.autoBackupKeep}), and encryption as a named profile.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        config.backupProfiles.forEach { prof ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(prof.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        "${prof.mode} · ${prof.compression} · keep ${prof.keepCount}${if (prof.encryptData) " · encrypted" else ""}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        onUpdateConfig {
                                            it.copy(
                                                defaultBackupMode = prof.mode,
                                                compression = prof.compression,
                                                autoBackupKeep = prof.keepCount,
                                                encryptDataDefault = prof.encryptData
                                            )
                                        }
                                    }
                                ) { Text("Apply") }
                                IconButton(onClick = { pendingDelete = "this profile" to { onDeleteProfile(prof.id) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete profile", tint = vault.danger)
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = newProfileName,
                                onValueChange = { newProfileName = it },
                                label = { Text("Profile name") },
                                placeholder = { Text("e.g. Nightly Snapshot") },
                                singleLine = true,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.weight(1f).testTag("backup_profile_name_input")
                            )
                            FilledTonalButton(
                                onClick = {
                                    val clean = newProfileName.trim()
                                    if (clean.isNotBlank()) {
                                        onSaveProfile(
                                            BackupConfigProfile(
                                                id = "prof_${System.currentTimeMillis()}",
                                                name = clean,
                                                mode = config.defaultBackupMode,
                                                compression = config.compression,
                                                items = newPresetItems.toList(),
                                                keepCount = config.autoBackupKeep,
                                                encryptData = config.encryptDataDefault
                                            )
                                        )
                                        newProfileName = ""
                                    }
                                },
                                enabled = newProfileName.isNotBlank(),
                                modifier = Modifier.testTag("save_backup_profile_btn")
                            ) { Text("Save") }
                        }
                    }
                }
            }

            // Named Backup Presets (RevCore parity)
            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Backup presets", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Named sets of items you can apply in one tap when backing up apps.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        presets.forEach { preset ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(preset.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                    Text(
                                        preset.items.joinToString(" · ") { it.uppercase() },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { pendingDelete = "this preset" to { onDeletePreset(preset.id) } }) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete preset", tint = vault.danger)
                                }
                            }
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        OutlinedTextField(
                            value = newPresetName,
                            onValueChange = { newPresetName = it },
                            label = { Text("New preset name") },
                            placeholder = { Text("e.g. Banking Light") },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            val itemChoices = listOf(
                                "apk" to "APK",
                                "data" to "Data",
                                "data_de" to "Protected",
                                "external" to "External",
                                "obb" to "OBB",
                                "media" to "Media",
                                "permissions" to "Perms",
                                "profiles" to "ART Profiles"
                            )
                            items(itemChoices) { (k, lbl) ->
                                val selected = newPresetItems.contains(k)
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        newPresetItems = if (selected) newPresetItems - k else newPresetItems + k
                                    },
                                    label = { Text(lbl) }
                                )
                            }
                        }
                        Button(
                            onClick = {
                                onSavePreset(newPresetName, newPresetItems.toList())
                                newPresetName = ""
                            },
                            enabled = newPresetName.isNotBlank() && newPresetItems.isNotEmpty(),
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add preset")
                        }
                    }
                }
            }

            // Behavior & Safety Rules
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Verify backups automatically",
                        subtitle = "Validate SHA-256 manifest after every archive",
                        icon = Icons.Rounded.Verified,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.verifyByDefault,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(verifyByDefault = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Thermal cooldown pause",
                        subtitle = "Pause briefly between apps if device runs hot",
                        icon = Icons.Rounded.Thermostat,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.thermalThrottle,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(thermalThrottle = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Check free space first",
                        subtitle = "Preflight storage check before starting batch runs",
                        icon = Icons.Rounded.SdStorage,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.spacePreflight,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(spacePreflight = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Keep local copy on cloud uploads",
                        subtitle = "Retain an on-device copy after uploading remotely",
                        icon = Icons.Rounded.CopyAll,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.localCopy,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(localCopy = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Auto-prune manual backups",
                        subtitle = "Apply 'Keep last ${config.autoBackupKeep}' to manual runs too",
                        icon = Icons.Rounded.AutoDelete,
                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        position = if (overview.isRooted) ConnectedGroupPosition.MIDDLE else ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.manualKeep,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(manualKeep = v) } }
                            )
                        }
                    )

                    if (overview.isRooted) {
                        ConnectedGroupItem(
                            title = "Set Play Store as install source",
                            subtitle = "Link restored apps to ${config.spoofInstallerPkg} (tap to edit)",
                            icon = Icons.Rounded.Shop,
                            iconBg = vault.verifiedContainer,
                            iconTint = vault.onVerifiedContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            onClick = onOpenSpoofPkgDialog,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.spoofInstallerDefault,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(spoofInstallerDefault = v) } }
                                )
                            }
                        )
                        ConnectedGroupItem(
                            title = "Auto-backup on install & update",
                            subtitle = "Save newly updated apps automatically (keep ${config.autoBackupKeep})",
                            icon = Icons.Rounded.AutoMode,
                            iconBg = MaterialTheme.colorScheme.secondaryContainer,
                            iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.autoBackupOnInstall,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(autoBackupOnInstall = v) } }
                                )
                            }
                        )
                        ConnectedGroupItem(
                            title = "Include app cache folders",
                            subtitle = "Back up temporary cache directories too",
                            icon = Icons.Rounded.Cached,
                            iconBg = vault.warningContainer,
                            iconTint = vault.onWarningContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.includeCache,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(includeCache = v) } }
                                )
                            }
                        )
                        ConnectedGroupItem(
                            title = "Reopen app after single backup",
                            subtitle = "Relaunch foreground app paused for snapshot",
                            icon = Icons.Rounded.Replay,
                            iconBg = MaterialTheme.colorScheme.primaryContainer,
                            iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.relaunchApps,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(relaunchApps = v) } }
                                )
                            }
                        )
                        ConnectedGroupItem(
                            title = "Include Device ID (SSAID) by default",
                            subtitle = "Opt-in: rewrites app SSAID on restore (reboot required)",
                            icon = Icons.Rounded.Fingerprint,
                            iconBg = vault.dangerContainer,
                            iconTint = vault.onDangerContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.includeSsaidDefault,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(includeSsaidDefault = v) } }
                                )
                            }
                        )
                        ConnectedGroupItem(
                            title = "Include per-app network policy",
                            subtitle = "Opt-in: preserves ROM deny-network firewall flags",
                            icon = Icons.Rounded.Policy,
                            iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                            iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                            position = ConnectedGroupPosition.BOTTOM,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.includeNetpolicyDefault,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(includeNetpolicyDefault = v) } }
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun EncryptionSettingsScreen(
    isRooted: Boolean,
    config: AppEngineConfig,
    globalPassSet: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSetGlobalPassphrase: (String) -> Unit,
    onGenerateKeypair: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var showGlobalPassDialog by remember { mutableStateOf(false) }

    if (showGlobalPassDialog) {
        var newPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showGlobalPassDialog = false },
            title = { Text("Master default passphrase") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (globalPassSet) "Replace or clear your saved master passphrase." else "Automatically encrypts and unlocks backups when no per-app passphrase is set.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    SecretTextField(value = newPass, onValueChange = { newPass = it }, label = "Master passphrase")
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (globalPassSet) {
                        TextButton(onClick = {
                            onSetGlobalPassphrase("")
                            showGlobalPassDialog = false
                        }) { Text("Clear", color = vault.danger) }
                    }
                    Button(
                        enabled = newPass.isNotBlank(),
                        onClick = {
                            onSetGlobalPassphrase(newPass)
                            showGlobalPassDialog = false
                        }
                    ) { Text("Save") }
                }
            },
            dismissButton = { TextButton(onClick = { showGlobalPassDialog = false }) { Text("Cancel") } }
        )
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Default backup password",
                subtitle = "Portable age / AES-256-GCM encryption",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_encryption_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.VerifiedUser, contentDescription = null, tint = cs.primary)
                        Text(
                            text = "Uses standard portable age / AES-256-GCM encryption so archives can also be decrypted on desktop.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (isRooted) {
                        ConnectedGroupItem(
                            title = "Encrypt app data by default",
                            subtitle = "Protect /data/data & databases before writing",
                            icon = Icons.Rounded.EnhancedEncryption,
                            iconBg = vault.verifiedContainer,
                            iconTint = vault.onVerifiedContainer,
                            position = ConnectedGroupPosition.TOP,
                            trailing = {
                                RevBackupSwitch(
                                    checked = config.encryptDataDefault,
                                    onCheckedChange = { v -> onUpdateConfig { it.copy(encryptDataDefault = v) } }
                                )
                            }
                        )
                    }
                    ConnectedGroupItem(
                        title = "Encrypt APK packages by default",
                        subtitle = "Encrypt base and split APK archives too",
                        icon = Icons.Rounded.Lock,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = if (isRooted) ConnectedGroupPosition.MIDDLE else ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = config.encryptApkDefault,
                                onCheckedChange = { v -> onUpdateConfig { it.copy(encryptApkDefault = v) } }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Master default passphrase",
                        subtitle = if (globalPassSet) "Saved securely on device · Tap to change or clear" else "Optional: encrypt/unlock automatically without retyping",
                        icon = Icons.Rounded.Password,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = { showGlobalPassDialog = true }
                    )
                    ConnectedGroupItem(
                        title = "Device age keypair",
                        subtitle = if (config.hasAgeKeypair) config.agePublicKey.take(36) + "…" else "Generate portable X25519 age keypair",
                        icon = Icons.Rounded.VpnKey,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onGenerateKeypair
                    )
                }
            }
        }
    }
}

@Composable
fun ManageSpaceScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    susfsHintDismissed: Boolean,
    onDismissSusfsHint: () -> Unit,
    onRunMaintenance: (String) -> Unit,
    onResetEngineData: (Boolean, Boolean) -> Unit,
    onBack: () -> Unit,
    breakdown: com.revbackup.app.ui.viewmodel.VaultSpaceBreakdown? = null,
    onCleanCategory: (String) -> Unit = {},
    onOpenBulkDelete: () -> Unit = {}
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val total = (breakdown?.totalDeviceBytes?.takeIf { it > 0L } ?: overview.totalStorageBytes).coerceAtLeast(1L)
    val free = breakdown?.freeDeviceBytes ?: overview.freeStorageBytes
    val used = (total - free).coerceAtLeast(0L)
    val usedPct = ((used.toDouble() / total.toDouble()) * 100).toInt().coerceIn(0, 100)
    val vaultBytes = breakdown?.vaultTotalBytes ?: overview.backupsSizeBytes

    var confirmWipeCreds by remember { mutableStateOf(false) }
    var showResetDataDialog by remember { mutableStateOf(false) }
    var pendingCleanCat by remember { mutableStateOf<com.revbackup.app.ui.viewmodel.VaultSpaceCategory?>(null) }

    val categoryColors = remember(cs, vault) {
        mapOf(
            "apps" to cs.primary,
            "folders" to cs.tertiary,
            "messages" to cs.secondary,
            "calls" to vault.verified,
            "special" to vault.warning,
            "cache" to cs.outline
        )
    }
    val categoryIcons = remember {
        mapOf(
            "apps" to Icons.Rounded.Apps,
            "folders" to Icons.Rounded.FolderZip,
            "messages" to Icons.Rounded.Sms,
            "calls" to Icons.Rounded.Call,
            "special" to Icons.Rounded.Wallpaper,
            "cache" to Icons.Rounded.Cached
        )
    }

    if (confirmWipeCreds) {
        DestructiveConfirmDialog(
            title = "Clear saved passwords?",
            message = "Removes saved cloud passwords and your device encryption key. Existing backups and schedules are kept.",
            confirmLabel = "Clear",
            onConfirm = { onRunMaintenance("wipe-credentials"); confirmWipeCreds = false },
            onDismiss = { confirmWipeCreds = false }
        )
    }

    pendingCleanCat?.let { cat ->
        val isAppsPrune = cat.id == "apps"
        DestructiveConfirmDialog(
            title = if (isAppsPrune) "Prune older app snapshots?" else "Clean ${cat.title.lowercase()}?",
            message = if (isAppsPrune) {
                "Keeps the newest backup for every app and removes older unpinned duplicates to free up space."
            } else {
                "Removes ${cat.title.lowercase()} (${RevFormatters.formatBytes(cat.bytes)}) from this device."
            },
            confirmLabel = if (isAppsPrune) "Prune older" else "Clean",
            onConfirm = {
                onCleanCategory(cat.id)
                pendingCleanCat = null
            },
            onDismiss = { pendingCleanCat = null }
        )
    }

    if (showResetDataDialog) {
        var resetConfig by remember { mutableStateOf(true) }
        var resetBackups by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showResetDataDialog = false },
            title = { Text("Reset RevBackup data") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { resetConfig = !resetConfig },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Reset preferences, schedules & remotes", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        Checkbox(checked = resetConfig, onCheckedChange = { resetConfig = it })
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { resetBackups = !resetBackups },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Delete all local backups", style = MaterialTheme.typography.bodySmall, color = vault.danger, modifier = Modifier.weight(1f))
                        Checkbox(checked = resetBackups, onCheckedChange = { resetBackups = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = resetConfig || resetBackups,
                    colors = ButtonDefaults.buttonColors(containerColor = vault.danger),
                    onClick = {
                        onResetEngineData(resetConfig, resetBackups)
                        showResetDataDialog = false
                    }
                ) { Text("Reset") }
            },
            dismissButton = { TextButton(onClick = { showResetDataDialog = false }) { Text("Cancel") } }
        )
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Manage space",
                subtitle = "See what uses space & free up storage",
                onBack = onBack
            )
        }
    ) { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp)
                .testTag("settings_manage_space_screen"),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Swift-style Storage Hero with Segmented Category Bar
            VaultCard(
                containerColor = cs.surfaceContainer,
                shape = RoundedCornerShape(26.dp),
                contentPadding = PaddingValues(20.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                text = "RevBackup storage",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurfaceVariant
                            )
                            Text(
                                text = RevFormatters.formatBytes(vaultBytes + (breakdown?.cacheBytes ?: 0L)),
                                style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                                color = cs.onSurface
                            )
                            Text(
                                text = "${RevFormatters.formatBytes(free)} free of ${RevFormatters.formatBytes(total)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = vault.verified
                            )
                        }
                        StorageRingGauge(
                            progress = usedPct / 100f,
                            centerLabel = "$usedPct%",
                            subLabel = "Device",
                            size = 68.dp
                        )
                    }

                    // Multi-color segmented bar
                    val cats = breakdown?.categories.orEmpty()
                    val sumCatBytes = cats.sumOf { it.bytes }.coerceAtLeast(1L)
                    val nonEmptyCats = cats.filter { it.bytes > 0L }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(12.dp)
                            .clip(CircleShape)
                            .background(cs.surfaceContainerHighest),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        if (nonEmptyCats.isEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(cs.surfaceContainerHighest)
                            )
                        } else {
                            nonEmptyCats.forEach { cat ->
                                val weight = (cat.bytes.toFloat() / sumCatBytes.toFloat()).coerceAtLeast(0.04f)
                                Box(
                                    modifier = Modifier
                                        .weight(weight)
                                        .fillMaxHeight()
                                        .background(categoryColors[cat.id] ?: cs.primary)
                                )
                            }
                        }
                    }

                    if (nonEmptyCats.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            nonEmptyCats.take(4).forEach { cat ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(categoryColors[cat.id] ?: cs.primary)
                                    )
                                    Text(
                                        text = cat.title,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 2. Category Breakdown List (Swift Backup signature breakdown)
            val categories = breakdown?.categories.orEmpty()
            if (categories.isNotEmpty()) {
                SectionHeader(title = "Storage by category")
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    categories.forEachIndexed { idx, cat ->
                        val accent = categoryColors[cat.id] ?: cs.primary
                        val canClean = cat.bytes > 0L || cat.itemCount > 0
                        ConnectedGroupItem(
                            title = cat.title,
                            subtitle = "${RevFormatters.formatBytes(cat.bytes)} · ${cat.subtitle}",
                            icon = categoryIcons[cat.id] ?: Icons.Rounded.Folder,
                            iconBg = accent.copy(alpha = 0.16f),
                            iconTint = accent,
                            position = groupPositionFor(idx, categories.size),
                            trailing = {
                                if (canClean) {
                                    SwiftTonalPillButton(
                                        text = when (cat.id) {
                                            "apps" -> "Prune old"
                                            "cache" -> "Clear"
                                            else -> "Clean"
                                        },
                                        onClick = {
                                            if (cat.id == "cache") onCleanCategory("cache")
                                            else pendingCleanCat = cat
                                        }
                                    )
                                } else {
                                    Text(
                                        text = "Empty",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.onSurfaceVariant.copy(alpha = 0.65f)
                                    )
                                }
                            }
                        )
                    }
                }
            }

            if (overview.isRooted && !susfsHintDismissed) {
                FriendlyInfoBanner(
                    icon = Icons.Rounded.VisibilityOff,
                    title = "Tip: Hide backup folder with SUSFS",
                    subtitle = "Add ${config.backupsDir} to sus_path in KernelSU/SUSFS so banking apps cannot detect local backups.",
                    tint = vault.warning,
                    actionLabel = "Got it",
                    onAction = onDismissSusfsHint
                )
            }

            // 3. Cleanup & Maintenance Actions
            SectionHeader(title = "Cleanup & maintenance")
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                ConnectedGroupItem(
                    title = "Bulk delete old backups",
                    subtitle = "Delete by age, keep latest per app, or clean uninstalled apps",
                    icon = Icons.Rounded.AutoDelete,
                    iconBg = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = onOpenBulkDelete
                )
                ConnectedGroupItem(
                    title = "Clean leftover temporary files",
                    subtitle = "Remove incomplete files from interrupted backup runs",
                    icon = Icons.Rounded.CleaningServices,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { onRunMaintenance("boot-sweep") }
                )
                if (overview.isRooted) {
                    ConnectedGroupItem(
                        title = "Repair backup folder permissions",
                        subtitle = "Fix media visibility & permissions across user profiles",
                        icon = Icons.Rounded.FolderShared,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = { onRunMaintenance("sanitize") }
                    )
                }
                ConnectedGroupItem(
                    title = "Clear saved passwords & keys",
                    subtitle = "Removes cloud passwords & device key; keeps all backups",
                    icon = Icons.Rounded.KeyOff,
                    iconBg = vault.dangerContainer,
                    iconTint = vault.onDangerContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { confirmWipeCreds = true }
                )
                ConnectedGroupItem(
                    title = "Reset RevBackup data",
                    subtitle = "Reset settings or permanently delete all local backups",
                    icon = Icons.Rounded.RestartAlt,
                    iconBg = vault.dangerContainer,
                    iconTint = vault.onDangerContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = { showResetDataDialog = true }
                )
            }
        }
    }
}

@Composable
fun MessagesBackupSettingsScreen(
    includeMms: Boolean,
    includeRcs: Boolean,
    portableJson: Boolean,
    maxCount: Int,
    encrypt: Boolean,
    isRooted: Boolean,
    onSave: (includeMms: Boolean, includeRcs: Boolean, portableJson: Boolean, maxCount: Int, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var mms by remember(includeMms) { mutableStateOf(includeMms) }
    var rcs by remember(includeRcs) { mutableStateOf(includeRcs) }
    var json by remember(portableJson) { mutableStateOf(portableJson) }
    var limit by remember(maxCount) { mutableStateOf(maxCount) }
    var enc by remember(encrypt) { mutableStateOf(encrypt) }

    fun persist() = onSave(mms, rcs, json, limit, enc)

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Messages backups",
                subtitle = "SMS/MMS/RCS payload, retention & encryption",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_messages_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {

            if (!isRooted) {
                item {
                    FriendlyInfoBanner(
                        icon = Icons.Rounded.AdminPanelSettings,
                        title = "Root required for full MMS/RCS databases",
                        subtitle = "Standard mode exports portable SMS JSON where permitted; root unlocks raw Telephony & RCS databases.",
                        tint = vault.warning
                    )
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Include MMS media attachments",
                        subtitle = "Save photos, audio clips, and group MMS payloads",
                        icon = Icons.Rounded.PermMedia,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = mms,
                                onCheckedChange = { mms = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Include RCS chats (Root)",
                        subtitle = "Back up Google Messages RCS database tables",
                        icon = Icons.Rounded.Forum,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = rcs,
                                onCheckedChange = { rcs = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Portable JSON mirror",
                        subtitle = "Also save human-readable JSON for cross-ROM restore",
                        icon = Icons.Rounded.DataObject,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = json,
                                onCheckedChange = { json = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Encrypt message backups",
                        subtitle = "Protect message archives with your default password",
                        icon = Icons.Rounded.Lock,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            RevBackupSwitch(
                                checked = enc,
                                onCheckedChange = { enc = it; persist() }
                            )
                        }
                    )
                }
            }

            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Message backup limit", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Limit how many most-recent messages are stored per backup run.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val limits = listOf(0 to "All messages", 1000 to "Last 1,000", 5000 to "Last 5,000", 10000 to "Last 10,000")
                            items(limits) { (count, label) ->
                                FilterChip(
                                    selected = limit == count,
                                    onClick = { limit = count; persist() },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CallLogsBackupSettingsScreen(
    maxCount: Int,
    includeBlocked: Boolean,
    encrypt: Boolean,
    onSave: (maxCount: Int, includeBlocked: Boolean, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var limit by remember(maxCount) { mutableStateOf(maxCount) }
    var blocked by remember(includeBlocked) { mutableStateOf(includeBlocked) }
    var enc by remember(encrypt) { mutableStateOf(encrypt) }

    fun persist() = onSave(limit, blocked, enc)

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Call logs backups",
                subtitle = "Retention limits, blocked calls & encryption",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_call_logs_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {

            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Call history retention limit", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val limits = listOf(0 to "All calls", 500 to "Last 500", 1000 to "Last 1,000", 5000 to "Last 5,000")
                            items(limits) { (count, label) ->
                                FilterChip(
                                    selected = limit == count,
                                    onClick = { limit = count; persist() },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Include blocked & voicemail entries",
                        subtitle = "Keep rejected, missed, and carrier voicemail logs",
                        icon = Icons.AutoMirrored.Rounded.PhoneCallback,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = blocked,
                                onCheckedChange = { blocked = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Encrypt call log backups",
                        subtitle = "Encrypt exported call history archives automatically",
                        icon = Icons.Rounded.Lock,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            RevBackupSwitch(
                                checked = enc,
                                onCheckedChange = { enc = it; persist() }
                            )
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun FolderBackupSettingsScreen(
    config: AppEngineConfig,
    includeHidden: Boolean,
    skipCache: Boolean,
    preserveTimestamps: Boolean,
    encrypt: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSave: (includeHidden: Boolean, skipCache: Boolean, preserveTimestamps: Boolean, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var hidden by remember(includeHidden) { mutableStateOf(includeHidden) }
    var noCache by remember(skipCache) { mutableStateOf(skipCache) }
    var keepTs by remember(preserveTimestamps) { mutableStateOf(preserveTimestamps) }
    var enc by remember(encrypt) { mutableStateOf(encrypt) }

    fun persist() = onSave(hidden, noCache, keepTs, enc)

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Folder backups",
                subtitle = "Compression, dotfiles, cache & encryption",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_folders_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {

            item {
                VaultCard(contentPadding = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Archive compression", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(CompressionCodec.entries) { codec ->
                                FilterChip(
                                    selected = config.compression.equals(codec.apiKey, ignoreCase = true),
                                    onClick = { onUpdateConfig { it.copy(compression = codec.apiKey) } },
                                    label = { Text(codec.label) }
                                )
                            }
                        }
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Skip thumbnails & temp cache",
                        subtitle = "Exclude .thumbnails, cache, and temp files for faster runs",
                        icon = Icons.Rounded.CleaningServices,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            RevBackupSwitch(
                                checked = noCache,
                                onCheckedChange = { noCache = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Include hidden files (dotfiles)",
                        subtitle = "Back up files and folders starting with '.' (e.g. .nomedia)",
                        icon = Icons.Rounded.Visibility,
                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = hidden,
                                onCheckedChange = { hidden = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Preserve file timestamps",
                        subtitle = "Keep original modified dates on photos and documents",
                        icon = Icons.Rounded.Schedule,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            RevBackupSwitch(
                                checked = keepTs,
                                onCheckedChange = { keepTs = it; persist() }
                            )
                        }
                    )
                    ConnectedGroupItem(
                        title = "Encrypt folder archives",
                        subtitle = "Apply default encryption passphrase to folder backups",
                        icon = Icons.Rounded.Lock,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            RevBackupSwitch(
                                checked = enc,
                                onCheckedChange = { enc = it; persist() }
                            )
                        }
                    )
                }
            }
        }
    }
}

