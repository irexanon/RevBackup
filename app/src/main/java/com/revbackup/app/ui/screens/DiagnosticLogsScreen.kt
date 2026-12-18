package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.graphics.Color
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.core.model.DiagnosticLogEntry
import com.revbackup.core.model.FgsQuotaStatus
import com.revbackup.core.model.PersistedTaskError
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic Logs & Background Runtime Viewer (Material 3).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticLogsScreen(
    logs: List<DiagnosticLogEntry>,
    fgsQuota: FgsQuotaStatus,
    persistedErrors: List<PersistedTaskError>,
    onClearLogs: () -> Unit,
    onExportLogs: () -> Unit,
    onDismissTaskError: (String) -> Unit,
    onClearTaskErrors: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    var levelFilter by rememberSaveable { mutableStateOf("ALL") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val timeFmt = remember { SimpleDateFormat("MMM d · HH:mm:ss", Locale.getDefault()) }

    val filtered = remember(logs, levelFilter, searchQuery) {
        val q = searchQuery.trim()
        logs.filter { e ->
            (levelFilter == "ALL" || e.level.equals(levelFilter, ignoreCase = true)) &&
                (q.isBlank() || e.message.contains(q, true) || e.tag.contains(q, true) || e.category.contains(q, true))
        }
    }

    Scaffold(
        containerColor = cs.surface,
        topBar = {
            SubScreenTopBar(
                title = "Diagnostic logs",
                subtitle = "${logs.size} recorded event(s)",
                onBack = onBack,
                actions = {
                    IconButton(
                        onClick = onExportLogs,
                        modifier = Modifier.minimumInteractiveComponentSize().testTag("slog_export")
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = "Export logs")
                    }
                    IconButton(
                        onClick = onClearLogs,
                        modifier = Modifier.minimumInteractiveComponentSize().testTag("slog_clear")
                    ) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear logs")
                    }
                }
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 28.dp, top = 8.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Background runtime allowance card (friendly phrasing for 6h Android FGS quota)
                item(key = "fgs_quota_card") {
                    val usedMin = (fgsQuota.usedMsInLast24h / 60_000L).coerceAtLeast(0L)
                    val remMin = (fgsQuota.remainingMs / 60_000L).coerceAtLeast(0L)
                    val frac = (fgsQuota.usedMsInLast24h.toFloat() / fgsQuota.maxQuotaMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                    val container = when {
                        fgsQuota.exhausted -> vault.dangerContainer
                        fgsQuota.nearLimit -> vault.warningContainer
                        else -> cs.surfaceContainerLow
                    }
                    VaultCard(containerColor = container) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Background run time (24h)",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "Android allows up to 6 hours of background backup time per day",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            StatusPill(
                                text = "${usedMin}m / 360m",
                                color = if (fgsQuota.exhausted) vault.onDangerContainer else cs.onPrimaryContainer,
                                containerColor = if (fgsQuota.exhausted) vault.dangerContainer else cs.primaryContainer
                            )
                        }
                        if (isExpressive) {
                            M3ExpressiveWavyLinearProgress(
                                progress = frac,
                                color = if (fgsQuota.exhausted) cs.error else cs.primary,
                                trackColor = cs.secondaryContainer,
                                strokeWidth = 4.dp,
                                amplitude = 2.5.dp,
                                showStopIndicator = true
                            )
                        } else {
                            LinearProgressIndicator(
                                progress = { frac },
                                modifier = Modifier.fillMaxWidth(),
                                color = if (fgsQuota.exhausted) cs.error else cs.primary,
                                trackColor = cs.surfaceContainerHighest
                            )
                        }
                        Text(
                            text = "${remMin} minutes remaining today" +
                                if (fgsQuota.timeoutCount24h > 0) " · ${fgsQuota.timeoutCount24h} pause(s)" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }

                // Saved task errors recovery card
                if (persistedErrors.isNotEmpty()) {
                    item(key = "persisted_errors_card") {
                        VaultCard(containerColor = vault.dangerContainer.copy(alpha = 0.65f)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Recent task issues (${persistedErrors.size})",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = vault.onDangerContainer
                                )
                                TextButton(onClick = onClearTaskErrors) { Text("Clear all") }
                            }
                            persistedErrors.take(5).forEach { err ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = cs.surface.copy(alpha = 0.72f)
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${err.opTitle} · ${err.item.ifBlank { err.opType }}",
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = err.errorMessage,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onSurfaceVariant
                                            )
                                        }
                                        IconButton(
                                            onClick = { onDismissTaskError(err.id) },
                                            modifier = Modifier.minimumInteractiveComponentSize()
                                        ) {
                                            Icon(Icons.Rounded.Close, contentDescription = "Dismiss issue", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Search & Level filter chips
                item(key = "slog_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (isExpressive) {
                            TextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Search logs…") },
                                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(Icons.Rounded.Clear, contentDescription = "Clear search")
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = CircleShape,
                                colors = TextFieldDefaults.colors(
                                    focusedContainerColor = cs.surfaceContainerHighest,
                                    unfocusedContainerColor = cs.surfaceContainerHighest,
                                    focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent,
                                    disabledIndicatorColor = Color.Transparent
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("slog_search")
                            )
                            M3ExpressiveConnectedButtonGroup(
                                options = listOf(
                                    M3ConnectedOption("ALL", "All"),
                                    M3ConnectedOption("INFO", "Info"),
                                    M3ConnectedOption("WARN", "Warn"),
                                    M3ConnectedOption("ERROR", "Error")
                                ),
                                selectedId = levelFilter,
                                onSelect = { levelFilter = it },
                                height = 42.dp
                            )
                        } else {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = { searchQuery = it },
                                placeholder = { Text("Search logs…") },
                                leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        IconButton(onClick = { searchQuery = "" }) {
                                            Icon(Icons.Rounded.Clear, contentDescription = "Clear search")
                                        }
                                    }
                                },
                                singleLine = true,
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("slog_search")
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(
                                    "ALL" to "All",
                                    "INFO" to "Info",
                                    "WARN" to "Warnings",
                                    "ERROR" to "Errors"
                                ).forEach { (key, label) ->
                                    FilterChip(
                                        selected = levelFilter == key,
                                        onClick = { levelFilter = key },
                                        label = { Text(label) }
                                    )
                                }
                            }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item {
                        EmptyVaultState(
                            icon = Icons.Rounded.Terminal,
                            title = "No matching logs",
                            subtitle = "Events will appear here as backups, restores, and cloud syncs run."
                        )
                    }
                } else {
                    itemsIndexed(filtered, key = { _, it -> it.id }) { idx, entry ->
                        val (pillFg, pillBg) = when (entry.level) {
                            "ERROR" -> vault.onDangerContainer to vault.dangerContainer
                            "WARN" -> vault.onWarningContainer to vault.warningContainer
                            else -> cs.onPrimaryContainer to cs.primaryContainer
                        }
                        val rowShape = if (isExpressive) {
                            connectedGroupShape(groupPositionFor(idx, filtered.size))
                        } else {
                            RoundedCornerShape(16.dp)
                        }
                        Surface(
                            shape = rowShape,
                            color = cs.surfaceContainerLow
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        StatusPill(text = entry.level, color = pillFg, containerColor = pillBg)
                                        Text(
                                            text = "${entry.category}/${entry.tag}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = timeFmt.format(Date(entry.timestampMs)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Text(
                                    text = entry.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = MonoFontFamily
                                )
                                if (entry.detail.isNotBlank()) {
                                    Text(
                                        text = entry.detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                item { Spacer(Modifier.navigationBarsPadding()) }
            }

            AlphabetFastScroller(
                listState = listState,
                itemLabels = filtered.map { it.tag },
                headerItemCount = if (persistedErrors.isNotEmpty()) 3 else 2
            )
        }
    }
}
