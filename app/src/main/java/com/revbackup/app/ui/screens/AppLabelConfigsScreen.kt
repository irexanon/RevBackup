package com.revbackup.app.ui.screens

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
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
import androidx.compose.ui.unit.dp
import com.revbackup.app.ShortcutsActivity
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.model.AppLabelConfig
import com.revbackup.core.model.MultipleBackupStrategy
import com.revbackup.core.model.PerPartSizeLimits
import java.util.UUID

/**
 * Label Backup Rules screen (Material 3):
 * Create reusable backup presets per app label, run in 1 tap, or pin to Home screen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AppLabelConfigsScreen(
    configs: List<AppLabelConfig>,
    availableLabels: List<String>,
    isRooted: Boolean,
    onSaveConfig: (AppLabelConfig) -> Unit,
    onDeleteConfig: (String) -> Unit,
    onRunConfig: (AppLabelConfig) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var editingConfig by remember { mutableStateOf<AppLabelConfig?>(null) }

    val openNewConfig = {
        editingConfig = AppLabelConfig(
            id = "cfg_${UUID.randomUUID().toString().take(8)}",
            name = "",
            labelName = availableLabels.firstOrNull() ?: "Favorites"
        )
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Label backup rules",
                subtitle = "1-tap backup presets for app groups",
                onBack = onBack
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = openNewConfig,
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("New rule") },
                shape = CircleShape,
                modifier = Modifier
                    .navigationBarsPadding()
                    .testTag("app_configs_add_fab")
            )
        }
    ) { padding ->
        if (configs.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                EmptyVaultState(
                    icon = Icons.Rounded.Bookmarks,
                    title = "No label rules yet",
                    subtitle = "Group apps by label (like Games or Banking), choose what to back up, and run them in one tap or from your home screen.",
                    actionLabel = "Create your first rule",
                    onAction = openNewConfig
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(configs, key = { it.id }) { cfg ->
                    VaultCard(containerColor = cs.surfaceContainerLow) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(CircleShape)
                                        .background(cs.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Rounded.Bookmarks,
                                        contentDescription = null,
                                        tint = cs.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = cfg.name.ifBlank { cfg.labelName },
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        text = "#${cfg.labelName} · ${cfg.multipleBackupStrategy.label} · Keep ${cfg.maxBackups}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                            IconButton(
                                onClick = { editingConfig = cfg },
                                modifier = Modifier.minimumInteractiveComponentSize()
                            ) {
                                Icon(Icons.Rounded.Edit, contentDescription = "Edit rule")
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            cfg.items.forEach { part ->
                                StatusPill(
                                    text = friendlyPartName(part),
                                    color = cs.onSecondaryContainer,
                                    containerColor = cs.secondaryContainer
                                )
                            }
                            if (cfg.encryptData) {
                                StatusPill(
                                    text = "Encrypted",
                                    color = vault.onVerifiedContainer,
                                    containerColor = vault.verifiedContainer
                                )
                            }
                            if (cfg.includeMagiskDenyList) {
                                StatusPill(
                                    text = "DenyList",
                                    color = cs.onTertiaryContainer,
                                    containerColor = cs.tertiaryContainer
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = { onRunConfig(cfg) },
                                shape = CircleShape,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Run now")
                            }
                            FilledTonalIconButton(
                                onClick = {
                                    val ok = ShortcutsActivity.requestPinShortcut(
                                        context = context,
                                        shortcutId = cfg.id,
                                        shortLabel = cfg.name.ifBlank { cfg.labelName },
                                        kind = ShortcutsActivity.KIND_APP_CONFIG,
                                        targetId = cfg.id
                                    )
                                    Toast.makeText(
                                        context,
                                        if (ok) "Home screen shortcut requested" else "Your launcher doesn't support pinned shortcuts",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(Icons.Rounded.PushPin, contentDescription = "Pin to home screen")
                            }
                            OutlinedIconButton(
                                onClick = { onDeleteConfig(cfg.id) },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete rule", tint = cs.error)
                            }
                        }
                    }
                }
            }
        }
    }

    editingConfig?.let { initial ->
        AppLabelConfigEditorSheet(
            initial = initial,
            availableLabels = (listOf("All User Apps", "Favorites") + availableLabels).distinct(),
            isRooted = isRooted,
            onSave = {
                onSaveConfig(it)
                editingConfig = null
            },
            onDismiss = { editingConfig = null }
        )
    }
}

private fun friendlyPartName(part: String): String = when (part.lowercase()) {
    "apk" -> "App (APK)"
    "data" -> "Private data"
    "data_de" -> "Device-encrypted"
    "external" -> "External data"
    "media" -> "Media"
    "obb" -> "OBB"
    "permissions" -> "Permissions"
    "special" -> "Extra data"
    else -> part.uppercase()
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AppLabelConfigEditorSheet(
    initial: AppLabelConfig,
    availableLabels: List<String>,
    isRooted: Boolean,
    onSave: (AppLabelConfig) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var name by remember { mutableStateOf(initial.name) }
    var labelName by remember { mutableStateOf(initial.labelName.ifBlank { "All User Apps" }) }
    var selectedItems by remember { mutableStateOf(initial.items.toSet()) }
    var strategy by remember { mutableStateOf(initial.multipleBackupStrategy) }
    var maxBackups by remember { mutableStateOf(initial.maxBackups.coerceIn(1, 20)) }
    var encryptData by remember { mutableStateOf(initial.encryptData) }
    var backupCache by remember { mutableStateOf(initial.backupCache) }
    var includeSsaid by remember { mutableStateOf(initial.includeSsaid) }
    var includeDenyList by remember { mutableStateOf(initial.includeMagiskDenyList) }
    var dataLimitMb by remember { mutableStateOf(if (initial.sizeLimits.dataMb > 0) initial.sizeLimits.dataMb.toString() else "") }

    val partOptions = if (isRooted) {
        listOf("apk", "data", "data_de", "external", "media", "obb", "permissions", "special")
    } else {
        listOf("apk", "media")
    }

    val isM3Expressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            if (isM3Expressive) M3ExpressiveSheetDragHandle() else BottomSheetDefaults.DragHandle()
        }
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Text(
                    text = if (initial.name.isBlank()) "New label rule" else "Edit label rule",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
            }
            item {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Rule name") },
                    placeholder = { Text("e.g., Nightly Games or Banking Apps") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Text("Apps to include", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.primary)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    availableLabels.forEach { lbl ->
                        FilterChip(
                            selected = labelName.equals(lbl, ignoreCase = true),
                            onClick = { labelName = lbl },
                            label = { Text(lbl) }
                        )
                    }
                }
            }
            item {
                Text("Parts to back up", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.primary)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    partOptions.forEach { part ->
                        FilterChip(
                            selected = part in selectedItems,
                            onClick = {
                                selectedItems = if (part in selectedItems) selectedItems - part else selectedItems + part
                            },
                            label = { Text(friendlyPartName(part)) }
                        )
                    }
                }
            }
            item {
                Text("Multiple backups", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.primary)
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    MultipleBackupStrategy.entries.forEach { s ->
                        FilterChip(
                            selected = strategy == s,
                            onClick = { strategy = s },
                            label = { Text(s.label) }
                        )
                    }
                }
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Copies to keep per app", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                    StatusPill(text = "$maxBackups max", color = cs.onPrimaryContainer, containerColor = cs.primaryContainer)
                }
                Slider(
                    value = maxBackups.toFloat(),
                    onValueChange = { maxBackups = it.toInt().coerceIn(1, 20) },
                    valueRange = 1f..20f
                )
            }
            item {
                OutlinedTextField(
                    value = dataLimitMb,
                    onValueChange = { dataLimitMb = it.filter(Char::isDigit) },
                    label = { Text("Skip private data larger than (MB)") },
                    placeholder = { Text("Unlimited") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConnectedGroupItem(
                        title = "Encrypt backups",
                        subtitle = "Protect with your main backup password",
                        icon = Icons.Rounded.Lock,
                        iconBg = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = { RevBackupSwitch(checked = encryptData, onCheckedChange = { encryptData = it }) }
                    )
                    ConnectedGroupItem(
                        title = "Include app cache",
                        subtitle = "Usually skipped to keep backups smaller",
                        icon = Icons.Rounded.CleaningServices,
                        iconBg = cs.secondaryContainer,
                        iconTint = cs.onSecondaryContainer,
                        position = if (isRooted) ConnectedGroupPosition.MIDDLE else ConnectedGroupPosition.BOTTOM,
                        trailing = { RevBackupSwitch(checked = backupCache, onCheckedChange = { backupCache = it }) }
                    )
                    if (isRooted) {
                        ConnectedGroupItem(
                            title = "Keep app ID (SSAID)",
                            subtitle = "Helps preserve logins after restoring",
                            icon = Icons.Rounded.Badge,
                            iconBg = cs.tertiaryContainer,
                            iconTint = cs.onTertiaryContainer,
                            position = ConnectedGroupPosition.MIDDLE,
                            trailing = { RevBackupSwitch(checked = includeSsaid, onCheckedChange = { includeSsaid = it }) }
                        )
                        ConnectedGroupItem(
                            title = "Save Magisk DenyList state",
                            subtitle = "Restore root-hiding status automatically",
                            icon = Icons.Rounded.Shield,
                            iconBg = cs.primaryContainer,
                            iconTint = cs.onPrimaryContainer,
                            position = ConnectedGroupPosition.BOTTOM,
                            trailing = { RevBackupSwitch(checked = includeDenyList, onCheckedChange = { includeDenyList = it }) }
                        )
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        val finalName = name.trim().ifBlank { "$labelName Backup" }
                        onSave(
                            initial.copy(
                                name = finalName,
                                labelName = labelName,
                                items = selectedItems.toList().ifEmpty { listOf("apk") },
                                multipleBackupStrategy = strategy,
                                maxBackups = maxBackups,
                                encryptData = encryptData,
                                backupCache = backupCache,
                                includeSsaid = includeSsaid,
                                includeMagiskDenyList = includeDenyList,
                                sizeLimits = PerPartSizeLimits(dataMb = dataLimitMb.toIntOrNull() ?: 0)
                            )
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 50.dp)
                        .testTag("app_config_save_btn")
                ) {
                    Text("Save rule")
                }
            }
        }
    }
}
