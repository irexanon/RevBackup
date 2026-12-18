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
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalMotionBudget
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalThemeStyle
import com.revbackup.app.ui.theme.MotionBudget
import com.revbackup.app.ui.theme.RevMotion
import com.revbackup.app.ui.theme.emphasizedTypography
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
    M3ExpressiveWavyLinearProgress(
        progress = progress,
        modifier = modifier,
        color = waveColor,
        trackColor = trackColor,
        strokeWidth = strokeWidth,
        amplitude = waveAmplitude,
        wavelength = 40.dp,
        showStopIndicator = LocalIsM3Expressive.current,
        animated = animated
    )
}

/**
 * Full-width docked bottom navigation bar:
 * - Swift theme: 1:1 untouched Swift Backup 69dp docked bar
 * - M3 Expressive themes: Official May 2025 64dp shorter flexible navigation bar with fastSpatial pill overshoot & emphasized active label
 */
@Composable
fun FullWidthBottomNavBar(
    tabs: List<FloatingNavTab>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    if (LocalIsM3Expressive.current) {
        M3ExpressiveShortNavigationBar(
            tabs = tabs,
            selectedIndex = selectedIndex,
            onSelect = onSelect,
            modifier = modifier
        )
        return
    }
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
    val isExpressive = LocalIsM3Expressive.current
    val scheme = LocalRevMotionScheme.current
    val bg by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else Color.Transparent,
        animationSpec = scheme.fastEffects(),
        label = "check_bg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline.copy(alpha = 0.65f),
        animationSpec = scheme.fastEffects(),
        label = "check_border"
    )
    val circleScale by animateFloatAsState(
        targetValue = if (checked) 1.06f else 1f,
        animationSpec = scheme.fastSpatial(),
        label = "check_scale"
    )
    val checkCorner by animateDpAsState(
        targetValue = if (isExpressive && checked) 8.dp else size / 2,
        animationSpec = scheme.fastSpatial(),
        label = "check_shape_morph"
    )
    val checkShape = RoundedCornerShape(checkCorner)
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
                .clip(checkShape)
                .background(bg)
                .border(1.8.dp, borderColor, checkShape),
            contentAlignment = Alignment.Center
        ) {
            AnimatedVisibility(
                visible = checked,
                enter = scaleIn(
                    initialScale = 0.4f,
                    animationSpec = scheme.fastSpatial()
                ) + fadeIn(scheme.fastEffects()),
                exit = scaleOut(targetScale = 0.5f, animationSpec = scheme.fastSpatial()) + fadeOut(scheme.fastEffects())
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
    shape: RoundedCornerShape? = null,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(18.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    val isExpressive = LocalIsM3Expressive.current
    val resolvedShape = shape ?: RoundedCornerShape(if (isExpressive) 28.dp else 24.dp)
    val border = borderColor?.let { BorderStroke(1.dp, it) }
    if (onClick != null) {
        val haptics = rememberRevHaptics()
        val source = remember { MutableInteractionSource() }
        val cardShape = if (isExpressive && shape == null) {
            rememberPressMorphShape(source, restRadius = 28.dp, pressedRadius = 18.dp)
        } else {
            resolvedShape
        }
        Surface(
            onClick = {
                haptics.click()
                onClick()
            },
            interactionSource = source,
            modifier = modifier.pressScale(source).fillMaxWidth(),
            shape = cardShape,
            color = containerColor,
            border = border
        ) {
            Column(modifier = Modifier.padding(contentPadding), content = content)
        }
    } else {
        Surface(
            modifier = modifier.fillMaxWidth(),
            shape = resolvedShape,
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
    val isExpressive = LocalIsM3Expressive.current
    val isTinted = containerColor != Color.Transparent
    if (isTinted) {
        val source = remember { MutableInteractionSource() }
        val haptics = rememberRevHaptics()
        val shape = if (isExpressive) {
            rememberPressMorphShape(source, restRadius = size / 2, pressedRadius = 10.dp)
        } else {
            CircleShape
        }
        Surface(
            onClick = {
                haptics.click()
                onClick()
            },
            interactionSource = source,
            shape = shape,
            color = containerColor,
            modifier = modifier
                .minimumInteractiveComponentSize()
                .size(size)
                .then(if (isExpressive) Modifier.pressBounce(source, 0.92f) else Modifier)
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
    val isExpressive = LocalIsM3Expressive.current
    val haptics = rememberRevHaptics()
    val backSource = remember { MutableInteractionSource() }
    TopAppBar(
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    style = if (isExpressive) {
                        MaterialTheme.emphasizedTypography.titleLarge
                    } else {
                        MaterialTheme.typography.titleLarge.copy(
                            fontSize = 18.sp,
                            lineHeight = 22.sp,
                            fontWeight = FontWeight.Medium
                        )
                    },
                    color = cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = if (isExpressive) {
                            MaterialTheme.typography.bodySmall
                        } else {
                            MaterialTheme.typography.bodySmall.copy(
                                fontSize = 13.sp,
                                lineHeight = 16.sp
                            )
                        },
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
                    .padding(start = 8.dp, end = 4.dp)
                    .minimumInteractiveComponentSize(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    onClick = {
                        haptics.click()
                        onBack()
                    },
                    interactionSource = backSource,
                    shape = if (isExpressive) {
                        rememberPressMorphShape(backSource, restRadius = 20.dp, pressedRadius = 10.dp)
                    } else {
                        CircleShape
                    },
                    color = cs.surfaceContainerHigh,
                    modifier = Modifier
                        .size(40.dp)
                        .then(if (isExpressive) Modifier.pressBounce(backSource, 0.92f) else Modifier)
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
            containerColor = if (isExpressive) cs.surface else cs.background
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
    if (LocalIsM3Expressive.current) {
        M3ExpressiveButton(
            text = text,
            onClick = onClick,
            modifier = modifier,
            icon = icon,
            size = M3ButtonSize.DEFAULT,
            containerColor = containerColor,
            contentColor = tint
        )
        return
    }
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
    val isExpressive = LocalIsM3Expressive.current
    val scheme = LocalRevMotionScheme.current
    val cs = MaterialTheme.colorScheme
    val container by animateColorAsState(
        targetValue = if (selected) cs.primaryContainer else cs.surfaceContainerHigh,
        animationSpec = scheme.fastEffects(),
        label = "part_pill_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant,
        animationSpec = scheme.fastEffects(),
        label = "part_pill_fg"
    )

    val haptics = rememberRevHaptics()
    val source = remember { MutableInteractionSource() }
    // M3 Expressive toggle button shape morph: round pill when unselected -> rounded square (14dp) when selected
    val targetRestRadius = if (isExpressive && selected) 14.dp else 22.dp
    val shape = rememberPressMorphShape(
        source = source,
        restRadius = targetRestRadius,
        pressedRadius = if (isExpressive) 8.dp else 14.dp
    )
    Surface(
        onClick = {
            haptics.tick()
            onClick()
        },
        interactionSource = source,
        shape = shape,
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
                modifier = Modifier.size(18.dp)
            )
            Column {
                Text(
                    text = title,
                    style = if (isExpressive && selected) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                    color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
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
    val isExpressive = LocalIsM3Expressive.current
    val scheme = LocalRevMotionScheme.current
    val bg by animateColorAsState(containerColor, scheme.defaultEffects(), label = "status_pill_bg")
    val fg by animateColorAsState(color, scheme.defaultEffects(), label = "status_pill_fg")
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = bg
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, tint = fg, modifier = Modifier.size(14.dp))
            }
            Text(
                text = text,
                style = if (isExpressive) MaterialTheme.emphasizedTypography.labelMedium else MaterialTheme.typography.labelMedium,
                color = fg,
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
    val isExpressive = LocalIsM3Expressive.current
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isExpressive) cs.primary else cs.onSurfaceVariant,
                    modifier = Modifier.size(if (isExpressive) 18.dp else 16.dp)
                )
            }
            Column {
                Text(
                    text = title,
                    style = if (isExpressive) {
                        MaterialTheme.emphasizedTypography.titleSmall
                    } else {
                        MaterialTheme.typography.labelMedium.copy(
                            fontSize = 12.sp,
                            letterSpacing = 0.4.sp,
                            fontWeight = FontWeight.Medium
                        )
                    },
                    color = if (isExpressive) cs.primary else cs.onSurfaceVariant
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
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
    val isExpressive = LocalIsM3Expressive.current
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
                    shape = RoundedCornerShape(if (isExpressive) 28.dp else 24.dp),
                    color = if (isExpressive) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = if (isExpressive) 2.dp else 0.dp,
                    modifier = Modifier.then(
                        if (onInspectProgress != null) Modifier.clickable(onClick = onInspectProgress) else Modifier
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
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
                                if (isExpressive) {
                                    if (!op.done) {
                                        M3ExpressiveLoadingIndicator(
                                            contained = true,
                                            size = 44.dp,
                                            indicatorColor = accent,
                                            containerColor = accentBg
                                        )
                                    } else {
                                        M3ExpressiveShapeBadge(
                                            icon = when {
                                                hasWarnings -> Icons.Rounded.WarningAmber
                                                op.ok -> Icons.Rounded.Check
                                                else -> Icons.Rounded.ErrorOutline
                                            },
                                            shapeKind = if (op.ok) M3ShapeKind.COOKIE_9_SIDED else M3ShapeKind.SOFT_BURST,
                                            containerColor = accentBg,
                                            iconTint = accent,
                                            size = 44.dp,
                                            iconSize = 20.dp
                                        )
                                    }
                                } else {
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
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = op.title,
                                        style = if (isExpressive) MaterialTheme.emphasizedTypography.titleSmall else MaterialTheme.typography.titleSmall,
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
                                        style = MaterialTheme.typography.bodySmall.tabular(),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            if (!op.done) {
                                if (isExpressive) {
                                    M3ExpressiveButton(
                                        text = "Cancel",
                                        onClick = { onCancel(op.opid) },
                                        size = M3ButtonSize.SMALL,
                                        containerColor = vault.dangerContainer,
                                        contentColor = vault.onDangerContainer
                                    )
                                } else {
                                    TextButton(onClick = { onCancel(op.opid) }) {
                                        Text("Cancel", color = vault.danger)
                                    }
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
                            M3ExpressiveWavyLinearProgress(
                                progress = if (op.percent in 1..99) progressFraction else null,
                                color = accent,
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
    val isExpressive = LocalIsM3Expressive.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (isExpressive) 28.dp else 24.dp),
        color = tint.copy(alpha = 0.14f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHigh)
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (isExpressive) {
                M3ExpressiveShapeBadge(
                    icon = icon,
                    shapeKind = M3ShapeKind.SOFT_BURST,
                    containerColor = tint.copy(alpha = 0.22f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHighest),
                    iconTint = tint,
                    size = 44.dp,
                    iconSize = 20.dp
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(tint.copy(alpha = 0.22f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHighest)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
                }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = if (isExpressive) MaterialTheme.emphasizedTypography.titleSmall else MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (actionLabel != null && onAction != null) {
                if (isExpressive) {
                    M3ExpressiveButton(
                        text = actionLabel,
                        onClick = onAction,
                        size = M3ButtonSize.SMALL,
                        containerColor = tint.copy(alpha = 0.2f).compositeOver(MaterialTheme.colorScheme.surfaceContainerHighest),
                        contentColor = tint
                    )
                } else {
                    TextButton(onClick = onAction) { Text(actionLabel, color = tint) }
                }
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
    val isExpressive = LocalIsM3Expressive.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (isExpressive) {
            M3ExpressiveShapeBadge(
                icon = icon,
                shapeKind = M3ShapeKind.COOKIE_12_SIDED,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                size = 80.dp,
                iconSize = 34.dp
            )
        } else {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(28.dp))
            }
        }
        Text(
            text = title,
            style = if (isExpressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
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
    if (LocalIsM3Expressive.current) {
        M3ExpressiveDialog(
            title = title,
            onDismiss = onDismiss,
            icon = Icons.Rounded.WarningAmber,
            iconShape = M3ShapeKind.SOFT_BURST,
            iconContainerColor = MaterialTheme.colorScheme.errorContainer,
            iconTint = MaterialTheme.colorScheme.onErrorContainer,
            confirmLabel = confirmLabel,
            onConfirm = onConfirm,
            confirmDestructive = true,
            confirmTag = "confirm_destructive_button"
        ) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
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
    if (LocalIsM3Expressive.current) {
        M3ExpressiveConnectedButtonGroup(
            options = listOf(
                M3ConnectedOption("0", backupLabel, Icons.Rounded.CloudUpload, backupTag),
                M3ConnectedOption("1", restoreLabel, Icons.Rounded.Restore, restoreTag)
            ),
            selectedId = selectedIndex.toString(),
            onSelect = { id -> onSelect(id.toIntOrNull() ?: 0) },
            modifier = modifier,
            height = 46.dp
        )
        return
    }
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
