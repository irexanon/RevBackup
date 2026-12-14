package com.revbackup.app.ui.screens

import android.widget.Toast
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
import androidx.compose.ui.unit.dp
import com.revbackup.app.ShortcutsActivity
import com.revbackup.core.model.AppLabelConfig
import com.revbackup.core.model.MultipleBackupStrategy
import com.revbackup.core.model.PerPartSizeLimits
import java.util.UUID

/**
 * Per-Label App Backup Configurations (App Configs) CRUD + Run Now + Pin Home Shortcut.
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
    val context = LocalContext.current
    var editingConfig by remember { mutableStateOf<AppLabelConfig?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("App Label Configs") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("app_configs_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    editingConfig = AppLabelConfig(
                        id = "cfg_${UUID.randomUUID().toString().take(8)}",
                        name = "",
                        labelName = availableLabels.firstOrNull() ?: "Favorites"
                    )
                },
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text("New Config") },
                modifier = Modifier.testTag("app_configs_add_fab")
            )
        }
    ) { padding ->
        if (configs.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("No App Configs yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Create per-label rules with custom parts, compression, multiple-backup strategy, cache policy, and MiB caps — then run or schedule them in one tap.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 92.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(configs, key = { it.id }) { cfg ->
                    Card(
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(cfg.name.ifBlank { cfg.labelName }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text(
                                        "Label: #${cfg.labelName} · ${cfg.multipleBackupStrategy.label} · Keep ${cfg.maxBackups}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = { editingConfig = cfg }) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "Edit config")
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                cfg.items.forEach { part ->
                                    AssistChip(onClick = {}, label = { Text(part.uppercase(), style = MaterialTheme.typography.labelSmall) })
                                }
                                if (cfg.encryptData) {
                                    AssistChip(onClick = {}, label = { Text("Encrypted", style = MaterialTheme.typography.labelSmall) })
                                }
                                if (cfg.includeMagiskDenyList) {
                                    AssistChip(onClick = {}, label = { Text("DenyList", style = MaterialTheme.typography.labelSmall) })
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onRunConfig(cfg) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Run Now")
                                }
                                OutlinedIconButton(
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
                                            if (ok) "Requested pinned shortcut" else "Launcher does not support pinned shortcuts",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Rounded.PushPin, contentDescription = "Pin home shortcut")
                                }
                                OutlinedIconButton(
                                    onClick = { onDeleteConfig(cfg.id) },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete config")
                                }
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AppLabelConfigEditorSheet(
    initial: AppLabelConfig,
    availableLabels: List<String>,
    isRooted: Boolean,
    onSave: (AppLabelConfig) -> Unit,
    onDismiss: () -> Unit
) {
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

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        dragHandle = { BottomSheetDefaults.DragHandle() }
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            contentPadding = PaddingValues(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Text("Edit App Label Config", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            item {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Config Name") },
                    placeholder = { Text("e.g., Nightly Games or Banking Apps") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Text("Target Label", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                Text("Parts to Back Up", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    partOptions.forEach { part ->
                        FilterChip(
                            selected = part in selectedItems,
                            onClick = {
                                selectedItems = if (part in selectedItems) selectedItems - part else selectedItems + part
                            },
                            label = { Text(part.uppercase()) }
                        )
                    }
                }
            }
            item {
                Text("Multiple-Backup Strategy", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                Text("Keep up to $maxBackups backup(s) per app", style = MaterialTheme.typography.bodyMedium)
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
                    label = { Text("Private Data Size Cap (MiB, blank = unlimited)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Encrypt backup")
                        Switch(checked = encryptData, onCheckedChange = { encryptData = it })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Include app cache")
                        Switch(checked = backupCache, onCheckedChange = { backupCache = it })
                    }
                    if (isRooted) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Include SSAID")
                            Switch(checked = includeSsaid, onCheckedChange = { includeSsaid = it })
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text("Include Magisk DenyList")
                            Switch(checked = includeDenyList, onCheckedChange = { includeDenyList = it })
                        }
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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("app_config_save_btn")
                ) {
                    Text("Save App Config")
                }
            }
        }
    }
}
