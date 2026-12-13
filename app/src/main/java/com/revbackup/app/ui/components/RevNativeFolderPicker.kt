package com.revbackup.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.core.model.DirectoryEntry
import com.revbackup.core.model.StorageVolumeInfo

/**
 * RevBackup's built-in direct-storage folder picker powered by All Files Access + Root FUSE bypass.
 * Completely replaces Android SAF (OpenDocumentTree) with a fast, predictable native browser.
 */
@Composable
fun RevNativeFolderPickerDialog(
    title: String,
    confirmLabel: String = "Select this folder",
    initialPath: String? = null,
    volumes: List<StorageVolumeInfo>,
    currentPath: String,
    parentPath: String?,
    entries: List<DirectoryEntry>,
    onBrowse: (String) -> Unit,
    onCreateDir: ((String) -> Unit)? = null,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var showHidden by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }

    val primaryRoot = remember(volumes) {
        volumes.firstOrNull()?.path?.trimEnd('/') ?: "/storage/emulated/0"
    }

    LaunchedEffect(initialPath) {
        val target = initialPath?.takeIf { it.isNotBlank() } ?: currentPath.ifBlank { primaryRoot }
        if (target.isNotBlank()) onBrowse(target)
    }

    val breadcrumbs = remember(currentPath) {
        val clean = currentPath.trimEnd('/')
        if (clean.isBlank()) listOf("/" to "/")
        else {
            val parts = clean.split('/').filter { it.isNotBlank() }
            val list = mutableListOf<Pair<String, String>>()
            var acc = ""
            parts.forEach { part ->
                acc += "/$part"
                list.add(part to acc)
            }
            list.takeLast(4)
        }
    }

    val quickFolders = remember(primaryRoot) {
        listOf(
            "Downloads" to "$primaryRoot/Download",
            "Documents" to "$primaryRoot/Documents",
            "Pictures" to "$primaryRoot/Pictures",
            "Camera" to "$primaryRoot/DCIM/Camera"
        )
    }

    val folderEntries = remember(entries, showHidden) {
        entries.filter { it.isDirectory && (showHidden || !it.name.startsWith(".")) }
            .sortedBy { it.name.lowercase() }
    }
    val fileCount = remember(entries, showHidden) {
        entries.count { !it.isDirectory && (showHidden || !it.name.startsWith(".")) }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = cs.surfaceContainerLow,
            tonalElevation = 4.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 24.dp)
                .fillMaxHeight(0.84f)
                .testTag("native_folder_picker_dialog")
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 20.dp, end = 12.dp, top = 16.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = currentPath.ifBlank { primaryRoot },
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = MonoFontFamily,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close folder picker")
                    }
                }

                // Volume & quick-jump chips
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(volumes) { vol ->
                        FilterChip(
                            selected = currentPath.trimEnd('/') == vol.path.trimEnd('/'),
                            onClick = { onBrowse(vol.path) },
                            shape = CircleShape,
                            leadingIcon = { Icon(Icons.Rounded.SdStorage, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text(vol.label) }
                        )
                    }
                    items(quickFolders) { (label, folderPath) ->
                        FilterChip(
                            selected = currentPath.trimEnd('/') == folderPath.trimEnd('/'),
                            onClick = { onBrowse(folderPath) },
                            shape = CircleShape,
                            leadingIcon = { Icon(Icons.Rounded.Folder, contentDescription = null, modifier = Modifier.size(15.dp)) },
                            label = { Text(label) }
                        )
                    }
                }

                Spacer(Modifier.height(6.dp))

                // Navigation toolbar + breadcrumbs
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalIconButton(
                        onClick = { parentPath?.let(onBrowse) },
                        enabled = parentPath != null,
                        modifier = Modifier
                            .size(42.dp)
                            .testTag("native_picker_up_button")
                    ) {
                        Icon(Icons.Rounded.ArrowUpward, contentDescription = "Up one folder")
                    }
                    if (onCreateDir != null) {
                        FilledTonalIconButton(
                            onClick = { showCreateDialog = true },
                            modifier = Modifier
                                .size(42.dp)
                                .testTag("native_picker_new_folder_button")
                        ) {
                            Icon(Icons.Rounded.CreateNewFolder, contentDescription = "New folder")
                        }
                    }
                    FilledTonalIconButton(
                        onClick = { showHidden = !showHidden },
                        modifier = Modifier.size(42.dp)
                    ) {
                        Icon(
                            if (showHidden) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                            contentDescription = if (showHidden) "Hide dotfiles" else "Show hidden folders"
                        )
                    }
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(breadcrumbs.indices.toList()) { i ->
                            val (label, path) = breadcrumbs[i]
                            if (i > 0) {
                                Icon(
                                    Icons.Rounded.ChevronRight,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            AssistChip(
                                onClick = { onBrowse(path) },
                                shape = CircleShape,
                                label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))

                // Folder listing
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (folderEntries.isEmpty()) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(56.dp)
                                            .clip(CircleShape)
                                            .background(cs.surfaceContainerHighest),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            Icons.Rounded.FolderOpen,
                                            contentDescription = null,
                                            tint = cs.primary,
                                            modifier = Modifier.size(28.dp)
                                        )
                                    }
                                    Text(
                                        text = if (fileCount > 0) "$fileCount file(s) inside this folder" else "No subfolders inside",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = "Tap '$confirmLabel' below to use this folder.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    } else {
                        items(folderEntries.size, key = { idx -> folderEntries[idx].path }) { idx ->
                            val entry = folderEntries[idx]
                            ConnectedGroupItem(
                                title = entry.name,
                                subtitle = "Tap to open",
                                icon = Icons.Rounded.Folder,
                                iconBg = cs.tertiaryContainer,
                                iconTint = cs.onTertiaryContainer,
                                position = groupPositionFor(idx, folderEntries.size),
                                trailing = {
                                    Icon(
                                        Icons.Rounded.ChevronRight,
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant
                                    )
                                },
                                onClick = { onBrowse(entry.path) }
                            )
                        }
                        if (fileCount > 0) {
                            item {
                                Text(
                                    text = "+ $fileCount file(s) in this folder",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = cs.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 6.dp, start = 4.dp)
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))

                // Bottom actions
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text("Cancel")
                    }
                    Button(
                        onClick = { onConfirm(currentPath.ifBlank { primaryRoot }) },
                        shape = CircleShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("native_picker_confirm_button")
                    ) {
                        Text(confirmLabel, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    if (showCreateDialog && onCreateDir != null) {
        var newName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("Create folder") },
            text = {
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Folder name") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = newName.isNotBlank(),
                    onClick = {
                        val trimmed = newName.trim()
                        if (trimmed.isNotEmpty()) {
                            val newPath = "${currentPath.trimEnd('/')}/$trimmed"
                            onCreateDir(newPath)
                            onBrowse(newPath)
                        }
                        showCreateDialog = false
                    }
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") }
            }
        )
    }
}
