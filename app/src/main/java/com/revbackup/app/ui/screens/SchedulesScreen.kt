package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.revbackup.app.ShortcutsActivity
import com.revbackup.app.service.ExactScheduleAlarmScheduler
import com.revbackup.core.api.SchedulePlannerMath
import com.revbackup.core.index.ScheduleNoticeEntity
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import kotlin.math.roundToInt

private data class PhoneDataScheduleOption(
    val key: String,
    val label: String,
    val icon: ImageVector,
    val rootOnly: Boolean = false
)

private val phoneDataScheduleOptions = listOf(
    PhoneDataScheduleOption("messages", "Messages", Icons.Rounded.Sms),
    PhoneDataScheduleOption("call_logs", "Call History", Icons.Rounded.Call),
    PhoneDataScheduleOption("contacts", "Contacts", Icons.Rounded.Contacts),
    PhoneDataScheduleOption("calendar", "Calendar", Icons.Rounded.Event),
    PhoneDataScheduleOption("wallpaper", "Wallpapers", Icons.Rounded.Wallpaper),
    PhoneDataScheduleOption("wifi", "Wi-Fi", Icons.Rounded.Wifi, rootOnly = true),
    PhoneDataScheduleOption("bluetooth", "Bluetooth", Icons.Rounded.Bluetooth, rootOnly = true),
    PhoneDataScheduleOption("settings", "Settings", Icons.Rounded.Tune, rootOnly = true)
)

private fun formatFriendly12h(hhMm: String): String {
    val parts = hhMm.split(":")
    val hour24 = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
    val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
    val amPm = if (hour24 < 12) "AM" else "PM"
    val hour12 = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    return "%d:%02d %s".format(hour12, minute, amPm)
}

private fun scheduleTargetSummary(
    job: ScheduleJob,
    installedApps: List<AppEntry>,
    appLabelConfigs: List<AppLabelConfig> = emptyList()
): String = when (job.category) {
    "app_config" -> {
        val cfgName = appLabelConfigs.firstOrNull { it.id == job.configId }?.name
        if (!cfgName.isNullOrBlank()) "Config: $cfgName" else "App label config"
    }
    "wifi" -> "Saved Wi-Fi networks"
    "wallpapers" -> "Home & Lock wallpapers"
    "phone_data" -> {
        val labels = job.specialCategories.mapNotNull { key ->
            phoneDataScheduleOptions.firstOrNull { it.key == key }?.label
        }
        if (labels.isEmpty()) "Messages, Calls & Contacts"
        else if (labels.size <= 3) labels.joinToString(", ")
        else "${labels.take(2).joinToString(", ")} +${labels.size - 2} more"
    }
    "folder" -> {
        val folderName = job.folderPath.trimEnd('/').substringAfterLast('/').ifBlank { "Custom folder" }
        "Folder: $folderName"
    }
    else -> when (job.targetMode) {
        "all" -> "All user apps"
        "tag" -> "Tag: ${job.tagFilter.ifBlank { "All" }}"
        "set" -> {
            val firstLabel = installedApps.firstOrNull { it.packageName == job.packages.firstOrNull() }?.label
            when {
                job.packages.isEmpty() -> "Selected apps"
                job.packages.size == 1 -> firstLabel ?: job.packages.first()
                firstLabel != null -> "$firstLabel +${job.packages.size - 1} more"
                else -> "${job.packages.size} apps"
            }
        }
        else -> {
            val pkg = job.packages.firstOrNull().orEmpty()
            installedApps.firstOrNull { it.packageName == pkg }?.label ?: pkg.ifBlank { "1 app" }
        }
    }
}

private fun scheduleCategoryBadge(job: ScheduleJob): Pair<String, ImageVector> = when (job.category) {
    "app_config" -> "App Config" to Icons.Rounded.Bookmarks
    "wifi" -> "Wi-Fi" to Icons.Rounded.Wifi
    "wallpapers" -> "Wallpapers" to Icons.Rounded.Wallpaper
    "phone_data" -> "Phone Data" to Icons.Rounded.Sms
    "folder" -> "Folder" to Icons.Rounded.FolderCopy
    else -> "Apps" to Icons.Rounded.Apps
}

@Composable
fun SchedulesScreen(
    schedules: List<ScheduleJob>,
    scheduleNotices: List<ScheduleNoticeEntity> = emptyList(),
    destinations: List<DestinationConfig>,
    installedApps: List<AppEntry>,
    appTags: Map<String, List<String>> = emptyMap(),
    appLabelConfigs: List<AppLabelConfig> = emptyList(),
    users: List<AndroidUser> = listOf(AndroidUser(0, "Owner (User 0)")),
    isRooted: Boolean,
    config: AppEngineConfig = AppEngineConfig(),
    onSave: (ScheduleJob) -> Unit,
    onDelete: (String) -> Unit,
    onRunNow: (ScheduleJob) -> Unit = {},
    onReorderSchedules: (List<String>) -> Unit = {},
    onOpenCloud: () -> Unit = {},
    onTriggerTick: () -> Unit
) {
    val vault = LocalVaultColors.current
    val cs = MaterialTheme.colorScheme
    val isM3Expressive = LocalIsM3Expressive.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showCreateSheet by remember { mutableStateOf(false) }
    var createInitialCategory by remember { mutableStateOf("apps") }
    var showNewTypeMenu by remember { mutableStateOf(false) }
    var editingJob by remember { mutableStateOf<ScheduleJob?>(null) }
    var pendingDeleteJob by remember { mutableStateOf<ScheduleJob?>(null) }

    var ignoringBatteryOpt by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                runCatching {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
                }.getOrDefault(true)
            } else true
        )
    }
    var canExactAlarms by remember { mutableStateOf(ExactScheduleAlarmScheduler.canScheduleExact(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    ignoringBatteryOpt = runCatching {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
                    }.getOrDefault(true)
                }
                canExactAlarms = ExactScheduleAlarmScheduler.canScheduleExact(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val activeSchedules = remember(schedules) { schedules.filter { it.enabled } }
    val nextActive = activeSchedules.firstOrNull() ?: schedules.firstOrNull()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("schedules_screen_list"),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Schedules",
                        style = if (isM3Expressive) MaterialTheme.emphasizedTypography.headlineMedium
                        else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Automatic backups for apps, messages & folders",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
                if (schedules.isNotEmpty()) {
                    Spacer(Modifier.width(8.dp))
                    Box {
                        if (isM3Expressive) {
                            M3ExpressiveButton(
                                text = "New",
                                icon = Icons.Rounded.Add,
                                style = M3ExpressiveButtonStyle.TONAL,
                                size = M3ExpressiveButtonSize.SMALL,
                                onClick = { showNewTypeMenu = true },
                                modifier = Modifier.testTag("create_schedule_button")
                            )
                        } else {
                            SwiftTonalPillButton(
                                text = "New",
                                icon = Icons.Rounded.Add,
                                onClick = { showNewTypeMenu = true },
                                modifier = Modifier.testTag("create_schedule_button")
                            )
                        }
                        DropdownMenu(
                            expanded = showNewTypeMenu,
                            onDismissRequest = { showNewTypeMenu = false }
                        ) {
                            listOf(
                                Triple("apps", "Apps schedule", Icons.Rounded.Apps),
                                Triple("app_config", "App label config schedule", Icons.Rounded.Bookmarks),
                                Triple("phone_data", "Phone data (SMS/Calls/Contacts)", Icons.Rounded.Sms),
                                Triple("folder", "Folder schedule", Icons.Rounded.FolderCopy),
                                Triple("wifi", "Wi-Fi networks schedule", Icons.Rounded.Wifi),
                                Triple("wallpapers", "Wallpapers schedule", Icons.Rounded.Wallpaper)
                            ).forEach { (catKey, catTitle, catIcon) ->
                                DropdownMenuItem(
                                    text = { Text(catTitle) },
                                    leadingIcon = { Icon(catIcon, contentDescription = null) },
                                    onClick = {
                                        showNewTypeMenu = false
                                        createInitialCategory = catKey
                                        showCreateSheet = true
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (schedules.isEmpty()) {
            // Clean Swift Backup Empty State
            item {
                Surface(
                    shape = RoundedCornerShape(if (isM3Expressive) 28.dp else 18.dp),
                    color = cs.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (isM3Expressive) {
                            M3ExpressiveShapeBadge(
                                icon = Icons.Rounded.EventRepeat,
                                shapeKind = M3ShapeKind.SUNNY,
                                containerColor = cs.primaryContainer,
                                iconTint = cs.onPrimaryContainer,
                                size = 76.dp,
                                iconSize = 34.dp
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(cs.primaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.EventRepeat,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }
                        Text(
                            text = "No schedules yet",
                            style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge
                            else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        Text(
                            text = "Create a schedule to automatically back up your apps, messages, contacts, or folders on Wi-Fi while charging.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        if (isM3Expressive) {
                            M3ExpressiveButton(
                                text = "Create schedule",
                                icon = Icons.Rounded.Add,
                                style = M3ExpressiveButtonStyle.FILLED,
                                size = M3ExpressiveButtonSize.MEDIUM,
                                onClick = { showCreateSheet = true },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("create_schedule_button")
                            )
                        } else {
                            Button(
                                onClick = { showCreateSheet = true },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("create_schedule_button")
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Create schedule", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        } else {
            // POPULATED STATE
            nextActive?.let { nextJob ->
                item {
                    val destLabel = destinations.firstOrNull { it.id == nextJob.destId }?.name
                        ?: if (nextJob.destId == "local") "This phone" else nextJob.destId
                    val (catLabel, catIcon) = scheduleCategoryBadge(nextJob)

                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = cs.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                StatusPill(
                                    text = if (nextJob.enabled) "Next · $catLabel" else "Paused",
                                    icon = catIcon,
                                    color = cs.primary,
                                    containerColor = cs.primaryContainer
                                )
                                FilledTonalButton(
                                    onClick = { onRunNow(nextJob) },
                                    shape = RoundedCornerShape(12.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                    modifier = Modifier
                                        .height(36.dp)
                                        .testTag("schedule_tick_button")
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Run now", style = MaterialTheme.typography.labelMedium)
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (nextJob.cron == "hourly") "Every hour"
                                    else "${nextJob.cron.replaceFirstChar { it.uppercase() }}, ${formatFriendly12h(nextJob.atTime)}",
                                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSurface,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${scheduleTargetSummary(nextJob, installedApps, appLabelConfigs)} · Saves to $destLabel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            // 7-Day Cadence Strip
                            val dayLabels = listOf("M", "T", "W", "T", "F", "S", "S")
                            val activeDaysSet = remember(nextJob) {
                                when {
                                    !nextJob.enabled -> emptySet()
                                    nextJob.cron == "daily" || nextJob.cron == "hourly" -> setOf(0, 1, 2, 3, 4, 5, 6)
                                    nextJob.days.isNotEmpty() -> {
                                        nextJob.days.map { d -> if (d == 0) 6 else (d - 1).coerceIn(0, 6) }.toSet()
                                    }
                                    else -> setOf(6)
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(cs.surfaceContainer)
                                    .padding(horizontal = 6.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                dayLabels.forEachIndexed { idx, letter ->
                                    val isLit = activeDaysSet.contains(idx)
                                    Box(
                                        modifier = Modifier.weight(1f),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(28.dp)
                                                .clip(CircleShape)
                                                .background(if (isLit) cs.primary else Color.Transparent),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = letter,
                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                color = if (isLit) cs.onPrimary else cs.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }

                            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (nextJob.requireWifi) {
                                    item {
                                        StatusPill(
                                            text = "Wi-Fi",
                                            icon = Icons.Rounded.Wifi,
                                            color = cs.onSurfaceVariant,
                                            containerColor = cs.surfaceContainerHigh
                                        )
                                    }
                                }
                                if (nextJob.requireCharging) {
                                    item {
                                        StatusPill(
                                            text = "Charging",
                                            icon = Icons.Rounded.BatteryChargingFull,
                                            color = cs.onSurfaceVariant,
                                            containerColor = cs.surfaceContainerHigh
                                        )
                                    }
                                }
                                item {
                                    StatusPill(
                                        text = "Keep ${nextJob.keepCount}",
                                        icon = Icons.Rounded.AutoDelete,
                                        color = cs.onSurfaceVariant,
                                        containerColor = cs.surfaceContainerHigh
                                    )
                                }
                                if (nextJob.minBattery > 0) {
                                    item {
                                        StatusPill(
                                            text = "${nextJob.minBattery}%+ battery",
                                            icon = Icons.Rounded.BatteryStd,
                                            color = cs.onSurfaceVariant,
                                            containerColor = cs.surfaceContainerHigh
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Background Reliability Banner
            if (!ignoringBatteryOpt && activeSchedules.isNotEmpty()) {
                item {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = vault.warningContainer,
                        contentColor = vault.onWarningContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedules_battery_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(vault.warningContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.BatteryAlert,
                                        contentDescription = null,
                                        tint = vault.onWarningContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Keep schedules reliable",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = vault.onWarningContainer
                                    )
                                    Text(
                                        text = "Battery saver can pause scheduled backups while the screen is off.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = vault.onWarningContainer.copy(alpha = 0.85f)
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                        }
                                    }
                                },
                                shape = CircleShape,
                                color = vault.onWarningContainer,
                                modifier = Modifier.testTag("schedules_allow_background_button")
                            ) {
                                Text(
                                    text = "Allow",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = vault.warningContainer,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (!canExactAlarms && activeSchedules.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                item {
                    Surface(
                        shape = RoundedCornerShape(24.dp),
                        color = cs.secondaryContainer,
                        contentColor = cs.onSecondaryContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("schedules_exact_alarm_banner")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Allow exact backup alarms",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSecondaryContainer
                                )
                                Text(
                                    text = "Lets scheduled backups fire accurately on Android 12+ instead of slipping during Doze.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSecondaryContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                onClick = {
                                    runCatching {
                                        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                                            data = android.net.Uri.parse("package:${context.packageName}")
                                        }
                                        context.startActivity(intent)
                                    }
                                },
                                shape = CircleShape,
                                color = cs.onSecondaryContainer,
                                modifier = Modifier.testTag("schedules_grant_exact_alarm_button")
                            ) {
                                Text(
                                    text = "Grant",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.secondaryContainer,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            // Master Schedule Controls Card
            item {
                val allEnabled = schedules.isNotEmpty() && schedules.all { it.enabled }
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = if (activeSchedules.isNotEmpty()) "${activeSchedules.size} active schedule${if (activeSchedules.size == 1) "" else "s"}" else "All schedules paused",
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "Toggle all routines or run active checks now",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            RevBackupSwitch(
                                checked = allEnabled,
                                onCheckedChange = { enableAll ->
                                    schedules.forEach { job ->
                                        if (job.enabled != enableAll) onSave(job.copy(enabled = enableAll))
                                    }
                                },
                                modifier = Modifier.testTag("schedules_master_switch")
                            )
                        }
                        FilledTonalButton(
                            onClick = onTriggerTick,
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .testTag("schedules_run_due_button")
                        ) {
                            Icon(Icons.Rounded.PlayCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Check & run active schedules", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }

            // Your Routines Section Header
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Your routines",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "${activeSchedules.size} of ${schedules.size} active",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            items(schedules, key = { it.id }) { job ->
                val destName = destinations.firstOrNull { it.id == job.destId }?.name
                    ?: if (job.destId == "local") "This phone" else job.destId
                val freq = job.cron.replaceFirstChar { it.uppercase() }
                val cardBg = if (job.enabled) cs.surfaceContainerHigh else cs.surfaceContainerLow
                val (catLabel, catIcon) = scheduleCategoryBadge(job)

                Surface(
                    onClick = { editingJob = job },
                    shape = RoundedCornerShape(22.dp),
                    color = cardBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                ExpressiveIconBadge(
                                    icon = catIcon,
                                    shape = if (job.enabled) ExpressiveBadgeShape.SCALLOP_8 else ExpressiveBadgeShape.CIRCLE,
                                    containerColor = when {
                                        !job.enabled -> cs.surfaceContainerHighest
                                        job.category == "phone_data" -> cs.secondaryContainer
                                        job.category == "folder" -> cs.tertiaryContainer
                                        else -> cs.primaryContainer
                                    },
                                    iconTint = when {
                                        !job.enabled -> cs.onSurfaceVariant
                                        job.category == "phone_data" -> cs.onSecondaryContainer
                                        job.category == "folder" -> cs.onTertiaryContainer
                                        else -> cs.onPrimaryContainer
                                    },
                                    size = 44.dp,
                                    iconSize = 21.dp
                                )
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = job.name,
                                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (job.enabled) cs.onSurface else cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (job.cron == "hourly") "Hourly · $destName"
                                        else "$freq at ${formatFriendly12h(job.atTime)} · $destName",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            RevBackupSwitch(
                                checked = job.enabled,
                                onCheckedChange = { enabled -> onSave(job.copy(enabled = enabled)) }
                            )
                        }

                        // Target + conditions pills
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            item {
                                StatusPill(
                                    text = scheduleTargetSummary(job, installedApps, appLabelConfigs),
                                    color = cs.onSurface,
                                    containerColor = cs.surfaceContainerHighest
                                )
                            }
                            if (job.category == "apps" && job.items.isNotEmpty()) {
                                item {
                                    val includeText = when {
                                        job.items.size >= 5 -> "Full items"
                                        job.items.contains("data") -> "App + Data"
                                        job.items == listOf("apk") -> "APK only"
                                        else -> "${job.items.size} items"
                                    }
                                    StatusPill(
                                        text = includeText,
                                        color = cs.onSurfaceVariant,
                                        containerColor = cs.surfaceContainer
                                    )
                                }
                            }
                            item {
                                StatusPill(
                                    text = "Keep ${job.keepCount}",
                                    color = cs.onSurfaceVariant,
                                    containerColor = cs.surfaceContainer
                                )
                            }
                            if (job.requireWifi) {
                                item {
                                    StatusPill(
                                        text = "Wi-Fi",
                                        icon = Icons.Rounded.Wifi,
                                        color = cs.onSurfaceVariant,
                                        containerColor = cs.surfaceContainer
                                    )
                                }
                            }
                            if (job.requireCharging) {
                                item {
                                    StatusPill(
                                        text = "Charging",
                                        icon = Icons.Rounded.BatteryChargingFull,
                                        color = cs.onSurfaceVariant,
                                        containerColor = cs.surfaceContainer
                                    )
                                }
                            }
                            if (job.lastRunStatus.isNotBlank()) {
                                item {
                                    val (statusText, statusColor, statusBg) = when (job.lastRunStatus) {
                                        "ok" -> Triple("Last run OK", vault.onVerifiedContainer, vault.verifiedContainer)
                                        "partial" -> Triple("Completed with issues", vault.onWarningContainer, vault.warningContainer)
                                        "blocked" -> Triple(SchedulePlannerMath.humanizeBlockReason(job.lastBlockReason).ifBlank { "Skipped" }, vault.onWarningContainer, vault.warningContainer)
                                        "retry_pending" -> Triple("Retry #${job.consecutiveFailures} in 15m", vault.onWarningContainer, vault.warningContainer)
                                        else -> Triple("Last run failed", vault.onDangerContainer, vault.dangerContainer)
                                    }
                                    StatusPill(
                                        text = statusText,
                                        color = statusColor,
                                        containerColor = statusBg
                                    )
                                }
                            }
                        }

                        // Action row
                        val jobIdx = schedules.indexOfFirst { it.id == job.id }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (job.lastRun.isNotBlank()) "Last run ${formatFriendlyTimestamp(job.lastRun)}"
                                else "$catLabel routine",
                                style = MaterialTheme.typography.labelSmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                if (schedules.size > 1) {
                                    IconButton(
                                        onClick = {
                                            if (jobIdx > 0) {
                                                val ids = schedules.map { it.id }.toMutableList()
                                                val moved = ids.removeAt(jobIdx)
                                                ids.add(jobIdx - 1, moved)
                                                onReorderSchedules(ids)
                                            }
                                        },
                                        enabled = jobIdx > 0,
                                        modifier = Modifier.size(36.dp).testTag("schedule_move_up_${job.id}")
                                    ) {
                                        Icon(
                                            Icons.Rounded.KeyboardArrowUp,
                                            contentDescription = "Move ${job.name} up",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            if (jobIdx in 0 until schedules.lastIndex) {
                                                val ids = schedules.map { it.id }.toMutableList()
                                                val moved = ids.removeAt(jobIdx)
                                                ids.add(jobIdx + 1, moved)
                                                onReorderSchedules(ids)
                                            }
                                        },
                                        enabled = jobIdx in 0 until schedules.lastIndex,
                                        modifier = Modifier.size(36.dp).testTag("schedule_move_down_${job.id}")
                                    ) {
                                        Icon(
                                            Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = "Move ${job.name} down",
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                                var jobMenuOpen by remember { mutableStateOf(false) }
                                FilledTonalButton(
                                    onClick = { onRunNow(job) },
                                    shape = CircleShape,
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .height(40.dp)
                                        .minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Run now", style = MaterialTheme.typography.labelMedium)
                                }
                                Box {
                                    IconButton(
                                        onClick = { jobMenuOpen = true },
                                        modifier = Modifier.minimumInteractiveComponentSize()
                                    ) {
                                        Icon(
                                            Icons.Rounded.MoreVert,
                                            contentDescription = "Schedule options for ${job.name}",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                    DropdownMenu(expanded = jobMenuOpen, onDismissRequest = { jobMenuOpen = false }) {
                                        DropdownMenuItem(
                                            text = { Text("Edit schedule") },
                                            leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                                            onClick = { jobMenuOpen = false; editingJob = job }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Pin Home shortcut") },
                                            leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                                            onClick = {
                                                jobMenuOpen = false
                                                ShortcutsActivity.requestPinShortcut(
                                                    context = context,
                                                    shortcutId = job.id,
                                                    shortLabel = job.name.take(20),
                                                    kind = ShortcutsActivity.KIND_SCHEDULE,
                                                    targetId = job.id
                                                )
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text("Duplicate") },
                                            leadingIcon = { Icon(Icons.Rounded.ContentCopy, contentDescription = null) },
                                            onClick = {
                                                jobMenuOpen = false
                                                onSave(
                                                    job.copy(
                                                        id = "sched_${System.currentTimeMillis()}",
                                                        name = "${job.name} (Copy)",
                                                        lastRun = ""
                                                    )
                                                )
                                            }
                                        )
                                        DropdownMenuItem(
                                            text = { Text(if (job.enabled) "Pause" else "Enable") },
                                            leadingIcon = { Icon(if (job.enabled) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = null) },
                                            onClick = { jobMenuOpen = false; onSave(job.copy(enabled = !job.enabled)) }
                                        )
                                        HorizontalDivider()
                                        DropdownMenuItem(
                                            text = { Text("Delete", color = vault.danger) },
                                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = vault.danger) },
                                            onClick = { jobMenuOpen = false; pendingDeleteJob = job }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (scheduleNotices.isNotEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth().testTag("schedules_recent_notices_card")
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Recent schedule runs",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface
                        )
                        scheduleNotices.take(4).forEach { notice ->
                            val badgeColor = when (notice.status) {
                                "ok" -> vault.verified
                                "partial", "blocked", "retry_pending" -> vault.warning
                                else -> vault.danger
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(badgeColor)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = notice.title,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = if (notice.blockReason.isNotBlank()) "${SchedulePlannerMath.humanizeBlockReason(notice.blockReason).ifBlank { "Skipped" }} · ${notice.detail}" else notice.detail,
                                        style = MaterialTheme.typography.bodySmall,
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

    if (showCreateSheet || editingJob != null) {
        CreateScheduleSheet(
            initialJob = editingJob,
            initialCategory = editingJob?.category ?: createInitialCategory,
            isEditing = editingJob != null,
            destinations = destinations,
            installedApps = installedApps,
            appTags = appTags,
            appLabelConfigs = appLabelConfigs,
            users = users,
            isRooted = isRooted,
            onOpenCloud = {
                showCreateSheet = false
                editingJob = null
                onOpenCloud()
            },
            onConfirm = { job ->
                onSave(job)
                showCreateSheet = false
                editingJob = null
            },
            onDismiss = {
                showCreateSheet = false
                editingJob = null
            }
        )
    }

    pendingDeleteJob?.let { job ->
        DestructiveConfirmDialog(
            title = "Delete Schedule?",
            message = "Remove '${job.name}'? Existing backups will not be deleted.",
            confirmLabel = "Delete",
            onConfirm = { onDelete(job.id); pendingDeleteJob = null },
            onDismiss = { pendingDeleteJob = null }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun CreateScheduleSheet(
    initialJob: ScheduleJob? = null,
    initialCategory: String = "apps",
    isEditing: Boolean = false,
    destinations: List<DestinationConfig>,
    installedApps: List<AppEntry>,
    appTags: Map<String, List<String>> = emptyMap(),
    appLabelConfigs: List<AppLabelConfig> = emptyList(),
    users: List<AndroidUser>,
    isRooted: Boolean,
    onOpenCloud: () -> Unit,
    onConfirm: (ScheduleJob) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val defaultItems = remember(isRooted) {
        if (isRooted) setOf("apk", "data", "permissions") else setOf("apk", "media")
    }
    val everythingItems = remember(isRooted) {
        if (isRooted) setOf("apk", "data", "data_de", "media", "obb", "external", "permissions", "profiles")
        else setOf("apk", "media", "obb", "external")
    }

    var category by remember(initialJob, initialCategory) { mutableStateOf(initialJob?.category ?: initialCategory) }
    var selectedConfigId by remember(initialJob, appLabelConfigs) {
        mutableStateOf(initialJob?.configId?.ifBlank { appLabelConfigs.firstOrNull()?.id.orEmpty() } ?: appLabelConfigs.firstOrNull()?.id.orEmpty())
    }
    var name by remember(initialJob, initialCategory) {
        mutableStateOf(
            initialJob?.name ?: when (initialCategory) {
                "app_config" -> "Nightly Config Backup"
                "wifi" -> "Weekly Wi-Fi Backup"
                "wallpapers" -> "Weekly Wallpapers Backup"
                "phone_data" -> "Nightly Messages & Contacts"
                "folder" -> "Nightly Folder Backup"
                else -> "Nightly Apps Backup"
            }
        )
    }
    var userEditedName by remember(initialJob) { mutableStateOf(isEditing) }
    var action by remember(initialJob) { mutableStateOf(initialJob?.action ?: "backup") }
    var targetMode by remember(initialJob) { mutableStateOf(initialJob?.targetMode ?: "all") }
    var selectedPackages by remember(initialJob) { mutableStateOf(initialJob?.packages?.toSet() ?: emptySet()) }
    var tagFilter by remember(initialJob) { mutableStateOf(initialJob?.tagFilter.orEmpty()) }
    var selectedSpecials by remember(initialJob) {
        mutableStateOf(
            initialJob?.specialCategories?.takeIf { it.isNotEmpty() }?.toSet()
                ?: setOf("messages", "call_logs", "contacts")
        )
    }
    var folderPath by remember(initialJob) { mutableStateOf(initialJob?.folderPath?.ifBlank { "/sdcard/Download" } ?: "/sdcard/Download") }
    var selectedItems by remember(initialJob) {
        mutableStateOf(initialJob?.items?.takeIf { it.isNotEmpty() }?.toSet() ?: defaultItems)
    }
    var backupMode by remember(initialJob) { mutableStateOf(initialJob?.mode ?: "full") }
    var usersSpec by remember(initialJob) { mutableStateOf(initialJob?.usersSpec ?: if (users.size > 1) "all" else "0") }
    var cron by remember(initialJob) { mutableStateOf(initialJob?.cron ?: "daily") }
    var atTime by remember(initialJob) { mutableStateOf(initialJob?.atTime ?: "02:00") }
    var keepCount by remember(initialJob) { mutableIntStateOf(initialJob?.keepCount ?: 5) }
    var destId by remember(initialJob) { mutableStateOf(initialJob?.destId ?: destinations.firstOrNull()?.id ?: "local") }
    var requireWifi by remember(initialJob) { mutableStateOf(initialJob?.requireWifi ?: true) }
    var requireCharging by remember(initialJob) { mutableStateOf(initialJob?.requireCharging ?: true) }
    var minBattery by remember(initialJob) { mutableFloatStateOf((initialJob?.minBattery ?: 25).toFloat()) }
    var selectedDays by remember(initialJob) { mutableStateOf(initialJob?.days?.toSet() ?: setOf(0, 1, 2, 3, 4, 5, 6)) }

    var showAppPicker by remember { mutableStateOf(false) }
    var showTimePickerDialog by remember { mutableStateOf(false) }
    var showCustomItems by remember { mutableStateOf(false) }
    var showAdvancedEngine by remember { mutableStateOf(false) }

    val availableTags = remember(appTags) {
        appTags.values.flatten().distinct().sorted()
    }
    val dayLetters = listOf("S", "M", "T", "W", "T", "F", "S")
    val timePresets = listOf("02:00", "04:00", "12:00", "22:00")

    fun suggestName(cat: String, freq: String) {
        if (userEditedName) return
        val freqPrefix = when (freq) {
            "weekly" -> "Weekly"
            "hourly" -> "Hourly"
            else -> "Nightly"
        }
        name = when (cat) {
            "app_config" -> "$freqPrefix Config Backup"
            "wifi" -> "$freqPrefix Wi-Fi Backup"
            "wallpapers" -> "$freqPrefix Wallpapers Backup"
            "phone_data" -> "$freqPrefix Messages & Contacts"
            "folder" -> "$freqPrefix Folder Backup"
            else -> "$freqPrefix Apps Backup"
        }
    }

    val destLabel = destinations.firstOrNull { it.id == destId }?.name
        ?: if (destId == "local") "This phone" else destId

    val liveSummary = buildString {
        append(
            when (category) {
                "app_config" -> appLabelConfigs.firstOrNull { it.id == selectedConfigId }?.let { "Config: ${it.name}" } ?: "App label config"
                "wifi" -> "Saved Wi-Fi networks"
                "wallpapers" -> "Home & Lock wallpapers"
                "phone_data" -> "${selectedSpecials.size} phone data items"
                "folder" -> "Folder ${folderPath.trimEnd('/').substringAfterLast('/').ifBlank { "Custom" }}"
                else -> when (targetMode) {
                    "all" -> "All user apps"
                    "tag" -> "Tag '${tagFilter.ifBlank { "any" }}'"
                    else -> "${selectedPackages.size} selected app(s)"
                }
            }
        )
        append(" · ")
        append(if (cron == "hourly") "Every hour" else "${cron.replaceFirstChar { it.uppercase() }} at ${formatFriendly12h(atTime)}")
        append(" · $destLabel")
    }

    val canSave = when (category) {
        "app_config" -> selectedConfigId.isNotBlank()
        "wifi", "wallpapers" -> true
        "phone_data" -> selectedSpecials.isNotEmpty()
        "folder" -> folderPath.isNotBlank()
        else -> when (targetMode) {
            "set", "single" -> selectedPackages.isNotEmpty()
            "tag" -> tagFilter.isNotBlank()
            else -> true
        }
    }

    val isM3Expressive = LocalIsM3Expressive.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        dragHandle = {
            if (isM3Expressive) M3ExpressiveSheetDragHandle() else BottomSheetDefaults.DragHandle()
        },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (isEditing) "Edit schedule" else "Create schedule",
                        style = if (isM3Expressive) MaterialTheme.emphasizedTypography.headlineSmall
                        else MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = liveSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // STEP 1: WHAT TO BACK UP
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "1. What to back up",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val categories = listOf(
                            Triple("apps", "Apps", Icons.Rounded.Apps),
                            Triple("app_config", "App Config", Icons.Rounded.Bookmarks),
                            Triple("phone_data", "Phone Data", Icons.Rounded.Sms),
                            Triple("folder", "Folder", Icons.Rounded.FolderCopy),
                            Triple("wifi", "Wi-Fi", Icons.Rounded.Wifi),
                            Triple("wallpapers", "Wallpapers", Icons.Rounded.Wallpaper)
                        )
                        items(categories, key = { it.first }) { (key, label, icon) ->
                            val active = category == key
                            Surface(
                                onClick = {
                                    category = key
                                    suggestName(key, cron)
                                },
                                shape = RoundedCornerShape(18.dp),
                                color = if (active) cs.primaryContainer else cs.surfaceContainerHigh,
                                border = if (active) BorderStroke(1.5.dp, cs.primary) else null,
                                modifier = Modifier
                                    .width(104.dp)
                                    .height(78.dp)
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(horizontal = 8.dp, vertical = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = if (active) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                        modifier = Modifier.size(22.dp)
                                    )
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (active) cs.onPrimaryContainer else cs.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }

                    // Dynamic target options per category
                    VaultCard(
                        containerColor = cs.surfaceContainer,
                        shape = RoundedCornerShape(22.dp),
                        contentPadding = PaddingValues(16.dp)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            when (category) {
                                "apps" -> {
                                    Text(
                                        text = "Which apps",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurfaceVariant
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        val scopes = buildList {
                                            add("all" to "All user apps")
                                            add("set" to "Choose apps")
                                            if (availableTags.isNotEmpty()) add("tag" to "By tag")
                                        }
                                        scopes.forEach { (k, lbl) ->
                                            FilterChip(
                                                selected = targetMode == k || (k == "set" && targetMode == "single"),
                                                onClick = { targetMode = k },
                                                label = { Text(lbl) }
                                            )
                                        }
                                    }

                                    if (targetMode == "set" || targetMode == "single") {
                                        FilledTonalButton(
                                            onClick = { showAppPicker = true },
                                            shape = RoundedCornerShape(16.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                        ) {
                                            Icon(Icons.Rounded.Checklist, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(8.dp))
                                            val previewText = when {
                                                selectedPackages.isEmpty() -> "Tap to pick apps"
                                                selectedPackages.size == 1 -> installedApps.firstOrNull { it.packageName == selectedPackages.first() }?.label ?: "1 app selected"
                                                else -> "${selectedPackages.size} apps selected · Tap to edit"
                                            }
                                            Text(previewText, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }

                                    if (targetMode == "tag") {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            availableTags.forEach { tag ->
                                                FilterChip(
                                                    selected = tagFilter.equals(tag, ignoreCase = true),
                                                    onClick = { tagFilter = tag },
                                                    label = { Text("#$tag") }
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))

                                    // What items to include
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "What to include",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = cs.onSurfaceVariant
                                        )
                                        TextButton(
                                            onClick = { showCustomItems = !showCustomItems },
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) {
                                            Text(if (showCustomItems) "Hide items" else "Customize", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        val presets = listOf(
                                            (if (isRooted) "App + Data" else "App + Media") to defaultItems,
                                            "Everything" to everythingItems,
                                            "App only" to setOf("apk")
                                        )
                                        presets.forEach { (lbl, set) ->
                                            FilterChip(
                                                selected = selectedItems == set,
                                                onClick = { selectedItems = set },
                                                label = { Text(lbl) }
                                            )
                                        }
                                    }
                                    AnimatedVisibility(visible = showCustomItems) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                            modifier = Modifier.padding(top = 4.dp)
                                        ) {
                                            val itemPool = if (isRooted) {
                                                listOf(
                                                    "apk" to "APK",
                                                    "data" to "App Data",
                                                    "data_de" to "Protected",
                                                    "media" to "Media",
                                                    "obb" to "OBB",
                                                    "external" to "Android/data",
                                                    "permissions" to "Permissions",
                                                    "profiles" to "ART Profiles"
                                                )
                                            } else {
                                                listOf("apk" to "APK", "media" to "Media", "obb" to "OBB", "external" to "External")
                                            }
                                            itemPool.forEach { (key, lbl) ->
                                                val checked = selectedItems.contains(key)
                                                FilterChip(
                                                    selected = checked,
                                                    onClick = {
                                                        val next = if (checked) selectedItems - key else selectedItems + key
                                                        if (next.isNotEmpty()) selectedItems = next
                                                    },
                                                    label = { Text(lbl) }
                                                )
                                            }
                                        }
                                    }

                                    if (isRooted && users.size > 1) {
                                        HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.35f))
                                        Text("Phone profiles", style = MaterialTheme.typography.labelLarge, color = cs.onSurfaceVariant)
                                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            item {
                                                FilterChip(
                                                    selected = usersSpec == "all",
                                                    onClick = { usersSpec = "all" },
                                                    label = { Text("All profiles") }
                                                )
                                            }
                                            items(users) { u ->
                                                val selIds = if (usersSpec == "all") emptySet()
                                                else usersSpec.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
                                                val isSel = usersSpec != "all" && selIds.contains(u.id)
                                                FilterChip(
                                                    selected = isSel,
                                                    onClick = {
                                                        val next = if (isSel) selIds - u.id else selIds + u.id
                                                        usersSpec = if (next.isEmpty()) "0" else next.sorted().joinToString(",")
                                                    },
                                                    label = { Text(u.name) }
                                                )
                                            }
                                        }
                                    }

                                    if (isRooted) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { showAdvancedEngine = !showAdvancedEngine }
                                                .padding(vertical = 2.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "Backup mode & advanced",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = cs.onSurfaceVariant
                                            )
                                            Icon(
                                                imageVector = if (showAdvancedEngine) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                contentDescription = null,
                                                tint = cs.onSurfaceVariant
                                            )
                                        }
                                        AnimatedVisibility(visible = showAdvancedEngine) {
                                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                                    val modes = listOf("full" to "Full", "snapshot" to "Snapshot", "mirror" to "Mirror")
                                                    modes.forEachIndexed { idx, (k, lbl) ->
                                                        SegmentedButton(
                                                            selected = backupMode == k,
                                                            onClick = { backupMode = k },
                                                            shape = SegmentedButtonDefaults.itemShape(idx, modes.size)
                                                        ) { Text(lbl, maxLines = 1) }
                                                    }
                                                }
                                                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                                    listOf("backup" to "Auto-Backup", "restore" to "Auto-Restore").forEachIndexed { idx, (k, lbl) ->
                                                        SegmentedButton(
                                                            selected = action == k,
                                                            onClick = { action = k },
                                                            shape = SegmentedButtonDefaults.itemShape(idx, 2)
                                                        ) { Text(lbl, maxLines = 1) }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                "phone_data" -> {
                                    Text(
                                        text = "Choose what to include",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurfaceVariant
                                    )
                                    val visibleOptions = phoneDataScheduleOptions.filter { isRooted || !it.rootOnly }
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        visibleOptions.forEach { opt ->
                                            val checked = selectedSpecials.contains(opt.key)
                                            FilterChip(
                                                selected = checked,
                                                onClick = {
                                                    selectedSpecials = if (checked) selectedSpecials - opt.key else selectedSpecials + opt.key
                                                },
                                                leadingIcon = {
                                                    Icon(opt.icon, contentDescription = null, modifier = Modifier.size(16.dp))
                                                },
                                                label = { Text(opt.label) }
                                            )
                                        }
                                    }
                                    if (!isRooted) {
                                        Text(
                                            text = "Wi-Fi passwords, Bluetooth pairings & system settings unlock automatically with root.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                }

                                "folder" -> {
                                    Text(
                                        text = "Pick a folder to back up",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurfaceVariant
                                    )
                                    val commonFolders = listOf(
                                        "Downloads" to "/sdcard/Download",
                                        "Documents" to "/sdcard/Documents",
                                        "Pictures" to "/sdcard/Pictures",
                                        "Camera" to "/sdcard/DCIM/Camera",
                                        "Music" to "/sdcard/Music"
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        commonFolders.forEach { (label, path) ->
                                            FilterChip(
                                                selected = folderPath == path,
                                                onClick = { folderPath = path },
                                                label = { Text(label) }
                                            )
                                        }
                                    }
                                    OutlinedTextField(
                                        value = folderPath,
                                        onValueChange = { folderPath = it },
                                        label = { Text("Folder path") },
                                        placeholder = { Text("/sdcard/Download") },
                                        shape = RoundedCornerShape(14.dp),
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }

                                "app_config" -> {
                                    Text(
                                        text = "Select an App Label Config",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = cs.onSurfaceVariant
                                    )
                                    if (appLabelConfigs.isEmpty()) {
                                        Text(
                                            text = "No App Label Configs created yet. Create one in Settings → App label configs first.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    } else {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            appLabelConfigs.forEach { cfg ->
                                                FilterChip(
                                                    selected = selectedConfigId == cfg.id,
                                                    onClick = { selectedConfigId = cfg.id },
                                                    label = { Text("${cfg.name} (${cfg.labelName})") }
                                                )
                                            }
                                        }
                                    }
                                }

                                "wifi" -> {
                                    Text(
                                        text = if (isRooted) {
                                            "Automatically backs up all saved Wi-Fi networks and credentials."
                                        } else {
                                            "Requires Root/Shizuku to read Android Wi-Fi system credentials."
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }

                                "wallpapers" -> {
                                    Text(
                                        text = "Automatically snapshots your active Home and Lock screen wallpapers.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // STEP 2: WHEN TO RUN (Friendly Material 3 TimePicker!)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "2. When to run",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        listOf("daily" to "Daily", "weekly" to "Weekly", "hourly" to "Hourly").forEachIndexed { idx, (k, lbl) ->
                            SegmentedButton(
                                selected = cron == k,
                                onClick = {
                                    cron = k
                                    suggestName(category, k)
                                },
                                shape = SegmentedButtonDefaults.itemShape(idx, 3)
                            ) { Text(lbl) }
                        }
                    }

                    if (cron != "hourly") {
                        Surface(
                            onClick = { showTimePickerDialog = true },
                            shape = RoundedCornerShape(20.dp),
                            color = cs.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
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
                                        Icon(Icons.Rounded.Schedule, contentDescription = null, tint = cs.onPrimaryContainer)
                                    }
                                    Column {
                                        Text("Backup time", style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                                        Text(
                                            text = formatFriendly12h(atTime),
                                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                            color = cs.onSurface
                                        )
                                    }
                                }
                                StatusPill(
                                    text = "Change",
                                    color = cs.onPrimaryContainer,
                                    containerColor = cs.primaryContainer
                                )
                            }
                        }

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(timePresets) { t ->
                                FilterChip(
                                    selected = atTime == t,
                                    onClick = { atTime = t },
                                    label = { Text(formatFriendly12h(t)) }
                                )
                            }
                        }
                    }

                    if (cron == "weekly") {
                        Surface(
                            shape = RoundedCornerShape(18.dp),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                dayLetters.forEachIndexed { idx, letter ->
                                    val active = selectedDays.contains(idx)
                                    Surface(
                                        onClick = {
                                            val next = if (active) selectedDays - idx else selectedDays + idx
                                            if (next.isNotEmpty()) selectedDays = next
                                        },
                                        shape = CircleShape,
                                        color = if (active) cs.primary else cs.surfaceContainerHighest,
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = letter,
                                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                                color = if (active) cs.onPrimary else cs.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // STEP 3: WHERE TO SAVE (Always visible + Connect Cloud shortcut)
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "3. Where to save",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val visibleDests = if (RevFeatureFlags.isCloudEnabled) destinations else destinations.filter { it.id == "local" }
                        val allDests = if (visibleDests.any { it.id == "local" }) visibleDests
                        else listOf(DestinationConfig(id = "local", name = "This phone", type = "local", pathOrRemote = "")) + visibleDests
                        items(allDests, key = { it.id }) { d ->
                            val isLocal = d.id == "local"
                            FilterChip(
                                selected = destId == d.id,
                                onClick = { destId = d.id },
                                leadingIcon = {
                                    Icon(
                                        imageVector = if (isLocal) Icons.Rounded.PhoneAndroid else Icons.Rounded.CloudQueue,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = { Text(if (isLocal) "This phone" else d.name) }
                            )
                        }
                        if (RevFeatureFlags.isCloudEnabled) {
                            item {
                                AssistChip(
                                    onClick = onOpenCloud,
                                    leadingIcon = { Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                    label = { Text("Add cloud") }
                                )
                            }
                        }
                    }
                }
            }

            // STEP 4: SMART CONDITIONS & NAME
            item {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "4. Name & conditions",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface
                    )
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; userEditedName = true },
                        label = { Text("Routine name") },
                        shape = RoundedCornerShape(16.dp),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    GroupedListCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Backups to keep", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = "Older copies are cleaned up automatically",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                FilledTonalIconButton(
                                    onClick = { if (keepCount > 1) keepCount-- },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(38.dp)
                                ) { Icon(Icons.Rounded.Remove, contentDescription = "Decrease") }
                                Text(
                                    text = "$keepCount",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                )
                                FilledTonalIconButton(
                                    onClick = { if (keepCount < 30) keepCount++ },
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .size(38.dp)
                                ) { Icon(Icons.Rounded.Add, contentDescription = "Increase") }
                            }
                        }
                        SubtleRowDivider(startIndent = 16.dp)
                        GroupedListRow(
                            title = "Wi-Fi only",
                            subtitle = "Skip when using mobile data",
                            trailing = { RevBackupSwitch(checked = requireWifi, onCheckedChange = { requireWifi = it }) }
                        )
                        SubtleRowDivider(startIndent = 16.dp)
                        GroupedListRow(
                            title = "Only while charging",
                            subtitle = "Run while plugged into power",
                            trailing = { RevBackupSwitch(checked = requireCharging, onCheckedChange = { requireCharging = it }) }
                        )
                        SubtleRowDivider(startIndent = 16.dp)
                        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("Minimum battery", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    text = "${minBattery.roundToInt()}%",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = cs.primary
                                )
                            }
                            Slider(
                                value = minBattery,
                                onValueChange = { minBattery = it },
                                valueRange = 0f..80f,
                                steps = 7
                            )
                        }
                    }
                }
            }

            item {
                Button(
                    enabled = canSave,
                    onClick = {
                        val slug = name.trim().lowercase().replace(Regex("[^a-z0-9_-]"), "_").trim('_')
                            .ifBlank { "sched_${System.currentTimeMillis() % 10000}" }
                        val resolvedTargetMode = when {
                            category != "apps" -> "all"
                            targetMode == "set" && selectedPackages.size == 1 -> "single"
                            else -> targetMode
                        }
                        onConfirm(
                            ScheduleJob(
                                id = if (isEditing) (initialJob?.id ?: slug) else "${slug}_${System.currentTimeMillis() % 1000}",
                                name = name.trim().ifBlank { "Scheduled Backup" },
                                category = category,
                                action = if (category == "apps") action else "backup",
                                targetMode = resolvedTargetMode,
                                packages = if (category == "apps" && (targetMode == "set" || targetMode == "single")) selectedPackages.toList() else emptyList(),
                                tagFilter = if (category == "apps" && targetMode == "tag") tagFilter else "",
                                specialCategories = when (category) {
                                    "phone_data" -> selectedSpecials.toList()
                                    "wifi" -> listOf("wifi")
                                    "wallpapers" -> listOf("wallpaper")
                                    else -> emptyList()
                                },
                                folderPath = if (category == "folder") folderPath.trim() else "",
                                usersSpec = usersSpec,
                                cron = cron,
                                atTime = atTime,
                                mode = backupMode,
                                destId = destId,
                                keepCount = keepCount,
                                items = selectedItems.toList(),
                                requireWifi = requireWifi,
                                requireCharging = requireCharging,
                                minBattery = minBattery.roundToInt(),
                                days = selectedDays.sorted(),
                                enabled = initialJob?.enabled ?: true,
                                lastRun = initialJob?.lastRun.orEmpty(),
                                sortOrder = initialJob?.sortOrder ?: 0,
                                configId = if (category == "app_config") selectedConfigId else ""
                            )
                        )
                    },
                    shape = CircleShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("save_schedule_button")
                ) {
                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (isEditing) "Update schedule" else "Save schedule", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    if (showTimePickerDialog) {
        val parts = atTime.split(":")
        val initHour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
        val initMin = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val pickerState = rememberTimePickerState(initialHour = initHour, initialMinute = initMin, is24Hour = false)

        AlertDialog(
            onDismissRequest = { showTimePickerDialog = false },
            shape = RoundedCornerShape(28.dp),
            containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
            title = {
                Text(
                    "Choose backup time",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    TimePicker(state = pickerState)
                }
            },
            confirmButton = {
                Button(onClick = {
                    atTime = "%02d:%02d".format(pickerState.hour, pickerState.minute)
                    showTimePickerDialog = false
                }) { Text("Set time") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePickerDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showAppPicker) {
        AppPickerDialog(
            apps = installedApps,
            singleSelect = false,
            initialSelection = selectedPackages,
            onConfirm = { picked ->
                selectedPackages = picked
                showAppPicker = false
            },
            onDismiss = { showAppPicker = false }
        )
    }
}

@Composable
internal fun AppPickerDialog(
    apps: List<AppEntry>,
    singleSelect: Boolean = false,
    initialSelection: Set<String> = emptySet(),
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isM3Expressive = LocalIsM3Expressive.current
    var search by remember { mutableStateOf("") }
    var selection by remember(initialSelection) { mutableStateOf(initialSelection) }
    val filtered = remember(apps, search) {
        apps.filter { app ->
            !app.isSystem && (search.isBlank() || app.label.contains(search, true) || app.packageName.contains(search, true))
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = if (isM3Expressive) cs.surfaceContainerHigh else AlertDialogDefaults.containerColor,
        title = {
            Text(
                if (singleSelect) "Choose app" else "Choose apps (${selection.size})",
                style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.headlineSmall
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search apps…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(filtered, key = { it.packageName }) { app ->
                        val isSel = selection.contains(app.packageName)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selection = if (singleSelect) {
                                        setOf(app.packageName)
                                    } else {
                                        if (isSel) selection - app.packageName else selection + app.packageName
                                    }
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (singleSelect) {
                                RadioButton(selected = isSel, onClick = null)
                            } else {
                                Checkbox(checked = isSel, onCheckedChange = null)
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                Text(app.packageName, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(selection) }) { Text("Done") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

private fun formatScheduleBlockLabel(code: String): String = when (code) {
    SchedulePlannerMath.BLOCK_NO_WIFI -> "Waiting for Wi-Fi"
    SchedulePlannerMath.BLOCK_NOT_CHARGING -> "Waiting for charger"
    SchedulePlannerMath.BLOCK_LOW_BATTERY -> "Low battery"
    SchedulePlannerMath.BLOCK_HOT_DEVICE -> "Paused (device hot)"
    else -> code.ifBlank { "Skipped" }
}
