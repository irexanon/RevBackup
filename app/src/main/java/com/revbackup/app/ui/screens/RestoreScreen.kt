package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography

private enum class RestoreTabSource(val label: String) {
    THIS_PHONE("This phone"),
    SWIFT("Swift Backup"),
    NEO("Neo-Backup"),
    DATABACKUP("DataBackup")
}

/**
 * Calm, state-driven Restore screen inspired by Swift Backup:
 * - True Empty State when no local backups exist (no 0-B hero, no disabled CTA, no empty password box).
 * - Clean Populated State with snapshot summary, app restore picker, conditional encryption input,
 *   first-class Swift Backup importer + APK/Bundle (.apks/.apkm/.xapk) installer.
 */
@Composable
fun MigrateScreen(
    source: ImportSourceType,
    scanPath: String,
    candidates: List<ImportCandidate>,
    isScanning: Boolean,
    backups: List<BackupRecord> = emptyList(),
    specialBackupsCount: Int = 0,
    pathBackupsCount: Int = 0,
    messagesBackupsCount: Int = 0,
    contactsBackupsCount: Int = 0,
    notInstalledCount: Int = 0,
    isRooted: Boolean = false,
    onBack: () -> Unit,
    onOpenRestoreApps: () -> Unit = {},
    onOpenUninstalledApps: () -> Unit = {},
    onOpenRestoreMessages: () -> Unit = {},
    onOpenRestoreContacts: () -> Unit = {},
    onOpenRestoreFolders: () -> Unit = {},
    onOpenCloud: () -> Unit = {},
    onOpenPhoneData: () -> Unit = {},
    onBatchRestoreLatest: (passphrase: String, spoofInstaller: Boolean, newPhoneSafe: Boolean) -> Unit = { _, _, _ -> },
    onUpdateConfig: (ImportSourceType, String) -> Unit,
    onScan: () -> Unit,
    onStartImport: (ImportCandidate, String, Boolean) -> Unit,
    onInstallApkBundle: (Uri) -> Unit = {},
    volumes: List<StorageVolumeInfo> = emptyList(),
    currentBrowsePath: String = "/storage/emulated/0",
    parentBrowsePath: String? = null,
    directoryEntries: List<DirectoryEntry> = emptyList(),
    onBrowseDirectory: (String) -> Unit = {},
    onCreateDirectory: (String) -> Unit = {}
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var activeTab by remember { mutableStateOf(RestoreTabSource.THIS_PHONE) }
    var newPhoneMode by remember { mutableStateOf(true) }
    var spoofInstaller by remember { mutableStateOf(false) }
    var passphrase by remember { mutableStateOf("") }
    var showPasswordInput by remember { mutableStateOf(false) }
    var includeSsaid by remember { mutableStateOf(false) }
    var showBatchRestoreConfirm by remember { mutableStateOf(false) }

    var showNativeFolderPicker by remember { mutableStateOf(false) }

    val apkBundlePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) onInstallApkBundle(uri)
    }

    var canInstallPackages by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
            } else true
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                canInstallPackages = runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val uniqueAppBackups = remember(backups) {
        backups.groupBy { it.packageName }.mapNotNull { (_, list) -> list.maxByOrNull { it.createdAt } }
    }
    val hasEncryptedBackups = remember(uniqueAppBackups) {
        uniqueAppBackups.any { it.encrypted || it.locked }
    }
    val totalRestoreBytes = remember(uniqueAppBackups) { uniqueAppBackups.sumOf { it.sizeBytes } }
    val latestTimestamp = remember(uniqueAppBackups) {
        uniqueAppBackups.maxByOrNull { it.createdAt }?.createdAt
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Restore",
                subtitle = if (uniqueAppBackups.isEmpty()) "Bring back saved apps & data" else "${uniqueAppBackups.size} saved apps ready",
                onBack = onBack
            )
        }
    ) { pad ->
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 10.dp, bottom = navBottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Source Selector (M3E Connected Button Group vs Swift FilterChips)
            item {
                val isExpressive = LocalIsM3Expressive.current
                if (isExpressive && !isRooted && !RevFeatureFlags.isCloudEnabled) {
                    M3ExpressiveConnectedButtonGroup(
                        options = listOf(
                            M3ConnectedOption(
                                id = "phone",
                                label = "This phone",
                                icon = Icons.Rounded.Smartphone,
                                tag = "restore_tab_phone"
                            ),
                            M3ConnectedOption(
                                id = "swift",
                                label = "Swift Backup",
                                icon = Icons.Rounded.MoveUp,
                                tag = "restore_tab_swift"
                            )
                        ),
                        selectedId = if (activeTab == RestoreTabSource.THIS_PHONE) "phone" else "swift",
                        onSelect = { id ->
                            if (id == "phone") {
                                activeTab = RestoreTabSource.THIS_PHONE
                            } else {
                                activeTab = RestoreTabSource.SWIFT
                                onUpdateConfig(ImportSourceType.SWIFT_BACKUP, "/sdcard/SwiftBackup")
                            }
                        }
                    )
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            FilterChip(
                                selected = activeTab == RestoreTabSource.THIS_PHONE,
                                onClick = { activeTab = RestoreTabSource.THIS_PHONE },
                                shape = if (isExpressive && activeTab == RestoreTabSource.THIS_PHONE) CircleShape else RoundedCornerShape(10.dp),
                                label = { Text("This phone") }
                            )
                        }
                        if (RevFeatureFlags.isCloudEnabled) {
                            item {
                                FilterChip(
                                    selected = false,
                                    onClick = onOpenCloud,
                                    shape = RoundedCornerShape(10.dp),
                                    label = { Text("From cloud") }
                                )
                            }
                        }
                        item {
                            FilterChip(
                                selected = activeTab == RestoreTabSource.SWIFT,
                                onClick = {
                                    activeTab = RestoreTabSource.SWIFT
                                    onUpdateConfig(ImportSourceType.SWIFT_BACKUP, "/sdcard/SwiftBackup")
                                },
                                shape = if (isExpressive && activeTab == RestoreTabSource.SWIFT) CircleShape else RoundedCornerShape(10.dp),
                                label = { Text("Swift Backup") },
                                modifier = Modifier.testTag("restore_tab_swift")
                            )
                        }
                        if (isRooted) {
                            item {
                                FilterChip(
                                    selected = activeTab == RestoreTabSource.NEO,
                                    onClick = {
                                        activeTab = RestoreTabSource.NEO
                                        onUpdateConfig(ImportSourceType.NEO_BACKUP, "/sdcard/NeoBackup")
                                    },
                                    shape = if (isExpressive && activeTab == RestoreTabSource.NEO) CircleShape else RoundedCornerShape(10.dp),
                                    label = { Text("Neo-Backup") }
                                )
                            }
                            item {
                                FilterChip(
                                    selected = activeTab == RestoreTabSource.DATABACKUP,
                                    onClick = {
                                        activeTab = RestoreTabSource.DATABACKUP
                                        onUpdateConfig(ImportSourceType.ANDROID_DATABACKUP, "/sdcard/DataBackup")
                                    },
                                    shape = if (isExpressive && activeTab == RestoreTabSource.DATABACKUP) CircleShape else RoundedCornerShape(10.dp),
                                    label = { Text("DataBackup") }
                                )
                            }
                        }
                    }
                }
            }

            if (activeTab == RestoreTabSource.THIS_PHONE) {
                // TRUE EMPTY STATE — clean, calm, actionable, zero clutter
                if (uniqueAppBackups.isEmpty() && specialBackupsCount == 0 && pathBackupsCount == 0) {
                    item {
                        val emptyBrush = remember(cs.secondary, cs.secondaryContainer, cs.surfaceContainerLowest) {
                            expressiveHeroBrush(cs.secondary, cs.secondaryContainer, cs.surfaceContainerLowest)
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(28.dp))
                                .background(emptyBrush)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 22.dp, vertical = 28.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                if (LocalIsM3Expressive.current) {
                                    M3ExpressiveShapeBadge(
                                        icon = Icons.Rounded.Restore,
                                        shapeKind = M3ShapeKind.COOKIE_9_SIDED,
                                        containerColor = cs.secondary,
                                        iconTint = cs.onSecondary,
                                        size = 72.dp,
                                        iconSize = 30.dp
                                    )
                                } else {
                                    ExpressiveShapeBadge(
                                        icon = Icons.Rounded.Restore,
                                        containerColor = cs.secondary,
                                        iconTint = cs.onSecondary,
                                        size = 64.dp,
                                        iconSize = 28.dp,
                                        lobes = 8
                                    )
                                }
                                Text(
                                    text = "Nothing to restore yet",
                                    style = if (LocalIsM3Expressive.current) {
                                        MaterialTheme.emphasizedTypography.headlineSmall
                                    } else {
                                        MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold)
                                    },
                                    color = cs.onSecondaryContainer
                                )
                                Text(
                                    text = if (RevFeatureFlags.isCloudEnabled) {
                                        "Back up your apps first, or download an existing backup from your connected cloud storage."
                                    } else {
                                        "Back up your apps first to create local device snapshots you can restore anytime."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSecondaryContainer.copy(alpha = 0.82f),
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                                )
                                Spacer(Modifier.height(4.dp))
                                if (RevFeatureFlags.isCloudEnabled) {
                                    ConnectedSplitButtons(
                                        leftText = "Back up now",
                                        leftIcon = Icons.Rounded.CloudUpload,
                                        onLeftClick = onBack,
                                        rightText = "Open Cloud",
                                        rightIcon = Icons.Rounded.CloudDownload,
                                        onRightClick = onOpenCloud,
                                        leftContainer = cs.secondary,
                                        leftContent = cs.onSecondary,
                                        rightContainer = cs.surfaceContainerHigh,
                                        rightContent = cs.onSecondaryContainer,
                                        buttonHeight = 48.dp
                                    )
                                } else if (LocalIsM3Expressive.current) {
                                    M3ExpressiveButton(
                                        text = "Back up now",
                                        onClick = onBack,
                                        icon = Icons.Rounded.Backup,
                                        style = M3ButtonStyle.FILLED,
                                        size = M3ButtonSize.MEDIUM
                                    )
                                } else {
                                    Button(
                                        onClick = onBack,
                                        shape = CircleShape,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = cs.secondary,
                                            contentColor = cs.onSecondary
                                        ),
                                        modifier = Modifier.height(48.dp)
                                    ) {
                                        Text("Back up now", fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }

                    // Always offer direct APK / Split Bundle installer + Swift Backup import card even in empty state
                    item {
                        ConnectedGroupItem(
                            title = "Install APK or Split Bundle",
                            subtitle = "Install .apk, .apks, .apkm, or .xapk files directly",
                            icon = Icons.Rounded.InstallMobile,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = ConnectedGroupPosition.TOP,
                            trailing = {
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                            },
                            onClick = {
                                apkBundlePicker.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream", "*/*"))
                            }
                        )
                        Spacer(Modifier.height(5.dp))
                        ConnectedGroupItem(
                            title = "Import Swift Backup folder",
                            subtitle = "Restore unencrypted Swift Backup apps, SMS, calls & wallpapers",
                            icon = Icons.Rounded.MoveUp,
                            iconBg = cs.tertiaryContainer,
                            iconTint = cs.onTertiaryContainer,
                            position = ConnectedGroupPosition.BOTTOM,
                            trailing = {
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                            },
                            onClick = {
                                activeTab = RestoreTabSource.SWIFT
                                onUpdateConfig(ImportSourceType.SWIFT_BACKUP, "/sdcard/SwiftBackup")
                            }
                        )
                    }
                } else {
                    // POPULATED STATE
                    // 1. Non-root Preflight Card: Allow installing unknown apps once before restoring
                    if (!isRooted && !canInstallPackages && uniqueAppBackups.isNotEmpty()) {
                        item {
                            Surface(
                                shape = RoundedCornerShape(24.dp),
                                color = vault.warningContainer,
                                contentColor = vault.onWarningContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("restore_install_permission_card")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        modifier = Modifier.weight(1f),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(vault.warningContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.InstallMobile,
                                                contentDescription = null,
                                                tint = vault.onWarningContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            Text(
                                                text = "Allow app installs first",
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                                color = vault.onWarningContainer
                                            )
                                            Text(
                                                text = "Grant once so RevBackup can reinstall your saved apps.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = vault.onWarningContainer.copy(alpha = 0.85f)
                                            )
                                        }
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Surface(
                                        onClick = {
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(
                                                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                                            Uri.parse("package:${context.packageName}")
                                                        )
                                                    )
                                                }
                                            }
                                        },
                                        shape = CircleShape,
                                        color = vault.onWarningContainer,
                                        modifier = Modifier.testTag("restore_allow_installs_button")
                                    ) {
                                        Text(
                                            text = "Allow",
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = vault.warningContainer,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // 2. Clean Snapshot Summary Card
                    item {
                        val restBrush = remember(cs.secondary, cs.secondaryContainer, cs.surfaceContainerLowest) {
                            expressiveHeroBrush(cs.secondary, cs.secondaryContainer, cs.surfaceContainerLowest)
                        }
                        val heroInk = cs.onSecondaryContainer
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(28.dp))
                                .background(restBrush)
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    StatusPill(
                                        text = Build.MODEL ?: "This phone",
                                        icon = Icons.Rounded.Smartphone,
                                        color = heroInk,
                                        containerColor = cs.surfaceContainerHigh,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = RevFormatters.formatBytes(totalRestoreBytes),
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                        color = heroInk,
                                        maxLines = 1
                                    )
                                }

                                Text(
                                    text = when {
                                        uniqueAppBackups.isNotEmpty() ->
                                            "${uniqueAppBackups.size} saved ${if (uniqueAppBackups.size == 1) "app" else "apps"}"
                                        specialBackupsCount > 0 ->
                                            "$specialBackupsCount phone data ${if (specialBackupsCount == 1) "backup" else "backups"}"
                                        else ->
                                            "$pathBackupsCount saved ${if (pathBackupsCount == 1) "folder" else "folders"}"
                                    },
                                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                                    color = heroInk
                                )

                                Text(
                                    text = buildString {
                                        val stamp = formatFriendlyTimestamp(latestTimestamp)
                                        if (stamp.isNotBlank()) append("Latest: $stamp")
                                        if (specialBackupsCount > 0 && uniqueAppBackups.isNotEmpty()) {
                                            if (isNotEmpty()) append(" · ")
                                            append("$specialBackupsCount phone data")
                                        }
                                        if (pathBackupsCount > 0) {
                                            if (isNotEmpty()) append(" · ")
                                            append("$pathBackupsCount folders")
                                        }
                                    }.ifBlank { "Verified & ready to restore" },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = heroInk.copy(alpha = 0.82f)
                                )
                            }
                        }
                    }

                    // 3. Clean Full-Category Restore Choices
                    item {
                        data class RestoreCategoryRow(
                            val title: String,
                            val subtitle: String,
                            val icon: androidx.compose.ui.graphics.vector.ImageVector,
                            val bg: androidx.compose.ui.graphics.Color,
                            val tint: androidx.compose.ui.graphics.Color,
                            val onClick: () -> Unit
                        )
                        val rows = buildList {
                            if (uniqueAppBackups.isNotEmpty()) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Apps (${uniqueAppBackups.size})",
                                        subtitle = "Pick specific apps, versions, or restore data only",
                                        icon = Icons.Rounded.Checklist,
                                        bg = cs.primaryContainer,
                                        tint = cs.onPrimaryContainer,
                                        onClick = onOpenRestoreApps
                                    )
                                )
                            }
                            if (notInstalledCount > 0) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Uninstalled apps ($notInstalledCount)",
                                        subtitle = "Reinstall apps you previously backed up and removed",
                                        icon = Icons.Rounded.InstallMobile,
                                        bg = cs.secondaryContainer,
                                        tint = cs.onSecondaryContainer,
                                        onClick = onOpenUninstalledApps
                                    )
                                )
                            }
                            if (messagesBackupsCount > 0) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Messages ($messagesBackupsCount)",
                                        subtitle = "Restore saved SMS & MMS message snapshots",
                                        icon = Icons.Rounded.Sms,
                                        bg = cs.tertiaryContainer,
                                        tint = cs.onTertiaryContainer,
                                        onClick = onOpenRestoreMessages
                                    )
                                )
                            }
                            if (contactsBackupsCount > 0) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Contacts & Call Logs ($contactsBackupsCount)",
                                        subtitle = "Restore phonebook contacts, call history & calendar",
                                        icon = Icons.Rounded.Contacts,
                                        bg = cs.primaryContainer,
                                        tint = cs.onPrimaryContainer,
                                        onClick = onOpenRestoreContacts
                                    )
                                )
                            }
                            if (pathBackupsCount > 0) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Saved folders ($pathBackupsCount)",
                                        subtitle = "Restore backed-up Downloads, Documents & media folders",
                                        icon = Icons.Rounded.FolderCopy,
                                        bg = cs.secondaryContainer,
                                        tint = cs.onSecondaryContainer,
                                        onClick = onOpenRestoreFolders
                                    )
                                )
                            }
                            val remainingSpecial = (specialBackupsCount - messagesBackupsCount - contactsBackupsCount).coerceAtLeast(0)
                            if (remainingSpecial > 0 || (specialBackupsCount > 0 && messagesBackupsCount == 0 && contactsBackupsCount == 0)) {
                                add(
                                    RestoreCategoryRow(
                                        title = "Other phone data ($specialBackupsCount)",
                                        subtitle = "Wallpapers, Wi-Fi networks, Bluetooth & system settings",
                                        icon = Icons.Rounded.Wallpaper,
                                        bg = cs.tertiaryContainer,
                                        tint = cs.onTertiaryContainer,
                                        onClick = onOpenPhoneData
                                    )
                                )
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = "Choose what to restore",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                            )
                            rows.forEachIndexed { idx, row ->
                                ConnectedGroupItem(
                                    title = row.title,
                                    subtitle = row.subtitle,
                                    icon = row.icon,
                                    iconBg = row.bg,
                                    iconTint = row.tint,
                                    position = groupPositionFor(idx, rows.size),
                                    trailing = {
                                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                                    },
                                    onClick = row.onClick
                                )
                            }
                        }
                    }

                    // Install External APK / Split Bundle utility
                    item {
                        ConnectedGroupItem(
                            title = "Install APK / Split Bundle",
                            subtitle = "Install .apk, .apks, .apkm, or .xapk from your files",
                            icon = Icons.Rounded.InstallMobile,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = ConnectedGroupPosition.SINGLE,
                            trailing = {
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                            },
                            onClick = {
                                apkBundlePicker.launch(arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream", "*/*"))
                            }
                        )
                    }

                    // 4. Root-only Restore Options (hidden when not rooted since they have no effect in Standard Mode)
                    if (isRooted && uniqueAppBackups.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = "Restore options",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                                )
                                ConnectedGroupItem(
                                    title = "New phone compatibility",
                                    subtitle = "Skip device-specific IDs & network rules for a clean move",
                                    icon = Icons.Rounded.PhoneAndroid,
                                    iconBg = cs.secondaryContainer,
                                    iconTint = cs.onSecondaryContainer,
                                    position = ConnectedGroupPosition.TOP,
                                    trailing = {
                                        RevBackupSwitch(checked = newPhoneMode, onCheckedChange = { newPhoneMode = it })
                                    }
                                )
                                ConnectedGroupItem(
                                    title = "Keep Play Store install source",
                                    subtitle = "Ensures future Play Store updates work smoothly",
                                    icon = Icons.Rounded.Shop,
                                    iconBg = vault.verifiedContainer,
                                    iconTint = vault.onVerifiedContainer,
                                    position = ConnectedGroupPosition.BOTTOM,
                                    trailing = {
                                        RevBackupSwitch(checked = spoofInstaller, onCheckedChange = { spoofInstaller = it })
                                    }
                                )
                            }
                        }
                    }

                    // 5. Conditional Password Field (only shown if encrypted backups exist or user expands it)
                    if (uniqueAppBackups.isNotEmpty()) {
                        if (hasEncryptedBackups || showPasswordInput) {
                            item {
                                SecretTextField(
                                    value = passphrase,
                                    onValueChange = { passphrase = it },
                                    label = "Backup password",
                                    supportingText = if (hasEncryptedBackups) "Required for password-locked backups" else null
                                )
                            }
                        } else {
                            item {
                                TextButton(
                                    onClick = { showPasswordInput = true },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Enter a backup password (optional)")
                                }
                            }
                        }

                        // 6. Primary Batch Restore CTA (asks confirmation first)
                        item {
                            if (LocalIsM3Expressive.current) {
                                M3ExpressiveButton(
                                    text = "Restore all ${uniqueAppBackups.size} saved ${if (uniqueAppBackups.size == 1) "app" else "apps"}",
                                    onClick = { showBatchRestoreConfirm = true },
                                    icon = Icons.Rounded.Restore,
                                    style = M3ButtonStyle.FILLED,
                                    size = M3ButtonSize.MEDIUM,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("restore_selected_button")
                                )
                            } else {
                                Button(
                                    onClick = { showBatchRestoreConfirm = true },
                                    shape = CircleShape,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(52.dp)
                                        .testTag("restore_selected_button")
                                ) {
                                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = "Restore all ${uniqueAppBackups.size} saved ${if (uniqueAppBackups.size == 1) "app" else "apps"}",
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                // External Importer (Swift Backup, Neo-Backup, DataBackup)
                item {
                    val detectedSwiftPath = remember(activeTab) {
                        if (activeTab == RestoreTabSource.SWIFT) {
                            listOf(
                                "/storage/emulated/0/SwiftBackup",
                                "/sdcard/SwiftBackup",
                                "/storage/emulated/0/SwiftBackup/backups"
                            ).firstOrNull { java.io.File(it).exists() }
                        } else null
                    }
                    LaunchedEffect(activeTab, detectedSwiftPath) {
                        if (activeTab == RestoreTabSource.SWIFT && detectedSwiftPath != null && candidates.isEmpty() && !isScanning) {
                            onUpdateConfig(ImportSourceType.SWIFT_BACKUP, detectedSwiftPath)
                            onScan()
                        }
                    }

                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        shape = RoundedCornerShape(24.dp),
                        contentPadding = PaddingValues(18.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Import from ${source.label}",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                )
                                if (activeTab == RestoreTabSource.SWIFT && detectedSwiftPath != null) {
                                    StatusPill(
                                        text = "Detected",
                                        icon = Icons.Rounded.CheckCircle,
                                        color = vault.onVerifiedContainer,
                                        containerColor = vault.verifiedContainer
                                    )
                                }
                            }
                            Text(
                                text = if (activeTab == RestoreTabSource.SWIFT) {
                                    "Pick your SwiftBackup folder to import apps, app data, messages, call logs, contacts, and wallpapers directly into RevBackup."
                                } else {
                                    "Select your ${source.label} folder below and scan to view backups ready to import."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                            FilledTonalButton(
                                onClick = { showNativeFolderPicker = true },
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("import_browse_folder_button")
                            ) {
                                Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Choose ${source.label} folder", fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedTextField(
                                value = scanPath,
                                onValueChange = { onUpdateConfig(source, it) },
                                label = { Text("Folder path") },
                                shape = RoundedCornerShape(16.dp),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (activeTab != RestoreTabSource.SWIFT) {
                                SecretTextField(
                                    value = passphrase,
                                    onValueChange = { passphrase = it },
                                    label = "Backup password (if encrypted)"
                                )
                            }
                            if (isRooted) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("Keep app device IDs", style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            "Useful when restoring on the same phone",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    RevBackupSwitch(checked = includeSsaid, onCheckedChange = { includeSsaid = it })
                                }
                            }
                            Button(
                                onClick = onScan,
                                enabled = !isScanning && scanPath.isNotBlank(),
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(if (LocalIsM3Expressive.current) 52.dp else 48.dp)
                                    .testTag("migrate_scan_button")
                            ) {
                                if (isScanning) {
                                    if (LocalIsM3Expressive.current) {
                                        M3ExpressiveLoadingIndicator(
                                            size = 20.dp,
                                            contained = false,
                                            indicatorColor = cs.onPrimary
                                        )
                                    } else {
                                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = cs.onPrimary)
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text("Scanning…", fontWeight = FontWeight.SemiBold)
                                } else {
                                    Icon(Icons.Rounded.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Scan for backups", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }

                if (candidates.isEmpty()) {
                    item {
                        VaultCard(contentPadding = PaddingValues(18.dp)) {
                            EmptyVaultState(
                                icon = Icons.Rounded.MoveUp,
                                title = if (isScanning) "Scanning folder…" else "No backups found yet",
                                subtitle = if (activeTab == RestoreTabSource.SWIFT) {
                                    "Choose your SwiftBackup folder above and tap Scan for backups. Unencrypted Swift backups (.apk, data archives, SMS, calls, wallpapers) will appear here."
                                } else {
                                    "Choose your ${source.label} folder above and tap Scan for backups."
                                }
                            )
                        }
                    }
                } else {
                    val importable = candidates.filterNot { it.encrypted && source == ImportSourceType.SWIFT_BACKUP }
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Found ${candidates.size} item(s)",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = cs.onSurface
                            )
                            if (importable.size > 1) {
                                FilledTonalButton(
                                    onClick = {
                                        importable.forEach { cand -> onStartImport(cand, passphrase, includeSsaid) }
                                    },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier.height(36.dp)
                                ) {
                                    Icon(Icons.Rounded.DownloadDone, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Import all (${importable.size})", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            candidates.forEachIndexed { idx, cand ->
                                val subtitleText = buildString {
                                    if (cand.summary.isNotBlank()) append(cand.summary)
                                    else append(cand.packageName)
                                    if (cand.sizeBytes > 0L) append(" · ${RevFormatters.formatBytes(cand.sizeBytes)}")
                                }
                                ConnectedGroupItem(
                                    title = cand.label,
                                    subtitle = subtitleText,
                                    icon = when {
                                        cand.encrypted -> Icons.Rounded.Lock
                                        cand.kind == "sms" -> Icons.Rounded.Sms
                                        cand.kind == "calls" -> Icons.Rounded.Call
                                        cand.kind == "contacts" -> Icons.Rounded.Contacts
                                        cand.kind == "wallpaper" -> Icons.Rounded.Wallpaper
                                        else -> Icons.Rounded.Archive
                                    },
                                    iconBg = if (cand.encrypted) vault.warningContainer else cs.primaryContainer,
                                    iconTint = if (cand.encrypted) vault.onWarningContainer else cs.onPrimaryContainer,
                                    position = groupPositionFor(idx, candidates.size),
                                    trailing = {
                                        if (cand.encrypted && source == ImportSourceType.SWIFT_BACKUP) {
                                            StatusPill(
                                                text = "Encrypted",
                                                color = vault.onWarningContainer,
                                                containerColor = vault.warningContainer
                                            )
                                        } else {
                                            SwiftTonalPillButton(
                                                text = "Import",
                                                onClick = { onStartImport(cand, passphrase, includeSsaid) }
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showBatchRestoreConfirm) {
        val isExpressiveDialog = LocalIsM3Expressive.current
        val encryptedCount = uniqueAppBackups.count { it.encrypted }
        val totalRestoreBytes = uniqueAppBackups.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        val installedCount = (uniqueAppBackups.size - notInstalledCount).coerceAtLeast(0)
        AlertDialog(
            onDismissRequest = { showBatchRestoreConfirm = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isExpressiveDialog) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            icon = if (isExpressiveDialog) {
                {
                    M3ExpressiveShapeBadge(
                        icon = Icons.Rounded.Restore,
                        shapeKind = M3ShapeKind.COOKIE_9_SIDED,
                        containerColor = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        size = 52.dp,
                        iconSize = 24.dp
                    )
                }
            } else null,
            title = {
                Text(
                    text = "Restore ${uniqueAppBackups.size} ${if (uniqueAppBackups.size == 1) "app" else "apps"}?",
                    style = if (isExpressiveDialog) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (isExpressiveDialog) cs.surfaceContainer else cs.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Pre-flight summary",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.primary
                            )
                            Text(
                                text = buildList {
                                    if (notInstalledCount > 0) add("$notInstalledCount fresh install")
                                    if (installedCount > 0) add("$installedCount update/overwrite")
                                    if (encryptedCount > 0) add("$encryptedCount encrypted")
                                    if (totalRestoreBytes > 0L) add(RevFormatters.formatBytes(totalRestoreBytes))
                                }.joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurface
                            )
                            if (!isRooted) {
                                Text(
                                    text = "Non-root mode restores APKs & accessible media; private /data/data requires Root.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                    Text(
                        text = if (isRooted) {
                            "This will restore the latest backup (APK and app data) for ${uniqueAppBackups.size} saved app(s)."
                        } else {
                            "Android will prompt you to confirm reinstalling ${uniqueAppBackups.size} saved app(s) one by one."
                        },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (!isRooted && !canInstallPackages) {
                        Text(
                            text = "Note: Enable 'Install unknown apps' first so Android allows RevBackup to reinstall apps.",
                            style = MaterialTheme.typography.bodySmall,
                            color = vault.warning
                        )
                    }
                }
            },
            confirmButton = {
                if (isExpressiveDialog) {
                    M3ExpressiveButton(
                        text = "Restore now",
                        onClick = {
                            showBatchRestoreConfirm = false
                            onBatchRestoreLatest(passphrase, spoofInstaller, newPhoneMode)
                        },
                        size = M3ButtonSize.SMALL
                    )
                } else {
                    Button(
                        shape = CircleShape,
                        onClick = {
                            showBatchRestoreConfirm = false
                            onBatchRestoreLatest(passphrase, spoofInstaller, newPhoneMode)
                        }
                    ) { Text("Restore now") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showBatchRestoreConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (showNativeFolderPicker) {
        RevNativeFolderPickerDialog(
            title = "Select ${source.label} folder",
            confirmLabel = "Scan this folder",
            initialPath = scanPath.takeIf { it.startsWith("/") },
            volumes = volumes,
            currentPath = currentBrowsePath,
            parentPath = parentBrowsePath,
            entries = directoryEntries,
            onBrowse = onBrowseDirectory,
            onCreateDir = onCreateDirectory,
            onConfirm = { pickedPath ->
                showNativeFolderPicker = false
                onUpdateConfig(source, pickedPath)
                onScan()
            },
            onDismiss = { showNativeFolderPicker = false }
        )
    }
}
