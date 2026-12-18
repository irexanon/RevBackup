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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.LocalIndication
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.revbackup.app.ui.theme.AppThemeStyle
import com.revbackup.app.ui.theme.LocalDynamicColor
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalThemeStyle
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.opticalInnerRadius
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.app.ui.theme.rememberPressMorphShape
import com.revbackup.app.ui.theme.rememberRevHaptics
import com.revbackup.app.ui.theme.tabular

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
    onNavigate: (HomeDestination) -> Unit,
    onCancelOp: (String) -> Unit,
    onDismissOp: (String) -> Unit,
    onInspectProgress: () -> Unit,
    pinnedQuickActions: Set<String> = emptySet(),
    onRunPinnedAction: (String) -> Unit = {}
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val haptics = rememberRevHaptics()
    val isSwiftTheme = LocalThemeStyle.current.usesSwiftDesign && !LocalDynamicColor.current
    val scope = rememberCoroutineScope()

    var isRefreshing by remember { mutableStateOf(false) }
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
            contentPadding = PaddingValues(
                start = if (isSwiftTheme) 12.dp else 16.dp,
                end = if (isSwiftTheme) 12.dp else 16.dp,
                top = 8.dp,
                bottom = 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(if (isSwiftTheme) 20.dp else 22.dp)
        ) {
            // 1. Top App Bar (100% Swift Backup centered header)
            if (isSwiftTheme) {
                item {
                    val badgeLabel = when {
                        !RevFeatureFlags.isCloudEnabled -> "LOCAL ONLY"
                        overview.isRooted -> "ROOTED"
                        shizukuStatus.permissionGranted -> "SHIZUKU"
                        else -> "STANDARD"
                    }
                    Row(
                        modifier = Modifier
                            .animateItem()
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Spacer(modifier = Modifier.size(width = 52.dp, height = 40.dp))

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Text(
                                text = buildAnnotatedString {
                                    withStyle(
                                        SpanStyle(
                                            color = cs.onSurface,
                                            fontWeight = FontWeight.Bold
                                        )
                                    ) { append("REV") }
                                    withStyle(
                                        SpanStyle(
                                            color = cs.primary,
                                            fontWeight = FontWeight.Bold
                                        )
                                    ) { append("BACKUP") }
                                },
                                style = MaterialTheme.typography.titleLarge.copy(
                                    fontSize = 17.sp,
                                    lineHeight = 20.sp,
                                    letterSpacing = 0.35.sp,
                                    platformStyle = PlatformTextStyle(includeFontPadding = false)
                                ),
                                maxLines = 1
                            )
                            Surface(
                                shape = RoundedCornerShape(3.5.dp),
                                color = cs.primary,
                                modifier = Modifier.height(15.dp)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.padding(horizontal = 6.dp)
                                ) {
                                    Text(
                                        text = badgeLabel,
                                        color = cs.onPrimary,
                                        style = TextStyle(
                                            fontFamily = MaterialTheme.typography.labelSmall.fontFamily,
                                            fontSize = 8.5.sp,
                                            lineHeight = 9.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            letterSpacing = 1.9.sp,
                                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                                        ),
                                        maxLines = 1
                                    )
                                }
                            }
                        }

                        val searchSource = remember { MutableInteractionSource() }
                        Surface(
                            onClick = {
                                haptics.click()
                                onNavigate(HomeDestination.GLOBAL_SEARCH)
                            },
                            interactionSource = searchSource,
                            shape = CircleShape,
                            color = cs.surfaceContainer,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(width = 52.dp, height = 40.dp)
                                .pressBounce(searchSource, 0.92f)
                                .testTag("home_search_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Search,
                                    contentDescription = "Search apps, backups & settings",
                                    tint = cs.onSurface,
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                        }
                    }
                }
            } else {
                // Google M3 Expressive Editorial Header + Contained Search Trigger
                item {
                    val modeChipLabel = when {
                        !RevFeatureFlags.isCloudEnabled -> "Local Vault"
                        overview.isRooted -> "Root Ready"
                        shizukuStatus.permissionGranted -> "Shizuku"
                        else -> "Standard"
                    }
                    Column(
                        modifier = Modifier
                            .animateItem()
                            .fillMaxWidth()
                            .padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "RevBackup",
                                    style = MaterialTheme.emphasizedTypography.headlineMedium,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = if (backedUpAppsCount > 0) {
                                        "$backedUpAppsCount of ${userAppsCount.coerceAtLeast(backedUpAppsCount)} apps protected"
                                    } else {
                                        "Zero-friction device vault"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = if (overview.isRooted || shizukuStatus.permissionGranted) {
                                    cs.primaryContainer
                                } else {
                                    cs.surfaceContainerHigh
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = when {
                                            overview.isRooted -> Icons.Rounded.Verified
                                            shizukuStatus.permissionGranted -> Icons.Rounded.Bolt
                                            else -> Icons.Rounded.Shield
                                        },
                                        contentDescription = null,
                                        tint = if (overview.isRooted || shizukuStatus.permissionGranted) {
                                            cs.onPrimaryContainer
                                        } else {
                                            cs.onSurfaceVariant
                                        },
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = modeChipLabel,
                                        style = MaterialTheme.emphasizedTypography.labelMedium,
                                        color = if (overview.isRooted || shizukuStatus.permissionGranted) {
                                            cs.onPrimaryContainer
                                        } else {
                                            cs.onSurfaceVariant
                                        },
                                        maxLines = 1
                                    )
                                }
                            }
                        }

                        M3ExpressiveSearchTriggerBar(
                            placeholder = "Search apps, backups, settings…",
                            onClick = {
                                haptics.click()
                                onNavigate(HomeDestination.GLOBAL_SEARCH)
                            },
                            modifier = Modifier.testTag("home_search_button")
                        )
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
                    val opSource = remember { MutableInteractionSource() }
                    if (isSwiftTheme) {
                        OutlinedCard(
                            onClick = {
                                haptics.click()
                                onInspectProgress()
                            },
                            interactionSource = opSource,
                            shape = MaterialTheme.shapes.extraLarge,
                            colors = CardDefaults.outlinedCardColors(containerColor = cs.surfaceContainer),
                            border = BorderStroke(1.dp, accent.copy(alpha = 0.65f)),
                            elevation = CardDefaults.outlinedCardElevation(),
                            modifier = Modifier
                                .animateItem()
                                .pressBounce(opSource, 0.98f)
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
                                            style = MaterialTheme.typography.bodySmall.tabular(),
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
                    } else {
                        // Pure Google M3 Expressive Active Task Card (borderless tonal container + morphing loader + wavy bar)
                        val bannerContainer by animateColorAsState(
                            targetValue = when {
                                isFailed -> cs.errorContainer
                                isSuccess -> vault.verifiedContainer
                                else -> cs.primaryContainer
                            },
                            animationSpec = RevMotion.defaultEffects(),
                            label = "m3e_op_container"
                        )
                        val bannerOnContainer = when {
                            isFailed -> cs.onErrorContainer
                            isSuccess -> vault.onVerifiedContainer
                            else -> cs.onPrimaryContainer
                        }
                        val opMorphShape = rememberPressMorphShape(opSource, restRadius = 28.dp, pressedRadius = 18.dp)
                        Surface(
                            onClick = {
                                haptics.click()
                                onInspectProgress()
                            },
                            interactionSource = opSource,
                            shape = opMorphShape,
                            color = bannerContainer,
                            contentColor = bannerOnContainer,
                            modifier = Modifier
                                .animateItem()
                                .pressBounce(opSource, 0.985f)
                                .fillMaxWidth()
                                .testTag("home_active_op_banner")
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(18.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                                ) {
                                    AnimatedContent(
                                        targetState = primaryOp.done,
                                        transitionSpec = { RevMotion.fadeThrough() },
                                        label = "m3e_home_operation_status"
                                    ) { done ->
                                        if (done) {
                                            M3ExpressiveShapeBadge(
                                                icon = if (isSuccess) Icons.Rounded.Check else Icons.Rounded.ErrorOutline,
                                                shapeKind = if (isSuccess) M3ShapeKind.COOKIE_9_SIDED else M3ShapeKind.SOFT_BURST,
                                                containerColor = accent,
                                                iconTint = if (isFailed) cs.onError else cs.onPrimary,
                                                size = 44.dp,
                                                iconSize = 20.dp
                                            )
                                        } else {
                                            M3ExpressiveLoadingIndicator(
                                                size = 44.dp,
                                                contained = true,
                                                indicatorColor = cs.primary,
                                                containerColor = cs.surface
                                            )
                                        }
                                    }
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = primaryOp.title.ifBlank {
                                                if (primaryOp.done) "Task finished" else "Backup in progress"
                                            },
                                            style = MaterialTheme.emphasizedTypography.titleSmall,
                                            color = bannerOnContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = primaryOp.phase.ifBlank { "Tap to inspect progress" },
                                            style = MaterialTheme.typography.bodySmall.tabular(),
                                            color = bannerOnContainer.copy(alpha = 0.82f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (primaryOp.done) {
                                        IconButton(
                                            onClick = { onDismissOp(primaryOp.opid) },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                Icons.Rounded.Close,
                                                contentDescription = "Dismiss",
                                                tint = bannerOnContainer,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    } else {
                                        Surface(
                                            onClick = { onCancelOp(primaryOp.opid) },
                                            shape = CircleShape,
                                            color = cs.surface.copy(alpha = 0.72f),
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Text(
                                                text = "Cancel",
                                                style = MaterialTheme.emphasizedTypography.labelMedium,
                                                color = vault.danger,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                            )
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
                                    M3ExpressiveWavyLinearProgress(
                                        progress = (primaryOp.percent.coerceIn(0, 100)) / 100f,
                                        color = accent,
                                        trackColor = cs.surface.copy(alpha = 0.5f),
                                        animated = true
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Shared category & status metadata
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
                    icon = if (isSwiftTheme) SwiftCallLogsIcon else Icons.Rounded.Call,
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
                    icon = if (isSwiftTheme) Icons.Rounded.Image else Icons.Rounded.Wallpaper,
                    tint = vault.tintWallpaper,
                    isCircleIcon = true,
                    tag = "cat_wallpapers",
                    dest = HomeDestination.SPECIAL_WALLPAPER
                ),
                ExpressiveBentoTileSpec(
                    title = "WiFi",
                    icon = if (isSwiftTheme) SwiftWifiWedgeIcon else Icons.Rounded.Wifi,
                    tint = vault.tintWifi,
                    isCircleIcon = false,
                    tag = "cat_wifi",
                    dest = HomeDestination.SPECIAL_WIFI
                )
            )
            val rootStatusTitle = when {
                overview.isRooted -> "Granted"
                shizukuStatus.permissionGranted -> "Shizuku"
                overview.rootBinaryDenied -> "Denied"
                else -> "Root not available"
            }
            val cleanEngineVersion = overview.engineVersion
                .removePrefix("RevCore ")
                .removePrefix("revcore ")
                .trim()
                .substringBefore('-')
                .ifBlank { "2.0.0" }
            val rootStatusCode = when {
                overview.isRooted -> "$cleanEngineVersion:${overview.rootBackend.displayName}"
                shizukuStatus.permissionGranted -> "API v${shizukuStatus.apiVersion}:${shizukuStatus.privilegeMode.ifBlank { "Binder" }}"
                else -> "Android ${Build.VERSION.RELEASE}"
            }
            val statusAccent = when {
                overview.isRooted -> cs.primary
                shizukuStatus.permissionGranted -> cs.primary
                overview.rootBinaryDenied -> cs.error
                else -> cs.primary
            }

            // 2. OVERVIEW Card (100% Swift Backup matched unified borderless Overview card)
            if (isSwiftTheme) {
                item {
                    Column(
                        modifier = Modifier.animateItem(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "OVERVIEW",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.72.sp
                            ),
                            color = cs.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp)
                        )

                        Card(
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = cs.surfaceContainer,
                                contentColor = cs.onSurface
                            ),
                            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(15.dp)
                            ) {
                                // Internal Storage
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Text(
                                                text = "INTERNAL STORAGE",
                                                style = MaterialTheme.typography.labelMedium.copy(
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    letterSpacing = 0.72.sp
                                                ),
                                                color = cs.onSurfaceVariant
                                            )
                                            Text(
                                                text = buildAnnotatedString {
                                                    withStyle(
                                                        SpanStyle(
                                                            fontWeight = FontWeight.Medium,
                                                            fontSize = 22.sp,
                                                            color = cs.primary
                                                        )
                                                    ) {
                                                        append(RevFormatters.formatBytes(storageStats.first))
                                                    }
                                                    append(" ")
                                                    withStyle(
                                                        SpanStyle(
                                                            fontWeight = FontWeight.Normal,
                                                            fontSize = 14.sp,
                                                            color = cs.onSurfaceVariant
                                                        )
                                                    ) {
                                                        append("free of ${RevFormatters.formatBytes(storageStats.second)}")
                                                    }
                                                },
                                                style = MaterialTheme.typography.bodyMedium.tabular(),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        val arrowSource = remember { MutableInteractionSource() }
                                        Box(
                                            contentAlignment = Alignment.CenterEnd,
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .clickable(
                                                    interactionSource = arrowSource,
                                                    indication = LocalIndication.current,
                                                    onClick = {
                                                        haptics.click()
                                                        onNavigate(HomeDestination.STORAGE_LOCATION)
                                                    }
                                                )
                                                .pressBounce(arrowSource, 0.9f)
                                                .testTag("home_storage_strip")
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(34.dp)
                                                    .clip(CircleShape)
                                                    .background(vault.actionPillContainer),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                    contentDescription = "Storage details",
                                                    tint = cs.primary,
                                                    modifier = Modifier.size(19.dp)
                                                )
                                            }
                                        }
                                    }

                                    val usedFrac = storageStats.third.coerceIn(0.12f, 0.88f)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .weight(usedFrac)
                                                .height(4.5.dp)
                                                .clip(CircleShape)
                                                .background(cs.primary)
                                        )
                                        Box(
                                            modifier = Modifier
                                                .weight(1f - usedFrac)
                                                .height(4.5.dp)
                                                .clip(CircleShape)
                                                .background(vault.progressTrack),
                                            contentAlignment = Alignment.CenterEnd
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(4.5.dp)
                                                    .clip(CircleShape)
                                                    .background(cs.primary)
                                            )
                                        }
                                    }

                                    Text(
                                        text = usedPctLabel,
                                        style = MaterialTheme.typography.bodyMedium.tabular(),
                                        color = cs.onSurfaceVariant
                                    )
                                }

                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = vault.subtleDivider
                                )

                                // Flat Root Status row inside unified Overview card (exact Swift style)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 1.dp)
                                        .testTag("home_mode_pill"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                    ) {
                                        Text(
                                            text = "ROOT STATUS",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                letterSpacing = 0.72.sp
                                            ),
                                            color = cs.onSurfaceVariant
                                        )
                                        Text(
                                            text = rootStatusTitle,
                                            style = MaterialTheme.typography.titleMedium.copy(
                                                fontSize = 16.sp,
                                                fontWeight = FontWeight.Medium
                                            ),
                                            color = statusAccent
                                        )
                                        Text(
                                            text = rootStatusCode,
                                            style = MaterialTheme.typography.bodyMedium.tabular(),
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Box(
                                        modifier = Modifier
                                            .size(40.dp)
                                            .clip(CircleShape)
                                            .background(
                                                if (overview.rootBinaryDenied) vault.dangerContainer else vault.actionPillContainer
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        ExpressiveShapeBadge(
                                            icon = when {
                                                overview.isRooted -> Icons.Rounded.Check
                                                shizukuStatus.permissionGranted -> Icons.Rounded.Bolt
                                                overview.rootBinaryDenied -> Icons.Rounded.GppBad
                                                else -> Icons.Rounded.Shield
                                            },
                                            containerColor = if (overview.rootBinaryDenied) cs.error else vault.scallopAccent,
                                            iconTint = if (overview.rootBinaryDenied) cs.onError else vault.actionPillContainer,
                                            size = 24.dp,
                                            iconSize = 14.dp,
                                            lobes = 12
                                        )
                                    }
                                }

                                HorizontalDivider(
                                    thickness = 1.dp,
                                    color = vault.subtleDivider
                                )

                                // 6 Category Pills inside unified Overview Card (100% Swift dark translucent circle + bright icon)
                                BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                                    val perRow = if (maxWidth >= 600.dp) 3 else 2
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 2.dp),
                                        verticalArrangement = Arrangement.spacedBy(11.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        tiles.chunked(perRow).forEach { rowTiles ->
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                rowTiles.forEach { tile ->
                                                    val pillSource = remember { MutableInteractionSource() }
                                                    Surface(
                                                        onClick = {
                                                            haptics.tick()
                                                            onNavigate(tile.dest)
                                                        },
                                                        interactionSource = pillSource,
                                                        shape = CircleShape,
                                                        color = tile.tint.copy(alpha = 0.07f),
                                                        border = BorderStroke(1.dp, tile.tint.copy(alpha = 0.25f)),
                                                        modifier = Modifier
                                                            .minimumInteractiveComponentSize()
                                                            .pressBounce(pillSource, 0.94f)
                                                            .testTag(tile.tag)
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(
                                                                start = 6.dp,
                                                                end = 15.dp,
                                                                top = 5.dp,
                                                                bottom = 5.dp
                                                            ),
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            horizontalArrangement = Arrangement.spacedBy(9.dp)
                                                        ) {
                                                            Box(
                                                                modifier = Modifier
                                                                    .size(30.dp)
                                                                    .clip(CircleShape)
                                                                    .background(tile.tint.copy(alpha = 0.28f)),
                                                                contentAlignment = Alignment.Center
                                                            ) {
                                                                Icon(
                                                                    imageVector = tile.icon,
                                                                    contentDescription = null,
                                                                    tint = tile.tint,
                                                                    modifier = Modifier.size(16.dp)
                                                                )
                                                            }
                                                            Text(
                                                                text = tile.title,
                                                                style = MaterialTheme.typography.labelLarge.copy(
                                                                    fontSize = 14.sp,
                                                                    fontWeight = FontWeight.Medium
                                                                ),
                                                                color = cs.onSurface,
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
                                }
                            }
                        }
                    }
                }
            } else {
                // Pure Google M3 Expressive Bento Overview Hero Card (CornerExtraLarge 28dp + optical 16dp nested surfaces + wavy gauges)
                item {
                    val coverageFrac = remember(userAppsCount, backedUpAppsCount) {
                        val denom = userAppsCount.coerceAtLeast(backedUpAppsCount).coerceAtLeast(1)
                        (backedUpAppsCount.toFloat() / denom.toFloat()).coerceIn(0f, 1f)
                    }
                    val coveragePct = (coverageFrac * 100f).toInt()
                    Column(
                        modifier = Modifier.animateItem(),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(28.dp),
                            color = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                // Top Hero Row: Editorial Storage Metric + Wavy Coverage Ring
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Text(
                                            text = "INTERNAL STORAGE",
                                            style = MaterialTheme.emphasizedTypography.labelSmall.copy(
                                                letterSpacing = 0.85.sp
                                            ),
                                            color = cs.onSecondaryContainer.copy(alpha = 0.78f)
                                        )
                                        Text(
                                            text = RevFormatters.formatBytes(storageStats.first),
                                            style = MaterialTheme.emphasizedTypography.displaySmall.tabular(),
                                            color = cs.onSecondaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "free of ${RevFormatters.formatBytes(storageStats.second)} · $usedPctLabel",
                                            style = MaterialTheme.typography.bodySmall.tabular(),
                                            color = cs.onSecondaryContainer.copy(alpha = 0.82f),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }

                                    Spacer(Modifier.width(12.dp))

                                    // Vault Coverage Wavy Ring (tappable -> Storage Details)
                                    val arrowSource = remember { MutableInteractionSource() }
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(64.dp)
                                            .clip(CircleShape)
                                            .clickable(
                                                interactionSource = arrowSource,
                                                indication = LocalIndication.current,
                                                onClick = {
                                                    haptics.click()
                                                    onNavigate(HomeDestination.STORAGE_LOCATION)
                                                }
                                            )
                                            .pressBounce(arrowSource, 0.92f)
                                            .testTag("home_storage_strip")
                                    ) {
                                        M3ExpressiveWavyCircularProgress(
                                            progress = coverageFrac.coerceAtLeast(0.06f),
                                            size = 64.dp,
                                            strokeWidth = 4.dp,
                                            amplitude = 1.6.dp,
                                            color = cs.primary,
                                            trackColor = cs.surface.copy(alpha = 0.55f),
                                            animated = false
                                        )
                                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                            Text(
                                                text = "$coveragePct%",
                                                style = MaterialTheme.emphasizedTypography.labelLarge.tabular(),
                                                color = cs.onSecondaryContainer
                                            )
                                            Text(
                                                text = "safe",
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.5.sp),
                                                color = cs.onSecondaryContainer.copy(alpha = 0.72f)
                                            )
                                        }
                                    }
                                }

                                // Official M3 Expressive Wavy Linear Progress Bar with 4dp Stop Indicator
                                M3ExpressiveWavyLinearProgress(
                                    progress = storageStats.third.coerceIn(0.08f, 0.94f),
                                    color = cs.primary,
                                    trackColor = cs.surface.copy(alpha = 0.65f),
                                    animated = false
                                )

                                // Optical Nested Sub-Card (28dp outer - 12dp inner gap -> 16dp concentric radius)
                                val nestedRadius = opticalInnerRadius(28.dp, 12.dp)
                                Surface(
                                    shape = RoundedCornerShape(nestedRadius),
                                    color = cs.surface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("home_mode_pill")
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        M3ExpressiveShapeBadge(
                                            icon = when {
                                                overview.isRooted -> Icons.Rounded.Verified
                                                shizukuStatus.permissionGranted -> Icons.Rounded.Bolt
                                                overview.rootBinaryDenied -> Icons.Rounded.GppBad
                                                else -> Icons.Rounded.Shield
                                            },
                                            shapeKind = if (overview.rootBinaryDenied) M3ShapeKind.SOFT_BURST else M3ShapeKind.COOKIE_12_SIDED,
                                            containerColor = if (overview.rootBinaryDenied) cs.errorContainer else cs.primaryContainer,
                                            iconTint = if (overview.rootBinaryDenied) cs.onErrorContainer else cs.onPrimaryContainer,
                                            size = 48.dp,
                                            iconSize = 22.dp
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = "PRIVILEGE ENGINE",
                                                style = MaterialTheme.emphasizedTypography.labelSmall.copy(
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
                                                    style = MaterialTheme.emphasizedTypography.titleMedium,
                                                    color = statusAccent
                                                )
                                                Text(
                                                    text = rootStatusCode,
                                                    style = MaterialTheme.typography.bodySmall.tabular().copy(fontFamily = MonoFontFamily),
                                                    color = cs.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                        IconButton(
                                            onClick = {
                                                haptics.click()
                                                onNavigate(HomeDestination.STORAGE_LOCATION)
                                            },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                contentDescription = "Storage location",
                                                tint = cs.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. 6 Expressive Category Bento Tiles — Each with its own authentic M3 Expressive Shape Emblem!
                item {
                    val m3Shapes = remember {
                        listOf(
                            M3ShapeKind.COOKIE_9_SIDED,  // Apps
                            M3ShapeKind.CLOVER_4_LEAF,   // Messages
                            M3ShapeKind.ARCH,            // Call Logs
                            M3ShapeKind.SOFT_BURST,      // Folders
                            M3ShapeKind.SUNNY,           // Wallpapers
                            M3ShapeKind.PILL             // WiFi
                        )
                    }
                    BoxWithConstraints(modifier = Modifier.fillMaxWidth().animateItem()) {
                        val columns = if (maxWidth >= 680.dp) 6 else 3
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            tiles.chunked(columns).forEachIndexed { rowIdx, rowTiles ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    rowTiles.forEachIndexed { colIdx, tile ->
                                        val globalIdx = rowIdx * columns + colIdx
                                        val shapeKind = m3Shapes.getOrElse(globalIdx) { M3ShapeKind.SQUIRCLE }
                                        val tileSource = remember { MutableInteractionSource() }
                                        val tileShape = rememberPressMorphShape(
                                            source = tileSource,
                                            restRadius = 24.dp,
                                            pressedRadius = 14.dp
                                        )
                                        Surface(
                                            onClick = {
                                                haptics.tick()
                                                onNavigate(tile.dest)
                                            },
                                            interactionSource = tileSource,
                                            shape = tileShape,
                                            color = cs.surfaceContainerLow,
                                            contentColor = cs.onSurface,
                                            modifier = Modifier
                                                .weight(1f)
                                                .pressBounce(tileSource, 0.94f)
                                                .testTag(tile.tag)
                                        ) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(horizontal = 8.dp, vertical = 14.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(10.dp)
                                            ) {
                                                M3ExpressiveShapeBadge(
                                                    icon = tile.icon,
                                                    shapeKind = shapeKind,
                                                    containerColor = tile.tint.copy(alpha = 0.16f),
                                                    iconTint = tile.tint,
                                                    size = 48.dp,
                                                    iconSize = 22.dp
                                                )
                                                Text(
                                                    text = tile.title,
                                                    style = MaterialTheme.emphasizedTypography.labelLarge,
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
            }

            // 4. Apps Quick Actions Segmented Stack
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Android,
                            contentDescription = null,
                            tint = if (isSwiftTheme) cs.onSurfaceVariant else vault.tintApps,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "APPS QUICK ACTIONS",
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                letterSpacing = 0.72.sp
                            ),
                            color = cs.onSurfaceVariant
                        )
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        // Top: Backup all apps
                        val backupAllSource = remember { MutableInteractionSource() }
                        Surface(
                            onClick = {
                                haptics.click()
                                onNavigate(HomeDestination.BACKUP_ALL_APPS)
                            },
                            interactionSource = backupAllSource,
                            shape = connectedGroupShape(ConnectedGroupPosition.TOP),
                            color = cs.surfaceContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pressBounce(backupAllSource, 0.98f)
                                .testTag("home_backup_all_button")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(
                                        text = "Backup all apps",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = "Backup installed apps from this device",
                                        style = MaterialTheme.typography.bodyMedium,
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
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(3.dp)
                                    ) {
                                        Text(
                                            text = "Restore all apps",
                                            style = MaterialTheme.typography.titleMedium,
                                            color = cs.onSurface
                                        )
                                        Text(
                                            text = "Restore all backed up apps",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = "#",
                                        color = cs.primary,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(top = 1.dp, end = 2.dp)
                                    )
                                }

                                SwiftActionPillPair(
                                    onDeviceClick = { onNavigate(HomeDestination.RESTORE_ALL_DEVICE) },
                                    onCloudClick = { onNavigate(HomeDestination.RESTORE_ALL_CLOUD) },
                                    deviceTag = "home_restore_button",
                                    cloudTag = "home_restore_cloud_button"
                                )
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
                            val pinSource = remember { MutableInteractionSource() }
                            Surface(
                                onClick = {
                                    haptics.click()
                                    onRunPinnedAction(pinKey)
                                },
                                interactionSource = pinSource,
                                shape = connectedGroupShape(ConnectedGroupPosition.MIDDLE),
                                color = cs.surfaceContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .pressBounce(pinSource, 0.98f)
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
                        val moreSource = remember { MutableInteractionSource() }
                        Surface(
                            onClick = {
                                haptics.click()
                                onNavigate(HomeDestination.APPS_QUICK_ACTIONS)
                            },
                            interactionSource = moreSource,
                            shape = connectedGroupShape(ConnectedGroupPosition.BOTTOM),
                            color = if (isSwiftTheme) cs.surfaceContainer else cs.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .pressBounce(moreSource, 0.98f)
                                .testTag("home_more_quick_actions")
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 15.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "More quick actions",
                                    style = MaterialTheme.typography.titleMedium.copy(
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.Medium
                                    ),
                                    color = cs.primary
                                )
                                if (isSwiftTheme) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                        contentDescription = "Open apps quick actions",
                                        tint = cs.primary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                } else {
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
            }

            // 5. Messages Quick Actions Segmented Stack
            item {
                HomeQuickCategorySection(
                    sectionTitle = "MESSAGES QUICK ACTIONS",
                    sectionIcon = Icons.Rounded.Chat,
                    accentTint = if (isSwiftTheme) cs.onSurfaceVariant else vault.tintMessages,
                    swiftStyle = isSwiftTheme,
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
                    sectionIcon = if (isSwiftTheme) SwiftCallLogsIcon else Icons.Rounded.Call,
                    accentTint = if (isSwiftTheme) cs.onSurfaceVariant else vault.tintContacts,
                    swiftStyle = isSwiftTheme,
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
                    accentTint = if (isSwiftTheme) cs.onSurfaceVariant else vault.tintPaths,
                    swiftStyle = isSwiftTheme,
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
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = cs.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = if (isSwiftTheme) 24.dp else 28.dp, topEnd = if (isSwiftTheme) 24.dp else 28.dp),
            dragHandle = {
                if (isSwiftTheme) BottomSheetDefaults.DragHandle() else M3ExpressiveSheetDragHandle()
            }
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
                        else onNavigate(HomeDestination.SETTINGS)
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

private val SwiftCallLogsIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "SwiftCallLogs",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        // Phone handset on left/bottom + 3 horizontal log lines at top-right (exact Swift Backup Call Logs glyph)
        path(fill = SolidColor(Color.White)) {
            moveTo(13.5f, 4.5f)
            horizontalLineTo(20.5f)
            verticalLineTo(6.5f)
            horizontalLineTo(13.5f)
            close()
            moveTo(13.5f, 8.25f)
            horizontalLineTo(20.5f)
            verticalLineTo(10.25f)
            horizontalLineTo(13.5f)
            close()
            moveTo(13.5f, 12.0f)
            horizontalLineTo(20.5f)
            verticalLineTo(14.0f)
            horizontalLineTo(13.5f)
            close()
            moveTo(6.54f, 5.0f)
            curveTo(6.6f, 5.89f, 6.75f, 6.76f, 6.99f, 7.59f)
            lineTo(5.79f, 8.79f)
            curveTo(5.38f, 7.59f, 5.12f, 6.32f, 5.03f, 5.0f)
            horizontalLineTo(6.54f)
            moveTo(16.4f, 17.02f)
            curveTo(17.25f, 17.26f, 18.12f, 17.41f, 19.0f, 17.47f)
            verticalLineTo(18.96f)
            curveTo(17.68f, 18.87f, 16.41f, 18.61f, 15.2f, 18.21f)
            lineTo(16.4f, 17.02f)
            moveTo(7.5f, 3.0f)
            horizontalLineTo(4.0f)
            curveTo(3.45f, 3.0f, 3.0f, 3.45f, 3.0f, 4.0f)
            curveTo(3.0f, 13.39f, 10.61f, 21.0f, 20.0f, 21.0f)
            curveTo(20.55f, 21.0f, 21.0f, 20.55f, 21.0f, 20.0f)
            verticalLineTo(16.51f)
            curveTo(21.0f, 15.96f, 20.55f, 15.51f, 20.0f, 15.51f)
            curveTo(18.76f, 15.51f, 17.55f, 15.31f, 16.43f, 14.94f)
            curveTo(16.08f, 14.82f, 15.69f, 14.9f, 15.41f, 15.18f)
            lineTo(13.21f, 17.38f)
            curveTo(10.38f, 15.93f, 8.06f, 13.62f, 6.62f, 10.78f)
            lineTo(8.82f, 8.59f)
            curveTo(9.1f, 8.31f, 9.18f, 7.92f, 9.07f, 7.57f)
            curveTo(8.7f, 6.45f, 8.5f, 5.25f, 8.5f, 4.0f)
            curveTo(8.5f, 3.45f, 8.05f, 3.0f, 7.5f, 3.0f)
            close()
        }
    }.build()
}

private val SwiftWifiWedgeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "SwiftWifiWedge",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        // Solid filled Wi-Fi fan wedge (exact Swift Backup WiFi pill glyph)
        path(fill = SolidColor(Color.White)) {
            moveTo(12.0f, 3.5f)
            curveTo(7.28f, 3.5f, 3.01f, 5.34f, 0.42f, 8.31f)
            lineTo(12.0f, 21.2f)
            lineTo(23.58f, 8.31f)
            curveTo(20.99f, 5.34f, 16.72f, 3.5f, 12.0f, 3.5f)
            close()
        }
    }.build()
}

@Composable
private fun SwiftActionPillPair(
    onDeviceClick: () -> Unit,
    onCloudClick: () -> Unit,
    deviceTag: String = "",
    cloudTag: String = ""
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val haptics = rememberRevHaptics()
    val isExpressive = LocalIsM3Expressive.current
    val pillBg = vault.actionPillContainer
    val pillFg = cs.primary

    if (isExpressive) {
        if (RevFeatureFlags.isCloudEnabled) {
            ConnectedSplitButtons(
                leftText = "From device",
                leftIcon = Icons.Rounded.Smartphone,
                onLeftClick = {
                    haptics.click()
                    onDeviceClick()
                },
                rightText = "From cloud",
                rightIcon = Icons.Rounded.CloudDownload,
                onRightClick = {
                    haptics.click()
                    onCloudClick()
                },
                leftContainer = cs.primaryContainer,
                leftContent = cs.onPrimaryContainer,
                rightContainer = cs.secondaryContainer,
                rightContent = cs.onSecondaryContainer,
                buttonHeight = 46.dp,
                leftTag = deviceTag,
                rightTag = cloudTag
            )
        } else {
            M3ExpressiveButton(
                text = "From device",
                onClick = {
                    haptics.click()
                    onDeviceClick()
                },
                icon = Icons.Rounded.Smartphone,
                style = M3ButtonStyle.TONAL,
                size = M3ButtonSize.DEFAULT,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (deviceTag.isNotBlank()) Modifier.testTag(deviceTag) else Modifier)
            )
        }
        return
    }

    if (RevFeatureFlags.isCloudEnabled) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val leftSource = remember { MutableInteractionSource() }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = leftSource,
                        indication = LocalIndication.current,
                        onClick = {
                            haptics.click()
                            onDeviceClick()
                        }
                    )
                    .pressBounce(leftSource, 0.95f)
                    .then(if (deviceTag.isNotBlank()) Modifier.testTag(deviceTag) else Modifier)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(38.dp)
                        .clip(CircleShape)
                        .background(pillBg)
                ) {
                    Text(
                        text = "From device",
                        color = pillFg,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1
                    )
                }
            }
            val rightSource = remember { MutableInteractionSource() }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .weight(1f)
                    .defaultMinSize(minHeight = 48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = rightSource,
                        indication = LocalIndication.current,
                        onClick = {
                            haptics.click()
                            onCloudClick()
                        }
                    )
                    .pressBounce(rightSource, 0.95f)
                    .then(if (cloudTag.isNotBlank()) Modifier.testTag(cloudTag) else Modifier)
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(38.dp)
                        .clip(CircleShape)
                        .background(pillBg)
                ) {
                    Text(
                        text = "From cloud",
                        color = pillFg,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        maxLines = 1
                    )
                }
            }
        }
    } else {
        val singleSource = remember { MutableInteractionSource() }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(CircleShape)
                .clickable(
                    interactionSource = singleSource,
                    indication = LocalIndication.current,
                    onClick = {
                        haptics.click()
                        onDeviceClick()
                    }
                )
                .pressBounce(singleSource, 0.96f)
                .then(if (deviceTag.isNotBlank()) Modifier.testTag(deviceTag) else Modifier)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp)
                    .clip(CircleShape)
                    .background(pillBg)
            ) {
                Text(
                    text = "From device",
                    color = pillFg,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun HomeQuickCategorySection(
    sectionTitle: String,
    sectionIcon: ImageVector,
    accentTint: Color,
    swiftStyle: Boolean = false,
    backupTitle: String,
    backupSubtitle: String,
    restoreTitle: String,
    restoreSubtitle: String,
    onBackupClick: () -> Unit,
    onRestoreDeviceClick: () -> Unit,
    onRestoreCloudClick: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val haptics = rememberRevHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = if (swiftStyle) 8.dp else 4.dp),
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
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.72.sp
                ),
                color = cs.onSurfaceVariant
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val backupSource = remember { MutableInteractionSource() }
            Surface(
                onClick = {
                    haptics.click()
                    onBackupClick()
                },
                interactionSource = backupSource,
                shape = connectedGroupShape(ConnectedGroupPosition.TOP),
                color = cs.surfaceContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .pressBounce(backupSource, 0.98f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = backupTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = cs.onSurface
                        )
                        Text(
                            text = backupSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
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
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = restoreTitle,
                            style = MaterialTheme.typography.titleMedium,
                            color = cs.onSurface
                        )
                        Text(
                            text = restoreSubtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    }

                    SwiftActionPillPair(
                        onDeviceClick = onRestoreDeviceClick,
                        onCloudClick = onRestoreCloudClick
                    )
                }
            }
        }
    }
}
