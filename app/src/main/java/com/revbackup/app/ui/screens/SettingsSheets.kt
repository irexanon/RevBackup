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
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*

@Composable
fun AppBackupSettingsScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    presets: List<BackupPreset>,
    showSystemApps: Boolean = false,
    showAlphabetFastScroller: Boolean = false,
    leftSwipeActions: List<AppSwipeAction> = emptyList(),
    rightSwipeActions: List<AppSwipeAction> = emptyList(),
    onSetShowSystemApps: (Boolean) -> Unit = {},
    onSetShowAlphabetFastScroller: (Boolean) -> Unit = {},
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

    val encryptionSummary = if (config.encryptionPasswordStrategy.equals("advanced", ignoreCase = true)) {
        "Encrypted by default · Advanced (user password)"
    } else {
        "Encrypted by default · Standard (portable AES-256-GCM)"
    }

    val compressionLabel = CompressionCodec.fromApiKey(config.compression).summaryLabel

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
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSubSectionTitle("General")
                    ConnectedGroupItem(
                        title = "Show System Apps",
                        subtitle = "Include pre-installed system apps in the Apps list",
                        position = ConnectedGroupPosition.TOP,
                        toggleChecked = showSystemApps,
                        onToggleChange = onSetShowSystemApps,
                        modifier = Modifier.testTag("switch_show_system_apps")
                    )
                    ConnectedGroupItem(
                        title = "Show alphabet fast scroller",
                        subtitle = "Display A–Z index bar on the side of the Apps list",
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = showAlphabetFastScroller,
                        onToggleChange = onSetShowAlphabetFastScroller,
                        modifier = Modifier.testTag("switch_show_alphabet_scroller")
                    )
                    ConnectedGroupItem(
                        title = "Swipe actions",
                        subtitle = swipeSummary,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenSwipeActions,
                        modifier = Modifier.testTag("apps_settings_swipe_actions")
                    )
                    ConnectedGroupItem(
                        title = "Manage app labels",
                        subtitle = "Create and edit custom labels",
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenManageLabels,
                        modifier = Modifier.testTag("apps_settings_manage_labels")
                    )
                    ConnectedGroupItem(
                        title = "Custom configurations",
                        subtitle = if (config.appLabelConfigs.isNotEmpty()) "${config.appLabelConfigs.size} rule(s) · App-specific backup and restore rules" else "App-specific backup and restore rules",
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenCustomConfigs,
                        modifier = Modifier.testTag("apps_settings_custom_configs")
                    )
                    ConnectedGroupItem(
                        title = "Blacklist",
                        subtitle = if (config.excludedPackages.isNotEmpty()) "${config.excludedPackages.size} app(s) excluded · Hide apps or skip in batch" else "Hide apps or back up APKs only",
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onOpenBlacklist,
                        modifier = Modifier.testTag("apps_settings_blacklist")
                    )
                }
            }

            // 2. Multiple backups
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSubSectionTitle("Multiple backups")
                    ConnectedGroupItem(
                        title = "Multiple backups strategy",
                        subtitle = multiStrategySummary,
                        position = ConnectedGroupPosition.SINGLE,
                        onClick = onOpenMultipleBackups,
                        modifier = Modifier.testTag("apps_settings_multiple_backups")
                    )
                }
            }

            // 3. Encryption & compression
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSubSectionTitle("Encryption & compression")
                    ConnectedGroupItem(
                        title = "Encrypt app data backups",
                        subtitle = encryptionSummary,
                        position = ConnectedGroupPosition.TOP,
                        enabled = false,
                        showChevron = false,
                        trailing = {
                            RevBackupSwitch(checked = true, onCheckedChange = null, enabled = false)
                        },
                        onClick = null,
                        modifier = Modifier.testTag("apps_settings_encrypt")
                    )
                    ConnectedGroupItem(
                        title = "Compression level",
                        subtitle = compressionLabel,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = { showCompressionDialog = true },
                        modifier = Modifier.testTag("apps_settings_compression")
                    )
                }
            }

            // 4. APK
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSubSectionTitle("APK")
                    ConnectedGroupItem(
                        title = "Always use Play Store as installer",
                        subtitle = if (overview.isRooted) "Sets installer package to Google Play on restore"
                        else "Requires Root · Sets installer package to Google Play",
                        position = ConnectedGroupPosition.TOP,
                        enabled = overview.isRooted,
                        toggleChecked = config.forcePlayStoreInstaller,
                        onToggleChange = { v ->
                            onUpdateConfig {
                                it.copy(forcePlayStoreInstaller = v, spoofInstallerDefault = v)
                            }
                        }
                    )
                    ConnectedGroupItem(
                        title = "APK downgrades in batch restores",
                        subtitle = "Allow installing older app versions during batch restore",
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.allowBatchApkDowngrades,
                        onToggleChange = { v -> onUpdateConfig { it.copy(allowBatchApkDowngrades = v) } }
                    )
                    ConnectedGroupItem(
                        title = "In-place app downgrades",
                        subtitle = if (overview.isRooted) "Downgrade installed apps without uninstalling first"
                        else "Requires Root · Downgrade apps without uninstalling first",
                        position = ConnectedGroupPosition.BOTTOM,
                        enabled = overview.isRooted,
                        toggleChecked = config.inPlaceApkDowngrades,
                        onToggleChange = { v -> onUpdateConfig { it.copy(inPlaceApkDowngrades = v) } }
                    )
                }
            }

            // 5. App data
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSubSectionTitle("App data")
                    ConnectedGroupItem(
                        title = "Restore runtime permissions",
                        subtitle = runtimePermsLabel,
                        position = ConnectedGroupPosition.TOP,
                        onClick = { showRuntimePermsDialog = true },
                        modifier = Modifier.testTag("apps_settings_runtime_perms")
                    )
                    ConnectedGroupItem(
                        title = "Restore special data",
                        subtitle = if (config.restoreSpecialDataDefault) "Enabled · Notification channels, AppOps, battery & more" else "Disabled",
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenRestoreSpecialData,
                        modifier = Modifier.testTag("apps_settings_special_data")
                    )
                    ConnectedGroupItem(
                        title = "Restore app SSAIDs",
                        subtitle = if (overview.isRooted) "Preserve per-app Android ID across ROM/factory resets"
                        else "Requires Root · Preserve per-app Android ID across resets",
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
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = onOpenSizeLimits,
                        modifier = Modifier.testTag("apps_settings_size_limits")
                    )
                    ConnectedGroupItem(
                        title = "Backup app cache",
                        subtitle = if (config.includeCache) "Cache folders included in app data backups" else "Cache folders skipped for faster, smaller backups",
                        position = ConnectedGroupPosition.BOTTOM,
                        toggleChecked = config.includeCache,
                        onToggleChange = { includeCache -> onUpdateConfig { it.copy(includeCache = includeCache) } }
                    )
                }
            }
        }
    }

    // Swift 2-option Compression level dialog (No compression / Fastest (Default))
    if (showCompressionDialog) {
        SwiftCompressionLevelDialog(
            currentKey = config.compression,
            onSelect = { normalized ->
                onUpdateConfig { it.copy(compression = normalized) }
                showCompressionDialog = false
            },
            onDismiss = { showCompressionDialog = false }
        )
    }

    // Restore runtime permissions 3-radio dialog
    if (showRuntimePermsDialog) {
        var selectedMode by remember(config.runtimePermissionsRestoreMode) {
            mutableStateOf(config.runtimePermissionsRestoreMode)
        }
        val options = listOf(
            "backed_up" to "Restore backed up permission choices",
            "all" to "Restore all permissions supported by the app",
            "none" to "Don't restore permissions"
        )
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showRuntimePermsDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Restore runtime permissions",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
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
                ) { Text("OK", fontWeight = FontWeight.Medium) }
            }
        )
    }

    // SSAID Note dialog
    if (showSsaidNoteDialog) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showSsaidNoteDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Note",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Text(
                    "Apps can still detect a device change, factory reset or change of ROMs by many other ways. Proper data restore for such apps is not guaranteed.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            },
            confirmButton = {
                TextButton(onClick = { showSsaidNoteDialog = false }) {
                    Text("OK", fontWeight = FontWeight.Medium)
                }
            }
        )
    }
}

@Composable
internal fun SwiftCompressionLevelDialog(
    currentKey: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var picked by remember(currentKey) { mutableStateOf(CompressionCodec.normalizeKey(currentKey)) }
    val isM3Expressive = LocalIsM3Expressive.current
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
        title = {
            Text(
                "Compression level",
                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                CompressionCodec.selectableLevels.forEach { codec ->
                    val selected = picked.equals(codec.apiKey, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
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
                        Text(codec.dialogLabel, style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        confirmButton = {
            TextButton(onClick = { onSelect(picked) }) {
                Text("OK", fontWeight = FontWeight.Medium)
            }
        }
    )
}

@Composable
private fun SettingsSubSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 6.dp, bottom = 4.dp)
    )
}

@Composable
fun EncryptionSettingsScreen(
    @Suppress("UNUSED_PARAMETER") isRooted: Boolean,
    config: AppEngineConfig,
    globalPassSet: Boolean,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    @Suppress("UNUSED_PARAMETER") onSetGlobalPassphrase: (String) -> Unit,
    @Suppress("UNUSED_PARAMETER") onGenerateKeypair: () -> Unit,
    onOpenKeyring: () -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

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
            // 1. Standard strategy card (Swift Screenshot 7)
            item {
                StrategyRadioCard(
                    title = "Standard",
                    description = "All backups (App data, Messages, Call logs, and Folders) are encrypted automatically with Argon2id + AES-256-GCM using RevBackup's portable standard key, so backups remain restorable after a factory reset or on a new phone.",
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

            // 2. Advanced strategy card with Set user password button inside (Swift Screenshot 7)
            item {
                StrategyRadioCard(
                    title = "Advanced",
                    description = "Encrypt backups using your own custom user password. You will need your password to decrypt and restore backups after a factory reset or on another device.",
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
                        Spacer(Modifier.height(14.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusPill(
                                text = if (globalPassSet) "Active password set" else "No active password",
                                color = if (globalPassSet) vault.onVerifiedContainer else cs.onSurfaceVariant,
                                containerColor = if (globalPassSet) vault.verifiedContainer else cs.surfaceContainerHighest
                            )
                            FilledTonalButton(
                                onClick = {
                                    if (!isAdvanced) {
                                        onUpdateConfig {
                                            it.copy(
                                                encryptionPasswordStrategy = "advanced",
                                                encryptDataDefault = true
                                            )
                                        }
                                    }
                                    onOpenKeyring()
                                },
                                shape = CircleShape,
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .testTag("set_user_password_button")
                            ) {
                                Text(
                                    text = "Set user password",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                )
            }
        }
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
                                                    .minimumInteractiveComponentSize()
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
    @Suppress("UNUSED_PARAMETER") encrypt: Boolean = true,
    @Suppress("UNUSED_PARAMETER") isRooted: Boolean = false,
    encryptionStrategy: String = "standard",
    onOpenEncryption: () -> Unit = {},
    onSave: (includeMms: Boolean, includeRcs: Boolean, portableJson: Boolean, maxCount: Int, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var mms by remember(includeMms) { mutableStateOf(includeMms) }
    var rcs by remember(includeRcs) { mutableStateOf(includeRcs) }
    val json by remember(portableJson) { mutableStateOf(portableJson) }
    var limit by remember(maxCount) { mutableIntStateOf(maxCount) }
    var showLimitDialog by remember { mutableStateOf(false) }

    fun persist() = onSave(mms, rcs, json, limit, true)

    val encSubtitle = if (encryptionStrategy.equals("advanced", ignoreCase = true)) {
        "Encrypted with AES-256-GCM · Advanced (user password)"
    } else {
        "Encrypted with AES-256-GCM by default"
    }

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
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                ConnectedGroupItem(
                    title = "Maximum number of backups to keep",
                    subtitle = if (limit <= 0) "No limit" else "Keep last $limit backup(s)",
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showLimitDialog = true }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Encrypt backups",
                    subtitle = encSubtitle,
                    position = ConnectedGroupPosition.MIDDLE,
                    enabled = false,
                    showChevron = false,
                    trailing = {
                        RevBackupSwitch(checked = true, onCheckedChange = null, enabled = false)
                    },
                    onClick = null
                )
            }
            item {
                ConnectedGroupItem(
                    title = "MMS/RCS messages",
                    subtitle = "RCS supported with Google Messages only",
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
    @Suppress("UNUSED_PARAMETER") encrypt: Boolean = true,
    encryptionStrategy: String = "standard",
    onOpenEncryption: () -> Unit = {},
    onSave: (maxCount: Int, includeBlocked: Boolean, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var limit by remember(maxCount) { mutableIntStateOf(maxCount) }
    var blocked by remember(includeBlocked) { mutableStateOf(includeBlocked) }
    var showLimitDialog by remember { mutableStateOf(false) }

    fun persist() = onSave(limit, blocked, true)

    val encSubtitle = if (encryptionStrategy.equals("advanced", ignoreCase = true)) {
        "Encrypted with AES-256-GCM · Advanced (user password)"
    } else {
        "Encrypted with AES-256-GCM by default"
    }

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
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                ConnectedGroupItem(
                    title = "Maximum number of backups to keep",
                    subtitle = if (limit <= 0) "No limit" else "Keep last $limit backup(s)",
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showLimitDialog = true }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Encrypt backups",
                    subtitle = encSubtitle,
                    position = ConnectedGroupPosition.MIDDLE,
                    enabled = false,
                    showChevron = false,
                    trailing = {
                        RevBackupSwitch(checked = true, onCheckedChange = null, enabled = false)
                    },
                    onClick = null
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Include blocked calls",
                    subtitle = "Preserve rejected and blocked call log entries",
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
    val isM3Expressive = LocalIsM3Expressive.current
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
        title = {
            Text(
                title,
                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(
                modifier = Modifier.selectableGroup(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                options.forEach { (value, label) ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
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
                Text("OK", fontWeight = FontWeight.Medium)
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
    @Suppress("UNUSED_PARAMETER") encrypt: Boolean = true,
    onOpenEncryption: () -> Unit = {},
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSave: (includeHidden: Boolean, skipCache: Boolean, preserveTimestamps: Boolean, encrypt: Boolean) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var hidden by remember(includeHidden) { mutableStateOf(includeHidden) }
    var noCache by remember(skipCache) { mutableStateOf(skipCache) }
    var keepTs by remember(preserveTimestamps) { mutableStateOf(preserveTimestamps) }
    var showCompressionDialog by remember { mutableStateOf(false) }

    fun persist() = onSave(hidden, noCache, keepTs, true)

    val folderCompressionLabel = CompressionCodec.fromApiKey(config.folderCompression).summaryLabel
    val encSubtitle = if (config.encryptionPasswordStrategy.equals("advanced", ignoreCase = true)) {
        "Encrypted with AES-256-GCM · Advanced (user password)"
    } else {
        "Encrypted with AES-256-GCM by default"
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Folder backups",
                onBack = onBack
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_folders_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item {
                ConnectedGroupItem(
                    title = "Encrypt backups",
                    subtitle = encSubtitle,
                    position = ConnectedGroupPosition.TOP,
                    enabled = false,
                    showChevron = false,
                    trailing = {
                        RevBackupSwitch(checked = true, onCheckedChange = null, enabled = false)
                    },
                    onClick = null
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Compression level",
                    subtitle = folderCompressionLabel,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showCompressionDialog = true },
                    modifier = Modifier.testTag("folders_settings_compression")
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Skip thumbnails & temp cache",
                    subtitle = "Exclude .thumbnails, cache, and temp files for faster runs",
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = noCache,
                    onToggleChange = { noCache = it; persist() }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Include hidden files",
                    subtitle = "Back up files and folders starting with '.' (e.g. .nomedia)",
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = hidden,
                    onToggleChange = { hidden = it; persist() }
                )
            }
            item {
                ConnectedGroupItem(
                    title = "Preserve file timestamps",
                    subtitle = "Keep original modified dates on photos and documents",
                    position = ConnectedGroupPosition.BOTTOM,
                    toggleChecked = keepTs,
                    onToggleChange = { keepTs = it; persist() }
                )
            }
        }
    }

    if (showCompressionDialog) {
        SwiftCompressionLevelDialog(
            currentKey = config.folderCompression,
            onSelect = { normalized ->
                onUpdateConfig { it.copy(folderCompression = normalized) }
                showCompressionDialog = false
            },
            onDismiss = { showCompressionDialog = false }
        )
    }
}
