package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.R
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.BackupHealthReport
import com.revbackup.core.model.EnvironmentOverview
import com.revbackup.core.model.OperationProgress
import com.revbackup.core.model.ShizukuStatus
import com.revbackup.core.model.SpecialBackupRecord
import com.revbackup.core.model.SpecialCategoryInfo
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.RevMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import com.revbackup.app.ui.theme.MonoFontFamily

enum class HomeDestination {
    APPS,
    APPS_QUICK_ACTIONS,
    APPS_SEARCH,
    APPS_UPDATED,
    APPS_UNBACKED,
    APPS_NOT_INSTALLED,
    GLOBAL_SEARCH,
    BACKUP_ALL_APPS,
    RESTORE_ALL_DEVICE,
    RESTORE_ALL_CLOUD,
    SPECIAL_MESSAGES,
    SPECIAL_CONTACTS,
    SPECIAL_CALENDAR,
    SPECIAL_WALLPAPER,
    SPECIAL_WIFI,
    SPECIAL_DEVICE_BT,
    RESTORE_MESSAGES,
    RESTORE_CONTACTS,
    RESTORE_WALLPAPER,
    RESTORE_WIFI,
    RESTORE_FOLDERS,
    PATHS,
    ADB_TREE,
    SYS_MOUNT,
    MIGRATE,
    CLOUD,
    STORAGE_LOCATION,
    ACTIVITY_LOG,
    SETTINGS
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(
    overview: EnvironmentOverview,
    userAppsCount: Int,
    backedUpAppsCount: Int,
    unbackedUserAppsCount: Int,
    notInstalledBackedUpCount: Int = 0,
    updatedAppsCount: Int = 0,
    destinationsCount: Int,
    mountsCount: Int,
    specialCategories: List<SpecialCategoryInfo> = emptyList(),
    specialBackups: List<SpecialBackupRecord> = emptyList(),
    lastBackupAt: String? = null,
    activeOps: List<OperationProgress>,
    shizukuStatus: ShizukuStatus = ShizukuStatus(),
    healthReport: BackupHealthReport? = null,
    isScanningHealth: Boolean = false,
    onRunHealthScan: () -> Unit = {},
    onClearHealthReport: () -> Unit = {},
    onRequestShizuku: () -> Unit = {},
    onRefresh: () -> Unit,
    onQuickBackup: (onlyMissing: Boolean) -> Unit,
    onVerifyAllBackups: () -> Unit = {},
    onSetPreferredAccessMode: (String) -> Unit = {},
    onNavigate: (HomeDestination) -> Unit,
    onCancelOp: (String) -> Unit,
    onDismissOp: (String) -> Unit,
    onInspectProgress: () -> Unit,
    compactStorageInfo: Boolean = false,
    pinnedQuickActions: Set<String> = emptySet(),
    onRunPinnedAction: (String) -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    var isRefreshing by remember { mutableStateOf(false) }
    var showModeGuideSheet by remember { mutableStateOf(false) }
    var showQuickBackupSheet by remember { mutableStateOf(false) }
    var showHealthSheet by remember { mutableStateOf(false) }

    val storageStats = remember(overview.freeStorageBytes) {
        runCatching {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            val total = stat.totalBytes.coerceAtLeast(1L)
            val free = stat.availableBytes.coerceIn(0L, total)
            val used = (total - free).coerceAtLeast(0L)
            Triple(free, total, (used.toFloat() / total.toFloat()).coerceIn(0.02f, 0.98f))
        }.getOrElse {
            val free = overview.freeStorageBytes.coerceAtLeast(1L)
            Triple(free, (free * 2L).coerceAtLeast(1L), 0.5f)
        }
    }

    val usedPctLabel = remember(storageStats) {
        String.format(java.util.Locale.US, "%.1f%% used", storageStats.third * 100f)
    }
    val pendingCount = (unbackedUserAppsCount + updatedAppsCount).coerceAtLeast(0)

    PullToRefreshBox(
        isRefreshing = isRefreshing,
        onRefresh = {
            scope.launch {
                isRefreshing = true
                onRefresh()
                delay(420)
                isRefreshing = false
            }
        },
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag("home_screen_list"),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp)
        ) {
            // 1. Expressive Top App Bar (Stitch RevBackupHome)
            item {
                Row(
                    modifier = Modifier
                        .animateItem()
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "RevBackup",
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            onClick = { onNavigate(HomeDestination.GLOBAL_SEARCH) },
                            shape = CircleShape,
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier
                                .size(44.dp)
                                .testTag("home_search_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = "Search apps, backups & settings",
                                    tint = cs.onSurface,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Active Operation Banner (only visible during active task)
            if (activeOps.isNotEmpty()) {
                item {
                    val primaryOp = activeOps.first()
                    val isFailed = primaryOp.done && !primaryOp.ok
                    val isSuccess = primaryOp.done && primaryOp.ok
                    val accent by animateColorAsState(
                        targetValue = when {
                            isFailed -> vault.danger
                            isSuccess -> vault.verified
                            else -> cs.primary
                        },
                        animationSpec = RevMotion.defaultEffects(),
                        label = "home_operation_accent"
                    )
                    OutlinedCard(
                        onClick = onInspectProgress,
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.outlinedCardColors(containerColor = cs.surfaceContainer),
                        border = BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                        elevation = CardDefaults.outlinedCardElevation(),
                        modifier = Modifier
                            .animateItem()
                            .fillMaxWidth()
                            .testTag("home_active_op_banner")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                AnimatedContent(
                                    targetState = primaryOp.done,
                                    transitionSpec = { RevMotion.fadeThrough() },
                                    label = "home_operation_status"
                                ) { done ->
                                    if (done) {
                                        Icon(
                                            imageVector = if (isSuccess) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                                            contentDescription = null,
                                            tint = accent,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    } else {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.2.dp,
                                            color = accent
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = primaryOp.title.ifBlank {
                                            if (primaryOp.done) "Task finished" else "Backup in progress"
                                        },
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = primaryOp.phase.ifBlank { "Tap to view details" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                if (primaryOp.done) {
                                    IconButton(
                                        onClick = { onDismissOp(primaryOp.opid) },
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(Icons.Rounded.Close, contentDescription = "Dismiss", modifier = Modifier.size(18.dp))
                                    }
                                } else {
                                    TextButton(onClick = { onCancelOp(primaryOp.opid) }) {
                                        Text("Cancel", color = vault.danger)
                                    }
                                }
                            }
                            AnimatedVisibility(
                                visible = !primaryOp.done,
                                enter = expandVertically(animationSpec = RevMotion.defaultSpatial()) +
                                    fadeIn(animationSpec = RevMotion.defaultEffects()),
                                exit = shrinkVertically(animationSpec = RevMotion.defaultSpatial()) +
                                    fadeOut(animationSpec = RevMotion.fastEffects())
                            ) {
                                WavyProgressBar(
                                    progress = (primaryOp.percent.coerceIn(0, 100)) / 100f,
                                    waveColor = accent,
                                    trackColor = cs.surfaceContainerHighest,
                                    animated = true
                                )
                            }
                        }
                    }
                }
            }

            // 2. OVERVIEW Expressive Card (Stitch RevBackupHome)
            item {
                Column(
                    modifier = Modifier.animateItem(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "OVERVIEW",
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.4.sp
                        ),
                        color = cs.primary,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )

                    Card(
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(
                            containerColor = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer
                        ),
                        elevation = CardDefaults.cardElevation(),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            // Storage Header + Metric + Wavy Progress (or compact 1-line bar)
                            if (compactStorageInfo) {
                                Surface(
                                    onClick = { onNavigate(HomeDestination.STORAGE_LOCATION) },
                                    shape = RoundedCornerShape(16.dp),
                                    color = cs.surface.copy(alpha = 0.72f),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("home_storage_strip")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Storage,
                                                contentDescription = null,
                                                tint = cs.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = "${RevFormatters.formatBytes(storageStats.first)} free / ${RevFormatters.formatBytes(storageStats.second)}",
                                                style = MaterialTheme.typography.labelLarge.copy(fontFamily = MonoFontFamily, fontWeight = FontWeight.SemiBold),
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            Text(
                                                text = usedPctLabel,
                                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = MonoFontFamily),
                                                color = cs.primary
                                            )
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                contentDescription = "Storage details",
                                                tint = cs.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }
                            } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "INTERNAL STORAGE",
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = FontWeight.Medium,
                                            letterSpacing = 0.8.sp
                                        ),
                                        color = cs.onSecondaryContainer
                                    )
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.surface
                                    ) {
                                        Text(
                                            text = usedPctLabel,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.SemiBold
                                            ),
                                            color = cs.primary,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                        )
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = buildAnnotatedString {
                                            withStyle(
                                                SpanStyle(
                                                    fontFamily = MonoFontFamily,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 20.sp,
                                                    color = cs.onSurface
                                                )
                                            ) {
                                                append(RevFormatters.formatBytes(storageStats.first))
                                            }
                                            append(" ")
                                            withStyle(
                                                SpanStyle(
                                                    fontSize = 12.5.sp,
                                                    color = cs.onSecondaryContainer
                                                )
                                            ) {
                                                append("free of ${RevFormatters.formatBytes(storageStats.second)}")
                                            }
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )

                                    Surface(
                                        onClick = { onNavigate(HomeDestination.STORAGE_LOCATION) },
                                        shape = CircleShape,
                                        color = cs.surface,
                                        modifier = Modifier
                                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                                            .wrapContentSize(Alignment.Center)
                                            .size(34.dp)
                                            .testTag("home_storage_strip")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                contentDescription = "Storage details",
                                                tint = cs.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                        }
                                    }
                                }

                                // M3 Expressive Wavy Linear Progress + Pill Track w/ End Dot
                                val usedFrac = storageStats.third.coerceIn(0.18f, 0.85f)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    WavyProgressIndicator(
                                        progress = 1f,
                                        activeColor = cs.primary,
                                        trackColor = Color.Transparent,
                                        strokeWidth = 4.dp,
                                        amplitude = 3.dp,
                                        modifier = Modifier.weight(usedFrac)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .weight(1f - usedFrac)
                                            .height(6.dp)
                                            .clip(CircleShape)
                                            .background(cs.surface),
                                        contentAlignment = Alignment.CenterEnd
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .padding(end = 2.dp)
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(cs.primary)
                                        )
                                    }
                                }
                            }
                            }

                            // Embedded Root Status Sub-Card with M3E Scallop/Clover Badge
                            val rootStatusTitle = when {
                                overview.isRooted -> "Granted"
                                shizukuStatus.permissionGranted -> "Shizuku"
                                overview.rootBinaryDenied -> "Denied"
                                else -> "Root not available"
                            }
                            val rootStatusCode = when {
                                overview.isRooted -> "${overview.engineVersion.substringBefore('-').ifBlank { "1.0" }}:${overview.rootBackend.displayName}"
                                shizukuStatus.permissionGranted -> "API v${shizukuStatus.apiVersion}:${shizukuStatus.privilegeMode.ifBlank { "Binder" }}"
                                else -> "Android ${Build.VERSION.RELEASE}"
                            }
                            val statusAccent = when {
                                overview.isRooted -> cs.primary
                                shizukuStatus.permissionGranted -> cs.primary
                                overview.rootBinaryDenied -> cs.error
                                else -> cs.primary
                            }
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = cs.surface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("home_mode_pill")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    ExpressiveShapeBadge(
                                        icon = when {
                                            overview.isRooted -> Icons.Rounded.Verified
                                            shizukuStatus.permissionGranted -> Icons.Rounded.Bolt
                                            overview.rootBinaryDenied -> Icons.Rounded.GppBad
                                            else -> Icons.Rounded.Shield
                                        },
                                        containerColor = statusAccent,
                                        iconTint = cs.onPrimary,
                                        size = 48.dp,
                                        iconSize = 22.dp,
                                        lobes = 12
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                        Text(
                                            text = "ROOT STATUS",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontWeight = FontWeight.Medium,
                                                letterSpacing = 0.8.sp
                                            ),
                                            color = cs.onSurfaceVariant
                                        )
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = rootStatusTitle,
                                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                                color = statusAccent
                                            )
                                            Text(
                                                text = rootStatusCode,
                                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 3. 6 Expressive Category Tiles (3x2 Bento Grid matching Stitch RevBackupHome)
            item {
                val tiles = listOf(
                    ExpressiveBentoTileSpec(
                        title = "Apps",
                        icon = Icons.Rounded.Android,
                        tint = vault.tintApps,
                        isCircleIcon = true,
                        tag = "cat_apps",
                        dest = HomeDestination.APPS
                    ),
                    ExpressiveBentoTileSpec(
                        title = "Messages",
                        icon = Icons.Rounded.Chat,
                        tint = vault.tintMessages,
                        isCircleIcon = false,
                        tag = "cat_messages",
                        dest = HomeDestination.SPECIAL_MESSAGES
                    ),
                    ExpressiveBentoTileSpec(
                        title = "Call Logs",
                        icon = Icons.Rounded.Call,
                        tint = vault.tintContacts,
                        isCircleIcon = true,
                        tag = "cat_contacts",
                        dest = HomeDestination.SPECIAL_CONTACTS
                    ),
                    ExpressiveBentoTileSpec(
                        title = "Folders",
                        icon = Icons.Rounded.Folder,
                        tint = vault.tintPaths,
                        isCircleIcon = false,
                        tag = "cat_folders",
                        dest = HomeDestination.PATHS
                    ),
                    ExpressiveBentoTileSpec(
                        title = "Wallpapers",
                        icon = Icons.Rounded.Wallpaper,
                        tint = vault.tintWallpaper,
                        isCircleIcon = true,
                        tag = "cat_wallpapers",
                        dest = HomeDestination.SPECIAL_WALLPAPER
                    ),
                    ExpressiveBentoTileSpec(
                        title = "WiFi",
                        icon = Icons.Rounded.Wifi,
                        tint = vault.tintWifi,
                        isCircleIcon = false,
                        tag = "cat_wifi",
                        dest = HomeDestination.SPECIAL_WIFI
                    )
                )

                BoxWithConstraints(modifier = Modifier.fillMaxWidth().animateItem()) {
                    val columns = if (maxWidth >= 680.dp) 6 else 3
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        tiles.chunked(columns).forEach { rowTiles ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowTiles.forEach { tile ->
                                    val interactionSource = remember(tile.tag) { MutableInteractionSource() }
                                    val isPressed by interactionSource.collectIsPressedAsState()
                                    val tileColor by animateColorAsState(
                                        targetValue = if (isPressed) cs.surfaceContainerHighest else cs.surfaceContainerHigh,
                                        animationSpec = RevMotion.fastEffects(),
                                        label = "home_tile_color"
                                    )
                                    val tileScale by animateFloatAsState(
                                        targetValue = if (isPressed) 0.97f else 1f,
                                        animationSpec = RevMotion.fastSpatial(),
                                        label = "home_tile_scale"
                                    )
                                    Surface(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onNavigate(tile.dest)
                                        },
                                        shape = RoundedCornerShape(24.dp),
                                        color = tileColor,
                                        interactionSource = interactionSource,
                                        modifier = Modifier
                                            .weight(1f)
                                            .graphicsLayer {
                                                scaleX = tileScale
                                                scaleY = tileScale
                                            }
                                            .testTag(tile.tag)
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 8.dp, vertical = 12.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(44.dp)
                                                    .clip(if (tile.isCircleIcon) CircleShape else RoundedCornerShape(16.dp))
                                                    .background(cs.surface),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = tile.icon,
                                                    contentDescription = null,
                                                    tint = tile.tint,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                            Text(
                                                text = tile.title,
                                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 4. Apps Quick Actions Segmented Stack
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Android,
                            contentDescription = null,
                            tint = vault.tintApps,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "APPS QUICK ACTIONS",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontWeight = FontWeight.SemiBold,
                                letterSpacing = 1.2.sp
                            ),
                            color = cs.onSurfaceVariant
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        // Top: Backup all apps
                        Surface(
                            onClick = { onNavigate(HomeDestination.BACKUP_ALL_APPS) },
                            shape = connectedGroupShape(ConnectedGroupPosition.TOP),
                            color = cs.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_backup_all_button")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(cs.surfaceContainerHigh),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Backup,
                                        contentDescription = null,
                                        tint = cs.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = if (pendingCount > 0) "Backup all apps ($pendingCount pending)" else "Backup all apps",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = "Backup installed apps from this device",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }

                        // Middle: Restore all apps + # Root + From device / From cloud
                        Surface(
                            shape = connectedGroupShape(ConnectedGroupPosition.MIDDLE),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = "Restore all apps",
                                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                            color = cs.onSurface
                                        )
                                        Text(
                                            text = "Restore all backed up apps",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    Surface(
                                        shape = CircleShape,
                                        color = cs.tertiary
                                    ) {
                                        Text(
                                            text = "# Root",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = MonoFontFamily,
                                                fontWeight = FontWeight.Bold
                                            ),
                                            color = cs.onTertiary,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
                                        )
                                    }
                                }

                                if (RevFeatureFlags.isCloudEnabled) {
                                    ConnectedSplitButtons(
                                        leftText = "From device",
                                        leftIcon = null,
                                        onLeftClick = { onNavigate(HomeDestination.RESTORE_ALL_DEVICE) },
                                        rightText = "From cloud",
                                        rightIcon = null,
                                        onRightClick = { onNavigate(HomeDestination.RESTORE_ALL_CLOUD) },
                                        leftContainer = cs.secondaryContainer,
                                        leftContent = cs.onSecondaryContainer,
                                        rightContainer = cs.secondaryContainer,
                                        rightContent = cs.onSecondaryContainer,
                                        leftWeight = 1f,
                                        rightWeight = 1f,
                                        buttonHeight = 42.dp,
                                        leftTag = "home_restore_button",
                                        rightTag = "home_restore_cloud_button"
                                    )
                                } else {
                                    Surface(
                                        onClick = { onNavigate(HomeDestination.RESTORE_ALL_DEVICE) },
                                        shape = CircleShape,
                                        color = cs.secondaryContainer,
                                        contentColor = cs.onSecondaryContainer,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(42.dp)
                                            .minimumInteractiveComponentSize()
                                            .testTag("home_restore_button")
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = "From device",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Dynamically pinned quick actions from AppsQuickActionsScreen
                        val extraPinned = remember(pinnedQuickActions) {
                            listOf(
                                Triple("backup_pending", "Backup pending apps", Icons.Rounded.PendingActions),
                                Triple("backup_updated", "Backup updated apps", Icons.Rounded.SystemUpdate),
                                Triple("redo_existing", "Redo existing backups", Icons.Rounded.History),
                                Triple("sync_cloud", "Sync latest backups to cloud", Icons.Rounded.CloudSync),
                                Triple("restore_missing", "Restore missing apps", Icons.Rounded.DownloadForOffline),
                                Triple("restore_new", "Restore newer backup versions", Icons.Rounded.NewReleases),
                                Triple("delete_missing", "Clean uninstalled app backups", Icons.Rounded.DeleteSweep),
                                Triple("toggle_apps", "Enable / Disable apps", Icons.Rounded.ToggleOn)
                            ).filter { it.first in pinnedQuickActions && (RevFeatureFlags.isCloudEnabled || it.first != "sync_cloud") }
                        }
                        extraPinned.forEach { (pinKey, pinTitle, pinIcon) ->
                            Surface(
                                onClick = { onRunPinnedAction(pinKey) },
                                shape = connectedGroupShape(ConnectedGroupPosition.MIDDLE),
                                color = cs.surfaceContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("home_pinned_$pinKey")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(CircleShape)
                                            .background(cs.primaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = pinIcon,
                                            contentDescription = null,
                                            tint = cs.onPrimaryContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Text(
                                        text = pinTitle,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium),
                                        color = cs.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Icon(
                                        imageVector = Icons.Rounded.PushPin,
                                        contentDescription = "Pinned shortcut",
                                        tint = cs.primary.copy(alpha = 0.7f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }

                        // Bottom: More quick actions
                        Surface(
                            onClick = { onNavigate(HomeDestination.APPS_QUICK_ACTIONS) },
                            shape = connectedGroupShape(ConnectedGroupPosition.BOTTOM),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("home_more_quick_actions")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "More quick actions",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.primary
                                )
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(cs.primary),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                        contentDescription = "Open apps quick actions",
                                        tint = cs.onPrimary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 5. Messages Quick Actions Segmented Stack
            item {
                HomeQuickCategorySection(
                    sectionTitle = "MESSAGES QUICK ACTIONS",
                    sectionIcon = Icons.Rounded.Chat,
                    accentTint = vault.tintMessages,
                    backupTitle = "Backup messages",
                    backupSubtitle = "Create a new backup of all messages on this device",
                    restoreTitle = "Restore messages",
                    restoreSubtitle = "Restore messages from the most recent backup",
                    onBackupClick = { onNavigate(HomeDestination.SPECIAL_MESSAGES) },
                    onRestoreDeviceClick = { onNavigate(HomeDestination.RESTORE_MESSAGES) },
                    onRestoreCloudClick = { onNavigate(HomeDestination.CLOUD) }
                )
            }

            // 6. Call Logs Quick Actions Segmented Stack
            item {
                HomeQuickCategorySection(
                    sectionTitle = "CALL LOGS QUICK ACTIONS",
                    sectionIcon = Icons.Rounded.Call,
                    accentTint = vault.tintContacts,
                    backupTitle = "Backup call logs",
                    backupSubtitle = "Create a new backup of all call logs on this device",
                    restoreTitle = "Restore call logs",
                    restoreSubtitle = "Restore call logs from the most recent backup",
                    onBackupClick = { onNavigate(HomeDestination.SPECIAL_CONTACTS) },
                    onRestoreDeviceClick = { onNavigate(HomeDestination.RESTORE_CONTACTS) },
                    onRestoreCloudClick = { onNavigate(HomeDestination.CLOUD) }
                )
            }

            // 7. Folders Quick Actions Segmented Stack
            item {
                HomeQuickCategorySection(
                    sectionTitle = "FOLDERS QUICK ACTIONS",
                    sectionIcon = Icons.Rounded.Folder,
                    accentTint = vault.tintPaths,
                    backupTitle = "Backup folders",
                    backupSubtitle = "Create backups for folder setups on this device",
                    restoreTitle = "Restore folders",
                    restoreSubtitle = "Restore folders from the most recent backups",
                    onBackupClick = { onNavigate(HomeDestination.PATHS) },
                    onRestoreDeviceClick = { onNavigate(HomeDestination.RESTORE_FOLDERS) },
                    onRestoreCloudClick = { onNavigate(HomeDestination.CLOUD) }
                )
            }

            // 8. Tools & Diagnostics (Preserved access to Health Check, Migrate, Verify, Root tools, Activity)

        }
    }

    // Quick Backup Bottom Sheet
    if (showQuickBackupSheet) {
        ModalBottomSheet(
            onDismissRequest = { showQuickBackupSheet = false },
            containerColor = cs.surfaceContainerLow
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Quick backup",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = if (overview.isRooted) {
                        "Choose what to save — apps include installers, app data & permissions."
                    } else {
                        "Choose what to save — works natively without root."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )

                GroupedListCard {
                    if (backedUpAppsCount > 0 && pendingCount > 0) {
                        GroupedListRow(
                            title = "Back up $pendingCount new & updated apps",
                            subtitle = "Skips apps with up-to-date backups",
                            icon = Icons.Rounded.Bolt,
                            iconTint = cs.primary,
                            trailing = {
                                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                            },
                            onClick = {
                                showQuickBackupSheet = false
                                onQuickBackup(true)
                            }
                        )
                        SubtleRowDivider()
                    }
                    GroupedListRow(
                        title = "Back up all $userAppsCount user apps",
                        subtitle = "Fresh snapshot of every installed user app",
                        icon = Icons.Rounded.Apps,
                        iconTint = cs.primary,
                        trailing = {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                        },
                        onClick = {
                            showQuickBackupSheet = false
                            onQuickBackup(false)
                        }
                    )
                    SubtleRowDivider()
                    GroupedListRow(
                        title = "Messages",
                        subtitle = if (overview.isRooted) "SMS, MMS & RCS chats" else "SMS & MMS messages",
                        icon = Icons.Rounded.Sms,
                        iconTint = vault.tintMessages,
                        trailing = {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                        },
                        onClick = {
                            showQuickBackupSheet = false
                            onNavigate(HomeDestination.SPECIAL_MESSAGES)
                        }
                    )
                    SubtleRowDivider()
                    GroupedListRow(
                        title = "Call logs & Contacts",
                        subtitle = "Phonebook, call history & calendar",
                        icon = Icons.Rounded.Call,
                        iconTint = vault.tintContacts,
                        trailing = {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                        },
                        onClick = {
                            showQuickBackupSheet = false
                            onNavigate(HomeDestination.SPECIAL_CONTACTS)
                        }
                    )
                    SubtleRowDivider()
                    GroupedListRow(
                        title = "Folders & Files",
                        subtitle = "Bookmarked folders, Downloads & media",
                        icon = Icons.Rounded.FolderOpen,
                        iconTint = vault.tintPaths,
                        trailing = {
                            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = cs.onSurfaceVariant)
                        },
                        onClick = {
                            showQuickBackupSheet = false
                            onNavigate(HomeDestination.PATHS)
                        }
                    )
                }
            }
        }
    }

    if (showModeGuideSheet) {
        ModeGuideBottomSheet(
            overview = overview,
            shizukuStatus = shizukuStatus,
            onRequestShizuku = onRequestShizuku,
            onRefresh = {
                onRefresh()
                showModeGuideSheet = false
            },
            onSetPreferredAccessMode = { mode ->
                onSetPreferredAccessMode(mode)
                showModeGuideSheet = false
            },
            onDismiss = { showModeGuideSheet = false }
        )
    }

    if (showHealthSheet) {
        HealthScanModalSheet(
            report = healthReport,
            isScanning = isScanningHealth,
            onRescan = onRunHealthScan,
            onActionFix = { route ->
                showHealthSheet = false
                when (route) {
                    "backup_missing" -> onNavigate(HomeDestination.APPS_UNBACKED)
                    "open_install_settings" -> {
                        val opened = runCatching {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                context.startActivity(
                                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                                )
                                true
                            } else false
                        }.getOrDefault(false)
                        if (!opened) onNavigate(HomeDestination.SETTINGS)
                    }
                    "open_battery_settings" -> {
                        val opened = runCatching {
                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            true
                        }.getOrDefault(false)
                        if (!opened) onNavigate(HomeDestination.SETTINGS)
                    }
                    "request_shizuku" -> {
                        if (shizukuStatus.running && !shizukuStatus.permissionGranted) onRequestShizuku()
                        else showModeGuideSheet = true
                    }
                    "open_storage_location" -> onNavigate(HomeDestination.STORAGE_LOCATION)
                    "open_cloud" -> if (RevFeatureFlags.isCloudEnabled) onNavigate(HomeDestination.CLOUD)
                    else -> Unit
                }
            },
            onDismiss = {
                showHealthSheet = false
                onClearHealthReport()
            }
        )
    }
}

private data class ExpressiveBentoTileSpec(
    val title: String,
    val icon: ImageVector,
    val tint: Color,
    val isCircleIcon: Boolean,
    val tag: String,
    val dest: HomeDestination
)

@Composable
private fun HomeQuickCategorySection(
    sectionTitle: String,
    sectionIcon: ImageVector,
    accentTint: Color,
    backupTitle: String,
    backupSubtitle: String,
    restoreTitle: String,
    restoreSubtitle: String,
    onBackupClick: () -> Unit,
    onRestoreDeviceClick: () -> Unit,
    onRestoreCloudClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = sectionIcon,
                contentDescription = null,
                tint = accentTint,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = sectionTitle,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp
                ),
                color = cs.onSurfaceVariant
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Surface(
                onClick = onBackupClick,
                shape = connectedGroupShape(ConnectedGroupPosition.TOP),
                color = cs.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Backup,
                            contentDescription = null,
                            tint = accentTint,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = backupTitle,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        Text(
                            text = backupSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            }

            Surface(
                shape = connectedGroupShape(ConnectedGroupPosition.BOTTOM),
                color = cs.surfaceContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = restoreTitle,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        Text(
                            text = restoreSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }

                    if (RevFeatureFlags.isCloudEnabled) {
                        ConnectedSplitButtons(
                            leftText = "From device",
                            leftIcon = null,
                            onLeftClick = onRestoreDeviceClick,
                            rightText = "From cloud",
                            rightIcon = null,
                            onRightClick = onRestoreCloudClick,
                            leftContainer = cs.secondaryContainer,
                            leftContent = cs.onSecondaryContainer,
                            rightContainer = cs.secondaryContainer,
                            rightContent = cs.onSecondaryContainer,
                            leftWeight = 1f,
                            rightWeight = 1f,
                            buttonHeight = 42.dp
                        )
                    } else {
                        Surface(
                            onClick = onRestoreDeviceClick,
                            shape = CircleShape,
                            color = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .minimumInteractiveComponentSize()
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = "From device",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModeGuideBottomSheet(
    overview: EnvironmentOverview,
    shizukuStatus: ShizukuStatus = ShizukuStatus(),
    onRequestShizuku: () -> Unit = {},
    onRefresh: () -> Unit,
    onSetPreferredAccessMode: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = cs.surfaceContainerLow) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(RoundedCornerShape(13.dp))
                        .background(if (overview.isRooted || shizukuStatus.permissionGranted) vault.verifiedContainer else cs.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (overview.isRooted || shizukuStatus.permissionGranted) Icons.Rounded.Verified else Icons.Rounded.Smartphone,
                        contentDescription = null,
                        tint = if (overview.isRooted || shizukuStatus.permissionGranted) vault.verified else cs.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column {
                    Text(
                        text = when {
                            overview.isRooted -> "${overview.rootBackend.displayName} Root Active"
                            shizukuStatus.permissionGranted -> "Shizuku Bridge Active"
                            shizukuStatus.running -> "Shizuku Detected"
                            overview.rootBinaryDenied -> "Root Access Denied"
                            else -> "Standard Mode"
                        },
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                    )
                    Text(
                        text = "Android ${Build.VERSION.RELEASE} · ${Build.MODEL ?: "Phone"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            if (!overview.isRooted && overview.rootBinaryDenied) {
                FriendlyInfoBanner(
                    icon = Icons.Rounded.AdminPanelSettings,
                    title = "Superuser request was denied",
                    subtitle = "Grant root permission to RevBackup in Magisk, KernelSU, or APatch, then tap Check Again below.",
                    tint = vault.danger
                )
            }

            GroupedListCard {
                GroupedListRow(
                    title = "Works without root",
                    subtitle = "App installers (including Split APKs), SMS/MMS, Contacts, Call Logs, Calendar, Wallpapers, Folders & Schedules.",
                    icon = Icons.Rounded.CheckCircle,
                    iconTint = vault.verified
                )
                SubtleRowDivider()
                GroupedListRow(
                    title = when {
                        shizukuStatus.permissionGranted -> "Shizuku Ready (${shizukuStatus.privilegeMode.ifBlank { "Binder" }} · API v${shizukuStatus.apiVersion})"
                        shizukuStatus.running -> "Shizuku Running — Tap to authorize"
                        shizukuStatus.installed -> "Shizuku Installed (not running)"
                        else -> "Shizuku Bridge (optional)"
                    },
                    subtitle = when {
                        shizukuStatus.permissionGranted -> "Elevated binder connection active without root."
                        shizukuStatus.running -> "Authorize Shizuku to enable elevated device permissions."
                        else -> "Start Shizuku via Wireless Debugging for optional non-root elevation."
                    },
                    icon = Icons.Rounded.Bolt,
                    iconTint = if (shizukuStatus.permissionGranted) vault.verified else cs.secondary,
                    trailing = if (shizukuStatus.running && !shizukuStatus.permissionGranted) {
                        {
                            SwiftTonalPillButton(text = "Authorize", onClick = onRequestShizuku)
                        }
                    } else null
                )
                SubtleRowDivider()
                GroupedListRow(
                    title = if (overview.isRooted) "Root features active" else "Added automatically with root",
                    subtitle = "App logins & private data, permissions, RCS chats, saved Wi-Fi passwords, Bluetooth & stealth mounts.",
                    icon = if (overview.isRooted) Icons.Rounded.LockOpen else Icons.Rounded.Lock,
                    iconTint = if (overview.isRooted) cs.primary else vault.warning
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { onSetPreferredAccessMode(if (overview.isRooted) "standard" else "root") },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Text(
                        text = if (overview.isRooted) "Use Standard" else "Try Root",
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
                Button(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1.2f)
                        .height(48.dp)
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Check again", fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}
