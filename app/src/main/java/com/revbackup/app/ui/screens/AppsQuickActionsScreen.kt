package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.AppEngineConfig
import com.revbackup.core.model.BackupPreset
import com.revbackup.core.model.BackupRequest
import com.revbackup.core.model.DestinationConfig
import com.revbackup.app.ui.components.ConnectedGroupPosition
import com.revbackup.app.ui.components.ConnectedSplitButtons
import com.revbackup.app.ui.components.DestructiveConfirmDialog
import com.revbackup.app.ui.components.connectedGroupShape
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily

enum class QuickAppsActionScope {
    ALL_USER,
    PENDING,
    UPDATED,
    REDO_EXISTING
}

enum class QuickRestoreScope {
    ALL_BACKED_UP,
    MISSING,
    NEW_VERSIONS
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsQuickActionsScreen(
    isRooted: Boolean,
    shizukuReady: Boolean,
    destinations: List<DestinationConfig>,
    engineConfig: AppEngineConfig = AppEngineConfig(),
    presets: List<BackupPreset> = emptyList(),
    unbackedCount: Int,
    updatedCount: Int,
    backedUpCount: Int,
    missingBackedUpCount: Int,
    onBack: () -> Unit,
    onOpenBackupAllApps: () -> Unit,
    onRunQuickBackup: (scope: QuickAppsActionScope, destId: String, template: BackupRequest?) -> Unit,
    onRunQuickRestore: (scope: QuickRestoreScope, fromCloud: Boolean) -> Unit,
    onDeleteMissingBackups: (fromCloud: Boolean) -> Unit,
    onOpenAppsList: () -> Unit,
    onOpenCloudSetup: () -> Unit,
    pinnedKeys: Set<String>? = null,
    onTogglePin: ((String) -> Unit)? = null
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val remoteDest = remember(destinations) { destinations.firstOrNull { it.id != "local" } }

    var localPinnedKeys by rememberSaveable { mutableStateOf(setOf("backup_all", "restore_all")) }
    val activePinnedKeys = pinnedKeys ?: localPinnedKeys
    var menuExpanded by remember { mutableStateOf(false) }
    var confirmDeleteMissingCloud by remember { mutableStateOf<Boolean?>(null) }
    var pendingQuickBackup by remember { mutableStateOf<Pair<QuickAppsActionScope, String>?>(null) }

    fun togglePin(key: String) {
        if (onTogglePin != null) {
            onTogglePin(key)
        } else {
            localPinnedKeys = if (localPinnedKeys.contains(key)) localPinnedKeys - key else localPinnedKeys + key
        }
    }

    Scaffold(
        containerColor = cs.surface,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        onClick = onBack,
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("quick_actions_back_button")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back to Home",
                                tint = cs.onSurface,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Text(
                        text = "Apps quick actions",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Box {
                    Surface(
                        onClick = { menuExpanded = true },
                        shape = CircleShape,
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = "More options",
                                tint = cs.onSurface,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Open Local apps") },
                            leadingIcon = { Icon(Icons.Rounded.Apps, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onOpenAppsList()
                            }
                        )
                        if (RevFeatureFlags.isCloudEnabled) {
                            DropdownMenuItem(
                                text = { Text(if (remoteDest == null) "Connect cloud account" else "Cloud sync (${remoteDest.name})") },
                                leadingIcon = { Icon(Icons.Rounded.Cloud, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onOpenCloudSetup()
                                }
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("apps_quick_actions_list"),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = 8.dp,
                bottom = 32.dp
            ),
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            // Section 1: QUICK BACKUP APPS
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Android,
                            contentDescription = null,
                            tint = vault.tintApps,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "QUICK BACKUP APPS",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 1.2.spOrDefault()
                            ),
                            color = cs.primary
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        QuickActionSegmentedCard(
                            title = "Backup all apps",
                            subtitle = "Backup installed apps from this device",
                            icon = Icons.Rounded.Backup,
                            position = ConnectedGroupPosition.TOP,
                            pinned = activePinnedKeys.contains("backup_all"),
                            highlighted = activePinnedKeys.contains("backup_all"),
                            onTogglePin = { togglePin("backup_all") },
                            onClick = onOpenBackupAllApps,
                            modifier = Modifier.testTag("qa_backup_all")
                        )

                        QuickActionSplitRowCard(
                            title = "Backup pending apps",
                            subtitle = if (unbackedCount > 0) "$unbackedCount apps not backed up yet" else "Backup apps that are not backed up yet",
                            icon = Icons.Rounded.PendingActions,
                            position = ConnectedGroupPosition.MIDDLE,
                            pinned = activePinnedKeys.contains("backup_pending"),
                            onTogglePin = { togglePin("backup_pending") },
                            leftLabel = "To device",
                            rightLabel = "To cloud",
                            onLeftClick = { pendingQuickBackup = QuickAppsActionScope.PENDING to "local" },
                            onRightClick = {
                                if (remoteDest != null) pendingQuickBackup = QuickAppsActionScope.PENDING to remoteDest.id
                                else onOpenCloudSetup()
                            },
                            leftTag = "qa_backup_pending_device",
                            rightTag = "qa_backup_pending_cloud"
                        )

                        QuickActionSplitRowCard(
                            title = "Backup updated apps",
                            subtitle = if (updatedCount > 0) "$updatedCount apps with newer APK versions installed" else "Backup apps with newer APK versions installed",
                            icon = Icons.Rounded.SystemUpdate,
                            position = ConnectedGroupPosition.MIDDLE,
                            pinned = activePinnedKeys.contains("backup_updated"),
                            onTogglePin = { togglePin("backup_updated") },
                            leftLabel = "To device",
                            rightLabel = "To cloud",
                            onLeftClick = { pendingQuickBackup = QuickAppsActionScope.UPDATED to "local" },
                            onRightClick = {
                                if (remoteDest != null) pendingQuickBackup = QuickAppsActionScope.UPDATED to remoteDest.id
                                else onOpenCloudSetup()
                            },
                            leftTag = "qa_backup_updated_device",
                            rightTag = "qa_backup_updated_cloud"
                        )

                        QuickActionSplitRowCard(
                            title = "Redo existing backups",
                            subtitle = if (backedUpCount > 0) "Re-backup $backedUpCount currently backed up apps" else "Re-backup all currently backed up apps",
                            icon = Icons.Rounded.History,
                            position = ConnectedGroupPosition.MIDDLE,
                            pinned = activePinnedKeys.contains("redo_existing"),
                            onTogglePin = { togglePin("redo_existing") },
                            leftLabel = "To device",
                            rightLabel = "To cloud",
                            onLeftClick = { pendingQuickBackup = QuickAppsActionScope.REDO_EXISTING to "local" },
                            onRightClick = {
                                if (remoteDest != null) pendingQuickBackup = QuickAppsActionScope.REDO_EXISTING to remoteDest.id
                                else onOpenCloudSetup()
                            }
                        )

                        if (RevFeatureFlags.isCloudEnabled) {
                            QuickActionSegmentedCard(
                                title = "Sync latest device backups to cloud",
                                subtitle = if (remoteDest != null) "Sync latest snapshots to ${remoteDest.name}" else "Sync all latest app backups from device to cloud",
                                icon = Icons.Rounded.CloudSync,
                                position = ConnectedGroupPosition.BOTTOM,
                                pinned = activePinnedKeys.contains("sync_cloud"),
                                highlighted = false,
                                onTogglePin = { togglePin("sync_cloud") },
                                onClick = {
                                    if (remoteDest != null) pendingQuickBackup = QuickAppsActionScope.REDO_EXISTING to remoteDest.id
                                    else onOpenCloudSetup()
                                },
                                modifier = Modifier.testTag("qa_sync_cloud")
                            )
                        }
                    }
                }
            }

            // Section 2: QUICK RESTORE APPS
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Restore,
                            contentDescription = null,
                            tint = cs.primary,
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .size(16.dp)
                        )
                        Column {
                            Text(
                                text = "QUICK RESTORE APPS",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontWeight = FontWeight.SemiBold,
                                    letterSpacing = 1.2.spOrDefault()
                                ),
                                color = cs.primary
                            )
                            Text(
                                text = when {
                                    isRooted -> "Root active — restores APKs, data & permissions"
                                    shizukuReady -> "Shizuku active — seamless batch APK restore"
                                    else -> "Uses Root access or Shizuku"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        QuickActionSplitRowCard(
                            title = "Restore all apps",
                            subtitle = "Restore all backed up apps",
                            icon = Icons.Rounded.Restore,
                            position = ConnectedGroupPosition.TOP,
                            pinned = activePinnedKeys.contains("restore_all"),
                            showRootHashBadge = true,
                            onTogglePin = { togglePin("restore_all") },
                            leftLabel = "From device",
                            rightLabel = "From cloud",
                            onLeftClick = { onRunQuickRestore(QuickRestoreScope.ALL_BACKED_UP, false) },
                            onRightClick = { onRunQuickRestore(QuickRestoreScope.ALL_BACKED_UP, true) },
                            leftTag = "qa_restore_all_device",
                            rightTag = "qa_restore_all_cloud"
                        )

                        QuickActionSplitRowCard(
                            title = "Restore missing apps",
                            subtitle = if (missingBackedUpCount > 0) "$missingBackedUpCount backed up apps not installed" else "Restore backed up apps not installed on this device",
                            icon = Icons.Rounded.DownloadForOffline,
                            position = ConnectedGroupPosition.MIDDLE,
                            pinned = activePinnedKeys.contains("restore_missing"),
                            showRootHashBadge = true,
                            onTogglePin = { togglePin("restore_missing") },
                            leftLabel = "From device",
                            rightLabel = "From cloud",
                            onLeftClick = { onRunQuickRestore(QuickRestoreScope.MISSING, false) },
                            onRightClick = { onRunQuickRestore(QuickRestoreScope.MISSING, true) }
                        )

                        QuickActionSplitRowCard(
                            title = "Restore new versions",
                            subtitle = "Restore backed up apps with newer APK versions",
                            icon = Icons.Rounded.NewReleases,
                            position = ConnectedGroupPosition.BOTTOM,
                            pinned = activePinnedKeys.contains("restore_new"),
                            showRootHashBadge = true,
                            onTogglePin = { togglePin("restore_new") },
                            leftLabel = "From device",
                            rightLabel = "From cloud",
                            onLeftClick = { onRunQuickRestore(QuickRestoreScope.NEW_VERSIONS, false) },
                            onRightClick = { onRunQuickRestore(QuickRestoreScope.NEW_VERSIONS, true) }
                        )
                    }
                }
            }

            // Section 3: OTHER QUICK ACTIONS
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Tune,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "OTHER QUICK ACTIONS",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 1.2.spOrDefault()
                            ),
                            color = cs.onSurfaceVariant
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        QuickActionSplitRowCard(
                            title = "Delete backups of missing apps",
                            subtitle = if (missingBackedUpCount > 0) "Remove snapshots for $missingBackedUpCount uninstalled apps" else "Delete backups of all missing or uninstalled apps",
                            icon = Icons.Rounded.DeleteSweep,
                            iconContainerColor = cs.errorContainer,
                            iconTint = cs.onErrorContainer,
                            position = ConnectedGroupPosition.TOP,
                            pinned = activePinnedKeys.contains("delete_missing"),
                            onTogglePin = { togglePin("delete_missing") },
                            leftLabel = "From device",
                            rightLabel = "From cloud",
                            leftContainer = cs.errorContainer,
                            leftContent = cs.onErrorContainer,
                            rightContainer = cs.errorContainer,
                            rightContent = cs.onErrorContainer,
                            onLeftClick = { confirmDeleteMissingCloud = false },
                            onRightClick = {
                                if (remoteDest != null) confirmDeleteMissingCloud = true
                                else onOpenCloudSetup()
                            },
                            leftTag = "qa_delete_missing_device",
                            rightTag = "qa_delete_missing_cloud"
                        )

                        Surface(
                            onClick = onOpenAppsList,
                            shape = connectedGroupShape(ConnectedGroupPosition.BOTTOM),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(40.dp)
                                                .clip(CircleShape)
                                                .background(cs.surfaceContainerHigh),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ToggleOn,
                                                contentDescription = null,
                                                tint = cs.tertiary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        Text(
                                            text = "Enable / Disable apps",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        RootHashBadge()
                                        PinToggleButton(
                                            pinned = activePinnedKeys.contains("toggle_apps"),
                                            contentDescription = "Pin Enable or Disable apps",
                                            onClick = { togglePin("toggle_apps") }
                                        )
                                    }
                                }
                                Text(
                                    text = "Note: Be careful when using this action and make sure you do not disable core system apps or services.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingQuickBackup?.let { (scope, targetDestId) ->
        val approxCount = when (scope) {
            QuickAppsActionScope.PENDING -> unbackedCount
            QuickAppsActionScope.UPDATED -> updatedCount
            QuickAppsActionScope.REDO_EXISTING -> backedUpCount
            QuickAppsActionScope.ALL_USER -> unbackedCount + backedUpCount
        }.coerceAtLeast(1)
        BatchBackupOptionsSheet(
            count = approxCount,
            estimatedSizeBytes = 0L,
            destinations = destinations,
            isRooted = isRooted,
            engineConfig = engineConfig,
            presets = presets,
            initialDestId = targetDestId,
            onConfirm = { template ->
                pendingQuickBackup = null
                onRunQuickBackup(scope, template.destId.ifBlank { targetDestId }, template)
            },
            onDismiss = { pendingQuickBackup = null }
        )
    }

    confirmDeleteMissingCloud?.let { isCloud ->
        DestructiveConfirmDialog(
            title = if (isCloud) "Manage cloud backups" else "Delete backups of missing apps?",
            message = if (isCloud) {
                "Open Cloud Sync to review and remove remote snapshots for uninstalled apps."
            } else {
                "This permanently deletes local device backup snapshots for apps that are no longer installed ($missingBackedUpCount app(s))."
            },
            confirmLabel = if (isCloud) "Open Cloud" else "Delete backups",
            onConfirm = {
                confirmDeleteMissingCloud = null
                onDeleteMissingBackups(isCloud)
            },
            onDismiss = { confirmDeleteMissingCloud = null }
        )
    }
}

@Composable
private fun QuickActionSegmentedCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    position: ConnectedGroupPosition,
    pinned: Boolean,
    highlighted: Boolean,
    onTogglePin: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = connectedGroupShape(position),
        color = if (highlighted) cs.surfaceContainerHighest else cs.surfaceContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(if (highlighted) cs.primary else cs.surfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (highlighted) cs.onPrimary else cs.primary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            PinToggleButton(
                pinned = pinned,
                contentDescription = if (pinned) "Unpin $title" else "Pin $title",
                onClick = onTogglePin
            )
        }
    }
}

@Composable
private fun QuickActionSplitRowCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    position: ConnectedGroupPosition,
    pinned: Boolean,
    onTogglePin: () -> Unit,
    leftLabel: String,
    rightLabel: String,
    onLeftClick: () -> Unit,
    onRightClick: () -> Unit,
    modifier: Modifier = Modifier,
    showRootHashBadge: Boolean = false,
    iconContainerColor: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    leftContainer: Color = MaterialTheme.colorScheme.secondaryContainer,
    leftContent: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    rightContainer: Color = MaterialTheme.colorScheme.secondaryContainer,
    rightContent: Color = MaterialTheme.colorScheme.onSecondaryContainer,
    leftTag: String = "",
    rightTag: String = ""
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = connectedGroupShape(position),
        color = cs.surfaceContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(iconContainerColor),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (showRootHashBadge) {
                        RootHashBadge()
                    }
                    PinToggleButton(
                        pinned = pinned,
                        contentDescription = if (pinned) "Unpin $title" else "Pin $title",
                        onClick = onTogglePin
                    )
                }
            }

            if (RevFeatureFlags.isCloudEnabled) {
                ConnectedSplitButtons(
                    leftText = leftLabel,
                    leftIcon = null,
                    onLeftClick = onLeftClick,
                    rightText = rightLabel,
                    rightIcon = null,
                    onRightClick = onRightClick,
                    leftContainer = leftContainer,
                    leftContent = leftContent,
                    rightContainer = rightContainer,
                    rightContent = rightContent,
                    leftWeight = 1f,
                    rightWeight = 1f,
                    buttonHeight = 42.dp,
                    leftTag = leftTag,
                    rightTag = rightTag
                )
            } else {
                Surface(
                    onClick = onLeftClick,
                    shape = CircleShape,
                    color = leftContainer,
                    contentColor = leftContent,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(42.dp)
                        .let { m -> if (leftTag != null) m.testTag(leftTag) else m }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = leftLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PinToggleButton(
    pinned: Boolean,
    contentDescription: String,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = if (pinned) cs.primary else cs.surfaceContainerHighest,
        modifier = Modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .wrapContentSize(Alignment.Center)
            .size(36.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.PushPin,
                contentDescription = contentDescription,
                tint = if (pinned) cs.onPrimary else cs.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun RootHashBadge(label: String = "#") {
    val cs = MaterialTheme.colorScheme
    Surface(
        shape = CircleShape,
        color = cs.tertiary
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = MonoFontFamily,
                fontWeight = FontWeight.Bold
            ),
            color = cs.onTertiary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
        )
    }
}

private fun Double.spOrDefault() = androidx.compose.ui.unit.TextUnit(this.toFloat(), androidx.compose.ui.unit.TextUnitType.Sp)
