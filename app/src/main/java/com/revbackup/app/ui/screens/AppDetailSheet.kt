package com.revbackup.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily

private fun BackupItemType.shortPillLabel(): String = when (this) {
    BackupItemType.APK -> "App installer"
    BackupItemType.DATA -> "App data & login"
    BackupItemType.DATA_DE -> "Protected app data"
    BackupItemType.EXTERNAL -> "Android/data files"
    BackupItemType.OBB -> "Game files (OBB)"
    BackupItemType.MEDIA -> "Media & downloads"
    BackupItemType.PERMISSIONS -> "Permissions & grants"
    BackupItemType.PROFILES -> "Fast-launch profiles"
    BackupItemType.SSAID -> "Device ID (SSAID)"
}

private fun BackupItemType.itemDescription(): String = when (this) {
    BackupItemType.APK -> "Base & split packages · Keeps Play Store link"
    BackupItemType.DATA -> "Keeps you signed in & app settings"
    BackupItemType.DATA_DE -> "Notifications & device-protected keys"
    BackupItemType.EXTERNAL -> "Public app storage folder"
    BackupItemType.OBB -> "Large game resource packs"
    BackupItemType.MEDIA -> "Photos, voice notes & downloads"
    BackupItemType.PERMISSIONS -> "Restore camera, mic & storage grants"
    BackupItemType.PROFILES -> "ART compiler profiles so apps open fast right away"
    BackupItemType.SSAID -> "Per-app Android ID (requires reboot)"
}

private fun BackupItemType.pillIcon() = when (this) {
    BackupItemType.APK -> Icons.Rounded.Android
    BackupItemType.DATA -> Icons.Rounded.Folder
    BackupItemType.DATA_DE -> Icons.Rounded.EnhancedEncryption
    BackupItemType.EXTERNAL -> Icons.Rounded.SdCard
    BackupItemType.OBB -> Icons.Rounded.Extension
    BackupItemType.MEDIA -> Icons.Rounded.PermMedia
    BackupItemType.PERMISSIONS -> Icons.Rounded.VerifiedUser
    BackupItemType.PROFILES -> Icons.Rounded.Speed
    BackupItemType.SSAID -> Icons.Rounded.Fingerprint
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AppDetailScreen(
    app: AppEntry,
    backups: List<BackupRecord>,
    installSource: InstallSourceInfo?,
    destinations: List<DestinationConfig>,
    isRooted: Boolean,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    presets: List<BackupPreset> = emptyList(),
    appTags: List<String> = emptyList(),
    passStatus: PassphraseStatus = PassphraseStatus(),
    inspectedBackupInfo: BackupDetailInfo? = null,
    inspectedBackupInfoError: String? = null,
    sizeBreakdown: AppSizeBreakdown? = null,
    icon: Bitmap?,
    onBack: () -> Unit,
    onStartBackup: (BackupRequest) -> Unit,
    onStartRestore: (RestoreRequest) -> Unit,
    onToggleExclude: () -> Unit,
    onTogglePin: (String, Boolean) -> Unit,
    onToggleLock: (String, Boolean) -> Unit = { _, _ -> },
    onSaveAppBackupRules: (String, List<String>, List<String>, Int) -> Unit = { _, _, _, _ -> },
    onInspectBackup: (String, String) -> Unit,
    onClearInspectedBackup: () -> Unit,
    onSaveAppDefaultItems: (String, List<String>) -> Unit,
    onSetAppPassphrase: (String, String) -> Unit,
    onSetAppTags: (String) -> Unit = {},
    onUpdateNote: (String, String, String) -> Unit,
    onDeleteBackup: (String) -> Unit,
    onPrune: (Int) -> Unit,
    onApplyInstallSource: (String) -> Unit,
    onMountApp: (Boolean) -> Unit,
    onShareBackupBundle: (String) -> Unit = {},
    onOpenCloudSetup: () -> Unit,
    cloudBackups: List<CloudAppBackupEntry> = emptyList(),
    isLoadingCloudBackups: Boolean = false,
    onRefreshCloudBackups: () -> Unit = {},
    onRestoreCloudBackup: (CloudAppBackupEntry, CloudRestoreOptions) -> Unit = { _, _ -> },
    onDownloadCloudBackup: (CloudAppBackupEntry, Set<BackupItemType>) -> Unit = { _, _ -> },
    onDeleteCloudBackup: (CloudAppBackupEntry) -> Unit = {}
) {
    val context = LocalContext.current
    val vault = LocalVaultColors.current
    var menuExpanded by remember { mutableStateOf(false) }
    var cloudRestoreTarget by remember { mutableStateOf<CloudAppBackupEntry?>(null) }
    var cloudDeleteTarget by remember { mutableStateOf<CloudAppBackupEntry?>(null) }

    var mode by remember(app.packageName, engineConfig.defaultBackupMode) {
        mutableStateOf(
            BackupMode.entries.firstOrNull { it.apiKey == engineConfig.defaultBackupMode } ?: BackupMode.FULL
        )
    }
    var codec by remember(app.packageName) {
        mutableStateOf(
            if (!isRooted) CompressionCodec.GZIP
            else CompressionCodec.entries.firstOrNull { it.apiKey == engineConfig.compression } ?: CompressionCodec.ZSTD
        )
    }
    var selectedItems by remember(app.packageName, engineConfig.appItems) {
        val custom = engineConfig.appItems[app.packageName]
            ?.mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey == key } }
            ?.toSet()
            ?.ifEmpty { null }
        mutableStateOf(
            custom ?: if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        )
    }
    var encryptData by remember(app.packageName) { mutableStateOf(engineConfig.encryptDataDefault) }
    var encryptApk by remember(app.packageName) { mutableStateOf(engineConfig.encryptApkDefault) }
    var passphrase by remember { mutableStateOf("") }
    var noteText by remember { mutableStateOf("") }
    var destId by remember { mutableStateOf(destinations.firstOrNull()?.id ?: "local") }
    LaunchedEffect(destinations) {
        if (destinations.none { it.id == destId }) {
            destId = destinations.firstOrNull()?.id ?: "local"
        }
    }
    var verify by remember(app.packageName) { mutableStateOf(engineConfig.verifyByDefault) }
    var includeSsaid by remember(app.packageName) { mutableStateOf(isRooted && engineConfig.includeSsaidDefault) }
    var includeNetpolicy by remember(app.packageName) { mutableStateOf(isRooted && engineConfig.includeNetpolicyDefault) }

    var showAdvancedSheet by remember { mutableStateOf(false) }
    var pendingRestoreRecord by remember { mutableStateOf<BackupRecord?>(null) }
    var pendingDeleteRecord by remember { mutableStateOf<BackupRecord?>(null) }
    var editingNoteRecord by remember { mutableStateOf<BackupRecord?>(null) }
    var confirmSsaidDialog by remember { mutableStateOf(false) }
    var showAppPassphraseDialog by remember { mutableStateOf(false) }
    var showEditTagsDialog by remember { mutableStateOf(false) }
    var showAppRulesDialog by remember { mutableStateOf(false) }
    var inspectingBackupRef by remember { mutableStateOf<String?>(null) }

    val everythingPreset = remember(isRooted) {
        if (isRooted) setOf(
            BackupItemType.APK,
            BackupItemType.DATA,
            BackupItemType.DATA_DE,
            BackupItemType.MEDIA,
            BackupItemType.OBB,
            BackupItemType.EXTERNAL,
            BackupItemType.PERMISSIONS,
            BackupItemType.PROFILES
        ) else setOf(
            BackupItemType.APK,
            BackupItemType.MEDIA,
            BackupItemType.OBB,
            BackupItemType.EXTERNAL
        )
    }
    val appPlusDataPreset = remember(isRooted) {
        if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA, BackupItemType.PERMISSIONS)
        else setOf(BackupItemType.APK, BackupItemType.MEDIA)
    }
    val appOnlyPreset = setOf(BackupItemType.APK)

    val activePreset = when (selectedItems) {
        everythingPreset -> 0
        appPlusDataPreset -> 1
        appOnlyPreset -> 2
        else -> -1
    }

    val hasSavedPass = passStatus.appSet || passStatus.globalSet
    val encryptionNeedsPassphrase = (encryptData || encryptApk) && passphrase.isBlank() && !hasSavedPass

    BackHandler(onBack = onBack)

    val latestBackup = remember(backups) { backups.firstOrNull() }
    val cs = MaterialTheme.colorScheme
    Scaffold(
        containerColor = cs.surface,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            SubScreenTopBar(
                title = app.label,
                subtitle = "Backup and Restore",
                onBack = onBack,
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Card 1: App Overview & Backup Card (Stitch revbackup_8_ball_pool)
            item {
                val apkBytes = sizeBreakdown?.apkBytes ?: app.apkSizeBytes
                val dataBytes = sizeBreakdown?.extraMediaAndDataBytes ?: 0L
                val totalBytes = apkBytes + dataBytes

                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Top
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                AppIconBadge(bitmap = icon, label = app.label, size = 64.dp)
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    val statusLabel = when {
                                        app.excluded -> "Disabled"
                                        !app.isInstalled -> "Not installed"
                                        else -> null
                                    }
                                    Text(
                                        text = buildAnnotatedString {
                                            if (statusLabel != null) {
                                                withStyle(SpanStyle(color = cs.tertiary, fontWeight = FontWeight.Medium)) {
                                                    append(statusLabel)
                                                }
                                                append(" • ")
                                            }
                                            append(app.packageName)
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = app.label,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (app.versionName.isNotBlank()) "${app.versionName} (${app.versionCode})" else "Build ${app.versionCode}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Box {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.MoreVert,
                                        contentDescription = "App options",
                                        tint = cs.onSurfaceVariant
                                    )
                                }
                                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                    DropdownMenuItem(
                                        text = { Text(if (passStatus.appSet) "Manage app password" else "Set per-app password") },
                                        leadingIcon = { Icon(Icons.Rounded.Key, contentDescription = null) },
                                        onClick = { menuExpanded = false; showAppPassphraseDialog = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Edit app tags") },
                                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, contentDescription = null) },
                                        onClick = { menuExpanded = false; showEditTagsDialog = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("File filters & size limit") },
                                        leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                                        onClick = { menuExpanded = false; showAppRulesDialog = true }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (app.excluded) "Include in automatic backups" else "Skip in automatic backups") },
                                        leadingIcon = { Icon(Icons.Rounded.Block, contentDescription = null) },
                                        onClick = { menuExpanded = false; onToggleExclude() }
                                    )
                                    if (app.isInstalled) {
                                        DropdownMenuItem(
                                            text = { Text("Check backup size (dry run)") },
                                            leadingIcon = { Icon(Icons.Rounded.Calculate, contentDescription = null) },
                                            onClick = {
                                                menuExpanded = false
                                                onStartBackup(
                                                    BackupRequest(
                                                        packageName = app.packageName,
                                                        userId = app.userId,
                                                        mode = mode,
                                                        compression = codec,
                                                        items = selectedItems.ifEmpty { setOf(BackupItemType.APK) },
                                                        encryptData = encryptData,
                                                        encryptApk = encryptApk,
                                                        passphrase = passphrase,
                                                        destId = destId,
                                                        verify = verify,
                                                        dryRun = true,
                                                        includeSsaid = includeSsaid,
                                                        includeNetpolicy = isRooted && includeNetpolicy,
                                                        note = noteText
                                                    )
                                                )
                                            }
                                        )
                                    }
                                    if (isRooted && app.isInstalled) {
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = { Text("Fix Play Store link") },
                                            onClick = { menuExpanded = false; onApplyInstallSource("store") }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Clear installer link") },
                                            onClick = { menuExpanded = false; onApplyInstallSource("clear") }
                                        )
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = { Text("Make /system/app") },
                                            onClick = { menuExpanded = false; onMountApp(false) }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Make /system/priv-app") },
                                            onClick = { menuExpanded = false; onMountApp(true) }
                                        )
                                    }
                                    if (backups.size > 3) {
                                        DropdownMenuItem(
                                            text = { Text("Keep latest 3 backups only") },
                                            onClick = { menuExpanded = false; onPrune(3) }
                                        )
                                    }
                                }
                            }
                        }

                        if (app.isSplitApk || passStatus.appSet || appTags.isNotEmpty()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (app.isSplitApk) {
                                    StatusPill(
                                        text = "${app.splitCount.coerceAtLeast(1)} Split APKs",
                                        color = cs.onSecondaryContainer,
                                        containerColor = cs.secondaryContainer
                                    )
                                }
                                if (passStatus.appSet) {
                                    StatusPill(
                                        text = "Password Lock",
                                        color = vault.onVerifiedContainer,
                                        containerColor = vault.verifiedContainer,
                                        icon = Icons.Rounded.Key
                                    )
                                }
                                appTags.forEach { tag ->
                                    Surface(
                                        onClick = { showEditTagsDialog = true },
                                        shape = CircleShape,
                                        color = cs.primaryContainer
                                    ) {
                                        Text(
                                            text = "#$tag",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                        )
                                    }
                                }
                            }
                        }

                        // Enable / Open & Uninstall / App info connected pills
                        if (app.isInstalled) {
                            val launchIntent = remember(app.packageName) {
                                context.packageManager.getLaunchIntentForPackage(app.packageName)
                            }
                            ConnectedSplitButtons(
                                leftText = if (launchIntent != null) "Open" else "App info",
                                leftIcon = if (launchIntent != null) Icons.AutoMirrored.Rounded.OpenInNew else Icons.Rounded.Info,
                                leftContainer = cs.tertiaryContainer,
                                leftContent = cs.onTertiaryContainer,
                                onLeftClick = {
                                    if (launchIntent != null) {
                                        runCatching {
                                            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(launchIntent)
                                        }
                                    } else {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.parse("package:${app.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }
                                },
                                rightText = if (!app.isSystem) "Uninstall" else "App info",
                                rightIcon = if (!app.isSystem) Icons.Rounded.DeleteOutline else Icons.Rounded.Info,
                                rightContainer = cs.surfaceContainerHigh,
                                rightContent = cs.onSurface,
                                onRightClick = {
                                    if (!app.isSystem) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Intent.ACTION_DELETE,
                                                    Uri.parse("package:${app.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    } else {
                                        runCatching {
                                            context.startActivity(
                                                Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.parse("package:${app.packageName}")
                                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            )
                                        }
                                    }
                                },
                                leftTag = if (launchIntent != null) "app_detail_launch_button" else "app_detail_info_button",
                                rightTag = if (!app.isSystem) "app_detail_uninstall_button" else "app_detail_info_button"
                            )

                            if (sizeBreakdown == null) {
                                ShimmerBlock(modifier = Modifier.fillMaxWidth(0.7f).height(18.dp))
                            } else {
                                Text(
                                    text = "Installed size: ${RevFormatters.formatBytes(totalBytes)} (${selectedItems.size} backup parts active)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant
                                )
                            }

                            // Part tiles (Swift-style): APKs / Data / Ext. data / Expansion / Media, only what exists.
                            val sb = sizeBreakdown
                            if (sb == null) {
                                // APKs & Data 2-Column Breakdown
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Surface(
                                        onClick = { showAdvancedSheet = true },
                                        shape = RoundedCornerShape(20.dp),
                                        color = cs.surfaceContainerHigh,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Android,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Column {
                                                Text(
                                                    text = "APKs",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = cs.primary,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                if (sizeBreakdown == null && app.apkSizeBytes <= 0L) {
                                                    ShimmerBlock(modifier = Modifier.width(64.dp).height(14.dp))
                                                } else {
                                                    Text(
                                                        text = RevFormatters.formatBytes(apkBytes),
                                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                        color = cs.onSurface
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    Surface(
                                        onClick = { showAdvancedSheet = true },
                                        shape = RoundedCornerShape(20.dp),
                                        color = cs.surfaceContainerHigh,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.FolderSpecial,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                            Column {
                                                Text(
                                                    text = "Data",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = cs.primary,
                                                    fontWeight = FontWeight.Medium
                                                )
                                                if (sizeBreakdown == null) {
                                                    ShimmerBlock(modifier = Modifier.width(64.dp).height(14.dp))
                                                } else {
                                                    Text(
                                                        text = if (dataBytes > 0L) RevFormatters.formatBytes(dataBytes)
                                                        else if (isRooted) "Included" else "Root / Ext.",
                                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                        color = cs.onSurface
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }


                            } else {
                                val tiles = buildList {
                                    add(Triple("APKs", sb.apkBytes, Icons.Rounded.Android))
                                    if (isRooted && sb.dataBytes > 0L) add(Triple("Data", sb.dataBytes, Icons.Rounded.FolderSpecial))
                                    if (sb.externalBytes > 0L) add(Triple("Ext. data", sb.externalBytes, Icons.Rounded.SdStorage))
                                    if (sb.obbBytes > 0L) add(Triple("Expansion", sb.obbBytes, Icons.Rounded.Folder))
                                    if (sb.mediaBytes > 0L) add(Triple("Media", sb.mediaBytes, Icons.Rounded.Movie))
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    tiles.chunked(2).forEach { pair ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            pair.forEach { (tileLabel, tileBytes, tileIcon) ->
                                                Surface(
                                                    onClick = { showAdvancedSheet = true },
                                                    shape = RoundedCornerShape(20.dp),
                                                    color = cs.surfaceContainerHigh,
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(12.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                    ) {
                                                        Icon(
                                                            imageVector = tileIcon,
                                                            contentDescription = null,
                                                            tint = cs.primary,
                                                            modifier = Modifier.size(20.dp)
                                                        )
                                                        Column {
                                                            Text(
                                                                text = tileLabel,
                                                                style = MaterialTheme.typography.labelLarge,
                                                                color = cs.primary,
                                                                fontWeight = FontWeight.Medium,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            Text(
                                                                text = RevFormatters.formatBytes(tileBytes),
                                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                                color = cs.onSurface
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                                        }
                                    }
                                }
                            }

                            // Options + Primary (+ Backup) CTA Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (launchIntent != null && !app.isSystem) {
                                        FilledTonalButton(
                                            onClick = {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(
                                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                            Uri.parse("package:${app.packageName}")
                                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    )
                                                }
                                            },
                                            shape = CircleShape,
                                            colors = ButtonDefaults.filledTonalButtonColors(
                                                containerColor = cs.surfaceContainerHighest,
                                                contentColor = cs.onSurface
                                            ),
                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                            modifier = Modifier
                                                .heightIn(min = 44.dp)
                                                .testTag("app_detail_info_button")
                                        ) {
                                            Text("App info", fontWeight = FontWeight.Medium)
                                        }
                                    }
                                }
                                Button(
                                    onClick = { showAdvancedSheet = true },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 12.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("app_start_backup_button")
                                ) {
                                    Icon(Icons.Rounded.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Backup", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        } else {
                            FriendlyInfoBanner(
                                icon = Icons.Rounded.Restore,
                                title = "Removed from device",
                                subtitle = "Pick any saved backup below to reinstall ${app.label}."
                            )
                        }
                    }
                }
            }

            // Card 2: Device Backups Card (Stitch revbackup_8_ball_pool)
            item {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Device backups (${backups.size})",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface
                            )
                            if (latestBackup != null) {
                                Text(
                                    text = formatFriendlyTimestamp(latestBackup.createdAt).ifBlank { latestBackup.createdAt },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "Version: ${latestBackup.versionName}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }

                        if (backups.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .background(cs.secondaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CreateNewFolder,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                                Text(
                                    text = "No local backups on device",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        } else {
                            var selectedSnapshotIdx by remember(backups) { mutableIntStateOf(0) }
                            val safeIdx = selectedSnapshotIdx.coerceIn(0, backups.lastIndex)
                            if (backups.size > 1) {
                                ScrollableTabRow(
                                    selectedTabIndex = safeIdx,
                                    edgePadding = 0.dp,
                                    containerColor = cs.surfaceContainer,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("app_detail_snapshot_tabs")
                                ) {
                                    backups.forEachIndexed { idx, snap ->
                                        Tab(
                                            selected = safeIdx == idx,
                                            onClick = { selectedSnapshotIdx = idx },
                                            text = {
                                                Text(
                                                    text = if (idx == 0) "Latest (v${snap.versionName})" else "#${idx + 1} · v${snap.versionName}",
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                            val visibleBackups = if (backups.size > 1) listOf(backups[safeIdx]) else backups
                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                visibleBackups.forEachIndexed { idx, rec ->
                                    var recMenuOpen by remember(rec.ref) { mutableStateOf(false) }

                                    if (idx > 0) {
                                        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.55f))
                                    }

                                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                modifier = Modifier.weight(1f),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Text(
                                                    text = "${formatFriendlyTimestamp(rec.createdAt)} (${RevFormatters.formatBytes(rec.sizeBytes)})",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = cs.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    modifier = Modifier.weight(1f, fill = false)
                                                )
                                                if (rec.locked) {
                                                    Icon(
                                                        Icons.Rounded.Shield,
                                                        contentDescription = "Snapshot locked",
                                                        tint = vault.verified,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                                if (rec.pinned) {
                                                    Icon(
                                                        Icons.Rounded.PushPin,
                                                        contentDescription = "Pinned",
                                                        tint = cs.primary,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                                if (rec.encrypted) {
                                                    Icon(
                                                        Icons.Rounded.Lock,
                                                        contentDescription = "Encrypted",
                                                        tint = vault.verified,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                            Box {
                                                IconButton(
                                                    onClick = { recMenuOpen = true },
                                                    modifier = Modifier.minimumInteractiveComponentSize()
                                                ) {
                                                    Icon(
                                                        Icons.Rounded.MoreVert,
                                                        contentDescription = "Backup entry options",
                                                        tint = cs.onSurfaceVariant
                                                    )
                                                }
                                                DropdownMenu(expanded = recMenuOpen, onDismissRequest = { recMenuOpen = false }) {
                                                    DropdownMenuItem(
                                                        text = { Text("Inspect archive details") },
                                                        leadingIcon = { Icon(Icons.Rounded.Info, contentDescription = null) },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            inspectingBackupRef = rec.ref
                                                            onInspectBackup(rec.ref, "")
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text("Verify integrity (dry test)") },
                                                        leadingIcon = { Icon(Icons.Rounded.VerifiedUser, contentDescription = null) },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            onStartRestore(
                                                                RestoreRequest(
                                                                    ref = rec.ref,
                                                                    packageName = rec.packageName,
                                                                    testOnly = true
                                                                )
                                                            )
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text(if (rec.pinned) "Unpin backup" else "Pin (protect from prune)") },
                                                        leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            onTogglePin(rec.ref, !rec.pinned)
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text(if (rec.locked) "Unlock snapshot" else "Lock snapshot") },
                                                        leadingIcon = { Icon(Icons.Rounded.Shield, contentDescription = null) },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            onToggleLock(rec.ref, !rec.locked)
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text("Share backup (.zip)") },
                                                        leadingIcon = { Icon(Icons.Rounded.Share, contentDescription = null) },
                                                        onClick = { recMenuOpen = false; onShareBackupBundle(rec.ref) }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text("Edit note & tags") },
                                                        leadingIcon = { Icon(Icons.Rounded.EditNote, contentDescription = null) },
                                                        onClick = { recMenuOpen = false; editingNoteRecord = rec }
                                                    )
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                if (rec.locked) "Delete backup (locked)" else "Delete backup",
                                                                color = if (rec.locked) cs.onSurfaceVariant else vault.danger
                                                            )
                                                        },
                                                        leadingIcon = {
                                                            Icon(
                                                                Icons.Rounded.DeleteOutline,
                                                                contentDescription = null,
                                                                tint = if (rec.locked) cs.onSurfaceVariant else vault.danger
                                                            )
                                                        },
                                                        enabled = !rec.locked,
                                                        onClick = { recMenuOpen = false; pendingDeleteRecord = rec }
                                                    )
                                                }
                                            }
                                        }

                                        val hasApk = rec.items.any { it.equals("apk", true) }
                                        val dataItemsCount = rec.items.count { !it.equals("apk", true) }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(20.dp),
                                                color = cs.surfaceContainerHigh,
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.Android,
                                                        contentDescription = null,
                                                        tint = cs.primary,
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                    Column {
                                                        Text("APKs", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                                                        Text(
                                                            text = if (hasApk) "v${rec.versionName}" else "Not saved",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                            color = cs.onSurface
                                                        )
                                                    }
                                                }
                                            }
                                            Surface(
                                                shape = RoundedCornerShape(20.dp),
                                                color = cs.surfaceContainerHigh,
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(12.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Rounded.FolderSpecial,
                                                        contentDescription = null,
                                                        tint = cs.primary,
                                                        modifier = Modifier.size(20.dp)
                                                    )
                                                    Column {
                                                        Text("Data", style = MaterialTheme.typography.labelLarge, color = cs.primary)
                                                        Text(
                                                            text = if (dataItemsCount > 0) "$dataItemsCount parts · ${rec.compression.uppercase()}" else "None",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                            color = cs.onSurface
                                                        )
                                                    }
                                                }
                                            }
                                        }

                                        if (rec.note.isNotBlank() || rec.tags.isNotEmpty()) {
                                            Text(
                                                text = buildString {
                                                    if (rec.note.isNotBlank()) append(rec.note)
                                                    if (rec.tags.isNotEmpty()) append(" · ${rec.tags.joinToString(", ")}")
                                                },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.primary
                                            )
                                        }

                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End
                                        ) {
                                            Button(
                                                onClick = { pendingRestoreRecord = rec },
                                                shape = CircleShape,
                                                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
                                                modifier = if (idx == 0) Modifier.testTag("app_quick_restore_button") else Modifier
                                            ) {
                                                Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                                Spacer(Modifier.width(8.dp))
                                                Text("Restore", fontWeight = FontWeight.SemiBold)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Card 3: Cloud Backups Card (Stitch revbackup_8_ball_pool)
            item {
                val remoteDests = remember(destinations) { destinations.filter { it.id != "local" } }
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Cloud backups",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface
                                )
                                if (cloudBackups.isNotEmpty()) {
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.primaryContainer
                                    ) {
                                        Text(
                                            text = "${cloudBackups.size}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = cs.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            if (remoteDests.isNotEmpty()) {
                                IconButton(
                                    onClick = onRefreshCloudBackups,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .testTag("app_detail_cloud_refresh")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = "Refresh cloud backups",
                                        tint = cs.primary
                                    )
                                }
                            }
                        }
                        if (remoteDests.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(64.dp)
                                        .clip(CircleShape)
                                        .background(cs.secondaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudOff,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(28.dp)
                                    )
                                }
                                Text(
                                    text = "RevBackup is not connected with a cloud service",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                FilledTonalButton(
                                    onClick = onOpenCloudSetup,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.secondaryContainer,
                                        contentColor = cs.onSecondaryContainer
                                    ),
                                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp)
                                ) {
                                    Text("Connect a cloud account", fontWeight = FontWeight.Medium)
                                }
                            }
                        } else {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.testTag("app_detail_cloud_section")
                            ) {
                                if (isLoadingCloudBackups && cloudBackups.isEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                        Text(
                                            text = "Checking remote cloud snapshots…",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                } else if (cloudBackups.isNotEmpty()) {
                                    cloudBackups.forEach { snap ->
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = cs.surfaceContainerHigh,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .testTag("app_detail_cloud_snapshot_${snap.destId}_${snap.timestampVersion}")
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(14.dp),
                                                verticalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = when (snap.destType) {
                                                            "telegram" -> Icons.AutoMirrored.Rounded.Send
                                                            "saf" -> Icons.Rounded.FolderShared
                                                            else -> Icons.Rounded.CloudDone
                                                        },
                                                        contentDescription = null,
                                                        tint = cs.primary,
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                        ) {
                                                            Text(
                                                                text = snap.destName,
                                                                style = MaterialTheme.typography.titleSmall,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = cs.onSurface,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                            if (snap.encrypted) {
                                                                Icon(
                                                                    imageVector = Icons.Rounded.Lock,
                                                                    contentDescription = "Encrypted",
                                                                    tint = cs.primary,
                                                                    modifier = Modifier.size(14.dp)
                                                                )
                                                            }
                                                        }
                                                        val snapMeta = buildList {
                                                            if (snap.deviceFolder.isNotBlank()) {
                                                                add(CloudPathParser.formatDeviceFolderLabel(snap.deviceFolder))
                                                            }
                                                            if (snap.versionName.isNotBlank()) add("v${snap.versionName}")
                                                            if (snap.sizeBytes > 0L) add(RevFormatters.formatBytes(snap.sizeBytes))
                                                            if (snap.timestampVersion.isNotBlank()) add(snap.timestampVersion)
                                                        }.joinToString(" · ")
                                                        if (snapMeta.isNotBlank()) {
                                                            Text(
                                                                text = snapMeta,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = cs.onSurfaceVariant,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        }
                                                    }
                                                }
                                                if (snap.availableParts.isNotEmpty()) {
                                                    FlowRow(
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                                    ) {
                                                        snap.availableParts.forEach { part ->
                                                            Surface(
                                                                shape = RoundedCornerShape(8.dp),
                                                                color = cs.secondaryContainer
                                                            ) {
                                                                Text(
                                                                    text = part.uppercase(),
                                                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                                    color = cs.onSecondaryContainer,
                                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                                )
                                                            }
                                                        }
                                                    }
                                                }
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Button(
                                                        onClick = { cloudRestoreTarget = snap },
                                                        shape = CircleShape,
                                                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                                                        modifier = Modifier
                                                            .weight(1f)
                                                            .testTag("app_detail_cloud_restore_btn")
                                                    ) {
                                                        Icon(Icons.Rounded.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                                        Spacer(Modifier.width(6.dp))
                                                        Text("Restore", fontWeight = FontWeight.SemiBold)
                                                    }
                                                    FilledTonalButton(
                                                        onClick = { onDownloadCloudBackup(snap, emptySet()) },
                                                        shape = CircleShape,
                                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                                        modifier = Modifier.testTag("app_detail_cloud_download_btn")
                                                    ) {
                                                        Icon(Icons.Rounded.DownloadForOffline, contentDescription = null, modifier = Modifier.size(16.dp))
                                                        Spacer(Modifier.width(6.dp))
                                                        Text("Download")
                                                    }
                                                    IconButton(
                                                        onClick = { cloudDeleteTarget = snap },
                                                        modifier = Modifier
                                                            .minimumInteractiveComponentSize()
                                                            .testTag("app_detail_cloud_delete_btn")
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.DeleteOutline,
                                                            contentDescription = "Delete cloud backup",
                                                            tint = cs.error
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Text(
                                        text = "No cloud snapshots found for this app yet.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }

                                if (app.isInstalled) {
                                    HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.4f))
                                    Text(
                                        text = "Upload new backup to cloud",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurfaceVariant
                                    )
                                    remoteDests.forEach { dest ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(dest.name, style = MaterialTheme.typography.titleSmall)
                                                Text(
                                                    text = "${dest.type.uppercase()} · ${dest.pathOrRemote.ifBlank { dest.host }}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = cs.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            SwiftTonalPillButton(
                                                text = "Send here",
                                                onClick = {
                                                    destId = dest.id
                                                    showAdvancedSheet = true
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    cloudRestoreTarget?.let { snap ->
        CloudRestoreOptionsSheet(
            entries = listOf(snap),
            isRooted = isRooted,
            onDismiss = { cloudRestoreTarget = null },
            onConfirmRestore = { opts ->
                cloudRestoreTarget = null
                onRestoreCloudBackup(snap, opts)
            },
            onDownloadOnly = { selectedParts ->
                cloudRestoreTarget = null
                onDownloadCloudBackup(snap, selectedParts)
            }
        )
    }

    cloudDeleteTarget?.let { snap ->
        AlertDialog(
            onDismissRequest = { cloudDeleteTarget = null },
            icon = { Icon(Icons.Rounded.DeleteForever, contentDescription = null, tint = cs.error) },
            title = { Text("Delete cloud snapshot?") },
            text = {
                Text(
                    "Permanently remove ${snap.appLabel.ifBlank { snap.packageName }} (${snap.timestampVersion}) from ${snap.destName}?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val toDel = snap
                        cloudDeleteTarget = null
                        onDeleteCloudBackup(toDel)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError)
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { cloudDeleteTarget = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showAdvancedSheet) {
        var showPartsHelp by remember { mutableStateOf(false) }
        var showEngineFlags by remember { mutableStateOf(false) }
        // Swift-style: only list parts this app actually has (non-zero size), like Swift Backup.
        val availableParts = remember(isRooted, sizeBreakdown) {
            val sb = sizeBreakdown
            listOf(
                BackupItemType.APK to "APKs",
                BackupItemType.DATA to "Data",
                BackupItemType.EXTERNAL to "Ext. data",
                BackupItemType.OBB to "Expansion",
                BackupItemType.MEDIA to "Media"
            ).filter { (t, _) ->
                when {
                    !isRooted && t == BackupItemType.DATA -> false
                    t == BackupItemType.APK -> true
                    sb == null -> true // sizes not loaded yet
                    t == BackupItemType.DATA -> sb.dataBytes > 0L
                    t == BackupItemType.EXTERNAL -> sb.externalBytes > 0L
                    t == BackupItemType.OBB -> sb.obbBytes > 0L
                    t == BackupItemType.MEDIA -> sb.mediaBytes > 0L
                    else -> false
                }
            }
        }

        val backupSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAdvancedSheet = false },
            sheetState = backupSheetState,
            containerColor = cs.surfaceContainerHigh,
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            dragHandle = {
                Box(
                    modifier = Modifier
                        .padding(top = 12.dp, bottom = 4.dp)
                        .width(40.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(cs.outline)
                )
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .padding(horizontal = 20.dp),
                contentPadding = PaddingValues(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "User app parts",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface
                            )
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularIconButton(
                                    icon = Icons.Rounded.HelpOutline,
                                    contentDescription = "Help about user app parts",
                                    onClick = { showPartsHelp = !showPartsHelp },
                                    containerColor = cs.surfaceContainerHighest,
                                    contentColor = cs.onSurfaceVariant,
                                    size = 34.dp
                                )
                                val allSafe = availableParts.map { it.first }.toSet()
                                val allSelected = selectedItems.containsAll(allSafe)
                                CircularIconButton(
                                    icon = Icons.Rounded.Check,
                                    contentDescription = if (allSelected) "Select APKs only" else "Select all parts",
                                    onClick = {
                                        selectedItems = if (allSelected) setOf(BackupItemType.APK) else allSafe
                                    },
                                    containerColor = if (allSelected) cs.primary else cs.surfaceContainerHighest,
                                    contentColor = if (allSelected) cs.onPrimary else cs.onSurfaceVariant,
                                    size = 34.dp
                                )
                            }
                        }

                        AnimatedVisibility(visible = showPartsHelp) {
                            Text(
                                text = if (isRooted) {
                                    "Pick what to capture for ${app.label}: installers, private app data, external storage, OBB packs, or media."
                                } else {
                                    "Non-root mode captures APK installers, media, OBB game resources, and public Android/data files."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }

                        // 2-Column Pill Toggle Grid
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            availableParts.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    pair.forEach { (itemPart, label) ->
                                        val checked = selectedItems.contains(itemPart)
                                        Surface(
                                            onClick = {
                                                selectedItems = if (checked) selectedItems - itemPart else selectedItems + itemPart
                                            },
                                            shape = CircleShape,
                                            color = if (checked) cs.secondaryContainer else cs.surfaceContainer,
                                            contentColor = if (checked) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                            modifier = Modifier
                                                .weight(1f)
                                                .heightIn(min = 48.dp)
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Icon(
                                                    imageVector = if (checked) Icons.Rounded.Check else Icons.Rounded.Add,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                                Column {
                                                    Text(
                                                        text = label,
                                                        style = MaterialTheme.typography.labelLarge,
                                                        fontWeight = FontWeight.Medium,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    val partBytes = when (itemPart) {
                                                        BackupItemType.APK -> sizeBreakdown?.apkBytes ?: app.apkSizeBytes
                                                        BackupItemType.DATA -> sizeBreakdown?.dataBytes ?: 0L
                                                        BackupItemType.EXTERNAL -> sizeBreakdown?.externalBytes ?: 0L
                                                        BackupItemType.OBB -> sizeBreakdown?.obbBytes ?: 0L
                                                        BackupItemType.MEDIA -> sizeBreakdown?.mediaBytes ?: 0L
                                                        else -> 0L
                                                    }
                                                    if (partBytes > 0L) {
                                                        Text(
                                                            text = RevFormatters.formatBytes(partBytes),
                                                            style = MaterialTheme.typography.bodySmall,
                                                            maxLines = 1
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // Select backup locations (2-Column Device / Cloud)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "Select backup locations",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        val remoteDests = remember(destinations) { destinations.filter { it.id != "local" } }
                        val rows = if (remoteDests.isEmpty()) {
                            listOf(listOf(Triple("local", "Device", true), Triple("__link_cloud__", "Cloud", false)))
                        } else {
                            (listOf(Triple("local", "Device", true)) + remoteDests.map {
                                Triple(it.id, if (remoteDests.size == 1) "Cloud" else it.name, true)
                            }).chunked(2)
                        }
                        rows.forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { (id, label, enabled) ->
                                    val selected = destId == id
                                    Surface(
                                        onClick = {
                                            if (enabled) destId = id
                                            else {
                                                showAdvancedSheet = false
                                                onOpenCloudSetup()
                                            }
                                        },
                                        shape = CircleShape,
                                        color = if (selected) cs.secondaryContainer else cs.surfaceContainer,
                                        contentColor = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Icon(
                                                imageVector = when {
                                                    selected -> Icons.Rounded.Check
                                                    id == "local" -> Icons.Rounded.Smartphone
                                                    else -> Icons.Rounded.CloudQueue
                                                },
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = label,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                // Note & Encryption & Advanced Engine Options
                item {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = cs.surfaceContainer
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            OutlinedTextField(
                                value = noteText,
                                onValueChange = { noteText = it },
                                label = { Text("Backup note (optional)") },
                                placeholder = { Text("e.g. Before system update") },
                                shape = RoundedCornerShape(14.dp),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = { onSaveAppDefaultItems(app.packageName, selectedItems.map { it.apiKey }) }) {
                                    Text("Save parts as default")
                                }
                                TextButton(onClick = { showEngineFlags = !showEngineFlags }) {
                                    Text(if (showEngineFlags) "Hide engine options" else "Engine & password")
                                }
                            }

                            AnimatedVisibility(visible = showEngineFlags || encryptionNeedsPassphrase) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val availableCodecs = if (isRooted) CompressionCodec.entries else listOf(CompressionCodec.GZIP, CompressionCodec.NONE)
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        items(availableCodecs) { c ->
                                            FilterChip(selected = codec == c, onClick = { codec = c }, label = { Text(c.name) })
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (isRooted) {
                                            FilterChip(selected = encryptData, onClick = { encryptData = !encryptData }, label = { Text("Encrypt Data") })
                                            FilterChip(selected = encryptApk, onClick = { encryptApk = !encryptApk }, label = { Text("Encrypt APK") })
                                        } else {
                                            FilterChip(
                                                selected = encryptApk || encryptData,
                                                onClick = {
                                                    val next = !(encryptApk || encryptData)
                                                    encryptApk = next
                                                    encryptData = false
                                                },
                                                label = { Text("Password Lock") }
                                            )
                                        }
                                        FilterChip(selected = verify, onClick = { verify = !verify }, label = { Text("Verify") })
                                    }
                                    if (encryptData || encryptApk) {
                                        SecretTextField(
                                            value = passphrase,
                                            onValueChange = { passphrase = it },
                                            label = "Backup Password",
                                            supportingText = when {
                                                passphrase.isBlank() && hasSavedPass -> "Saved ${if (passStatus.appSet) "app" else "global"} password will be used"
                                                passphrase.isBlank() -> "Required when encryption is enabled"
                                                else -> "Encrypts backup with AES-256"
                                            }
                                        )
                                    }
                                    if (isRooted) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            BackupMode.entries.forEach { m ->
                                                FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(m.label) })
                                            }
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("Include Network Policy", style = MaterialTheme.typography.bodySmall)
                                            Switch(
                                                checked = includeNetpolicy,
                                                onCheckedChange = { includeNetpolicy = it },
                                                modifier = Modifier.testTag("detail_backup_netpolicy_switch")
                                            )
                                        }
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text("Include App Device ID (SSAID)", style = MaterialTheme.typography.bodySmall)
                                            Switch(
                                                checked = includeSsaid,
                                                onCheckedChange = { want ->
                                                    if (want) confirmSsaidDialog = true else includeSsaid = false
                                                },
                                                modifier = Modifier.testTag("detail_backup_ssaid_switch")
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                item {
                    if (encryptionNeedsPassphrase) {
                        Text(
                            text = "Enter a password above or turn off encryption to continue.",
                            style = MaterialTheme.typography.labelSmall,
                            color = vault.warning,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                    }
                }
            }

            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Button(
                    enabled = !encryptionNeedsPassphrase,
                    onClick = {
                        showAdvancedSheet = false
                        onStartBackup(
                            BackupRequest(
                                packageName = app.packageName,
                                userId = app.userId,
                                mode = mode,
                                compression = codec,
                                items = selectedItems.ifEmpty { setOf(BackupItemType.APK) },
                                encryptData = encryptData,
                                encryptApk = encryptApk,
                                passphrase = passphrase,
                                destId = destId,
                                verify = verify,
                                dryRun = false,
                                includeSsaid = includeSsaid,
                                includeNetpolicy = isRooted && includeNetpolicy,
                                note = noteText
                            )
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("single_app_start_backup_button")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (encryptionNeedsPassphrase) "Enter Password" else "Start Backup",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            }
        }
    }

    if (confirmSsaidDialog) {
        DestructiveConfirmDialog(
            title = "Include Device SSAID?",
            message = "Restoring SSAID modifies the app's device ID and requires a reboot. Include it?",
            confirmLabel = "Enable SSAID",
            onConfirm = { includeSsaid = true; confirmSsaidDialog = false },
            onDismiss = { confirmSsaidDialog = false }
        )
    }

    pendingDeleteRecord?.let { rec ->
        DestructiveConfirmDialog(
            title = "Delete Backup?",
            message = "Permanently delete v${rec.versionName} (${formatFriendlyTimestamp(rec.createdAt)}) backup for ${app.label}?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteRecord = null
            },
            onDismiss = { pendingDeleteRecord = null }
        )
    }

    pendingRestoreRecord?.let { rec ->
        SwiftRestoreBottomSheet(
            record = rec,
            isRooted = isRooted,
            passStatus = passStatus,
            onDismiss = { pendingRestoreRecord = null },
            onConfirm = { req ->
                pendingRestoreRecord = null
                onStartRestore(req)
            }
        )
    }

    editingNoteRecord?.let { rec ->
        var note by remember { mutableStateOf(rec.note) }
        var tags by remember { mutableStateOf(rec.tags.joinToString(", ")) }
        AlertDialog(
            onDismissRequest = { editingNoteRecord = null },
            title = { Text("Note & Tags") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("Note") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = tags, onValueChange = { tags = it }, label = { Text("Tags (comma separated)") }, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(onClick = { onUpdateNote(rec.ref, note, tags); editingNoteRecord = null }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editingNoteRecord = null }) { Text("Cancel") } }
        )
    }

    if (showAppPassphraseDialog) {
        var newPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAppPassphraseDialog = false },
            title = { Text("App Password (${app.label})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = if (passStatus.appSet) {
                            "A dedicated password is saved for ${app.label}. Enter a new one to replace it, or clear it."
                        } else {
                            "Save a dedicated password used automatically when backing up or restoring ${app.label}."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    SecretTextField(value = newPass, onValueChange = { newPass = it }, label = "App Default Password")
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (passStatus.appSet) {
                        TextButton(onClick = {
                            onSetAppPassphrase(app.packageName, "")
                            showAppPassphraseDialog = false
                        }) { Text("Clear", color = vault.danger) }
                    }
                    Button(
                        enabled = newPass.isNotBlank(),
                        onClick = {
                            onSetAppPassphrase(app.packageName, newPass)
                            showAppPassphraseDialog = false
                        }
                    ) { Text("Save") }
                }
            },
            dismissButton = { TextButton(onClick = { showAppPassphraseDialog = false }) { Text("Cancel") } }
        )
    }

    if (showAppRulesDialog) {
        var includeText by remember(app.packageName, engineConfig) {
            mutableStateOf(engineConfig.appIncludeGlobs[app.packageName].orEmpty().joinToString(", "))
        }
        var excludeText by remember(app.packageName, engineConfig) {
            mutableStateOf(engineConfig.appExcludeGlobs[app.packageName].orEmpty().joinToString(", "))
        }
        var maxSizeText by remember(app.packageName, engineConfig) {
            mutableStateOf((engineConfig.appMaxSizeMb[app.packageName] ?: 0).takeIf { it > 0 }?.toString().orEmpty())
        }
        AlertDialog(
            onDismissRequest = { showAppRulesDialog = false },
            title = { Text("Per-app filters & size limit") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Comma-separated glob patterns (e.g. saves/**, *.db) and optional max size cap in MiB.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = includeText,
                        onValueChange = { includeText = it },
                        label = { Text("Include globs (blank = all)") },
                        placeholder = { Text("saves/**, config/*.xml") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("app_include_globs_input")
                    )
                    OutlinedTextField(
                        value = excludeText,
                        onValueChange = { excludeText = it },
                        label = { Text("Exclude globs") },
                        placeholder = { Text("cache/**, *.tmp, logs/**") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("app_exclude_globs_input")
                    )
                    OutlinedTextField(
                        value = maxSizeText,
                        onValueChange = { maxSizeText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Max size limit (MiB, 0 = unlimited)") },
                        placeholder = { Text("e.g. 500") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("app_max_size_mb_input")
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val inc = includeText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                        val exc = excludeText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                        val maxMb = maxSizeText.toIntOrNull() ?: 0
                        onSaveAppBackupRules(app.packageName, inc, exc, maxMb)
                        showAppRulesDialog = false
                    },
                    modifier = Modifier.testTag("app_rules_save_button")
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showAppRulesDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showEditTagsDialog) {
        var rawTags by remember(app.packageName, appTags) { mutableStateOf(appTags.joinToString(", ")) }
        AlertDialog(
            onDismissRequest = { showEditTagsDialog = false },
            title = { Text("Tags for ${app.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Separate tags with commas to organize apps for batch selection and search.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = rawTags,
                        onValueChange = { rawTags = it },
                        label = { Text("Tags") },
                        placeholder = { Text("e.g. games, finance, daily") },
                        shape = RoundedCornerShape(14.dp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    shape = CircleShape,
                    onClick = {
                        onSetAppTags(rawTags)
                        showEditTagsDialog = false
                    }
                ) { Text("Save tags") }
            },
            dismissButton = {
                TextButton(onClick = { showEditTagsDialog = false }) { Text("Cancel") }
            }
        )
    }

    inspectingBackupRef?.let { ref ->
        var unlockPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = {
                inspectingBackupRef = null
                onClearInspectedBackup()
            },
            title = { Text("Backup Details") },
            text = {
                val info = inspectedBackupInfo
                val err = inspectedBackupInfoError
                when {
                    info == null && err == null -> {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            contentAlignment = Alignment.Center
                        ) { CircularProgressIndicator() }
                    }
                    info == null -> {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(err.orEmpty(), style = MaterialTheme.typography.bodySmall, color = vault.danger)
                            SecretTextField(value = unlockPass, onValueChange = { unlockPass = it }, label = "Unlock with Password")
                            Button(
                                enabled = unlockPass.isNotBlank(),
                                onClick = { onInspectBackup(ref, unlockPass) },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Unlock Details") }
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier.heightIn(max = 360.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                Text(
                                    "${info.label} · v${info.versionName} (${info.versionCode})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "Created: ${formatFriendlyTimestamp(info.createdAt)} · User ${info.userId} · ${info.mode.uppercase()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (info.deviceSdk > 0 || info.deviceAbi.isNotBlank()) {
                                    Text(
                                        "Device: SDK ${info.deviceSdk} · ${info.deviceAbi} · ${info.deviceRoot.ifBlank { "standard" }}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    "Permissions: ${info.grantedPermsCount}/${info.runtimePermsCount} runtime · ${info.appopsCount} appops" +
                                        if (info.hasSsaid) " · SSAID saved" else "",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            if (info.locked && !info.unlocked) {
                                item {
                                    SecretTextField(value = unlockPass, onValueChange = { unlockPass = it }, label = "Password to inspect manifest")
                                    Spacer(Modifier.height(6.dp))
                                    Button(
                                        enabled = unlockPass.isNotBlank(),
                                        onClick = { onInspectBackup(ref, unlockPass) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) { Text("Unlock Manifest") }
                                }
                            } else {
                                item { HorizontalDivider() }
                                items(info.items) { part ->
                                    Column(modifier = Modifier.padding(vertical = 2.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(part.type.uppercase(), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                            Text(RevFormatters.formatBytes(part.sizeBytes), style = MaterialTheme.typography.labelSmall, fontFamily = MonoFontFamily)
                                        }
                                        if (part.archive.isNotBlank()) {
                                            Text(part.archive, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        if (part.sha256.isNotBlank()) {
                                            Text(
                                                "sha256: ${part.sha256.take(20)}…",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontFamily = MonoFontFamily,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    inspectingBackupRef = null
                    onClearInspectedBackup()
                }) { Text("Close") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SwiftRestoreBottomSheet(
    record: BackupRecord,
    isRooted: Boolean,
    passStatus: PassphraseStatus = PassphraseStatus(),
    onDismiss: () -> Unit,
    onConfirm: (RestoreRequest) -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    var testOnly by remember { mutableStateOf(false) }
    var dataOnly by remember { mutableStateOf(false) }
    var spoofInstaller by remember { mutableStateOf(true) }
    var deepSpoof by remember { mutableStateOf(false) }
    var cleanRestore by remember { mutableStateOf(false) }
    var asSystem by remember { mutableStateOf(false) }
    var includeSsaid by remember { mutableStateOf(false) }
    var includeNetpolicy by remember { mutableStateOf(false) }
    var allowDowngrade by remember { mutableStateOf(false) }
    var inPlaceDowngrade by remember { mutableStateOf(false) }
    var includeMagiskDenyList by remember { mutableStateOf(true) }
    var showAdvanced by remember { mutableStateOf(false) }
    var selectedItems by remember(record.ref) {
        mutableStateOf(
            record.items.mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey == key } }.toSet()
        )
    }
    val hasSavedPass = passStatus.appSet || passStatus.globalSet

    val restoreSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = restoreSheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Restore options",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                BackupItemType.entries.filter { record.items.contains(it.apiKey) || it == BackupItemType.APK }.forEach { item ->
                    val availableInMode = isRooted || item in setOf(
                        BackupItemType.APK,
                        BackupItemType.MEDIA,
                        BackupItemType.OBB,
                        BackupItemType.EXTERNAL
                    )
                    val active = selectedItems.contains(item) && availableInMode
                    SwiftSelectablePartPill(
                        title = if (availableInMode) item.shortPillLabel() else "${item.shortPillLabel()} (Root)",
                        selected = active,
                        icon = item.pillIcon(),
                        onClick = {
                            if (availableInMode) {
                                selectedItems = if (active) selectedItems - item else selectedItems + item
                            }
                        }
                    )
                }
            }

            if (record.encrypted) {
                SecretTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = "Backup Password",
                    supportingText = if (hasSavedPass && passphrase.isBlank()) "Saved password available if left blank" else null
                )
            }

            GroupedListCard {
                GroupedListRow(
                    title = "Advanced restore options",
                    subtitle = when {
                        testOnly -> "Verify archive only (no changes made)"
                        !isRooted -> "Reinstalls APK + Splits and restores saved media files"
                        dataOnly -> "Data-only restore (keep current APK)"
                        spoofInstaller -> "Set Play Store as installer"
                        else -> "Standard restore"
                    },
                    icon = Icons.Rounded.Tune,
                    onClick = { showAdvanced = !showAdvanced },
                    trailing = {
                        Icon(if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
                    }
                )
                AnimatedVisibility(visible = showAdvanced) {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Verify backup only (no changes)", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                            Switch(checked = testOnly, onCheckedChange = { testOnly = it })
                        }
                        if (isRooted && !testOnly) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Data-only (keep current APK)", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = dataOnly,
                                    onCheckedChange = { dataOnly = it },
                                    modifier = Modifier.testTag("restore_data_only_switch")
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Clean restore (wipe existing data first)", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = cleanRestore,
                                    onCheckedChange = { cleanRestore = it },
                                    modifier = Modifier.testTag("restore_clean_switch")
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Set Play Store as installer", style = MaterialTheme.typography.bodySmall)
                                Switch(checked = spoofInstaller, onCheckedChange = { spoofInstaller = it })
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Full Play Store match", style = MaterialTheme.typography.bodySmall)
                                Switch(checked = deepSpoof, onCheckedChange = { deepSpoof = it })
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Install as System App", style = MaterialTheme.typography.bodySmall)
                                Switch(checked = asSystem, onCheckedChange = { asSystem = it })
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Restore Network Policy", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = includeNetpolicy,
                                    onCheckedChange = { includeNetpolicy = it },
                                    modifier = Modifier.testTag("restore_netpolicy_switch")
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Restore App Device ID (SSAID)", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = includeSsaid,
                                    onCheckedChange = { includeSsaid = it },
                                    modifier = Modifier.testTag("restore_ssaid_switch")
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Allow APK downgrade (older version)", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = allowDowngrade,
                                    onCheckedChange = {
                                        allowDowngrade = it
                                        if (!it) inPlaceDowngrade = false
                                    },
                                    modifier = Modifier.testTag("restore_allow_downgrade_switch")
                                )
                            }
                            if (allowDowngrade) {
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("In-place downgrade (pm install -r -d)", style = MaterialTheme.typography.bodySmall)
                                    Switch(
                                        checked = inPlaceDowngrade,
                                        onCheckedChange = { inPlaceDowngrade = it },
                                        modifier = Modifier.testTag("restore_inplace_downgrade_switch")
                                    )
                                }
                            }
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("Restore Magisk DenyList state", style = MaterialTheme.typography.bodySmall)
                                Switch(
                                    checked = includeMagiskDenyList,
                                    onCheckedChange = { includeMagiskDenyList = it },
                                    modifier = Modifier.testTag("restore_magisk_denylist_switch")
                                )
                            }
                        }
                    }
                }
            }

        }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                Button(
                    enabled = (!record.encrypted || passphrase.isNotBlank() || hasSavedPass) && selectedItems.isNotEmpty(),
                    onClick = {
                        onConfirm(
                            RestoreRequest(
                                ref = record.ref,
                                packageName = record.packageName,
                                items = selectedItems,
                                testOnly = testOnly,
                                passphrase = passphrase,
                                includeSsaid = isRooted && includeSsaid,
                                includeNetpolicy = isRooted && includeNetpolicy,
                                spoofInstaller = isRooted && spoofInstaller,
                                deepSpoof = isRooted && deepSpoof,
                                asSystem = isRooted && asSystem,
                                dataOnly = isRooted && dataOnly,
                                cleanRestore = isRooted && cleanRestore,
                                allowDowngrade = allowDowngrade,
                                inPlaceDowngrade = isRooted && inPlaceDowngrade,
                                includeMagiskDenyList = isRooted && includeMagiskDenyList
                            )
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("single_app_restore_confirm_button")
                ) {
                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (testOnly) "Verify Snapshot" else "Restore Now", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
