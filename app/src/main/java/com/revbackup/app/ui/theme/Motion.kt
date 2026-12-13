package com.revbackup.app.ui.theme

import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset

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
