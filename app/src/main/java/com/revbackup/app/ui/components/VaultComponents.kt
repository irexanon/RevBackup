package com.revbackup.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.animation.core.animateDpAsState
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.LocalDynamicColor
import com.revbackup.app.ui.theme.LocalMotionBudget
import com.revbackup.app.ui.theme.LocalThemeStyle
import com.revbackup.app.ui.theme.MotionBudget
import com.revbackup.app.ui.theme.RevMotion
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberPressMorphShape
import com.revbackup.app.ui.theme.rememberRevHaptics
import com.revbackup.app.ui.theme.tabular
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.model.OperationProgress
import com.revbackup.app.ui.theme.LocalVaultColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.sin

data class FloatingNavTab(
    val index: Int,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

/**
 * Formats ISO-8601 / compact engine timestamps (e.g. "2026-12-09T23:10:00Z" or "20261209_231000")
 * into calm, everyday strings ("Just now", "2h ago", "Today, 11:10 PM", "Dec 9 · 11:10 PM").
 */
fun formatFriendlyTimestamp(raw: String?): String {
    if (raw.isNullOrBlank()) return ""
    val trimmed = raw.trim()
    val millis = parseTimestampMillis(trimmed) ?: return trimmed.replace('T', ' ').removeSuffix("Z")
    val now = System.currentTimeMillis()
    val diff = now - millis
    if (diff in 0 until 60_000L) return "Just now"
    if (diff in 60_000L until 3_600_000L) return "${diff / 60_000L}m ago"
    if (diff in 3_600_000L until 86_400_000L) {
        val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
        val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
        return if (dayFmt.format(Date(now)) == dayFmt.format(Date(millis))) {
            "Today, ${timeFmt.format(Date(millis))}"
        } else {
            "${diff / 3_600_000L}h ago"
        }
    }
    val outFmt = SimpleDateFormat("MMM d · h:mm a", Locale.getDefault())
    return outFmt.format(Date(millis))
}

private fun parseTimestampMillis(raw: String): Long? {
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss'Z'" to true,
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'" to true,
        "yyyy-MM-dd'T'HH:mm:ss" to false,
        "yyyy-MM-dd HH:mm:ss" to false,
        "yyyyMMdd_HHmmss" to false,
        "yyyyMMdd-HHmmss" to false,
        "yyyy-MM-dd" to false
    )
    for ((pattern, isUtc) in patterns) {
        val fmt = SimpleDateFormat(pattern, Locale.US).apply {
            isLenient = false
            if (isUtc) timeZone = TimeZone.getTimeZone("UTC")
        }
        val parsed = runCatching { fmt.parse(raw)?.time }.getOrNull()
        if (parsed != null) return parsed
    }
    return raw.toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000L else it }
}

/**
 * Material 3 Expressive Wavy Linear Progress Indicator.
 * Draws an animated sine-wave stroke for the completed progress fraction and a flat rounded track after it.
 */
@Composable
fun WavyProgressBar(
    progress: Float,
    modifier: Modifier = Modifier,
    waveColor: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.surfaceContainerHighest,
    animated: Boolean = true,
    strokeWidth: Dp = 4.dp,
    waveAmplitude: Dp = 3.dp
) {
    val clamped = progress.coerceIn(0f, 1f)
    val smoothProgress by animateFloatAsState(
        targetValue = clamped,
        animationSpec = tween(durationMillis = 320),
        label = "wavy_progress"
    )
    val motionBudget = LocalMotionBudget.current
    val phase = if (animated && motionBudget != MotionBudget.Paused) {
        val infiniteTransition = rememberInfiniteTransition(label = "wavy_phase")
        val animPhase by infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1250, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "wave_shift"
        )
        animPhase
    } else {
        0f
    }

    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(14.dp)
    ) {
        val strokePx = strokeWidth.toPx()
        val ampPx = waveAmplitude.toPx().coerceAtMost(size.height / 2f - strokePx)
        val centerY = size.height / 2f
        val endX = size.width * smoothProgress
        val wavelengthPx = 24.dp.toPx()

        if (endX < size.width - strokePx) {
            val trackStart = (endX + 4.dp.toPx()).coerceAtMost(size.width)
            drawLine(
                color = trackColor,
                start = Offset(trackStart, centerY),
                end = Offset(size.width, centerY),
                strokeWidth = strokePx,
                cap = StrokeCap.Round
            )
        }

        if (endX > 2f) {
            val path = Path()
            val step = 2.dp.toPx().coerceAtLeast(2f)
            var x = 0f
            while (x <= endX) {
                val edgeEnvelope = when {
                    x < 6f -> x / 6f
                    endX - x < 6f -> (endX - x) / 6f
                    else -> 1f
                }.coerceIn(0f, 1f)
                val y = centerY + sin((x / wavelengthPx) * 2f * PI.toFloat() - phase) * ampPx * edgeEnvelope
                if (x == 0f) {
                    path.moveTo(x, y)
                } else {
                    path.lineTo(x, y)
                }
                x += step
            }
            path.lineTo(endX, centerY)
            drawPath(
                path = path,
                color = waveColor,
                style = Stroke(
                    width = strokePx,
                    cap = StrokeCap.Round,
                    join = StrokeJoin.Round
                )
            )
        }
    }
}

/**
 * Full-width docked bottom navigation bar matched 1:1 to Swift Backup's exact height (69dp + navigationBars inset),
 * colors (#1A1C19 bar, #3C4B38 active pill, #C2C8BE icon/label), and 13.5sp label proportions.
 */
@Composable
fun FullWidthBottomNavBar(
    tabs: List<FloatingNavTab>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberRevHaptics()
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isSwift = LocalThemeStyle.current.usesSwiftDesign && !LocalDynamicColor.current
    val barColor = when {
        isSwift && vault.navBarContainer != Color.Unspecified -> vault.navBarContainer
        else -> cs.surfaceContainer
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = barColor,
        contentColor = cs.onSurface,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (!isSwift) {
                HorizontalDivider(
                    thickness = 0.5.dp,
                    color = cs.outlineVariant.copy(alpha = 0.4f)
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                    .height(69.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEach { tab ->
                    val selected = selectedIndex == tab.index
                    val pillWidth by animateDpAsState(
                        targetValue = if (selected) 64.dp else 36.dp,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioNoBouncy,
                            stiffness = Spring.StiffnessMediumLow
                        ),
                        label = "nav_pill_w"
                    )
                    val pillColor by animateColorAsState(
                        targetValue = if (selected) cs.secondaryContainer else Color.Transparent,
                        animationSpec = tween(durationMillis = 180),
                        label = "nav_pill_c"
                    )
                    val iconTint = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant
                    val labelColor = if (selected) {
                        if (isSwift) cs.onSecondaryContainer else cs.onSurface
                    } else {
                        cs.onSurfaceVariant
                    }
                    val tabInteraction = remember { MutableInteractionSource() }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .clickable(
                                interactionSource = tabInteraction,
                                indication = LocalIndication.current,
                                onClick = {
                                    if (!selected) haptics.tick()
                                    onSelect(tab.index)
                                }
                            )
                            .semantics {
                                role = Role.Tab
                                this.selected = selected
                            }
                            .padding(top = 7.dp, bottom = 8.dp)
                            .testTag(tab.tag),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Top
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 64.dp, height = 31.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(width = pillWidth, height = 31.dp)
                                    .clip(CircleShape)
                                    .background(pillColor)
                            )
                            Icon(
                                imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                contentDescription = tab.label,
                                tint = iconTint,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(Modifier.height(5.dp))
                        Text(
                            text = tab.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 13.sp,
                                lineHeight = 16.sp,
                                letterSpacing = 0.05.sp,
                                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                            ),
                            color = labelColor,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ExpressiveCheckCircle(
    checked: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    onToggle: (() -> Unit)? = null
) {
    val haptics = rememberRevHaptics()
    val bg by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = tween(durationMillis = 170),
        label = "check_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.55f),
        animationSpec = tween(durationMillis = 170),
        label = "check_border"
    )
    val circleScale by animateFloatAsState(
        targetValue = if (checked) 1.04f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
        label = "check_scale"
    )
    val outerModifier = if (onToggle != null) {
        modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .clip(CircleShape)
            .clickable {
                haptics.tick()
                onToggle()
            }
    } else {
        modifier
    }
    Box(
        modifier = outerModifier,
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .scale(circleScale)
                .clip(CircleShape)
                .background(bg)
                .border(1.6.dp, borderColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(
                visible = checked,
                enter = scaleIn(
                    initialScale = 0.45f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)
                ) + fadeIn(tween(120)),
                exit = scaleOut(targetScale = 0.5f, animationSpec = tween(100)) + fadeOut(tween(100))
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
fun VaultCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    borderColor: Color? = null,
    shape: RoundedCornerShape = RoundedCornerShape(24.dp),
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val border = borderColor?.let { BorderStroke(1.dp, it) }
    if (onClick != null) {
        val haptics = rememberRevHaptics()
        val source = remember { MutableInteractionSource() }
        Surface(
            onClick = {
                haptics.click()
                onClick()
            },
            interactionSource = source,
            modifier = modifier.pressScale(source).fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = shape,
            color = containerColor,
            border = border
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    }
}

@Composable
fun GroupedListCard(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    shape: RoundedCornerShape = RoundedCornerShape(20.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = containerColor
    ) {
        Column(content = content)
    }
}

@Composable
fun GroupedListRow(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    iconTint: Color = MaterialTheme.colorScheme.primary,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null
) {
    val haptics = rememberRevHaptics()
    val source = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 60.dp)
            .then(
                if (onClick != null) {
                    Modifier
                        .pressBounce(source, 0.98f)
                        .clickable(
                            interactionSource = source,
                            indication = LocalIndication.current,
                            onClick = {
                                haptics.click()
                                onClick()
                            }
                        )
                } else Modifier
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (icon != null) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(iconTint.copy(alpha = 0.13f).compositeOver(MaterialTheme.colorScheme.surfaceContainer)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun SubtleRowDivider(startIndent: Dp = 68.dp) {
    HorizontalDivider(
        modifier = Modifier.padding(start = startIndent),
        thickness = 0.5.dp,
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
fun CircularIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    containerColor: Color = Color.Transparent,
    iconTint: Color = MaterialTheme.colorScheme.onSurface,
    contentColor: Color = iconTint,
    size: Dp = 40.dp
) {
    val isTinted = containerColor != Color.Transparent
    if (isTinted) {
        Surface(
            onClick = onClick,
            shape = CircleShape,
            color = containerColor,
            modifier = modifier
                .minimumInteractiveComponentSize()
                .size(size)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    icon,
                    contentDescription = contentDescription,
                    tint = contentColor,
                    modifier = Modifier.size((size.value * 0.5f).dp)
                )
            }
        }
    } else {
        IconButton(
            onClick = onClick,
            modifier = modifier.minimumInteractiveComponentSize()
        ) {
            Icon(icon, contentDescription = contentDescription, tint = contentColor, modifier = Modifier.size(22.dp))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubScreenTopBar(
    title: String,
    subtitle: String? = null,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {}
) {
    val cs = MaterialTheme.colorScheme
    TopAppBar(
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontSize = 18.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontSize = 13.sp,
                            lineHeight = 16.sp
                        ),
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        navigationIcon = {
            Box(
                modifier = Modifier
                    .padding(start = 6.dp)
                    .minimumInteractiveComponentSize(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    onClick = onBack,
                    shape = CircleShape,
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier
                        .size(40.dp)
                        .testTag("subscreen_back_button")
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
            }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = cs.background
        )
    )
}

@Composable
fun SwiftTonalPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    tint: Color = MaterialTheme.colorScheme.onPrimary,
    containerColor: Color = MaterialTheme.colorScheme.primary
) {
    val haptics = rememberRevHaptics()
    val interaction = remember { MutableInteractionSource() }
    Surface(
        onClick = {
            haptics.click()
            onClick()
        },
        interactionSource = interaction,
        shape = rememberPressMorphShape(interaction, restRadius = 22.dp, pressedRadius = 14.dp),
        color = containerColor,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(44.dp)
            .pressBounce(interaction, 0.94f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(7.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = tint,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SwiftSelectablePartPill(
    title: String,
    subtitle: String? = null,
    selected: Boolean,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val container = if (selected) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = if (selected) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }

    val haptics = rememberRevHaptics()
    val source = remember { MutableInteractionSource() }
    Surface(
        onClick = {
            haptics.tick()
            onClick()
        },
        interactionSource = source,
        shape = rememberPressMorphShape(source, restRadius = 22.dp, pressedRadius = 14.dp),
        color = container,
        modifier = modifier
            .defaultMinSize(minHeight = 44.dp)
            .pressBounce(source, 0.94f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = if (selected) Icons.Rounded.Check else icon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(17.dp)
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
fun StatusPill(
    text: String,
    color: Color,
    containerColor: Color,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = containerColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(13.dp))
            }
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = color,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 12.sp,
                        letterSpacing = 0.4.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun AppIconBadge(
    bitmap: Bitmap?,
    label: String,
    size: Dp = 48.dp,
    cornerRadius: Dp = 16.dp
) {
    val shape = RoundedCornerShape(cornerRadius)
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "$label icon",
            modifier = Modifier
                .size(size)
                .clip(shape)
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label.take(2).uppercase(),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@Composable
fun ActiveOperationsBanner(
    ops: List<OperationProgress>,
    onCancel: (String) -> Unit,
    onDismiss: (String) -> Unit,
    onInspectProgress: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val vault = LocalVaultColors.current
    AnimatedVisibility(visible = ops.isNotEmpty(), modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ops.take(2).forEach { op ->
                val hasWarnings = op.done && op.runStatus == com.revbackup.core.model.OperationRunStatus.COMPLETED_WITH_ISSUES
                val accent = when {
                    !op.done -> MaterialTheme.colorScheme.primary
                    hasWarnings -> vault.warning
                    op.ok -> vault.verified
                    else -> vault.danger
                }
                val accentBg = when {
                    !op.done -> MaterialTheme.colorScheme.primaryContainer
                    hasWarnings -> vault.warningContainer
                    op.ok -> vault.verifiedContainer
                    else -> vault.dangerContainer
                }
                val progressFraction = (op.percent.coerceIn(0, 100)) / 100f
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.then(
                        if (onInspectProgress != null) Modifier.clickable(onClick = onInspectProgress) else Modifier
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(accentBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (!op.done) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.2.dp,
                                            color = accent
                                        )
                                    } else {
                                        Icon(
                                            imageVector = when {
                                                hasWarnings -> Icons.Rounded.WarningAmber
                                                op.ok -> Icons.Rounded.Check
                                                else -> Icons.Rounded.ErrorOutline
                                            },
                                            contentDescription = null,
                                            tint = accent,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = op.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val meta = buildString {
                                        if (op.done && op.summaryDetail.isNotBlank()) {
                                            append(op.summaryDetail)
                                        } else if (op.done && !op.ok && op.errorMessage.isNotBlank()) {
                                            append("${op.errorCode}: ${op.errorMessage}")
                                        } else {
                                            append(op.phase.replaceFirstChar { it.uppercase() })
                                            if (op.of > 0) append(" · ${op.n}/${op.of}")
                                            if (op.percent in 1..99) append(" · ${op.percent}%")
                                            if (op.eta.isNotBlank()) append(" · ${op.eta}")
                                        }
                                    }
                                    Text(
                                        text = meta,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (!op.done) {
                                TextButton(onClick = { onCancel(op.opid) }) {
                                    Text("Cancel", color = vault.danger)
                                }
                            } else {
                                IconButton(
                                    onClick = { onDismiss(op.opid) },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Dismiss")
                                }
                            }
                        }
                        if (!op.done) {
                            WavyProgressBar(
                                progress = progressFraction,
                                waveColor = accent,
                                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                                animated = true
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    supportingText: String? = null
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }) {
                Icon(
                    imageVector = if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    contentDescription = if (visible) "Hide secret" else "Show secret"
                )
            }
        },
        supportingText = supportingText?.let { msg -> { Text(msg) } },
        shape = RoundedCornerShape(16.dp),
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
fun FriendlyInfoBanner(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tint: Color = MaterialTheme.colorScheme.primary,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = tint.copy(alpha = 0.14f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(tint.copy(alpha = 0.22f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHighest)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) { Text(actionLabel, color = tint) }
            }
        }
    }
}

@Composable
fun EmptyVaultState(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(28.dp))
        }
        Text(text = title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(4.dp))
            SwiftTonalPillButton(text = actionLabel, icon = Icons.Rounded.Add, onClick = onAction)
        }
    }
}

@Composable
fun DestructiveConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String = "Proceed",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    val vault = LocalVaultColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Rounded.WarningAmber, contentDescription = null, tint = vault.danger) },
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ),
                shape = CircleShape,
                modifier = Modifier.testTag("confirm_destructive_button")
            ) {
                Text(confirmLabel, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VaultModeSegmentedBar(
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    backupLabel: String = "Back up",
    restoreLabel: String = "Restore",
    modifier: Modifier = Modifier,
    backupTag: String = "mode_tab_backup",
    restoreTag: String = "mode_tab_restore"
) {
    val cs = MaterialTheme.colorScheme
    val haptics = rememberRevHaptics()
    val options = listOf(
        Triple(0, backupLabel, Icons.Rounded.CloudUpload),
        Triple(1, restoreLabel, Icons.Rounded.Restore)
    )
    SingleChoiceSegmentedButtonRow(
        modifier = modifier.fillMaxWidth()
    ) {
        options.forEach { (idx, label, iconVector) ->
            val selected = selectedIndex == idx
            SegmentedButton(
                selected = selected,
                onClick = {
                    if (!selected) {
                        haptics.tick()
                    }
                    onSelect(idx)
                },
                shape = SegmentedButtonDefaults.itemShape(index = idx, count = options.size),
                colors = SegmentedButtonDefaults.colors(
                    activeContainerColor = if (idx == 0) cs.primaryContainer else cs.secondaryContainer,
                    activeContentColor = if (idx == 0) cs.onPrimaryContainer else cs.onSecondaryContainer,
                    inactiveContainerColor = cs.surfaceContainerLow,
                    inactiveContentColor = cs.onSurfaceVariant,
                    activeBorderColor = cs.outlineVariant.copy(alpha = 0.7f),
                    inactiveBorderColor = cs.outlineVariant.copy(alpha = 0.55f)
                ),
                icon = {
                    SegmentedButtonDefaults.Icon(
                        active = selected,
                        activeContent = {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(SegmentedButtonDefaults.IconSize)
                            )
                        },
                        inactiveContent = {
                            Icon(
                                imageVector = iconVector,
                                contentDescription = null,
                                modifier = Modifier.size(SegmentedButtonDefaults.IconSize)
                            )
                        }
                    )
                },
                modifier = Modifier
                    .heightIn(min = 44.dp)
                    .testTag(if (idx == 0) backupTag else restoreTag)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
