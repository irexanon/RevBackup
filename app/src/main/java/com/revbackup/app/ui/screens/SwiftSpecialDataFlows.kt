package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.CallLog
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.service.DefaultSmsRoleHelper
import com.revbackup.app.ui.components.DefaultSmsRoleStepperSheet
import com.revbackup.app.ui.components.DestructiveConfirmDialog
import com.revbackup.app.ui.components.EncryptedRcsExplainerSheet
import com.revbackup.app.ui.components.M3ExpressiveLoadingIndicator
import com.revbackup.app.ui.components.M3ExpressiveSheetDragHandle
import com.revbackup.app.ui.components.VaultCard
import com.revbackup.app.ui.components.WifiBatchRestoreNoticeCard
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.CallLogPreviewItem
import com.revbackup.core.model.MessagePreviewItem
import com.revbackup.core.model.SpecialBackupRecord
import com.revbackup.core.model.SpecialCategoryInfo
import com.revbackup.core.model.WifiNetworkEntry
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class MessagesSubMode { DASHBOARD, SELECT_BACKUP, SELECT_RESTORE }
private enum class CallLogsSubMode { DASHBOARD, SELECT_BACKUP, SELECT_RESTORE }

private data class ConversationThread(
    val address: String,
    val count: Int,
    val latestBody: String,
    val latestDateMs: Long
)

private fun formatShortDate(ms: Long): String {
    if (ms <= 0L) return ""
    return runCatching {
        SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(ms))
    }.getOrDefault("")
}

private fun formatDateTime(iso: String): String {
    if (iso.isBlank()) return "Just now"
    return runCatching {
        val parsed = java.time.Instant.parse(iso)
        SimpleDateFormat("MMM d, yyyy h:mm a", Locale.getDefault()).format(Date.from(parsed))
    }.getOrElse { iso.replace('T', ' ').substringBefore('Z').take(16) }
}

private fun formatRelativeAgo(iso: String): String {
    if (iso.isBlank()) return ""
    return runCatching {
        val parsed = java.time.Instant.parse(iso).toEpochMilli()
        val diffMin = ((System.currentTimeMillis() - parsed) / 60_000L).coerceAtLeast(0L)
        when {
            diffMin < 1L -> "0 minutes ago"
            diffMin < 60L -> "$diffMin minute${if (diffMin == 1L) "" else "s"} ago"
            diffMin < 1440L -> {
                val h = diffMin / 60L
                "$h hour${if (h == 1L) "" else "s"} ago"
            }
            else -> {
                val d = diffMin / 1440L
                "$d day${if (d == 1L) "" else "s"} ago"
            }
        }
    }.getOrDefault("")
}

@Composable
private fun SwiftScreenTopBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    trailing: @Composable () -> Unit = {}
) {
    val cs = MaterialTheme.colorScheme
    val isM3Expressive = LocalIsM3Expressive.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                onClick = onBack,
                shape = CircleShape,
                color = cs.surfaceContainerHigh,
                modifier = Modifier.size(42.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = cs.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                    else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        trailing()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SwiftBackupLocationSheet(
    hasCloudConnected: Boolean,
    onOpenCloudSetup: () -> Unit,
    onConfirm: (destId: String, passphrase: String) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isM3Expressive = LocalIsM3Expressive.current
    var toDevice by remember { mutableStateOf(true) }
    var toCloud by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            if (isM3Expressive) M3ExpressiveSheetDragHandle()
            else androidx.compose.material3.BottomSheetDefaults.DragHandle()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "Select backup locations",
                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                else MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = cs.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    onClick = { toDevice = !toDevice },
                    shape = CircleShape,
                    color = if (toDevice) cs.primaryContainer else cs.surfaceContainer,
                    border = BorderStroke(1.2.dp, if (toDevice) cs.primary else cs.outlineVariant),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (toDevice) Icons.Rounded.Check else Icons.Rounded.Smartphone,
                            contentDescription = null,
                            tint = if (toDevice) cs.onPrimaryContainer else cs.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Device",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (toDevice) cs.onPrimaryContainer else cs.onSurface
                        )
                    }
                }

                if (RevFeatureFlags.isCloudEnabled) {
                    Surface(
                        onClick = {
                            if (hasCloudConnected) toCloud = !toCloud else {
                                onDismiss()
                                onOpenCloudSetup()
                            }
                        },
                        shape = CircleShape,
                        color = if (toCloud && hasCloudConnected) cs.primaryContainer else cs.surfaceContainer,
                        border = BorderStroke(
                            1.2.dp,
                            if (toCloud && hasCloudConnected) cs.primary else cs.outlineVariant
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = if (toCloud && hasCloudConnected) Icons.Rounded.Check else Icons.Rounded.Cloud,
                                contentDescription = null,
                                tint = if (toCloud && hasCloudConnected) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Cloud",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = if (toCloud && hasCloudConnected) cs.onPrimaryContainer else cs.onSurface
                            )
                        }
                    }
                }
            }

            Button(
                onClick = {
                    val dest = if (toCloud && hasCloudConnected) "auto" else "local"
                    onConfirm(dest, "")
                },
                enabled = toDevice || (toCloud && hasCloudConnected),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = cs.primary,
                    contentColor = cs.onPrimary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "BACKUP",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                )
            }
        }
    }
}

@Composable
private fun SwiftCloudBackupsCard(
    hasCloudConnected: Boolean,
    onOpenCloudSetup: () -> Unit
) {
    if (!RevFeatureFlags.isCloudEnabled) return
    val cs = MaterialTheme.colorScheme
    VaultCard(
        containerColor = cs.surfaceContainer,
        contentPadding = PaddingValues(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "Cloud backups",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = cs.onSurface
            )
            Icon(
                imageVector = if (hasCloudConnected) Icons.Rounded.Cloud else Icons.Rounded.CloudOff,
                contentDescription = null,
                tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(28.dp)
            )
            Text(
                text = if (hasCloudConnected) {
                    "Connected — select Cloud when creating a backup to sync."
                } else {
                    "No cloud storage configured"
                },
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!hasCloudConnected) {
                FilledTonalButton(
                    onClick = onOpenCloudSetup,
                    shape = CircleShape,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer
                    ),
                    modifier = Modifier.defaultMinSize(minHeight = 42.dp)
                ) {
                    Text("Connect cloud", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/**
 * Swift Backup-matched Messages Dashboard + Selectable Backup / Restore Flows + Default SMS Dialog.
 */
@Composable
internal fun SwiftMessagesFlowScreen(
    categories: List<SpecialCategoryInfo>,
    backups: List<SpecialBackupRecord>,
    messagePreviews: List<MessagePreviewItem>,
    isLoadingPreviews: Boolean,
    isRooted: Boolean = false,
    hasCloudConnected: Boolean,
    onOpenCloudSetup: () -> Unit,
    onBack: () -> Unit,
    onLoadMessagePreviews: () -> Unit,
    isDefaultSmsApp: () -> Boolean,
    runWithPermissions: (Collection<String>, () -> Unit) -> Unit,
    onStartBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit,
    onDeleteBackup: (String) -> Unit,
    onShareBackup: (String) -> Unit,
    onGrantRcsAppOp: () -> Unit = {},
    onOpenOfflineMessages: () -> Unit = {}
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    var mode by remember { mutableStateOf(MessagesSubMode.DASHBOARD) }
    var selectedBackupForRestore by remember { mutableStateOf<SpecialBackupRecord?>(null) }
    var showLocationSheet by remember { mutableStateOf(false) }
    var showDefaultSmsNote by remember { mutableStateOf(false) }
    var showRcsExplainer by remember { mutableStateOf(false) }
    var pendingDeleteAll by remember { mutableStateOf(false) }
    var pendingDeleteSingle by remember { mutableStateOf<SpecialBackupRecord?>(null) }

    val smsRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ ->
        val rec = selectedBackupForRestore
        if (rec != null && isDefaultSmsApp()) {
            mode = MessagesSubMode.DASHBOARD
            onStartRestore(rec.ref, listOf("messages"), "")
        }
    }

    val threads = remember(messagePreviews) {
        messagePreviews
            .groupBy { it.address.ifBlank { "Unknown" } }
            .map { (addr, msgs) ->
                val latest = msgs.maxByOrNull { it.dateMs }
                ConversationThread(
                    address = addr,
                    count = msgs.sumOf { it.count },
                    latestBody = latest?.body.orEmpty().trim(),
                    latestDateMs = latest?.dateMs ?: 0L
                )
            }
            .sortedByDescending { it.latestDateMs }
    }
    var selectedThreads by remember(threads) {
        mutableStateOf(threads.map { it.address }.toSet())
    }

    val totalMessageCount = categories.firstOrNull { it.id == "messages" }?.itemCount ?: messagePreviews.size

    BackHandler(enabled = mode != MessagesSubMode.DASHBOARD) {
        mode = MessagesSubMode.DASHBOARD
    }

    when (mode) {
        MessagesSubMode.DASHBOARD -> {
            Scaffold(
                containerColor = cs.background,
                topBar = {
                    SwiftScreenTopBar(
                        title = "Messages backup",
                        onBack = onBack,
                        trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = onOpenOfflineMessages,
                                    modifier = Modifier.testTag("messages_open_offline_viewer")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Forum,
                                        contentDescription = "Browse offline message backups",
                                        tint = cs.onSurfaceVariant
                                    )
                                }
                                IconButton(
                                    onClick = { showRcsExplainer = true },
                                    modifier = Modifier.testTag("messages_rcs_explainer_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = "Why encrypted RCS needs restricted access",
                                        tint = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    )
                },
                floatingActionButton = {
                    ExtendedFloatingActionButton(
                        onClick = {
                            runWithPermissions(listOf("messages")) {
                                onLoadMessagePreviews()
                                mode = MessagesSubMode.SELECT_BACKUP
                            }
                        },
                        containerColor = cs.primary,
                        contentColor = cs.onPrimary,
                        shape = RoundedCornerShape(18.dp),
                        icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                        text = { Text("Create backup", fontWeight = FontWeight.SemiBold) },
                        modifier = Modifier.testTag("messages_create_backup_fab")
                    )
                }
            ) { pad ->
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        VaultCard(
                            containerColor = cs.surfaceContainer,
                            contentPadding = PaddingValues(18.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = if (backups.isEmpty()) "Device backups" else "Device backups (${backups.size})",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                if (backups.isEmpty()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 14.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.FolderOpen,
                                            contentDescription = null,
                                            tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                            modifier = Modifier.size(30.dp)
                                        )
                                        Text(
                                            text = "No local backups on device",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    backups.forEach { rec ->
                                        var menuOpen by remember(rec.ref) { mutableStateOf(false) }
                                        val detailText = rec.partResults.firstOrNull { it.partId == "messages" }?.errorMessage
                                            ?.takeIf { it.isNotBlank() }
                                            ?: RevFormatters.formatBytes(rec.sizeBytes)
                                        Surface(
                                            onClick = {
                                                selectedBackupForRestore = rec
                                                runWithPermissions(listOf("messages")) {
                                                    if (messagePreviews.isEmpty()) onLoadMessagePreviews()
                                                }
                                                mode = MessagesSubMode.SELECT_RESTORE
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            color = cs.surfaceContainerHigh,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                                ) {
                                                    Text(
                                                        text = detailText,
                                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                        color = cs.onSurface
                                                    )
                                                    Text(
                                                        text = formatDateTime(rec.createdAt),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = cs.onSurfaceVariant
                                                    )
                                                    val rel = formatRelativeAgo(rec.createdAt)
                                                    if (rel.isNotBlank()) {
                                                        Text(
                                                            text = rel,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = cs.onSurfaceVariant.copy(alpha = 0.85f)
                                                        )
                                                    }
                                                }
                                                Box {
                                                    IconButton(onClick = { menuOpen = true }) {
                                                        Icon(
                                                            imageVector = Icons.Rounded.MoreVert,
                                                            contentDescription = "Backup options",
                                                            tint = cs.onSurfaceVariant
                                                        )
                                                    }
                                                    DropdownMenu(
                                                        expanded = menuOpen,
                                                        onDismissRequest = { menuOpen = false }
                                                    ) {
                                                        DropdownMenuItem(
                                                            text = { Text("Restore") },
                                                            leadingIcon = { Icon(Icons.Rounded.History, null) },
                                                            onClick = {
                                                                menuOpen = false
                                                                selectedBackupForRestore = rec
                                                                mode = MessagesSubMode.SELECT_RESTORE
                                                            }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text("Share") },
                                                            leadingIcon = { Icon(Icons.Rounded.Share, null) },
                                                            onClick = {
                                                                menuOpen = false
                                                                onShareBackup(rec.ref)
                                                            }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text("Delete", color = cs.error) },
                                                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = cs.error) },
                                                            onClick = {
                                                                menuOpen = false
                                                                pendingDeleteSingle = rec
                                                            }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    HorizontalDivider(color = cs.outlineVariant)

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { pendingDeleteAll = true }
                                            .padding(horizontal = 4.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Delete all",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                                            color = cs.onSurface
                                        )
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete all backups",
                                            tint = cs.error,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        SwiftCloudBackupsCard(
                            hasCloudConnected = hasCloudConnected,
                            onOpenCloudSetup = onOpenCloudSetup
                        )
                    }
                }
            }
        }

        MessagesSubMode.SELECT_BACKUP, MessagesSubMode.SELECT_RESTORE -> {
            val isRestore = mode == MessagesSubMode.SELECT_RESTORE
            var threadQuery by remember { mutableStateOf("") }
            var dateWindowDays by remember { mutableIntStateOf(0) } // 0 = All, 7, 30, 365
            val filteredThreads = remember(threads, threadQuery, dateWindowDays) {
                val q = threadQuery.trim().lowercase()
                val cutoffMs = if (dateWindowDays > 0) System.currentTimeMillis() - dateWindowDays.toLong() * 86_400_000L else 0L
                threads.filter { t ->
                    val matchDate = cutoffMs == 0L || t.latestDateMs >= cutoffMs
                    val matchQuery = q.isBlank() ||
                        t.address.lowercase().contains(q) ||
                        t.latestBody.lowercase().contains(q)
                    matchDate && matchQuery
                }
            }
            val allSelected = filteredThreads.isNotEmpty() && filteredThreads.all { it.address in selectedThreads }
            val countSubtitle = if (threads.isNotEmpty()) {
                "${selectedThreads.size}/${threads.size} selected"
            } else if (totalMessageCount > 0) {
                "$totalMessageCount messages ready"
            } else {
                if (isLoadingPreviews) "Loading conversations…" else "Ready"
            }

            Scaffold(
                containerColor = cs.background,
                topBar = {
                    SwiftScreenTopBar(
                        title = if (isRestore) "RESTORE MESSAGES" else "BACKUP MESSAGES",
                        subtitle = countSubtitle,
                        onBack = { mode = MessagesSubMode.DASHBOARD },
                        trailing = {
                            if (filteredThreads.isNotEmpty()) {
                                Checkbox(
                                    checked = allSelected,
                                    onCheckedChange = { checked ->
                                        val shownIds = filteredThreads.map { it.address }.toSet()
                                        selectedThreads = if (checked) selectedThreads + shownIds else selectedThreads - shownIds
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = cs.primary,
                                        checkmarkColor = cs.onPrimary
                                    )
                                )
                            }
                        }
                    )
                },
                floatingActionButton = {
                    ExtendedFloatingActionButton(
                        onClick = {
                            if (isRestore) {
                                val rec = selectedBackupForRestore
                                if (rec != null) {
                                    if (!isDefaultSmsApp()) {
                                        showDefaultSmsNote = true
                                    } else {
                                        mode = MessagesSubMode.DASHBOARD
                                        onStartRestore(rec.ref, listOf("messages"), "")
                                    }
                                }
                            } else {
                                showLocationSheet = true
                            }
                        },
                        containerColor = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer,
                        shape = RoundedCornerShape(18.dp),
                        icon = {
                            Icon(
                                imageVector = if (isRestore) Icons.Rounded.History else Icons.Rounded.Sms,
                                contentDescription = null
                            )
                        },
                        text = {
                            Text(
                                text = if (isRestore) "Restore" else "Backup options",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    )
                }
            ) { pad ->
                if (isLoadingPreviews && threads.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad),
                        contentAlignment = Alignment.Center
                    ) {
                        if (LocalIsM3Expressive.current) {
                            M3ExpressiveLoadingIndicator(size = 48.dp, contained = true)
                        } else {
                            CircularProgressIndicator(color = cs.primary)
                        }
                    }
                } else if (threads.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad)
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        VaultCard(containerColor = cs.surfaceContainer, contentPadding = PaddingValues(20.dp)) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Rounded.Sms, null, tint = cs.primary, modifier = Modifier.size(32.dp))
                                Text(
                                    text = if (isRestore) "Backup ready to restore" else "All device messages selected",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = cs.onSurface
                                )
                                Text(
                                    text = if (isRestore) {
                                        "Tap Restore below to restore conversations from this backup."
                                    } else {
                                        "Tap Backup options below to choose where to save your messages."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad),
                        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "msg_search_filter") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = threadQuery,
                                    onValueChange = { threadQuery = it },
                                    placeholder = { Text("Search number or message…") },
                                    leadingIcon = { Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp)) },
                                    trailingIcon = if (threadQuery.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { threadQuery = "" }) {
                                                Icon(Icons.Rounded.Close, "Clear search", modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    } else null,
                                    singleLine = true,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().testTag("messages_picker_search")
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(listOf(0 to "All dates", 7 to "7 days", 30 to "30 days", 365 to "1 year")) { (days, label) ->
                                        FilterChip(
                                            selected = dateWindowDays == days,
                                            onClick = { dateWindowDays = days },
                                            label = { Text(label) }
                                        )
                                    }
                                }
                            }
                        }
                        items(filteredThreads, key = { it.address }) { thread ->
                            val checked = thread.address in selectedThreads
                            Surface(
                                onClick = {
                                    selectedThreads = if (checked) selectedThreads - thread.address else selectedThreads + thread.address
                                },
                                shape = RoundedCornerShape(18.dp),
                                color = if (checked) cs.secondaryContainer else cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(cs.primary.copy(alpha = 0.22f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Person,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = "${thread.address} (${thread.count})",
                                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = if (checked) cs.onSecondaryContainer else cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (thread.latestBody.isNotBlank()) {
                                            Text(
                                                text = thread.latestBody,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (checked) cs.onSecondaryContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        val d = formatShortDate(thread.latestDateMs)
                                        if (d.isNotBlank()) {
                                            Text(
                                                text = d,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = cs.primary
                                            )
                                        }
                                    }
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { c ->
                                            selectedThreads = if (c) selectedThreads + thread.address else selectedThreads - thread.address
                                        },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = cs.primary,
                                            checkmarkColor = cs.onPrimary
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLocationSheet) {
        SwiftBackupLocationSheet(
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onConfirm = { destId, pass ->
                showLocationSheet = false
                mode = MessagesSubMode.DASHBOARD
                onStartBackup(listOf("messages"), pass, destId, true, null)
            },
            onDismiss = { showLocationSheet = false }
        )
    }

    if (showDefaultSmsNote) {
        DefaultSmsRoleStepperSheet(
            isCurrentlyDefault = isDefaultSmsApp(),
            onRequestRole = {
                val intent = DefaultSmsRoleHelper.createRequestRoleIntent(context)
                if (intent != null) {
                    runCatching { smsRoleLauncher.launch(intent) }
                }
            },
            onContinueRestore = {
                showDefaultSmsNote = false
                val rec = selectedBackupForRestore
                if (rec != null) {
                    mode = MessagesSubMode.DASHBOARD
                    onStartRestore(rec.ref, listOf("messages"), "")
                }
            },
            onDismiss = { showDefaultSmsNote = false }
        )
    }

    if (showRcsExplainer) {
        EncryptedRcsExplainerSheet(
            canGrantPrivilegedAppOp = isRooted,
            onGrantAppOp = onGrantRcsAppOp,
            onDismiss = { showRcsExplainer = false }
        )
    }

    pendingDeleteSingle?.let { rec ->
        DestructiveConfirmDialog(
            title = "Delete backup?",
            message = "Permanently delete this messages backup from device?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteSingle = null
            },
            onDismiss = { pendingDeleteSingle = null }
        )
    }

    if (pendingDeleteAll) {
        DestructiveConfirmDialog(
            title = "Delete all message backups?",
            message = "Permanently delete all ${backups.size} local message backups?",
            confirmLabel = "Delete all",
            onConfirm = {
                backups.forEach { onDeleteBackup(it.ref) }
                pendingDeleteAll = false
            },
            onDismiss = { pendingDeleteAll = false }
        )
    }
}

/**
 * Swift Backup-matched Call Logs Dashboard + Selectable Backup / Restore Flows.
 */
@Composable
internal fun SwiftCallLogsFlowScreen(
    categories: List<SpecialCategoryInfo>,
    backups: List<SpecialBackupRecord>,
    callLogPreviews: List<CallLogPreviewItem>,
    isLoadingPreviews: Boolean,
    hasCloudConnected: Boolean,
    onOpenCloudSetup: () -> Unit,
    onBack: () -> Unit,
    onLoadCallLogPreviews: () -> Unit,
    runWithPermissions: (Collection<String>, () -> Unit) -> Unit,
    onStartBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit,
    onDeleteBackup: (String) -> Unit,
    onShareBackup: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var mode by remember { mutableStateOf(CallLogsSubMode.DASHBOARD) }
    var selectedBackupForRestore by remember { mutableStateOf<SpecialBackupRecord?>(null) }
    var showLocationSheet by remember { mutableStateOf(false) }
    var pendingDeleteAll by remember { mutableStateOf(false) }
    var pendingDeleteSingle by remember { mutableStateOf<SpecialBackupRecord?>(null) }

    var selectedCalls by remember(callLogPreviews) {
        mutableStateOf(callLogPreviews.indices.toSet())
    }
    val totalCallCount = categories.firstOrNull { it.id == "call_logs" }?.itemCount ?: callLogPreviews.size

    BackHandler(enabled = mode != CallLogsSubMode.DASHBOARD) {
        mode = CallLogsSubMode.DASHBOARD
    }

    when (mode) {
        CallLogsSubMode.DASHBOARD -> {
            Scaffold(
                containerColor = cs.background,
                topBar = {
                    SwiftScreenTopBar(
                        title = "Call logs backup",
                        onBack = onBack
                    )
                },
                floatingActionButton = {
                    ExtendedFloatingActionButton(
                        onClick = {
                            runWithPermissions(listOf("call_logs")) {
                                onLoadCallLogPreviews()
                                mode = CallLogsSubMode.SELECT_BACKUP
                            }
                        },
                        containerColor = cs.primary,
                        contentColor = cs.onPrimary,
                        shape = RoundedCornerShape(18.dp),
                        icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                        text = { Text("Create backup", fontWeight = FontWeight.SemiBold) },
                        modifier = Modifier.testTag("calls_create_backup_fab")
                    )
                }
            ) { pad ->
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(pad),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    item {
                        VaultCard(
                            containerColor = cs.surfaceContainer,
                            contentPadding = PaddingValues(18.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Text(
                                    text = if (backups.isEmpty()) "Device backups" else "Device backups (${backups.size})",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.fillMaxWidth()
                                )

                                if (backups.isEmpty()) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 14.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.FolderOpen,
                                            contentDescription = null,
                                            tint = cs.onSurfaceVariant.copy(alpha = 0.7f),
                                            modifier = Modifier.size(30.dp)
                                        )
                                        Text(
                                            text = "No local backups on device",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    backups.forEach { rec ->
                                        var menuOpen by remember(rec.ref) { mutableStateOf(false) }
                                        val titleLine = rec.partResults.firstOrNull { it.partId == "call_logs" }?.errorMessage
                                            ?.takeIf { it.isNotBlank() }
                                            ?: "${totalCallCount.takeIf { it > 0 }?.let { "$it Calls" } ?: RevFormatters.formatBytes(rec.sizeBytes)}"
                                        Surface(
                                            onClick = {
                                                selectedBackupForRestore = rec
                                                runWithPermissions(listOf("call_logs")) {
                                                    if (callLogPreviews.isEmpty()) onLoadCallLogPreviews()
                                                }
                                                mode = CallLogsSubMode.SELECT_RESTORE
                                            },
                                            shape = RoundedCornerShape(16.dp),
                                            color = cs.surfaceContainerHigh,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Column(
                                                    modifier = Modifier.weight(1f),
                                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                                ) {
                                                    Text(
                                                        text = titleLine,
                                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                        color = cs.onSurface
                                                    )
                                                    Text(
                                                        text = formatDateTime(rec.createdAt),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = cs.onSurfaceVariant
                                                    )
                                                    val rel = formatRelativeAgo(rec.createdAt)
                                                    if (rel.isNotBlank()) {
                                                        Text(
                                                            text = rel,
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = cs.onSurfaceVariant.copy(alpha = 0.85f)
                                                        )
                                                    }
                                                }
                                                Box {
                                                    IconButton(onClick = { menuOpen = true }) {
                                                        Icon(Icons.Rounded.MoreVert, "Backup options", tint = cs.onSurfaceVariant)
                                                    }
                                                    DropdownMenu(
                                                        expanded = menuOpen,
                                                        onDismissRequest = { menuOpen = false }
                                                    ) {
                                                        DropdownMenuItem(
                                                            text = { Text("Restore") },
                                                            leadingIcon = { Icon(Icons.Rounded.History, null) },
                                                            onClick = {
                                                                menuOpen = false
                                                                selectedBackupForRestore = rec
                                                                mode = CallLogsSubMode.SELECT_RESTORE
                                                            }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text("Share") },
                                                            leadingIcon = { Icon(Icons.Rounded.Share, null) },
                                                            onClick = {
                                                                menuOpen = false
                                                                onShareBackup(rec.ref)
                                                            }
                                                        )
                                                        DropdownMenuItem(
                                                            text = { Text("Delete", color = cs.error) },
                                                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = cs.error) },
                                                            onClick = {
                                                                menuOpen = false
                                                                pendingDeleteSingle = rec
                                                            }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    HorizontalDivider(color = cs.outlineVariant)

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { pendingDeleteAll = true }
                                            .padding(horizontal = 4.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "Delete all",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                                            color = cs.onSurface
                                        )
                                        Icon(
                                            imageVector = Icons.Rounded.DeleteOutline,
                                            contentDescription = "Delete all backups",
                                            tint = cs.error,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item {
                        SwiftCloudBackupsCard(
                            hasCloudConnected = hasCloudConnected,
                            onOpenCloudSetup = onOpenCloudSetup
                        )
                    }
                }
            }
        }

        CallLogsSubMode.SELECT_BACKUP, CallLogsSubMode.SELECT_RESTORE -> {
            val isRestore = mode == CallLogsSubMode.SELECT_RESTORE
            var callQuery by remember { mutableStateOf("") }
            var callDateWindowDays by remember { mutableIntStateOf(0) }
            val filteredCallIndices = remember(callLogPreviews, callQuery, callDateWindowDays) {
                val q = callQuery.trim().lowercase()
                val cutoffMs = if (callDateWindowDays > 0) System.currentTimeMillis() - callDateWindowDays.toLong() * 86_400_000L else 0L
                callLogPreviews.indices.filter { idx ->
                    val item = callLogPreviews[idx]
                    val matchDate = cutoffMs == 0L || item.dateMs >= cutoffMs
                    val matchQuery = q.isBlank() ||
                        item.cachedName.lowercase().contains(q) ||
                        item.number.lowercase().contains(q)
                    matchDate && matchQuery
                }
            }
            val allSelected = filteredCallIndices.isNotEmpty() && filteredCallIndices.all { it in selectedCalls }
            val countSub = if (callLogPreviews.isNotEmpty()) {
                val denom = totalCallCount.coerceAtLeast(callLogPreviews.size)
                val selDisplay = if (selectedCalls.size == callLogPreviews.size) denom else selectedCalls.size
                "$selDisplay/$denom selected"
            } else if (isLoadingPreviews) {
                "Loading call logs…"
            } else {
                "$totalCallCount Calls"
            }

            Scaffold(
                containerColor = cs.background,
                topBar = {
                    SwiftScreenTopBar(
                        title = if (isRestore) "RESTORE CALL LOGS" else "BACKUP CALL LOGS",
                        subtitle = countSub,
                        onBack = { mode = CallLogsSubMode.DASHBOARD },
                        trailing = {
                            if (filteredCallIndices.isNotEmpty()) {
                                Checkbox(
                                    checked = allSelected,
                                    onCheckedChange = { c ->
                                        val shown = filteredCallIndices.toSet()
                                        selectedCalls = if (c) selectedCalls + shown else selectedCalls - shown
                                    },
                                    colors = CheckboxDefaults.colors(
                                        checkedColor = cs.primary,
                                        checkmarkColor = cs.onPrimary
                                    )
                                )
                            }
                        }
                    )
                },
                floatingActionButton = {
                    ExtendedFloatingActionButton(
                        onClick = {
                            if (isRestore) {
                                val rec = selectedBackupForRestore
                                if (rec != null) {
                                    runWithPermissions(listOf("call_logs")) {
                                        mode = CallLogsSubMode.DASHBOARD
                                        onStartRestore(rec.ref, listOf("call_logs"), "")
                                    }
                                }
                            } else {
                                showLocationSheet = true
                            }
                        },
                        containerColor = cs.primaryContainer,
                        contentColor = cs.onPrimaryContainer,
                        shape = RoundedCornerShape(18.dp),
                        icon = {
                            Icon(
                                imageVector = if (isRestore) Icons.Rounded.History else Icons.Rounded.Call,
                                contentDescription = null
                            )
                        },
                        text = {
                            Text(
                                text = if (isRestore) "Restore" else "Backup options",
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    )
                }
            ) { pad ->
                if (isLoadingPreviews && callLogPreviews.isEmpty()) {
                    Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                        if (LocalIsM3Expressive.current) {
                            M3ExpressiveLoadingIndicator(size = 48.dp, contained = true)
                        } else {
                            CircularProgressIndicator(color = cs.primary)
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(pad),
                        contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item(key = "call_search_filter") {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = callQuery,
                                    onValueChange = { callQuery = it },
                                    placeholder = { Text("Search name or phone number…") },
                                    leadingIcon = { Icon(Icons.Rounded.Search, null, modifier = Modifier.size(18.dp)) },
                                    trailingIcon = if (callQuery.isNotEmpty()) {
                                        {
                                            IconButton(onClick = { callQuery = "" }) {
                                                Icon(Icons.Rounded.Close, "Clear search", modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    } else null,
                                    singleLine = true,
                                    shape = RoundedCornerShape(16.dp),
                                    modifier = Modifier.fillMaxWidth().testTag("calls_picker_search")
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(listOf(0 to "All dates", 7 to "7 days", 30 to "30 days", 365 to "1 year")) { (days, label) ->
                                        FilterChip(
                                            selected = callDateWindowDays == days,
                                            onClick = { callDateWindowDays = days },
                                            label = { Text(label) }
                                        )
                                    }
                                }
                            }
                        }
                        items(filteredCallIndices, key = { it }) { idx ->
                            val item = callLogPreviews[idx]
                            val checked = idx in selectedCalls
                            val (callIcon, callTint) = when (item.type) {
                                CallLog.Calls.OUTGOING_TYPE -> Icons.AutoMirrored.Rounded.CallMade to vault.cloudAccent
                                CallLog.Calls.MISSED_TYPE, CallLog.Calls.REJECTED_TYPE -> Icons.AutoMirrored.Rounded.CallMissed to cs.error
                                else -> Icons.AutoMirrored.Rounded.CallReceived to cs.primary
                            }
                            Surface(
                                onClick = {
                                    selectedCalls = if (checked) selectedCalls - idx else selectedCalls + idx
                                },
                                shape = RoundedCornerShape(18.dp),
                                color = if (checked) cs.secondaryContainer else cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(cs.primary.copy(alpha = 0.22f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Person,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = item.cachedName.ifBlank { item.number.ifBlank { "Unknown" } },
                                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = if (checked) cs.onSecondaryContainer else cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            Icon(
                                                imageVector = callIcon,
                                                contentDescription = null,
                                                tint = callTint,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        if (item.number.isNotBlank()) {
                                            Text(
                                                text = item.number,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (checked) cs.onSecondaryContainer.copy(alpha = 0.85f) else cs.onSurfaceVariant,
                                                maxLines = 1
                                            )
                                        }
                                        val d = formatShortDate(item.dateMs)
                                        if (d.isNotBlank()) {
                                            Text(
                                                text = d,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = cs.primary
                                            )
                                        }
                                    }
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = { c ->
                                            selectedCalls = if (c) selectedCalls + idx else selectedCalls - idx
                                        },
                                        colors = CheckboxDefaults.colors(
                                            checkedColor = cs.primary,
                                            checkmarkColor = cs.onPrimary
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showLocationSheet) {
        SwiftBackupLocationSheet(
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onConfirm = { destId, pass ->
                showLocationSheet = false
                mode = CallLogsSubMode.DASHBOARD
                onStartBackup(listOf("call_logs"), pass, destId, true, null)
            },
            onDismiss = { showLocationSheet = false }
        )
    }

    pendingDeleteSingle?.let { rec ->
        DestructiveConfirmDialog(
            title = "Delete backup?",
            message = "Permanently delete this call logs backup from device?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                pendingDeleteSingle = null
            },
            onDismiss = { pendingDeleteSingle = null }
        )
    }

    if (pendingDeleteAll) {
        DestructiveConfirmDialog(
            title = "Delete all call log backups?",
            message = "Permanently delete all ${backups.size} local call log backups?",
            confirmLabel = "Delete all",
            onConfirm = {
                backups.forEach { onDeleteBackup(it.ref) }
                pendingDeleteAll = false
            },
            onDismiss = { pendingDeleteAll = false }
        )
    }
}

/**
 * Swift Backup-matched Wallpapers Dashboard + Full-Screen Wallpaper Preview & Set Dialog.
 */
@Composable
internal fun SwiftWallpapersFlowScreen(
    backups: List<SpecialBackupRecord>,
    wallpaperPreview: Bitmap?,
    isRooted: Boolean,
    hasCloudConnected: Boolean,
    onOpenCloudSetup: () -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onStartBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit,
    onDeleteBackup: (String) -> Unit,
    onOpenWallpaperViewer: (Bitmap?) -> Unit = {}
) {
    val cs = MaterialTheme.colorScheme
    var inspectedBackup by remember { mutableStateOf<SpecialBackupRecord?>(null) }
    var showSetDialog by remember { mutableStateOf(false) }
    var showBackupSheet by remember { mutableStateOf(false) }
    var pickedUri by remember { mutableStateOf<Uri?>(null) }
    var pendingDelete by remember { mutableStateOf<SpecialBackupRecord?>(null) }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            pickedUri = uri
            showBackupSheet = true
        }
    }

    BackHandler(enabled = inspectedBackup != null) {
        inspectedBackup = null
    }

    if (inspectedBackup != null) {
        val rec = inspectedBackup!!
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (wallpaperPreview != null) {
                Image(
                    bitmap = wallpaperPreview.asImageBitmap(),
                    contentDescription = "Wallpaper backup preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                listOf(cs.primaryContainer, cs.background)
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wallpaper,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(64.dp)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = { inspectedBackup = null },
                    shape = CircleShape,
                    color = cs.surface.copy(alpha = 0.72f),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Close preview", tint = cs.onSurface)
                    }
                }
                Surface(
                    onClick = { pendingDelete = rec },
                    shape = CircleShape,
                    color = cs.errorContainer.copy(alpha = 0.85f),
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.DeleteOutline, "Delete wallpaper", tint = cs.onErrorContainer)
                    }
                }
            }

            FloatingActionButton(
                onClick = { showSetDialog = true },
                containerColor = cs.primary,
                contentColor = cs.onPrimary,
                shape = CircleShape,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(24.dp)
            ) {
                Icon(Icons.Rounded.Check, contentDescription = "Set wallpaper")
            }
        }

        if (showSetDialog) {
            val isM3Expressive = LocalIsM3Expressive.current
            AlertDialog(
                onDismissRequest = { showSetDialog = false },
                shape = RoundedCornerShape(28.dp),
                containerColor = if (isM3Expressive) cs.surfaceContainerHigh else cs.surfaceContainerLow,
                title = {
                    Text(
                        text = "Set wallpaper",
                        style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                        else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Home screen", "Lock screen", "Both").forEach { target ->
                            Surface(
                                onClick = {
                                    showSetDialog = false
                                    inspectedBackup = null
                                    onStartRestore(rec.ref, listOf("wallpaper"), "")
                                },
                                shape = RoundedCornerShape(14.dp),
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = target,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = cs.onSurface,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                                )
                            }
                        }
                    }
                },
                confirmButton = {},
                dismissButton = {
                    TextButton(onClick = { showSetDialog = false }) { Text("Cancel") }
                }
            )
        }
    } else {
        Scaffold(
            containerColor = cs.background,
            topBar = {
                SwiftScreenTopBar(
                    title = "Wallpapers backup",
                    onBack = onBack,
                    trailing = {
                        IconButton(
                            onClick = { onOpenWallpaperViewer(wallpaperPreview) },
                            modifier = Modifier.testTag("wallpaper_open_fullscreen_viewer")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Fullscreen,
                                contentDescription = "Open fullscreen wallpaper viewer",
                                tint = cs.onSurfaceVariant
                            )
                        }
                    }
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
                // Split Home | Lock Currently Applied Preview Card
                item {
                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(196.dp)
                                    .aspectRatio(0.68f)
                                    .clip(RoundedCornerShape(20.dp))
                                    .border(1.5.dp, cs.outlineVariant, RoundedCornerShape(20.dp))
                                    .background(cs.surfaceContainerHigh)
                            ) {
                                if (wallpaperPreview != null) {
                                    Image(
                                        bitmap = wallpaperPreview.asImageBitmap(),
                                        contentDescription = "Current wallpaper preview",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                Brush.linearGradient(
                                                    listOf(cs.primaryContainer, cs.surfaceContainerHighest)
                                                )
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Wallpaper,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(44.dp)
                                        )
                                    }
                                }
                                // Subtle center split divider
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.Center)
                                        .width(1.5.dp)
                                        .fillMaxHeight()
                                        .background(Color.White.copy(alpha = 0.45f))
                                )
                                Row(
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .fillMaxWidth()
                                        .padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceEvenly
                                ) {
                                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.5f)) {
                                        Text(
                                            text = "Home",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                    Surface(shape = CircleShape, color = Color.Black.copy(alpha = 0.5f)) {
                                        Text(
                                            text = "Lock",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }
                            }

                            Text(
                                text = "Currently applied",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = onRefresh,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.primaryContainer,
                                        contentColor = cs.onPrimaryContainer
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                ) {
                                    Icon(Icons.Rounded.Refresh, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Refresh", fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                                FilledTonalButton(
                                    onClick = {
                                        if (isRooted || wallpaperPreview != null) {
                                            pickedUri = null
                                            showBackupSheet = true
                                        } else {
                                            photoPicker.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            )
                                        }
                                    },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.primaryContainer,
                                        contentColor = cs.onPrimaryContainer
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                ) {
                                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Backup", fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                            }

                            if (!isRooted) {
                                TextButton(
                                    onClick = {
                                        photoPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    }
                                ) {
                                    Icon(Icons.Rounded.PhotoLibrary, null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Pick image from gallery")
                                }
                            }
                        }
                    }
                }

                // Device backups card with thumbnail + Manage
                item {
                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(
                                text = "Device backups (${backups.size})",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (backups.isEmpty()) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(Icons.Rounded.FolderOpen, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(28.dp))
                                    Text("No local backups on device", style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
                                }
                            } else {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    items(backups, key = { it.ref }) { rec ->
                                        Box(
                                            modifier = Modifier
                                                .size(width = 78.dp, height = 112.dp)
                                                .clip(RoundedCornerShape(14.dp))
                                                .background(cs.surfaceContainerHigh)
                                                .clickable { inspectedBackup = rec },
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (wallpaperPreview != null) {
                                                Image(
                                                    bitmap = wallpaperPreview.asImageBitmap(),
                                                    contentDescription = "Saved wallpaper",
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(Icons.Rounded.Wallpaper, null, tint = cs.primary, modifier = Modifier.size(28.dp))
                                            }
                                            Surface(
                                                color = Color.Black.copy(alpha = 0.55f),
                                                shape = RoundedCornerShape(topStart = 8.dp),
                                                modifier = Modifier.align(Alignment.BottomEnd)
                                            ) {
                                                Text(
                                                    text = RevFormatters.formatBytes(rec.sizeBytes),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color.White,
                                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider(color = cs.outlineVariant)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { inspectedBackup = backups.first() }
                                        .padding(vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Manage",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = cs.onSurface
                                    )
                                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = cs.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }

                item {
                    SwiftCloudBackupsCard(
                        hasCloudConnected = hasCloudConnected,
                        onOpenCloudSetup = onOpenCloudSetup
                    )
                }
            }
        }
    }

    if (showBackupSheet) {
        SwiftBackupLocationSheet(
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onConfirm = { destId, pass ->
                showBackupSheet = false
                onStartBackup(listOf("wallpaper"), pass, destId, true, pickedUri)
            },
            onDismiss = { showBackupSheet = false }
        )
    }

    pendingDelete?.let { rec ->
        DestructiveConfirmDialog(
            title = "Delete wallpaper backup?",
            message = "Permanently delete this wallpaper backup from device?",
            confirmLabel = "Delete",
            onConfirm = {
                onDeleteBackup(rec.ref)
                if (inspectedBackup?.ref == rec.ref) inspectedBackup = null
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null }
        )
    }
}

/**
 * Swift Backup-matched Wi-Fi Networks Backup & Restore Dashboard.
 */
@Composable
internal fun SwiftWifiFlowScreen(
    backups: List<SpecialBackupRecord>,
    wifiNetworks: List<WifiNetworkEntry>,
    isRooted: Boolean,
    hasCloudConnected: Boolean,
    wifiBatchNoticeDismissed: Boolean = false,
    onDismissWifiBatchNotice: () -> Unit = {},
    onOpenCloudSetup: () -> Unit,
    onBack: () -> Unit,
    onLoadWifiNetworks: () -> Unit,
    onStartBackup: (List<String>, String, String, Boolean, Uri?) -> Unit,
    onStartRestore: (String, List<String>, String) -> Unit,
    onDeleteBackup: (String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var showBackupSheet by remember { mutableStateOf(false) }
    var pendingDeleteAll by remember { mutableStateOf(false) }

    LaunchedEffect(isRooted) {
        if (isRooted) onLoadWifiNetworks()
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SwiftScreenTopBar(
                title = "WiFi networks backup",
                onBack = onBack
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
            if (!isRooted && !wifiBatchNoticeDismissed) {
                item(key = "wifi_batch_notice") {
                    WifiBatchRestoreNoticeCard(
                        onDismiss = onDismissWifiBatchNotice
                    )
                }
            }

            // WiFi networks on device card
            item {
                VaultCard(
                    containerColor = cs.surfaceContainer,
                    contentPadding = PaddingValues(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "WiFi networks on device (${wifiNetworks.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface,
                            textAlign = TextAlign.Center
                        )

                        if (!isRooted) {
                            Text(
                                text = "Root access is required on Android to read and restore saved Wi-Fi credentials.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        } else if (wifiNetworks.isNotEmpty()) {
                            LazyRow(
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) {
                                items(wifiNetworks, key = { it.ssid + "_" + it.security }) { net ->
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.width(68.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .background(cs.primary),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Wifi,
                                                contentDescription = net.ssid,
                                                tint = cs.onPrimary,
                                                modifier = Modifier.size(24.dp)
                                            )
                                        }
                                        Text(
                                            text = net.ssid.ifBlank { "Hidden" },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = cs.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                            }
                        } else {
                            Text(
                                text = "Tap Backup all to read saved Wi-Fi configs from system store.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }

                        FilledTonalButton(
                            onClick = { showBackupSheet = true },
                            enabled = isRooted,
                            shape = CircleShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = cs.primaryContainer,
                                contentColor = cs.onPrimaryContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                        ) {
                            Text("Backup all", fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Device backups card
            item {
                VaultCard(
                    containerColor = cs.surfaceContainer,
                    contentPadding = PaddingValues(18.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Device backups (${backups.size})",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        if (backups.isEmpty()) {
                            Icon(Icons.Rounded.FolderOpen, null, tint = cs.onSurfaceVariant, modifier = Modifier.size(28.dp))
                            Text(
                                text = "No local backups on device",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        } else {
                            val latest = backups.first()
                            Text(
                                text = "${formatDateTime(latest.createdAt)} · ${RevFormatters.formatBytes(latest.sizeBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                FilledTonalButton(
                                    onClick = { pendingDeleteAll = true },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.errorContainer,
                                        contentColor = cs.onErrorContainer
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                ) {
                                    Text("Delete all", fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                                FilledTonalButton(
                                    onClick = { onStartRestore(latest.ref, listOf("wifi"), "") },
                                    enabled = isRooted,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.primaryContainer,
                                        contentColor = cs.onPrimaryContainer
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(44.dp)
                                ) {
                                    Text("Restore all", fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }

            item {
                SwiftCloudBackupsCard(
                    hasCloudConnected = hasCloudConnected,
                    onOpenCloudSetup = onOpenCloudSetup
                )
            }
        }
    }

    if (showBackupSheet) {
        SwiftBackupLocationSheet(
            hasCloudConnected = hasCloudConnected,
            onOpenCloudSetup = onOpenCloudSetup,
            onConfirm = { destId, pass ->
                showBackupSheet = false
                onStartBackup(listOf("wifi"), pass, destId, true, null)
            },
            onDismiss = { showBackupSheet = false }
        )
    }

    if (pendingDeleteAll) {
        DestructiveConfirmDialog(
            title = "Delete all Wi-Fi backups?",
            message = "Permanently delete all ${backups.size} local Wi-Fi backups?",
            confirmLabel = "Delete all",
            onConfirm = {
                backups.forEach { onDeleteBackup(it.ref) }
                pendingDeleteAll = false
            },
            onDismiss = { pendingDeleteAll = false }
        )
    }
}
