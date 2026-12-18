package com.revbackup.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.automirrored.rounded.LabelOff
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.revbackup.app.RevFeatureFlags
import com.revbackup.app.data.preferences.CustomAppLabel
import com.revbackup.app.ui.components.M3ButtonSize
import com.revbackup.app.ui.components.M3ExpressiveButton
import com.revbackup.app.ui.components.M3ExpressiveSheetDragHandle
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.viewmodel.AppsScreenMode
import com.revbackup.app.ui.viewmodel.BatchLabelUpdateMode
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*

/**
 * Swift Backup v5.1.1 1:1 Action-First Batch Menu & Contextual Bottom Sheets.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftBatchActionsMenuSheet(
    hasCloudConnected: Boolean,
    onSelectMode: (AppsScreenMode) -> Unit,
    onOpenCloudSetup: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            Text(
                text = "Batch actions",
                style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                color = cs.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.Backup,
                title = "Backup",
                testTag = "batch_menu_backup",
                onClick = { onSelectMode(AppsScreenMode.BACKUP_ALL_APPS) }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.Restore,
                title = "Restore",
                showRootBadge = true,
                testTag = "batch_menu_restore",
                onClick = { onSelectMode(AppsScreenMode.RESTORE_ALL_APPS) }
            )
            if (RevFeatureFlags.isCloudEnabled) {
                BatchMenuActionRow(
                    icon = Icons.Rounded.CloudUpload,
                    title = "Sync latest device backup to cloud",
                    testTag = "batch_menu_sync_cloud",
                    onClick = {
                        if (hasCloudConnected) onSelectMode(AppsScreenMode.SYNC_DEVICE_TO_CLOUD)
                        else onOpenCloudSetup()
                    }
                )
            }
            BatchMenuActionRow(
                icon = Icons.Rounded.DeleteOutline,
                title = "Delete local backup",
                testTag = "batch_menu_delete_backup",
                onClick = { onSelectMode(AppsScreenMode.DELETE_LOCAL_BACKUP) }
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                color = cs.outlineVariant.copy(alpha = 0.35f)
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.IosShare,
                title = "Export apps list",
                testTag = "batch_menu_export_list",
                onClick = { onSelectMode(AppsScreenMode.EXPORT_APPS_LIST) }
            )
            BatchMenuActionRow(
                icon = Icons.AutoMirrored.Rounded.Label,
                title = "Set app labels",
                testTag = "batch_menu_set_labels",
                onClick = { onSelectMode(AppsScreenMode.SET_APP_LABELS) }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.ToggleOn,
                title = "Enable/Disable apps",
                showRootBadge = true,
                testTag = "batch_menu_enable_disable",
                onClick = { onSelectMode(AppsScreenMode.ENABLE_DISABLE_APPS) }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.DeleteForever,
                title = "Uninstall user apps",
                showRootBadge = true,
                testTag = "batch_menu_uninstall",
                onClick = { onSelectMode(AppsScreenMode.UNINSTALL_USER_APPS) }
            )
        }
    }
}

@Composable
private fun BatchMenuActionRow(
    icon: ImageVector,
    title: String,
    showRootBadge: Boolean = false,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    enabled: Boolean = true,
    testTag: String = "",
    onClick: () -> Unit
) {
    val contentAlpha = if (enabled) 1f else 0.38f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .let { if (testTag.isNotBlank()) it.testTag(testTag) else it },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint.copy(alpha = contentAlpha),
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = tint.copy(alpha = contentAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (showRootBadge) {
            Spacer(Modifier.width(8.dp))
            RootHashBadge()
        }
    }
}

private fun swiftBatchParts(isRooted: Boolean): List<Pair<BackupItemType, String>> =
    if (isRooted) listOf(
        BackupItemType.APK to "APKs",
        BackupItemType.DATA to "Data",
        BackupItemType.EXTERNAL to "Ext. data",
        BackupItemType.OBB to "Expansion",
        BackupItemType.MEDIA to "Media"
    ) else listOf(
        BackupItemType.APK to "APKs",
        BackupItemType.EXTERNAL to "Ext. data",
        BackupItemType.OBB to "Expansion",
        BackupItemType.MEDIA to "Media"
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BatchBackupOptionsSheet(
    count: Int,
    estimatedSizeBytes: Long,
    destinations: List<DestinationConfig>,
    isRooted: Boolean,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    presets: List<BackupPreset> = emptyList(),
    initialDestId: String = "",
    onConfirm: (BackupRequest) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val availableParts = remember(isRooted) { swiftBatchParts(isRooted) }
    var selectedItems by remember(isRooted) {
        mutableStateOf(
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        )
    }
    var destId by remember(initialDestId, destinations) {
        mutableStateOf(
            if (!RevFeatureFlags.isCloudEnabled) "local"
            else initialDestId.ifBlank { "local" }
        )
    }
    var showHelp by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            SwiftAppPartsGridSection(
                subtitle = if (estimatedSizeBytes > 0L) "$count apps · ~${RevFormatters.formatBytes(estimatedSizeBytes)}" else "$count selected",
                availableParts = availableParts,
                selectedItems = selectedItems,
                showHelp = showHelp,
                helpText = if (isRooted) {
                    "APKs saves app installers, Data preserves logins & private app state, and Ext. data / Expansion / Media save external files. Compression and AES-256 encryption follow your App backups settings."
                } else {
                    "Saves app installers (APKs + Splits) and accessible external storage files using your centralized App backups compression and encryption settings."
                },
                onToggleHelp = { showHelp = !showHelp },
                onToggleSelectAll = {
                    val allSet = availableParts.map { it.first }.toSet()
                    selectedItems = if (selectedItems.containsAll(allSet)) setOf(BackupItemType.APK) else allSet
                },
                onTogglePart = { part ->
                    selectedItems = if (selectedItems.contains(part)) selectedItems - part else selectedItems + part
                }
            )

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Select backup locations",
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface
                )
                val remoteDests = remember(destinations) {
                    if (RevFeatureFlags.isCloudEnabled) destinations.filter { it.id != "local" } else emptyList()
                }
                val locationRows = when {
                    !RevFeatureFlags.isCloudEnabled -> listOf(listOf(Triple("local", "Device", true)))
                    remoteDests.isEmpty() -> listOf(listOf(Triple("local", "Device", true), Triple("__no_cloud__", "Cloud", false)))
                    else -> (listOf(Triple("local", "Device", true)) + remoteDests.map {
                        Triple(it.id, if (remoteDests.size == 1) "Cloud" else it.name, true)
                    }).chunked(2)
                }
                locationRows.forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        rowItems.forEach { (id, label, enabled) ->
                            val selected = destId == id
                            SwiftSelectableOptionPill(
                                label = label,
                                selected = selected,
                                enabled = enabled,
                                unselectedIcon = if (id == "local") Icons.Rounded.Smartphone else Icons.Rounded.CloudQueue,
                                onClick = { if (enabled) destId = id },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }

            val doConfirmBackup = {
                val finalItems = buildSet {
                    addAll(selectedItems)
                    if (isRooted && selectedItems.contains(BackupItemType.DATA)) {
                        add(BackupItemType.DATA_DE)
                        add(BackupItemType.PERMISSIONS)
                    }
                }
                val selectedMode = BackupMode.entries.firstOrNull {
                    it.apiKey == engineConfig.defaultBackupMode
                } ?: BackupMode.FULL
                onConfirm(
                    BackupRequest(
                        packageName = "",
                        mode = selectedMode,
                        compression = CompressionCodec.fromApiKey(engineConfig.compression),
                        items = finalItems,
                        encryptData = engineConfig.encryptDataDefault,
                        encryptApk = engineConfig.encryptApkDefault,
                        destId = destId,
                        verify = engineConfig.verifyByDefault,
                        includeSsaid = isRooted && engineConfig.includeSsaidDefault,
                        includeNetpolicy = isRooted && engineConfig.includeNetpolicyDefault,
                        manual = true
                    )
                )
            }
            if (isExpressive) {
                M3ExpressiveButton(
                    text = "BACKUP",
                    onClick = doConfirmBackup,
                    icon = Icons.Rounded.Add,
                    enabled = selectedItems.isNotEmpty(),
                    size = M3ButtonSize.MEDIUM,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("swift_batch_backup_confirm")
                )
            } else {
                Button(
                    enabled = selectedItems.isNotEmpty(),
                    onClick = doConfirmBackup,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("swift_batch_backup_confirm")
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "BACKUP",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftBatchRestoreOptionsSheet(
    count: Int,
    isRooted: Boolean,
    onConfirm: (Set<BackupItemType>) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val availableParts = remember(isRooted) { swiftBatchParts(isRooted) }
    var selectedItems by remember(isRooted) {
        mutableStateOf(
            if (isRooted) setOf(BackupItemType.APK, BackupItemType.DATA)
            else setOf(BackupItemType.APK, BackupItemType.MEDIA)
        )
    }
    var showHelp by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            SwiftAppPartsGridSection(
                subtitle = "$count app${if (count == 1) "" else "s"} selected",
                availableParts = availableParts,
                selectedItems = selectedItems,
                showHelp = showHelp,
                helpText = if (isRooted) {
                    "Choose which backed-up parts to restore. Encrypted backups unlock automatically, and installer/permission rules follow your App backups settings."
                } else {
                    "Restores saved APKs + Split bundles and accessible external files."
                },
                onToggleHelp = { showHelp = !showHelp },
                onToggleSelectAll = {
                    val allSet = availableParts.map { it.first }.toSet()
                    selectedItems = if (selectedItems.containsAll(allSet)) setOf(BackupItemType.APK) else allSet
                },
                onTogglePart = { part ->
                    selectedItems = if (selectedItems.contains(part)) selectedItems - part else selectedItems + part
                }
            )

            if (isExpressive) {
                M3ExpressiveButton(
                    text = "RESTORE",
                    onClick = { onConfirm(selectedItems) },
                    icon = Icons.Rounded.Restore,
                    enabled = selectedItems.isNotEmpty(),
                    size = M3ButtonSize.MEDIUM,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("swift_batch_restore_confirm")
                )
            } else {
                Button(
                    enabled = selectedItems.isNotEmpty(),
                    onClick = { onConfirm(selectedItems) },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("swift_batch_restore_confirm")
                ) {
                    Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "RESTORE",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun SwiftAppPartsGridSection(
    subtitle: String,
    availableParts: List<Pair<BackupItemType, String>>,
    selectedItems: Set<BackupItemType>,
    showHelp: Boolean,
    helpText: String,
    onToggleHelp: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onTogglePart: (BackupItemType) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val allSelected = selectedItems.containsAll(availableParts.map { it.first })
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "User app parts",
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleHelp) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                        contentDescription = "Help about user app parts",
                        tint = cs.onSurfaceVariant
                    )
                }
                IconButton(onClick = onToggleSelectAll) {
                    Icon(
                        imageVector = Icons.Rounded.DoneAll,
                        contentDescription = if (allSelected) "Select APKs only" else "Select all parts",
                        tint = if (allSelected) cs.primary else cs.onSurfaceVariant
                    )
                }
            }
        }

        AnimatedVisibility(visible = showHelp) {
            Text(
                text = helpText,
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
                    pair.forEach { (part, label) ->
                        SwiftSelectableOptionPill(
                            label = label,
                            selected = selectedItems.contains(part),
                            enabled = true,
                            unselectedIcon = Icons.Rounded.Add,
                            onClick = { onTogglePart(part) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun SwiftSelectableOptionPill(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    unselectedIcon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    if (isExpressive) {
        val scheme = LocalRevMotionScheme.current
        val interaction = remember { MutableInteractionSource() }
        val radius by animateDpAsState(
            targetValue = if (selected) 24.dp else 14.dp,
            animationSpec = scheme.fastSpatial(),
            label = "m3_batch_opt_r"
        )
        val bg by animateColorAsState(
            targetValue = when {
                !enabled -> cs.surfaceContainerHigh.copy(alpha = 0.5f)
                selected -> cs.primaryContainer
                else -> cs.surfaceContainerHigh
            },
            animationSpec = scheme.fastEffects(),
            label = "m3_batch_opt_bg"
        )
        val fg by animateColorAsState(
            targetValue = when {
                !enabled -> cs.onSurfaceVariant.copy(alpha = 0.42f)
                selected -> cs.onPrimaryContainer
                else -> cs.onSurface
            },
            animationSpec = scheme.fastEffects(),
            label = "m3_batch_opt_fg"
        )
        Surface(
            onClick = onClick,
            enabled = enabled,
            interactionSource = interaction,
            shape = RoundedCornerShape(radius),
            color = bg,
            contentColor = fg,
            modifier = modifier
                .heightIn(min = 48.dp)
                .pressBounce(interaction, 0.96f)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (selected) Icons.Rounded.Check else unselectedIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = label,
                    style = if (selected) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        return
    }
    val borderColor = when {
        !enabled -> cs.outlineVariant.copy(alpha = 0.28f)
        selected -> cs.primary
        else -> cs.outlineVariant
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (selected) cs.primary.copy(alpha = 0.14f) else cs.surfaceContainer,
        contentColor = when {
            !enabled -> cs.onSurfaceVariant.copy(alpha = 0.45f)
            selected -> cs.primary
            else -> cs.onSurface
        },
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, borderColor),
        modifier = modifier.heightIn(min = 48.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = if (selected) Icons.Rounded.Check else unselectedIcon,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftDeleteLocalBackupSheet(
    selectedAppsCount: Int,
    onConfirmDelete: (keepLatest: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    var keepLatest by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Delete local backup",
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                    color = cs.onSurface
                )
                Text(
                    text = "$selectedAppsCount app${if (selectedAppsCount == 1) "" else "s"} selected",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            }

            Surface(
                onClick = { keepLatest = !keepLatest },
                shape = RoundedCornerShape(if (isExpressive) 20.dp else 16.dp),
                color = if (isExpressive) cs.surfaceContainerHigh else cs.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Keep latest backup",
                            style = MaterialTheme.typography.titleMedium,
                            color = cs.onSurface
                        )
                        Text(
                            text = "Only delete older backup snapshots",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    }
                    Checkbox(
                        checked = keepLatest,
                        onCheckedChange = null
                    )
                }
            }

            if (isExpressive) {
                M3ExpressiveButton(
                    text = "DELETE",
                    onClick = { onConfirmDelete(keepLatest) },
                    icon = Icons.Rounded.DeleteOutline,
                    size = M3ButtonSize.MEDIUM,
                    containerColor = cs.error,
                    contentColor = cs.onError,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("swift_delete_local_backup_confirm")
                )
            } else {
                Button(
                    onClick = { onConfirmDelete(keepLatest) },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cs.error,
                        contentColor = cs.onError
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("swift_delete_local_backup_confirm")
                ) {
                    Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "DELETE",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SwiftSetAppLabelsSheet(
    selectedPackages: Set<String>,
    appTags: Map<String, List<String>>,
    customLabels: List<CustomAppLabel>,
    onApplyLabels: (BatchLabelUpdateMode, List<String>) -> Unit,
    onOpenManageLabels: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val anySelectedHasLabels = remember(selectedPackages, appTags) {
        selectedPackages.any { pkg -> appTags[pkg]?.isNotEmpty() == true }
    }
    var activePickerMode by remember { mutableStateOf<BatchLabelUpdateMode?>(null) }
    val allAvailableNames = remember(customLabels, appTags) {
        (customLabels.map { it.name } + appTags.values.flatten())
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .sorted()
    }
    var pickedLabels by remember { mutableStateOf(setOf<String>()) }
    var newLabelText by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        if (activePickerMode == null) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp)
            ) {
                Text(
                    text = "Set app labels",
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
                )
                BatchMenuActionRow(
                    icon = Icons.AutoMirrored.Rounded.Label,
                    title = "Set labels",
                    testTag = "batch_labels_set",
                    onClick = { activePickerMode = BatchLabelUpdateMode.SET }
                )
                BatchMenuActionRow(
                    icon = Icons.Rounded.NewLabel,
                    title = "Add to existing labels",
                    testTag = "batch_labels_add",
                    onClick = { activePickerMode = BatchLabelUpdateMode.ADD }
                )
                BatchMenuActionRow(
                    icon = Icons.AutoMirrored.Rounded.LabelOff,
                    title = "Clear labels",
                    tint = cs.error,
                    iconTint = cs.error,
                    enabled = anySelectedHasLabels,
                    testTag = "batch_labels_clear",
                    onClick = { onApplyLabels(BatchLabelUpdateMode.CLEAR, emptyList()) }
                )
            }
        } else {
            val mode = activePickerMode ?: BatchLabelUpdateMode.SET
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = if (mode == BatchLabelUpdateMode.SET) "Set labels (${selectedPackages.size})"
                    else "Add to existing labels (${selectedPackages.size})",
                    style = MaterialTheme.typography.titleLarge,
                    color = cs.onSurface
                )

                if (allAvailableNames.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        allAvailableNames.forEach { name ->
                            val selected = pickedLabels.any { it.equals(name, ignoreCase = true) }
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    pickedLabels = if (selected) {
                                        pickedLabels.filterNot { it.equals(name, ignoreCase = true) }.toSet()
                                    } else {
                                        pickedLabels + name
                                    }
                                },
                                leadingIcon = if (selected) {
                                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                                } else null,
                                label = { Text(name) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = newLabelText,
                    onValueChange = { newLabelText = it },
                    label = { Text("New or comma-separated labels") },
                    placeholder = { Text("e.g. Work, Games") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onOpenManageLabels) {
                        Text("Manage app labels")
                    }
                    TextButton(onClick = { activePickerMode = null }) {
                        Text("Back")
                    }
                }

                val combined = remember(pickedLabels, newLabelText) {
                    val typed = newLabelText.split(",").map { it.trim() }.filter { it.isNotBlank() }
                    (pickedLabels + typed).distinctBy { it.lowercase() }
                }

                if (isExpressive) {
                    M3ExpressiveButton(
                        text = "APPLY",
                        onClick = { onApplyLabels(mode, combined) },
                        icon = Icons.Rounded.Check,
                        enabled = combined.isNotEmpty() || mode == BatchLabelUpdateMode.SET,
                        size = M3ButtonSize.MEDIUM,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    Button(
                        enabled = combined.isNotEmpty() || mode == BatchLabelUpdateMode.SET,
                        onClick = { onApplyLabels(mode, combined) },
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Text(
                            text = "APPLY",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftEnableDisableAppsSheet(
    selectedCount: Int,
    onSetEnabled: (Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            Text(
                text = "Enable/Disable apps ($selectedCount)",
                style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                color = cs.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
            )
            Text(
                text = "Make sure you do not disable core system services required for booting.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
            )
            Spacer(Modifier.height(6.dp))
            BatchMenuActionRow(
                icon = Icons.Rounded.CheckCircleOutline,
                title = "Enable apps",
                testTag = "batch_enable_apps_confirm",
                onClick = { onSetEnabled(true) }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.Block,
                title = "Disable apps",
                tint = cs.error,
                iconTint = cs.error,
                testTag = "batch_disable_apps_confirm",
                onClick = { onSetEnabled(false) }
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftUninstallUserAppsSheet(
    selectedCount: Int,
    onConfirmUninstall: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 24.dp, end = 24.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Uninstall user apps",
                style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                color = cs.onSurface
            )
            Text(
                text = "Uninstall $selectedCount selected user app${if (selectedCount == 1) "" else "s"} from this device? Any saved backups in your vault will remain untouched.",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant
            )
            if (isExpressive) {
                M3ExpressiveButton(
                    text = "UNINSTALL",
                    onClick = onConfirmUninstall,
                    icon = Icons.Rounded.DeleteForever,
                    size = M3ButtonSize.MEDIUM,
                    containerColor = cs.error,
                    contentColor = cs.onError,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("batch_uninstall_confirm")
                )
            } else {
                Button(
                    onClick = onConfirmUninstall,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = cs.error,
                        contentColor = cs.onError
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("batch_uninstall_confirm")
                ) {
                    Icon(Icons.Rounded.DeleteForever, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "UNINSTALL",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftExportAppsListSheet(
    selectedCount: Int,
    onExportFormat: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp)
        ) {
            Text(
                text = "Export apps list ($selectedCount)",
                style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                color = cs.onSurface,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.Description,
                title = "Plain text (.txt)",
                onClick = { onExportFormat("txt") }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.TableChart,
                title = "Spreadsheet (.csv)",
                onClick = { onExportFormat("csv") }
            )
            BatchMenuActionRow(
                icon = Icons.Rounded.DataObject,
                title = "Structured JSON (.json)",
                onClick = { onExportFormat("json") }
            )
        }
    }
}
