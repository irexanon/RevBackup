package com.revbackup.app.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.model.*
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.viewmodel.CloudUiState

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
            contentPadding = PaddingValues(top = 6.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Connect cloud storage",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Choose any cloud service, private server, or encrypted repo",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            item {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search cloud providers…", maxLines = 1) },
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

            if (isRooted && !binaryStatus.rcloneAvailable) {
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Cloud engine not downloaded yet",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                                    color = vault.onWarningContainer
                                )
                                Text(
                                    text = "Install rclone & restic once for Dropbox, OneDrive, S3 & more.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = vault.onWarningContainer.copy(alpha = 0.85f)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                onClick = onFetchCloudBinaries,
                                shape = CircleShape,
                                color = vault.onWarningContainer
                            ) {
                                Text(
                                    text = "Install",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = vault.warningContainer,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }
                }
            }

            if (priv.isNotEmpty() && !isRooted) {
                item {
                    ProviderGallerySection(
                        title = "Works without root",
                        items = priv.filter { !it.requiresRoot },
                        isRooted = false,
                        onSelect = onSelectProvider
                    )
                }
            }

            if (popular.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Popular cloud drives",
                        items = popular,
                        isRooted = isRooted,
                        onSelect = onSelectProvider
                    )
                }
            }

            if (priv.isNotEmpty()) {
                val list = if (isRooted) priv else priv.filter { it.requiresRoot }
                if (list.isNotEmpty()) {
                    item {
                        ProviderGallerySection(
                            title = "Private & self-hosted",
                            items = list,
                            isRooted = isRooted,
                            onSelect = onSelectProvider
                        )
                    }
                }
            }

            if (pro.isNotEmpty()) {
                item {
                    ProviderGallerySection(
                        title = "Home NAS, S3 buckets & pro storage",
                        items = pro,
                        isRooted = isRooted,
                        onSelect = onSelectProvider
                    )
                }
            }
        }
    }
}

@Composable
internal fun ProviderGallerySection(
    title: String,
    items: List<CloudProviderOption>,
    isRooted: Boolean,
    onSelect: (CloudProviderOption) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = cs.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp)
        )
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            items.forEachIndexed { idx, opt ->
                val pos = when {
                    items.size == 1 -> ConnectedGroupPosition.SINGLE
                    idx == 0 -> ConnectedGroupPosition.TOP
                    idx == items.lastIndex -> ConnectedGroupPosition.BOTTOM
                    else -> ConnectedGroupPosition.MIDDLE
                }
                val needsRootBadge = opt.requiresRoot && !isRooted
                ConnectedGroupItem(
                    title = opt.title,
                    subtitle = opt.subtitle,
                    icon = opt.icon,
                    iconBg = if (needsRootBadge) cs.surfaceContainerHighest else cs.primaryContainer,
                    iconTint = if (needsRootBadge) cs.onSurfaceVariant else cs.onPrimaryContainer,
                    position = pos,
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (needsRootBadge) {
                                StatusPill(
                                    text = "Root",
                                    color = vault.onWarningContainer,
                                    containerColor = vault.warningContainer
                                )
                            } else if (opt.badge.isNotBlank()) {
                                StatusPill(
                                    text = opt.badge,
                                    color = vault.onVerifiedContainer,
                                    containerColor = vault.verifiedContainer
                                )
                            }
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = null,
                                tint = cs.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    },
                    onClick = { onSelect(opt) }
                )
            }
        }
    }
}
