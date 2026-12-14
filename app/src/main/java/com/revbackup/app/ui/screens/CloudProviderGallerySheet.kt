package com.revbackup.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudProviderGallerySheet(
    isRooted: Boolean,
    binaryStatus: CloudBinaryStatus,
    onFetchCloudBinaries: () -> Unit,
    onSelectProvider: (CloudProviderOption) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var search by remember { mutableStateOf("") }
    var showRcloneOptions by remember { mutableStateOf(binaryStatus.rcloneAvailable) }

    fun filterList(list: List<CloudProviderOption>): List<CloudProviderOption> {
        if (search.isBlank()) return list
        return list.filter {
            it.title.contains(search, ignoreCase = true) ||
                it.subtitle.contains(search, ignoreCase = true) ||
                it.backendKey.contains(search, ignoreCase = true)
        }
    }

    val builtIn = remember(search) { filterList(privateCloudProviders) }
    val servers = remember(search) {
        filterList(proNasProviders.filter { it.flow == CloudProviderFlow.SERVER_NAS })
    }
    val cliProviders = remember(search) {
        filterList(popularCloudProviders + proNasProviders.filter { it.flow != CloudProviderFlow.SERVER_NAS })
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = cs.surfaceContainerLow,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 680.dp)
                .padding(horizontal = 16.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Add cloud storage",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Choose a cloud service or folder to sync your backups",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search services…", maxLines = 1) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                    trailingIcon = {
                        if (search.isNotBlank()) {
                            IconButton(onClick = { search = "" }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    shape = CircleShape,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (builtIn.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Ready to connect (Built-in)",
                        items = builtIn,
                        onSelectProvider = onSelectProvider
                    )
                }
            }

            if (servers.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Self-hosted & NAS",
                        items = servers,
                        onSelectProvider = onSelectProvider
                    )
                }
            }

            if (cliProviders.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Surface(
                            onClick = { showRcloneOptions = !showRcloneOptions },
                            shape = RoundedCornerShape(18.dp),
                            color = cs.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Hub,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "Advanced rclone remotes",
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = cs.onSurface
                                    )
                                    Text(
                                        text = if (binaryStatus.rcloneAvailable) {
                                            "rclone CLI detected — Dropbox, OneDrive, S3 & more available"
                                        } else {
                                            "Optional: requires rclone installed on your device (e.g. Termux)"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Icon(
                                    imageVector = if (showRcloneOptions) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = cs.onSurfaceVariant
                                )
                            }
                        }

                        if (showRcloneOptions) {
                            ProviderGallerySection(
                                title = "rclone CLI providers",
                                items = cliProviders,
                                onSelectProvider = onSelectProvider
                            )
                        }
                    }
                }
            }

            if (builtIn.isEmpty() && servers.isEmpty() && cliProviders.isEmpty()) {
                item {
                    EmptyVaultState(
                        icon = Icons.Rounded.SearchOff,
                        title = "No matching provider",
                        subtitle = "Try WebDAV, Nextcloud, Telegram, Google Drive, or SFTP."
                    )
                }
            }
        }
    }
}

@Composable
private fun ProviderGallerySection(
    title: String,
    items: List<CloudProviderOption>,
    onSelectProvider: (CloudProviderOption) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = cs.primary,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
        )
        items.forEachIndexed { idx, opt ->
            val pos = groupPositionFor(idx, items.size)
            ConnectedGroupItem(
                title = opt.title,
                subtitle = opt.subtitle,
                icon = opt.icon,
                iconBg = cs.secondaryContainer,
                iconTint = cs.onSecondaryContainer,
                position = pos,
                trailing = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (opt.badge.isNotBlank()) {
                            StatusPill(
                                text = opt.badge,
                                color = vault.onVerifiedContainer,
                                containerColor = vault.verifiedContainer
                            )
                        }
                        Icon(
                            Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant
                        )
                    }
                },
                onClick = { onSelectProvider(opt) }
            )
        }
    }
}
