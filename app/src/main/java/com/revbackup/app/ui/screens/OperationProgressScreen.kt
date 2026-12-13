package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.engine.FriendlyErrorTranslator
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.OperationRunStatus
import com.revbackup.core.model.PartOutcome
import com.revbackup.core.model.PartOutcomeStatus
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors

@Composable
fun OperationProgressScreen(
    ops: List<OperationProgress>,
    failedBatchCount: Int = 0,
    onCancel: (String) -> Unit,
    onCancelAll: () -> Unit = {},
    onRetryFailed: () -> Unit = {},
    onDone: () -> Unit,
    onOpenLogs: () -> Unit
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val runningCount = ops.count { !it.done }
    val primaryOp = ops.firstOrNull { !it.done } ?: ops.firstOrNull()
    val allDone = ops.isEmpty() || ops.all { it.done }
    val anyFailed = ops.any { !it.ok || it.runStatus == OperationRunStatus.FAILED }
    val anyWarnings = ops.any {
        it.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES ||
            it.partResults.any { p -> p.status == PartOutcomeStatus.FAILED }
    }
    val allOk = !anyFailed && !anyWarnings

    LaunchedEffect(allDone, allOk) {
        if (allDone && ops.isNotEmpty()) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    BackHandler {
        onDone()
    }

    val isRestoreOp = primaryOp?.type?.contains("restore", ignoreCase = true) == true
    val isVerifyOp = primaryOp?.type?.contains("verify", ignoreCase = true) == true
    val isImportOp = primaryOp?.type?.contains("import", ignoreCase = true) == true

    val activePillText = when {
        isRestoreOp -> "Restoring"
        isVerifyOp -> "Verifying"
        isImportOp -> "Importing"
        else -> "Backing up"
    }

    Scaffold(
        containerColor = cs.background,
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!allDone && primaryOp != null) {
                    ConnectedSplitButtons(
                        leftText = if (runningCount > 1) "Cancel all ($runningCount)" else "Cancel",
                        leftIcon = Icons.Rounded.Close,
                        onLeftClick = {
                            if (runningCount > 1) onCancelAll() else onCancel(primaryOp.opid)
                        },
                        rightText = "Minimize",
                        rightIcon = Icons.Rounded.KeyboardArrowDown,
                        onRightClick = onDone,
                        leftContainer = cs.errorContainer,
                        leftContent = cs.onErrorContainer,
                        rightContainer = cs.surfaceContainerHigh,
                        rightContent = cs.onSurface,
                        leftTag = "operation_cancel_button",
                        rightTag = "operation_minimize_button",
                        leftWeight = 1f,
                        rightWeight = 1f,
                        buttonHeight = 50.dp
                    )
                } else {
                    if (!allOk && failedBatchCount > 0) {
                        Button(
                            onClick = onRetryFailed,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.errorContainer,
                                contentColor = cs.onErrorContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("operation_retry_failed_button")
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Retry failed ($failedBatchCount)",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold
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
                            .height(50.dp)
                            .testTag("operation_done_button")
                    ) {
                        Text(
                            text = "Done",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Button(
                        onClick = onOpenLogs,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.surfaceContainerHigh,
                            contentColor = cs.onSurface
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("operation_logs_button")
                    ) {
                        Text(
                            text = "View activity log",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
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
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            if (!allDone && primaryOp != null) {
                // Live Progress Header
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularIconButton(
                            icon = Icons.Rounded.KeyboardArrowDown,
                            contentDescription = "Minimize progress",
                            onClick = onDone
                        )
                        Surface(
                            shape = CircleShape,
                            color = if (isRestoreOp) cs.secondaryContainer else cs.primaryContainer
                        ) {
                            Text(
                                text = activePillText,
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = if (isRestoreOp) cs.onSecondaryContainer else cs.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                            )
                        }
                        CircularIconButton(
                            icon = Icons.AutoMirrored.Rounded.ReceiptLong,
                            contentDescription = "Open activity log",
                            onClick = onOpenLogs
                        )
                    }
                }

                // Expressive Atmospheric Progress Hero (.hero-glow / .rest-glow)
                item {
                    val frac = (primaryOp.percent.coerceIn(0, 100)) / 100f
                    val heroAccent = if (isRestoreOp) cs.secondary else cs.primary
                    val heroContainer = if (isRestoreOp) cs.secondaryContainer else cs.primaryContainer
                    val heroInk = if (isRestoreOp) cs.onSecondaryContainer else cs.onPrimaryContainer
                    val heroOnAccent = if (isRestoreOp) cs.onSecondary else cs.onPrimary
                    val heroBrush = remember(heroAccent, heroContainer, cs.surfaceContainerLowest) {
                        expressiveHeroBrush(heroAccent, heroContainer, cs.surfaceContainerLowest)
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(28.dp))
                            .background(heroBrush)
                    ) {
                        Column(
                            modifier = Modifier.padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(18.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.Bottom
                            ) {
                                Column {
                                    val animatedPct by animateIntAsState(
                                        targetValue = primaryOp.percent.coerceIn(0, 100),
                                        animationSpec = tween(durationMillis = 320),
                                        label = "op_percent_roll"
                                    )
                                    Text(
                                        text = "Overall progress",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = heroInk.copy(alpha = 0.82f)
                                    )
                                    Text(
                                        text = "$animatedPct%",
                                        style = MaterialTheme.typography.displayLarge.copy(fontWeight = FontWeight.Bold),
                                        color = heroInk
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    val countText = if (primaryOp.of > 0) {
                                        "${primaryOp.n} of ${primaryOp.of} items"
                                    } else {
                                        primaryOp.phase.replaceFirstChar { it.uppercase() }
                                    }
                                    Text(
                                        text = countText,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = heroInk
                                    )
                                    val etaText = buildString {
                                        if (primaryOp.eta.isNotBlank()) append("ETA ${primaryOp.eta}")
                                        else if (primaryOp.rate.isNotBlank()) append(primaryOp.rate)
                                        else if (primaryOp.of > 0) append(primaryOp.phase.replaceFirstChar { it.uppercase() })
                                        else append(primaryOp.item.ifBlank { "Working…" })
                                    }
                                    Text(
                                        text = etaText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = heroInk.copy(alpha = 0.82f)
                                    )
                                }
                            }

                            WavyProgressBar(
                                progress = frac.coerceAtLeast(0.04f),
                                waveColor = heroAccent,
                                trackColor = cs.surfaceContainerHighest,
                                animated = true
                            )

                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    ExpressiveIconBadge(
                                        icon = if (isRestoreOp) Icons.Rounded.Download else Icons.Rounded.Upload,
                                        shape = ExpressiveBadgeShape.SQUIRCLE,
                                        containerColor = heroAccent,
                                        iconTint = heroOnAccent,
                                        size = 40.dp,
                                        iconSize = 20.dp
                                    )
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = primaryOp.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = heroInk,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        val subtitle = buildString {
                                            append(primaryOp.phase.replaceFirstChar { it.uppercase() })
                                            if (primaryOp.item.isNotBlank()) append(" · ${primaryOp.item}")
                                            if (primaryOp.cur.isNotBlank()) append(" · ${primaryOp.cur}")
                                        }
                                        Text(
                                            text = subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = heroInk.copy(alpha = 0.82f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Connected M3E Backup / Restore Queue (matching live_backup_progress/code.html)
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(
                            text = if (isRestoreOp) "Restore queue" else "Backup queue",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                        ops.forEachIndexed { idx, op ->
                            val isCurrent = !op.done && op.opid == primaryOp.opid
                            val rowBg = if (isCurrent) cs.primaryContainer else cs.surfaceContainerHigh
                            val opPartial = op.done && op.ok && op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES
                            val (icon, iconBg, iconTint) = when {
                                opPartial -> Triple(Icons.Rounded.WarningAmber, vault.warningContainer, vault.onWarningContainer)
                                op.done && op.ok -> Triple(Icons.Rounded.Check, vault.verifiedContainer, vault.onVerifiedContainer)
                                op.done -> Triple(Icons.Rounded.Close, vault.dangerContainer, vault.onDangerContainer)
                                isCurrent -> Triple(Icons.Rounded.Sync, cs.primary, cs.onPrimary)
                                else -> Triple(Icons.Rounded.Schedule, cs.surfaceContainerHighest, cs.onSurfaceVariant)
                            }
                            val statusText = when {
                                opPartial -> "Issues"
                                op.done && op.ok -> "Done"
                                op.done -> "Failed"
                                isCurrent -> "Running"
                                else -> "Queued"
                            }
                            val statusCol = when {
                                opPartial -> vault.warning
                                op.done && op.ok -> vault.verified
                                op.done -> vault.danger
                                isCurrent -> cs.primary
                                else -> cs.onSurfaceVariant
                            }
                            ConnectedGroupItem(
                                title = if (isCurrent && op.of > 0) "${op.title} (${op.n}/${op.of})" else op.title,
                                subtitle = op.phase.replaceFirstChar { it.uppercase() },
                                icon = icon,
                                iconBg = iconBg,
                                iconTint = iconTint,
                                position = groupPositionFor(idx, ops.size),
                                containerColor = rowBg,
                                trailing = {
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = statusCol
                                    )
                                }
                            )
                        }
                    }
                }
            } else {
                // Completed Summary View (backup_complete_summary/code.html — 64dp Scallop Hero + Connected Group)
                item {
                    Spacer(Modifier.height(8.dp))
                    val heroContainer = when {
                        anyFailed -> vault.dangerContainer
                        anyWarnings -> vault.warningContainer
                        else -> vault.verifiedContainer
                    }
                    val heroOnContainer = when {
                        anyFailed -> vault.onDangerContainer
                        anyWarnings -> vault.onWarningContainer
                        else -> vault.onVerifiedContainer
                    }
                    val badgeBg = when {
                        anyFailed -> vault.danger
                        anyWarnings -> vault.warning
                        else -> vault.verified
                    }
                    val badgeOn = when {
                        anyFailed -> vault.onDanger
                        anyWarnings -> vault.onWarningContainer
                        else -> vault.onVerified
                    }
                    val headline = when {
                        anyFailed -> if (isRestoreOp) "Restore failed" else "Backup failed"
                        anyWarnings -> "Completed with issues"
                        isRestoreOp -> "Restore complete"
                        isVerifyOp -> "Verification complete"
                        else -> "Backup complete"
                    }
                    val failedPartCount = ops.sumOf { op ->
                        op.partResults.count { it.status == PartOutcomeStatus.FAILED }
                    }
                    val totalFails = ops.sumOf { it.fails.values.sum() } + failedPartCount
                    val failedOp = ops.firstOrNull { !it.ok }
                    val firstWarnPart = ops.flatMap { it.partResults }
                        .firstOrNull { it.status == PartOutcomeStatus.FAILED }
                    val summaryLine = primaryOp?.summaryDetail?.ifBlank { null }
                        ?: when {
                            anyFailed -> FriendlyErrorTranslator.humanize(
                                failedOp?.errorCode.orEmpty(),
                                failedOp?.errorMessage.orEmpty()
                            )
                            anyWarnings -> firstWarnPart?.errorMessage?.ifBlank {
                                "$failedPartCount part(s) reported warnings; remaining parts completed."
                            } ?: "Some parts completed with warnings."
                            else -> "${ops.size.coerceAtLeast(1)} task(s) finished safely"
                        }
                    val nextStepTip = if (!allOk && failedOp != null) {
                        FriendlyErrorTranslator.nextStepHint(failedOp.errorCode, failedOp.errorMessage)
                    } else null

                    val completeBrush = remember(badgeBg, heroContainer, cs.surfaceContainerLowest) {
                        expressiveHeroBrush(badgeBg, heroContainer, cs.surfaceContainerLowest)
                    }

                    val badgeScale = remember { Animatable(0.76f) }
                    LaunchedEffect(allDone, allOk) {
                        badgeScale.snapTo(0.76f)
                        badgeScale.animateTo(
                            targetValue = 1f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        )
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(28.dp))
                            .background(completeBrush)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ExpressiveShapeBadge(
                                icon = when {
                                    anyFailed -> Icons.Rounded.ErrorOutline
                                    anyWarnings -> Icons.Rounded.WarningAmber
                                    else -> Icons.Rounded.Check
                                },
                                containerColor = badgeBg,
                                iconTint = badgeOn,
                                size = 70.dp,
                                iconSize = 32.dp,
                                lobes = 8,
                                modifier = Modifier.scale(badgeScale.value)
                            )
                            Text(
                                text = headline,
                                style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold),
                                color = heroOnContainer,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = summaryLine,
                                style = MaterialTheme.typography.bodyMedium,
                                color = heroOnContainer.copy(alpha = 0.90f),
                                textAlign = TextAlign.Center
                            )
                            if (!nextStepTip.isNullOrBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = cs.surfaceContainerHigh,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Lightbulb,
                                            contentDescription = null,
                                            tint = heroOnContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Text(
                                            text = nextStepTip,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = heroOnContainer
                                        )
                                    }
                                }
                            }
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = cs.surfaceContainerHigh
                                ) {
                                    Text(
                                        text = "${ops.count { it.ok }}/${ops.size.coerceAtLeast(1)} succeeded",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = heroOnContainer,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                    )
                                }
                                if (totalFails > 0) {
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = "$totalFails warning(s)",
                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = heroOnContainer,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (ops.isNotEmpty()) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text(
                                text = if (isRestoreOp) "What was restored" else "What was saved",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                            )
                            ops.forEachIndexed { idx, op ->
                                val opFailed = !op.ok || op.runStatus == OperationRunStatus.FAILED
                                val opWarn = !opFailed && (op.runStatus == OperationRunStatus.COMPLETED_WITH_ISSUES ||
                                    op.partResults.any { it.status == PartOutcomeStatus.FAILED })
                                val extra = op.summaryDetail.ifBlank {
                                    if (opFailed) FriendlyErrorTranslator.humanize(op.errorCode, op.errorMessage)
                                    else if (op.of > 0) "${op.n} of ${op.of} items"
                                    else "Verified archive"
                                }
                                val okPillLabel = when {
                                    opFailed -> "Failed"
                                    opWarn -> "Partial"
                                    op.type.contains("restore", ignoreCase = true) -> "Restored"
                                    op.type.contains("verify", ignoreCase = true) -> "Verified"
                                    op.type.contains("import", ignoreCase = true) -> "Imported"
                                    else -> "Saved"
                                }
                                val rowIcon = when {
                                    opFailed -> Icons.Rounded.ErrorOutline
                                    opWarn -> Icons.Rounded.WarningAmber
                                    else -> Icons.Rounded.CheckCircle
                                }
                                val rowBg = when {
                                    opFailed -> vault.dangerContainer
                                    opWarn -> vault.warningContainer
                                    else -> vault.verifiedContainer
                                }
                                val rowInk = when {
                                    opFailed -> vault.onDangerContainer
                                    opWarn -> vault.onWarningContainer
                                    else -> vault.onVerifiedContainer
                                }
                                ConnectedGroupItem(
                                    title = op.title,
                                    subtitle = extra,
                                    icon = rowIcon,
                                    iconBg = rowBg,
                                    iconTint = rowInk,
                                    position = groupPositionFor(idx, ops.size),
                                    trailing = {
                                        StatusPill(
                                            text = okPillLabel,
                                            color = rowInk,
                                            containerColor = rowBg
                                        )
                                    }
                                )
                                if (op.partResults.isNotEmpty()) {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = cs.surfaceContainerHigh,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 4.dp, bottom = 6.dp)
                                            .testTag("operation_parts_breakdown")
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "Per-part results (${op.partResults.size})",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                                color = cs.onSurface
                                            )
                                            op.partResults.forEach { part ->
                                                val (pLabel, pFg, pBg) = when (part.status) {
                                                    PartOutcomeStatus.SUCCESS -> Triple("OK", vault.onVerifiedContainer, vault.verifiedContainer)
                                                    PartOutcomeStatus.SKIPPED -> Triple("Skipped", cs.onSurfaceVariant, cs.surfaceContainerHighest)
                                                    PartOutcomeStatus.FAILED -> Triple("Failed", vault.onDangerContainer, vault.dangerContainer)
                                                }
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                                        val partName = part.label.ifBlank { part.partId.replace('_', ' ').replaceFirstChar { it.uppercase() } }
                                                        val metrics = buildString {
                                                            if (part.bytesProcessed > 0L) append(RevFormatters.formatBytes(part.bytesProcessed))
                                                            if (part.durationMs > 0L) {
                                                                if (isNotEmpty()) append(" · ")
                                                                append("${part.durationMs} ms")
                                                            }
                                                            if (part.errorMessage.isNotBlank()) {
                                                                if (isNotEmpty()) append(" · ")
                                                                append(part.errorMessage)
                                                            } else if (part.errorCode.isNotBlank()) {
                                                                if (isNotEmpty()) append(" · ")
                                                                append(part.errorCode)
                                                            }
                                                        }
                                                        Text(
                                                            text = partName,
                                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                                                            color = cs.onSurface
                                                        )
                                                        if (metrics.isNotBlank()) {
                                                            Text(
                                                                text = metrics,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = cs.onSurfaceVariant,
                                                                maxLines = 2,
                                                                overflow = TextOverflow.Ellipsis
                                                            )
                                                        }
                                                    }
                                                    Spacer(Modifier.width(8.dp))
                                                    StatusPill(text = pLabel, color = pFg, containerColor = pBg)
                                                }
                                            }
                                            if (op.timingSpans.isNotEmpty()) {
                                                val spanLine = op.timingSpans.entries.joinToString(" · ") { (k, ms) ->
                                                    "${k.replace('_', ' ')} ${ms}ms"
                                                }
                                                Text(
                                                    text = "Timings: $spanLine",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = cs.onSurfaceVariant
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
        }
    }
}
