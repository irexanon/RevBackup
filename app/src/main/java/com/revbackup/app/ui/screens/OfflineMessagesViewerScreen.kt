package com.revbackup.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.app.ui.components.M3ExpressiveLoadingIndicator
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.core.model.OfflineChatMessage
import com.revbackup.core.model.OfflineConversationSummary
import com.revbackup.core.model.SpecialBackupRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline SMS/MMS Backup Viewer:
 * Browse backed-up conversations and full message threads directly from local phone-data
 * backups (including encrypted archives unlocked by keyring or explicit passphrase),
 * with search and an optional raw JSON Debug View toggle.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OfflineMessagesViewerScreen(
    specialBackups: List<SpecialBackupRecord>,
    threads: List<OfflineConversationSummary>,
    messagesByThread: Map<String, List<OfflineChatMessage>>,
    isLoading: Boolean,
    error: String?,
    onLoadBackup: (ref: String, passphrase: String) -> Unit,
    onBack: () -> Unit,
    onExportThread: (title: String, messages: List<OfflineChatMessage>, asJson: Boolean) -> Unit = { _, _, _ -> }
) {
    val msgBackups = remember(specialBackups) {
        specialBackups.filter { rec ->
            rec.categories.any { it.equals("messages", true) || it.equals("sms", true) }
        }
    }
    var selectedBackupRef by rememberSaveable { mutableStateOf(msgBackups.firstOrNull()?.ref.orEmpty()) }
    var selectedThreadId by rememberSaveable { mutableStateOf<String?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var debugView by rememberSaveable { mutableStateOf(false) }
    var passphraseInput by remember { mutableStateOf("") }

    LaunchedEffect(selectedBackupRef) {
        if (selectedBackupRef.isNotBlank()) {
            onLoadBackup(selectedBackupRef, passphraseInput)
        }
    }

    BackHandler {
        if (selectedThreadId != null) selectedThreadId = null else onBack()
    }

    val activeThread = remember(selectedThreadId, threads) {
        threads.firstOrNull { it.threadId == selectedThreadId }
    }
    val timeFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = activeThread?.displayName ?: "Offline Messages Viewer",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (activeThread != null) {
                            Text(
                                "${activeThread.messageCount} message(s)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (selectedThreadId != null) selectedThreadId = null else onBack()
                        },
                        modifier = Modifier.testTag("offline_messages_back")
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (selectedThreadId != null) {
                        var exportMenuOpen by remember { mutableStateOf(false) }
                        FilterChip(
                            selected = debugView,
                            onClick = { debugView = !debugView },
                            label = { Text("JSON") },
                            modifier = Modifier.testTag("offline_messages_debug_toggle")
                        )
                        Box {
                            IconButton(
                                onClick = { exportMenuOpen = true },
                                modifier = Modifier.testTag("offline_messages_export_menu")
                            ) {
                                Icon(Icons.Rounded.Share, contentDescription = "Export conversation")
                            }
                            DropdownMenu(
                                expanded = exportMenuOpen,
                                onDismissRequest = { exportMenuOpen = false }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Export as TXT") },
                                    leadingIcon = { Icon(Icons.Rounded.Description, contentDescription = null) },
                                    onClick = {
                                        exportMenuOpen = false
                                        val title = activeThread?.displayName ?: "conversation"
                                        val msgs = messagesByThread[selectedThreadId].orEmpty()
                                        onExportThread(title, msgs, false)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("Export as JSON") },
                                    leadingIcon = { Icon(Icons.Rounded.Code, contentDescription = null) },
                                    onClick = {
                                        exportMenuOpen = false
                                        val title = activeThread?.displayName ?: "conversation"
                                        val msgs = messagesByThread[selectedThreadId].orEmpty()
                                        onExportThread(title, msgs, true)
                                    }
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (msgBackups.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(24.dp)
                    ) {
                        Icon(Icons.Rounded.Sms, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("No local Messages backups yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "Create a Phone Data backup containing Messages first, then inspect any conversation offline right here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                return@Column
            }

            if (selectedThreadId == null) {
                // Backup selector chips + search bar
                if (msgBackups.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        msgBackups.take(4).forEachIndexed { idx, rec ->
                            FilterChip(
                                selected = rec.ref == selectedBackupRef,
                                onClick = { selectedBackupRef = rec.ref },
                                label = { Text(if (idx == 0) "Latest" else rec.createdAt.take(10)) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search contacts or message text…") },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("offline_messages_search")
                )

                if (error != null) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(error, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                OutlinedTextField(
                                    value = passphraseInput,
                                    onValueChange = { passphraseInput = it },
                                    placeholder = { Text("Archive password") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                Button(onClick = { onLoadBackup(selectedBackupRef, passphraseInput) }) {
                                    Text("Unlock")
                                }
                            }
                        }
                    }
                }

                if (isLoading) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        if (LocalIsM3Expressive.current) {
                            M3ExpressiveLoadingIndicator(size = 48.dp, contained = true)
                        } else {
                            CircularProgressIndicator()
                        }
                    }
                } else {
                    val q = searchQuery.trim()
                    val filteredThreads = remember(threads, q, messagesByThread) {
                        if (q.isBlank()) threads
                        else threads.filter { t ->
                            t.address.contains(q, ignoreCase = true) ||
                                t.snippet.contains(q, ignoreCase = true) ||
                                messagesByThread[t.threadId].orEmpty().any { it.body.contains(q, ignoreCase = true) }
                        }
                    }
                    LazyColumn(
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(filteredThreads, key = { it.threadId }) { thread ->
                            Card(
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { selectedThreadId = thread.threadId }
                            ) {
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Icon(Icons.Rounded.Person, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                thread.displayName,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (thread.lastDateMs > 0L) {
                                                Text(
                                                    timeFormat.format(Date(thread.lastDateMs)),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                            }
                                        }
                                        Text(
                                            thread.snippet.ifBlank { "(Attachment / empty body)" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Badge { Text("${thread.messageCount}") }
                                }
                            }
                        }
                    }
                }
            } else {
                val threadMessages = remember(selectedThreadId, messagesByThread) {
                    messagesByThread[selectedThreadId].orEmpty()
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(threadMessages) { msg ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (msg.isSent) Arrangement.End else Arrangement.Start
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = if (msg.isSent) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                },
                                modifier = Modifier.widthIn(max = 310.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (debugView) {
                                        Text(
                                            text = msg.rawJson.ifBlank { "{\"address\":\"${msg.address}\",\"type\":${msg.typeCode}}" },
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = MonoFontFamily
                                        )
                                    } else {
                                        if (msg.subject.isNotBlank()) {
                                            Text(msg.subject, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                                        }
                                        Text(
                                            text = msg.body.ifBlank { "(No text body)" },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (msg.isSent) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                    if (msg.dateMs > 0L) {
                                        Text(
                                            text = timeFormat.format(Date(msg.dateMs)),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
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
