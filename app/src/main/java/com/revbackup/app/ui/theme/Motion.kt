package com.revbackup.app.ui.theme

import android.graphics.Matrix
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.graphics.shapes.CornerRounding
import androidx.graphics.shapes.Morph
import androidx.graphics.shapes.RoundedPolygon
import androidx.graphics.shapes.circle
import androidx.graphics.shapes.star
import androidx.graphics.shapes.toPath
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Global motion level allowing Reduce Motion accessibility & battery conservation. */
enum class MotionBudget {
    Full,
    Throttled,
    Paused
}

val LocalMotionBudget = staticCompositionLocalOf { MotionBudget.Full }
val LocalHapticsEnabled = staticCompositionLocalOf { true }

/**
 * Layered haptic feedback helper inspired by ZedSecure's tactile palette:
 * uses Android API 30+ View constants (CONFIRM, REJECT, CLOCK_TICK) when enabled,
 * falling back cleanly to Compose HapticFeedback.
 */
@Immutable
class RevHaptics(
    private val view: View,
    private val composeHaptics: HapticFeedback,
    private val enabled: Boolean
) {
    fun tick() {
        if (!enabled) return
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } else {
            false
        }
        if (!ok) composeHaptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun click() {
        if (!enabled) return
        val ok = view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (!ok) composeHaptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
    }

    fun confirm() {
        if (!enabled) return
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        } else {
            false
        }
        if (!ok) composeHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun reject() {
        if (!enabled) return
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.REJECT)
        } else {
            false
        }
        if (!ok) composeHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun heavy() {
        if (!enabled) return
        composeHaptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }
}

@Composable
fun rememberRevHaptics(): RevHaptics {
    val view = LocalView.current
    val haptics = LocalHapticFeedback.current
    val enabled = LocalHapticsEnabled.current
    return remember(view, haptics, enabled) { RevHaptics(view, haptics, enabled) }
}

/**
 * Tactile press squash/bounce modifier respecting MotionBudget.
 * Pass the exact MutableInteractionSource bound to clickable/Surface/Button.
 */
fun Modifier.pressBounce(
    source: MutableInteractionSource,
    scaleDown: Float = 0.968f
): Modifier = composed {
    val budget = LocalMotionBudget.current
    val pressed by source.collectIsPressedAsState()
    val target = if (pressed && budget != MotionBudget.Paused) scaleDown else 1f
    val scale by animateFloatAsState(
        targetValue = target,
        animationSpec = spring(
            dampingRatio = 0.62f,
            stiffness = Spring.StiffnessMedium
        ),
        label = "press_bounce_scale"
    )
    graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/** Expressive corner-radius morph on press (e.g. 24dp -> 32dp capsule on buttons/pills). */
@Composable
fun rememberPressMorphShape(
    source: MutableInteractionSource,
    restRadius: Dp = 20.dp,
    pressedRadius: Dp = 30.dp
): Shape {
    val budget = LocalMotionBudget.current
    val pressed by source.collectIsPressedAsState()
    val radius by animateDpAsState(
        targetValue = if (pressed && budget != MotionBudget.Paused) pressedRadius else restRadius,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "press_corner_radius"
    )
    return RoundedCornerShape(radius)
}

/**
 * M3 Expressive morphing polygon badge powered by androidx.graphics:graphics-shapes
 * (`RoundedPolygon` + `Morph`), smoothly interpolating between circular & scalloped star geometry.
 */
@Composable
fun MorphingPolygonBadge(
    icon: ImageVector,
    containerColor: Color,
    iconTint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 22.dp,
    lobes: Int = 12,
    morphActive: Boolean = true,
    contentDescription: String? = null
) {
    val budget = LocalMotionBudget.current
    val morphFraction by animateFloatAsState(
        targetValue = if (morphActive) 1f else 0f,
        animationSpec = if (budget == MotionBudget.Paused) tween(0) else spring(
            dampingRatio = 0.62f,
            stiffness = 260f
        ),
        label = "polygon_morph_fraction"
    )

    val unitStart = remember(lobes) {
        RoundedPolygon.circle(numVertices = lobes.coerceAtLeast(8), radius = 1f)
    }
    val unitEnd = remember(lobes) {
        RoundedPolygon.star(
            numVerticesPerRadius = lobes.coerceIn(4, 16),
            radius = 1f,
            innerRadius = if (lobes <= 4) 0.72f else 0.80f,
            rounding = CornerRounding(radius = if (lobes <= 4) 0.34f else 0.24f)
        )
    }
    val morph = remember(unitStart, unitEnd) { Morph(unitStart, unitEnd) }
    val androidPath = remember { android.graphics.Path() }
    val matrix = remember { Matrix() }

    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val half = this.size.minDimension / 2f
            val r = half * 0.96f
            androidPath.reset()
            morph.toPath(morphFraction.coerceIn(0f, 1f), androidPath)
            matrix.reset()
            matrix.setScale(r, r)
            matrix.postTranslate(this.size.width / 2f, this.size.height / 2f)
            androidPath.transform(matrix)
            drawPath(path = androidPath.asComposePath(), color = containerColor)
        }
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(iconSize)
        )
    }
}

/**
 * Radial celebration confetti burst (inspired by ZedSecure's CelebrationBurst)
 * shown briefly when a backup/restore/verify completes cleanly.
 */
@Composable
fun CelebrationBurst(
    trigger: Boolean,
    primaryColor: Color,
    secondaryColor: Color = primaryColor,
    tertiaryColor: Color = primaryColor.copy(alpha = 0.75f),
    modifier: Modifier = Modifier
) {
    val budget = LocalMotionBudget.current
    val progress = remember { Animatable(0f) }

    LaunchedEffect(trigger, budget) {
        if (trigger && budget != MotionBudget.Paused) {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 920, easing = FastOutSlowInEasing)
            )
        } else if (!trigger) {
            progress.snapTo(0f)
        }
    }

    val t = progress.value
    if (t <= 0f || t >= 1f || budget == MotionBudget.Paused) return

    val palette = remember(primaryColor, secondaryColor, tertiaryColor) {
        listOf(primaryColor, secondaryColor, tertiaryColor, primaryColor.copy(alpha = 0.85f))
    }

    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val maxRadius = size.minDimension * 0.48f
        val count = 16
        val alpha = (1f - t).coerceIn(0f, 1f)

        for (i in 0 until count) {
            val baseAngle = (i.toFloat() / count) * (2f * PI.toFloat()) - (PI.toFloat() / 2f)
            val jitter = if (i % 2 == 0) 0.08f else -0.06f
            val angle = baseAngle + jitter
            val dist = maxRadius * (0.24f + 0.76f * t) * (if (i % 3 == 0) 1.0f else 0.78f)
            val px = cx + cos(angle) * dist
            val py = cy + sin(angle) * dist
            val dotRadius = (if (i % 2 == 0) 4.5.dp else 3.2.dp).toPx() * (1f - t * 0.45f)
            drawCircle(
                color = palette[i % palette.size].copy(alpha = alpha * 0.9f),
                radius = dotRadius.coerceAtLeast(1f),
                center = Offset(px, py)
            )
        }
    }
}

/**
 * Material 3 expressive motion tokens. Spatial springs (position, size, shape) may overshoot;
 * effects springs (color, alpha) never do.
 */
object RevMotion {
    fun <T> fastSpatial(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.6f, stiffness = 800f)
    fun <T> defaultSpatial(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)
    fun <T> slowSpatial(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.8f, stiffness = 200f)
    fun <T> fastEffects(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 3800f)
    fun <T> defaultEffects(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 1600f)

    /** Forward / backward navigation between hierarchy levels (shared X axis). */
    fun sharedAxisX(forward: Boolean): ContentTransform {
        val dir = if (forward) 1 else -1
        return (slideInHorizontally(defaultSpatial<IntOffset>()) { dir * it / 5 } + fadeIn(defaultEffects())) togetherWith
            (slideOutHorizontally(defaultSpatial<IntOffset>()) { -dir * it / 5 } + fadeOut(fastEffects()))
    }

    /** Switching between peer destinations. */
    fun fadeThrough(): ContentTransform =
        (fadeIn(defaultEffects()) + scaleIn(defaultSpatial(), initialScale = 0.96f)) togetherWith
            fadeOut(fastEffects())

    /** A full-screen task surface rising over the current one, and leaving downwards. */
    fun riseIn(): ContentTransform =
        (slideInVertically(defaultSpatial<IntOffset>()) { it / 6 } + fadeIn(defaultEffects())) togetherWith
            fadeOut(fastEffects())

    fun sinkOut(): ContentTransform =
        fadeIn(defaultEffects()) togetherWith
            (slideOutVertically(defaultSpatial<IntOffset>()) { it / 6 } + fadeOut(fastEffects()))
}
