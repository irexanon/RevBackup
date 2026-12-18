package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography

/**
 * Storage Location Picker matching Stitch storage_location_picker/code.html
 */
@Composable
fun StorageLocationScreen(
    currentPath: String,
    freeBytes: Long,
    volumes: List<StorageVolumeInfo>,
    currentBrowsePath: String = "/storage/emulated/0",
    parentBrowsePath: String? = null,
    directoryEntries: List<DirectoryEntry> = emptyList(),
    onBrowseDirectory: (String) -> Unit = {},
    onCreateDirectory: (String) -> Unit = {},
    onBack: () -> Unit,
    onSelectPath: (String) -> Unit,
    vaultSizeBytes: Long = 0L,
    totalBytes: Long = 0L
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val normalizedCurrent = currentPath.ifBlank { "/sdcard/RevBackup" }
    var selectedPath by remember(normalizedCurrent) { mutableStateOf(normalizedCurrent) }
    var showCustomDialog by remember { mutableStateOf(false) }

    // Public internal storage (like Swift), never the app-private data dir.
    val internalBase = runCatching { android.os.Environment.getExternalStorageDirectory().absolutePath }
        .getOrNull()?.takeIf { it.isNotBlank() } ?: "/storage/emulated/0"
    val internalTarget = "$internalBase/RevBackup"

    val removableSd = volumes.firstOrNull { it.removable && !it.label.contains("usb", true) }
    val usbOtg = volumes.firstOrNull { it.removable && it.label.contains("usb", true) }
    val sdPath = removableSd?.let { "${it.path}/RevBackup" } ?: ""
    val usbPath = usbOtg?.let { "${it.path}/RevBackup" } ?: ""
    val internalSelected = selectedPath == internalTarget || selectedPath == "/sdcard/RevBackup"
    val sdSelected = removableSd != null && selectedPath == sdPath
    val usbSelected = usbOtg != null && selectedPath == usbPath
    val customSelected = !internalSelected && !sdSelected && !usbSelected
    val hasChanged = selectedPath != normalizedCurrent

    val effectiveTotal = totalBytes.coerceAtLeast(freeBytes + vaultSizeBytes).coerceAtLeast(1L)
    val usedFraction = ((effectiveTotal - freeBytes).coerceAtLeast(0L).toFloat() / effectiveTotal.toFloat()).coerceIn(0f, 1f)

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Backup folder",
                subtitle = "Where local backups are stored",
                onBack = onBack
            )
        }
    ) { pad ->
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
        ) {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            var hasAllFiles by remember {
                mutableStateOf(
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
                    } else true
                )
            }
            DisposableEffect(lifecycleOwner) {
                val obs = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME &&
                        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
                    ) {
                        hasAllFiles = runCatching { android.os.Environment.isExternalStorageManager() }.getOrDefault(false)
                    }
                }
                lifecycleOwner.lifecycle.addObserver(obs)
                onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && !hasAllFiles) {
                    item {
                        VaultCard(
                            containerColor = cs.errorContainer,
                            shape = RoundedCornerShape(24.dp),
                            contentPadding = PaddingValues(16.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOff,
                                    contentDescription = null,
                                    tint = cs.onErrorContainer
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "All Files Access required",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onErrorContainer
                                    )
                                    Text(
                                        text = "Allow access so your backups stay safe in your folder even if you reinstall RevBackup.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onErrorContainer.copy(alpha = 0.85f)
                                    )
                                }
                                Button(
                                    onClick = {
                                        val intent = runCatching {
                                            android.content.Intent(
                                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                                android.net.Uri.parse("package:${ctx.packageName}")
                                            )
                                        }.getOrElse {
                                            android.content.Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                        }
                                        runCatching { ctx.startActivity(intent) }
                                    },
                                    shape = CircleShape,
                                    modifier = Modifier.testTag("grant_all_files_access_btn")
                                ) {
                                    Text("Allow")
                                }
                            }
                        }
                    }
                }

                // Swift-style Active Folder Summary Card
                item {
                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        shape = RoundedCornerShape(26.dp),
                        contentPadding = PaddingValues(20.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(cs.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Folder,
                                        contentDescription = null,
                                        tint = cs.onPrimaryContainer,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = selectedPath.substringAfterLast('/').ifBlank { "RevBackup" },
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "FOLDER LOCATION",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp),
                                    color = cs.onSurfaceVariant
                                )
                                Text(
                                    text = selectedPath,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurface
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (LocalIsM3Expressive.current) {
                                    M3ExpressiveWavyLinearProgress(
                                        progress = usedFraction,
                                        color = cs.primary,
                                        trackColor = cs.surfaceContainerHighest,
                                        amplitude = 2.dp,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        progress = { usedFraction },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(8.dp)
                                            .clip(CircleShape),
                                        color = cs.primary,
                                        trackColor = cs.surfaceContainerHighest
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = "${(usedFraction * 100).toInt()}% used" +
                                            if (vaultSizeBytes > 0L) " · Backups: ${RevFormatters.formatBytes(vaultSizeBytes)}" else "",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant
                                    )
                                    Text(
                                        text = "${RevFormatters.formatBytes(freeBytes)} free",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.primary
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = { showCustomDialog = true },
                                    shape = CircleShape,
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Change folder", maxLines = 1)
                                }
                                if (!internalSelected) {
                                    OutlinedButton(
                                        onClick = { selectedPath = internalTarget },
                                        shape = CircleShape,
                                        modifier = Modifier.height(44.dp)
                                    ) {
                                        Text("Reset default")
                                    }
                                }
                            }
                        }
                    }
                }

                item { SectionHeader(title = "Storage locations") }

                item {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        StorageOptionCard(
                            title = "Internal storage",
                            subtitle = "$internalTarget · ${RevFormatters.formatBytes(freeBytes)} free",
                            icon = Icons.Rounded.Smartphone,
                            selected = internalSelected,
                            enabled = true,
                            onClick = { selectedPath = internalTarget }
                        )
                        if (removableSd != null) {
                            StorageOptionCard(
                                title = removableSd.label,
                                subtitle = sdPath,
                                icon = Icons.Rounded.SdCard,
                                selected = sdSelected,
                                enabled = true,
                                onClick = { selectedPath = sdPath }
                            )
                        }
                        if (usbOtg != null) {
                            StorageOptionCard(
                                title = usbOtg.label,
                                subtitle = usbPath,
                                icon = Icons.Rounded.Usb,
                                selected = usbSelected,
                                enabled = true,
                                onClick = { selectedPath = usbPath }
                            )
                        }
                    }
                }
            }

            Surface(
                color = cs.surface,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Button(
                    onClick = {
                        onSelectPath(selectedPath)
                        onBack()
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = navBottom + 16.dp)
                        .height(52.dp)
                ) {
                    Text(
                        text = if (hasChanged) "Save backup folder" else "Done",
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }

    if (showCustomDialog) {
        RevNativeFolderPickerDialog(
            title = "Choose backup folder",
            confirmLabel = "Use this folder",
            initialPath = selectedPath.takeIf { it.startsWith("/") },
            volumes = volumes,
            currentPath = currentBrowsePath,
            parentPath = parentBrowsePath,
            entries = directoryEntries,
            onBrowse = onBrowseDirectory,
            onCreateDir = onCreateDirectory,
            onConfirm = { pickedPath ->
                selectedPath = pickedPath.trim()
                showCustomDialog = false
            },
            onDismiss = { showCustomDialog = false }
        )
    }
}

@Composable
private fun StorageOptionCard(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer
    val titleCol = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    val subCol = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant
    val iconBg = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val iconTint = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        color = bg,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(iconBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
                }
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = titleCol)
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = subCol)
                }
            }
            if (selected) {
                Spacer(Modifier.width(8.dp))
                StatusPill(
                    text = "Selected",
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                )
            }
        }
    }
}

/**
 * Updates & About / Binary Manifest Screen matching Stitch updates_about_binary_manifest/code.html
 */
@Composable
fun UpdatesAboutScreen(
    overview: EnvironmentOverview,
    verifierHealth: VerifierHealth?,
    moduleUpdateInfo: ModuleUpdateInfo?,
    provenanceJson: String,
    licenseText: String,
    onBack: () -> Unit,
    onCheckUpdate: () -> Unit,
    onCleanVerifier: () -> Unit
) {
    BackHandler(onBack = onBack)
    val vault = LocalVaultColors.current
    var showAdvancedAbout by rememberSaveable { mutableStateOf(false) }
    var showToolsDialog by remember { mutableStateOf(false) }
    var showProvenanceDialog by remember { mutableStateOf(false) }
    var showLicenseDialog by remember { mutableStateOf(false) }

    val coreTools = remember(overview.tools) { overview.tools.filter { it.hasKotlinFallback } }
    val optionalCliTools = remember(overview.tools) { overview.tools.filter { !it.hasKotlinFallback } }
    val detectedCliCount = remember(overview.tools) { overview.tools.count { it.available } }
    val toolsHeadline = if (detectedCliCount > 0) "Built-in ready · $detectedCliCount CLI" else "Built-in ready"
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            SubScreenTopBar(
                title = "Updates & about",
                subtitle = "Version ${overview.engineVersion} · ${if (moduleUpdateInfo?.updateAvailable == true) "Update available" else "Up to date"}",
                onBack = onBack,
                actions = {
                    StatusPill(
                        text = "Ready",
                        color = vault.onVerifiedContainer,
                        containerColor = vault.verifiedContainer,
                        modifier = Modifier.padding(end = 12.dp)
                    )
                }
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = navBottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Live Updates Hero Card (.hero-glow)
            item {
                val cs = MaterialTheme.colorScheme
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(28.dp))
                        .background(expressiveHeroBrush(cs.primaryContainer, cs.surfaceContainerHigh, cs.secondaryContainer))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Instant app updates",
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = cs.onSurface
                            )
                            Text(
                                text = moduleUpdateInfo?.let {
                                    if (it.updateAvailable) "New version ${it.latestVersion} available"
                                    else "Up to date (${it.currentVersion.ifBlank { overview.engineVersion }})"
                                } ?: "Checks engine releases safely without rebooting",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Button(
                            onClick = onCheckUpdate,
                            shape = CircleShape,
                            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp)
                        ) {
                            Text("Check", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Technical details are tucked behind a toggle so normal users see a clean page.
            item {
                TextButton(onClick = { showAdvancedAbout = !showAdvancedAbout }) {
                    Text(if (showAdvancedAbout) "Hide advanced details" else "Advanced details (engines, build info)")
                }
            }
            if (showAdvancedAbout) item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Built-in engines",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = toolsHeadline,
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = vault.verified,
                            modifier = Modifier.clickable { showToolsDialog = true }
                        )
                    }

                    ConnectedGroupItem(
                        title = "Backup & archive engine",
                        subtitle = "Built-in Zstd, LZ4, GZIP, TAR, SQLite & JSON · ${overview.abi}",
                        icon = Icons.Rounded.Inventory2,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        onClick = { showToolsDialog = true },
                        trailing = { StatusPill("Built-in", vault.onVerifiedContainer, vault.verifiedContainer) }
                    )
                    ConnectedGroupItem(
                        title = "Encryption & build manifest",
                        subtitle = "AES-256-GCM / age · Tap for provenance & build info",
                        icon = Icons.Rounded.Shield,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        onClick = { showProvenanceDialog = true },
                        trailing = { StatusPill("Verified", vault.onVerifiedContainer, vault.verifiedContainer) }
                    )
                    ConnectedGroupItem(
                        title = "Open-source licenses",
                        subtitle = "RevBackup & third-party library attributions",
                        icon = Icons.Rounded.Description,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = { showLicenseDialog = true }
                    )
                }
            }

            // About RevBackup Card
            item {
                VaultCard(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    onClick = { showLicenseDialog = true },
                    contentPadding = PaddingValues(18.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("RevBackup", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                text = "${RevFeatureFlags.channelDisplayLabel} · RevCore ${overview.engineVersion.ifBlank { "2.5.1" }}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = "Simple, fast, and private backups for your Android phone, apps, messages, and root setup.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (showToolsDialog) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showToolsDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Engine & Optional CLI",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Engine: ${overview.engineVersion} (${overview.abi})\nCore backup, archive, encryption, and database export run natively built-in.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    HorizontalDivider()
                    LazyColumn(modifier = Modifier.heightIn(max = 340.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        item {
                            Text(
                                text = "BUILT-IN CORE ENGINES",
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        items(coreTools) { tool ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(tool.name, style = MaterialTheme.typography.titleSmall, fontFamily = MonoFontFamily)
                                    Text(
                                        text = tool.resolvedPath.ifBlank { tool.purpose },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(Modifier.width(8.dp))
                                val (label, col) = if (tool.available) {
                                    "CLI" to vault.verified
                                } else {
                                    "Built-in" to MaterialTheme.colorScheme.primary
                                }
                                Text(label, style = MaterialTheme.typography.labelMedium, color = col, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        if (optionalCliTools.isNotEmpty()) {
                            item {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "OPTIONAL EXTERNAL CLI ADD-ONS",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(optionalCliTools) { tool ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(tool.name, style = MaterialTheme.typography.titleSmall, fontFamily = MonoFontFamily)
                                        Text(
                                            text = tool.resolvedPath.ifBlank { tool.purpose },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    val (label, col) = if (tool.available) {
                                        "CLI Ready" to vault.verified
                                    } else {
                                        "Optional" to MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                    Text(label, style = MaterialTheme.typography.labelMedium, color = col, fontWeight = FontWeight.Medium)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showToolsDialog = false }) { Text("Done") } }
        )
    }

    if (showProvenanceDialog) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showProvenanceDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Binary & Build Info",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = { LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) { item { Text(provenanceJson, style = MaterialTheme.typography.labelSmall, fontFamily = MonoFontFamily) } } },
            confirmButton = { TextButton(onClick = { showProvenanceDialog = false }) { Text("Close") } }
        )
    }

    if (showLicenseDialog) {
        val isM3Expressive = LocalIsM3Expressive.current
        AlertDialog(
            onDismissRequest = { showLicenseDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) MaterialTheme.colorScheme.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "RevBackup & Open-Source Licenses",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = { LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) { item { Text(licenseText.take(4000), style = MaterialTheme.typography.bodySmall) } } },
            confirmButton = { TextButton(onClick = { showLicenseDialog = false }) { Text("Close") } }
        )
    }
}

@Composable
fun ActivityLogScreen(
    logs: List<AuditLogEntry>,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onPrune: () -> Unit,
    onClearLogs: () -> Unit = {},
    onOpenDiagnosticLogs: (() -> Unit)? = null
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var logFilter by remember { mutableStateOf("all") }
    var showRawLogs by rememberSaveable { mutableStateOf(false) }
    var expandedKeys by remember { mutableStateOf(emptySet<String>()) }
    var confirmClearLogs by remember { mutableStateOf(false) }

    val filteredLogs = remember(logs, logFilter) {
        when (logFilter) {
            "backups" -> logs.filter { it.op.contains("backup", true) || it.op.contains("schedule", true) }
            "restores" -> logs.filter { it.op.contains("restore", true) || it.op.contains("migrate", true) }
            "cloud" -> logs.filter { it.op.contains("cloud", true) || it.op.contains("rclone", true) || it.op.contains("telegram", true) }
            "error" -> logs.filter { it.status != "ok" && it.status != "skipped" }
            else -> logs
        }
    }

    val groupedByDay = remember(filteredLogs) {
        val cal = java.util.Calendar.getInstance()
        val todayPrefix = "%04d-%02d-%02d".format(
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH)
        )
        cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
        val yesterdayPrefix = "%04d-%02d-%02d".format(
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH)
        )
        filteredLogs.groupBy { entry ->
            when {
                entry.timestamp.startsWith(todayPrefix) -> "Today"
                entry.timestamp.startsWith(yesterdayPrefix) -> "Yesterday"
                else -> "Earlier"
            }
        }
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "RevLogger",
                subtitle = "${logs.size} recorded events",
                onBack = onBack,
                actions = {
                    if (onOpenDiagnosticLogs != null) {
                        IconButton(
                            onClick = onOpenDiagnosticLogs,
                            modifier = Modifier.testTag("revlogger_open_slog_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Terminal,
                                contentDescription = "Open SLog & TaskErrors console"
                            )
                        }
                    }
                    Surface(
                        onClick = onExport,
                        shape = CircleShape,
                        color = cs.primaryContainer,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .testTag("export_audit_log_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                Icons.Rounded.IosShare,
                                contentDescription = "Export log",
                                tint = cs.onPrimaryContainer,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "Export",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onPrimaryContainer
                            )
                        }
                    }
                    if (logs.isNotEmpty()) {
                        IconButton(onClick = onPrune) {
                            Icon(Icons.Rounded.CleaningServices, contentDescription = "Prune old logs")
                        }
                        IconButton(
                            onClick = { confirmClearLogs = true },
                            modifier = Modifier.testTag("clear_audit_log_button")
                        ) {
                            Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear all logs", tint = vault.danger)
                        }
                    }
                }
            )
        }
    ) { pad ->
        val actNavBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = actNavBottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(false to "Activity", true to "Logs").forEach { (raw, label) ->
                        FilterChip(
                            selected = showRawLogs == raw,
                            onClick = { showRawLogs = raw },
                            label = { Text(label) }
                        )
                    }
                }
            }
            if (logs.isNotEmpty()) {
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val filters = listOf(
                            "all" to "All",
                            "backups" to "Backups",
                            "restores" to "Restores",
                            "error" to "Failed"
                        ).let { base ->
                            if (RevFeatureFlags.isCloudEnabled) base.toMutableList().apply { add(base.size - 1, "cloud" to "Cloud") } else base
                        }
                        items(filters.size) { i ->
                            val (key, label) = filters[i]
                            val selected = logFilter == key
                            Surface(
                                onClick = { logFilter = key },
                                shape = CircleShape,
                                color = if (selected) cs.primary else cs.surfaceContainerHigh
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = if (selected) cs.onPrimary else cs.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }
            if (showRawLogs && filteredLogs.isNotEmpty()) {
                item(key = "raw_logs") {
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    var copied by remember { mutableStateOf(false) }
                    val rawBlock = remember(filteredLogs) {
                        filteredLogs.joinToString("\n") { e ->
                            val line = "${e.timestamp}  [${e.status.uppercase()}]  ${e.op} ${e.target}".trim()
                            val extra = e.detail.ifBlank { e.code }
                            if (extra.isNotBlank()) "$line\n  $extra" else line
                        }
                    }
                    VaultCard(contentPadding = PaddingValues(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Raw log (${filteredLogs.size} lines)",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = {
                                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(rawBlock))
                                        copied = true
                                    },
                                    modifier = Modifier.testTag("copy_raw_logs_button")
                                ) {
                                    Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (copied) "Copied" else "Copy")
                                }
                            }
                            androidx.compose.foundation.text.selection.SelectionContainer {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    filteredLogs.forEach { e ->
                                        Text(
                                            text = "${e.timestamp}  [${e.status.uppercase()}]  ${e.op} ${e.target}".trim() +
                                                (e.detail.ifBlank { e.code }.takeIf { it.isNotBlank() }?.let { "\n  $it" } ?: ""),
                                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                            color = if (e.status != "ok" && e.status != "skipped") vault.danger else cs.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (filteredLogs.isEmpty()) {
                item {
                    VaultCard(contentPadding = PaddingValues(20.dp)) {
                        EmptyVaultState(
                            icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                            title = if (logs.isEmpty()) "No activity yet" else "No matching events",
                            subtitle = if (logs.isEmpty()) "Backups, restores, imports, and scheduler runs appear here." else "Try switching the filter chip above."
                        )
                    }
                }
            } else if (!showRawLogs) {
                listOf("Today", "Yesterday", "Earlier").forEach { sectionLabel ->
                    val bucket = groupedByDay[sectionLabel].orEmpty()
                    if (bucket.isNotEmpty()) {
                        item(key = "section_$sectionLabel") {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = sectionLabel,
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.primary,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                                bucket.forEachIndexed { idx, entry ->
                                    val rowKey = "${entry.timestamp}|${entry.op}|${entry.target}|$idx"
                                    val isError = entry.status != "ok" && entry.status != "skipped"
                                    val isSkipped = entry.status == "skipped"
                                    val isRestore = entry.op.contains("restore", true)
                                    val (iconBg, iconTint) = when {
                                        isError -> vault.dangerContainer to vault.onDangerContainer
                                        isSkipped -> vault.warningContainer to vault.onWarningContainer
                                        isRestore -> cs.secondaryContainer to cs.onSecondaryContainer
                                        else -> vault.verifiedContainer to vault.onVerifiedContainer
                                    }
                                    val statusLabel = when {
                                        isError -> "Failed"
                                        isSkipped -> "Paused"
                                        isRestore -> "Restored"
                                        else -> "Success"
                                    }
                                    val friendlyOp = when (entry.op.lowercase()) {
                                        "backup" -> "App Backup"
                                        "restore" -> "App Restore"
                                        "path-backup" -> "Folder Backup"
                                        "path-restore" -> "Folder Restore"
                                        "special-backup" -> "Phone Data Backup"
                                        "special-restore" -> "Phone Data Restore"
                                        "adb-backup" -> "Root Modules Backup"
                                        "adb-restore" -> "Root Modules Restore"
                                        "sysmount" -> "System App Mount"
                                        "schedule" -> "Scheduled Run"
                                        "migrate" -> "Backup Import"
                                        else -> entry.op.replace('-', ' ').replaceFirstChar { it.uppercase() }
                                    }
                                    ConnectedGroupItem(
                                        title = if (entry.target.isNotBlank()) "$friendlyOp · ${entry.target}" else friendlyOp,
                                        subtitle = "${entry.detail.ifBlank { entry.code }} · ${formatFriendlyTimestamp(entry.timestamp)}",
                                        icon = when {
                                            isError -> Icons.Rounded.ErrorOutline
                                            isSkipped -> Icons.Rounded.Schedule
                                            isRestore -> Icons.Rounded.Restore
                                            else -> Icons.Rounded.CheckCircleOutline
                                        },
                                        iconBg = iconBg,
                                        iconTint = iconTint,
                                        position = groupPositionFor(idx, bucket.size),
                                        titleMaxLines = if (expandedKeys.contains(rowKey)) Int.MAX_VALUE else 2,
                                        subtitleMaxLines = if (expandedKeys.contains(rowKey)) Int.MAX_VALUE else 3,
                                        onClick = {
                                            expandedKeys = if (expandedKeys.contains(rowKey)) expandedKeys - rowKey else expandedKeys + rowKey
                                        },
                                        trailing = {
                                            StatusPill(
                                                text = statusLabel,
                                                color = iconTint,
                                                containerColor = iconBg
                                            )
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

    if (confirmClearLogs) {
        DestructiveConfirmDialog(
            title = "Clear Activity Log?",
            message = "Delete all ${logs.size} recorded activity entries? Backups are unaffected.",
            confirmLabel = "Clear All",
            onConfirm = { onClearLogs(); confirmClearLogs = false },
            onDismiss = { confirmClearLogs = false }
        )
    }
}


@Composable
fun AdvancedSettingsScreen(
    overview: EnvironmentOverview,
    config: AppEngineConfig,
    mountsCount: Int,
    binaryStatus: CloudBinaryStatus,
    isInstallingRclone: Boolean = false,
    verifierHealth: VerifierHealth?,
    onBack: () -> Unit,
    onOpenSysMount: () -> Unit,
    onOpenAdbTree: () -> Unit,
    onOpenDeviceBt: () -> Unit,
    onOpenStoragePicker: () -> Unit,
    onFetchCloudBinaries: () -> Unit,
    onInstallGdriveCompanion: () -> Unit,
    onCleanVerifier: () -> Unit,
    onVerifyAllBackups: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Advanced Settings",
                subtitle = if (overview.isRooted) "Root utilities, CLI engines & diagnostics" else "CLI engines & vault diagnostics",
                onBack = onBack
            )
        }
    ) { pad ->
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (overview.isRooted) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = "Root power tools",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.primary,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                        ConnectedGroupItem(
                            title = "System app & stealth tools",
                            subtitle = if (mountsCount > 0) "$mountsCount mounted · Hide root tells" else "Install as system app & manage mounts",
                            icon = Icons.Rounded.VisibilityOff,
                            iconBg = vault.warningContainer,
                            iconTint = vault.onWarningContainer,
                            position = ConnectedGroupPosition.TOP,
                            onClick = onOpenSysMount,
                            modifier = Modifier.testTag("settings_sys_mount")
                        )
                        ConnectedGroupItem(
                            title = "System & Root files (/data/adb)",
                            subtitle = "Modules, scripts & low-level root trees",
                            icon = Icons.Rounded.Terminal,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            onClick = onOpenAdbTree,
                            modifier = Modifier.testTag("settings_adb_tree")
                        )
                        ConnectedGroupItem(
                            title = "Device settings & Bluetooth",
                            subtitle = "Paired gear, permissions & Private DNS",
                            icon = Icons.Rounded.Tune,
                            iconBg = vault.dangerContainer,
                            iconTint = vault.onDangerContainer,
                            position = ConnectedGroupPosition.BOTTOM,
                            onClick = onOpenDeviceBt,
                            modifier = Modifier.testTag("advanced_device_bt")
                        )
                    }
                }
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Vault & integrity",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.primary,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                    ConnectedGroupItem(
                        title = "Verify all unified snapshots",
                        subtitle = "Validate SHA-256 checksums and folder chains",
                        icon = Icons.Rounded.Verified,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.TOP,
                        onClick = onVerifyAllBackups,
                        modifier = Modifier.testTag("advanced_verify_snapshots")
                    )
                    ConnectedGroupItem(
                        title = "Verifier status",
                        subtitle = verifierHealth?.let {
                            if (!it.hasTell) "Clean · Play Protect / ADB verifier normal" else "Verifier flag detected · Tap to clean"
                        } ?: "Tap to inspect and clean verifier state",
                        icon = Icons.Rounded.CleaningServices,
                        iconBg = cs.tertiaryContainer,
                        iconTint = cs.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        onClick = onCleanVerifier
                    )
                }
            }

            if (RevFeatureFlags.isCloudEnabled) item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Optional cloud CLI engines",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.primary,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                    CloudEnginesCard(
                        status = binaryStatus,
                        isInstallingRclone = isInstallingRclone,
                        onFetchCloudBinaries = onFetchCloudBinaries,
                        onInstallGdriveCompanion = onInstallGdriveCompanion
                    )
                }
            }
        }
    }
}
