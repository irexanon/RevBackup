package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.tabular


@Composable
fun BackupHealthScreen(
    report: BackupHealthReport?,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onActionFix: (String?) -> Unit,
    onCopyReport: () -> Unit = {},
    onShareReport: () -> Unit = {},
    onOpenStorageLocation: () -> Unit = {},
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var showGuidedFix by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Backup health check",
                subtitle = when {
                    isScanning -> "Verifying archives, permissions & coverage…"
                    report == null -> "Tap scan to inspect backup readiness"
                    report.issues.none { it.severity != HealthSeverity.OK } -> "All critical checks passed"
                    else -> "${report.issues.count { it.severity == HealthSeverity.CRITICAL }} critical · ${report.issues.count { it.severity == HealthSeverity.WARNING }} warnings"
                },
                onBack = onBack,
                actions = {
                    FilledTonalIconButton(
                        onClick = onRescan,
                        enabled = !isScanning,
                        modifier = Modifier
                            .size(44.dp)
                            .testTag("health_screen_rescan_btn")
                    ) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Re-scan backup health")
                    }
                }
            )
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .testTag("settings_health_screen"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = navBottom + 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (isScanning) {
                item {
                    VaultCard(contentPadding = PaddingValues(24.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (isExpressive) {
                                M3ExpressiveLoadingIndicator(contained = true, size = 56.dp)
                            } else {
                                CircularProgressIndicator(strokeWidth = 3.dp)
                            }
                            Text(
                                text = "Scanning manifests, storage & permissions…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            } else if (report == null) {
                item {
                    VaultCard(contentPadding = PaddingValues(20.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (isExpressive) {
                                M3ExpressiveShapeBadge(
                                    icon = Icons.Rounded.HealthAndSafety,
                                    shapeKind = M3ShapeKind.COOKIE_9_SIDED,
                                    containerColor = cs.primaryContainer,
                                    iconTint = cs.onPrimaryContainer,
                                    size = 64.dp,
                                    iconSize = 30.dp
                                )
                            } else {
                                ExpressiveIconBadge(
                                    icon = Icons.Rounded.HealthAndSafety,
                                    shape = ExpressiveBadgeShape.SCALLOP_8,
                                    containerColor = cs.primaryContainer,
                                    iconTint = cs.onPrimaryContainer,
                                    size = 56.dp,
                                    iconSize = 28.dp
                                )
                            }
                            Text(
                                text = "Ready to inspect your vault",
                                style = if (isExpressive) MaterialTheme.emphasizedTypography.titleMedium else MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            if (isExpressive) {
                                M3ExpressiveButton(
                                    text = "Run health check",
                                    onClick = onRescan,
                                    icon = Icons.Rounded.HealthAndSafety,
                                    size = M3ButtonSize.DEFAULT
                                )
                            } else {
                                Button(
                                    onClick = onRescan,
                                    shape = CircleShape,
                                    modifier = Modifier.height(48.dp)
                                ) {
                                    Text("Run health check", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            } else {
                item {
                    VaultCard(contentPadding = PaddingValues(if (isExpressive) 20.dp else 18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Health score: ${report.score}/100",
                                    style = (if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge).tabular(),
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "${report.verifiedSnapshots} verified · ${report.missingAppsCount} unbacked · ${report.updatedAppsCount} updated",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            if (isExpressive) {
                                val scoreTone = when {
                                    report.score >= 85 -> vault.verified
                                    report.score >= 60 -> vault.warning
                                    else -> cs.error
                                }
                                Box(
                                    modifier = Modifier.size(64.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    M3ExpressiveWavyCircularProgress(
                                        progress = (report.score / 100f).coerceIn(0.05f, 1f),
                                        size = 64.dp,
                                        color = scoreTone,
                                        trackColor = cs.surfaceContainerHighest,
                                        strokeWidth = 4.dp,
                                        amplitude = 1.6.dp,
                                        wavelength = 14.dp
                                    )
                                    Text(
                                        text = "${report.score}",
                                        style = MaterialTheme.emphasizedTypography.titleMedium.tabular(),
                                        color = scoreTone
                                    )
                                }
                            } else {
                                StatusPill(
                                    text = when {
                                        report.score >= 85 -> "Healthy"
                                        report.score >= 60 -> "Needs attention"
                                        else -> "Action required"
                                    },
                                    color = when {
                                        report.score >= 85 -> vault.onVerifiedContainer
                                        report.score >= 60 -> vault.onWarningContainer
                                        else -> vault.onDangerContainer
                                    },
                                    containerColor = when {
                                        report.score >= 85 -> vault.verifiedContainer
                                        report.score >= 60 -> vault.warningContainer
                                        else -> vault.dangerContainer
                                    }
                                )
                            }
                        }
                        if (report.issues.any { it.severity != HealthSeverity.OK }) {
                            Spacer(Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (isExpressive) {
                                    M3ExpressiveButton(
                                        text = "Guided recovery",
                                        onClick = { showGuidedFix = true },
                                        icon = Icons.Rounded.BuildCircle,
                                        size = M3ButtonSize.DEFAULT,
                                        containerColor = cs.secondaryContainer,
                                        contentColor = cs.onSecondaryContainer,
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("health_guided_recovery_button")
                                    )
                                } else {
                                    FilledTonalButton(
                                        onClick = { showGuidedFix = true },
                                        shape = RoundedCornerShape(14.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp)
                                            .testTag("health_guided_recovery_button")
                                    ) {
                                        Icon(Icons.Rounded.BuildCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Guided recovery", maxLines = 1)
                                    }
                                }
                                OutlinedButton(
                                    onClick = onShareReport,
                                    shape = if (isExpressive) CircleShape else RoundedCornerShape(14.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("health_share_report_button")
                                ) {
                                    Icon(Icons.Rounded.Share, contentDescription = "Share health report", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

                items(report.issues, key = { it.id }) { issue ->
                    val (badgeBg, badgeInk, badgeIcon) = when (issue.severity) {
                        HealthSeverity.CRITICAL -> Triple(vault.dangerContainer, vault.onDangerContainer, Icons.Rounded.ErrorOutline)
                        HealthSeverity.WARNING -> Triple(vault.warningContainer, vault.onWarningContainer, Icons.Rounded.WarningAmber)
                        HealthSeverity.OK -> Triple(vault.verifiedContainer, vault.onVerifiedContainer, Icons.Rounded.CheckCircleOutline)
                    }
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = cs.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(badgeBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(badgeIcon, contentDescription = null, tint = badgeInk, modifier = Modifier.size(20.dp))
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = issue.title,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = issue.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                            if (issue.actionLabel.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    SwiftTonalPillButton(
                                        text = issue.actionLabel,
                                        onClick = { onActionFix(issue.actionKey) }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showGuidedFix && report != null) {
        BackupScanGuidedFixSheet(
            report = report,
            onOpenStorageLocation = onOpenStorageLocation,
            onCopyReport = onCopyReport,
            onShareReport = onShareReport,
            onDismiss = { showGuidedFix = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthScanModalSheet(
    report: BackupHealthReport?,
    isScanning: Boolean,
    onRescan: () -> Unit,
    onActionFix: (String?) -> Unit,
    onCopyReport: () -> Unit = {},
    onShareReport: () -> Unit = {},
    onOpenStorageLocation: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    var showGuidedFix by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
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
                    ExpressiveIconBadge(
                        icon = Icons.Rounded.HealthAndSafety,
                        shape = ExpressiveBadgeShape.SCALLOP_8,
                        containerColor = cs.primaryContainer,
                        iconTint = cs.onPrimaryContainer,
                        size = 46.dp,
                        iconSize = 22.dp
                    )
                    Column {
                        Text(
                            text = "Backup Health Check",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = cs.onSurface
                        )
                        Text(
                            text = when {
                                isScanning -> "Verifying archives, permissions & coverage…"
                                report == null -> "Tap scan to inspect backup readiness"
                                report.issues.none { it.severity != HealthSeverity.OK } -> "All critical checks passed"
                                else -> "${report.issues.count { it.severity == HealthSeverity.CRITICAL }} critical · ${report.issues.count { it.severity == HealthSeverity.WARNING }} warnings"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
                IconButton(
                    onClick = onRescan,
                    enabled = !isScanning,
                    modifier = Modifier.testTag("health_scan_refresh_button")
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Rescan backup health")
                }
            }

            if (isScanning) {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (isExpressive) {
                            M3ExpressiveLoadingIndicator(contained = true, size = 48.dp)
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(32.dp), strokeWidth = 3.dp)
                        }
                        Text(
                            text = "Checking SHA-256 digests, system flags & app coverage…",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            } else if (report != null) {
                // Summary metrics card
                val isHealthy = report.corruptedSnapshots == 0 && report.issues.none { it.severity == HealthSeverity.CRITICAL }
                val checkedTotal = report.verifiedSnapshots + report.corruptedSnapshots
                val uncoveredTotal = report.missingAppsCount + report.updatedAppsCount
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = if (isHealthy) vault.verifiedContainer else vault.warningContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "Score: ${report.score}% · $checkedTotal archive(s) checked",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                color = if (isHealthy) vault.onVerifiedContainer else vault.onWarningContainer
                            )
                            Text(
                                text = "${report.verifiedSnapshots} valid · ${report.corruptedSnapshots} failed · $uncoveredTotal uncovered apps",
                                style = MaterialTheme.typography.bodySmall,
                                color = (if (isHealthy) vault.onVerifiedContainer else vault.onWarningContainer).copy(alpha = 0.85f)
                            )
                        }
                        StatusPill(
                            text = if (isHealthy) "Healthy" else "Needs attention",
                            color = if (isHealthy) vault.onVerifiedContainer else vault.onWarningContainer,
                            containerColor = cs.surfaceContainerHigh
                        )
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(report.issues, key = { it.id }) { issue ->
                        val (badgeBg, badgeInk, badgeIcon) = when (issue.severity) {
                            HealthSeverity.CRITICAL -> Triple(vault.dangerContainer, vault.danger, Icons.Rounded.ErrorOutline)
                            HealthSeverity.WARNING -> Triple(vault.warningContainer, vault.onWarningContainer, Icons.Rounded.WarningAmber)
                            HealthSeverity.OK -> Triple(vault.verifiedContainer, vault.onVerifiedContainer, Icons.Rounded.CheckCircleOutline)
                        }
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(badgeBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(badgeIcon, contentDescription = null, tint = badgeInk, modifier = Modifier.size(20.dp))
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = issue.title,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = issue.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                if (issue.actionLabel.isNotBlank()) {
                                    SwiftTonalPillButton(
                                        text = issue.actionLabel,
                                        onClick = { onActionFix(issue.actionKey) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (report != null && report.issues.any { it.severity != HealthSeverity.OK }) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { showGuidedFix = true },
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("health_sheet_guided_recovery_button")
                    ) {
                        Icon(Icons.Rounded.BuildCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Guided recovery")
                    }
                    OutlinedButton(
                        onClick = onShareReport,
                        shape = CircleShape,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = "Share diagnostic report", modifier = Modifier.size(18.dp))
                    }
                }
            }

            if (isExpressive) {
                M3ExpressiveButton(
                    text = "Done",
                    onClick = onDismiss,
                    size = M3ButtonSize.DEFAULT,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Button(
                    onClick = onDismiss,
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text("Done", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showGuidedFix && report != null) {
        BackupScanGuidedFixSheet(
            report = report,
            onOpenStorageLocation = {
                showGuidedFix = false
                onDismiss()
                onOpenStorageLocation()
            },
            onCopyReport = onCopyReport,
            onShareReport = onShareReport,
            onDismiss = { showGuidedFix = false }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagePreviewBottomSheet(
    messages: List<MessagePreviewItem>,
    isLoading: Boolean,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Recent SMS & MMS (${messages.size})",
                style = (if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge).copy(fontWeight = FontWeight.Bold)
            )
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isExpressive) {
                            M3ExpressiveLoadingIndicator(contained = true, size = 52.dp)
                        } else {
                            CircularProgressIndicator()
                        }
                    }
                }
                messages.isEmpty() -> {
                    EmptyVaultState(
                        icon = Icons.Rounded.Sms,
                        title = "No messages loaded",
                        subtitle = "Grant SMS permission when prompted to preview texts before backing up."
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(messages, key = { "${it.dateMs}:${it.address}:${it.body.hashCode()}" }) { msg ->
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = msg.address,
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        StatusPill(
                                            text = if (msg.isSent) "Sent" else "Received",
                                            color = if (!msg.isSent) cs.onPrimaryContainer else cs.onSecondaryContainer,
                                            containerColor = if (!msg.isSent) cs.primaryContainer else cs.secondaryContainer
                                        )
                                    }
                                    Text(
                                        text = msg.body,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = formatFriendlyTimestamp(msg.dateMs.toString()),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant.copy(alpha = 0.92f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Button(
                onClick = onDismiss,
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text("Close", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallLogPreviewBottomSheet(
    calls: List<CallLogPreviewItem>,
    isLoading: Boolean,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Recent Call Logs (${calls.size})",
                style = (if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge).copy(fontWeight = FontWeight.Bold)
            )
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isExpressive) {
                            M3ExpressiveLoadingIndicator(contained = true, size = 52.dp)
                        } else {
                            CircularProgressIndicator()
                        }
                    }
                }
                calls.isEmpty() -> {
                    EmptyVaultState(
                        icon = Icons.Rounded.Call,
                        title = "No call history loaded",
                        subtitle = "Grant Call Log permission when prompted to preview call entries."
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(calls, key = { "${it.dateMs}:${it.number}:${it.type}" }) { call ->
                            val (typeLabel, iconVec, tint) = when (call.type) {
                                1 -> Triple("Incoming", Icons.AutoMirrored.Rounded.CallReceived, vault.verified)
                                2 -> Triple("Outgoing", Icons.AutoMirrored.Rounded.CallMade, cs.primary)
                                3 -> Triple("Missed", Icons.AutoMirrored.Rounded.CallMissed, vault.danger)
                                else -> Triple("Call", Icons.Rounded.Call, cs.onSurfaceVariant)
                            }
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(tint.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(iconVec, contentDescription = typeLabel, tint = tint, modifier = Modifier.size(20.dp))
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = call.cachedName.ifBlank { call.number },
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${call.number} · $typeLabel · ${call.durationSec}s · ${formatFriendlyTimestamp(call.dateMs.toString())}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Button(
                onClick = onDismiss,
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text("Close", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WifiNetworksModalSheet(
    networks: List<WifiNetworkEntry>,
    isLoading: Boolean,
    isRooted: Boolean,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val clipboard = LocalClipboardManager.current
    var revealedSsids by remember { mutableStateOf(emptySet<String>()) }
    var copiedSsid by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else ({ BottomSheetDefaults.DragHandle() })
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Saved Wi-Fi Networks (${networks.size})",
                style = (if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge).copy(fontWeight = FontWeight.Bold)
            )
            if (copiedSsid != null) {
                Text(
                    text = "Password for '$copiedSsid' copied to clipboard",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.primary
                )
            }
            when {
                isLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isExpressive) {
                            M3ExpressiveLoadingIndicator(contained = true, size = 52.dp)
                        } else {
                            CircularProgressIndicator()
                        }
                    }
                }
                !isRooted -> {
                    EmptyVaultState(
                        icon = Icons.Rounded.WifiLock,
                        title = "Root access required",
                        subtitle = "Android restricts reading saved Wi-Fi passwords unless root access is enabled."
                    )
                }
                networks.isEmpty() -> {
                    EmptyVaultState(
                        icon = Icons.Rounded.WifiOff,
                        title = "No saved Wi-Fi configs found",
                        subtitle = "No networks found in WifiConfigStore.xml."
                    )
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(networks, key = { "${it.ssid}:${it.security}" }) { net ->
                            val revealed = revealedSsids.contains(net.ssid)
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainer,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(cs.primaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = if (net.preSharedKey.isBlank()) Icons.Rounded.Wifi else Icons.Rounded.WifiLock,
                                            contentDescription = null,
                                            tint = cs.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = net.ssid,
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false)
                                            )
                                            StatusPill(
                                                text = net.security.ifBlank { "WPA" },
                                                color = cs.onSecondaryContainer,
                                                containerColor = cs.secondaryContainer
                                            )
                                        }
                                        val passText = when {
                                            net.isEnterprise && net.preSharedKey.isBlank() ->
                                                "Enterprise EAP${if (net.identity.isNotBlank()) " · ${net.identity}" else ""}"
                                            net.preSharedKey.isBlank() -> "Open network / no PSK"
                                            revealed -> net.preSharedKey
                                            else -> "•".repeat(net.preSharedKey.length.coerceIn(6, 14))
                                        }
                                        Text(
                                            text = passText,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontFamily = MonoFontFamily,
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.clickable(enabled = net.preSharedKey.isNotBlank()) {
                                                revealedSsids = if (revealed) revealedSsids - net.ssid else revealedSsids + net.ssid
                                            }
                                        )
                                        if (net.isEnterprise) {
                                            val meta = buildList {
                                                if (net.phase2Method.isNotBlank()) add("Phase2: ${net.phase2Method}")
                                                if (net.domainSuffixMatch.isNotBlank()) add("Domain: ${net.domainSuffixMatch}")
                                                if (net.caCertAlias.isNotBlank()) add("CA: ${net.caCertAlias}")
                                            }
                                            if (meta.isNotEmpty()) {
                                                Text(
                                                    text = meta.joinToString(" · "),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onSurfaceVariant,
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                    if (net.preSharedKey.isNotBlank()) {
                                        IconButton(
                                            onClick = {
                                                revealedSsids = if (revealed) revealedSsids - net.ssid else revealedSsids + net.ssid
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                imageVector = if (revealed) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                                contentDescription = if (revealed) "Hide password" else "Show password",
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        IconButton(
                                            onClick = {
                                                clipboard.setText(AnnotatedString(net.preSharedKey))
                                                copiedSsid = net.ssid
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.ContentCopy,
                                                contentDescription = "Copy Wi-Fi password",
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Button(
                onClick = onDismiss,
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text("Close", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
