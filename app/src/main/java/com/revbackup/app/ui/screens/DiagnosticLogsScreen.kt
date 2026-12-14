package com.revbackup.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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
import com.revbackup.app.ui.components.AlphabetFastScroller
import com.revbackup.core.model.DiagnosticLogEntry
import com.revbackup.core.model.FgsQuotaStatus
import com.revbackup.core.model.PersistedTaskError
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent Room `SLog` Diagnostic Viewer + Android 15+ 6-hour FGS Quota Card + TaskErrors Recovery.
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
    var levelFilter by rememberSaveable { mutableStateOf("ALL") }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    val filtered = remember(logs, levelFilter, searchQuery) {
        val q = searchQuery.trim()
        logs.filter { e ->
            (levelFilter == "ALL" || e.level.equals(levelFilter, ignoreCase = true)) &&
                (q.isBlank() || e.message.contains(q, true) || e.tag.contains(q, true) || e.category.contains(q, true))
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Diagnostic Logs (SLog)") },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("slog_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = onExportLogs, modifier = Modifier.testTag("slog_export")) {
                        Icon(Icons.Rounded.Share, contentDescription = "Export logs")
                    }
                    IconButton(onClick = onClearLogs, modifier = Modifier.testTag("slog_clear")) {
                        Icon(Icons.Rounded.DeleteSweep, contentDescription = "Clear logs")
                    }
                }
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 16.dp, end = 28.dp, top = 10.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // FGS 6-hour rolling quota card
                item(key = "fgs_quota_card") {
                    val usedMin = (fgsQuota.usedMsInLast24h / 60_000L).coerceAtLeast(0L)
                    val remMin = (fgsQuota.remainingMs / 60_000L).coerceAtLeast(0L)
                    val frac = (fgsQuota.usedMsInLast24h.toFloat() / fgsQuota.maxQuotaMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = when {
                                fgsQuota.exhausted -> MaterialTheme.colorScheme.errorContainer
                                fgsQuota.nearLimit -> MaterialTheme.colorScheme.tertiaryContainer
                                else -> MaterialTheme.colorScheme.surfaceContainerLow
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Android dataSync FGS Quota (24h)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("${usedMin}m / 360m", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            }
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                            Text(
                                "${remMin}m remaining · ${fgsQuota.timeoutCount24h} timeout(s) in last 24h",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // Persisted TaskErrors.txt recovery section
                if (persistedErrors.isNotEmpty()) {
                    item(key = "persisted_errors_card") {
                        Card(
                            shape = RoundedCornerShape(18.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f))
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text("Saved Task Errors (${persistedErrors.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    TextButton(onClick = onClearTaskErrors) { Text("Clear") }
                                }
                                persistedErrors.take(5).forEach { err ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text("${err.opTitle} (${err.item.ifBlank { err.opType }})", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                                            Text(err.errorMessage, style = MaterialTheme.typography.bodySmall)
                                        }
                                        IconButton(onClick = { onDismissTaskError(err.id) }) {
                                            Icon(Icons.Rounded.Close, contentDescription = "Dismiss error", modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Search & Level filters
                item(key = "slog_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search tag, category, or message…") },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().testTag("slog_search")
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("ALL", "INFO", "WARN", "ERROR").forEach { lvl ->
                                FilterChip(
                                    selected = levelFilter == lvl,
                                    onClick = { levelFilter = lvl },
                                    label = { Text(lvl) }
                                )
                            }
                        }
                    }
                }

                if (filtered.isEmpty()) {
                    item {
                        Text(
                            "No matching diagnostic log entries.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 24.dp)
                        )
                    }
                } else {
                    items(filtered, key = { it.id }) { entry ->
                        val tint = when (entry.level) {
                            "ERROR" -> MaterialTheme.colorScheme.error
                            "WARN" -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        Card(
                            shape = RoundedCornerShape(12.dp),
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        "${entry.level} · ${entry.category}/${entry.tag}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = tint
                                    )
                                    Text(
                                        timeFmt.format(Date(entry.timestampMs)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    entry.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace
                                )
                                if (entry.detail.isNotBlank()) {
                                    Text(
                                        entry.detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AlphabetFastScroller(
                listState = listState,
                itemLabels = filtered.map { it.tag },
                headerItemCount = if (persistedErrors.isNotEmpty()) 3 else 2
            )
        }
    }
}
