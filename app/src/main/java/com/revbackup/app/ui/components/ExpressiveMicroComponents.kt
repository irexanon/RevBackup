package com.revbackup.app.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.animation.core.animateDpAsState
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalMotionBudget
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.MotionBudget
import com.revbackup.app.ui.theme.MorphingPolygonBadge
import com.revbackup.app.ui.theme.RevMotion
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberAsymmetricPressMorphShape
import com.revbackup.app.ui.theme.rememberRevHaptics
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Position inside a Material 3 Expressive connected grouped list
 * (24dp outer corners, 6dp inner corners, 4-6dp gap between rows).
 */
enum class ConnectedGroupPosition {
    SINGLE,
    TOP,
    MIDDLE,
    BOTTOM
}

fun connectedGroupShape(position: ConnectedGroupPosition): RoundedCornerShape = when (position) {
    ConnectedGroupPosition.SINGLE -> RoundedCornerShape(20.dp)
    ConnectedGroupPosition.TOP -> RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 4.dp, bottomEnd = 4.dp)
    ConnectedGroupPosition.MIDDLE -> RoundedCornerShape(4.dp)
    ConnectedGroupPosition.BOTTOM -> RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
}

fun groupPositionFor(index: Int, size: Int): ConnectedGroupPosition = when {
    size <= 1 -> ConnectedGroupPosition.SINGLE
    index == 0 -> ConnectedGroupPosition.TOP
    index == size - 1 -> ConnectedGroupPosition.BOTTOM
    else -> ConnectedGroupPosition.MIDDLE
}

/**
 * Expressive M3E icon badge shapes matching Stitch RevBackup specs.
 */
enum class ExpressiveBadgeShape {
    SCALLOP_8,
    CLOVER_4,
    ARCH,
    LEAF,
    SQUIRCLE,
    CIRCLE
}

/**
 * Subtle decorative corner watermark styles for Stitch Bento & Hero cards.
 */
enum class WatermarkType {
    GRID_2X2,
    CIRCLE,
    ROTATED_SQUIRCLE,
    TRIANGLE,
    SCALLOP
}

/**
 * Fill for hero cards. Material 3 uses solid tonal containers, so this is a single opaque color.
 */
fun expressiveHeroBrush(
    @Suppress("UNUSED_PARAMETER") glowAccent: Color,
    containerBase: Color,
    @Suppress("UNUSED_PARAMETER") deepEdge: Color
): Brush = SolidColor(containerBase)

/**
 * Expressive icon badge supporting 8-lobe Scallop, 4-lobe Clover, Arch, Leaf, Squircle, and Circle.
 */
@Composable
fun ExpressiveIconBadge(
    icon: ImageVector,
    shape: ExpressiveBadgeShape,
    containerColor: Color,
    iconTint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp
) {
    if (LocalIsM3Expressive.current) {
        val m3Kind = when (shape) {
            ExpressiveBadgeShape.SCALLOP_8 -> M3ShapeKind.COOKIE_9_SIDED
            ExpressiveBadgeShape.CLOVER_4 -> M3ShapeKind.CLOVER_4_LEAF
            ExpressiveBadgeShape.ARCH -> M3ShapeKind.ARCH
            ExpressiveBadgeShape.LEAF -> M3ShapeKind.SOFT_BURST
            ExpressiveBadgeShape.SQUIRCLE -> M3ShapeKind.SQUIRCLE
            ExpressiveBadgeShape.CIRCLE -> M3ShapeKind.CIRCLE
        }
        M3ExpressiveShapeBadge(
            icon = icon,
            shapeKind = m3Kind,
            containerColor = containerColor,
            iconTint = iconTint,
            modifier = modifier,
            size = size,
            iconSize = iconSize
        )
        return
    }
    val clipShape = if (shape == ExpressiveBadgeShape.CIRCLE) CircleShape else RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .size(size)
            .clip(clipShape)
            .background(containerColor),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Decorative low-opacity corner watermark drawn on Compose Canvas to give Bento & Hero cards
 * authentic Material 3 Expressive depth without blocking touch targets.
 */
@Composable
fun BentoCornerWatermark(
    type: WatermarkType,
    color: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        when (type) {
            WatermarkType.GRID_2X2 -> {
                val cell = (minOf(w, h) * 0.36f)
                val gap = cell * 0.24f
                val startX = (w - (cell * 2 + gap)) / 2f
                val startY = (h - (cell * 2 + gap)) / 2f
                val corner = CornerRadius(cell * 0.26f, cell * 0.26f)
                for (r in 0..1) {
                    for (c in 0..1) {
                        drawRoundRect(
                            color = color,
                            topLeft = Offset(startX + c * (cell + gap), startY + r * (cell + gap)),
                            size = Size(cell, cell),
                            cornerRadius = corner
                        )
                    }
                }
            }
            WatermarkType.CIRCLE -> {
                drawCircle(
                    color = color,
                    radius = minOf(w, h) * 0.48f,
                    center = Offset(w * 0.55f, h * 0.55f)
                )
            }
            WatermarkType.ROTATED_SQUIRCLE -> {
                val boxSize = minOf(w, h) * 0.68f
                rotate(degrees = 14f, pivot = Offset(w / 2f, h / 2f)) {
                    drawRoundRect(
                        color = color,
                        topLeft = Offset((w - boxSize) / 2f, (h - boxSize) / 2f),
                        size = Size(boxSize, boxSize),
                        cornerRadius = CornerRadius(boxSize * 0.32f, boxSize * 0.32f)
                    )
                }
            }
            WatermarkType.TRIANGLE -> {
                val path = Path().apply {
                    moveTo(w * 0.52f, h * 0.14f)
                    lineTo(w * 0.92f, h * 0.88f)
                    lineTo(w * 0.12f, h * 0.88f)
                    close()
                }
                drawPath(path = path, color = color)
            }
            WatermarkType.SCALLOP -> {
                val cx = w / 2f
                val cy = h / 2f
                val maxR = minOf(w, h) * 0.48f
                val baseR = maxR * 0.87f
                val amp = maxR * 0.13f
                val path = Path()
                val steps = 120
                for (i in 0..steps) {
                    val theta = (i.toFloat() / steps) * (2f * PI.toFloat())
                    val r = baseR + amp * cos(8 * theta)
                    val x = cx + r * cos(theta)
                    val y = cy + r * sin(theta)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                drawPath(path = path, color = color)
            }
        }
    }
}

/**
 * Material 3 Expressive Wavy Progress Indicator delegating to WavyProgressBar.
 */
@Composable
fun WavyProgressIndicator(
    progress: Float,
    activeColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 4.dp,
    amplitude: Dp = 3.dp,
    @Suppress("UNUSED_PARAMETER") wavelength: Dp = 20.dp
) {
    WavyProgressBar(
        progress = progress,
        modifier = modifier,
        waveColor = activeColor,
        trackColor = trackColor,
        animated = false,
        strokeWidth = strokeWidth,
        waveAmplitude = amplitude
    )
}

/**
 * Material 3 Expressive Wavy Divider matching Restore Snapshot Stitch design.
 */
@Composable
fun WavyDivider(
    color: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Dp = 1.6.dp,
    amplitude: Dp = 2.5.dp,
    wavelength: Dp = 18.dp
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(10.dp)
    ) {
        val strokePx = strokeWidth.toPx()
        val ampPx = amplitude.toPx()
        val wavePx = wavelength.toPx().coerceAtLeast(8f)
        val centerY = size.height / 2f
        val path = Path()
        val steps = (size.width / 3f).toInt().coerceIn(32, 220)
        for (i in 0..steps) {
            val x = (i.toFloat() / steps) * size.width
            val y = centerY + ampPx * sin((x / wavePx) * (2f * PI.toFloat()))
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = strokePx, cap = StrokeCap.Round)
        )
    }
}

/** Spring "squish" while a surface is held down; pass the same source to the clickable. */
@Composable
fun Modifier.pressScale(source: MutableInteractionSource): Modifier =
    pressBounce(source = source, scaleDown = 0.968f)

/**
 * Tactile connected group item with circular tinted icon badge, press spring feedback,
 * 48dp+ touch target, and responsive ellipsis handling.
 */
@Composable
fun ConnectedGroupItem(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconBg: Color = Color.Transparent,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    position: ConnectedGroupPosition,
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    trailing: (@Composable () -> Unit)? = null,
    titleMaxLines: Int = 2,
    subtitleMaxLines: Int = 4,
    enabled: Boolean = true,
    showChevron: Boolean = true,
    toggleChecked: Boolean? = null,
    onToggleChange: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    val isExpressive = LocalIsM3Expressive.current
    val shape = connectedGroupShape(position)
    val haptics = rememberRevHaptics()
    val switchChecked = toggleChecked
    val switchCallback = onToggleChange

    val outerR = if (isExpressive) 20.dp else 20.dp
    val innerR = 4.dp
    val (ts, te, bs, be) = when (position) {
        ConnectedGroupPosition.SINGLE -> listOf(outerR, outerR, outerR, outerR)
        ConnectedGroupPosition.TOP -> listOf(outerR, outerR, innerR, innerR)
        ConnectedGroupPosition.MIDDLE -> listOf(innerR, innerR, innerR, innerR)
        ConnectedGroupPosition.BOTTOM -> listOf(innerR, innerR, outerR, outerR)
    }

    val rowContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 62.dp)
                .alpha(if (enabled) 1f else 0.52f)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (icon != null) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(if (isExpressive) RoundedCornerShape(14.dp) else RoundedCornerShape(11.dp))
                        .background(iconBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = title,
                    style = if (isExpressive && switchChecked == true) {
                        MaterialTheme.emphasizedTypography.titleMedium
                    } else {
                        MaterialTheme.typography.titleMedium
                    },
                    color = titleColor,
                    maxLines = titleMaxLines,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = subtitleColor,
                        maxLines = subtitleMaxLines,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            when {
                switchChecked != null && switchCallback != null -> {
                    RevBackupSwitch(
                        checked = switchChecked,
                        onCheckedChange = null,
                        enabled = enabled
                    )
                }
                trailing != null -> trailing.invoke()
                onClick != null && showChevron -> {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }

    when {
        switchChecked != null && switchCallback != null -> {
            val source = remember { MutableInteractionSource() }
            val morphShape = if (isExpressive) {
                rememberAsymmetricPressMorphShape(source, ts, te, bs, be, pressedRadius = 12.dp)
            } else shape
            Surface(
                checked = switchChecked,
                onCheckedChange = { next ->
                    haptics.tick()
                    switchCallback(next)
                },
                enabled = enabled,
                shape = morphShape,
                color = containerColor,
                interactionSource = source,
                modifier = modifier.pressBounce(source, 0.985f).fillMaxWidth()
            ) {
                rowContent()
            }
        }
        onClick != null -> {
            val source = remember { MutableInteractionSource() }
            val morphShape = if (isExpressive) {
                rememberAsymmetricPressMorphShape(source, ts, te, bs, be, pressedRadius = 12.dp)
            } else shape
            Surface(
                onClick = {
                    haptics.click()
                    onClick()
                },
                enabled = enabled,
                shape = morphShape,
                color = containerColor,
                interactionSource = source,
                modifier = modifier.pressScale(source).fillMaxWidth()
            ) {
                rowContent()
            }
        }
        else -> {
            Surface(
                shape = shape,
                color = containerColor,
                modifier = modifier.fillMaxWidth()
            ) {
                rowContent()
            }
        }
    }
}

/**
 * Material 3 Expressive Switch with check / cross thumb glyph matching RevBackup Stitch specs.
 */
@Composable
fun RevBackupSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val haptics = rememberRevHaptics()
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange?.let { cb ->
            { next ->
                haptics.tick()
                cb(next)
            }
        },
        enabled = enabled,
        modifier = modifier,
        thumbContent = {
            Icon(
                imageVector = if (checked) Icons.Rounded.Check else Icons.Rounded.Close,
                contentDescription = null,
                modifier = Modifier.size(SwitchDefaults.IconSize)
            )
        }
    )
}

/**
 * Connected M3E split buttons (pill outer corners, 8dp inner corners, 6dp spacing)
 * that adapt gracefully across narrow and wide viewports with soft spring press feel.
 */
@Composable
fun ConnectedSplitButtons(
    leftText: String,
    leftIcon: ImageVector?,
    onLeftClick: () -> Unit,
    rightText: String,
    rightIcon: ImageVector?,
    onRightClick: () -> Unit,
    modifier: Modifier = Modifier,
    leftContainer: Color = MaterialTheme.colorScheme.primary,
    leftContent: Color = MaterialTheme.colorScheme.onPrimary,
    rightContainer: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    rightContent: Color = MaterialTheme.colorScheme.onSurface,
    leftTag: String = "",
    rightTag: String = "",
    leftWeight: Float = 1.25f,
    rightWeight: Float = 1f,
    buttonHeight: Dp = 48.dp
) {
    val haptics = rememberRevHaptics()
    val isExpressive = LocalIsM3Expressive.current
    val scheme = LocalRevMotionScheme.current
    val leftInteraction = remember { MutableInteractionSource() }
    val rightInteraction = remember { MutableInteractionSource() }
    val leftPressed by leftInteraction.collectIsPressedAsState()
    val rightPressed by rightInteraction.collectIsPressedAsState()
    val leftScale by animateFloatAsState(
        targetValue = if (leftPressed) 0.968f else 1f,
        animationSpec = scheme.fastSpatial(),
        label = "split_left_scale"
    )
    val rightScale by animateFloatAsState(
        targetValue = if (rightPressed) 0.968f else 1f,
        animationSpec = scheme.fastSpatial(),
        label = "split_right_scale"
    )
    val leftInnerR by animateDpAsState(
        targetValue = if (isExpressive && leftPressed) 14.dp else if (isExpressive) 8.dp else 6.dp,
        animationSpec = scheme.fastSpatial(),
        label = "split_left_r"
    )
    val rightInnerR by animateDpAsState(
        targetValue = if (isExpressive && rightPressed) 14.dp else if (isExpressive) 8.dp else 6.dp,
        animationSpec = scheme.fastSpatial(),
        label = "split_right_r"
    )

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (isExpressive) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = {
                haptics.click()
                onLeftClick()
            },
            interactionSource = leftInteraction,
            shape = RoundedCornerShape(topStart = 99.dp, bottomStart = 99.dp, topEnd = leftInnerR, bottomEnd = leftInnerR),
            color = leftContainer,
            contentColor = leftContent,
            modifier = Modifier
                .weight(leftWeight)
                .defaultMinSize(minHeight = buttonHeight)
                .height(buttonHeight)
                .scale(leftScale)
                .minimumInteractiveComponentSize()
                .then(if (leftTag.isNotBlank()) Modifier.testTag(leftTag) else Modifier)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (leftIcon != null) {
                    Icon(leftIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = leftText,
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Surface(
            onClick = {
                haptics.click()
                onRightClick()
            },
            interactionSource = rightInteraction,
            shape = RoundedCornerShape(topStart = rightInnerR, bottomStart = rightInnerR, topEnd = 99.dp, bottomEnd = 99.dp),
            color = rightContainer,
            contentColor = rightContent,
            modifier = Modifier
                .weight(rightWeight)
                .defaultMinSize(minHeight = buttonHeight)
                .height(buttonHeight)
                .scale(rightScale)
                .minimumInteractiveComponentSize()
                .then(if (rightTag.isNotBlank()) Modifier.testTag(rightTag) else Modifier)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                if (rightIcon != null) {
                    Icon(rightIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = rightText,
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/**
 * Compact circular ring gauge with smooth spring-animated sweep, center percentage and capacity subtitle.
 * In M3 Expressive themes, renders with wavy circular progress arc.
 */
@Composable
fun StorageRingGauge(
    progress: Float,
    centerLabel: String,
    subLabel: String,
    modifier: Modifier = Modifier,
    size: Dp = 66.dp,
    strokeWidth: Dp = 6.dp,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    centerTextColor: Color = MaterialTheme.colorScheme.onSurface,
    subTextColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    val isExpressive = LocalIsM3Expressive.current
    val animatedProgress by animateFloatAsState(
        targetValue = progress.coerceIn(0.02f, 1f),
        animationSpec = LocalRevMotionScheme.current.slowSpatial(),
        label = "storage_ring_sweep"
    )
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        if (isExpressive) {
            M3ExpressiveWavyCircularProgress(
                progress = animatedProgress,
                size = size,
                color = activeColor,
                trackColor = trackColor,
                strokeWidth = strokeWidth.coerceAtMost(5.dp),
                amplitude = 1.6.dp,
                wavelength = 15.dp
            )
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokePx = strokeWidth.toPx()
                val inset = strokePx / 2f
                val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
                val topLeft = Offset(inset, inset)
                drawArc(
                    color = trackColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
                drawArc(
                    color = activeColor,
                    startAngle = -90f,
                    sweepAngle = 360f * animatedProgress,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round)
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = centerLabel,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp
                ),
                color = centerTextColor,
                maxLines = 1
            )
            if (subLabel.isNotBlank()) {
                Text(
                    text = subLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = subTextColor,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Multi-segment rounded storage breakdown bar (Apps / Media / Folders / Free) matching Stitch spec.
 */
@Composable
fun MultiSegmentStorageBar(
    segments: List<Pair<Float, Color>>,
    modifier: Modifier = Modifier,
    height: Dp = 8.dp,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest
) {
    val active = segments.filter { it.first > 0.01f }
    val totalWeight = active.sumOf { it.first.coerceAtLeast(0f).toDouble() }.toFloat().coerceAtLeast(0.01f)
    val clampedSum = totalWeight.coerceAtMost(1f)
    val remainder = (1f - clampedSum).coerceAtLeast(0f)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .clip(CircleShape)
            .background(trackColor),
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        active.forEachIndexed { idx, (fraction, color) ->
            val normalized = if (totalWeight > 1f) fraction / totalWeight else fraction
            val shape = when {
                active.size == 1 && remainder <= 0.02f -> CircleShape
                idx == 0 -> RoundedCornerShape(topStart = 99.dp, bottomStart = 99.dp, topEnd = 3.dp, bottomEnd = 3.dp)
                idx == active.lastIndex && remainder <= 0.02f -> RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 99.dp, bottomEnd = 99.dp)
                else -> RoundedCornerShape(3.dp)
            }
            Box(
                modifier = Modifier
                    .weight(normalized.coerceAtLeast(0.03f))
                    .fillMaxHeight()
                    .clip(shape)
                    .background(color)
            )
        }
        if (remainder > 0.02f) {
            Box(
                modifier = Modifier
                    .weight(remainder)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(topStart = 3.dp, bottomStart = 3.dp, topEnd = 99.dp, bottomEnd = 99.dp))
                    .background(trackColor.copy(alpha = 0.55f))
            )
        }
    }
}

/**
 * Decorative Material 3 Expressive Scallop / Clover silhouette drawn purely on Compose Canvas.
 */
@Composable
fun ScallopShapeCanvas(
    color: Color,
    modifier: Modifier = Modifier,
    lobes: Int = 8,
    depthFraction: Float = 0.14f
) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val maxR = size.minDimension / 2f
        val baseR = maxR * (1f - depthFraction)
        val amp = maxR * depthFraction
        val path = Path()
        val steps = 144
        for (i in 0..steps) {
            val theta = (i.toFloat() / steps) * (2f * PI.toFloat())
            val r = baseR + amp * cos(lobes * theta)
            val x = cx + r * cos(theta)
            val y = cy + r * sin(theta)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path = path, color = color)
    }
}

/**
 * Expressive Scallop / Clover icon emblem for Splash, Onboarding, Empty States, Bento cards, and Completion Hero.
 */
@Composable
fun ExpressiveShapeBadge(
    icon: ImageVector,
    containerColor: Color,
    iconTint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 64.dp,
    iconSize: Dp = 28.dp,
    lobes: Int = 8
) {
    MorphingPolygonBadge(
        icon = icon,
        containerColor = containerColor,
        iconTint = iconTint,
        modifier = modifier,
        size = size,
        iconSize = iconSize,
        lobes = lobes,
        morphActive = true
    )
}

/**
 * Soft shimmer placeholder block for calm loading skeletons instead of harsh blank spinners.
 */
@Composable
fun SoftShimmerBox(
    modifier: Modifier = Modifier,
    shape: RoundedCornerShape = RoundedCornerShape(14.dp)
) {
    val budget = LocalMotionBudget.current
    val base = MaterialTheme.colorScheme.surfaceContainerHigh
    if (budget == MotionBudget.Paused) {
        Box(
            modifier = modifier
                .clip(shape)
                .background(base)
        )
        return
    }
    val transition = rememberInfiniteTransition(label = "soft_shimmer")
    val shift by transition.animateFloat(
        initialValue = -300f,
        targetValue = 900f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1350, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_shift"
    )
    val highlight = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
    val brush = Brush.linearGradient(
        colors = listOf(base, highlight, base),
        start = Offset(shift, 0f),
        end = Offset(shift + 320f, 120f)
    )
    Box(
        modifier = modifier
            .clip(shape)
            .background(brush)
    )
}

/**
 * Soft skeleton card matching an installed app row while scanning apps.
 */
@Composable
fun AppRowSkeleton(modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        SoftShimmerBox(
            modifier = Modifier.size(42.dp),
            shape = RoundedCornerShape(11.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            SoftShimmerBox(
                modifier = Modifier
                    .fillMaxWidth(0.52f)
                    .height(14.dp),
                shape = CircleShape
            )
            SoftShimmerBox(
                modifier = Modifier
                    .fillMaxWidth(0.34f)
                    .height(11.dp),
                shape = CircleShape
            )
        }
    }
}

