package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.app.data.preferences.AppSwipeAction
import com.revbackup.app.ui.components.SubScreenTopBar

private val SWIPE_DIALOG_OPTIONS: List<AppSwipeAction> = listOf(
    AppSwipeAction.NONE,
    AppSwipeAction.LAUNCH,
    AppSwipeAction.ENABLE_DISABLE,
    AppSwipeAction.UNINSTALL,
    AppSwipeAction.FORCE_STOP,
    AppSwipeAction.PLAY_STORE,
    AppSwipeAction.CLEAR_DATA,
    AppSwipeAction.APP_INFO,
    AppSwipeAction.SHARE_APK,
    AppSwipeAction.BACKUP,
    AppSwipeAction.RESTORE,
    AppSwipeAction.LABELS
)

private enum class SwipeSlotTarget(val dialogTitle: String) {
    RIGHT_PRIMARY("Right swipe · Primary action"),
    RIGHT_SECONDARY("Right swipe · Secondary action"),
    LEFT_PRIMARY("Left swipe · Primary action"),
    LEFT_SECONDARY("Left swipe · Secondary action")
}

@Composable
fun SwipeActionsEditorScreen(
    leftActions: List<AppSwipeAction>,
    rightActions: List<AppSwipeAction>,
    onSave: (List<AppSwipeAction>, List<AppSwipeAction>) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme

    var rightPrimary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(0) { AppSwipeAction.NONE }) }
    var rightSecondary by remember(rightActions) { mutableStateOf(rightActions.getOrElse(1) { AppSwipeAction.NONE }) }
    var leftPrimary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(0) { AppSwipeAction.NONE }) }
    var leftSecondary by remember(leftActions) { mutableStateOf(leftActions.getOrElse(1) { AppSwipeAction.NONE }) }
    var activePicker by remember { mutableStateOf<SwipeSlotTarget?>(null) }

    fun persist(rp: AppSwipeAction, rs: AppSwipeAction, lp: AppSwipeAction, ls: AppSwipeAction) {
        onSave(listOf(lp, ls), listOf(rp, rs))
    }

    Scaffold(
        containerColor = cs.background,
        topBar = {
            SubScreenTopBar(
                title = "Swipe actions",
                onBack = onBack,
                actions = {
                    TextButton(
                        onClick = {
                            rightPrimary = AppSwipeAction.NONE
                            rightSecondary = AppSwipeAction.NONE
                            leftPrimary = AppSwipeAction.NONE
                            leftSecondary = AppSwipeAction.NONE
                            persist(
                                AppSwipeAction.NONE,
                                AppSwipeAction.NONE,
                                AppSwipeAction.NONE,
                                AppSwipeAction.NONE
                            )
                        },
                        modifier = Modifier.testTag("swipe_reset_button")
                    ) {
                        Text(
                            text = "RESET",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.primary
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = navBottom + 24.dp)
                .testTag("swipe_actions_editor_screen"),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Text(
                text = "Choose up to two actions for each swipe direction",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 4.dp)
            )

            SwipeDirectionBlock(
                title = "Right swipe",
                isRightSwipe = true,
                primary = rightPrimary,
                secondary = rightSecondary,
                onClickPrimary = { activePicker = SwipeSlotTarget.RIGHT_PRIMARY },
                onClickSecondary = { activePicker = SwipeSlotTarget.RIGHT_SECONDARY }
            )

            SwipeDirectionBlock(
                title = "Left swipe",
                isRightSwipe = false,
                primary = leftPrimary,
                secondary = leftSecondary,
                onClickPrimary = { activePicker = SwipeSlotTarget.LEFT_PRIMARY },
                onClickSecondary = { activePicker = SwipeSlotTarget.LEFT_SECONDARY }
            )

            Spacer(Modifier.height(12.dp))
        }
    }

    activePicker?.let { target ->
        val currentSelection = when (target) {
            SwipeSlotTarget.RIGHT_PRIMARY -> rightPrimary
            SwipeSlotTarget.RIGHT_SECONDARY -> rightSecondary
            SwipeSlotTarget.LEFT_PRIMARY -> leftPrimary
            SwipeSlotTarget.LEFT_SECONDARY -> leftSecondary
        }
        var tempSelection by remember(target, currentSelection) { mutableStateOf(currentSelection) }

        AlertDialog(
            onDismissRequest = { activePicker = null },
            title = {
                Text(
                    text = target.dialogTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                LazyColumn(
                    modifier = Modifier
                        .heightIn(max = 400.dp)
                        .selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(SWIPE_DIALOG_OPTIONS, key = { it.name }) { opt ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .selectable(
                                    selected = tempSelection == opt,
                                    onClick = { tempSelection = opt },
                                    role = Role.RadioButton
                                )
                                .padding(horizontal = 6.dp, vertical = 10.dp)
                                .testTag("swipe_opt_${opt.name}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            RadioButton(
                                selected = tempSelection == opt,
                                onClick = null,
                                colors = RadioButtonDefaults.colors(selectedColor = cs.primary)
                            )
                            Text(
                                text = opt.label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = cs.onSurface
                            )
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { activePicker = null }) {
                    Text("Cancel")
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        when (target) {
                            SwipeSlotTarget.RIGHT_PRIMARY -> rightPrimary = tempSelection
                            SwipeSlotTarget.RIGHT_SECONDARY -> rightSecondary = tempSelection
                            SwipeSlotTarget.LEFT_PRIMARY -> leftPrimary = tempSelection
                            SwipeSlotTarget.LEFT_SECONDARY -> leftSecondary = tempSelection
                        }
                        persist(rightPrimary, rightSecondary, leftPrimary, leftSecondary)
                        activePicker = null
                    },
                    modifier = Modifier.testTag("swipe_dialog_ok")
                ) {
                    Text("OK", fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
}

@Composable
private fun SwipeDirectionBlock(
    title: String,
    isRightSwipe: Boolean,
    primary: AppSwipeAction,
    secondary: AppSwipeAction,
    onClickPrimary: () -> Unit,
    onClickSecondary: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val activeActions = listOf(primary, secondary).filter { it != AppSwipeAction.NONE }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = cs.primary,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        // Skeleton preview card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cs.surfaceContainerHigh,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (isRightSwipe && activeActions.isNotEmpty()) {
                    SwipePreviewActionBadges(activeActions)
                }
                // App row placeholder skeleton
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = cs.surfaceContainerLow,
                    modifier = Modifier.weight(1f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(cs.onSurface.copy(alpha = 0.14f))
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.55f)
                                    .height(10.dp)
                                    .clip(CircleShape)
                                    .background(cs.onSurface.copy(alpha = 0.18f))
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.82f)
                                    .height(8.dp)
                                    .clip(CircleShape)
                                    .background(cs.onSurface.copy(alpha = 0.1f))
                            )
                        }
                    }
                }
                if (!isRightSwipe && activeActions.isNotEmpty()) {
                    SwipePreviewActionBadges(activeActions)
                }
            }
        }

        // Connected 2-row Primary / Secondary selector card
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = cs.surfaceContainerLow,
            border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column {
                SwipeSlotRow(
                    label = "Primary action",
                    value = primary.label,
                    onClick = onClickPrimary
                )
                HorizontalDivider(
                    color = cs.outlineVariant.copy(alpha = 0.3f),
                    thickness = 0.5.dp,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                SwipeSlotRow(
                    label = "Secondary action",
                    value = secondary.label,
                    onClick = onClickSecondary
                )
            }
        }
    }
}

@Composable
private fun SwipePreviewActionBadges(actions: List<AppSwipeAction>) {
    val cs = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        actions.forEachIndexed { idx, act ->
            val container = if (idx == 0) cs.primary else cs.secondary
            val tint = if (idx == 0) cs.onPrimary else cs.onSecondary
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = container,
                modifier = Modifier.size(40.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = swipeActionIcon(act),
                        contentDescription = act.label,
                        tint = tint,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SwipeSlotRow(
    label: String,
    value: String,
    onClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 15.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = cs.onSurface
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                color = if (value == "None") cs.onSurfaceVariant else cs.primary,
                fontWeight = if (value == "None") FontWeight.Normal else FontWeight.Medium
            )
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = cs.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

fun swipeActionIcon(action: AppSwipeAction): ImageVector = when (action) {
    AppSwipeAction.NONE -> Icons.Rounded.DoNotDisturbOn
    AppSwipeAction.LAUNCH -> Icons.AutoMirrored.Rounded.Launch
    AppSwipeAction.ENABLE_DISABLE -> Icons.Rounded.AcUnit
    AppSwipeAction.UNINSTALL -> Icons.Rounded.DeleteOutline
    AppSwipeAction.FORCE_STOP -> Icons.Rounded.StopCircle
    AppSwipeAction.PLAY_STORE -> Icons.Rounded.Shop
    AppSwipeAction.CLEAR_DATA -> Icons.Rounded.CleaningServices
    AppSwipeAction.APP_INFO -> Icons.Rounded.Info
    AppSwipeAction.SHARE_APK -> Icons.Rounded.Share
    AppSwipeAction.BACKUP -> Icons.Rounded.Backup
    AppSwipeAction.RESTORE -> Icons.Rounded.Restore
    AppSwipeAction.LABELS -> Icons.Rounded.Label
    AppSwipeAction.FAVORITE -> Icons.Rounded.Star
    AppSwipeAction.DETAILS -> Icons.Rounded.Info
}
