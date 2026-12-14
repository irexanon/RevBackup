package com.revbackup.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Reusable A–Z vertical scrub rail with a floating letter indicator pill for long LazyColumns.
 */
@Composable
fun BoxScope.AlphabetFastScroller(
    listState: LazyListState,
    itemLabels: List<String>,
    headerItemCount: Int = 0,
    modifier: Modifier = Modifier
) {
    if (itemLabels.size < 18) return

    val indexMap = remember(itemLabels) {
        val map = linkedMapOf<Char, Int>()
        itemLabels.forEachIndexed { idx, raw ->
            val ch = raw.trim().firstOrNull()?.uppercaseChar() ?: '#'
            val key = if (ch in 'A'..'Z') ch else '#'
            if (!map.containsKey(key)) map[key] = idx
        }
        map
    }
    val letters = remember(indexMap) { indexMap.keys.toList() }
    if (letters.size < 4) return

    val scope = rememberCoroutineScope()
    var railHeightPx by remember { mutableFloatStateOf(1f) }
    var activeLetter by remember { mutableStateOf<Char?>(null) }

    fun jumpToY(y: Float) {
        val frac = (y / railHeightPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
        val letterIdx = ((frac * (letters.size - 1)).toInt()).coerceIn(0, letters.lastIndex)
        val ch = letters[letterIdx]
        activeLetter = ch
        val targetItem = (indexMap[ch] ?: 0) + headerItemCount
        scope.launch {
            listState.scrollToItem(targetItem.coerceAtLeast(0))
        }
    }

    AnimatedVisibility(
        visible = activeLetter != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(end = 44.dp)
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            modifier = Modifier.size(56.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = activeLetter?.toString().orEmpty(),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }
    }

    Column(
        modifier = modifier
            .align(Alignment.CenterEnd)
            .padding(end = 2.dp, top = 48.dp, bottom = 72.dp)
            .fillMaxHeight()
            .width(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(
                MaterialTheme.colorScheme.surfaceContainerHighest.copy(
                    alpha = if (activeLetter != null) 0.85f else 0.42f
                )
            )
            .onSizeChanged { railHeightPx = it.height.toFloat().coerceAtLeast(1f) }
            .pointerInput(letters) {
                detectVerticalDragGestures(
                    onDragStart = { offset -> jumpToY(offset.y) },
                    onVerticalDrag = { change, _ ->
                        change.consume()
                        jumpToY(change.position.y)
                    },
                    onDragEnd = { activeLetter = null },
                    onDragCancel = { activeLetter = null }
                )
            }
            .testTag("alphabet_fast_scroller"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly
    ) {
        letters.forEach { ch ->
            val isSelected = activeLetter == ch
            Text(
                text = ch.toString(),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}

/**
 * Lightweight animated shimmer placeholder for async size calculations & loading cards.
 */
@Composable
fun ShimmerBlock(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(8.dp)
) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val shift by transition.animateFloat(
        initialValue = -200f,
        targetValue = 600f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_shift"
    )
    val base = MaterialTheme.colorScheme.surfaceContainerHighest
    val highlight = MaterialTheme.colorScheme.surfaceContainerLow
    val brush = Brush.linearGradient(
        colors = listOf(base, highlight, base),
        start = Offset(shift, 0f),
        end = Offset(shift + 220f, 80f)
    )
    Box(
        modifier = modifier
            .clip(shape)
            .background(brush)
    )
}
