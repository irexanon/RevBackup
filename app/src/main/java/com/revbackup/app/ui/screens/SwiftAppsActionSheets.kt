package com.revbackup.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.revbackup.app.ui.components.AppIconBadge
import com.revbackup.app.ui.components.M3ButtonSize
import com.revbackup.app.ui.components.M3ExpressiveButton
import com.revbackup.app.ui.components.M3ExpressiveSheetDragHandle
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberPressMorphShape
import com.revbackup.app.ui.viewmodel.AppFilter
import com.revbackup.app.ui.viewmodel.AppSortOrder
import com.revbackup.app.ui.viewmodel.AppsUiState
import com.revbackup.app.ui.viewmodel.FavoritesFilter
import com.revbackup.app.ui.viewmodel.LabelsFilter
import com.revbackup.core.model.AndroidUser
import com.revbackup.core.model.AppEntry

/**
 * Swift Backup 1:1 Combined Sort + Filter Bottom Sheet (opens fully expanded).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SwiftSortFilterBottomSheet(
    state: AppsUiState,
    allTags: List<String>,
    users: List<AndroidUser>,
    onApply: (
        filter: AppFilter,
        sortOrder: AppSortOrder,
        sortAscending: Boolean,
        favoritesFilter: FavoritesFilter,
        labelsFilter: LabelsFilter,
        selectedLabels: Set<String>,
        selectedUserId: Int
    ) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var draftSort by remember(state.sortOrder) { mutableStateOf(state.sortOrder) }
    var draftAsc by remember(state.sortAscending) { mutableStateOf(state.sortAscending) }
    var draftFilter by remember(state.filter) { mutableStateOf(state.filter) }
    var draftFav by remember(state.favoritesFilter) { mutableStateOf(state.favoritesFilter) }
    var draftLabelsFilter by remember(state.labelsFilter) { mutableStateOf(state.labelsFilter) }
    var draftSelectedLabels by remember(state.selectedFilterLabels) { mutableStateOf(state.selectedFilterLabels) }
    var draftUserId by remember(state.selectedUserId) { mutableIntStateOf(state.selectedUserId) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = if (isExpressive) ({ M3ExpressiveSheetDragHandle() }) else null,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
        ) {
            // Top bar: [X] on left + [✓ APPLY OPTIONS] green pill on right
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("filter_sheet_close_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close filter options",
                        tint = cs.onSurface
                    )
                }

                val applyAction = {
                    onApply(
                        draftFilter,
                        draftSort,
                        draftAsc,
                        draftFav,
                        draftLabelsFilter,
                        draftSelectedLabels,
                        draftUserId
                    )
                    onDismiss()
                }
                if (isExpressive) {
                    M3ExpressiveButton(
                        text = "APPLY OPTIONS",
                        onClick = applyAction,
                        icon = Icons.Rounded.Check,
                        size = M3ButtonSize.DEFAULT,
                        modifier = Modifier.testTag("filter_sheet_apply_button")
                    )
                } else {
                    Button(
                        onClick = applyAction,
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary
                        ),
                        contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                        modifier = Modifier
                            .heightIn(min = 44.dp)
                            .testTag("filter_sheet_apply_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "APPLY OPTIONS",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.5.sp
                            )
                        )
                    }
                }
            }

            HorizontalDivider(
                thickness = 0.6.dp,
                color = cs.outlineVariant.copy(alpha = 0.45f)
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // SORT SECTION
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(
                        text = "SORT",
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp
                        ),
                        color = cs.onSurface
                    )

                    val sortSpecs = remember {
                        listOf(
                            Triple(AppSortOrder.NAME, "Name", Icons.Rounded.SortByAlpha),
                            Triple(AppSortOrder.INSTALL_DATE, "Install\ndate", Icons.Rounded.InstallMobile),
                            Triple(AppSortOrder.UPDATE_DATE, "Update\ndate", Icons.Rounded.ArrowUpward),
                            Triple(AppSortOrder.BACKUP_DATE, "Backup\ndate", Icons.Rounded.CheckCircleOutline),
                            Triple(AppSortOrder.SIZE, "Backup\nsize", Icons.Rounded.Adjust)
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        sortSpecs.forEach { (order, label, icon) ->
                            val selected = draftSort == order
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier
                                    .width(64.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        if (draftSort == order) {
                                            draftAsc = !draftAsc
                                        } else {
                                            draftSort = order
                                            draftAsc = order == AppSortOrder.NAME
                                        }
                                    }
                                    .padding(vertical = 2.dp)
                                    .testTag("sort_circle_${order.name.lowercase()}")
                            ) {
                                val sortScheme = LocalRevMotionScheme.current
                                val sortCorner by animateDpAsState(
                                    targetValue = if (isExpressive) (if (selected) 27.dp else 18.dp) else 27.dp,
                                    animationSpec = sortScheme.fastSpatial(),
                                    label = "m3_sort_corner"
                                )
                                val sortShape = RoundedCornerShape(sortCorner)
                                Box(
                                    modifier = Modifier
                                        .size(54.dp)
                                        .clip(sortShape)
                                        .background(
                                            when {
                                                selected -> cs.primary
                                                isExpressive -> cs.surfaceContainerHigh
                                                else -> cs.surfaceContainer
                                            }
                                        )
                                        .then(
                                            if (!selected && !isExpressive) {
                                                Modifier.border(1.dp, cs.outlineVariant.copy(alpha = 0.65f), CircleShape)
                                            } else Modifier
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    if (order == AppSortOrder.NAME) {
                                        Column(
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Icon(
                                                imageVector = if (selected && !draftAsc) Icons.Rounded.ArrowDropDown else Icons.Rounded.ArrowDropUp,
                                                contentDescription = null,
                                                tint = if (selected) cs.onPrimary else cs.onSurfaceVariant,
                                                modifier = Modifier.size(14.dp)
                                            )
                                            Text(
                                                text = if (selected && !draftAsc) "ZA" else "AZ",
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    lineHeight = 13.sp
                                                ),
                                                color = if (selected) cs.onPrimary else cs.onSurface
                                            )
                                            Icon(
                                                imageVector = if (selected && !draftAsc) Icons.Rounded.ArrowDropUp else Icons.Rounded.ArrowDropDown,
                                                contentDescription = null,
                                                tint = if (selected) cs.onPrimary.copy(alpha = 0.7f) else cs.onSurfaceVariant.copy(alpha = 0.6f),
                                                modifier = Modifier.size(14.dp)
                                            )
                                        }
                                    } else {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = icon,
                                                contentDescription = null,
                                                tint = if (selected) cs.onPrimary else cs.onSurface,
                                                modifier = Modifier.size(22.dp)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = if (selected && order != AppSortOrder.NAME) {
                                        label + if (draftAsc) " ↑" else " ↓"
                                    } else label,
                                    style = MaterialTheme.typography.bodySmall.copy(
                                        fontSize = 12.sp,
                                        lineHeight = 15.sp,
                                        fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                                    ),
                                    color = if (selected) cs.primary else cs.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(
                    thickness = 0.6.dp,
                    color = cs.outlineVariant.copy(alpha = 0.45f)
                )

                // FILTER HEADER + RESET FILTERS PILL
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "FILTER",
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.6.sp
                        ),
                        color = cs.onSurface
                    )

                    Surface(
                        onClick = {
                            draftSort = AppSortOrder.NAME
                            draftAsc = true
                            draftFilter = AppFilter.USER
                            draftFav = FavoritesFilter.ALL
                            draftLabelsFilter = LabelsFilter.ALL
                            draftSelectedLabels = emptySet()
                            if (users.isNotEmpty()) draftUserId = users.first().id
                        },
                        shape = CircleShape,
                        color = Color.Transparent,
                        border = BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.7f)),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .height(36.dp)
                            .testTag("filter_sheet_reset_button")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.DeleteSweep,
                                contentDescription = null,
                                tint = vault.danger,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "RESET FILTERS",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.4.sp
                                ),
                                color = cs.onSurface
                            )
                        }
                    }
                }

                // 1. Favorites filter group
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Favorites",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        color = cs.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SwiftCompactFilterChip(
                            label = "All",
                            selected = draftFav == FavoritesFilter.ALL,
                            onClick = { draftFav = FavoritesFilter.ALL }
                        )
                        SwiftCompactFilterChip(
                            label = "Favorites",
                            selected = draftFav == FavoritesFilter.FAVORITES,
                            onClick = { draftFav = FavoritesFilter.FAVORITES }
                        )
                        SwiftCompactFilterChip(
                            label = "Not favorites",
                            selected = draftFav == FavoritesFilter.NOT_FAVORITES,
                            onClick = { draftFav = FavoritesFilter.NOT_FAVORITES }
                        )
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.35f))

                // 2. App Labels filter group
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "App Labels",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        color = cs.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SwiftCompactFilterChip(
                            label = "All",
                            selected = draftLabelsFilter == LabelsFilter.ALL,
                            onClick = {
                                draftLabelsFilter = LabelsFilter.ALL
                                draftSelectedLabels = emptySet()
                            }
                        )
                        if (allTags.isNotEmpty()) {
                            SwiftCompactFilterChip(
                                label = if (draftSelectedLabels.isNotEmpty()) {
                                    "Labels (${draftSelectedLabels.size})"
                                } else {
                                    "Select labels to filter"
                                },
                                selected = draftLabelsFilter == LabelsFilter.SELECTED,
                                onClick = { draftLabelsFilter = LabelsFilter.SELECTED }
                            )
                        }
                        SwiftCompactFilterChip(
                            label = "Labelled",
                            selected = draftLabelsFilter == LabelsFilter.LABELLED,
                            onClick = {
                                draftLabelsFilter = LabelsFilter.LABELLED
                                draftSelectedLabels = emptySet()
                            }
                        )
                        SwiftCompactFilterChip(
                            label = "Not labelled",
                            selected = draftLabelsFilter == LabelsFilter.NOT_LABELLED,
                            onClick = {
                                draftLabelsFilter = LabelsFilter.NOT_LABELLED
                                draftSelectedLabels = emptySet()
                            }
                        )
                    }
                    AnimatedVisibility(visible = draftLabelsFilter == LabelsFilter.SELECTED && allTags.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 4.dp)
                        ) {
                            allTags.forEach { tag ->
                                val picked = draftSelectedLabels.any { it.equals(tag, ignoreCase = true) }
                                SwiftCompactFilterChip(
                                    label = tag,
                                    selected = picked,
                                    onClick = {
                                        draftSelectedLabels = if (picked) {
                                            draftSelectedLabels.filterNot { it.equals(tag, ignoreCase = true) }.toSet()
                                        } else {
                                            draftSelectedLabels + tag
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.35f))

                // 3. On-device backup filter group
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "On-device backup",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        color = cs.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val backupFilters = listOf(
                            AppFilter.USER to "User (${state.userAppsCount})",
                            AppFilter.BACKED_UP to "Backed up (${state.backedUpAppsCount})",
                            AppFilter.NOT_BACKED_UP to "Not backed up (${state.unbackedUserAppsCount})",
                            AppFilter.UPDATED to "Updated" + if (state.updatedSinceBackupPackages.isNotEmpty()) " (${state.updatedSinceBackupPackages.size})" else "",
                            AppFilter.NOT_INSTALLED to "Not installed" + if (state.notInstalledBackedUpCount > 0) " (${state.notInstalledBackedUpCount})" else ""
                        )
                        backupFilters.forEach { (f, label) ->
                            SwiftCompactFilterChip(
                                label = label,
                                selected = draftFilter == f,
                                onClick = { draftFilter = f },
                                modifier = Modifier.testTag("apps_filter_${f.name.lowercase()}")
                            )
                        }
                    }
                }

                HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.35f))

                // 4. App type & status
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "App status & type",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal
                        ),
                        color = cs.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            AppFilter.ALL,
                            AppFilter.SYSTEM,
                            AppFilter.SPLIT,
                            AppFilter.EXCLUDED
                        ).forEach { f ->
                            SwiftCompactFilterChip(
                                label = f.label,
                                selected = draftFilter == f,
                                onClick = { draftFilter = f },
                                modifier = Modifier.testTag("apps_filter_${f.name.lowercase()}")
                            )
                        }
                    }
                }

                // 5. Multi-user profile filter (if present)
                if (users.size > 1) {
                    HorizontalDivider(thickness = 0.5.dp, color = cs.outlineVariant.copy(alpha = 0.35f))
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "Phone user profile",
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                            color = cs.onSurface
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            users.forEach { u ->
                                SwiftCompactFilterChip(
                                    label = "${u.name} (${u.id})",
                                    selected = draftUserId == u.id,
                                    onClick = { draftUserId = u.id }
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun SwiftCompactFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    if (isExpressive) {
        val scheme = LocalRevMotionScheme.current
        val interaction = remember { MutableInteractionSource() }
        val radius by animateDpAsState(
            targetValue = if (selected) 20.dp else 12.dp,
            animationSpec = scheme.fastSpatial(),
            label = "m3_filter_chip_r"
        )
        val bg by animateColorAsState(
            targetValue = if (selected) cs.primaryContainer else cs.surfaceContainerHigh,
            animationSpec = scheme.fastEffects(),
            label = "m3_filter_chip_bg"
        )
        val fg by animateColorAsState(
            targetValue = if (selected) cs.onPrimaryContainer else cs.onSurface,
            animationSpec = scheme.fastEffects(),
            label = "m3_filter_chip_fg"
        )
        Surface(
            onClick = onClick,
            interactionSource = interaction,
            shape = RoundedCornerShape(radius),
            color = bg,
            contentColor = fg,
            modifier = modifier
                .minimumInteractiveComponentSize()
                .height(36.dp)
                .pressBounce(interaction, 0.96f)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (selected) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                }
                Text(
                    text = label,
                    style = if (selected) MaterialTheme.emphasizedTypography.labelLarge else MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        return
    }
    val bg = if (selected) {
        cs.primary.copy(alpha = 0.16f).compositeOver(cs.surfaceContainerLow)
    } else {
        Color.Transparent
    }
    val border = if (selected) null else BorderStroke(1.dp, cs.outlineVariant.copy(alpha = 0.65f))

    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = bg,
        border = border,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .height(34.dp)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = 13.5.sp,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal
                ),
                color = if (selected) cs.primary else cs.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Swift Backup 1:1 Per-App 3-Dot & Long-Press Action Sheet (SS #1 & #3).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SwiftAppRowActionSheet(
    app: AppEntry,
    iconBitmap: Bitmap?,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onOpenBackupRestore: () -> Unit,
    onSetLabels: () -> Unit,
    onToggleBlacklist: () -> Unit,
    onToggleEnableDisable: () -> Unit,
    onShareApk: () -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showBlacklistHelp by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = if (isExpressive) 28.dp else 24.dp, topEnd = if (isExpressive) 28.dp else 24.dp),
        dragHandle = {
            if (isExpressive) {
                M3ExpressiveSheetDragHandle()
            } else {
                Box(
                    modifier = Modifier
                        .padding(top = 12.dp, bottom = 6.dp)
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(cs.outlineVariant)
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 14.dp)
        ) {
            // App header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                AppIconBadge(bitmap = iconBitmap, label = app.label, size = 48.dp, cornerRadius = 14.dp)
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val statusTag = when {
                        !app.isEnabled -> "Disabled"
                        app.excluded -> "Blacklisted"
                        !app.isInstalled -> "Not installed"
                        else -> null
                    }
                    Text(
                        text = buildAnnotatedString {
                            if (statusTag != null) {
                                withStyle(
                                    SpanStyle(
                                        color = if (statusTag == "Disabled") vault.warning else cs.error,
                                        fontWeight = FontWeight.Medium
                                    )
                                ) {
                                    append(statusTag)
                                }
                                append(" • ")
                            }
                            append(app.packageName)
                        },
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp),
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = app.label,
                        style = MaterialTheme.typography.titleLarge.copy(
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Horizontal scrollable quick action pills (Enable/Disable, Uninstall, Play Store, App info, Share APK)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (app.isInstalled) {
                    val enablePillBg = if (!app.isEnabled) {
                        vault.warning.copy(alpha = 0.20f).compositeOver(cs.surfaceContainerLow)
                    } else {
                        cs.primary.copy(alpha = 0.16f).compositeOver(cs.surfaceContainerLow)
                    }
                    val enablePillFg = if (!app.isEnabled) vault.warning else cs.primary
                    SwiftActionQuickPill(
                        label = if (app.isEnabled) "Disable" else "Enable",
                        icon = if (app.isEnabled) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                        containerColor = enablePillBg,
                        contentColor = enablePillFg,
                        onClick = {
                            onDismiss()
                            onToggleEnableDisable()
                        },
                        testTag = "app_action_enable_disable"
                    )

                    if (!app.isSystem) {
                        SwiftActionQuickPill(
                            label = "Uninstall",
                            icon = Icons.Rounded.DeleteOutline,
                            containerColor = cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow),
                            contentColor = cs.primary,
                            onClick = {
                                onDismiss()
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_DELETE,
                                            Uri.parse("package:${app.packageName}")
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            testTag = "app_action_uninstall"
                        )
                    }
                }

                SwiftActionQuickPill(
                    label = "Play Store",
                    icon = Icons.Rounded.PlayArrow,
                    containerColor = cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow),
                    contentColor = cs.primary,
                    onClick = {
                        onDismiss()
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Intent.ACTION_VIEW,
                                    Uri.parse("market://details?id=${app.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }.onFailure {
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Intent.ACTION_VIEW,
                                        Uri.parse("https://play.google.com/store/apps/details?id=${app.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        }
                    },
                    testTag = "app_action_play_store"
                )

                if (app.isInstalled) {
                    SwiftActionQuickPill(
                        label = "App info",
                        icon = Icons.Rounded.Info,
                        containerColor = cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow),
                        contentColor = cs.primary,
                        onClick = {
                            onDismiss()
                            runCatching {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${app.packageName}")
                                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }
                        },
                        testTag = "app_action_app_info"
                    )

                    SwiftActionQuickPill(
                        label = "Share APK",
                        icon = Icons.Rounded.Share,
                        containerColor = cs.primary.copy(alpha = 0.14f).compositeOver(cs.surfaceContainerLow),
                        contentColor = cs.primary,
                        onClick = {
                            onDismiss()
                            onShareApk()
                        },
                        testTag = "app_action_share_apk"
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                thickness = 0.6.dp,
                color = cs.outlineVariant.copy(alpha = 0.4f)
            )

            // Action List Rows (Favorites, Backup / Restore, Set app labels, Add to blacklist)
            SwiftAppActionMenuRow(
                icon = if (isFavorite) Icons.Rounded.Star else Icons.Rounded.Stars,
                iconTint = if (isFavorite) cs.primary else cs.onSurfaceVariant,
                title = if (isFavorite) "Remove from Favorites" else "Favorites",
                onClick = {
                    onToggleFavorite()
                    onDismiss()
                },
                testTag = "app_action_favorites"
            )

            SwiftAppActionMenuRow(
                icon = Icons.Rounded.Folder,
                iconTint = cs.onSurfaceVariant,
                title = "Backup / Restore",
                onClick = {
                    onDismiss()
                    onOpenBackupRestore()
                },
                testTag = "app_action_backup_restore"
            )

            SwiftAppActionMenuRow(
                icon = Icons.AutoMirrored.Rounded.Label,
                iconTint = cs.onSurfaceVariant,
                title = "Set app labels",
                onClick = {
                    onDismiss()
                    onSetLabels()
                },
                testTag = "app_action_set_labels"
            )

            SwiftAppActionMenuRow(
                icon = Icons.Rounded.Block,
                iconTint = if (app.excluded) cs.error else cs.onSurfaceVariant,
                title = if (app.excluded) "Remove from blacklist" else "Add to blacklist",
                trailing = {
                    IconButton(
                        onClick = { showBlacklistHelp = !showBlacklistHelp },
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
                            contentDescription = "About blacklist",
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                },
                onClick = {
                    onToggleBlacklist()
                    onDismiss()
                },
                testTag = "app_action_blacklist"
            )

            AnimatedVisibility(visible = showBlacklistHelp) {
                Text(
                    text = "Blacklisted apps are skipped during automatic & batch backups unless you back them up individually.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp)
                )
            }
        }
    }
}

@Composable
private fun SwiftActionQuickPill(
    label: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    testTag: String
) {
    val isExpressive = LocalIsM3Expressive.current
    val interaction = remember { MutableInteractionSource() }
    val shape = if (isExpressive) {
        rememberPressMorphShape(interaction, restRadius = 20.dp, pressedRadius = 10.dp)
    } else {
        CircleShape
    }
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = shape,
        color = containerColor,
        contentColor = contentColor,
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .height(40.dp)
            .then(if (isExpressive) Modifier.pressBounce(interaction, 0.96f) else Modifier)
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = label,
                style = if (isExpressive) {
                    MaterialTheme.emphasizedTypography.labelLarge
                } else {
                    MaterialTheme.typography.labelLarge.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium
                    )
                },
                color = contentColor,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun SwiftAppActionMenuRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .clickable(onClick = onClick)
            .padding(start = 24.dp, end = if (trailing != null) 12.dp else 24.dp, top = 8.dp, bottom = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(21.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Normal
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        trailing?.invoke()
    }
}
