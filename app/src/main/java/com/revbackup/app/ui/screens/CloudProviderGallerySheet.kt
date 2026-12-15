package com.revbackup.app.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.revbackup.app.ui.components.CircularIconButton
import com.revbackup.core.model.CloudBinaryStatus

private data class CleanServiceEntry(
    val id: String,
    val displayName: String,
    val option: CloudProviderOption,
    val badgeColor: Color,
    val subProviders: List<Pair<String, Color>> = emptyList(),
    val usesRclone: Boolean = false
)

/**
 * Clean full-screen Swift-style "Select a cloud service" screen.
 * Replaces the cluttered gallery bottom sheet with calm stacked service cards that
 * expand smoothly on tap to reveal a single "Connect service" action pill.
 */
@Composable
internal fun CloudProviderGallerySheet(
    isRooted: Boolean = false,
    binaryStatus: CloudBinaryStatus,
    isInstallingRclone: Boolean,
    onFetchCloudBinaries: () -> Unit,
    onSelectProvider: (CloudProviderOption) -> Unit,
    onDismiss: () -> Unit
) {
    val cs = MaterialTheme.colorScheme

    val byId = remember {
        (popularCloudProviders + privateCloudProviders + proNasProviders).associateBy { it.id }
    }

    val services = remember(byId) {
        buildList {
            fun addIfPresent(
                id: String,
                displayName: String,
                badgeColor: Color,
                subProviders: List<Pair<String, Color>> = emptyList(),
                usesRclone: Boolean = false
            ) {
                val opt = byId[id] ?: return
                add(CleanServiceEntry(id, displayName, opt, badgeColor, subProviders, usesRclone))
            }

            addIfPresent("gdrive", "Google Drive", Color(0xFF4285F4), usesRclone = false)
            addIfPresent("onedrive", "OneDrive", Color(0xFF0078D4), usesRclone = true)
            addIfPresent("dropbox", "Dropbox", Color(0xFF0061FF), usesRclone = true)
            addIfPresent("mega", "Mega.nz", Color(0xFFD9272E), usesRclone = true)
            addIfPresent("pcloud", "pCloud", Color(0xFF17B5C8), usesRclone = true)
            addIfPresent("box", "Box", Color(0xFF0061D5), usesRclone = true)
            addIfPresent("protondrive", "Proton Drive", Color(0xFF6D4AFF), usesRclone = true)
            addIfPresent(
                id = "s3",
                displayName = "S3 Storage",
                badgeColor = Color(0xFF2196F3),
                subProviders = listOf(
                    "AWS" to Color(0xFFFF9900),
                    "R2" to Color(0xFFF38020),
                    "B2" to Color(0xFFE21E29),
                    "MinIO" to Color(0xFFC72E49),
                    "Wasabi" to Color(0xFF00C853)
                ),
                usesRclone = true
            )
            addIfPresent(
                id = "webdav",
                displayName = "WebDAV",
                badgeColor = Color(0xFF1E88E5),
                subProviders = listOf(
                    "Nextcloud" to Color(0xFF0082C9),
                    "ownCloud" to Color(0xFF1D2D44),
                    "Koofr" to Color(0xFF28B463),
                    "Synology" to Color(0xFF0078D7)
                ),
                usesRclone = false
            )
            addIfPresent("nextcloud", "Nextcloud / ownCloud", Color(0xFF0082C9), usesRclone = false)
            addIfPresent("telegram", "Telegram Cloud", Color(0xFF26A5E4), usesRclone = false)
            addIfPresent("smb", "SMB", Color(0xFF42A5F5), usesRclone = true)
            addIfPresent("sftp", "SFTP", Color(0xFF5C6BC0), usesRclone = true)
            addIfPresent("ftp", "FTP", Color(0xFF26A69A), usesRclone = true)
            addIfPresent("local_folder", "Synced Folder / USB", Color(0xFF78909C), usesRclone = false)
            addIfPresent("custom_rclone", "Custom rclone", Color(0xFF7E57C2), usesRclone = true)
        }
    }

    var expandedId by remember { mutableStateOf("gdrive") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Scaffold(
            containerColor = cs.surface,
            modifier = Modifier
                .fillMaxSize()
                .testTag("select_cloud_service_screen"),
            topBar = {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(cs.surface)
                        .statusBarsPadding()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        onClick = onDismiss,
                        containerColor = cs.surfaceContainerHigh,
                        contentColor = cs.onSurface,
                        size = 42.dp,
                        modifier = Modifier.testTag("select_cloud_service_back")
                    )
                    Text(
                        text = "Select a cloud service",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Medium),
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        ) { innerPadding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .navigationBarsPadding(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(services, key = { it.id }) { service ->
                    val isExpanded = expandedId == service.id
                    CleanCloudServiceCard(
                        service = service,
                        expanded = isExpanded,
                        rcloneAvailable = binaryStatus.rcloneAvailable,
                        isInstallingRclone = isInstallingRclone,
                        onToggleExpand = {
                            expandedId = if (isExpanded) "" else service.id
                        },
                        onInstallRclone = onFetchCloudBinaries,
                        onConnect = { onSelectProvider(service.option) }
                    )
                }
            }
        }
    }
}

@Composable
private fun CleanCloudServiceCard(
    service: CleanServiceEntry,
    expanded: Boolean,
    rcloneAvailable: Boolean,
    isInstallingRclone: Boolean,
    onToggleExpand: () -> Unit,
    onInstallRclone: () -> Unit,
    onConnect: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val containerColor = if (expanded) cs.surfaceContainerHighest else cs.surfaceContainerHigh
    val border = if (expanded) BorderStroke(1.dp, cs.primary.copy(alpha = 0.4f)) else null

    Surface(
        onClick = onToggleExpand,
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("cloud_service_card_${service.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                CloudServiceBrandGlyph(service = service)

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = service.displayName,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontWeight = FontWeight.Medium,
                            fontSize = 17.sp
                        ),
                        color = cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    if (service.subProviders.isNotEmpty()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            service.subProviders.forEach { (label, dotColor) ->
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = cs.surfaceContainerLow
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(6.dp)
                                                .clip(CircleShape)
                                                .background(dotColor)
                                        )
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = cs.onSurfaceVariant,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(spring(stiffness = Spring.StiffnessMediumLow)) +
                    expandVertically(spring(stiffness = Spring.StiffnessMediumLow)),
                exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) +
                    shrinkVertically(spring(stiffness = Spring.StiffnessMedium))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val needsRcloneInstall = service.usesRclone && !rcloneAvailable
                    if (needsRcloneInstall) {
                        Button(
                            onClick = onInstallRclone,
                            enabled = !isInstallingRclone,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.secondaryContainer,
                                contentColor = cs.onSecondaryContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("cloud_service_install_rclone_${service.id}")
                        ) {
                            if (isInstallingRclone) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = cs.onSecondaryContainer
                                )
                                Spacer(Modifier.width(10.dp))
                                Text("Installing sync engine…", fontWeight = FontWeight.SemiBold)
                            } else {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Install sync engine & connect", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    } else {
                        Button(
                            onClick = onConnect,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.secondaryContainer,
                                contentColor = cs.onSecondaryContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("cloud_service_connect_${service.id}")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircleOutline,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Connect service",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CloudServiceBrandGlyph(service: CleanServiceEntry) {
    when (service.id) {
        "gdrive" -> {
            // Crisp tricolor Google Drive triangle emblem
            Canvas(modifier = Modifier.size(30.dp)) {
                val w = size.width
                val h = size.height
                val stroke = Stroke(width = w * 0.17f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                // Top-left green leg
                drawLine(
                    color = Color(0xFF0F9D58),
                    start = Offset(w * 0.50f, h * 0.14f),
                    end = Offset(w * 0.14f, h * 0.78f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
                // Right yellow leg
                drawLine(
                    color = Color(0xFFF4B400),
                    start = Offset(w * 0.50f, h * 0.14f),
                    end = Offset(w * 0.86f, h * 0.78f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
                // Bottom blue leg
                drawLine(
                    color = Color(0xFF4285F4),
                    start = Offset(w * 0.22f, h * 0.82f),
                    end = Offset(w * 0.80f, h * 0.82f),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round
                )
            }
        }
        "mega" -> {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color(0xFFD9272E)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "M",
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }
        "box" -> {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF0061D5)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "box",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.5).sp
                )
            }
        }
        "pcloud" -> {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF17B5C8)),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "p",
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }
        "dropbox" -> {
            Canvas(modifier = Modifier.size(30.dp)) {
                val w = size.width
                val h = size.height
                val p = Path().apply {
                    moveTo(w * 0.5f, h * 0.10f)
                    lineTo(w * 0.90f, h * 0.42f)
                    lineTo(w * 0.5f, h * 0.74f)
                    lineTo(w * 0.10f, h * 0.42f)
                    close()
                }
                drawPath(p, color = Color(0xFF0061FF))
                drawLine(
                    color = Color(0xFF0061FF),
                    start = Offset(w * 0.25f, h * 0.82f),
                    end = Offset(w * 0.75f, h * 0.82f),
                    strokeWidth = w * 0.12f,
                    cap = StrokeCap.Round
                )
            }
        }
        else -> {
            val icon: ImageVector = when (service.id) {
                "onedrive" -> Icons.Rounded.Cloud
                "protondrive" -> Icons.Rounded.Shield
                "s3" -> Icons.Rounded.Storage
                "webdav" -> Icons.Rounded.Language
                "nextcloud" -> Icons.Rounded.CloudCircle
                "telegram" -> Icons.AutoMirrored.Rounded.Send
                "smb" -> Icons.Rounded.Router
                "sftp" -> Icons.Rounded.Dns
                "ftp" -> Icons.Rounded.SwapHoriz
                "local_folder" -> Icons.Rounded.FolderShared
                else -> Icons.Rounded.Hub
            }
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(service.badgeColor.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = service.badgeColor,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
