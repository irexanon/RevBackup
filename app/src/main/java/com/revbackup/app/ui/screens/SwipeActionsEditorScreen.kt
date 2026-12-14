package com.revbackup.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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

/**
 * Interactive editor for customizing bi-directional app row swipe actions (up to 2 slots per side)
 * with a live preview card.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SwipeActionsEditorScreen(
    leftActions: List<AppSwipeAction>,
    rightActions: List<AppSwipeAction>,
    onSave: (List<AppSwipeAction>, List<AppSwipeAction>) -> Unit,
    onBack: () -> Unit
) {
    var leftPrimary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(0) { AppSwipeAction.BACKUP }) }
    var leftSecondary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(1) { AppSwipeAction.LABELS }) }
    var rightPrimary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(0) { AppSwipeAction.RESTORE }) }
    var rightSecondary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(1) { AppSwipeAction.FAVORITE }) }
    var previewDirection by remember { mutableStateOf(0) } // -1 = swiped left, 0 = centered, 1 = swiped right

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Swipe Actions") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("swipe_editor_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            onSave(
                                listOf(leftPrimary, leftSecondary),
                                listOf(rightPrimary, rightSecondary)
                            )
                            onBack()
                        },
                        modifier = Modifier.testTag("swipe_editor_save")
                    ) {
                        Text("Save", fontWeight = FontWeight.SemiBold)
                    }
                }
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            "Live Interactive Preview",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            if (previewDirection == 1) {
                                SwipePreviewActionRow(listOf(rightPrimary, rightSecondary).filter { it != AppSwipeAction.NONE })
                            }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.weight(1f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Icon(Icons.Rounded.Apps, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Column {
                                        Text("Sample App", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("com.example.sample · 2 backups", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                            if (previewDirection == -1) {
                                SwipePreviewActionRow(listOf(leftPrimary, leftSecondary).filter { it != AppSwipeAction.NONE })
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = previewDirection == 1,
                                onClick = { previewDirection = if (previewDirection == 1) 0 else 1 },
                                label = { Text("Preview Swipe Right") }
                            )
                            FilterChip(
                                selected = previewDirection == -1,
                                onClick = { previewDirection = if (previewDirection == -1) 0 else -1 },
                                label = { Text("Preview Swipe Left") }
                            )
                        }
                    }
                }
            }

            item {
                SwipeSlotSection(
                    title = "Swipe Left (Reveals Right Side)",
                    subtitle = "Choose up to 2 quick actions shown when swiping an app left.",
                    primary = leftPrimary,
                    secondary = leftSecondary,
                    onPrimaryChange = { leftPrimary = it },
                    onSecondaryChange = { leftSecondary = it }
                )
            }

            item {
                SwipeSlotSection(
                    title = "Swipe Right (Reveals Left Side)",
                    subtitle = "Choose up to 2 quick actions shown when swiping an app right.",
                    primary = rightPrimary,
                    secondary = rightSecondary,
                    onPrimaryChange = { rightPrimary = it },
                    onSecondaryChange = { rightSecondary = it }
                )
            }
        }
    }
}

@Composable
private fun SwipePreviewActionRow(actions: List<AppSwipeAction>) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(horizontal = 6.dp)
    ) {
        if (actions.isEmpty()) {
            Text("Disabled", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            actions.forEach { act ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(swipeActionIcon(act), contentDescription = act.label, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(act.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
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
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            Text("Primary Action", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AppSwipeAction.entries.forEach { opt ->
                    FilterChip(
                        selected = primary == opt,
                        onClick = { onPrimaryChange(opt) },
                        leadingIcon = { Icon(swipeActionIcon(opt), contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text(opt.label) }
                    )
                }
            }

            Text("Secondary Action", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
