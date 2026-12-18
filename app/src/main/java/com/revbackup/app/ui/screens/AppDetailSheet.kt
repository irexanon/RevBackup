package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.rememberPressMorphShape

private fun BackupItemType.swiftShortLabel(): String = when (this) {
    BackupItemType.APK -> "APKs"
    BackupItemType.DATA -> "Data"
    BackupItemType.DATA_DE -> "Protected data"
    BackupItemType.EXTERNAL -> "Ext. data"
    BackupItemType.OBB -> "Expansion"
    BackupItemType.MEDIA -> "Media"
    BackupItemType.PERMISSIONS -> "Permissions"
    BackupItemType.PROFILES -> "Profiles"
    BackupItemType.SSAID -> "SSAID"
}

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
    onOpenCloudSetup: () -> Unit
) {
    val context = LocalContext.current
    val vault = LocalVaultColors.current
    var menuExpanded by remember { mutableStateOf(false) }

    var mode by remember(app.packageName, engineConfig.defaultBackupMode) {
        mutableStateOf(
            BackupMode.entries.firstOrNull { it.apiKey == engineConfig.defaultBackupMode } ?: BackupMode.FULL
        )
    }
    var codec by remember(app.packageName, engineConfig.compression) {
        mutableStateOf(CompressionCodec.fromApiKey(engineConfig.compression))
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

    val isStandardStrategy = !engineConfig.encryptionPasswordStrategy.equals("advanced", ignoreCase = true)
    val hasSavedPass = isStandardStrategy || passStatus.appSet || passStatus.globalSet
    val encryptionNeedsPassphrase = (encryptData || encryptApk) && passphrase.isBlank() && !hasSavedPass

    BackHandler(onBack = onBack)

    val latestBackup = remember(backups) { backups.firstOrNull() }
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val cardCorner = if (isExpressive) 28.dp else 24.dp
    val cardSurface = if (isExpressive) cs.surfaceContainerLow else cs.surfaceContainer
    Scaffold(
        containerColor = if (isExpressive) cs.background else cs.surface,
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
            // Card 1: App Overview & Backup Card
            item {
                val apkBytes = sizeBreakdown?.apkBytes ?: app.apkSizeBytes
                val dataBytes = sizeBreakdown?.extraMediaAndDataBytes ?: 0L
                val totalBytes = apkBytes + dataBytes

                Surface(
                    shape = RoundedCornerShape(cardCorner),
                    color = cardSurface,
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

                        // Compact Swift-style Action Pills (Open / Uninstall / App info)
                        if (app.isInstalled) {
                            val launchIntent = remember(app.packageName) {
                                context.packageManager.getLaunchIntentForPackage(app.packageName)
                            }
                            val openPillBg = cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainer)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    onClick = {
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
                                    shape = CircleShape,
                                    color = openPillBg,
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .height(38.dp)
                                        .testTag(if (launchIntent != null) "app_detail_launch_button" else "app_detail_info_button")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (launchIntent != null) Icons.AutoMirrored.Rounded.OpenInNew else Icons.Rounded.Info,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            text = if (launchIntent != null) "Open" else "App info",
                                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                            color = cs.primary
                                        )
                                    }
                                }

                                if (!app.isSystem) {
                                    Surface(
                                        onClick = {
                                            runCatching {
                                                context.startActivity(
                                                    Intent(
                                                        Intent.ACTION_DELETE,
                                                        Uri.parse("package:${app.packageName}")
                                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                )
                                            }
                                        },
                                        shape = CircleShape,
                                        color = openPillBg,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .height(38.dp)
                                            .testTag("app_detail_uninstall_button")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteOutline,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "Uninstall",
                                                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                                color = cs.primary
                                            )
                                        }
                                    }
                                }

                                if (launchIntent != null) {
                                    Surface(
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
                                        color = openPillBg,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .height(38.dp)
                                            .testTag("app_detail_info_button")
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Info,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                            Text(
                                                text = "App info",
                                                style = MaterialTheme.typography.labelLarge.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                                                color = cs.primary
                                            )
                                        }
                                    }
                                }
                            }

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
                                        shape = RoundedCornerShape(22.dp),
                                        color = openPillBg,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp)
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
                                        shape = RoundedCornerShape(22.dp),
                                        color = openPillBg,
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
                                                    shape = RoundedCornerShape(22.dp),
                                                    color = openPillBg,
                                                    modifier = Modifier.weight(1f)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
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

                            // Primary (+ Backup) CTA Row
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (isExpressive) {
                                    M3ExpressiveButton(
                                        text = "Backup",
                                        onClick = { showAdvancedSheet = true },
                                        icon = Icons.Rounded.Add,
                                        style = M3ButtonStyle.FILLED,
                                        size = M3ButtonSize.DEFAULT,
                                        modifier = Modifier.testTag("app_start_backup_button")
                                    )
                                } else {
                                    Button(
                                        onClick = { showAdvancedSheet = true },
                                        shape = CircleShape,
                                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .height(42.dp)
                                            .testTag("app_start_backup_button")
                                    ) {
                                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Backup",
                                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                                        )
                                    }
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

            // Card 2: Device Backups Card
            item {
                Surface(
                    shape = RoundedCornerShape(cardCorner),
                    color = cardSurface,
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
                                if (isExpressive) {
                                    M3ExpressiveShapeBadge(
                                        icon = Icons.Rounded.CreateNewFolder,
                                        shapeKind = M3ShapeKind.COOKIE_7_SIDED,
                                        containerColor = cs.secondaryContainer,
                                        iconTint = cs.onSecondaryContainer,
                                        size = 68.dp,
                                        iconSize = 30.dp
                                    )
                                } else {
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
                                            if (isExpressive) {
                                                M3ExpressiveButton(
                                                    text = "Restore",
                                                    onClick = { pendingRestoreRecord = rec },
                                                    icon = Icons.Rounded.Restore,
                                                    style = M3ButtonStyle.FILLED,
                                                    size = M3ButtonSize.DEFAULT,
                                                    modifier = if (idx == 0) Modifier.testTag("app_quick_restore_button") else Modifier
                                                )
                                            } else {
                                                Button(
                                                    onClick = { pendingRestoreRecord = rec },
                                                    shape = CircleShape,
                                                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                                                    modifier = (if (idx == 0) Modifier.testTag("app_quick_restore_button") else Modifier)
                                                        .minimumInteractiveComponentSize()
                                                        .height(42.dp)
                                                ) {
                                                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(6.dp))
                                                    Text(
                                                        text = "Restore",
                                                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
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

            // Card 3: Cloud Backups Card
            if (RevFeatureFlags.isCloudEnabled) item {
                val remoteDests = remember(destinations) { destinations.filter { it.id != "local" } }
                Surface(
                    shape = RoundedCornerShape(cardCorner),
                    color = cardSurface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        Text(
                            text = "Cloud backups",
                            style = if (isExpressive) MaterialTheme.emphasizedTypography.titleMedium else MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (remoteDests.isEmpty()) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                if (isExpressive) {
                                    M3ExpressiveShapeBadge(
                                        icon = Icons.Rounded.CloudOff,
                                        shapeKind = M3ShapeKind.CLOVER_4_LEAF,
                                        containerColor = cs.secondaryContainer,
                                        iconTint = cs.onSecondaryContainer,
                                        size = 68.dp,
                                        iconSize = 28.dp
                                    )
                                } else {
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
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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

    if (showAdvancedSheet) {
        var showPartsHelp by remember { mutableStateOf(false) }
        val backupSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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
                    sb == null -> true
                    t == BackupItemType.DATA -> sb.dataBytes > 0L
                    t == BackupItemType.EXTERNAL -> sb.externalBytes > 0L
                    t == BackupItemType.OBB -> sb.obbBytes > 0L
                    t == BackupItemType.MEDIA -> sb.mediaBytes > 0L
                    else -> false
                }
            }
        }

        ModalBottomSheet(
            onDismissRequest = { showAdvancedSheet = false },
            sheetState = backupSheetState,
            containerColor = cs.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
            dragHandle = {
                if (isExpressive) {
                    M3ExpressiveSheetDragHandle()
                } else {
                    Box(
                        modifier = Modifier
                            .padding(top = 12.dp, bottom = 4.dp)
                            .width(36.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(cs.outlineVariant)
                    )
                }
            }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(top = 6.dp, bottom = 22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 1. User app parts (Swift SS #5 exact outlined 2-column pills)
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "User app parts",
                            style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Medium),
                            color = cs.onSurface
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularIconButton(
                                icon = Icons.Rounded.HelpOutline,
                                contentDescription = "Help about user app parts",
                                onClick = { showPartsHelp = !showPartsHelp },
                                containerColor = cs.surfaceContainerHigh,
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
                                containerColor = if (allSelected) cs.primary else cs.surfaceContainerHigh,
                                contentColor = if (allSelected) cs.onPrimary else cs.onSurfaceVariant,
                                size = 34.dp
                            )
                        }
                    }

                    AnimatedVisibility(visible = showPartsHelp) {
                        Text(
                            text = if (isRooted) {
                                "Pick what to capture for ${app.label}. Compression and AES-256 encryption follow your centralized Settings."
                            } else {
                                "Non-root mode captures APK installers, media, OBB game resources, and public Android/data files."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        availableParts.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                pair.forEach { (itemPart, label) ->
                                    val checked = selectedItems.contains(itemPart)
                                    val partBytes = when (itemPart) {
                                        BackupItemType.APK -> sizeBreakdown?.apkBytes ?: app.apkSizeBytes
                                        BackupItemType.DATA -> sizeBreakdown?.dataBytes ?: 0L
                                        BackupItemType.EXTERNAL -> sizeBreakdown?.externalBytes ?: 0L
                                        BackupItemType.OBB -> sizeBreakdown?.obbBytes ?: 0L
                                        BackupItemType.MEDIA -> sizeBreakdown?.mediaBytes ?: 0L
                                        else -> 0L
                                    }
                                    SwiftSheetPartPill(
                                        title = label,
                                        subtitle = if (partBytes > 0L) RevFormatters.formatBytes(partBytes) else null,
                                        selected = checked,
                                        onClick = {
                                            selectedItems = if (checked) selectedItems - itemPart else selectedItems + itemPart
                                        },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                // 2. Select backup locations (2-Column Device / Cloud outlined pills)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Select backup locations",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Medium),
                        color = cs.onSurface
                    )
                    val remoteDests = remember(destinations) {
                        if (RevFeatureFlags.isCloudEnabled) destinations.filter { it.id != "local" } else emptyList()
                    }
                    val rows = when {
                        !RevFeatureFlags.isCloudEnabled -> listOf(listOf(Triple("local", "Device", true)))
                        remoteDests.isEmpty() -> listOf(listOf(Triple("local", "Device", true), Triple("__link_cloud__", "Cloud", false)))
                        else -> (listOf(Triple("local", "Device", true)) + remoteDests.map {
                            Triple(it.id, if (remoteDests.size == 1) "Cloud" else it.name, true)
                        }).chunked(2)
                    }
                    rows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            rowItems.forEach { (id, label, enabled) ->
                                val selected = destId == id
                                SwiftSheetPartPill(
                                    title = label,
                                    subtitle = null,
                                    selected = selected,
                                    unselectedIcon = if (id == "local") Icons.Rounded.Smartphone else Icons.Rounded.CloudQueue,
                                    onClick = {
                                        if (enabled) destId = id
                                        else {
                                            showAdvancedSheet = false
                                            onOpenCloudSetup()
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }

                // 3. Optional backup note + Save parts default (encryption & engine centralized in Settings)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        label = { Text("Backup note (optional)", style = MaterialTheme.typography.bodySmall) },
                        placeholder = { Text("e.g. Before update", style = MaterialTheme.typography.bodySmall) },
                        textStyle = MaterialTheme.typography.bodyMedium,
                        shape = RoundedCornerShape(14.dp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            onClick = { onSaveAppDefaultItems(app.packageName, selectedItems.map { it.apiKey }) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "Save parts as default",
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.primary
                            )
                        }
                    }
                }

                // 4. Primary full-width Backup CTA
                val confirmBackup: () -> Unit = {
                    showAdvancedSheet = false
                    val finalItems = buildSet {
                        addAll(selectedItems)
                        if (isRooted && selectedItems.contains(BackupItemType.DATA)) {
                            add(BackupItemType.DATA_DE)
                            add(BackupItemType.PERMISSIONS)
                        }
                    }
                    onStartBackup(
                        BackupRequest(
                            packageName = app.packageName,
                            userId = app.userId,
                            mode = mode,
                            compression = CompressionCodec.fromApiKey(engineConfig.compression),
                            items = finalItems.ifEmpty { setOf(BackupItemType.APK) },
                            encryptData = engineConfig.encryptDataDefault,
                            encryptApk = engineConfig.encryptApkDefault,
                            passphrase = "",
                            destId = destId,
                            verify = engineConfig.verifyByDefault,
                            dryRun = false,
                            includeSsaid = isRooted && engineConfig.includeSsaidDefault,
                            includeNetpolicy = isRooted && engineConfig.includeNetpolicyDefault,
                            note = noteText
                        )
                    )
                }
                if (isExpressive) {
                    M3ExpressiveButton(
                        text = "BACKUP",
                        onClick = confirmBackup,
                        enabled = selectedItems.isNotEmpty(),
                        icon = Icons.Rounded.Add,
                        style = M3ButtonStyle.FILLED,
                        size = M3ButtonSize.MEDIUM,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("single_backup_confirm_button")
                    )
                } else {
                    Button(
                        enabled = selectedItems.isNotEmpty(),
                        onClick = confirmBackup,
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("single_backup_confirm_button")
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "BACKUP",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp
                            )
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
            engineConfig = engineConfig,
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
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isExpressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    text = "Backup Details",
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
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
                        ) {
                            if (isExpressive) {
                                M3ExpressiveLoadingIndicator(size = 48.dp, contained = true)
                            } else {
                                CircularProgressIndicator()
                            }
                        }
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

@Composable
private fun SwiftSheetPartPill(
    title: String,
    subtitle: String?,
    selected: Boolean,
    unselectedIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.Add,
    enabled: Boolean = true,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val pillRadius by androidx.compose.animation.core.animateDpAsState(
        targetValue = if (!isExpressive || selected) 28.dp else 16.dp,
        animationSpec = com.revbackup.app.ui.theme.RevMotion.fastSpatial(),
        label = "m3e_part_pill_radius"
    )
    val borderColor = when {
        !enabled -> cs.outlineVariant.copy(alpha = 0.28f)
        selected -> cs.primary
        else -> cs.outlineVariant.copy(alpha = 0.65f)
    }
    val container = when {
        !enabled -> cs.surfaceContainer.copy(alpha = 0.45f)
        selected && isExpressive -> cs.primaryContainer
        selected -> cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow)
        isExpressive -> cs.surfaceContainer
        else -> Color.Transparent
    }
    val contentTint = when {
        !enabled -> cs.onSurfaceVariant.copy(alpha = 0.45f)
        selected && isExpressive -> cs.onPrimaryContainer
        selected -> cs.primary
        else -> cs.onSurface
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(pillRadius),
        color = container,
        contentColor = contentTint,
        border = if (isExpressive && selected) null else BorderStroke(if (selected) 1.3.dp else 1.dp, borderColor),
        modifier = modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = if (subtitle != null) 54.dp else 46.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (selected) Icons.Rounded.Check else unselectedIcon,
                contentDescription = null,
                tint = contentTint,
                modifier = Modifier.size(18.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = contentTint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = if (selected) cs.onSurface else cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactAdvancedSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 42.dp)
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall.copy(
                fontSize = 12.5.sp,
                lineHeight = 16.sp,
                fontWeight = if (emphasized) FontWeight.Medium else FontWeight.Normal
            ),
            color = cs.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        )
        RevBackupSwitch(
            checked = checked,
            onCheckedChange = null
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SwiftRestoreBottomSheet(
    record: BackupRecord,
    isRooted: Boolean,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    passStatus: PassphraseStatus = PassphraseStatus(),
    onDismiss: () -> Unit,
    onConfirm: (RestoreRequest) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var passphrase by remember { mutableStateOf("") }
    var testOnly by remember { mutableStateOf(false) }
    var dataOnly by remember { mutableStateOf(false) }
    var spoofInstaller by remember(engineConfig.forcePlayStoreInstaller) { mutableStateOf(engineConfig.forcePlayStoreInstaller) }
    var deepSpoof by remember { mutableStateOf(false) }
    var cleanRestore by remember { mutableStateOf(false) }
    var asSystem by remember { mutableStateOf(false) }
    var includeSsaid by remember { mutableStateOf(false) }
    var includeNetpolicy by remember { mutableStateOf(false) }
    var allowDowngrade by remember { mutableStateOf(false) }
    var inPlaceDowngrade by remember { mutableStateOf(false) }
    var includeMagiskDenyList by remember { mutableStateOf(true) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showPartsHelp by remember { mutableStateOf(false) }

    val availableRestoreItems = remember(record.ref) {
        BackupItemType.entries.filter { record.items.contains(it.apiKey) || it == BackupItemType.APK }
    }
    var selectedItems by remember(record.ref) {
        mutableStateOf(
            record.items.mapNotNull { key -> BackupItemType.entries.firstOrNull { it.apiKey == key } }
                .filter { isRooted || it in setOf(BackupItemType.APK, BackupItemType.MEDIA, BackupItemType.OBB, BackupItemType.EXTERNAL) }
                .toSet()
                .ifEmpty { setOf(BackupItemType.APK) }
        )
    }

    val isStandardStrategy = !engineConfig.encryptionPasswordStrategy.equals("advanced", ignoreCase = true)
    val needsManualPassInput = record.encrypted && !isStandardStrategy && !passStatus.globalSet && !passStatus.appSet

    val isExpressiveSheet = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressiveSheet) 28.dp else 24.dp, topEnd = if (isExpressiveSheet) 28.dp else 24.dp),
        dragHandle = {
            if (isExpressiveSheet) {
                M3ExpressiveSheetDragHandle()
            } else {
                Box(
                    modifier = Modifier
                        .padding(top = 12.dp, bottom = 4.dp)
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(cs.outlineVariant)
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(top = 6.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Swift SS #8 User app parts 2-column outlined pill grid
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "User app parts",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.5.sp, fontWeight = FontWeight.Medium),
                        color = cs.onSurface
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularIconButton(
                            icon = Icons.Rounded.HelpOutline,
                            contentDescription = "Help about restore parts",
                            onClick = { showPartsHelp = !showPartsHelp },
                            containerColor = cs.surfaceContainerHigh,
                            contentColor = cs.onSurfaceVariant,
                            size = 34.dp
                        )
                        val selectableAll = availableRestoreItems.filter {
                            isRooted || it in setOf(BackupItemType.APK, BackupItemType.MEDIA, BackupItemType.OBB, BackupItemType.EXTERNAL)
                        }.toSet()
                        val allSelected = selectableAll.isNotEmpty() && selectedItems.containsAll(selectableAll)
                        CircularIconButton(
                            icon = Icons.Rounded.Check,
                            contentDescription = if (allSelected) "Select APKs only" else "Select all parts",
                            onClick = {
                                selectedItems = if (allSelected) setOf(BackupItemType.APK) else selectableAll
                            },
                            containerColor = if (allSelected) cs.primary else cs.surfaceContainerHigh,
                            contentColor = if (allSelected) cs.onPrimary else cs.onSurfaceVariant,
                            size = 34.dp
                        )
                    }
                }

                AnimatedVisibility(visible = showPartsHelp) {
                    Text(
                        text = if (isRooted) {
                            "Choose which backed-up parts to restore. Encrypted backups unlock automatically with your centralized encryption settings."
                        } else {
                            "Restores saved APKs + Split bundles and accessible external files."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    availableRestoreItems.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            pair.forEach { item ->
                                val availableInMode = isRooted || item in setOf(
                                    BackupItemType.APK,
                                    BackupItemType.MEDIA,
                                    BackupItemType.OBB,
                                    BackupItemType.EXTERNAL
                                )
                                val active = selectedItems.contains(item) && availableInMode
                                SwiftSheetPartPill(
                                    title = if (availableInMode) item.swiftShortLabel() else "${item.swiftShortLabel()} (Root)",
                                    subtitle = null,
                                    selected = active,
                                    enabled = availableInMode,
                                    onClick = {
                                        if (availableInMode) {
                                            selectedItems = if (active) selectedItems - item else selectedItems + item
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (pair.size == 1) Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }

            if (needsManualPassInput) {
                SecretTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it },
                    label = "Backup password",
                    supportingText = "Enter the password used to encrypt this backup"
                )
            }

            // 2. Compact collapsible Advanced options (crisp smaller typography, zero switch overlap!)
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = cs.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .clickable { showAdvanced = !showAdvanced }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainer)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = null,
                                tint = cs.primary,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(1.dp)
                        ) {
                            Text(
                                text = "Advanced options",
                                style = MaterialTheme.typography.titleSmall.copy(
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = cs.onSurface
                            )
                            Text(
                                text = when {
                                    testOnly -> "Verify archive only"
                                    !isRooted -> "Standard APK & media restore"
                                    dataOnly -> "Data-only (keep current APK)"
                                    cleanRestore -> "Clean wipe & restore"
                                    spoofInstaller -> "Play Store installer"
                                    else -> "Standard restore"
                                },
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Icon(
                            imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (showAdvanced) "Collapse advanced options" else "Expand advanced options",
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    AnimatedVisibility(visible = showAdvanced) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            HorizontalDivider(
                                modifier = Modifier.padding(bottom = 6.dp),
                                thickness = 0.5.dp,
                                color = cs.outlineVariant.copy(alpha = 0.4f)
                            )
                            CompactAdvancedSwitchRow(
                                title = "Verify backup only (no changes)",
                                checked = testOnly,
                                onCheckedChange = { testOnly = it },
                                emphasized = true
                            )
                            if (isRooted && !testOnly) {
                                CompactAdvancedSwitchRow(
                                    title = "Data-only (keep current APK)",
                                    checked = dataOnly,
                                    onCheckedChange = { dataOnly = it },
                                    modifier = Modifier.testTag("restore_data_only_switch")
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Clean restore (wipe existing data first)",
                                    checked = cleanRestore,
                                    onCheckedChange = { cleanRestore = it },
                                    modifier = Modifier.testTag("restore_clean_switch")
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Set Play Store as installer",
                                    checked = spoofInstaller,
                                    onCheckedChange = { spoofInstaller = it }
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Full Play Store match",
                                    checked = deepSpoof,
                                    onCheckedChange = { deepSpoof = it }
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Install as System App",
                                    checked = asSystem,
                                    onCheckedChange = { asSystem = it }
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Restore Network Policy",
                                    checked = includeNetpolicy,
                                    onCheckedChange = { includeNetpolicy = it },
                                    modifier = Modifier.testTag("restore_netpolicy_switch")
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Restore App Device ID (SSAID)",
                                    checked = includeSsaid,
                                    onCheckedChange = { includeSsaid = it },
                                    modifier = Modifier.testTag("restore_ssaid_switch")
                                )
                                CompactAdvancedSwitchRow(
                                    title = "Allow APK downgrade (older version)",
                                    checked = allowDowngrade,
                                    onCheckedChange = {
                                        allowDowngrade = it
                                        if (!it) inPlaceDowngrade = false
                                    },
                                    modifier = Modifier.testTag("restore_allow_downgrade_switch")
                                )
                                if (allowDowngrade) {
                                    CompactAdvancedSwitchRow(
                                        title = "In-place downgrade (pm install -r -d)",
                                        checked = inPlaceDowngrade,
                                        onCheckedChange = { inPlaceDowngrade = it },
                                        modifier = Modifier.testTag("restore_inplace_downgrade_switch")
                                    )
                                }
                                CompactAdvancedSwitchRow(
                                    title = "Restore Magisk DenyList state",
                                    checked = includeMagiskDenyList,
                                    onCheckedChange = { includeMagiskDenyList = it },
                                    modifier = Modifier.testTag("restore_magisk_denylist_switch")
                                )
                            }
                        }
                    }
                }
            }

            // 3. Primary full-width Restore CTA
            val confirmRestore: () -> Unit = {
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
            }
            if (isExpressiveSheet) {
                M3ExpressiveButton(
                    text = if (testOnly) "VERIFY SNAPSHOT" else "RESTORE",
                    onClick = confirmRestore,
                    enabled = selectedItems.isNotEmpty(),
                    icon = Icons.Rounded.Restore,
                    style = M3ButtonStyle.FILLED,
                    size = M3ButtonSize.MEDIUM,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("single_restore_confirm_button")
                )
            } else {
                Button(
                    enabled = selectedItems.isNotEmpty(),
                    onClick = confirmRestore,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("single_restore_confirm_button")
                ) {
                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (testOnly) "VERIFY SNAPSHOT" else "RESTORE",
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp
                        )
                    )
                }
            }
        }
    }
}
