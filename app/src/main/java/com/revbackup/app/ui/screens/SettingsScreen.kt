package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.ui.components.*
import androidx.compose.animation.core.animateDpAsState
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.ThemePreference
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberRevHaptics

/**
 * Clean, responsive Material 3 Expressive Settings screen with 5 visual themes,
 * AMOLED black toggle, dedicated per-category backup settings, and direct Telegram contact.
 */
@OptIn(ExperimentalMaterial3Api::class)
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
    onOpenAppsSettings: () -> Unit = {},
    onOpenMessagesSettings: () -> Unit = {},
    onOpenCallLogsSettings: () -> Unit = {},
    onOpenFolderSettings: () -> Unit = {},
    onOpenEncryptionSettings: () -> Unit = {},
    onOpenManageSpace: () -> Unit = {},
    onOpenHealthCheck: () -> Unit = {},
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
    onRestartApp: () -> Unit = {},
    onOpenSwipeActions: () -> Unit = {},
    onOpenAppLabelConfigs: () -> Unit = {},
    onOpenMultipleBackups: () -> Unit = {},
    onOpenBackupSizeLimits: () -> Unit = {},
    onOpenSpecialDataCatalog: () -> Unit = {},
    onOpenEncryptionKeyring: () -> Unit = {},
    onOpenDiagnosticLogs: () -> Unit = {},
    onOpenLabsTools: () -> Unit = {},
    onSetReduceMotion: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val groupGap = if (isExpressive) 2.dp else 5.dp
    val systemDark = isSystemInDarkTheme()
    val previewDark = when (uiPreferences.theme) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> systemDark
    }

    val haptics = rememberRevHaptics()
    var showThemeModeDialog by remember { mutableStateOf(false) }
    var showColorThemeSheet by remember { mutableStateOf(false) }
    var showAccessModeDialog by remember { mutableStateOf(false) }
    var showConfigPortabilityDialog by remember { mutableStateOf(false) }

    val themeModeLabel = when (uiPreferences.theme) {
        ThemePreference.SYSTEM -> "System default"
        ThemePreference.DARK -> "Dark"
        ThemePreference.LIGHT -> "Light"
    }
    val encryptionSummary = when {
        config.encryptionPasswordStrategy.equals("advanced", ignoreCase = true) && globalPassSet ->
            "Advanced · Active user password set"
        config.encryptionPasswordStrategy.equals("advanced", ignoreCase = true) ->
            "Advanced · Set user password"
        else -> "Standard · Portable AES-256-GCM"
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
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineMedium else MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }

        // 1. Appearance (Color theme card + tactile motion/theme controls)
        item {
            val activeStyle = uiPreferences.themeStyle
            val curP1 = if (uiPreferences.dynamicColor) MaterialTheme.colorScheme.primary else if (previewDark) activeStyle.previewPrimaryDark else activeStyle.previewPrimaryLight
            val curP2 = if (uiPreferences.dynamicColor) MaterialTheme.colorScheme.secondary else if (previewDark) activeStyle.previewSecondaryDark else activeStyle.previewSecondaryLight
            val curP3 = if (uiPreferences.dynamicColor) MaterialTheme.colorScheme.tertiary else if (previewDark) activeStyle.previewTertiaryDark else activeStyle.previewTertiaryLight
            val curSurface = if (uiPreferences.dynamicColor) MaterialTheme.colorScheme.surfaceContainerHigh else if (previewDark) activeStyle.previewSurfaceDark else activeStyle.previewSurfaceLight

            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                SettingsGroupHeader("Appearance")

                ConnectedGroupItem(
                    title = "Color theme",
                    subtitle = if (uiPreferences.dynamicColor) "Dynamic colors · Wallpaper palette" else "${activeStyle.displayName} · ${activeStyle.subtitle}",
                    icon = Icons.Rounded.Palette,
                    iconBg = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    trailing = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(curSurface)
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(curP1))
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(curP2))
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(curP3))
                                }
                            }
                            Icon(
                                imageVector = Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    },
                    onClick = { showColorThemeSheet = true },
                    modifier = Modifier.testTag("settings_color_theme")
                )
                ConnectedGroupItem(
                    title = "App theme mode",
                    subtitle = themeModeLabel,
                    icon = Icons.Rounded.BrightnessMedium,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = { showThemeModeDialog = true },
                    modifier = Modifier.testTag("settings_app_theme")
                )
                ConnectedGroupItem(
                    title = "Dynamic colors",
                    subtitle = "System wallpaper colors (Android 12+)",
                    icon = Icons.Rounded.ColorLens,
                    iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = uiPreferences.dynamicColor,
                    onToggleChange = onSetDynamicColor,
                    modifier = Modifier.testTag("settings_dynamic_colors_switch")
                )
                ConnectedGroupItem(
                    title = "AMOLED black backgrounds",
                    subtitle = "Pure black in dark theme",
                    icon = Icons.Rounded.DarkMode,
                    iconBg = MaterialTheme.colorScheme.surfaceContainerHighest,
                    iconTint = MaterialTheme.colorScheme.onSurface,
                    position = ConnectedGroupPosition.MIDDLE,
                    toggleChecked = uiPreferences.amoledBlack,
                    onToggleChange = onSetAmoledBlack,
                    modifier = Modifier.testTag("settings_amoled_switch")
                )
                ConnectedGroupItem(
                    title = "Reduce motion",
                    subtitle = "Pause continuous waves, shimmers & spring bounces",
                    icon = Icons.Rounded.Animation,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    toggleChecked = uiPreferences.reduceMotion,
                    onToggleChange = onSetReduceMotion,
                    modifier = Modifier.testTag("settings_reduce_motion_switch")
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
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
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
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                SettingsGroupHeader("Backup content")

                val appCompressionSummary = CompressionCodec.fromApiKey(config.compression).summaryLabel
                val folderCompressionSummary = CompressionCodec.fromApiKey(config.folderCompression).summaryLabel

                ConnectedGroupItem(
                    title = "App backups",
                    subtitle = "${config.multipleBackupStrategy.label} · $appCompressionSummary · Encrypted",
                    icon = Icons.Rounded.Apps,
                    iconBg = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    position = ConnectedGroupPosition.TOP,
                    onClick = onOpenAppsSettings,
                    modifier = Modifier.testTag("settings_app_backups")
                )
                val msgSummary = buildString {
                    append(if (config.messagesIncludeMms) "SMS + MMS" else "SMS only")
                    if (config.messagesIncludeRcs) append(" + RCS")
                    append(" · ")
                    append(if (config.messagesMaxBackups <= 0) "No limit" else "Keep ${config.messagesMaxBackups}")
                    append(" · Encrypted")
                }
                val callSummary = buildString {
                    append(if (config.callLogsMaxBackups <= 0) "No limit" else "Keep ${config.callLogsMaxBackups}")
                    if (config.callLogsIncludeBlocked) append(" · Incl. blocked")
                    append(" · Encrypted")
                }
                val folderSummary = buildString {
                    append(folderCompressionSummary)
                    append(if (config.foldersSkipCache) " · Skip cache" else " · Full tree")
                    if (config.foldersIncludeHidden) append(" · Hidden files")
                    append(" · Encrypted")
                }

                ConnectedGroupItem(
                    title = "Messages backups",
                    subtitle = msgSummary,
                    icon = Icons.Rounded.ChatBubbleOutline,
                    iconBg = vault.verifiedContainer,
                    iconTint = vault.onVerifiedContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenMessagesSettings,
                    modifier = Modifier.testTag("settings_messages_backups")
                )
                ConnectedGroupItem(
                    title = "Call logs backups",
                    subtitle = callSummary,
                    icon = Icons.Rounded.Call,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenCallLogsSettings,
                    modifier = Modifier.testTag("settings_call_logs_backups")
                )
                ConnectedGroupItem(
                    title = "Folder backups",
                    subtitle = folderSummary,
                    icon = Icons.Rounded.FolderOpen,
                    iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = onOpenFolderSettings,
                    modifier = Modifier.testTag("settings_folder_backups")
                )
            }
        }

        // 3. Storage and security
        item {
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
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
                    title = "Encryption password strategy",
                    subtitle = encryptionSummary,
                    icon = Icons.Rounded.Lock,
                    iconBg = vault.warningContainer,
                    iconTint = vault.onWarningContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenEncryptionSettings,
                    modifier = Modifier.testTag("settings_encryption_strategy")
                )
                ConnectedGroupItem(
                    title = "Manage space",
                    subtitle = "${RevFormatters.formatBytes(overview.backupsSizeBytes)} backup storage usage",
                    icon = Icons.Rounded.DonutLarge,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.BOTTOM,
                    onClick = onOpenManageSpace,
                    modifier = Modifier.testTag("settings_manage_space")
                )
            }
        }

        // 4. Notifications
        item {
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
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
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", context.packageName, null)
                                }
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
                    toggleChecked = uiPreferences.notificationSounds,
                    onToggleChange = onSetNotificationSounds,
                    modifier = Modifier.testTag("settings_notif_sounds_switch")
                )
            }
        }

        // 5. Tools & diagnostics
        item {
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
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
                        onRunHealthScan()
                        onOpenHealthCheck()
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
                    title = "RevLogger",
                    subtitle = if (auditLogs.isNotEmpty()) "${auditLogs.size} events · History, SLog & diagnostics" else "Backup history, SLog & diagnostics",
                    icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                    iconBg = vault.dangerContainer,
                    iconTint = vault.onDangerContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenActivityLog,
                    modifier = Modifier.testTag("settings_revlogger")
                )
                ConnectedGroupItem(
                    title = "Rev Labs",
                    subtitle = "Test PDRAs, Extra logging, GMS cleanup, Visibility & Local scan",
                    icon = Icons.Rounded.Science,
                    iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    position = ConnectedGroupPosition.MIDDLE,
                    onClick = onOpenLabsTools,
                    modifier = Modifier.testTag("settings_labs_tools")
                )
                ConnectedGroupItem(
                    title = "Advanced settings",
                    subtitle = when {
                        RevFeatureFlags.isCloudEnabled && overview.isRooted -> "Root tools, snapshot verify, cloud CLI & verifier"
                        RevFeatureFlags.isCloudEnabled -> "Snapshot verify, cloud CLI & vault diagnostics"
                        overview.isRooted -> "Root tools, snapshot verify & local verifier"
                        else -> "Snapshot verify & local vault diagnostics"
                    },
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
            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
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

    if (showColorThemeSheet) {
        ModalBottomSheet(
            onDismissRequest = { showColorThemeSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
            dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp)
                    .testTag("color_theme_sheet"),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Color theme",
                        style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "Pick a palette across Home, Apps, Schedules & Settings",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                AppThemeStyle.entries.chunked(2).forEach { rowStyles ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowStyles.forEach { style ->
                            val selected = !uiPreferences.dynamicColor && uiPreferences.themeStyle == style
                            val p1 = if (previewDark) style.previewPrimaryDark else style.previewPrimaryLight
                            val p2 = if (previewDark) style.previewSecondaryDark else style.previewSecondaryLight
                            val p3 = if (previewDark) style.previewTertiaryDark else style.previewTertiaryLight
                            val pSurface = if (previewDark) style.previewSurfaceDark else style.previewSurfaceLight
                            val cardSource = remember { MutableInteractionSource() }
                            val scheme = LocalRevMotionScheme.current
                            val cardRadius by animateDpAsState(
                                targetValue = if (isExpressive) (if (selected) 28.dp else 20.dp) else 22.dp,
                                animationSpec = scheme.fastSpatial(),
                                label = "theme_card_r_${style.name}"
                            )
                            Surface(
                                onClick = {
                                    haptics.confirm()
                                    onSetThemeStyle(style)
                                    showColorThemeSheet = false
                                },
                                interactionSource = cardSource,
                                shape = RoundedCornerShape(cardRadius),
                                color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                border = if (isExpressive) null else if (selected) BorderStroke(1.8.dp, MaterialTheme.colorScheme.primary)
                                else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .weight(1f)
                                    .pressBounce(cardSource, 0.96f)
                                    .testTag("theme_style_${style.name.lowercase()}")
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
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
                                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                        ) {
                                            Row(
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Box(Modifier.size(12.dp).clip(CircleShape).background(p1))
                                                Box(Modifier.size(10.dp).clip(CircleShape).background(p2))
                                                Box(Modifier.size(10.dp).clip(CircleShape).background(p3))
                                            }
                                        }
                                        if (selected) {
                                            Icon(
                                                imageVector = Icons.Rounded.CheckCircle,
                                                contentDescription = "${style.displayName} selected",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = style.displayName,
                                            style = MaterialTheme.typography.titleMedium,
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
                }

                ConnectedGroupItem(
                    title = "Dynamic colors",
                    subtitle = "Match your system wallpaper palette",
                    icon = Icons.Rounded.ColorLens,
                    iconBg = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    position = ConnectedGroupPosition.SINGLE,
                    toggleChecked = uiPreferences.dynamicColor,
                    onToggleChange = { checked ->
                        onSetDynamicColor(checked)
                        if (checked) showColorThemeSheet = false
                    }
                )
            }
        }
    }

    // Compact Dialogs
    if (showThemeModeDialog) {
        AlertDialog(
            onDismissRequest = { showThemeModeDialog = false },
            shape = RoundedCornerShape(if (isExpressive) 28.dp else 24.dp),
            containerColor = if (isExpressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            icon = if (isExpressive) {
                {
                    M3ExpressiveShapeBadge(
                        icon = Icons.Rounded.BrightnessMedium,
                        shapeKind = M3ShapeKind.COOKIE_7_SIDED,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        size = 48.dp,
                        iconSize = 22.dp
                    )
                }
            } else null,
            title = {
                Text(
                    "App theme mode",
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ThemePreference.entries.forEach { pref ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .selectable(
                                    selected = uiPreferences.theme == pref,
                                    onClick = {
                                        onSetTheme(pref)
                                        showThemeModeDialog = false
                                    },
                                    role = Role.RadioButton
                                )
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
            shape = RoundedCornerShape(if (isExpressive) 28.dp else 24.dp),
            containerColor = if (isExpressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            icon = if (isExpressive) {
                {
                    M3ExpressiveShapeBadge(
                        icon = Icons.Rounded.AdminPanelSettings,
                        shapeKind = M3ShapeKind.COOKIE_12_SIDED,
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        size = 48.dp,
                        iconSize = 22.dp
                    )
                }
            } else null,
            title = {
                Text(
                    "Operation mode",
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    accessModes.forEach { (key, title, desc) ->
                        val selected = uiPreferences.preferredAccessMode.equals(key, ignoreCase = true)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .selectable(
                                    selected = selected,
                                    onClick = {
                                        onSetPreferredAccessMode(key)
                                        showAccessModeDialog = false
                                    },
                                    role = Role.RadioButton
                                )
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

    if (showConfigPortabilityDialog) {
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showConfigPortabilityDialog = false },
            shape = RoundedCornerShape(if (isExpressive) 28.dp else 24.dp),
            containerColor = if (isExpressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            icon = if (isExpressive) {
                {
                    M3ExpressiveShapeBadge(
                        icon = Icons.Rounded.ImportExport,
                        shapeKind = M3ShapeKind.SOFT_BURST,
                        containerColor = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        size = 48.dp,
                        iconSize = 22.dp
                    )
                }
            } else null,
            title = {
                Text(
                    "Encrypted settings backup",
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SecretTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = "Settings passphrase",
                        supportingText = "Minimum 4 characters"
                    )
                    if (isExpressive) {
                        M3ExpressiveButton(
                            text = "Export current settings",
                            onClick = { onExportConfig(pass) },
                            enabled = pass.length >= 4,
                            size = M3ButtonSize.DEFAULT,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Button(
                            onClick = { onExportConfig(pass) },
                            enabled = pass.length >= 4,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Export current settings")
                        }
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

}

@Composable
private fun SettingsGroupHeader(title: String) {
    val isExpressive = LocalIsM3Expressive.current
    Text(
        text = title,
        style = if (isExpressive) MaterialTheme.emphasizedTypography.titleSmall else MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
    )
}
