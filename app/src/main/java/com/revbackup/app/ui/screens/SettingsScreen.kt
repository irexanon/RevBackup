package com.revbackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.ThemePreference

/**
 * Clean, responsive Material 3 Expressive Settings screen with 5 visual themes,
 * AMOLED black toggle, dedicated per-category backup settings, and direct Telegram contact.
 */
@Composable
fun SettingsScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    auditLogs: List<AuditLogEntry> = emptyList(),
    globalPassSet: Boolean = false,
    configExports: List<ConfigExportEntry>,
    uiPreferences: UiPreferences,
    showBackButton: Boolean = false,
    onBack: () -> Unit = {},
    onOpenStoragePicker: () -> Unit = {},
    healthReport: BackupHealthReport? = null,
    isScanningHealth: Boolean = false,
    backedUpAppsCount: Int = 0,
    mountsCount: Int = 0,
    shizukuStatus: ShizukuStatus = ShizukuStatus(),
    onRunHealthScan: () -> Unit = {},
    onClearHealthReport: () -> Unit = {},
    onVerifyAllBackups: () -> Unit = {},
    onOpenMigrate: () -> Unit = {},
    onOpenDeviceBt: () -> Unit = {},
    onOpenAdbTree: () -> Unit = {},
    onOpenUnbackedApps: () -> Unit = {},
    onOpenCloud: () -> Unit = {},
    onRequestShizuku: () -> Unit = {},
    onSetPreferredAccessMode: (String) -> Unit = {},
    onOpenActivityLog: () -> Unit = {},
    onOpenSysMount: () -> Unit = {},
    onOpenAdvancedSettings: () -> Unit = {},
    onOpenUpdatesAbout: () -> Unit = {},
    onOpenMessagesBackup: () -> Unit = {},
    onOpenFoldersBackup: () -> Unit = {},
    onOpenTelegramCloud: () -> Unit = {},
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onSetGlobalPassphrase: (String) -> Unit = {},
    onGenerateKeypair: () -> Unit,
    onExportConfig: (String) -> Unit,
    onImportConfig: (String, String) -> Unit,
    onRunMaintenance: (String) -> Unit,
    onResetEngineData: (Boolean, Boolean) -> Unit = { _, _ -> },
    onSetTheme: (ThemePreference) -> Unit,
    onSetThemeStyle: (AppThemeStyle) -> Unit = {},
    onSetDynamicColor: (Boolean) -> Unit,
    onSetAmoledBlack: (Boolean) -> Unit = {},
    onSetNotificationSounds: (Boolean) -> Unit = {},
    onSaveBackupPreset: (String, List<String>) -> Unit = { _, _ -> },
    onDeleteBackupPreset: (String) -> Unit = {},
    onSaveBackupConfigProfile: (BackupConfigProfile) -> Unit = {},
    onDeleteBackupConfigProfile: (String) -> Unit = {},
    onUpdateMessagesSettings: (Boolean, Boolean, Boolean, Int, Boolean) -> Unit = { _, _, _, _, _ -> },
    onUpdateCallLogsSettings: (Int, Boolean, Boolean) -> Unit = { _, _, _ -> },
    onUpdateFolderSettings: (Boolean, Boolean, Boolean, Boolean) -> Unit = { _, _, _, _ -> },
    onDismissSusfsHint: () -> Unit = {},
    onRestartApp: () -> Unit = {}
) {
    val context = LocalContext.current
    val vault = LocalVaultColors.current
    val systemDark = isSystemInDarkTheme()
    val previewDark = when (uiPreferences.theme) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> systemDark
    }

    var showThemeModeDialog by remember { mutableStateOf(false) }
    var showAccessModeDialog by remember { mutableStateOf(false) }
    var showAppRulesSheet by remember { mutableStateOf(false) }
    var showMessagesSettingsSheet by remember { mutableStateOf(false) }
    var showCallLogsSettingsSheet by remember { mutableStateOf(false) }
    var showFolderSettingsSheet by remember { mutableStateOf(false) }
    var showEncryptionSheet by remember { mutableStateOf(false) }
    var showManageSpaceSheet by remember { mutableStateOf(false) }
    var showConfigPortabilityDialog by remember { mutableStateOf(false) }
    var showGlobalPassDialog by remember { mutableStateOf(false) }
    var showSpoofPkgDialog by remember { mutableStateOf(false) }
    var confirmWipeCreds by remember { mutableStateOf(false) }
    var showResetDataDialog by remember { mutableStateOf(false) }
    var showHealthSheet by remember { mutableStateOf(false) }

    val themeModeLabel = when (uiPreferences.theme) {
        ThemePreference.SYSTEM -> "System default"
        ThemePreference.DARK -> "Dark"
        ThemePreference.LIGHT -> "Light"
    }
    val encryptionSummary = when {
        config.hasAgeKeypair && globalPassSet -> "Encryption key & master password"
        globalPassSet -> "Master password saved"
        config.hasAgeKeypair -> "Device encryption key"
        config.encryptDataDefault || config.encryptApkDefault -> "Prompt on backup"
        else -> "Standard"
    }
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_screen_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        item {
            Row(
                modifier = Modifier.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (showBackButton) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("subscreen_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
                Text(
                    text = "Settings",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // 1. Appearance (connected M3E section + 5-theme selector)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SettingsGroupHeader("Appearance")

                // 5-Theme Expressive Swatch Strip
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(vertical = 4.dp)
                ) {
                    items(AppThemeStyle.entries) { style ->
                        val selected = !uiPreferences.dynamicColor && uiPreferences.themeStyle == style
                        val p1 = if (previewDark) style.previewPrimaryDark else style.previewPrimaryLight
                        val p2 = if (previewDark) style.previewSecondaryDark else style.previewSecondaryLight
                        val p3 = if (previewDark) style.previewTertiaryDark else style.previewTertiaryLight
                        val pSurface = if (previewDark) style.previewSurfaceDark else style.previewSurfaceLight
                        Surface(
                            modifier = Modifier
                                .width(134.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .clickable { onSetThemeStyle(style) }
                                .testTag("theme_style_${style.name.lowercase()}"),
                            shape = RoundedCornerShape(22.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                            border = if (selected) BorderStroke(1.6.dp, MaterialTheme.colorScheme.primary)
                            else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(9.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(pSurface)
                                            .padding(horizontal = 7.dp, vertical = 5.dp)
                                    ) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(Modifier.size(11.dp).clip(CircleShape).background(p1))
                                            Box(Modifier.size(9.dp).clip(CircleShape).background(p2))
                                            Box(Modifier.size(9.dp).clip(CircleShape).background(p3))
                                        }
                                    }
                                    if (selected) {
                                        Icon(
                                            imageVector = Icons.Rounded.CheckCircle,
                                            contentDescription = "${style.displayName} selected",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Column {
                                    Text(
                                        text = style.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = style.subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                ConnectedGroupItem(
                    title = "App theme",
                    subtitle = "$themeModeLabel · ${if (uiPreferences.dynamicColor) "Dynamic" else uiPreferences.themeStyle.displayName}",
                    icon = Icons.Rounded.Palette,
                    iconBg = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showThemeModeDialog = true },
                    modifier = Modifier.testTag("settings_app_theme")
                )
                ConnectedGroupItem(
                    title = "Dynamic colors",
                    subtitle = "System theme colors (Android 12+)",
                    icon = Icons.Rounded.ColorLens,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    trailing = {
                        RevBackupSwitch(
                            checked = uiPreferences.dynamicColor,
                            onCheckedChange = onSetDynamicColor,
                            modifier = Modifier.testTag("settings_dynamic_colors_switch")
                        )
                    }
                )
                ConnectedGroupItem(
                    title = "AMOLED black backgrounds",
                    subtitle = "Pure black in dark theme",
                    icon = Icons.Rounded.DarkMode,
                    iconBg = MaterialTheme.colorScheme.surfaceContainerHighest,
                    iconTint = MaterialTheme.colorScheme.onSurface,
                    position = ConnectedGroupPosition.BOTTOM,
                    trailing = {
                        RevBackupSwitch(
                            checked = uiPreferences.amoledBlack,
                            onCheckedChange = onSetAmoledBlack,
                            modifier = Modifier.testTag("settings_amoled_switch")
                        )
                    }
                )
            }
        }

        // 2. Access & privileges
        item {
            val activeModeLabel = when {
                overview.isRooted -> "Root"
                shizukuStatus.running && shizukuStatus.permissionGranted -> "Shizuku"
                else -> "Local"
            }
            val preferredLabel = when (uiPreferences.preferredAccessMode.lowercase()) {
                "root" -> "Root"
                "shizuku" -> "Shizuku"
                "local" -> "Local only"
                else -> "Auto"
            }
            val needsShizukuGrant = shizukuStatus.running && !shizukuStatus.permissionGranted
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SettingsGroupHeader("Access & privileges")

                ConnectedGroupItem(
                    title = "Operation mode",
                    subtitle = "Preferred: $preferredLabel · Active: $activeModeLabel",
                    icon = Icons.Rounded.AdminPanelSettings,
                    iconBg = if (overview.isRooted) vault.verifiedContainer else MaterialTheme.colorScheme.primaryContainer,
                    iconTint = if (overview.isRooted) vault.onVerifiedContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                    position = if (needsShizukuGrant) ConnectedGroupPosition.TOP else ConnectedGroupPosition.SINGLE,
                    trailing = {
                        StatusPill(
                            text = activeModeLabel,
                            color = if (overview.isRooted) vault.onVerifiedContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                            containerColor = if (overview.isRooted) vault.verifiedContainer else MaterialTheme.colorScheme.primaryContainer
                        )
                    },
                    onClick = { showAccessModeDialog = true },
                    modifier = Modifier.testTag("settings_access_mode")
                )
                if (needsShizukuGrant) {
                    ConnectedGroupItem(
                        title = "Authorize Shizuku",
                        subtitle = "Shizuku is running · Grant permission to enable enhanced access",
                        icon = Icons.Rounded.Key,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onRequestShizuku,
                        modifier = Modifier.testTag("settings_authorize_shizuku")
                    )
                }
            }
        }

        // 3. Backup content
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsGroupHeader("Backup content")

                ConnectedGroupItem(
                    title = "App backups",
                    subtitle = "Presets (${uiPreferences.backupPresets.size}), compression, rules & restore options",
                    icon = Icons.Rounded.Apps,
                    iconBg = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = { showAppRulesSheet = true },
                    modifier = Modifier.testTag("settings_app_backups")
                )
                val msgSummary = buildString {
                    append(if (uiPreferences.messagesIncludeMms) "SMS + MMS" else "SMS only")
                    if (uiPreferences.messagesIncludeRcs) append(" + RCS")
                    append(" · ")
                    append(if (uiPreferences.messagesMaxCount == 0) "All" else "Last ${uiPreferences.messagesMaxCount}")
                    if (uiPreferences.messagesEncrypt) append(" · Encrypted")
                }
                val callSummary = buildString {
                    append(if (uiPreferences.callLogsMaxCount == 0) "All calls" else "Last ${uiPreferences.callLogsMaxCount}")
                    if (uiPreferences.callLogsIncludeBlocked) append(" · Incl. blocked")
                    if (uiPreferences.callLogsEncrypt) append(" · Encrypted")
                }
                val folderSummary = buildString {
                    append(config.compression.uppercase())
                    append(if (uiPreferences.foldersSkipCache) " · Skip cache" else " · Full tree")
                    if (uiPreferences.foldersIncludeHidden) append(" · Hidden files")
                    if (uiPreferences.foldersEncrypt) append(" · Encrypted")
                }

                ConnectedGroupItem(
                    title = "Messages backups",
                    subtitle = msgSummary,
                    icon = Icons.Rounded.ChatBubbleOutline,
                    iconBg = vault.verifiedContainer,
                    iconTint = vault.onVerifiedContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showMessagesSettingsSheet = true },
                    modifier = Modifier.testTag("settings_messages_backups")
                )
                ConnectedGroupItem(
                    title = "Call logs backups",
                    subtitle = callSummary,
                    icon = Icons.Rounded.Call,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showCallLogsSettingsSheet = true },
                    modifier = Modifier.testTag("settings_call_logs_backups")
                )
                ConnectedGroupItem(
                    title = "Folder backups",
                    subtitle = folderSummary,
                    icon = Icons.Rounded.FolderOpen,
                    iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = { showFolderSettingsSheet = true },
                    modifier = Modifier.testTag("settings_folder_backups")
                )
            }
        }

        // 3. Storage and security
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsGroupHeader("Storage and security")

                val effectiveBackupDir = config.backupsDir.ifBlank { overview.backupsDirectory.ifBlank { "/sdcard/RevBackup" } }
                val storageKindLabel = when {
                    effectiveBackupDir.startsWith("/sdcard") || effectiveBackupDir.startsWith("/storage/emulated") -> "Internal storage"
                    effectiveBackupDir.startsWith("/storage/") -> "External storage"
                    else -> "Custom folder"
                }
                ConnectedGroupItem(
                    title = "Storage for your local backups",
                    subtitle = "$storageKindLabel · $effectiveBackupDir",
                    icon = Icons.Rounded.Storage,
                    iconBg = vault.verifiedContainer,
                    iconTint = vault.onVerifiedContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = onOpenStoragePicker,
                    modifier = Modifier.testTag("settings_storage_location")
                )
                ConnectedGroupItem(
                    title = "Default backup password",
                    subtitle = encryptionSummary,
                    icon = Icons.Rounded.Lock,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showEncryptionSheet = true },
                    modifier = Modifier.testTag("settings_encryption_strategy")
                )
                ConnectedGroupItem(
                    title = "Manage space",
                    subtitle = "${RevFormatters.formatBytes(overview.backupsSizeBytes)} backup storage usage",
                    icon = Icons.Rounded.DonutLarge,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = { showManageSpaceSheet = true },
                    modifier = Modifier.testTag("settings_manage_space")
                )
            }
        }

        // 4. Notifications
        item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingsGroupHeader("Notifications")

                ConnectedGroupItem(
                    title = "Manage notifications",
                    subtitle = "Notification channels",
                    icon = Icons.Rounded.NotificationsActive,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = {
                        runCatching {
                            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                }
                            } else {
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            }
                            context.startActivity(intent)
                        }
                    }
                )
                ConnectedGroupItem(
                    title = "Play notification sounds",
                    subtitle = "Task success and failure",
                    icon = Icons.AutoMirrored.Rounded.VolumeUp,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    trailing = {
                        RevBackupSwitch(
                            checked = uiPreferences.notificationSounds,
                            onCheckedChange = onSetNotificationSounds,
                            modifier = Modifier.testTag("settings_notif_sounds_switch")
                        )
                    }
                )
            }
        }

        // 5. Tools & diagnostics
        item {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SettingsGroupHeader("Tools & diagnostics")

                ConnectedGroupItem(
                    title = "Backup health check",
                    subtitle = healthReport?.let {
                        "Score ${it.score}% · ${it.verifiedSnapshots} verified"
                    } ?: "Scan archives, permissions & app coverage",
                    icon = Icons.Rounded.HealthAndSafety,
                    iconBg = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    trailing = healthReport?.let { rep ->
                        {
                            StatusPill(
                                text = "${rep.score}%",
                                color = if (rep.score >= 80) vault.onVerifiedContainer else vault.onWarningContainer,
                                containerColor = if (rep.score >= 80) vault.verifiedContainer else vault.warningContainer
                            )
                        }
                    },
                    onClick = {
                        showHealthSheet = true
                        onRunHealthScan()
                    },
                    modifier = Modifier.testTag("settings_health_check")
                )
                ConnectedGroupItem(
                    title = "Import & migrate",
                    subtitle = "Swift Backup, Neo-Backup & APK bundles",
                    icon = Icons.Rounded.MoveUp,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenMigrate,
                    modifier = Modifier.testTag("settings_import_migrate")
                )
                ConnectedGroupItem(
                    title = "Back up & restore settings",
                    subtitle = if (configExports.isNotEmpty()) "${configExports.size} saved backup(s) · Export or import" else "Export or restore encrypted preferences",
                    icon = Icons.Rounded.ImportExport,
                    iconBg = vault.verifiedContainer,
                    iconTint = vault.onVerifiedContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showConfigPortabilityDialog = true }
                )
                ConnectedGroupItem(
                    title = "Activity log",
                    subtitle = if (auditLogs.isNotEmpty()) "${auditLogs.size} events · History & diagnostics" else "History & diagnostics",
                    icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                    iconBg = vault.dangerContainer,
                    iconTint = vault.onDangerContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenActivityLog,
                    modifier = Modifier.testTag("settings_revlogger")
                )
                ConnectedGroupItem(
                    title = "Advanced settings",
                    subtitle = if (overview.isRooted) "Root tools, snapshot verify, cloud CLI & verifier" else "Snapshot verify, cloud CLI & vault diagnostics",
                    icon = Icons.Rounded.Tune,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = onOpenAdvancedSettings,
                    modifier = Modifier.testTag("settings_advanced_button")
                )
            }
        }

        // 6. Contact & info
        item {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                SettingsGroupHeader("Contact & info")

                ConnectedGroupItem(
                    title = "Contact",
                    subtitle = "@iarshman · Telegram",
                    icon = Icons.AutoMirrored.Rounded.Send,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    trailing = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = "Open Telegram @iarshman",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/iarshman"))
                            )
                        }
                    },
                    modifier = Modifier.testTag("settings_contact_telegram")
                )
                ConnectedGroupItem(
                    title = "About",
                    subtitle = "Version ${overview.engineVersion} · Updates, tools & license",
                    icon = Icons.Rounded.Info,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = onOpenUpdatesAbout,
                    modifier = Modifier.testTag("settings_about")
                )
            }
        }
    }

    // Dialogs & Sheets
    if (showHealthSheet) {
        HealthScanModalSheet(
            report = healthReport,
            isScanning = isScanningHealth,
            onRescan = onRunHealthScan,
            onActionFix = { route ->
                showHealthSheet = false
                when (route) {
                    "backup_missing" -> onOpenUnbackedApps()
                    "open_install_settings" -> {
                        runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                context.startActivity(
                                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                                )
                            }
                        }
                    }
                    "open_battery_settings" -> {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                    "request_shizuku" -> {
                        if (shizukuStatus.running && !shizukuStatus.permissionGranted) onRequestShizuku()
                    }
                    "open_storage_location" -> onOpenStoragePicker()
                    "open_cloud" -> onOpenCloud()
                    else -> Unit
                }
            },
            onDismiss = {
                showHealthSheet = false
            }
        )
    }

    if (showThemeModeDialog) {
        AlertDialog(
            onDismissRequest = { showThemeModeDialog = false },
            title = { Text("App theme mode") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ThemePreference.entries.forEach { pref ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onSetTheme(pref)
                                    showThemeModeDialog = false
                                }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = uiPreferences.theme == pref, onClick = null)
                            Text(
                                text = when (pref) {
                                    ThemePreference.SYSTEM -> "System default"
                                    ThemePreference.DARK -> "Dark"
                                    ThemePreference.LIGHT -> "Light"
                                },
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showThemeModeDialog = false }) { Text("Close") } }
        )
    }

    if (showAccessModeDialog) {
        val accessModes = listOf(
            Triple("auto", "Auto (Recommended)", "Uses Root if available, then Shizuku, else Local mode"),
            Triple("root", "Root", "Full app data, SSAID, permissions, Wi-Fi & device settings"),
            Triple("shizuku", "Shizuku", "Enhanced non-root installs and system queries via Shizuku"),
            Triple("local", "Local only", "Standard Android permissions without Root or Shizuku")
        )
        AlertDialog(
            onDismissRequest = { showAccessModeDialog = false },
            title = { Text("Operation mode") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    accessModes.forEach { (key, title, desc) ->
                        val selected = uiPreferences.preferredAccessMode.equals(key, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    onSetPreferredAccessMode(key)
                                    showAccessModeDialog = false
                                }
                                .padding(horizontal = 8.dp, vertical = 8.dp)
                                .testTag("access_mode_option_$key"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAccessModeDialog = false }) { Text("Close") } }
        )
    }

    if (showAppRulesSheet) {
        AppBackupRulesSheet(
            overview = overview,
            config = config,
            presets = uiPreferences.backupPresets,
            onUpdateConfig = onUpdateConfig,
            onSavePreset = onSaveBackupPreset,
            onDeletePreset = onDeleteBackupPreset,
            onSaveProfile = onSaveBackupConfigProfile,
            onDeleteProfile = onDeleteBackupConfigProfile,
            onOpenSpoofPkgDialog = { showSpoofPkgDialog = true },
            onDismiss = { showAppRulesSheet = false }
        )
    }

    if (showMessagesSettingsSheet) {
        MessagesBackupSettingsSheet(
            includeMms = uiPreferences.messagesIncludeMms,
            includeRcs = uiPreferences.messagesIncludeRcs,
            portableJson = uiPreferences.messagesPortableJson,
            maxCount = uiPreferences.messagesMaxCount,
            encrypt = uiPreferences.messagesEncrypt,
            isRooted = overview.isRooted,
            onSave = onUpdateMessagesSettings,
            onDismiss = { showMessagesSettingsSheet = false }
        )
    }

    if (showCallLogsSettingsSheet) {
        CallLogsBackupSettingsSheet(
            maxCount = uiPreferences.callLogsMaxCount,
            includeBlocked = uiPreferences.callLogsIncludeBlocked,
            encrypt = uiPreferences.callLogsEncrypt,
            onSave = onUpdateCallLogsSettings,
            onDismiss = { showCallLogsSettingsSheet = false }
        )
    }

    if (showFolderSettingsSheet) {
        FolderBackupSettingsSheet(
            config = config,
            includeHidden = uiPreferences.foldersIncludeHidden,
            skipCache = uiPreferences.foldersSkipCache,
            preserveTimestamps = uiPreferences.foldersPreserveTimestamps,
            encrypt = uiPreferences.foldersEncrypt,
            onUpdateConfig = onUpdateConfig,
            onSave = onUpdateFolderSettings,
            onDismiss = { showFolderSettingsSheet = false }
        )
    }

    if (showEncryptionSheet) {
        EncryptionStrategySheet(
            isRooted = overview.isRooted,
            config = config,
            globalPassSet = globalPassSet,
            onUpdateConfig = onUpdateConfig,
            onOpenPassphraseDialog = { showGlobalPassDialog = true },
            onGenerateKeypair = onGenerateKeypair,
            onDismiss = { showEncryptionSheet = false }
        )
    }

    if (showManageSpaceSheet) {
        ManageSpaceSheet(
            overview = overview,
            config = config,
            susfsHintDismissed = uiPreferences.susfsHintDismissed,
            onDismissSusfsHint = onDismissSusfsHint,
            onRunMaintenance = onRunMaintenance,
            onWipeCredentials = { confirmWipeCreds = true },
            onResetData = { showResetDataDialog = true },
            onDismiss = { showManageSpaceSheet = false }
        )
    }

    if (showConfigPortabilityDialog) {
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showConfigPortabilityDialog = false },
            title = { Text("Encrypted settings backup") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecretTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = "Settings passphrase",
                        supportingText = "Minimum 4 characters"
                    )
                    Button(
                        onClick = { onExportConfig(pass) },
                        enabled = pass.length >= 4,
                        shape = CircleShape,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Export current settings")
                    }
                    if (configExports.isNotEmpty()) {
                        HorizontalDivider()
                        configExports.forEach { exp ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(exp.name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(RevFormatters.formatBytes(exp.sizeBytes), style = MaterialTheme.typography.labelSmall, fontFamily = MonoFontFamily)
                                }
                                TextButton(onClick = { onImportConfig(exp.ref, pass) }, enabled = pass.length >= 4) { Text("Import") }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showConfigPortabilityDialog = false }) { Text("Done") } }
        )
    }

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
                        color = MaterialTheme.colorScheme.onSurfaceVariant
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

    if (showSpoofPkgDialog) {
        var spoofPkg by remember { mutableStateOf(config.spoofInstallerPkg) }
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

    if (confirmWipeCreds) {
        DestructiveConfirmDialog(
            title = "Wipe saved passwords?",
            message = "Removes saved cloud passwords and your device encryption key. Existing backups and schedules are kept.",
            confirmLabel = "Wipe",
            onConfirm = { onRunMaintenance("wipe-credentials"); confirmWipeCreds = false },
            onDismiss = { confirmWipeCreds = false }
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
}

@Composable
private fun SettingsGroupHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
    )
}
