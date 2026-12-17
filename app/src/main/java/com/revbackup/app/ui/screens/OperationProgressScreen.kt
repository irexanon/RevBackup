package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudUpload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.service.DefaultSmsRoleHelper
import com.revbackup.app.ui.components.ExpressiveShapeBadge
import com.revbackup.core.engine.FriendlyErrorTranslator
import com.revbackup.app.ui.components.VaultCard
import com.revbackup.app.ui.theme.CelebrationBurst
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.rememberRevHaptics
import com.revbackup.app.ui.theme.tabular
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.core.model.DiagnosticLogEntry
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.core.model.PersistedTaskError
import com.revbackup.core.api.RevFormatters

/**
 * Clean, calm Task Progress & Completion screen modelled directly after Swift Backup:
 * - Animated progress ring while running, scalloped checkmark (or clean error badge) when done
 * - Single uncluttered card with category, item name, and human status (never raw timing dumps)
 * - Top-right details icon reveals optional per-part details / activity log when requested
 * - Full-width bottom primary DONE button (or tonal red CANCEL while running)
 */
@Composable
fun OperationProgressScreen(
    ops: List<OperationProgress>,
    failedBatchCount: Int = 0,
    diagnosticLogs: List<DiagnosticLogEntry> = emptyList(),
    persistedErrors: List<PersistedTaskError> = emptyList(),
    onDismissPersistedError: (String) -> Unit = {},
    onClearPersistedErrors: () -> Unit = {},
    onCancel: (String) -> Unit,
    onCancelAll: () -> Unit,
    onRetryFailed: () -> Unit = {},
    onDone: () -> Unit,
    onOpenLogs: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val cs = MaterialTheme.colorScheme
    val haptics = rememberRevHaptics()
    val vault = LocalVaultColors.current
    BackHandler { onDone() }

    val activeOps = ops.filter { !it.done }
    val allDone = activeOps.isEmpty()
    val primaryOp = activeOps.firstOrNull() ?: ops.firstOrNull()
    val isRestoreOp = primaryOp?.type?.contains("restore", ignoreCase = true) == true
    val isVerifyOp = primaryOp?.type?.contains("verify", ignoreCase = true) == true

    val anyFailed = ops.any { it.done && !it.ok }
    val anyWarnings = !anyFailed && ops.any { op ->
        op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES ||
            op.partResults.any { it.status == PartOutcomeStatus.FAILED }
    }
    val allOk = ops.isNotEmpty() && !anyFailed && !anyWarnings

    var showDetailsDialog by remember { mutableStateOf(false) }
    var showLiveSLog by remember { mutableStateOf(false) }

    val smsRoleLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { _ -> }

    val screenTitle = when {
        isRestoreOp -> "Restore"
        isVerifyOp -> "Verify"
        else -> "Backup"
    }

    val categoryMeta = remember(primaryOp?.type, primaryOp?.title) {
        resolveCategoryMeta(primaryOp, vault)
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDone,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        tint = cs.onSurfaceVariant
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { showLiveSLog = !showLiveSLog },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("op_toggle_live_slog")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Terminal,
                            contentDescription = "Toggle live diagnostic console",
                            tint = if (showLiveSLog) cs.primary else cs.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { showDetailsDialog = true },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("operation_logs_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BugReport,
                            contentDescription = "Operation details & logs",
                            tint = cs.onSurfaceVariant
                        )
                    }
                }
            }
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!allDone) {
                    Button(
                        onClick = {
                            if (activeOps.size == 1) onCancel(activeOps.first().opid) else onCancelAll()
                        },
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.errorContainer,
                            contentColor = cs.onErrorContainer
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("operation_cancel_button")
                    ) {
                        Text(
                            text = "CANCEL",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                } else {
                    if (failedBatchCount > 0) {
                        FilledTonalButton(
                            onClick = onRetryFailed,
                            shape = CircleShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = cs.errorContainer,
                                contentColor = cs.onErrorContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("operation_retry_failed_button")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Retry failed ($failedBatchCount)",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                            )
                        }
                    }
                    Button(
                        onClick = onDone,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("operation_done_button")
                    ) {
                        Text(
                            text = "DONE",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                }
            }
        }
    ) { pad ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            // Hero Icon + Title (Exact Swift Backup centered calm aesthetic)
            item {
                Spacer(Modifier.height(4.dp))
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    if (!allDone) {
                        val infinite = rememberInfiniteTransition(label = "op_spin")
                        val startAngle by infinite.animateFloat(
                            initialValue = 0f,
                            targetValue = 360f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(durationMillis = 1200, easing = LinearEasing),
                                repeatMode = RepeatMode.Restart
                            ),
                            label = "op_arc_angle"
                        )
                        val ringColor = cs.primary
                        val trackColor = cs.surfaceContainerHighest
                        Box(
                            modifier = Modifier.size(64.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Canvas(modifier = Modifier.size(56.dp)) {
                                drawArc(
                                    color = trackColor,
                                    startAngle = 0f,
                                    sweepAngle = 360f,
                                    useCenter = false,
                                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                )
                                drawArc(
                                    color = ringColor,
                                    startAngle = startAngle,
                                    sweepAngle = 115f,
                                    useCenter = false,
                                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                )
                            }
                        }
                    } else {
                        val badgeScale = remember { Animatable(0.72f) }
                        LaunchedEffect(allDone, allOk, anyFailed) {
                            if (allDone) {
                                if (anyFailed) haptics.reject() else haptics.confirm()
                            }
                            badgeScale.snapTo(0.72f)
                            badgeScale.animateTo(
                                targetValue = 1f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMediumLow
                                )
                            )
                        }
                        val badgeBg = when {
                            anyFailed -> cs.error
                            anyWarnings -> vault.warning
                            else -> cs.primary
                        }
                        val badgeOn = when {
                            anyFailed -> cs.onError
                            anyWarnings -> cs.onPrimary
                            else -> cs.onPrimary
                        }
                        Box(
                            modifier = Modifier.size(96.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CelebrationBurst(
                                trigger = allDone && allOk && !anyFailed,
                                primaryColor = cs.primary,
                                secondaryColor = cs.tertiary,
                                tertiaryColor = vault.verified,
                                modifier = Modifier.fillMaxSize()
                            )
                            ExpressiveShapeBadge(
                                icon = when {
                                    anyFailed -> Icons.Rounded.ErrorOutline
                                    anyWarnings -> Icons.Rounded.WarningAmber
                                    else -> Icons.Rounded.Check
                                },
                                containerColor = badgeBg,
                                iconTint = badgeOn,
                                size = 64.dp,
                                iconSize = 30.dp,
                                lobes = if (anyFailed) 6 else 10,
                                modifier = Modifier.scale(badgeScale.value)
                            )
                        }
                    }

                    Text(
                        text = screenTitle,
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface,
                        textAlign = TextAlign.Center
                    )
                }
            }

            // Primary Swift-style Task Card
            if (primaryOp != null) {
                item {
                    val pct by animateIntAsState(
                        targetValue = primaryOp.percent.coerceIn(0, 100),
                        animationSpec = tween(durationMillis = 250),
                        label = "op_pct"
                    )
                    val displayName = resolveDisplayItemName(primaryOp)
                    val statusSubtitle = resolveHumanStatusLine(primaryOp, isRestoreOp)
                    val needsSmsDefault = primaryOp.done && !primaryOp.ok && (
                        primaryOp.errorCode.equals("ERR_SMS_DEFAULT_REQUIRED", ignoreCase = true) ||
                            primaryOp.errorMessage.contains("Default SMS", ignoreCase = true)
                        )

                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        contentPadding = PaddingValues(18.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            // Top uppercase label + optional percentage while running
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (!allDone) "${categoryMeta.label} · $pct%" else categoryMeta.label,
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold).tabular(),
                                    color = cs.onSurfaceVariant
                                )
                                if (primaryOp.of > 1) {
                                    Text(
                                        text = "${primaryOp.n.coerceAtMost(primaryOp.of)}/${primaryOp.of}",
                                        style = MaterialTheme.typography.labelMedium.tabular(),
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }

                            if (!allDone) {
                                LinearProgressIndicator(
                                    progress = { (pct / 100f).coerceIn(0.02f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(CircleShape),
                                    color = cs.primary,
                                    trackColor = cs.surfaceContainerHighest
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = displayName,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = statusSubtitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = when {
                                            primaryOp.done && !primaryOp.ok -> cs.error
                                            else -> cs.onSurfaceVariant
                                        }
                                    )
                                }
                                Spacer(Modifier.width(12.dp))
                                Box(
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(categoryMeta.tint.copy(alpha = 0.18f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = categoryMeta.icon,
                                        contentDescription = null,
                                        tint = categoryMeta.tint,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }

                            if (needsSmsDefault) {
                                FilledTonalButton(
                                    onClick = {
                                        DefaultSmsRoleHelper.createRequestRoleIntent(context)?.let { intent ->
                                            runCatching { smsRoleLauncher.launch(intent) }
                                        }
                                    },
                                    shape = CircleShape,
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = cs.primaryContainer,
                                        contentColor = cs.onPrimaryContainer
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 46.dp)
                                ) {
                                    Text("Change SMS app", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }

            // Secondary active/batch tasks (only if more than 1 task in the current run)
            if (ops.size > 1) {
                items(ops.drop(1), key = { it.opid }) { op ->
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = cs.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = resolveDisplayItemName(op),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = resolveHumanStatusLine(op, op.type.contains("restore", ignoreCase = true)),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (op.done && !op.ok) cs.error else cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (!op.done) {
                                Text(
                                    text = "${op.percent.coerceIn(0, 100)}%",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold).tabular(),
                                    color = cs.primary
                                )
                            } else {
                                Icon(
                                    imageVector = if (op.ok) Icons.Rounded.Check else Icons.Rounded.Close,
                                    contentDescription = null,
                                    tint = if (op.ok) cs.primary else cs.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (showLiveSLog) {
                item(key = "live_slog_panel") {
                    val recentLogs = remember(diagnosticLogs) { diagnosticLogs.takeLast(14).reversed() }
                    VaultCard(
                        containerColor = cs.surfaceContainerHigh,
                        contentPadding = PaddingValues(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("op_live_slog_card")
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "LIVE SLOG (${diagnosticLogs.size})",
                                    style = MaterialTheme.typography.labelMedium.tabular(),
                                    fontWeight = FontWeight.Bold,
                                    color = cs.primary
                                )
                                TextButton(onClick = onOpenLogs) {
                                    Text("Open full console")
                                }
                            }
                            if (recentLogs.isEmpty()) {
                                Text(
                                    text = "Waiting for diagnostic log events…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            } else {
                                recentLogs.forEach { entry ->
                                    Text(
                                        text = "[${entry.level.take(1)}/${entry.category}] ${entry.message}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = MonoFontFamily,
                                        color = if (entry.level.equals("ERROR", ignoreCase = true)) cs.error else cs.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Persisted TaskErrors are shown on the diagnostics screen; repeating them here duplicated every failure row.
            if (false && persistedErrors.isNotEmpty()) {
                item(key = "persisted_task_errors") {
                    VaultCard(
                        containerColor = cs.errorContainer.copy(alpha = 0.72f),
                        contentPadding = PaddingValues(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("op_task_errors_banner")
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = cs.onErrorContainer,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = "TaskErrors.txt (${persistedErrors.size})",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = cs.onErrorContainer
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    IconButton(
                                        onClick = {
                                            val dump = persistedErrors.joinToString("\n") { e ->
                                                "${e.timestampMs} [${e.opType}] ${e.item.ifBlank { e.opTitle }}: ${e.errorMessage}" +
                                                    if (e.summaryDetail.isNotBlank()) " (${e.summaryDetail})" else ""
                                            }
                                            clipboard.setText(AnnotatedString(dump))
                                        },
                                        modifier = Modifier.size(36.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.ContentCopy,
                                            contentDescription = "Copy task errors",
                                            tint = cs.onErrorContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    TextButton(onClick = onClearPersistedErrors) {
                                        Text("Clear", color = cs.onErrorContainer)
                                    }
                                }
                            }
                            persistedErrors.take(4).forEach { err ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "${err.item.ifBlank { err.opTitle }} · ${err.opType}",
                                            style = MaterialTheme.typography.labelMedium.tabular(),
                                            fontWeight = FontWeight.SemiBold,
                                            color = cs.onErrorContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = err.errorMessage.ifBlank { err.summaryDetail },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onErrorContainer.copy(alpha = 0.9f),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    IconButton(
                                        onClick = { onDismissPersistedError(err.id) },
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            Icons.Rounded.Close,
                                            contentDescription = "Dismiss error",
                                            tint = cs.onErrorContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDetailsDialog) {
        val partLines = primaryOp?.partResults.orEmpty()
        AlertDialog(
            onDismissRequest = { showDetailsDialog = false },
            containerColor = cs.surfaceContainerLow,
            title = {
                Text(
                    text = "Task details",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (primaryOp != null) {
                        Text(
                            text = primaryOp.title.ifBlank { screenTitle },
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface
                        )
                        if (primaryOp.summaryDetail.isNotBlank()) {
                            Text(
                                text = primaryOp.summaryDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        if (primaryOp.errorMessage.isNotBlank()) {
                            Text(
                                text = primaryOp.errorMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.error
                            )
                        }
                        if (partLines.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            partLines.forEach { part ->
                                val sizeStr = if (part.bytesProcessed > 0L) " · ${RevFormatters.formatBytes(part.bytesProcessed)}" else ""
                                val isUnavailSkip = part.status == PartOutcomeStatus.SKIPPED &&
                                    part.errorCode in com.revbackup.core.store.UnifiedBackupPart.ISSUE_SKIP_CODES
                                val statusStr = when {
                                    part.status == PartOutcomeStatus.SUCCESS -> "OK"
                                    isUnavailSkip -> "Unavailable"
                                    part.status == PartOutcomeStatus.SKIPPED -> "Skipped"
                                    else -> "Failed"
                                }
                                Text(
                                    text = "${part.partId.uppercase()}: $statusStr$sizeStr${if (part.errorMessage.isNotBlank()) " — ${part.errorMessage}" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = when {
                                        part.status == PartOutcomeStatus.FAILED -> cs.error
                                        isUnavailSkip -> vault.warning
                                        else -> cs.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDetailsDialog = false
                        onOpenLogs()
                    }
                ) {
                    Text("Full activity log")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDetailsDialog = false }) {
                    Text("Close")
                }
            }
        )
    }
}

private data class OpCategoryMeta(
    val label: String,
    val icon: ImageVector,
    val tint: androidx.compose.ui.graphics.Color
)

private fun resolveCategoryMeta(
    op: OperationProgress?,
    vault: com.revbackup.app.ui.theme.VaultExtendedColors
): OpCategoryMeta {
    val t = (op?.type.orEmpty() + " " + op?.title.orEmpty()).lowercase()
    return when {
        t.contains("sms") || t.contains("message") -> OpCategoryMeta("MESSAGES", Icons.Rounded.Sms, vault.tintMessages)
        t.contains("call") -> OpCategoryMeta("CALL LOGS", Icons.Rounded.Call, vault.tintContacts)
        t.contains("path") || t.contains("folder") -> OpCategoryMeta("FOLDERS", Icons.Rounded.Folder, vault.tintPaths)
        t.contains("wallpaper") -> OpCategoryMeta("WALLPAPERS", Icons.Rounded.Wallpaper, vault.tintWallpaper)
        t.contains("wifi") -> OpCategoryMeta("WIFI", Icons.Rounded.Wifi, vault.tintWifi)
        t.contains("cloud") || t.contains("upload") || t.contains("sync") -> OpCategoryMeta("CLOUD", Icons.Rounded.CloudUpload, vault.tintCloud)
        t.contains("special") || t.contains("phone") || t.contains("contact") -> OpCategoryMeta("PHONE DATA", Icons.Rounded.Storage, vault.tintContacts)
        else -> OpCategoryMeta("APPS", Icons.Rounded.Android, vault.tintApps)
    }
}

private fun resolveDisplayItemName(op: OperationProgress): String {
    val cleanTitle = op.title
        .removePrefix("Backup ")
        .removePrefix("Restore ")
        .removePrefix("Folder Backup")
        .trim()
    return when {
        op.item.isNotBlank() && !op.item.contains("/") && op.item.length <= 48 -> op.item
        cleanTitle.isNotBlank() -> cleanTitle
        op.title.isNotBlank() -> op.title
        else -> "Backup task"
    }
}

private fun resolveHumanStatusLine(op: OperationProgress, isRestore: Boolean): String {
    if (!op.done) {
        val p = op.phase.lowercase()
        return when {
            p.contains("stop") -> "Preparing app…"
            p.contains("scan") -> "Scanning…"
            p.contains("encrypt") -> "Encrypting…"
            p.contains("upload") -> "Uploading to cloud…"
            p.contains("download") -> "Downloading…"
            p.contains("install") -> "Installing…"
            p.contains("verify") -> "Verifying…"
            isRestore -> "Restoring…"
            else -> "Backing up…"
        }
    }
    if (!op.ok) {
        return FriendlyErrorTranslator.humanize(op.errorCode, op.errorMessage)
    }
    val hasWarn = op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES ||
        op.partResults.any { it.status == PartOutcomeStatus.FAILED }
    if (hasWarn) {
        val firstIssue = op.partResults.firstOrNull { it.status == PartOutcomeStatus.FAILED }
            ?: op.partResults.firstOrNull {
                it.status == PartOutcomeStatus.SKIPPED &&
                    (it.errorCode in com.revbackup.core.store.UnifiedBackupPart.ISSUE_SKIP_CODES || it.errorMessage.isNotBlank())
            }
        return firstIssue?.errorMessage?.ifBlank { "Completed with warnings" } ?: "Completed with warnings"
    }
    return "Done"
}
