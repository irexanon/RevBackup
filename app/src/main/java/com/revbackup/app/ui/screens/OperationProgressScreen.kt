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
import com.revbackup.core.engine.FriendlyErrorTranslator
import com.revbackup.core.model.OperationProgress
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
    val allOk = ops.all { it.ok }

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
                        BentoCornerWatermark(
                            type = WatermarkType.SCALLOP,
                            color = heroAccent.copy(alpha = 0.14f),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 24.dp, y = (-20).dp)
                                .size(112.dp)
                        )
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
                                trackColor = cs.surfaceContainerHighest.copy(alpha = 0.90f),
                                animated = true
                            )

                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainerHigh.copy(alpha = 0.92f),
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
                            val rowBg = if (isCurrent) cs.primaryContainer.copy(alpha = 0.92f) else cs.surfaceContainerHigh
                            val (icon, iconBg, iconTint) = when {
                                op.done && op.ok -> Triple(Icons.Rounded.Check, vault.verifiedContainer, vault.onVerifiedContainer)
                                op.done -> Triple(Icons.Rounded.Close, vault.dangerContainer, vault.onDangerContainer)
                                isCurrent -> Triple(Icons.Rounded.Sync, cs.primary, cs.onPrimary)
                                else -> Triple(Icons.Rounded.Schedule, cs.surfaceContainerHighest, cs.onSurfaceVariant)
                            }
                            val statusText = when {
                                op.done && op.ok -> "Done"
                                op.done -> "Failed"
                                isCurrent -> "Running"
                                else -> "Queued"
                            }
                            val statusCol = when {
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
                    val heroContainer = if (allOk) vault.verifiedContainer else vault.dangerContainer
                    val heroOnContainer = if (allOk) vault.onVerifiedContainer else vault.onDangerContainer
                    val badgeBg = if (allOk) vault.verified else vault.danger
                    val badgeOn = if (allOk) vault.onVerified else vault.onDanger
                    val headline = when {
                        !allOk -> "Completed with issues"
                        isRestoreOp -> "Restore complete"
                        isVerifyOp -> "Verification complete"
                        else -> "Backup complete"
                    }
                    val totalFails = ops.sumOf { it.fails.values.sum() }
                    val failedOp = ops.firstOrNull { !it.ok }
                    val summaryLine = primaryOp?.summaryDetail?.ifBlank { null }
                        ?: if (allOk) {
                            "${ops.size.coerceAtLeast(1)} task(s) finished safely"
                        } else {
                            FriendlyErrorTranslator.humanize(
                                failedOp?.errorCode.orEmpty(),
                                failedOp?.errorMessage.orEmpty()
                            )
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
                            .border(1.dp, badgeBg.copy(alpha = 0.22f), RoundedCornerShape(28.dp))
                    ) {
                        BentoCornerWatermark(
                            type = WatermarkType.SCALLOP,
                            color = badgeBg.copy(alpha = 0.12f),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset(x = 20.dp, y = (-16).dp)
                                .size(110.dp)
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            ExpressiveShapeBadge(
                                icon = if (allOk) Icons.Rounded.Check else Icons.Rounded.ErrorOutline,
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
                                    color = cs.surfaceContainerHigh.copy(alpha = 0.92f),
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
                                    color = cs.surfaceContainerHigh.copy(alpha = 0.92f)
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
                                        color = cs.surfaceContainerHigh.copy(alpha = 0.92f)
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
                                val extra = op.summaryDetail.ifBlank {
                                    if (!op.ok) FriendlyErrorTranslator.humanize(op.errorCode, op.errorMessage)
                                    else if (op.of > 0) "${op.n} of ${op.of} items"
                                    else "Verified archive"
                                }
                                val okPillLabel = when {
                                    op.type.contains("restore", ignoreCase = true) -> "Restored"
                                    op.type.contains("verify", ignoreCase = true) -> "Verified"
                                    op.type.contains("import", ignoreCase = true) -> "Imported"
                                    else -> "Saved"
                                }
                                ConnectedGroupItem(
                                    title = op.title,
                                    subtitle = extra,
                                    icon = if (op.ok) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                    iconBg = if (op.ok) vault.verifiedContainer else vault.dangerContainer,
                                    iconTint = if (op.ok) vault.onVerifiedContainer else vault.onDangerContainer,
                                    position = groupPositionFor(idx, ops.size),
                                    trailing = {
                                        StatusPill(
                                            text = if (op.ok) okPillLabel else "Failed",
                                            color = if (op.ok) vault.onVerifiedContainer else vault.onDangerContainer,
                                            containerColor = if (op.ok) vault.verifiedContainer else vault.dangerContainer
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
