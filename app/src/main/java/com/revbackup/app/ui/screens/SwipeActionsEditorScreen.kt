package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Launch
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.ui.components.*

/**
 * Interactive editor for customizing bi-directional app row swipe actions (up to 2 buttons per side)
 * with an animated live preview.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SwipeActionsEditorScreen(
    leftActions: List<AppSwipeAction>,
    rightActions: List<AppSwipeAction>,
    onSave: (List<AppSwipeAction>, List<AppSwipeAction>) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    var leftPrimary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(0) { AppSwipeAction.BACKUP }) }
    var leftSecondary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(1) { AppSwipeAction.LABELS }) }
    var rightPrimary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(0) { AppSwipeAction.RESTORE }) }
    var rightSecondary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(1) { AppSwipeAction.FAVORITE }) }
    var previewDirection by remember { mutableStateOf(-1) } // -1 = swiped left, 0 = centered, 1 = swiped right

    val saveChanges = {
        onSave(listOf(leftPrimary, leftSecondary), listOf(rightPrimary, rightSecondary))
        onBack()
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Swipe actions",
                subtitle = "Quick buttons when swiping app rows",
                onBack = onBack,
                actions = {
                    FilledTonalButton(
                        onClick = saveChanges,
                        shape = CircleShape,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .testTag("swipe_editor_save")
                    ) {
                        Text("Save")
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                VaultCard(containerColor = cs.surfaceContainerLow) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Live preview", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        TextButton(
                            onClick = {
                                leftPrimary = AppSwipeAction.BACKUP
                                leftSecondary = AppSwipeAction.LABELS
                                rightPrimary = AppSwipeAction.RESTORE
                                rightSecondary = AppSwipeAction.FAVORITE
                            }
                        ) {
                            Text("Reset defaults")
                        }
                    }

                    val rightList = listOf(rightPrimary, rightSecondary).filter { it != AppSwipeAction.NONE }
                    val leftList = listOf(leftPrimary, leftSecondary).filter { it != AppSwipeAction.NONE }
                    val offsetX by animateDpAsState(
                        targetValue = when (previewDirection) {
                            1 -> (rightList.size * 68).dp
                            -1 -> -(leftList.size * 68).dp
                            else -> 0.dp
                        },
                        label = "swipe_preview_offset"
                    )

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(68.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(cs.surfaceContainerHighest),
                        contentAlignment = Alignment.Center
                    ) {
                        // Left reveal (from swipe right)
                        Row(
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SwipePreviewActionRow(rightList)
                        }
                        // Right reveal (from swipe left)
                        Row(
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .padding(horizontal = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SwipePreviewActionRow(leftList)
                        }
                        // Foreground sample row
                        Surface(
                            modifier = Modifier
                                .fillMaxSize()
                                .offset(x = offsetX),
                            shape = RoundedCornerShape(18.dp),
                            color = cs.surface,
                            tonalElevation = 1.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(cs.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(Icons.Rounded.Apps, contentDescription = null, tint = cs.onPrimaryContainer)
                                }
                                Column {
                                    Text("Sample App", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                    Text("2 backups · 48 MB", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = previewDirection == 1,
                            onClick = { previewDirection = if (previewDirection == 1) 0 else 1 },
                            label = { Text("Swipe right") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = previewDirection == 0,
                            onClick = { previewDirection = 0 },
                            label = { Text("Centered") },
                            modifier = Modifier.weight(1f)
                        )
                        FilterChip(
                            selected = previewDirection == -1,
                            onClick = { previewDirection = if (previewDirection == -1) 0 else -1 },
                            label = { Text("Swipe left") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            item {
                SwipeSlotSection(
                    title = "Swipe left",
                    subtitle = "Up to 2 quick buttons revealed on the right side of an app row",
                    primary = leftPrimary,
                    secondary = leftSecondary,
                    onPrimaryChange = { leftPrimary = it },
                    onSecondaryChange = { leftSecondary = it }
                )
            }

            item {
                SwipeSlotSection(
                    title = "Swipe right",
                    subtitle = "Up to 2 quick buttons revealed on the left side of an app row",
                    primary = rightPrimary,
                    secondary = rightSecondary,
                    onPrimaryChange = { rightPrimary = it },
                    onSecondaryChange = { rightSecondary = it }
                )
            }

            item { Spacer(Modifier.navigationBarsPadding()) }
        }
    }
}

@Composable
private fun SwipePreviewActionRow(actions: List<AppSwipeAction>) {
    val cs = MaterialTheme.colorScheme
    if (actions.isEmpty()) {
        Text("Off", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
    } else {
        actions.forEachIndexed { idx, act ->
            val bg = if (idx == 0) cs.primaryContainer else cs.secondaryContainer
            val fg = if (idx == 0) cs.onPrimaryContainer else cs.onSecondaryContainer
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = bg,
                modifier = Modifier.size(width = 60.dp, height = 52.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(swipeActionIcon(act), contentDescription = act.label, modifier = Modifier.size(18.dp), tint = fg)
                    Text(act.label, style = MaterialTheme.typography.labelSmall, color = fg, maxLines = 1)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwipeSlotSection(
    title: String,
    subtitle: String,
    primary: AppSwipeAction,
    secondary: AppSwipeAction,
    onPrimaryChange: (AppSwipeAction) -> Unit,
    onSecondaryChange: (AppSwipeAction) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    VaultCard(containerColor = cs.surfaceContainerLow) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }

        Text("First button", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.primary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppSwipeAction.entries.forEach { opt ->
                FilterChip(
                    selected = primary == opt,
                    onClick = { onPrimaryChange(opt) },
                    leadingIcon = { Icon(swipeActionIcon(opt), contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(opt.label) }
                )
            }
        }

        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

        Text("Second button", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = cs.primary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            AppSwipeAction.entries.forEach { opt ->
                FilterChip(
                    selected = secondary == opt,
                    onClick = { onSecondaryChange(opt) },
                    leadingIcon = { Icon(swipeActionIcon(opt), contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(opt.label) }
                )
            }
        }
    }
}

fun swipeActionIcon(action: AppSwipeAction): ImageVector = when (action) {
    AppSwipeAction.BACKUP -> Icons.Rounded.Backup
    AppSwipeAction.RESTORE -> Icons.Rounded.Restore
    AppSwipeAction.LAUNCH -> Icons.AutoMirrored.Rounded.Launch
    AppSwipeAction.LABELS -> Icons.Rounded.Label
    AppSwipeAction.FAVORITE -> Icons.Rounded.Star
    AppSwipeAction.DETAILS -> Icons.Rounded.Info
    AppSwipeAction.NONE -> Icons.Rounded.DoNotDisturbOn
}
