package com.revbackup.app.ui.screens

import com.revbackup.app.RevFeatureFlags
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce

private enum class GlobalSearchFilter(val label: String) {
    ALL("All"),
    APPS("Apps"),
    FOLDERS("Folders"),
    ACTIONS("Actions"),
    BACKUPS("Snapshots"),
    PHONE_DATA("Phone data")
}

private data class QuickToolResult(
    val title: String,
    val subtitle: String,
    val keywords: String,
    val icon: ImageVector,
    val dest: HomeDestination
)

/**
 * Unified Global Search screen matching stitch_swift_backup_ui_ux_design/global_search/code.html
 */
@Composable
fun GlobalSearchScreen(
    apps: List<AppEntry>,
    backups: List<BackupRecord>,
    pathBackups: List<PathBackupRecord> = emptyList(),
    specialBackups: List<SpecialBackupRecord> = emptyList(),
    destinations: List<DestinationConfig>,
    schedules: List<ScheduleJob>,
    appTags: Map<String, List<String>>,
    isRooted: Boolean,
    getCachedAppIcon: (String) -> Bitmap?,
    loadAppIconAsync: suspend (String) -> Bitmap?,
    onBack: () -> Unit,
    onInspectApp: (AppEntry) -> Unit,
    onNavigateHomeDest: (HomeDestination) -> Unit,
    onOpenSchedules: () -> Unit
) {
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val groupGap = if (isExpressive) 2.dp else 5.dp
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(GlobalSearchFilter.ALL) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    BackHandler(onBack = onBack)

    val quickTools = remember(isRooted) {
        buildList {
            add(
                QuickToolResult(
                    title = if (isRooted) "Messages & RCS" else "Messages",
                    subtitle = if (isRooted) "SMS, MMS & RCS chats" else "SMS & MMS message backups",
                    keywords = "sms mms rcs messages text chat",
                    icon = Icons.Rounded.ChatBubbleOutline,
                    dest = HomeDestination.SPECIAL_MESSAGES
                )
            )
            add(
                QuickToolResult(
                    title = "Contacts & Call Logs",
                    subtitle = "Phonebook, call history & calendar",
                    keywords = "contacts people calls call logs history calendar events vcf",
                    icon = Icons.Rounded.PeopleOutline,
                    dest = HomeDestination.SPECIAL_CONTACTS
                )
            )
            add(
                QuickToolResult(
                    title = if (isRooted) "Wi-Fi & Wallpapers" else "Wallpapers",
                    subtitle = if (isRooted) "Saved Wi-Fi passwords & wallpapers" else "Home & lock screen wallpapers",
                    keywords = if (isRooted) "wifi wlan password network wallpaper look" else "wallpaper background home lock screen",
                    icon = if (isRooted) Icons.Rounded.Wifi else Icons.Rounded.Wallpaper,
                    dest = if (isRooted) HomeDestination.SPECIAL_WIFI else HomeDestination.SPECIAL_WALLPAPER
                )
            )
            add(QuickToolResult("Folders & Media", "Custom folders, photos & documents", "folders paths files documents saf photos", Icons.Rounded.FolderOpen, HomeDestination.PATHS))
            if (isRooted) {
                add(QuickToolResult("Device Settings & Bluetooth", "Paired Bluetooth, Private DNS & prefs", "bluetooth settings dns device paired", Icons.Rounded.Tune, HomeDestination.SPECIAL_DEVICE_BT))
                add(QuickToolResult("System & /data/adb", "Root modules, scripts & Magisk/KSU files", "adb root modules magisk ksu scripts", Icons.Rounded.Terminal, HomeDestination.ADB_TREE))
                add(QuickToolResult("System Mount & Stealth", "Mount APKs & hide from banking apps", "sysmount stealth banking hide susfs mount", Icons.Rounded.VisibilityOff, HomeDestination.SYS_MOUNT))
            }
            add(QuickToolResult("Restore & Transfer", "Restore saved apps, messages, contacts & folders", "migrate restore neo databackup import transfer", Icons.Rounded.PhoneAndroid, HomeDestination.MIGRATE))
        }
    }

    val q = query.trim()
    val matchedApps = remember(apps, appTags, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.APPS) emptyList()
        else apps.filter { app ->
            val tags = appTags[app.packageName].orEmpty()
            q.isEmpty() ||
                app.label.contains(q, ignoreCase = true) ||
                app.packageName.contains(q, ignoreCase = true) ||
                tags.any { it.contains(q, ignoreCase = true) }
        }.sortedByDescending { it.backupCount > 0 }.take(if (q.isEmpty()) 5 else 25)
    }

    val matchedBackups = remember(backups, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.BACKUPS) emptyList()
        else backups.filter { rec ->
            q.isEmpty() ||
                rec.label.contains(q, ignoreCase = true) ||
                rec.packageName.contains(q, ignoreCase = true) ||
                rec.note.contains(q, ignoreCase = true) ||
                rec.tags.any { it.contains(q, ignoreCase = true) }
        }.take(if (q.isEmpty()) 4 else 20)
    }

    val quickActionEntries = remember {
        listOf(
            QuickToolResult("Backup all apps", "Run batch backup for installed apps", "batch backup all apps", Icons.Rounded.Backup, HomeDestination.BACKUP_ALL_APPS),
            QuickToolResult("Backup unbacked apps", "Filter apps with no backup yet", "missing unbacked apps new", Icons.Rounded.CloudOff, HomeDestination.APPS_UNBACKED),
            QuickToolResult("Restore apps from device", "Batch restore saved local app snapshots", "restore apps device reinstall", Icons.Rounded.Restore, HomeDestination.RESTORE_ALL_DEVICE),
            QuickToolResult("Restore folders", "Restore saved folder backups", "restore folders directory", Icons.Rounded.FolderZip, HomeDestination.RESTORE_FOLDERS)
        )
    }
    val matchedQuickActions = remember(quickActionEntries, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.ACTIONS) emptyList()
        else quickActionEntries.filter { act ->
            q.isEmpty() ||
                act.title.contains(q, ignoreCase = true) ||
                act.subtitle.contains(q, ignoreCase = true) ||
                act.keywords.contains(q, ignoreCase = true)
        }
    }

    val matchedPathBackups = remember(pathBackups, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.BACKUPS && filter != GlobalSearchFilter.FOLDERS) emptyList()
        else pathBackups.filter { rec ->
            (q.isEmpty() && filter == GlobalSearchFilter.FOLDERS) || (
                q.isNotEmpty() && (
                    rec.sourcePath.contains(q, ignoreCase = true) ||
                        rec.ref.contains(q, ignoreCase = true)
                    )
                )
        }.take(10)
    }

    val matchedSpecialBackups = remember(specialBackups, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.BACKUPS && filter != GlobalSearchFilter.PHONE_DATA) emptyList()
        else specialBackups.filter { rec ->
            q.isNotEmpty() && (
                rec.categories.any { it.contains(q, ignoreCase = true) } ||
                    rec.createdAt.contains(q, ignoreCase = true)
                )
        }.take(8)
    }

    val matchedTools = remember(quickTools, q, filter) {
        if (filter != GlobalSearchFilter.ALL && filter != GlobalSearchFilter.PHONE_DATA && filter != GlobalSearchFilter.FOLDERS) emptyList()
        else quickTools.filter { tool ->
            (filter != GlobalSearchFilter.FOLDERS || tool.dest == HomeDestination.PATHS) && (
                q.isEmpty() ||
                    tool.title.contains(q, ignoreCase = true) ||
                    tool.subtitle.contains(q, ignoreCase = true) ||
                    tool.keywords.contains(q, ignoreCase = true)
                )
        }
    }

    val matchedCloud = remember(destinations, q, filter) {
        if (!RevFeatureFlags.isCloudEnabled || filter != GlobalSearchFilter.ALL) emptyList()
        else destinations.filter { it.id != "local" }.filter { d ->
            q.isNotEmpty() && (
                d.name.contains(q, ignoreCase = true) ||
                    d.type.contains(q, ignoreCase = true) ||
                    d.pathOrRemote.contains(q, ignoreCase = true) ||
                    d.host.contains(q, ignoreCase = true)
                )
        }
    }

    val matchedSchedules = remember(schedules, q, filter) {
        if (filter != GlobalSearchFilter.ALL) emptyList()
        else schedules.filter { s ->
            q.isNotEmpty() && (
                s.name.contains(q, ignoreCase = true) ||
                    s.cron.contains(q, ignoreCase = true) ||
                    s.destId.contains(q, ignoreCase = true)
                )
        }
    }

    val hasAnyResult = matchedApps.isNotEmpty() || matchedQuickActions.isNotEmpty() ||
        matchedBackups.isNotEmpty() || matchedPathBackups.isNotEmpty() ||
        matchedSpecialBackups.isNotEmpty() || matchedTools.isNotEmpty() ||
        matchedCloud.isNotEmpty() || matchedSchedules.isNotEmpty()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 800.dp)
                    .fillMaxSize()
            ) {
                // Search Bar Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        onClick = onBack,
                        modifier = Modifier.testTag("global_search_back")
                    )

                    Surface(
                        shape = CircleShape,
                        color = if (isExpressive) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier
                            .weight(1f)
                            .height(if (isExpressive) 52.dp else 48.dp)
                            .testTag("global_search_input")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                Icons.Rounded.Search,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                if (query.isEmpty()) {
                                    Text(
                                        text = when {
                                            RevFeatureFlags.isCloudEnabled && isRooted -> "Search apps, backups, Wi-Fi, cloud…"
                                            RevFeatureFlags.isCloudEnabled -> "Search apps, backups, messages, cloud…"
                                            isRooted -> "Search apps, backups, Wi-Fi, folders…"
                                            else -> "Search apps, backups, messages, folders…"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                BasicTextField(
                                    value = query,
                                    onValueChange = { query = it },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = MaterialTheme.colorScheme.onSurface
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .focusRequester(focusRequester)
                                )
                            }
                            if (query.isNotEmpty()) {
                                IconButton(
                                    onClick = { query = "" },
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Clear search", modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

                // Category filter chips
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(GlobalSearchFilter.entries) { f ->
                        val selected = filter == f
                        val chipScheme = LocalRevMotionScheme.current
                        val chipSource = remember { MutableInteractionSource() }
                        val chipRadius by animateDpAsState(
                            targetValue = if (isExpressive) (if (selected) 20.dp else 12.dp) else 20.dp,
                            animationSpec = chipScheme.fastSpatial(),
                            label = "gs_chip_r_${f.name}"
                        )
                        val chipBg by animateColorAsState(
                            targetValue = if (selected) MaterialTheme.colorScheme.primaryContainer else if (isExpressive) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
                            animationSpec = chipScheme.fastEffects(),
                            label = "gs_chip_bg_${f.name}"
                        )
                        Surface(
                            onClick = { filter = f },
                            interactionSource = chipSource,
                            shape = RoundedCornerShape(chipRadius),
                            color = chipBg,
                            contentColor = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .defaultMinSize(minHeight = 38.dp)
                                .then(if (isExpressive) Modifier.pressBounce(chipSource, 0.96f) else Modifier)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.padding(horizontal = 15.dp, vertical = 8.dp)
                            ) {
                                if (isExpressive && selected) {
                                    Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(15.dp))
                                }
                                Text(
                                    text = f.label,
                                    style = if (isExpressive && selected) MaterialTheme.emphasizedTypography.labelMedium else MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .testTag("global_search_results"),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    if (!hasAnyResult) {
                        item {
                            VaultCard(contentPadding = PaddingValues(24.dp)) {
                                EmptyVaultState(
                                    icon = Icons.Rounded.SearchOff,
                                    title = "No matching items",
                                    subtitle = if (RevFeatureFlags.isCloudEnabled) "Try searching by app name, package ID, tag, backup note, Wi-Fi, or cloud destination." else "Try searching by app name, package ID, tag, backup note, or Wi-Fi."
                                )
                            }
                        }
                    }

                    if (matchedQuickActions.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Quick actions")
                                matchedQuickActions.forEachIndexed { idx, act ->
                                    ConnectedGroupItem(
                                        title = act.title,
                                        subtitle = act.subtitle,
                                        icon = act.icon,
                                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        position = groupPositionFor(idx, matchedQuickActions.size),
                                        onClick = { onNavigateHomeDest(act.dest) }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedApps.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(
                                    title = if (q.isEmpty()) "Apps" else "Apps (${matchedApps.size})",
                                    trailing = {
                                        TextButton(onClick = { onNavigateHomeDest(HomeDestination.APPS) }) {
                                            Text("Open all")
                                        }
                                    }
                                )
                                matchedApps.forEachIndexed { idx, app ->
                                    val bmp by produceState(
                                        initialValue = getCachedAppIcon(app.packageName),
                                        key1 = app.packageName
                                    ) {
                                        if (value == null) value = loadAppIconAsync(app.packageName)
                                    }
                                    val tags = appTags[app.packageName].orEmpty()
                                    Surface(
                                        onClick = { onInspectApp(app) },
                                        shape = connectedGroupShape(groupPositionFor(idx, matchedApps.size)),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            AppIconBadge(bitmap = bmp, label = app.label, size = 40.dp)
                                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                                Text(
                                                    text = app.label,
                                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium),
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                val sub = buildString {
                                                    append(RevFormatters.formatBytes(app.apkSizeBytes))
                                                    append(" · ")
                                                    append(if (app.backupCount > 0) "${app.backupCount} backup(s)" else "Needs backup")
                                                    if (tags.isNotEmpty()) append(" · #${tags.joinToString(" #")}")
                                                }
                                                Text(
                                                    text = sub,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = if (app.backupCount > 0) vault.verified else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Icon(
                                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (matchedBackups.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Saved snapshots (${matchedBackups.size})")
                                matchedBackups.forEachIndexed { idx, rec ->
                                    ConnectedGroupItem(
                                        title = "${rec.label} v${rec.versionName.ifBlank { rec.versionCode.toString() }}",
                                        subtitle = buildString {
                                            append(RevFormatters.formatBytes(rec.sizeBytes))
                                            append(" · ")
                                            append(formatFriendlyTimestamp(rec.createdAt).ifBlank { rec.createdAt })
                                            if (rec.note.isNotBlank()) append(" · ${rec.note}")
                                        },
                                        icon = if (rec.encrypted) Icons.Rounded.Lock else Icons.Rounded.Inventory2,
                                        iconBg = vault.verifiedContainer,
                                        iconTint = vault.onVerifiedContainer,
                                        position = groupPositionFor(idx, matchedBackups.size),
                                        onClick = {
                                            val match = apps.firstOrNull { it.packageName == rec.packageName }
                                            if (match != null) onInspectApp(match) else onNavigateHomeDest(HomeDestination.MIGRATE)
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedTools.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Phone data & tools")
                                matchedTools.forEachIndexed { idx, tool ->
                                    ConnectedGroupItem(
                                        title = tool.title,
                                        subtitle = tool.subtitle,
                                        icon = tool.icon,
                                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        position = groupPositionFor(idx, matchedTools.size),
                                        trailing = {
                                            Icon(
                                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        },
                                        onClick = { onNavigateHomeDest(tool.dest) }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedCloud.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Cloud destinations")
                                matchedCloud.forEachIndexed { idx, dest ->
                                    ConnectedGroupItem(
                                        title = dest.name,
                                        subtitle = "${dest.type.uppercase()} · ${dest.pathOrRemote.ifBlank { dest.host }}",
                                        icon = Icons.Rounded.CloudQueue,
                                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        position = groupPositionFor(idx, matchedCloud.size),
                                        onClick = { onNavigateHomeDest(HomeDestination.CLOUD) }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedPathBackups.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Saved folder backups (${matchedPathBackups.size})")
                                matchedPathBackups.forEachIndexed { idx, rec ->
                                    ConnectedGroupItem(
                                        title = rec.sourcePath.substringAfterLast('/').ifBlank { rec.sourcePath },
                                        subtitle = "${RevFormatters.formatBytes(rec.sizeBytes)} · ${formatFriendlyTimestamp(rec.createdAt).ifBlank { rec.sourcePath }}",
                                        icon = Icons.Rounded.FolderZip,
                                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                                        position = groupPositionFor(idx, matchedPathBackups.size),
                                        onClick = { onNavigateHomeDest(HomeDestination.RESTORE_FOLDERS) }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedSpecialBackups.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Saved phone data (${matchedSpecialBackups.size})")
                                matchedSpecialBackups.forEachIndexed { idx, rec ->
                                    val isMsg = rec.categories.any { it == "messages" || it == "rcs" }
                                    ConnectedGroupItem(
                                        title = rec.categories.joinToString(", ") { it.replace('_', ' ').replaceFirstChar { c -> c.uppercase() } },
                                        subtitle = "${RevFormatters.formatBytes(rec.sizeBytes)} · ${formatFriendlyTimestamp(rec.createdAt).ifBlank { rec.createdAt }}",
                                        icon = if (isMsg) Icons.Rounded.Sms else Icons.Rounded.Contacts,
                                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        position = groupPositionFor(idx, matchedSpecialBackups.size),
                                        onClick = {
                                            onNavigateHomeDest(
                                                if (isMsg) HomeDestination.RESTORE_MESSAGES else HomeDestination.RESTORE_CONTACTS
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }

                    if (matchedSchedules.isNotEmpty()) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(groupGap)) {
                                SectionHeader(title = "Schedules")
                                matchedSchedules.forEachIndexed { idx, job ->
                                    val destLabel = destinations.firstOrNull { it.id == job.destId }?.name
                                        ?: if (job.destId == "local") "This phone" else job.destId
                                    val parts = job.atTime.split(":")
                                    val h24 = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 2
                                    val min = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
                                    val amPm = if (h24 < 12) "AM" else "PM"
                                    val h12 = when { h24 == 0 -> 12; h24 > 12 -> h24 - 12; else -> h24 }
                                    val friendlyTime = "%d:%02d %s".format(h12, min, amPm)
                                    ConnectedGroupItem(
                                        title = job.name,
                                        subtitle = if (job.cron == "hourly") "Hourly · $destLabel"
                                        else "${job.cron.replaceFirstChar { it.uppercase() }} at $friendlyTime · $destLabel",
                                        icon = Icons.Rounded.Schedule,
                                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                                        position = groupPositionFor(idx, matchedSchedules.size),
                                        onClick = onOpenSchedules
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
