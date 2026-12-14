package com.revbackup.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.SdStorage
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import com.revbackup.core.model.DirectoryEntry
import com.revbackup.core.model.StorageVolumeInfo

/**
 * Clean, Swift-style Material 3 folder picker powered by direct storage access.
 * Spacious, uncluttered hierarchy: top navigation bar, compact volume selector + clickable breadcrumb trail,
 * minimal folder list with subtle dividers, and a sticky primary confirmation bar.
 */
@Composable
fun RevNativeFolderPickerDialog(
    title: String,
    confirmLabel: String = "Use this folder",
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
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var showVolumeMenu by remember { mutableStateOf(false) }

    val primaryRoot = remember(volumes) {
        volumes.firstOrNull { !it.removable }?.path?.trimEnd('/')
            ?: volumes.firstOrNull()?.path?.trimEnd('/')
            ?: "/storage/emulated/0"
    }

    LaunchedEffect(initialPath) {
        val target = initialPath?.trim()?.takeIf { it.startsWith("/") } ?: primaryRoot
        if (currentPath.isBlank() || (initialPath != null && currentPath != target)) {
            onBrowse(target)
        }
    }

    val effectivePath = currentPath.ifBlank { primaryRoot }
    val activeVolume = remember(volumes, effectivePath) {
        volumes.firstOrNull { effectivePath.startsWith(it.path.trimEnd('/')) }
            ?: volumes.firstOrNull()
    }
    val activeVolumeRoot = activeVolume?.path?.trimEnd('/') ?: primaryRoot
    val activeVolumeLabel = activeVolume?.label ?: "Internal storage"

    val breadcrumbs = remember(effectivePath, activeVolumeRoot, activeVolumeLabel) {
        val clean = effectivePath.trimEnd('/')
        val list = mutableListOf(activeVolumeLabel to activeVolumeRoot)
        if (clean.startsWith(activeVolumeRoot) && clean.length > activeVolumeRoot.length) {
            val rel = clean.removePrefix(activeVolumeRoot).trim('/')
            var acc = activeVolumeRoot
            rel.split('/').filter { it.isNotBlank() }.forEach { seg ->
                acc += "/$seg"
                list.add(seg to acc)
            }
        } else if (!clean.startsWith(activeVolumeRoot) && clean.isNotBlank()) {
            list.clear()
            var acc = ""
            clean.split('/').filter { it.isNotBlank() }.forEach { seg ->
                acc += "/$seg"
                list.add(seg to acc)
            }
        }
        list
    }

    val visibleDirs = remember(entries, showHidden) {
        entries
            .filter { it.isDirectory }
            .filter { showHidden || !it.name.startsWith(".") }
            .sortedBy { it.name.lowercase() }
    }

    val currentFolderDisplay = remember(effectivePath, activeVolumeRoot, activeVolumeLabel) {
        if (effectivePath.trimEnd('/') == activeVolumeRoot) activeVolumeLabel
        else effectivePath.trimEnd('/').substringAfterLast('/').ifBlank { activeVolumeLabel }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = cs.surface,
            tonalElevation = 2.dp,
            modifier = Modifier
                .fillMaxWidth(0.95f)
                .fillMaxHeight(0.88f)
                .testTag("rev_native_folder_picker_dialog")
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Clean Top App Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val canGoUp = parentPath != null && effectivePath.trimEnd('/') != activeVolumeRoot
                    IconButton(
                        onClick = {
                            if (canGoUp && parentPath != null) onBrowse(parentPath)
                            else onDismiss()
                        },
                        modifier = Modifier.testTag(if (canGoUp) "picker_up_button" else "picker_close_button")
                    ) {
                        Icon(
                            imageVector = if (canGoUp) Icons.AutoMirrored.Rounded.ArrowBack else Icons.Rounded.Close,
                            contentDescription = if (canGoUp) "Up one folder" else "Close",
                            tint = cs.onSurface
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = cs.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = currentFolderDisplay,
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (onCreateDir != null) {
                        IconButton(
                            onClick = { showNewFolderDialog = true },
                            modifier = Modifier.testTag("picker_new_folder_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CreateNewFolder,
                                contentDescription = "Create new folder",
                                tint = cs.onSurfaceVariant
                            )
                        }
                    }

                    IconButton(
                        onClick = { showHidden = !showHidden },
                        modifier = Modifier.testTag("picker_hidden_toggle")
                    ) {
                        Icon(
                            imageVector = if (showHidden) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                            contentDescription = if (showHidden) "Hide hidden folders" else "Show hidden folders",
                            tint = if (showHidden) cs.primary else cs.onSurfaceVariant
                        )
                    }
                }

                // 2. Single Clean Path & Storage Volume Bar
                Surface(
                    color = cs.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (volumes.size > 1) {
                            Box {
                                Surface(
                                    onClick = { showVolumeMenu = true },
                                    shape = CircleShape,
                                    color = cs.secondaryContainer
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = when {
                                                activeVolume?.removable == true && activeVolume.label.contains("usb", true) -> Icons.Rounded.Usb
                                                activeVolume?.removable == true -> Icons.Rounded.SdStorage
                                                else -> Icons.Rounded.Smartphone
                                            },
                                            contentDescription = null,
                                            tint = cs.onSecondaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Icon(
                                            imageVector = Icons.Rounded.ExpandMore,
                                            contentDescription = "Switch storage volume",
                                            tint = cs.onSecondaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                }
                                DropdownMenu(
                                    expanded = showVolumeMenu,
                                    onDismissRequest = { showVolumeMenu = false }
                                ) {
                                    volumes.forEach { vol ->
                                        DropdownMenuItem(
                                            text = { Text(vol.label) },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (vol.removable) Icons.Rounded.SdStorage else Icons.Rounded.Smartphone,
                                                    contentDescription = null
                                                )
                                            },
                                            onClick = {
                                                showVolumeMenu = false
                                                onBrowse(vol.path)
                                            }
                                        )
                                    }
                                }
                            }
                        }

                        LazyRow(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            itemsIndexed(breadcrumbs) { idx, (label, path) ->
                                val isLast = idx == breadcrumbs.lastIndex
                                if (idx > 0) {
                                    Icon(
                                        imageVector = Icons.Rounded.ChevronRight,
                                        contentDescription = null,
                                        tint = cs.onSurfaceVariant.copy(alpha = 0.6f),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Surface(
                                    onClick = { if (!isLast) onBrowse(path) },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (isLast) cs.primaryContainer.copy(alpha = 0.55f) else cs.surfaceContainerLow
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isLast) cs.onPrimaryContainer else cs.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))

                // 3. Clean, Spacious Folder List
                if (visibleDirs.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(cs.surfaceContainerHigh),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.FolderOpen,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant,
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                            Text(
                                text = "No subfolders here",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = cs.onSurface
                            )
                            Text(
                                text = "Tap \"$confirmLabel\" below to pick this folder, or create a new subfolder.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp)
                    ) {
                        itemsIndexed(
                            items = visibleDirs,
                            key = { _, item -> item.path }
                        ) { idx, entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onBrowse(entry.path) }
                                    .padding(horizontal = 20.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(cs.secondaryContainer.copy(alpha = 0.7f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Folder,
                                        contentDescription = null,
                                        tint = cs.onSecondaryContainer,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Text(
                                    text = entry.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = cs.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            if (idx < visibleDirs.lastIndex) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(start = 76.dp, end = 20.dp),
                                    color = cs.outlineVariant.copy(alpha = 0.28f)
                                )
                            }
                        }
                    }
                }

                // 4. Sticky Confirmation Footer
                HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.45f))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(cs.surfaceContainerLow)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = effectivePath,
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Button(
                        onClick = { onConfirm(effectivePath) },
                        shape = CircleShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("picker_confirm_button")
                    ) {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(confirmLabel, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (showNewFolderDialog && onCreateDir != null) {
        var folderName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            title = { Text("New folder") },
            text = {
                OutlinedTextField(
                    value = folderName,
                    onValueChange = { folderName = it },
                    label = { Text("Folder name") },
                    placeholder = { Text("RevBackup") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    enabled = folderName.isNotBlank(),
                    onClick = {
                        onCreateDir(folderName.trim())
                        showNewFolderDialog = false
                    }
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") }
            }
        )
    }
}
