package com.revbackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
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
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.RawPackageVisibilityReport
import com.revbackup.core.model.SavedApkEntry

/**
 * Rev Labs screen (matches Swift Backup 19-00-44):
 * - Miscellaneous toggles: Test PDRAs, Extra logging, Skip space checks, Extend schedule dataSync timeout
 * - Tools: Delete GMS files of apps, App visibility diagnostics, Scan local app backups
 * - Saved APK Library & Portable Settings JSON transfer
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LabsToolsScreen(
    isRooted: Boolean,
    config: AppEngineConfig,
    apps: List<AppEntry>,
    savedApks: List<SavedApkEntry>,
    visibilityReport: RawPackageVisibilityReport?,
    localScanReport: String?,
    onUpdateConfig: ((AppEngineConfig) -> AppEngineConfig) -> Unit,
    onRunVisibilityCheck: () -> Unit,
    onScanLocalBackups: () -> Unit,
    onClearLocalScanReport: () -> Unit,
    onDeleteGmsForApps: (List<String>) -> Unit,
    onSaveApkBundle: (Uri) -> Unit,
    onInstallApkUri: (Uri) -> Unit,
    onDeleteSavedApk: (String) -> Unit,
    onExportSettingsJson: () -> Unit,
    onImportSettingsJson: (String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var showGmsPickerSheet by remember { mutableStateOf(false) }
    var showVisibilityDialog by remember { mutableStateOf(false) }

    val saveApkLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) onSaveApkBundle(uri)
    }
    val importSettingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()?.let { onImportSettingsJson(it) }
        }
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Rev Labs",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("labs_tools_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // 1. Miscellaneous (matches 19-00-44)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Miscellaneous",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.primary,
                        modifier = Modifier.padding(start = 6.dp, bottom = 4.dp)
                    )
                    ConnectedGroupItem(
                        title = "Test PDRAs",
                        subtitle = "Emit PDRA restore diagnostics to RevLogger (use only when support asks)",
                        icon = Icons.Rounded.Science,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        toggleChecked = config.testPdras,
                        onToggleChange = { v -> onUpdateConfig { it.copy(testPdras = v) } }
                    )
                    ConnectedGroupItem(
                        title = "Extra logging",
                        subtitle = "Record verbose DEBUG step-by-step entries in SLog",
                        icon = Icons.Rounded.BugReport,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.extraLogging,
                        onToggleChange = { v -> onUpdateConfig { it.copy(extraLogging = v) } }
                    )
                    ConnectedGroupItem(
                        title = "Skip space checks",
                        subtitle = "For systems reporting free space incorrectly",
                        icon = Icons.Rounded.Storage,
                        iconBg = vault.warningContainer,
                        iconTint = vault.onWarningContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.skipSpaceChecks,
                        onToggleChange = { v ->
                            onUpdateConfig { it.copy(skipSpaceChecks = v, spacePreflight = !v) }
                        }
                    )
                    ConnectedGroupItem(
                        title = "Extend schedule dataSync timeout",
                        subtitle = "Root or Shizuku. Temporarily raises Android dataSync foreground service timeout to 24h while scheduled backups run, then restores it.",
                        icon = Icons.Rounded.Timer,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        toggleChecked = config.extendScheduleDataSyncTimeout,
                        onToggleChange = { v -> onUpdateConfig { it.copy(extendScheduleDataSyncTimeout = v) } }
                    )
                    ConnectedGroupItem(
                        title = "Delete GMS files of apps",
                        subtitle = if (isRooted) "Fix restored app notifications by clearing stale GMS push tokens" else "Requires Root · Fix restored app notifications",
                        icon = Icons.Rounded.NotificationsOff,
                        iconBg = vault.dangerContainer,
                        iconTint = vault.onDangerContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        enabled = isRooted,
                        onClick = { showGmsPickerSheet = true },
                        modifier = Modifier.testTag("labs_delete_gms")
                    )
                    ConnectedGroupItem(
                        title = "App visibility diagnostics",
                        subtitle = visibilityReport?.let {
                            "${it.totalVisible} packages (${it.userAppsCount} user, ${it.systemAppsCount} system)"
                        } ?: "Inspect the raw packages visible to RevBackup",
                        icon = Icons.Rounded.Visibility,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = {
                            onRunVisibilityCheck()
                            showVisibilityDialog = true
                        },
                        modifier = Modifier.testTag("labs_visibility_diagnostics")
                    )
                    ConnectedGroupItem(
                        title = "Scan local app backups",
                        subtitle = "Find out why backups aren't showing up",
                        icon = Icons.Rounded.ManageSearch,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onScanLocalBackups,
                        modifier = Modifier.testTag("labs_scan_local_backups")
                    )
                }
            }

            // 2. Saved APK library
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Saved APK library (${savedApks.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.primary
                        )
                        FilledTonalButton(
                            onClick = { saveApkLauncher.launch(arrayOf("*/*")) },
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Save APK")
                        }
                    }
                    if (savedApks.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = cs.surfaceContainerLow,
                            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Store .apk, .apks, .xapk, or .apkm bundles locally to install anytime without searching your downloads.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            savedApks.forEach { apk ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = cs.surfaceContainerLow,
                                    border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Icon(Icons.Rounded.Android, null, tint = cs.primary)
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = apk.fileName,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${apk.versionName.ifBlank { apk.packageName }} · ${RevFormatters.formatBytes(apk.sizeBytes)}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(onClick = { onInstallApkUri(Uri.fromFile(java.io.File(apk.absolutePath))) }) {
                                            Icon(Icons.Rounded.InstallMobile, "Install APK", tint = cs.primary)
                                        }
                                        IconButton(onClick = { onDeleteSavedApk(apk.absolutePath) }) {
                                            Icon(Icons.Rounded.DeleteOutline, "Delete APK", tint = cs.error)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. Settings JSON Transfer
            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Unencrypted JSON transfer",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.primary,
                        modifier = Modifier.padding(start = 6.dp, bottom = 4.dp)
                    )
                    ConnectedGroupItem(
                        title = "Export settings as plain JSON",
                        subtitle = "Unencrypted JSON for inspection or migration (use Settings → Back up & restore settings for encrypted backups)",
                        icon = Icons.Rounded.UploadFile,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        onClick = onExportSettingsJson
                    )
                    ConnectedGroupItem(
                        title = "Import settings JSON",
                        subtitle = "Restore preferences and schedules from an exported JSON bundle",
                        icon = Icons.Rounded.Download,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = { importSettingsLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                    )
                }
            }
        }
    }

    // Visibility diagnostics dialog
    if (showVisibilityDialog && visibilityReport != null) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showVisibilityDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "App visibility diagnostics",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Total visible: ${visibilityReport.totalVisible} (User: ${visibilityReport.userAppsCount}, System: ${visibilityReport.systemAppsCount}, Disabled: ${visibilityReport.disabledCount})",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "MIUI / OEM status: ${visibilityReport.miuiGetInstalledAppsStatus}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    HorizontalDivider()
                    Text(
                        text = visibilityReport.shareableText.take(4000),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MonoFontFamily,
                        color = cs.onSurfaceVariant
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        runCatching {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, visibilityReport.shareableText)
                            }
                            context.startActivity(Intent.createChooser(send, "Share visibility diagnostics"))
                        }
                    }
                ) { Text("Share") }
            },
            confirmButton = {
                TextButton(onClick = { showVisibilityDialog = false }) { Text("Close") }
            }
        )
    }

    // Local app backups scan report dialog
    if (localScanReport != null) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = onClearLocalScanReport,
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Local app backups scan",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = localScanReport,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MonoFontFamily,
                        color = cs.onSurface
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        runCatching {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, localScanReport)
                            }
                            context.startActivity(Intent.createChooser(send, "Share local scan report"))
                        }
                    }
                ) { Text("Share") }
            },
            confirmButton = {
                TextButton(onClick = onClearLocalScanReport) { Text("Close") }
            }
        )
    }

    // GMS Picker sheet
    if (showGmsPickerSheet) {
        var selectedPkgs by remember { mutableStateOf(emptySet<String>()) }
        var query by remember { mutableStateOf("") }
        val filteredApps = remember(apps, query) {
            val q = query.trim()
            apps.filter { it.isInstalled && (q.isEmpty() || it.label.contains(q, true) || it.packageName.contains(q, true)) }
                .sortedBy { it.label.lowercase() }
        }
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showGmsPickerSheet = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Delete GMS files of apps",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "Clears stale Firebase/GMS push notification tokens so restored apps re-register notifications.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search apps") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    LazyColumn(modifier = Modifier.heightIn(max = 260.dp)) {
                        items(filteredApps, key = { it.packageName }) { app ->
                            val checked = selectedPkgs.contains(app.packageName)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selectedPkgs = if (checked) selectedPkgs - app.packageName else selectedPkgs + app.packageName
                                    }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = {
                                        selectedPkgs = if (checked) selectedPkgs - app.packageName else selectedPkgs + app.packageName
                                    }
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(app.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { showGmsPickerSheet = false }) { Text("Cancel") } },
            confirmButton = {
                TextButton(
                    enabled = selectedPkgs.isNotEmpty(),
                    onClick = {
                        onDeleteGmsForApps(selectedPkgs.toList())
                        showGmsPickerSheet = false
                    }
                ) { Text("Clean (${selectedPkgs.size})", fontWeight = FontWeight.SemiBold) }
            }
        )
    }
}
