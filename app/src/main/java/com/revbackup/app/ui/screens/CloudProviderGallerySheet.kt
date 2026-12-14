package com.revbackup.app.ui.screens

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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudProviderGallerySheet(
    isRooted: Boolean,
    binaryStatus: CloudBinaryStatus,
    isInstallingRclone: Boolean = false,
    onFetchCloudBinaries: () -> Unit,
    onSelectProvider: (CloudProviderOption) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    var search by remember { mutableStateOf("") }

    fun filterList(list: List<CloudProviderOption>): List<CloudProviderOption> {
        if (search.isBlank()) return list
        return list.filter {
            it.title.contains(search, ignoreCase = true) ||
                it.subtitle.contains(search, ignoreCase = true) ||
                it.backendKey.contains(search, ignoreCase = true)
        }
    }

    val popular = remember(search) { filterList(popularCloudProviders) }
    val priv = remember(search) { filterList(privateCloudProviders) }
    val pro = remember(search) { filterList(proNasProviders) }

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
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Add cloud drive",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Connect Google Drive, Dropbox, OneDrive, Nextcloud, NAS, or Telegram",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search cloud drives…", maxLines = 1) },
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

            if (!binaryStatus.rcloneAvailable) {
                item {
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = vault.warningContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "rclone engine not installed",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = vault.onWarningContainer
                                )
                                Text(
                                    text = "Install official rclone once for Dropbox, OneDrive, MEGA, Google Drive OAuth & S3.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = vault.onWarningContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Button(
                                onClick = onFetchCloudBinaries,
                                enabled = !isInstallingRclone,
                                shape = CircleShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = vault.onWarningContainer,
                                    contentColor = vault.warningContainer
                                ),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                modifier = Modifier.testTag("gallery_install_rclone_button")
                            ) {
                                if (isInstallingRclone) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = vault.warningContainer
                                    )
                                } else {
                                    Text("Install", fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            } else {
                item {
                    StatusPill(
                        text = "rclone engine ready — OAuth & S3 drives active",
                        icon = Icons.Rounded.CheckCircle,
                        color = vault.onVerifiedContainer,
                        containerColor = vault.verifiedContainer
                    )
                }
            }

            if (popular.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Popular cloud drives",
                        items = popular,
                        onSelectProvider = onSelectProvider
                    )
                }
            }

            if (priv.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Private & built-in",
                        items = priv,
                        onSelectProvider = onSelectProvider
                    )
                }
            }

            if (pro.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Home NAS, S3 buckets & custom",
                        items = pro,
                        onSelectProvider = onSelectProvider
                    )
                }
            }

            if (popular.isEmpty() && priv.isEmpty() && pro.isEmpty()) {
                item {
                    EmptyVaultState(
                        icon = Icons.Rounded.SearchOff,
                        title = "No matching provider",
                        subtitle = "Try Google Drive, Dropbox, OneDrive, WebDAV, Nextcloud, Telegram, or SFTP."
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
