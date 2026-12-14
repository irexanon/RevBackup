package com.revbackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.RawPackageVisibilityReport
import com.revbackup.core.model.SavedApkEntry

/**
 * Extra Tools screen (Material 3):
 * 1) Fix missing push notifications (GMS/FCM token cleanup, root)
 * 2) Saved APK Library (save .apk/.apks/.xapk/.apkm, install or delete anytime)
 * 3) App visibility check (detects MIUI/HyperOS hidden-app restrictions)
 * 4) Settings JSON transfer & App language
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LabsToolsScreen(
    isRooted: Boolean,
    apps: List<AppEntry>,
    savedApks: List<SavedApkEntry>,
    visibilityReport: RawPackageVisibilityReport?,
    currentLanguageTag: String,
    onRunVisibilityCheck: () -> Unit,
    onDeleteGmsForApps: (List<String>) -> Unit,
    onSaveApkBundle: (Uri) -> Unit,
    onInstallApkUri: (Uri) -> Unit,
    onDeleteSavedApk: (String) -> Unit,
    onExportSettingsJson: () -> Unit,
    onImportSettingsJson: (String) -> Unit,
    onSetLanguageTag: (String) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var showGmsPickerSheet by remember { mutableStateOf(false) }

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

    val supportedLocales = remember {
        listOf(
            "" to "System default",
            "en" to "English",
            "es" to "Español",
            "de" to "Deutsch",
            "fr" to "Français",
            "pt" to "Português",
            "ru" to "Русский",
            "zh-CN" to "中文",
            "ja" to "日本語",
            "ko" to "한국어",
            "hi" to "हिन्दी",
            "ar" to "العربية",
            "tr" to "Türkçe"
        )
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Extra tools",
                subtitle = "APK library, notification fix & checks",
                onBack = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Saved APKs Library
            item {
                SectionHeader(
                    title = "Saved APK library (${savedApks.size})",
                    trailing = {
                        FilledTonalButton(
                            onClick = { saveApkLauncher.launch(arrayOf("*/*")) },
                            shape = CircleShape,
                            modifier = Modifier.testTag("labs_save_apk_btn")
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add APK")
                        }
                    }
                )
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Text(
                        text = "Keep .apk, .apks, .xapk, or .apkm installers inside your backup folder to install anytime later.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    if (savedApks.isEmpty()) {
                        FriendlyInfoBanner(
                            icon = Icons.Rounded.Android,
                            title = "No saved installers yet",
                            subtitle = "Tap Add APK above to archive an installer without installing it right away."
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            savedApks.forEach { apk ->
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = cs.surfaceContainerHigh
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(cs.primaryContainer),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(Icons.Rounded.Android, contentDescription = null, tint = cs.onPrimaryContainer, modifier = Modifier.size(20.dp))
                                        }
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = apk.fileName,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = "${apk.packageName} ${apk.versionName} · ${RevFormatters.formatBytes(apk.sizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        FilledTonalIconButton(
                                            onClick = { onInstallApkUri(Uri.fromFile(java.io.File(apk.absolutePath))) },
                                            modifier = Modifier.size(44.dp)
                                        ) {
                                            Icon(Icons.Rounded.InstallMobile, contentDescription = "Install saved APK", modifier = Modifier.size(20.dp))
                                        }
                                        IconButton(
                                            onClick = { onDeleteSavedApk(apk.absolutePath) },
                                            modifier = Modifier.size(44.dp)
                                        ) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete saved APK", tint = cs.error, modifier = Modifier.size(20.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Fix missing push notifications (Root)
            item {
                SectionHeader(title = "Post-restore fixes")
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(vault.warningContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = vault.onWarningContainer)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Fix missing push notifications", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Clears old notification tokens (GMS/FCM) for apps that stop notifying after a restore.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                    Button(
                        onClick = { showGmsPickerSheet = true },
                        enabled = isRooted,
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("labs_gms_open")
                    ) {
                        Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (isRooted) "Choose apps to fix" else "Requires root access")
                    }
                }
            }

            // 3. App Visibility Check
            item {
                SectionHeader(title = "Device checks")
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(cs.secondaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.Visibility, contentDescription = null, tint = cs.onSecondaryContainer)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Check installed app visibility", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Helpful on Xiaomi / MIUI / HyperOS if some installed apps are missing from the list.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                    if (visibilityReport != null) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = cs.surfaceContainerHigh
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "${visibilityReport.totalVisible} apps visible (${visibilityReport.userAppsCount} user · ${visibilityReport.systemAppsCount} system · ${visibilityReport.disabledCount} disabled)",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "System access check: ${visibilityReport.miuiGetInstalledAppsStatus}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.primary
                                )
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onRunVisibilityCheck,
                            shape = CircleShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("labs_visibility_run")
                        ) {
                            Text("Run check")
                        }
                        if (visibilityReport != null) {
                            OutlinedButton(
                                onClick = {
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "RevBackup App Visibility Report")
                                        putExtra(Intent.EXTRA_TEXT, visibilityReport.shareableText)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(share, "Share report")) }
                                },
                                shape = CircleShape,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Share")
                            }
                        }
                    }
                }
            }

            // 4. Quick Settings Transfer (JSON)
            item {
                SectionHeader(title = "Settings transfer")
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Text(
                        text = "Export or import your RevBackup rules, labels, schedules, and appearance as a plain JSON file.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onExportSettingsJson,
                            shape = CircleShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("labs_export_json")
                        ) {
                            Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Export JSON")
                        }
                        OutlinedButton(
                            onClick = { importSettingsLauncher.launch(arrayOf("application/json", "*/*")) },
                            shape = CircleShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("labs_import_json")
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Import JSON")
                        }
                    }
                }
            }

            // 5. App Language
            item {
                SectionHeader(title = "App language")
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        supportedLocales.forEach { (tag, label) ->
                            FilterChip(
                                selected = currentLanguageTag.equals(tag, ignoreCase = true),
                                onClick = { onSetLanguageTag(tag) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }

    if (showGmsPickerSheet) {
        val installedUserApps = remember(apps) { apps.filter { it.isInstalled && !it.isSystem } }
        var selectedPkgs by remember { mutableStateOf(setOf<String>()) }
        ModalBottomSheet(
            onDismissRequest = { showGmsPickerSheet = false },
            containerColor = cs.surfaceContainerLow,
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Select apps to refresh notifications", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "Force-stops selected apps and clears stale notification tokens so they re-register cleanly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(installedUserApps, key = { it.packageName }) { app ->
                        val checked = app.packageName in selectedPkgs
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    selectedPkgs = if (checked) selectedPkgs - app.packageName else selectedPkgs + app.packageName
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = checked,
                                onCheckedChange = {
                                    selectedPkgs = if (checked) selectedPkgs - app.packageName else selectedPkgs + app.packageName
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(app.packageName, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
                Button(
                    onClick = {
                        val targets = selectedPkgs.toList()
                        showGmsPickerSheet = false
                        if (targets.isNotEmpty()) onDeleteGmsForApps(targets)
                    },
                    enabled = selectedPkgs.isNotEmpty(),
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                ) {
                    Text("Refresh notifications (${selectedPkgs.size})")
                }
            }
        }
    }
}
