package com.revbackup.app.ui.screens

import android.app.WallpaperManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.revbackup.app.ui.components.M3ExpressiveSheetDragHandle
import com.revbackup.app.ui.components.M3ExpressiveWavyLinearProgress
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.emphasizedTypography
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Fullscreen pinch-to-zoom Wallpaper Viewer with Apply (Home / Lock / Both),
 * Share via FileProvider, and Apply Externally (`ACTION_ATTACH_DATA`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WallpaperViewerScreen(
    bitmap: Bitmap?,
    title: String = "Wallpaper Preview",
    onBack: () -> Unit,
    onApplyWallpaper: ((Bitmap, Int) -> Unit)? = null
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var showApplySheet by remember { mutableStateOf(false) }
    var isApplying by remember { mutableStateOf(false) }

    fun writeTempWallpaperFile(bmp: Bitmap): File? = runCatching {
        val out = File(context.cacheDir, "revbackup_wallpaper_preview.png")
        FileOutputStream(out).use { fos -> bmp.compress(Bitmap.CompressFormat.PNG, 100, fos) }
        out
    }.getOrNull()

    fun applyWallpaper(flags: Int, label: String) {
        val bmp = bitmap ?: return
        if (onApplyWallpaper != null) {
            showApplySheet = false
            onApplyWallpaper(bmp, flags)
            return
        }
        scope.launch {
            isApplying = true
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val wm = WallpaperManager.getInstance(context)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        wm.setBitmap(bmp, null, true, flags)
                    } else {
                        wm.setBitmap(bmp)
                    }
                    true
                }.getOrDefault(false)
            }
            isApplying = false
            showApplySheet = false
            Toast.makeText(
                context,
                if (ok) "Applied wallpaper to $label" else "Failed to apply wallpaper",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Black.copy(alpha = 0.65f),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White
                ),
                title = { Text(title) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.testTag("wallpaper_viewer_back")) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (bitmap != null) {
                        IconButton(
                            onClick = {
                                scope.launch {
                                    val file = withContext(Dispatchers.IO) { writeTempWallpaperFile(bitmap) } ?: return@launch
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    val intent = Intent(Intent.ACTION_SEND).apply {
                                        type = "image/png"
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(intent, "Share Wallpaper")) }
                                }
                            },
                            modifier = Modifier.testTag("wallpaper_viewer_share")
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = "Share wallpaper")
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    val file = withContext(Dispatchers.IO) { writeTempWallpaperFile(bitmap) } ?: return@launch
                                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                    val intent = Intent(Intent.ACTION_ATTACH_DATA).apply {
                                        setDataAndType(uri, "image/png")
                                        putExtra("mimeType", "image/png")
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    runCatching { context.startActivity(Intent.createChooser(intent, "Set wallpaper with…")) }
                                }
                            },
                            modifier = Modifier.testTag("wallpaper_viewer_external")
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = "Apply externally")
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (bitmap != null) {
                ExtendedFloatingActionButton(
                    onClick = { showApplySheet = true },
                    icon = { Icon(Icons.Rounded.Wallpaper, contentDescription = null) },
                    text = { Text("Apply") },
                    modifier = Modifier.testTag("wallpaper_viewer_apply_fab")
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val nextScale = (scale * zoom).coerceIn(1f, 4f)
                        scale = nextScale
                        offset = if (nextScale <= 1.01f) Offset.Zero else offset + pan
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "Wallpaper fullscreen preview",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y
                        )
                )
            } else {
                Text("No wallpaper preview available", color = Color.White.copy(alpha = 0.7f))
            }
        }
    }

    if (showApplySheet) {
        val isM3Expressive = LocalIsM3Expressive.current
        ModalBottomSheet(
            onDismissRequest = { if (!isApplying) showApplySheet = false },
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            dragHandle = {
                if (isM3Expressive) M3ExpressiveSheetDragHandle() else BottomSheetDefaults.DragHandle()
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Apply Wallpaper",
                    style = if (isM3Expressive) MaterialTheme.emphasizedTypography.titleLarge else MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                if (isApplying) {
                    if (isM3Expressive) {
                        M3ExpressiveWavyLinearProgress(progress = null, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                Button(
                    onClick = { applyWallpaper(WallpaperManager.FLAG_SYSTEM, "Home Screen") },
                    enabled = !isApplying,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Rounded.Home, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Home Screen")
                }
                FilledTonalButton(
                    onClick = { applyWallpaper(WallpaperManager.FLAG_LOCK, "Lock Screen") },
                    enabled = !isApplying,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Rounded.Lock, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Lock Screen")
                }
                OutlinedButton(
                    onClick = { applyWallpaper(WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK, "Home & Lock Screens") },
                    enabled = !isApplying,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Rounded.Smartphone, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Both Screens")
                }
            }
        }
    }
}
