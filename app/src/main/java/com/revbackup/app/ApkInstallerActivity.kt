package com.revbackup.app

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.revbackup.app.data.preferences.AppPreferencesRepository
import com.revbackup.app.data.preferences.UiPreferences
import com.revbackup.app.service.AppEngineEnvironmentFactory
import com.revbackup.app.ui.components.StatusPill
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.MonoFontFamily
import com.revbackup.app.ui.theme.RevBackupTheme
import com.revbackup.core.api.RevEngineFactory
import com.revbackup.core.api.RevFormatters
import com.revbackup.core.api.RevResult
import com.revbackup.core.model.OperationProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

/**
 * System-integrated Material 3 APK & Split Bundle (.apk / .apks / .xapk / .apkm) Installer.
 * Appears in Android's "Open with" chooser whenever a user taps an installer package file.
 */
class ApkInstallerActivity : ComponentActivity() {

    private data class PackagePreview(
        val fileName: String,
        val fileSizeBytes: Long,
        val appLabel: String,
        val packageName: String,
        val incomingVersionName: String,
        val incomingVersionCode: Long,
        val installedVersionName: String?,
        val installedVersionCode: Long?,
        val splitApkCount: Int,
        val iconBitmap: Bitmap?,
        val isBundle: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val targetUri: Uri? = intent?.data ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(Intent.EXTRA_STREAM)
        }

        if (targetUri == null) {
            finish()
            return
        }

        val prefsRepo = AppPreferencesRepository(applicationContext)
        val engine = RevEngineFactory.create(AppEngineEnvironmentFactory.create(applicationContext, prefsRepo))

        setContent {
            val uiPrefs by prefsRepo.preferencesFlow.collectAsStateWithLifecycle(initialValue = UiPreferences())
            val operations by engine.observeProgress().collectAsStateWithLifecycle()
            val overview by engine.overview.collectAsStateWithLifecycle()

            RevBackupTheme(
                themePreference = uiPrefs.theme,
                themeStyle = uiPrefs.themeStyle,
                dynamicColor = uiPrefs.dynamicColor,
                amoledBlack = uiPrefs.amoledBlack,
                reduceMotion = uiPrefs.reduceMotion,
                hapticsEnabled = uiPrefs.hapticsEnabled
            ) {
                val shizukuReady = remember(overview) {
                    com.revbackup.core.privilege.ShizukuBridge.probeStatus(applicationContext).permissionGranted
                }
                ApkInstallerScreen(
                    uri = targetUri,
                    overviewIsRooted = overview.isRooted,
                    overviewHasShizuku = shizukuReady,
                    operations = operations,
                    onInspect = {
                        engine.probeEnvironment(reattachOps = false)
                        inspectPackageUri(targetUri)
                    },
                    onInstall = { saveCopy ->
                        if (saveCopy) {
                            runCatching { engine.vault.saveImportedApkBundle(targetUri) }
                        }
                        when (val res = engine.vault.installApkBundleUri(targetUri)) {
                            is RevResult.Ok -> Result.success(res.value)
                            is RevResult.Err -> Result.failure(IllegalStateException(res.error.message))
                        }
                    },
                    onOpenInstalledApp = { pkg ->
                        val launch = packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { startActivity(launch) }
                        }
                        finish()
                    },
                    onClose = { finish() }
                )
            }
        }
    }

    @Composable
    private fun ApkInstallerScreen(
        uri: Uri,
        overviewIsRooted: Boolean,
        overviewHasShizuku: Boolean,
        operations: List<OperationProgress>,
        onInspect: suspend () -> PackagePreview,
        onInstall: suspend (saveToLibrary: Boolean) -> Result<String>,
        onOpenInstalledApp: (String) -> Unit,
        onClose: () -> Unit
    ) {
        val cs = MaterialTheme.colorScheme
        val vault = LocalVaultColors.current
        val scope = rememberCoroutineScope()

        var preview by remember { mutableStateOf<PackagePreview?>(null) }
        var loadError by remember { mutableStateOf<String?>(null) }
        var saveToLibrary by remember { mutableStateOf(false) }
        var activeOpId by remember { mutableStateOf<String?>(null) }
        var launchError by remember { mutableStateOf<String?>(null) }

        val activeOp = remember(operations, activeOpId) {
            activeOpId?.let { id -> operations.firstOrNull { it.opid == id } }
        }
        val isInstalling = activeOpId != null && (activeOp == null || !activeOp.done)
        val installSucceeded = activeOp?.done == true && activeOp.ok
        val installFailedMessage = launchError ?: activeOp?.takeIf { it.done && !it.ok }?.errorMessage

        LaunchedEffect(uri) {
            runCatching { onInspect() }
                .onSuccess { preview = it }
                .onFailure { loadError = it.message ?: "Unable to read this package file." }
        }

        Scaffold(
            containerColor = cs.background,
            contentWindowInsets = WindowInsets.safeDrawing
        ) { pad ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = cs.surfaceContainerLow,
                    tonalElevation = 2.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        // Header badge + close
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(cs.primaryContainer),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.InstallMobile,
                                        contentDescription = null,
                                        tint = cs.onPrimaryContainer,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column {
                                    Text(
                                        text = "RevBackup Installer",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = cs.onSurface
                                    )
                                    val methodLabel = when {
                                        overviewIsRooted -> "Root silent install"
                                        overviewHasShizuku -> "Shizuku silent install"
                                        else -> "Android package installer"
                                    }
                                    Text(
                                        text = methodLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = cs.primary
                                    )
                                }
                            }
                            IconButton(
                                onClick = onClose,
                                enabled = !isInstalling,
                                modifier = Modifier.testTag("apk_installer_close")
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Close")
                            }
                        }

                        when {
                            loadError != null -> {
                                Surface(
                                    shape = RoundedCornerShape(18.dp),
                                    color = cs.errorContainer
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Rounded.ErrorOutline, null, tint = cs.onErrorContainer)
                                        Text(
                                            text = loadError.orEmpty(),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = cs.onErrorContainer
                                        )
                                    }
                                }
                                Button(
                                    onClick = onClose,
                                    shape = CircleShape,
                                    modifier = Modifier.fillMaxWidth().height(48.dp)
                                ) {
                                    Text("Close")
                                }
                            }

                            preview == null -> {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 28.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    CircularProgressIndicator(color = cs.primary)
                                    Text(
                                        text = "Inspecting package…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }

                            else -> {
                                val info = preview!!

                                // App identity card
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = cs.surfaceContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                                    ) {
                                        if (info.iconBitmap != null) {
                                            Image(
                                                bitmap = info.iconBitmap.asImageBitmap(),
                                                contentDescription = info.appLabel,
                                                modifier = Modifier
                                                    .size(56.dp)
                                                    .clip(RoundedCornerShape(16.dp))
                                            )
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .size(56.dp)
                                                    .clip(RoundedCornerShape(16.dp))
                                                    .background(cs.primaryContainer),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    Icons.Rounded.Android,
                                                    contentDescription = null,
                                                    tint = cs.onPrimaryContainer,
                                                    modifier = Modifier.size(30.dp)
                                                )
                                            }
                                        }
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(3.dp)
                                        ) {
                                            Text(
                                                text = info.appLabel,
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = cs.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (info.packageName.isNotBlank()) {
                                                Text(
                                                    text = info.packageName,
                                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily),
                                                    color = cs.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            Text(
                                                text = buildString {
                                                    append(info.fileName)
                                                    if (info.fileSizeBytes > 0L) {
                                                        append(" · ")
                                                        append(RevFormatters.formatBytes(info.fileSizeBytes))
                                                    }
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                color = cs.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }

                                // Version comparison + bundle pills
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val (statusText, statusColor, statusBg) = when {
                                        info.installedVersionCode == null -> Triple(
                                            "New install · v${info.incomingVersionName.ifBlank { "?" }}",
                                            vault.onVerifiedContainer,
                                            vault.verifiedContainer
                                        )
                                        info.incomingVersionCode > info.installedVersionCode -> Triple(
                                            "Update: v${info.installedVersionName} → v${info.incomingVersionName}",
                                            cs.onPrimaryContainer,
                                            cs.primaryContainer
                                        )
                                        info.incomingVersionCode < info.installedVersionCode -> Triple(
                                            "Downgrade: v${info.installedVersionName} → v${info.incomingVersionName}",
                                            vault.onWarningContainer,
                                            vault.warningContainer
                                        )
                                        else -> Triple(
                                            "Reinstall · v${info.incomingVersionName.ifBlank { "?" }}",
                                            cs.onSecondaryContainer,
                                            cs.secondaryContainer
                                        )
                                    }
                                    StatusPill(
                                        text = statusText,
                                        color = statusColor,
                                        containerColor = statusBg
                                    )
                                    if (info.isBundle || info.splitApkCount > 1) {
                                        StatusPill(
                                            text = "${info.splitApkCount.coerceAtLeast(1)} APKs",
                                            color = cs.onSecondaryContainer,
                                            containerColor = cs.secondaryContainer
                                        )
                                    }
                                }

                                // Save copy toggle
                                if (!installSucceeded && !isInstalling) {
                                    Surface(
                                        onClick = { saveToLibrary = !saveToLibrary },
                                        shape = RoundedCornerShape(16.dp),
                                        color = cs.surfaceContainer
                                    ) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = "Keep copy in Saved APK library",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Medium,
                                                    color = cs.onSurface
                                                )
                                                Text(
                                                    text = "Lets you reinstall later from Labs → Saved APKs",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = cs.onSurfaceVariant
                                                )
                                            }
                                            Checkbox(
                                                checked = saveToLibrary,
                                                onCheckedChange = { saveToLibrary = it }
                                            )
                                        }
                                    }
                                }

                                // Live install progress
                                AnimatedVisibility(visible = isInstalling) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        val pct = (activeOp?.percent ?: 15).coerceIn(0, 100)
                                        LinearProgressIndicator(
                                            progress = { pct / 100f },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(8.dp)
                                                .clip(CircleShape)
                                        )
                                        Text(
                                            text = activeOp?.item?.ifBlank { activeOp.phase } ?: "Installing package…",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                }

                                // Success state
                                AnimatedVisibility(visible = installSucceeded) {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = vault.verifiedContainer
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Rounded.CheckCircle, null, tint = vault.onVerifiedContainer)
                                            Text(
                                                text = activeOp?.summaryDetail?.ifBlank { "${info.appLabel} installed successfully." }
                                                    ?: "${info.appLabel} installed successfully.",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = vault.onVerifiedContainer
                                            )
                                        }
                                    }
                                }

                                // Failure state
                                AnimatedVisibility(visible = !installFailedMessage.isNullOrBlank()) {
                                    Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = cs.errorContainer
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(Icons.Rounded.ErrorOutline, null, tint = cs.onErrorContainer)
                                            Text(
                                                text = installFailedMessage.orEmpty(),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = cs.onErrorContainer
                                            )
                                        }
                                    }
                                }

                                // Actions
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = onClose,
                                        enabled = !isInstalling,
                                        shape = CircleShape,
                                        modifier = Modifier.weight(1f).height(48.dp)
                                    ) {
                                        Text(if (installSucceeded) "Done" else "Cancel")
                                    }

                                    if (installSucceeded && info.packageName.isNotBlank()) {
                                        Button(
                                            onClick = { onOpenInstalledApp(info.packageName) },
                                            shape = CircleShape,
                                            modifier = Modifier
                                                .weight(1.3f)
                                                .height(48.dp)
                                                .testTag("apk_installer_open_app")
                                        ) {
                                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Open app", fontWeight = FontWeight.SemiBold)
                                        }
                                    } else {
                                        Button(
                                            enabled = !isInstalling,
                                            onClick = {
                                                launchError = null
                                                scope.launch {
                                                    val res = onInstall(saveToLibrary)
                                                    res.onSuccess { opId -> activeOpId = opId }
                                                        .onFailure { err -> launchError = err.message ?: "Install failed." }
                                                }
                                            },
                                            shape = CircleShape,
                                            modifier = Modifier
                                                .weight(1.3f)
                                                .height(48.dp)
                                                .testTag("apk_installer_install_button")
                                        ) {
                                            Icon(Icons.Rounded.DownloadDone, null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                text = when {
                                                    isInstalling -> "Installing…"
                                                    installFailedMessage != null -> "Try again"
                                                    info.installedVersionCode != null -> "Update"
                                                    else -> "Install"
                                                },
                                                fontWeight = FontWeight.SemiBold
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

    private suspend fun inspectPackageUri(uri: Uri): PackagePreview = withContext(Dispatchers.IO) {
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "package.apk"
        var sizeBytes = 0L

        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) c.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) sizeBytes = c.getLong(sizeIdx)
                }
            }
        }

        val lower = displayName.lowercase()
        val isBundle = lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || lower.endsWith(".zip")
        val tempDir = File(cacheDir, "apk_preview_${System.currentTimeMillis()}").apply { mkdirs() }

        try {
            val baseApkFile: File?
            var splitCount = 1

            if (isBundle) {
                var apkCounter = 0
                var pickedBase: File? = null
                contentResolver.openInputStream(uri)?.use { raw ->
                    ZipInputStream(raw.buffered()).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val ename = entry.name.lowercase()
                            if (!entry.isDirectory && ename.endsWith(".apk")) {
                                apkCounter++
                                val isLikelyBase = ename.endsWith("base.apk") || pickedBase == null
                                if (isLikelyBase) {
                                    val out = File(tempDir, "base_preview.apk")
                                    FileOutputStream(out).use { fos -> zis.copyTo(fos) }
                                    pickedBase = out
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
                splitCount = apkCounter.coerceAtLeast(1)
                baseApkFile = pickedBase
            } else {
                val out = File(tempDir, "single_preview.apk")
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(out).use { output -> input.copyTo(output) }
                }
                if (sizeBytes <= 0L) sizeBytes = out.length()
                baseApkFile = out.takeIf { it.exists() && it.length() > 0L }
            }

            val pkgInfo = baseApkFile?.let { f ->
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(f.absolutePath, PackageManager.GET_ACTIVITIES)
            }

            val appInfo = pkgInfo?.applicationInfo?.apply {
                sourceDir = baseApkFile?.absolutePath
                publicSourceDir = baseApkFile?.absolutePath
            }
            val label = appInfo?.loadLabel(packageManager)?.toString()?.takeIf { it.isNotBlank() }
                ?: displayName.substringBeforeLast('.')
            val iconBmp = runCatching { appInfo?.loadIcon(packageManager)?.toBitmap(128, 128) }.getOrNull()
            val pkgName = pkgInfo?.packageName.orEmpty()
            val incomingVerName = pkgInfo?.versionName.orEmpty()
            val incomingVerCode = if (pkgInfo != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pkgInfo.longVersionCode
                else @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
            } else 0L

            val installedInfo = if (pkgName.isNotBlank()) {
                runCatching { packageManager.getPackageInfo(pkgName, 0) }.getOrNull()
            } else null
            val installedVerName = installedInfo?.versionName
            val installedVerCode = installedInfo?.let {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) it.longVersionCode
                else @Suppress("DEPRECATION") it.versionCode.toLong()
            }

            PackagePreview(
                fileName = displayName,
                fileSizeBytes = sizeBytes,
                appLabel = label,
                packageName = pkgName,
                incomingVersionName = incomingVerName,
                incomingVersionCode = incomingVerCode,
                installedVersionName = installedVerName,
                installedVersionCode = installedVerCode,
                splitApkCount = splitCount,
                iconBitmap = iconBmp,
                isBundle = isBundle
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
