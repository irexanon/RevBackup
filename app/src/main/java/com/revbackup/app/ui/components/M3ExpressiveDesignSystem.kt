package com.revbackup.app.ui.components

import android.graphics.Matrix
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBarDefaults
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.circle
import androidx.graphics.shapes.pill
import androidx.graphics.shapes.pillStar
import androidx.graphics.shapes.rectangle
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import com.revbackup.app.ui.theme.LocalMotionBudget
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MotionBudget
import com.revbackup.app.ui.theme.RevMotion
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberPressMorphShape
import com.revbackup.app.ui.theme.rememberRevHaptics
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// ============================================================================
// 1. Google Material 3 Expressive Shape Library (androidx.graphics.shapes)
//    Used ONLY on visual/emblem/loading/avatar elements — NEVER on text-heavy cards.
// ============================================================================

enum class M3ShapeKind {
    CIRCLE,
    SOFT_BURST,
    COOKIE_4_SIDED,
    COOKIE_7_SIDED,
    COOKIE_9_SIDED,
    COOKIE_12_SIDED,
    CLOVER_4_LEAF,
    CLOVER_8_LEAF,
    SUNNY,
    PENTAGON,
    GEM,
    PILL,
    OVAL,
    SQUIRCLE,
    ARCH
}

internal fun buildM3RoundedPolygon(kind: M3ShapeKind): RoundedPolygon {
    val poly = when (kind) {
        M3ShapeKind.CIRCLE -> RoundedPolygon.circle(numVertices = 12, radius = 1f)
        M3ShapeKind.SOFT_BURST -> RoundedPolygon.star(
            numVerticesPerRadius = 10,
            radius = 1f,
            innerRadius = 0.78f,
            rounding = CornerRounding(radius = 0.24f)
        )
        M3ShapeKind.COOKIE_4_SIDED -> RoundedPolygon.star(
            numVerticesPerRadius = 4,
            radius = 1f,
            innerRadius = 0.72f,
            rounding = CornerRounding(radius = 0.36f)
        )
        M3ShapeKind.COOKIE_7_SIDED -> RoundedPolygon.star(
            numVerticesPerRadius = 7,
            radius = 1f,
            innerRadius = 0.78f,
            rounding = CornerRounding(radius = 0.28f)
        )
        M3ShapeKind.COOKIE_9_SIDED -> RoundedPolygon.star(
            numVerticesPerRadius = 9,
            radius = 1f,
            innerRadius = 0.80f,
            rounding = CornerRounding(radius = 0.26f)
        )
        M3ShapeKind.COOKIE_12_SIDED -> RoundedPolygon.star(
            numVerticesPerRadius = 12,
            radius = 1f,
            innerRadius = 0.82f,
            rounding = CornerRounding(radius = 0.22f)
        )
        M3ShapeKind.CLOVER_4_LEAF -> RoundedPolygon.star(
            numVerticesPerRadius = 4,
            radius = 1f,
            innerRadius = 0.56f,
            rounding = CornerRounding(radius = 0.42f)
        )
        M3ShapeKind.CLOVER_8_LEAF -> RoundedPolygon.star(
            numVerticesPerRadius = 8,
            radius = 1f,
            innerRadius = 0.70f,
            rounding = CornerRounding(radius = 0.32f)
        )
        M3ShapeKind.SUNNY -> RoundedPolygon.star(
            numVerticesPerRadius = 8,
            radius = 1f,
            innerRadius = 0.76f,
            rounding = CornerRounding(radius = 0.16f)
        )
        M3ShapeKind.PENTAGON -> RoundedPolygon(
            numVertices = 5,
            radius = 1f,
            rounding = CornerRounding(radius = 0.30f)
        )
        M3ShapeKind.GEM -> RoundedPolygon(
            numVertices = 6,
            radius = 1f,
            rounding = CornerRounding(radius = 0.22f)
        )
        M3ShapeKind.PILL -> RoundedPolygon.pill(width = 1.92f, height = 1.32f)
        M3ShapeKind.OVAL -> RoundedPolygon.pillStar(
            width = 1.85f,
            height = 1.45f,
            numVerticesPerRadius = 8,
            innerRadiusRatio = 0.96f,
            rounding = CornerRounding(radius = 0.4f)
        )
        M3ShapeKind.SQUIRCLE -> RoundedPolygon.rectangle(
            width = 1.82f,
            height = 1.82f,
            rounding = CornerRounding(radius = 0.55f)
        )
        M3ShapeKind.ARCH -> RoundedPolygon(
            numVertices = 4,
            radius = 1f,
            perVertexRounding = listOf(
                CornerRounding(0.24f),
                CornerRounding(0.24f),
                CornerRounding(0.75f),
                CornerRounding(0.75f)
            )
        )
    }
    return poly.normalized()
}

/**
 * M3 Expressive Polygon Emblem / Avatar using authentic shapes from the 35-shape library.
 * Smoothly morphs between [restShape] and [activeShape] with expressive spatial spring physics.
 */
@Composable
fun M3ExpressiveShapeBadge(
    icon: ImageVector,
    shapeKind: M3ShapeKind,
    containerColor: Color,
    iconTint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 20.dp,
    activeShapeKind: M3ShapeKind = M3ShapeKind.CIRCLE,
    morphed: Boolean = false,
    contentDescription: String? = null
) {
    val budget = LocalMotionBudget.current
    val scheme = LocalRevMotionScheme.current
    val animatedContainer by animateColorAsState(
        targetValue = containerColor,
        animationSpec = scheme.defaultEffects(),
        label = "m3_shape_badge_bg"
    )
    val animatedTint by animateColorAsState(
        targetValue = iconTint,
        animationSpec = scheme.defaultEffects(),
        label = "m3_shape_badge_tint"
    )
    val morphFrac by animateFloatAsState(
        targetValue = if (morphed && budget != MotionBudget.Paused) 1f else 0f,
        animationSpec = scheme.fastSpatial(),
        label = "m3_shape_badge_morph"
    )
    val polyA = remember(shapeKind) { buildM3RoundedPolygon(shapeKind) }
    val polyB = remember(activeShapeKind) { buildM3RoundedPolygon(activeShapeKind) }
    val morph = remember(polyA, polyB) { Morph(polyA, polyB) }
    val path = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val dim = this.size.minDimension * 0.94f
            path.reset()
            morph.toPath(morphFrac.coerceIn(0f, 1f), path)
            matrix.reset()
            matrix.setScale(dim, dim)
            matrix.postTranslate((this.size.width - dim) / 2f, (this.size.height - dim) / 2f)
            path.transform(matrix)
            drawPath(path = path.asComposePath(), color = animatedContainer)
        }
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = animatedTint,
            modifier = Modifier.size(iconSize)
        )
    }
}

// ============================================================================
// 2. M3 Expressive Loading Indicator (May 2025 official spec)
//    Token geometry: ContainerHeight/Width = 48.dp (CircleShape), ActiveSize = 38.dp
//    Continuously morphs & rotates across 7 iconic M3 Expressive shapes!
// ============================================================================

private val LoadingSequenceShapes = listOf(
    M3ShapeKind.SOFT_BURST,
    M3ShapeKind.COOKIE_9_SIDED,
    M3ShapeKind.PENTAGON,
    M3ShapeKind.PILL,
    M3ShapeKind.SUNNY,
    M3ShapeKind.COOKIE_4_SIDED,
    M3ShapeKind.OVAL
)

@Composable
fun M3ExpressiveLoadingIndicator(
    modifier: Modifier = Modifier,
    contained: Boolean = false,
    size: Dp = if (contained) 48.dp else 38.dp,
    indicatorColor: Color = MaterialTheme.colorScheme.primary,
    containerColor: Color = MaterialTheme.colorScheme.primaryContainer
) {
    val budget = LocalMotionBudget.current
    val scheme = LocalRevMotionScheme.current
    val polygons = remember { LoadingSequenceShapes.map { buildM3RoundedPolygon(it) } }
    val morphs = remember(polygons) {
        List(polygons.size) { idx ->
            Morph(polygons[idx], polygons[(idx + 1) % polygons.size])
        }
    }

    var currentIndex by remember { mutableIntStateOf(0) }
    val morphProgress = remember { Animatable(0f) }

    LaunchedEffect(budget) {
        if (budget == MotionBudget.Paused) {
            morphProgress.snapTo(0f)
            return@LaunchedEffect
        }
        while (true) {
            morphProgress.snapTo(0f)
            morphProgress.animateTo(
                targetValue = 1f,
                animationSpec = scheme.defaultSpatial()
            )
            currentIndex = (currentIndex + 1) % morphs.size
            delay(140L)
        }
    }

    val rotationDeg = if (budget != MotionBudget.Paused) {
        val infinite = rememberInfiniteTransition(label = "m3_loader_rot")
        val rot by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 4600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "m3_loader_angle"
        )
        rot
    } else {
        0f
    }

    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }
    val activeSize = if (contained) size * (38f / 48f) else size

    Box(
        modifier = modifier
            .size(size)
            .then(
                if (contained) Modifier.clip(CircleShape).background(containerColor) else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(activeSize)) {
            val dim = this.size.minDimension * 0.88f
            val activeMorph = morphs[currentIndex % morphs.size]
            androidPath.reset()
            activeMorph.toPath(morphProgress.value.coerceIn(0f, 1f), androidPath)
            matrix.reset()
            matrix.setScale(dim, dim)
            matrix.postTranslate((this.size.width - dim) / 2f, (this.size.height - dim) / 2f)
            androidPath.transform(matrix)
            rotate(degrees = rotationDeg, pivot = center) {
                drawPath(path = androidPath.asComposePath(), color = indicatorColor)
            }
        }
    }
}

// ============================================================================
// 3. M3 Expressive Wavy Linear & Circular Progress Indicators (Aug 2024 tokens)
//    Linear: ActiveThickness=4dp, WaveAmp=3dp, Wavelength=40dp (20dp indet),
//            TrackActiveSpace=4dp, StopSize=4dp rounded dot at track end.
//    Circular: Size=48dp, ActiveThickness=4dp, WaveAmp=1.6dp, Wavelength=15dp, Gap=4dp.
// ============================================================================

@Composable
fun M3ExpressiveWavyLinearProgress(
    progress: Float?,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    strokeWidth: Dp = 4.dp,
    amplitude: Dp = 3.dp,
    wavelength: Dp = if (progress == null) 20.dp else 40.dp,
    showStopIndicator: Boolean = true,
    animated: Boolean = true
) {
    val budget = LocalMotionBudget.current
    val scheme = LocalRevMotionScheme.current
    val isIndeterminate = progress == null
    val clampedTarget = (progress ?: 0.42f).coerceIn(0f, 1f)
    val smoothProgress by animateFloatAsState(
        targetValue = clampedTarget,
        animationSpec = scheme.defaultSpatial(),
        label = "m3_wavy_linear_prog"
    )

    // Authentic M3 Expressive behavior: wave flattens smoothly at 0% and 100%
    val targetAmpFraction = when {
        isIndeterminate -> 1f
        clampedTarget <= 0.01f || clampedTarget >= 0.99f -> 0f
        else -> 1f
    }
    val ampFraction by animateFloatAsState(
        targetValue = targetAmpFraction,
        animationSpec = scheme.defaultSpatial(),
        label = "m3_wavy_amp_collapse"
    )

    val phase = if (animated && budget != MotionBudget.Paused) {
        val infinite = rememberInfiniteTransition(label = "m3_wavy_linear_phase")
        val shift by infinite.animateFloat(
            initialValue = 0f,
            targetValue = (2f * PI).toFloat(),
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "m3_wave_shift"
        )
        shift
    } else 0f

    val indetOffset = if (isIndeterminate && budget != MotionBudget.Paused) {
        val infinite = rememberInfiniteTransition(label = "m3_wavy_indet")
        val off by infinite.animateFloat(
            initialValue = -0.35f,
            targetValue = 1.05f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1450, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "m3_indet_off"
        )
        off
    } else 0f

    val canvasHeight = (amplitude * 2 + strokeWidth + 2.dp).coerceAtLeast(10.dp)
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(canvasHeight)
    ) {
        val strokePx = strokeWidth.toPx()
        val gapPx = 4.dp.toPx()
        val stopRadius = strokePx / 2f
        val maxAmpPx = amplitude.toPx().coerceAtMost((size.height - strokePx) / 2f) * ampFraction
        val centerY = size.height / 2f
        val wavePx = wavelength.toPx().coerceAtLeast(12f)

        val segStart = if (isIndeterminate) (indetOffset * size.width).coerceIn(0f, size.width) else 0f
        val segEnd = if (isIndeterminate) ((indetOffset + 0.38f) * size.width).coerceIn(0f, size.width) else (size.width * smoothProgress)

        // Inactive leading track (indeterminate only)
        if (isIndeterminate && segStart > gapPx + strokePx) {
            drawLine(
                color = trackColor,
                start = Offset(stopRadius, centerY),
                end = Offset((segStart - gapPx).coerceAtLeast(stopRadius), centerY),
                strokeWidth = strokePx,
                cap = StrokeCap.Round
            )
        }

        // Inactive trailing track with 4dp TrackActiveSpace gap
        val trailingStart = if (segEnd > 1f) (segEnd + gapPx).coerceAtMost(size.width - stopRadius) else stopRadius
        if (trailingStart < size.width - stopRadius) {
            drawLine(
                color = trackColor,
                start = Offset(trailingStart, centerY),
                end = Offset(size.width - stopRadius, centerY),
                strokeWidth = strokePx,
                cap = StrokeCap.Round
            )
        }

        // Stop indicator dot (exact M3 Expressive 4dp StopSize at trailing end of determinate track)
        if (showStopIndicator && !isIndeterminate && clampedTarget < 0.985f) {
            drawCircle(
                color = color,
                radius = stopRadius,
                center = Offset(size.width - stopRadius, centerY)
            )
        }

        // Active sinusoidal wavy stroke
        if (segEnd - segStart > 2f) {
            val path = Path()
            val step = 2.dp.toPx().coerceAtLeast(2f)
            var x = segStart.coerceAtLeast(stopRadius)
            val endX = segEnd.coerceAtMost(size.width - stopRadius)
            var first = true
            while (x <= endX) {
                val distStart = x - segStart
                val distEnd = endX - x
                val env = minOf(distStart / 8f, distEnd / 8f, 1f).coerceIn(0f, 1f)
                val y = centerY + sin((x / wavePx) * 2f * PI.toFloat() - phase) * maxAmpPx * env
                if (first) {
                    path.moveTo(x, y)
                    first = false
                } else {
                    path.lineTo(x, y)
                }
                x += step
            }
            path.lineTo(endX, centerY)
            drawPath(
                path = path,
                color = color,
                style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
    }
}

@Composable
fun M3ExpressiveWavyCircularProgress(
    progress: Float?,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.colorScheme.secondaryContainer,
    strokeWidth: Dp = 4.dp,
    amplitude: Dp = 1.8.dp,
    wavelength: Dp = 15.dp,
    animated: Boolean = true
) {
    val budget = LocalMotionBudget.current
    val scheme = LocalRevMotionScheme.current
    val isIndeterminate = progress == null
    val smoothProgress by animateFloatAsState(
        targetValue = (progress ?: 0.65f).coerceIn(0.02f, 1f),
        animationSpec = scheme.defaultSpatial(),
        label = "m3_wavy_circ_prog"
    )
    val spinDeg = if (animated && budget != MotionBudget.Paused) {
        val infinite = rememberInfiniteTransition(label = "m3_wavy_circ_spin")
        val deg by infinite.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = if (isIndeterminate) 1400 else 3600, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "m3_wavy_circ_angle"
        )
        deg
    } else 0f

    Canvas(modifier = modifier.size(size)) {
        val strokePx = strokeWidth.toPx()
        val ampPx = amplitude.toPx()
        val radius = (this.size.minDimension / 2f) - strokePx - ampPx
        val cx = this.size.width / 2f
        val cy = this.size.height / 2f
        val circumference = (2f * PI.toFloat() * radius).coerceAtLeast(1f)
        val waveCount = (circumference / wavelength.toPx().coerceAtLeast(8f)).toInt().coerceIn(8, 24)
        val gapDeg = ((4.dp.toPx() + strokePx) / circumference) * 360f
        val startAngleDeg = if (isIndeterminate) spinDeg - 90f else -90f
        val sweepDeg = (360f * smoothProgress).coerceIn(8f, 360f)

        // Inactive circular track with 4dp gap on both ends
        val trackSweep = (360f - sweepDeg - gapDeg * 2f).coerceAtLeast(0f)
        if (trackSweep > 2f) {
            drawArc(
                color = trackColor,
                startAngle = startAngleDeg + sweepDeg + gapDeg,
                sweepAngle = trackSweep,
                useCenter = false,
                topLeft = Offset(cx - radius, cy - radius),
                size = Size(radius * 2f, radius * 2f),
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        }

        // Active sinusoidal wavy circular arc
        val steps = (sweepDeg * 1.4f).toInt().coerceIn(24, 360)
        val phaseRad = (spinDeg / 360f) * 2f * PI.toFloat() * 2f
        val activePath = Path()
        for (i in 0..steps) {
            val frac = i.toFloat() / steps
            val angleDeg = startAngleDeg + sweepDeg * frac
            val angleRad = angleDeg * (PI.toFloat() / 180f)
            val env = minOf(frac * 10f, (1f - frac) * 10f, 1f).coerceIn(0f, 1f)
            val r = radius + sin(angleRad * waveCount - phaseRad) * ampPx * env
            val px = cx + r * cos(angleRad)
            val py = cy + r * sin(angleRad)
            if (i == 0) activePath.moveTo(px, py) else activePath.lineTo(px, py)
        }
        drawPath(
            path = activePath,
            color = color,
            style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

// ============================================================================
// 4. M3 Expressive Buttons (CornerFull -> CornerSmall/Medium press morph)
//    ButtonSmall = 40dp, ButtonMedium = 56dp, emphasized labelLarge
// ============================================================================

enum class M3ButtonStyle {
    FILLED,
    TONAL,
    OUTLINED,
    DESTRUCTIVE
}

typealias M3ExpressiveButtonStyle = M3ButtonStyle
typealias M3ExpressiveButtonSize = M3ButtonSize

enum class M3ButtonSize(val height: Dp, val horizontalPadding: Dp, val iconSize: Dp, val pressedRadius: Dp) {
    SMALL(40.dp, 16.dp, 20.dp, 8.dp),
    DEFAULT(48.dp, 20.dp, 20.dp, 10.dp),
    MEDIUM(56.dp, 24.dp, 24.dp, 12.dp)
}

@Composable
fun M3ExpressiveButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    size: M3ButtonSize = M3ButtonSize.DEFAULT,
    style: M3ButtonStyle? = null,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    border: BorderStroke? = null
) {
    val cs = MaterialTheme.colorScheme
    val resolvedContainer = when (style) {
        M3ButtonStyle.FILLED -> cs.primary
        M3ButtonStyle.TONAL -> cs.secondaryContainer
        M3ButtonStyle.OUTLINED -> Color.Transparent
        M3ButtonStyle.DESTRUCTIVE -> cs.error
        null -> containerColor
    }
    val resolvedContent = when (style) {
        M3ButtonStyle.FILLED -> cs.onPrimary
        M3ButtonStyle.TONAL -> cs.onSecondaryContainer
        M3ButtonStyle.OUTLINED -> cs.primary
        M3ButtonStyle.DESTRUCTIVE -> cs.onError
        null -> contentColor
    }
    val resolvedBorder = when {
        border != null -> border
        style == M3ButtonStyle.OUTLINED -> BorderStroke(1.dp, cs.outline)
        else -> null
    }
    val haptics = rememberRevHaptics()
    val scheme = LocalRevMotionScheme.current
    val interaction = remember { MutableInteractionSource() }
    val bg by animateColorAsState(
        targetValue = if (enabled) resolvedContainer else cs.onSurface.copy(alpha = 0.10f),
        animationSpec = scheme.fastEffects(),
        label = "m3_btn_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (enabled) resolvedContent else cs.onSurface.copy(alpha = 0.38f),
        animationSpec = scheme.fastEffects(),
        label = "m3_btn_fg"
    )
    val shape = rememberPressMorphShape(
        source = interaction,
        restRadius = size.height / 2,
        pressedRadius = size.pressedRadius
    )
    Surface(
        onClick = {
            haptics.click()
            onClick()
        },
        enabled = enabled,
        interactionSource = interaction,
        shape = shape,
        color = bg,
        contentColor = fg,
        border = resolvedBorder,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(size.height)
            .pressBounce(interaction, 0.965f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = size.horizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(size.iconSize))
            }
            Text(
                text = text,
                style = MaterialTheme.emphasizedTypography.labelLarge,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

// ============================================================================
// 5. M3 Expressive Split Button (May 2025 official spec)
//    Leading primary action + 2dp inner gap + trailing chevron rotating 180°
// ============================================================================

@Composable
fun M3ExpressiveSplitButton(
    primaryText: String,
    primaryIcon: ImageVector?,
    onPrimaryClick: () -> Unit,
    onTrailingClick: () -> Unit,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    trailingIcon: ImageVector = Icons.Rounded.KeyboardArrowDown,
    trailingContentDescription: String = "More options",
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    height: Dp = 48.dp,
    primaryTag: String = "",
    trailingTag: String = ""
) {
    val haptics = rememberRevHaptics()
    val scheme = LocalRevMotionScheme.current
    val leadSource = remember { MutableInteractionSource() }
    val trailSource = remember { MutableInteractionSource() }
    val leadPressed by leadSource.collectIsPressedAsState()
    val trailPressed by trailSource.collectIsPressedAsState()

    val innerRadiusLead by animateDpAsState(if (leadPressed) 12.dp else 4.dp, scheme.fastSpatial(), label = "split_lead_r")
    val innerRadiusTrail by animateDpAsState(if (trailPressed || expanded) height / 2 else 4.dp, scheme.fastSpatial(), label = "split_trail_r")
    val chevronRot by animateFloatAsState(if (expanded) 180f else 0f, scheme.fastSpatial(), label = "split_chev_rot")

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            onClick = {
                haptics.click()
                onPrimaryClick()
            },
            interactionSource = leadSource,
            shape = RoundedCornerShape(
                topStart = height / 2,
                bottomStart = height / 2,
                topEnd = innerRadiusLead,
                bottomEnd = innerRadiusLead
            ),
            color = containerColor,
            contentColor = contentColor,
            modifier = Modifier
                .weight(1f)
                .height(height)
                .pressBounce(leadSource, 0.97f)
                .then(if (primaryTag.isNotBlank()) Modifier.testTag(primaryTag) else Modifier)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)
            ) {
                if (primaryIcon != null) {
                    Icon(primaryIcon, contentDescription = null, modifier = Modifier.size(20.dp))
                }
                Text(
                    text = primaryText,
                    style = MaterialTheme.emphasizedTypography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Surface(
            onClick = {
                haptics.tick()
                onTrailingClick()
            },
            interactionSource = trailSource,
            shape = RoundedCornerShape(
                topStart = innerRadiusTrail,
                bottomStart = innerRadiusTrail,
                topEnd = height / 2,
                bottomEnd = height / 2
            ),
            color = containerColor,
            contentColor = contentColor,
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .size(width = 50.dp, height = height)
                .pressBounce(trailSource, 0.94f)
                .then(if (trailingTag.isNotBlank()) Modifier.testTag(trailingTag) else Modifier)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = trailingIcon,
                    contentDescription = trailingContentDescription,
                    modifier = Modifier
                        .size(22.dp)
                        .rotate(chevronRot)
                )
            }
        }
    }
}

// ============================================================================
// 6. M3 Expressive Connected Button Group (May 2025 — replaces segmented buttons)
//    2dp BetweenSpace, CornerFull outer corners, 8dp inner unselected corners,
//    Selected segment morphs to full 50% pill via fastSpatial spring!
// ============================================================================

data class M3ConnectedOption(
    val id: String,
    val label: String,
    val icon: ImageVector? = null,
    val tag: String = ""
)

@Composable
fun M3ExpressiveConnectedButtonGroup(
    options: List<M3ConnectedOption>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp
) {
    val cs = MaterialTheme.colorScheme
    val haptics = rememberRevHaptics()
    val scheme = LocalRevMotionScheme.current

    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        options.forEachIndexed { idx, opt ->
            val isSelected = opt.id == selectedId
            val source = remember { MutableInteractionSource() }
            val pressed by source.collectIsPressedAsState()
            val fullR = height / 2
            val isFirst = idx == 0
            val isLast = idx == options.lastIndex

            val startR by animateDpAsState(
                targetValue = when {
                    isFirst -> fullR
                    isSelected -> fullR
                    pressed -> 12.dp
                    else -> 8.dp
                },
                animationSpec = scheme.fastSpatial(),
                label = "cbg_start_$idx"
            )
            val endR by animateDpAsState(
                targetValue = when {
                    isLast -> fullR
                    isSelected -> fullR
                    pressed -> 12.dp
                    else -> 8.dp
                },
                animationSpec = scheme.fastSpatial(),
                label = "cbg_end_$idx"
            )
            val bg by animateColorAsState(
                targetValue = if (isSelected) cs.primaryContainer else cs.surfaceContainerHigh,
                animationSpec = scheme.fastEffects(),
                label = "cbg_bg_$idx"
            )
            val fg by animateColorAsState(
                targetValue = if (isSelected) cs.onPrimaryContainer else cs.onSurfaceVariant,
                animationSpec = scheme.fastEffects(),
                label = "cbg_fg_$idx"
            )

            Surface(
                onClick = {
                    if (!isSelected) haptics.tick()
                    onSelect(opt.id)
                },
                interactionSource = source,
                shape = RoundedCornerShape(
                    topStart = startR,
                    bottomStart = startR,
                    topEnd = endR,
                    bottomEnd = endR
                ),
                color = bg,
                contentColor = fg,
                modifier = Modifier
                    .weight(if (isSelected) 1.12f else 1f)
                    .minimumInteractiveComponentSize()
                    .height(height)
                    .pressBounce(source, 0.96f)
                    .then(if (opt.tag.isNotBlank()) Modifier.testTag(opt.tag) else Modifier)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                ) {
                    val iconVec = if (isSelected) Icons.Rounded.Check else opt.icon
                    if (iconVec != null) {
                        Icon(iconVec, contentDescription = null, modifier = Modifier.size(17.dp))
                    }
                    Text(
                        text = opt.label,
                        style = if (isSelected) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

// ============================================================================
// 7. M3 Expressive Floating Toolbar (May 2025 official spec)
//    64dp height, CornerFull pill, Level 3 elevation (6dp), 16dp margins, 4dp slot gap
// ============================================================================

@Composable
fun M3ExpressiveFloatingToolbar(
    modifier: Modifier = Modifier,
    vibrant: Boolean = false,
    containerColor: Color? = null,
    content: @Composable RowScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val container = containerColor ?: if (vibrant) cs.primaryContainer else cs.surfaceContainerHigh
    val contentCol = if (vibrant) cs.onPrimaryContainer else cs.onSurface
    Surface(
        shape = CircleShape,
        color = container,
        contentColor = contentCol,
        shadowElevation = 6.dp,
        tonalElevation = 3.dp,
        modifier = modifier
            .height(64.dp)
            .widthIn(min = 120.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            content = content
        )
    }
}

// ============================================================================
// 8. M3 Expressive Shorter Flexible Navigation Bar (May 2025 — 64dp)
//    ContainerHeight = 64dp, ActiveIndicator = 56dp x 32dp pill, fastSpatial overshoot,
//    Emphasized Bold label when selected, zero harsh divider.
// ============================================================================

@Composable
fun M3ExpressiveShortNavigationBar(
    tabs: List<FloatingNavTab>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val haptics = rememberRevHaptics()
    val cs = MaterialTheme.colorScheme
    val scheme = LocalRevMotionScheme.current

    Surface(
        modifier = modifier.fillMaxWidth(),
        color = cs.surfaceContainer,
        contentColor = cs.onSurface,
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                .height(64.dp)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            tabs.forEach { tab ->
                val selected = selectedIndex == tab.index
                val pillWidth by animateDpAsState(
                    targetValue = if (selected) 56.dp else 28.dp,
                    animationSpec = scheme.fastSpatial(),
                    label = "m3_nav_pill_w"
                )
                val pillColor by animateColorAsState(
                    targetValue = if (selected) cs.secondaryContainer else Color.Transparent,
                    animationSpec = scheme.defaultEffects(),
                    label = "m3_nav_pill_c"
                )
                val iconTint by animateColorAsState(
                    targetValue = if (selected) cs.onSecondaryContainer else cs.onSurfaceVariant,
                    animationSpec = scheme.defaultEffects(),
                    label = "m3_nav_icon_c"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (selected) cs.onSurface else cs.onSurfaceVariant,
                    animationSpec = scheme.defaultEffects(),
                    label = "m3_nav_label_c"
                )
                val iconScale by animateFloatAsState(
                    targetValue = if (selected) 1.06f else 1f,
                    animationSpec = scheme.fastSpatial(),
                    label = "m3_nav_icon_s"
                )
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
                        .padding(vertical = 6.dp)
                        .testTag(tab.tag),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Box(
                        modifier = Modifier.size(width = 56.dp, height = 32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = pillWidth, height = 32.dp)
                                .clip(CircleShape)
                                .background(pillColor)
                        )
                        Icon(
                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                            contentDescription = tab.label,
                            tint = iconTint,
                            modifier = Modifier
                                .size(24.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                }
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = tab.label,
                        style = (if (selected) MaterialTheme.emphasizedTypography.labelMedium else MaterialTheme.typography.labelMedium).copy(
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

// ============================================================================
// 9. M3 Expressive Contained Search Bar (Feb 2025 — 56dp CircleShape, borderless)
// ============================================================================

@Composable
fun M3ExpressiveSearchTriggerBar(
    placeholder: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null
) {
    val cs = MaterialTheme.colorScheme
    val haptics = rememberRevHaptics()
    val source = remember { MutableInteractionSource() }
    Surface(
        onClick = {
            haptics.click()
            onClick()
        },
        interactionSource = source,
        shape = rememberPressMorphShape(source, restRadius = 28.dp, pressedRadius = 18.dp),
        color = cs.surfaceContainerHigh,
        modifier = modifier
            .fillMaxWidth()
            .height(52.dp)
            .pressBounce(source, 0.985f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = placeholder,
                style = MaterialTheme.typography.bodyLarge,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            trailing?.invoke()
        }
    }
}

// ============================================================================
// 10. M3 Expressive Floating Notification Snackbar Host
// ============================================================================

@Composable
fun M3ExpressiveSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    SnackbarHost(
        hostState = hostState,
        modifier = modifier.padding(horizontal = 16.dp, vertical = 12.dp)
    ) { data: SnackbarData ->
        val msg = data.visuals.message
        val lower = msg.lowercase()
        val isError = lower.contains("fail") || lower.contains("error") || lower.contains("denied") || lower.contains("unable")
        val isSuccess = lower.contains("saved") || lower.contains("copied") || lower.contains("completed") || lower.contains("done") || lower.contains("enabled") || lower.contains("restored") || lower.contains("exported")
        val badgeIcon = when {
            isError -> Icons.Rounded.ErrorOutline
            isSuccess -> Icons.Rounded.CheckCircle
            else -> Icons.Rounded.Info
        }
        val badgeBg = when {
            isError -> vault.dangerContainer
            isSuccess -> vault.verifiedContainer
            else -> cs.primaryContainer
        }
        val badgeFg = when {
            isError -> vault.danger
            isSuccess -> vault.verified
            else -> cs.primary
        }

        Surface(
            shape = RoundedCornerShape(20.dp),
            color = cs.inverseSurface,
            contentColor = cs.inverseOnSurface,
            shadowElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                M3ExpressiveShapeBadge(
                    icon = badgeIcon,
                    shapeKind = if (isError) M3ShapeKind.SOFT_BURST else M3ShapeKind.COOKIE_9_SIDED,
                    containerColor = badgeBg,
                    iconTint = badgeFg,
                    size = 32.dp,
                    iconSize = 16.dp
                )
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.inverseOnSurface,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                data.visuals.actionLabel?.let { actionText ->
                    TextButton(onClick = { data.performAction() }) {
                        Text(
                            text = actionText,
                            style = MaterialTheme.emphasizedTypography.labelLarge,
                            color = cs.inversePrimary
                        )
                    }
                }
            }
        }
    }
}

// ============================================================================
// 11. M3 Expressive Dialog & Bottom Sheet Primitives (28dp ExtraLarge / Drag Handle)
// ============================================================================

@Composable
fun M3ExpressiveDialog(
    title: String,
    onDismiss: () -> Unit,
    icon: ImageVector? = null,
    iconShape: M3ShapeKind = M3ShapeKind.SOFT_BURST,
    iconContainerColor: Color = MaterialTheme.colorScheme.primaryContainer,
    iconTint: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    confirmLabel: String,
    onConfirm: () -> Unit,
    confirmDestructive: Boolean = false,
    dismissLabel: String? = "Cancel",
    confirmTag: String = "",
    body: @Composable ColumnScope.() -> Unit
) {
    val cs = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = cs.surfaceContainerHigh,
        tonalElevation = 6.dp,
        icon = icon?.let { vec ->
            {
                M3ExpressiveShapeBadge(
                    icon = vec,
                    shapeKind = iconShape,
                    containerColor = iconContainerColor,
                    iconTint = iconTint,
                    size = 52.dp,
                    iconSize = 24.dp
                )
            }
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.emphasizedTypography.headlineSmall,
                color = cs.onSurface
            )
        },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                content = body
            )
        },
        confirmButton = {
            M3ExpressiveButton(
                text = confirmLabel,
                onClick = onConfirm,
                size = M3ButtonSize.SMALL,
                containerColor = if (confirmDestructive) cs.errorContainer else cs.primary,
                contentColor = if (confirmDestructive) cs.onErrorContainer else cs.onPrimary,
                modifier = if (confirmTag.isNotBlank()) Modifier.testTag(confirmTag) else Modifier
            )
        },
        dismissButton = dismissLabel?.let { lbl ->
            {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = lbl,
                        style = MaterialTheme.emphasizedTypography.labelLarge
                    )
                }
            }
        }
    )
}

@Composable
fun M3ExpressiveSheetDragHandle(modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(width = 32.dp, height = 4.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f))
        )
    }
}
