package com.revbackup.app.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.AppEntry
import com.revbackup.core.model.RawPackageVisibilityReport
import com.revbackup.core.model.SavedApkEntry

/**
 * Labs & Power-User Tools Screen:
 * 1) Raw Package Visibility Diagnostics (+ MIUI GET_INSTALLED_APPS check & Share)
 * 2) Root GMS/FCM Token Cleanup (multi-app picker)
 * 3) Standalone Saved APKs Library (Save without installing, Install, Delete)
 * 4) Portable Settings Export / Import (JSON)
 * 5) Per-App Language / Locale Picker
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
    val context = LocalContext.current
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
            "" to "System Default",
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
        topBar = {
            TopAppBar(
                title = { Text("Labs & Power Tools") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("labs_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. App Visibility Diagnostics
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.Visibility, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("App Visibility Diagnostics", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "Inspect raw PackageManager visibility and MIUI/HyperOS GET_INSTALLED_APPS restrictions.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (visibilityReport != null) {
                            Text(
                                "Visible: ${visibilityReport.totalVisible} (${visibilityReport.userAppsCount} user · ${visibilityReport.systemAppsCount} system · ${visibilityReport.disabledCount} disabled)",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "MIUI/AppOps: ${visibilityReport.miuiGetInstalledAppsStatus}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onRunVisibilityCheck,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("labs_visibility_run")
                            ) {
                                Text("Run Diagnostic")
                            }
                            if (visibilityReport != null) {
                                OutlinedButton(
                                    onClick = {
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "text/plain"
                                            putExtra(Intent.EXTRA_SUBJECT, "RevBackup Package Visibility Report")
                                            putExtra(Intent.EXTRA_TEXT, visibilityReport.shareableText)
                                        }
                                        runCatching { context.startActivity(Intent.createChooser(share, "Share Report")) }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Share")
                                }
                            }
                        }
                    }
                }
            }

            // 2. Root GMS / FCM Token Cleanup
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.NotificationsActive, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("Delete GMS / FCM Token Files", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "Fixes broken push notifications after restoring apps on a new ROM or device by removing stale GMS AppID / Firebase Instance ID files (Root required).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { showGmsPickerSheet = true },
                            enabled = isRooted,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("labs_gms_open")
                        ) {
                            Text(if (isRooted) "Select Apps to Clean…" else "Requires Root Mode")
                        }
                    }
                }
            }

            // 3. Standalone Saved APKs Library
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Rounded.Android, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text("Saved APKs Library (${savedApks.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            FilledTonalButton(
                                onClick = { saveApkLauncher.launch(arrayOf("*/*")) },
                                modifier = Modifier.testTag("labs_save_apk_btn")
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Save APK")
                            }
                        }
                        Text(
                            "Store .apk, .apks, .xapk, or .apkm files inside your vault with SHA-256 deduplication without installing them immediately.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (savedApks.isEmpty()) {
                            Text("No saved APKs yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            savedApks.forEach { apk ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(apk.fileName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(
                                                "${apk.packageName} ${apk.versionName} · ${RevFormatters.formatBytes(apk.sizeBytes)}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        IconButton(onClick = { onInstallApkUri(Uri.fromFile(java.io.File(apk.absolutePath))) }) {
                                            Icon(Icons.Rounded.InstallMobile, contentDescription = "Install saved APK")
                                        }
                                        IconButton(onClick = { onDeleteSavedApk(apk.absolutePath) }) {
                                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete saved APK")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Portable Settings Export / Import JSON
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.ImportExport, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("Portable Settings (JSON)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        Text(
                            "Export or import your RevBackup rules, labels, App Configs, schedules, and preferences as a portable JSON file.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onExportSettingsJson,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("labs_export_json")
                            ) {
                                Text("Export JSON")
                            }
                            OutlinedButton(
                                onClick = { importSettingsLauncher.launch(arrayOf("application/json", "*/*")) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("labs_import_json")
                            ) {
                                Text("Import JSON")
                            }
                        }
                    }
                }
            }

            // 5. Per-App Language Picker
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(Icons.Rounded.Translate, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("App Language", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
            }
        }
    }

    if (showGmsPickerSheet) {
        val installedUserApps = remember(apps) { apps.filter { it.isInstalled && !it.isSystem } }
        var selectedPkgs by remember { mutableStateOf(setOf<String>()) }
        ModalBottomSheet(
            onDismissRequest = { showGmsPickerSheet = false },
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Select Apps for GMS Cleanup", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(installedUserApps, key = { it.packageName }) { app ->
                        val checked = app.packageName in selectedPkgs
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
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
                                Text(app.packageName, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text("Clean GMS Files (${selectedPkgs.size})")
                }
            }
        }
    }
}
