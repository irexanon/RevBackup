package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*

@Composable
fun AppBackupSettingsScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    presets: List<BackupPreset>,
    showSystemApps: Boolean = false,
    leftSwipeActions: List<AppSwipeAction> = emptyList(),
    rightSwipeActions: List<AppSwipeAction> = emptyList(),
    onSetShowSystemApps: (Boolean) -> Unit = {},
    onOpenSwipeActions: () -> Unit = {},
    onOpenManageLabels: () -> Unit = {},
    onOpenCustomConfigs: () -> Unit = {},
    onOpenBlacklist: () -> Unit = {},
    onOpenMultipleBackups: () -> Unit = {},
    onOpenEncryption: () -> Unit = {},
    onOpenRestoreSpecialData: () -> Unit = {},
    onOpenSizeLimits: () -> Unit = {},
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSavePreset: (String, List<String>) -> Unit = { _, _ -> },
    onDeletePreset: (String) -> Unit = {},
    onSaveProfile: (BackupConfigProfile) -> Unit = {},
    onDeleteProfile: (String) -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var showCompressionDialog by remember { mutableStateOf(false) }
    var showRuntimePermsDialog by remember { mutableStateOf(false) }
    var showSsaidNoteDialog by remember { mutableStateOf(false) }

    val swipeSummary = remember(leftSwipeActions, rightSwipeActions) {
        val r = rightSwipeActions.filter { it != AppSwipeAction.NONE }.joinToString(" / ") { it.label }.ifBlank { "None" }
        val l = leftSwipeActions.filter { it != AppSwipeAction.NONE }.joinToString(" / ") { it.label }.ifBlank { "None" }
        "Right: $r · Left: $l"
    }

    val multiStrategySummary = when (config.multipleBackupStrategy) {
        MultipleBackupStrategy.SINGLE -> "Single backup"
        MultipleBackupStrategy.DATED -> "New backup each time (max ${config.autoBackupKeep})"
        MultipleBackupStrategy.CONDITIONAL_APK -> "Conditional · APK changes (max ${config.autoBackupKeep})"
        MultipleBackupStrategy.CONDITIONAL_DATA -> "Conditional · Data changes (max ${config.autoBackupKeep})"
        MultipleBackupStrategy.CONDITIONAL_APK_OR_DATA -> "Conditional · APK or Data (max ${config.autoBackupKeep})"
    }

    val encryptionSummary = when {
        !config.encryptDataDefault && !config.encryptApkDefault -> "Encryption off"
        config.encryptionPasswordStrategy.equals("standard", ignoreCase = true) ->
            "Standard · Device-managed Argon2id + AES-256-GCM"
        else -> "Advanced · User password"
    }

    val compressionLabel = CompressionCodec.entries.firstOrNull {
        it.apiKey.equals(config.compression, ignoreCase = true)
    }?.label ?: "Fastest (LZ4)"

    val runtimePermsLabel = when (config.runtimePermissionsRestoreMode.lowercase()) {
        "all" -> "Restore all permissions supported by the app"
        "none" -> "Don't restore permissions"
        else -> "Restore backed up permission choices"
    }

    val sizeLimitsSummary = remember(config) {
        val lim = config.perPartSizeLimits
        val parts = buildList {
            if (lim.dataMb > 0) add("Data ${lim.dataMb} MB")
            if (lim.externalMb > 0) add("Ext ${lim.externalMb} MB")
            if (lim.obbMb > 0) add("OBB ${lim.obbMb} MB")
            if (lim.mediaMb > 0) add("Media ${lim.mediaMb} MB")
        }
        if (parts.isEmpty()) "No limit" else parts.joinToString(" · ")
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "App backups",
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
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // 1. General
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("General")
                    ConnectedGroupItem(
                        title = "Show System Apps",
                        subtitle = "Include pre-installed system apps in the Apps list",
                        icon = Icons.Rounded.Android,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        toggleChecked = showSystemApps,
                        onToggleChange = onSetShowSystemApps,
                        modifier = Modifier.testTag("switch_show_system_apps")
                    )
                    ConnectedGroupItem(
                        title = "Swipe actions",
                        subtitle = swipeSummary,
                        icon = Icons.Rounded.Swipe,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenSwipeActions,
                        modifier = Modifier.testTag("apps_settings_swipe_actions")
                    )
                    ConnectedGroupItem(
                        title = "Manage app labels",
                        subtitle = "Create and edit custom labels",
                        icon = Icons.Rounded.Label,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenManageLabels,
                        modifier = Modifier.testTag("apps_settings_manage_labels")
                    )
                    ConnectedGroupItem(
                        title = "Custom configurations",
                        subtitle = if (config.appLabelConfigs.isNotEmpty()) "${config.appLabelConfigs.size} rule(s) · App-specific backup and restore rules" else "App-specific backup and restore rules",
                        icon = Icons.Rounded.Tune,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenCustomConfigs,
                        modifier = Modifier.testTag("apps_settings_custom_configs")
                    )
                    ConnectedGroupItem(
                        title = "Blacklist",
                        subtitle = if (config.excludedPackages.isNotEmpty()) "${config.excludedPackages.size} app(s) excluded · Hide apps or skip in batch" else "Hide apps or back up APKs only",
                        icon = Icons.Rounded.Block,
                        iconBg = vault.dangerContainer,
                        iconTint = vault.onDangerContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onOpenBlacklist,
                        modifier = Modifier.testTag("apps_settings_blacklist")
                    )
                }
            }

            // 2. Multiple backups
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("Multiple backups")
                    ConnectedGroupItem(
                        title = "Multiple backups strategy",
                        subtitle = multiStrategySummary,
                        icon = Icons.Rounded.Layers,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.SINGLE,
                        onClick = onOpenMultipleBackups,
                        modifier = Modifier.testTag("apps_settings_multiple_backups")
                    )
                }
            }

            // 3. Encryption & compression
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("Encryption & compression")
                    ConnectedGroupItem(
                        title = "Encrypt app data backups",
                        subtitle = encryptionSummary,
                        icon = Icons.Rounded.Lock,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.TOP,
                        onClick = onOpenEncryption,
                        modifier = Modifier.testTag("apps_settings_encrypt")
                    )
                    ConnectedGroupItem(
                        title = "Compression level",
                        subtitle = compressionLabel,
                        icon = Icons.Rounded.Compress,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = { showCompressionDialog = true },
                        modifier = Modifier.testTag("apps_settings_compression")
                    )
                }
            }

            // 4. APK
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("APK")
                    ConnectedGroupItem(
                        title = "Always use Play Store as installer",
                        subtitle = if (overview.isRooted) "Sets installer package to Google Play on restore"
                        else "Requires Root · Sets installer package to Google Play",
                        icon = Icons.Rounded.Shop,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        enabled = overview.isRooted,
                        toggleChecked = config.forcePlayStoreInstaller,
                        onToggleChange = { v -> onUpdateConfig { it.copy(forcePlayStoreInstaller = v) } }
                    )
                    ConnectedGroupItem(
                        title = "APK downgrades in batch restores",
                        subtitle = "Allow installing older app versions during batch restore",
                        icon = Icons.Rounded.History,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.allowBatchApkDowngrades,
                        onToggleChange = { v -> onUpdateConfig { it.copy(allowBatchApkDowngrades = v) } }
                    )
                    ConnectedGroupItem(
                        title = "In-place app downgrades",
                        subtitle = if (overview.isRooted) "Downgrade installed apps without uninstalling first"
                        else "Requires Root · Downgrade apps without uninstalling first",
                        icon = Icons.Rounded.SystemUpdateAlt,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        enabled = overview.isRooted,
                        toggleChecked = config.inPlaceApkDowngrades,
                        onToggleChange = { v -> onUpdateConfig { it.copy(inPlaceApkDowngrades = v) } }
                    )
                }
            }

            // 5. App data
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("App data")
                    ConnectedGroupItem(
                        title = "Restore runtime permissions",
                        subtitle = runtimePermsLabel,
                        icon = Icons.Rounded.VerifiedUser,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        onClick = { showRuntimePermsDialog = true },
                        modifier = Modifier.testTag("apps_settings_runtime_perms")
                    )
                    ConnectedGroupItem(
                        title = "Restore special data",
                        subtitle = if (config.restoreSpecialDataDefault) "Enabled · Notification channels, AppOps, battery & more" else "Disabled",
                        icon = Icons.Rounded.Tune,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenRestoreSpecialData,
                        modifier = Modifier.testTag("apps_settings_special_data")
                    )
                    ConnectedGroupItem(
                        title = "Restore app SSAIDs",
                        subtitle = if (overview.isRooted) "Preserve per-app Android ID across ROM/factory resets"
                        else "Requires Root · Preserve per-app Android ID across resets",
                        icon = Icons.Rounded.Fingerprint,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        enabled = overview.isRooted,
                        toggleChecked = config.includeSsaidDefault,
                        onToggleChange = { v ->
                            onUpdateConfig { it.copy(includeSsaidDefault = v) }
                            if (v) showSsaidNoteDialog = true
                        },
                        modifier = Modifier.testTag("switch_restore_ssaid")
                    )
                    ConnectedGroupItem(
                        title = "App data backup size limits",
                        subtitle = sizeLimitsSummary,
                        icon = Icons.Rounded.DataUsage,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenSizeLimits,
                        modifier = Modifier.testTag("apps_settings_size_limits")
                    )
                    ConnectedGroupItem(
                        title = "Backup app cache",
                        subtitle = if (config.includeCache) "Cache folders included in app data backups" else "Cache folders skipped for faster, smaller backups",
                        icon = Icons.Rounded.Cached,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        toggleChecked = config.includeCache,
                        onToggleChange = { includeCache -> onUpdateConfig { it.copy(includeCache = includeCache) } }
                    )
                }
            }
        }
    }

    // Compression level dialog
    if (showCompressionDialog) {
        var picked by remember(config.compression) { mutableStateOf(config.compression) }
        AlertDialog(
            onDismissRequest = { showCompressionDialog = false },
            title = { Text("Compression level") },
            text = {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    CompressionCodec.entries.forEach { codec ->
                        val selected = picked.equals(codec.apiKey, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .selectable(
                                    selected = selected,
                                    onClick = { picked = codec.apiKey },
                                    role = Role.RadioButton
                                )
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(codec.label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showCompressionDialog = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdateConfig { it.copy(compression = picked) }
                        showCompressionDialog = false
                    }
                ) { Text("OK", fontWeight = FontWeight.SemiBold) }
            }
        )
    }

    // Restore runtime permissions 3-radio dialog (matches screenshot 18-59-30)
    if (showRuntimePermsDialog) {
        var selectedMode by remember(config.runtimePermissionsRestoreMode) {
            mutableStateOf(config.runtimePermissionsRestoreMode)
        }
        val options = listOf(
            "backed_up" to "Restore backed up permission choices",
            "all" to "Restore all permissions supported by the app",
            "none" to "Don't restore permissions"
        )
        AlertDialog(
            onDismissRequest = { showRuntimePermsDialog = false },
            title = { Text("Restore runtime permissions") },
            text = {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    options.forEach { (key, title) ->
                        val active = selectedMode.equals(key, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .selectable(
                                    selected = active,
                                    onClick = { selectedMode = key },
                                    role = Role.RadioButton
                                )
                                .padding(horizontal = 6.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = active, onClick = null)
                            Text(title, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showRuntimePermsDialog = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    onClick = {
                        onUpdateConfig { it.copy(runtimePermissionsRestoreMode = selectedMode) }
                        showRuntimePermsDialog = false
                    }
                ) { Text("OK", fontWeight = FontWeight.SemiBold) }
            }
        )
    }

    // SSAID Note dialog (matches screenshot 18-59-45)
    if (showSsaidNoteDialog) {
        AlertDialog(
            onDismissRequest = { showSsaidNoteDialog = false },
            title = { Text("Note") },
            text = {
                Text(
                    "Apps can still detect a device change, factory reset or change of ROMs by many other ways. Proper data restore for such apps is not guaranteed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { showSsaidNoteDialog = false }) {
                    Text("OK", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun SettingsSubSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 6.dp, bottom = 4.dp)
    )
}

@Composable
fun EncryptionSettingsScreen(
    isRooted: Boolean,
    config: AppEngineConfig,
    globalPassSet: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSetGlobalPassphrase: (String) -> Unit,
    onGenerateKeypair: () -> Unit,
    onOpenKeyring: () -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var showGlobalPassDialog by remember { mutableStateOf(false) }

    val isAdvanced = config.encryptionPasswordStrategy.equals("advanced", ignoreCase = true)

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Encryption password strategy",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_encryption_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Standard strategy card (matches 19-00-23)
            item {
                StrategyRadioCard(
                    title = "Standard",
                    description = "RevBackup encrypts app data and sensitive backups with Argon2id key derivation and AES-256-GCM authenticated encryption using a managed key stored on your device.",
                    selected = !isAdvanced,
                    onClick = {
                        onUpdateConfig {
                            it.copy(
                                encryptionPasswordStrategy = "standard",
                                encryptDataDefault = true
                            )
                        }
                    }
                )
            }

            // Advanced strategy card with SET USER PASSWORD button inside (matches 19-00-23)
            item {
                StrategyRadioCard(
                    title = "Advanced",
                    description = "Set your own encryption password. You will need this password to decrypt and restore your backups on any device or after a factory reset.",
                    selected = isAdvanced,
                    onClick = {
                        onUpdateConfig {
                            it.copy(
                                encryptionPasswordStrategy = "advanced",
                                encryptDataDefault = true
                            )
                        }
                    },
                    extraContent = {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusPill(
                                text = if (globalPassSet) "Password configured" else "No password set",
                                color = if (globalPassSet) vault.onVerifiedContainer else vault.onWarningContainer,
                                containerColor = if (globalPassSet) vault.verifiedContainer else vault.warningContainer
                            )
                            TextButton(
                                onClick = { showGlobalPassDialog = true },
                                modifier = Modifier.testTag("set_user_password_button")
                            ) {
                                Text(
                                    text = "SET USER PASSWORD",
                                    fontWeight = FontWeight.Bold,
                                    color = cs.primary
                                )
                            }
                        }
                    }
                )
            }

            // Encryption options & keyring
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    SettingsSubSectionTitle("Vault encryption options")
                    ConnectedGroupItem(
                        title = "Encrypt new backups by default",
                        subtitle = if (config.encryptDataDefault) "Argon2id + AES-256-GCM active for new archives" else "Archives written unencrypted unless overridden",
                        icon = Icons.Rounded.EnhancedEncryption,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        toggleChecked = config.encryptDataDefault,
                        onToggleChange = { v -> onUpdateConfig { it.copy(encryptDataDefault = v) } }
                    )
                    ConnectedGroupItem(
                        title = "Also encrypt APK installers",
                        subtitle = "Encrypt APK bundles in addition to app data archives",
                        icon = Icons.Rounded.Android,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.encryptApkDefault,
                        onToggleChange = { v -> onUpdateConfig { it.copy(encryptApkDefault = v) } }
                    )
                    ConnectedGroupItem(
                        title = "Old passwords keyring",
                        subtitle = "Auto-unlock legacy archives created with previous passwords",
                        icon = Icons.Rounded.VpnKey,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenKeyring
                    )
                    ConnectedGroupItem(
                        title = "Asymmetric age keypair",
                        subtitle = if (config.agePublicKey.isNotBlank()) config.agePublicKey.take(36) + "…" else "Generate X25519 keypair for zero-prompt backups",
                        icon = Icons.Rounded.Key,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onGenerateKeypair
                    )
                }
            }
        }
    }

    if (showGlobalPassDialog) {
        var newPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showGlobalPassDialog = false },
            title = { Text("Set user password") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (globalPassSet) "Replace or clear your saved encryption password." else "Used to encrypt and decrypt your backups automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    SecretTextField(
                        value = newPass,
                        onValueChange = { newPass = it },
                        label = "Encryption password",
                        supportingText = "Minimum 4 characters"
                    )
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (globalPassSet) {
                        TextButton(
                            onClick = {
                                onSetGlobalPassphrase("")
                                showGlobalPassDialog = false
                            }
                        ) { Text("Clear", color = cs.error) }
                    }
                    TextButton(onClick = { showGlobalPassDialog = false }) { Text("Cancel") }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = newPass.length >= 4,
                    onClick = {
                        onSetGlobalPassphrase(newPass)
                        onUpdateConfig { it.copy(encryptionPasswordStrategy = "advanced", encryptDataDefault = true) }
                        showGlobalPassDialog = false
                    }
                ) { Text("Save", fontWeight = FontWeight.SemiBold) }
            }
        )
    }
}

@Composable
private fun StrategyRadioCard(
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    extraContent: (@Composable ColumnScope.() -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = if (selected) cs.primaryContainer.copy(alpha = 0.25f) else cs.surfaceContainerLow,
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
                horizontalArrangement = Arrangement.spacedBy(12.dp)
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
            if (extraContent != null) {
                extraContent()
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
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    val vaultBytes = breakdown?.vaultTotalBytes ?: overview.backupsSizeBytes
    val cacheBytes = breakdown?.cacheBytes ?: 0L
    val backupCategories = breakdown?.categories?.filter { it.id != "cache" } ?: listOf(
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("apps", "Apps", "", overview.backupsSizeBytes, 0),
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("messages", "Messages", "", 0L, 0),
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("calls", "Calls", "", 0L, 0),
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("folders", "Folders", "", 0L, 0),
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("wallpapers", "Wallpapers", "", 0L, 0),
        com.revbackup.app.ui.viewmodel.VaultSpaceCategory("wifi", "WiFi networks", "", 0L, 0)
    )

    var confirmResetApp by remember { mutableStateOf(false) }
    var confirmClearCache by remember { mutableStateOf(false) }
    var confirmDeleteBackups by remember { mutableStateOf(false) }
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var confirmCleanOrphans by remember { mutableStateOf(false) }
    var confirmKeepLast2 by remember { mutableStateOf(false) }
    var confirmCleanCat by remember { mutableStateOf<com.revbackup.app.ui.viewmodel.VaultSpaceCategory?>(null) }
    val orphanAppsCount = breakdown?.orphanedAppsCount ?: 0
    val orphanSnapshotsCount = breakdown?.orphanedSnapshotsCount ?: 0
    val orphanBytes = breakdown?.orphanedBytes ?: 0L

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Manage space",
                onBack = onBack,
                actions = {
                    TextButton(onClick = onOpenBulkDelete) {
                        Text("Bulk prune", color = cs.primary, fontWeight = FontWeight.SemiBold)
                    }
                }
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_manage_space_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Backup folder location card (matches 19-00-33)
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = cs.primaryContainer,
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Rounded.Folder, null, tint = cs.onPrimaryContainer)
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Local backups directory",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = overview.backupsDirectory.ifBlank { "/storage/emulated/0/RevBackup" },
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = cs.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // 2. Reset app card
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Reset app",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Clears saved preferences, schedules, and configuration without deleting your local backup files.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                        Button(
                            onClick = { confirmResetApp = true },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.errorContainer,
                                contentColor = cs.onErrorContainer
                            ),
                            modifier = Modifier.testTag("manage_space_reset_app")
                        ) {
                            Text("Reset app", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 3. Delete cloud cache card
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Clear temporary cache (${RevFormatters.formatBytes(cacheBytes)})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Removes local staging files, preview thumbnails, and cached indexes. Your backups remain intact.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                        Button(
                            onClick = { confirmClearCache = true },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.secondaryContainer,
                                contentColor = cs.onSecondaryContainer
                            ),
                            modifier = Modifier.testTag("manage_space_delete_cache")
                        ) {
                            Text("Clear temporary cache", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 3b. Smart backup retention & orphaned apps cleaner
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Smart backup retention",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = cs.onSurface
                        )
                        Text(
                            text = if (orphanAppsCount > 0) {
                                "$orphanAppsCount uninstalled app(s) have $orphanSnapshotsCount leftover backup(s) (${RevFormatters.formatBytes(orphanBytes)}). Protected/locked snapshots are always preserved."
                            } else {
                                "No leftover backups for uninstalled apps. Trim older snapshots per app while keeping protected ones safe."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FilledTonalButton(
                                onClick = { confirmCleanOrphans = true },
                                enabled = orphanSnapshotsCount > 0,
                                shape = CircleShape,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("manage_space_clean_orphans")
                            ) {
                                Text("Clean uninstalled", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = { confirmKeepLast2 = true },
                                shape = CircleShape,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("manage_space_keep_last_2")
                            ) {
                                Text("Keep last 2 / app", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            // 4. Delete backup files card (Material 3 errorContainer + per-category clean)
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.errorContainer,
                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Delete backup files (${RevFormatters.formatBytes(vaultBytes)})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = cs.onErrorContainer
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            backupCategories.forEach { cat ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = cat.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onErrorContainer.copy(alpha = 0.9f),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Text(
                                            text = RevFormatters.formatBytes(cat.bytes),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontFamily = MonoFontFamily,
                                            fontWeight = FontWeight.Medium,
                                            color = cs.onErrorContainer
                                        )
                                        if (cat.bytes > 0L) {
                                            IconButton(
                                                onClick = { confirmCleanCat = cat },
                                                modifier = Modifier
                                                    .size(32.dp)
                                                    .testTag("manage_space_clean_${cat.id}")
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.DeleteOutline,
                                                    contentDescription = "Delete ${cat.title} backups",
                                                    tint = cs.error,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Button(
                            onClick = { confirmDeleteBackups = true },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.error,
                                contentColor = cs.onError
                            ),
                            modifier = Modifier.testTag("manage_space_delete_backups")
                        ) {
                            Text("Delete all backup files", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // 5. Delete all data card (Material 3 error surface)
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = cs.error,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Delete all data",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = cs.onError
                        )
                        Text(
                            text = "Permanently deletes all local backup files, cached data, and app settings.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onError.copy(alpha = 0.9f)
                        )
                        Button(
                            onClick = { confirmDeleteAll = true },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.onError,
                                contentColor = cs.error
                            ),
                            modifier = Modifier.testTag("manage_space_delete_all")
                        ) {
                            Text("Delete all data", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    if (confirmResetApp) {
        DestructiveConfirmDialog(
            title = "Reset app configuration?",
            message = "Resets engine settings and schedules. Local backup files will be kept.",
            confirmLabel = "Reset app",
            onConfirm = {
                onResetEngineData(true, false)
                confirmResetApp = false
            },
            onDismiss = { confirmResetApp = false }
        )
    }

    if (confirmCleanOrphans) {
        DestructiveConfirmDialog(
            title = "Clean uninstalled app backups?",
            message = "Deletes $orphanSnapshotsCount unprotected backup(s) across $orphanAppsCount uninstalled app(s) (${RevFormatters.formatBytes(orphanBytes)}). Locked or pinned snapshots remain safe.",
            confirmLabel = "Clean uninstalled",
            onConfirm = {
                onCleanCategory("orphans")
                confirmCleanOrphans = false
            },
            onDismiss = { confirmCleanOrphans = false }
        )
    }

    if (confirmKeepLast2) {
        DestructiveConfirmDialog(
            title = "Keep only last 2 backups per app?",
            message = "Deletes older unprotected app snapshots beyond the newest 2 per app. Locked or pinned snapshots are never deleted.",
            confirmLabel = "Trim older backups",
            onConfirm = {
                onCleanCategory("apps_keep_2")
                confirmKeepLast2 = false
            },
            onDismiss = { confirmKeepLast2 = false }
        )
    }

    if (confirmClearCache) {
        DestructiveConfirmDialog(
            title = "Clear temporary cache?",
            message = "Frees ${RevFormatters.formatBytes(cacheBytes)} of temporary cache. Your backups remain safe.",
            confirmLabel = "Clear cache",
            onConfirm = {
                onCleanCategory("cache")
                confirmClearCache = false
            },
            onDismiss = { confirmClearCache = false }
        )
    }

    confirmCleanCat?.let { cat ->
        DestructiveConfirmDialog(
            title = "Delete ${cat.title} backups?",
            message = "Permanently removes ${RevFormatters.formatBytes(cat.bytes)} of local ${cat.title.lowercase()} backups.",
            confirmLabel = "Delete ${cat.title}",
            onConfirm = {
                onCleanCategory(cat.id)
                confirmCleanCat = null
            },
            onDismiss = { confirmCleanCat = null }
        )
    }

    if (confirmDeleteBackups) {
        DestructiveConfirmDialog(
            title = "Delete all local backup files?",
            message = "This permanently removes ${RevFormatters.formatBytes(vaultBytes)} of local backups across Apps, Messages, Calls, Folders, Wallpapers, and Wi-Fi.",
            confirmLabel = "Delete backup files",
            onConfirm = {
                onResetEngineData(false, true)
                confirmDeleteBackups = false
            },
            onDismiss = { confirmDeleteBackups = false }
        )
    }

    if (confirmDeleteAll) {
        DestructiveConfirmDialog(
            title = "Delete all RevBackup data?",
            message = "Permanently wipes all local backups, cache, and configuration. This cannot be undone.",
            confirmLabel = "Delete everything",
            onConfirm = {
                onCleanCategory("cache")
                onResetEngineData(true, true)
                confirmDeleteAll = false
            },
            onDismiss = { confirmDeleteAll = false }
        )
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
    var limit by remember(maxCount) { mutableIntStateOf(maxCount) }
    var enc by remember(encrypt) { mutableStateOf(encrypt) }
    var showLimitDialog by remember { mutableStateOf(false) }

    fun persist() = onSave(mms, rcs, json, limit, enc)

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Messages backups",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_messages_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            item {
                ConnectedGroupItem(
                    title = "Maximum number of backups to keep",
                    subtitle = if (limit <= 0) "No limit" else "Keep last $limit backup(s)",
                    icon = Icons.Rounded.FilterNone,
                    iconBg = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showLimitDialog = true }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Encrypt backups",
                    subtitle = if (enc) "Encrypted with AES-256-GCM (Argon2id) by default" else "Unencrypted (tap to enable AES-256-GCM encryption)",
                    icon = Icons.Rounded.Lock,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = enc,
                    onToggleChange = { enc = it; persist() }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "MMS/RCS messages",
                    subtitle = "RCS supported with Google Messages only",
                    icon = Icons.Rounded.Mms,
                    iconBg = cs.secondaryContainer,
                    iconTint = cs.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    toggleChecked = mms || rcs,
                    onToggleChange = { enabled ->
                        mms = enabled
                        rcs = enabled
                        persist()
                    }
                )
            }
        }
    }

    if (showLimitDialog) {
        BackupRetentionLimitDialog(
            title = "Maximum number of backups to keep",
            currentLimit = limit,
            onSelect = {
                limit = it
                persist()
                showLimitDialog = false
            },
            onDismiss = { showLimitDialog = false }
        )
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

    var limit by remember(maxCount) { mutableIntStateOf(maxCount) }
    var blocked by remember(includeBlocked) { mutableStateOf(includeBlocked) }
    var enc by remember(encrypt) { mutableStateOf(encrypt) }
    var showLimitDialog by remember { mutableStateOf(false) }

    fun persist() = onSave(limit, blocked, enc)

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Call logs backups",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_call_logs_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            item {
                ConnectedGroupItem(
                    title = "Maximum number of backups to keep",
                    subtitle = if (limit <= 0) "No limit" else "Keep last $limit backup(s)",
                    icon = Icons.Rounded.FilterNone,
                    iconBg = cs.primaryContainer,
                    iconTint = cs.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showLimitDialog = true }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Encrypt backups",
                    subtitle = if (enc) "Encrypted with AES-256-GCM (Argon2id) by default" else "Unencrypted (tap to enable AES-256-GCM encryption)",
                    icon = Icons.Rounded.Lock,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = enc,
                    onToggleChange = { enc = it; persist() }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Include blocked calls",
                    subtitle = "Preserve rejected and blocked call log entries",
                    icon = Icons.Rounded.Block,
                    iconBg = cs.secondaryContainer,
                    iconTint = cs.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    toggleChecked = blocked,
                    onToggleChange = { blocked = it; persist() }
                )
            }
        }
    }

    if (showLimitDialog) {
        BackupRetentionLimitDialog(
            title = "Maximum number of backups to keep",
            currentLimit = limit,
            onSelect = {
                limit = it
                persist()
                showLimitDialog = false
            },
            onDismiss = { showLimitDialog = false }
        )
    }
}

@Composable
private fun BackupRetentionLimitDialog(
    title: String,
    currentLimit: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val options = listOf(0 to "No limit", 1 to "1 backup", 3 to "3 backups", 5 to "5 backups", 10 to "10 backups", 20 to "20 backups")
    var picked by remember(currentLimit) { mutableIntStateOf(currentLimit) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .selectable(
                                selected = picked == value,
                                onClick = { picked = value },
                                role = Role.RadioButton
                            )
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        RadioButton(selected = picked == value, onClick = null)
                        Text(label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = { onSelect(picked) }) {
                Text("OK", fontWeight = FontWeight.SemiBold)
            }
        }
    )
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
        containerColor = cs.background,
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
                        toggleChecked = noCache,
                        onToggleChange = { noCache = it; persist() }
                    )
                    ConnectedGroupItem(
                        title = "Include hidden files (dotfiles)",
                        subtitle = "Back up files and folders starting with '.' (e.g. .nomedia)",
                        icon = Icons.Rounded.Visibility,
                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = hidden,
                        onToggleChange = { hidden = it; persist() }
                    )
                    ConnectedGroupItem(
                        title = "Preserve file timestamps",
                        subtitle = "Keep original modified dates on photos and documents",
                        icon = Icons.Rounded.Schedule,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = keepTs,
                        onToggleChange = { keepTs = it; persist() }
                    )
                    ConnectedGroupItem(
                        title = "Encrypt folder archives",
                        subtitle = "Apply default encryption passphrase to folder backups",
                        icon = Icons.Rounded.Lock,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        toggleChecked = enc,
                        onToggleChange = { enc = it; persist() }
                    )
                }
            }
        }
    }
}
