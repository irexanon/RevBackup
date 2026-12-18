package com.revbackup.app.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import com.revbackup.app.R
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalIsM3Expressive
import com.revbackup.app.ui.theme.LocalRevMotionScheme
import com.revbackup.app.ui.theme.LocalVaultColors
import com.revbackup.app.ui.theme.emphasizedTypography
import com.revbackup.app.ui.theme.pressBounce
import com.revbackup.core.model.EnvironmentOverview
import com.revbackup.core.model.ShizukuStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Animated RevBackup Splash Screen.
 */
@Composable
fun SplashScreen(
    onFinished: () -> Unit
) {
    var revealed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (revealed) 1f else 0.86f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "splash_logo_scale"
    )
    val alpha by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 480),
        label = "splash_fade"
    )

    LaunchedEffect(Unit) {
        revealed = true
        delay(450L)
        onFinished()
    }

    val primary = MaterialTheme.colorScheme.primary
    val secondary = MaterialTheme.colorScheme.secondary

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .clickable(onClick = onFinished)
            .testTag("splash_screen")
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.radialGradient(
                        colors = listOf(primary.copy(alpha = 0.14f), Color.Transparent),
                        radius = 700f
                    )
                )
        )
        ScallopShapeCanvas(
            color = primary.copy(alpha = 0.05f),
            lobes = 8,
            modifier = Modifier
                .size(220.dp)
                .align(Alignment.TopEnd)
                .offset(x = 64.dp, y = (-42).dp)
        )
        ScallopShapeCanvas(
            color = secondary.copy(alpha = 0.05f),
            lobes = 4,
            modifier = Modifier
                .size(200.dp)
                .align(Alignment.BottomStart)
                .offset(x = (-58).dp, y = 48.dp)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(Modifier.height(24.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .scale(scale)
                    .alpha(alpha)
            ) {
                Surface(
                    shape = RoundedCornerShape(30.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(112.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.revbackup_logo),
                        contentDescription = "RevBackup logo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val isExpSplash = LocalIsM3Expressive.current
                    Text(
                        text = "RevBackup",
                        style = if (isExpSplash) MaterialTheme.emphasizedTypography.displaySmall else MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.ExtraBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Backup & restore, made effortless",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }
            }

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.alpha(alpha)
            ) {
                if (LocalIsM3Expressive.current) {
                    M3ExpressiveWavyLinearProgress(
                        progress = 0.68f,
                        color = primary,
                        trackColor = MaterialTheme.colorScheme.secondaryContainer,
                        showStopIndicator = false,
                        modifier = Modifier.width(156.dp)
                    )
                } else {
                    WavyProgressBar(
                        progress = 0.68f,
                        waveColor = primary,
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        animated = true,
                        modifier = Modifier.width(148.dp)
                    )
                }
                Text(
                    text = "RevBackup Vault",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/**
 * Onboarding Step 1: Clean welcome + essential permissions collection.
 */
@Composable
fun GettingStartedScreen(
    onGetStarted: () -> Unit,
    onSkip: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    var resumeTick by remember { mutableIntStateOf(0) }

    var hasNotifications by remember {
        mutableStateOf(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else true
        )
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotifications = granted
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    hasNotifications = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) == PackageManager.PERMISSION_GRANTED
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val hasAllFiles = remember(resumeTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    var batteryTick by remember { mutableIntStateOf(0) }
    val batteryLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { batteryTick++ }
    val ignoringBattery = remember(resumeTick, batteryTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            }.getOrDefault(true)
        } else true
    }

    Scaffold(
        containerColor = cs.background,
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isExpressive) {
                    M3ExpressiveButton(
                        text = "Continue",
                        onClick = onGetStarted,
                        icon = Icons.AutoMirrored.Rounded.ArrowForward,
                        size = M3ButtonSize.MEDIUM,
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .testTag("onboarding_get_started_button")
                    )
                } else {
                    Button(
                        onClick = onGetStarted,
                        shape = CircleShape,
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("onboarding_get_started_button")
                    ) {
                        Text(
                            text = "Continue",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                // Step indicator & Skip
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .width(28.dp)
                                .height(8.dp)
                                .clip(CircleShape)
                                .background(cs.primary)
                        )
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(cs.surfaceContainerHighest)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "Step 1 of 2",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant
                        )
                    }

                    TextButton(
                        onClick = onSkip,
                        modifier = Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("onboarding_skip_button")
                    ) {
                        Text(
                            text = "Skip",
                            style = MaterialTheme.typography.labelLarge,
                            color = cs.onSurfaceVariant
                        )
                    }
                }

                // Clean Welcome Card
                Surface(
                    shape = RoundedCornerShape(if (isExpressive) 28.dp else 26.dp),
                    color = if (isExpressive) cs.surfaceContainerLow else cs.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = cs.surfaceContainerHighest,
                                modifier = Modifier.size(54.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.revbackup_logo),
                                    contentDescription = "RevBackup emblem",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "Welcome to RevBackup",
                                    style = if (isExpressive) MaterialTheme.emphasizedTypography.headlineSmall else MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "Fast, private backups for apps & personal data",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                // Permissions Section right inside Setup Step 1
                Column(verticalArrangement = Arrangement.spacedBy(if (isExpressive) 2.dp else 6.dp)) {
                    Text(
                        text = "Permissions",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = cs.onSurface,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    Text(
                        text = "Grant access below so backups can run smoothly and save to your storage.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )

                    Spacer(Modifier.height(4.dp))

                    // 1. Storage / All Files Access
                    SetupPermissionRow(
                        title = "Storage access",
                        subtitle = if (hasAllFiles) "Ready to save backups on device storage"
                        else "Needed to store backups outside app cache",
                        icon = Icons.Rounded.FolderOpen,
                        granted = hasAllFiles,
                        position = ConnectedGroupPosition.TOP,
                        onGrant = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            }
                        }
                    )

                    // 2. Notifications
                    SetupPermissionRow(
                        title = "Notifications",
                        subtitle = if (hasNotifications) "Progress & completion alerts enabled"
                        else "Shows live backup progress in the status bar",
                        icon = Icons.Rounded.NotificationsActive,
                        granted = hasNotifications,
                        position = ConnectedGroupPosition.MIDDLE,
                        onGrant = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                    )

                    // 3. Background / Battery optimization (optional)
                    SetupPermissionRow(
                        title = "Unrestricted background",
                        subtitle = if (ignoringBattery) "Scheduled & large backups won't be paused"
                        else "Optional · Keeps long backups running reliably",
                        icon = Icons.Rounded.BatteryChargingFull,
                        granted = ignoringBattery,
                        position = ConnectedGroupPosition.BOTTOM,
                        onGrant = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                // Result-launcher keeps the dialog inside our task and refreshes on return.
                                runCatching {
                                    batteryLauncher.launch(
                                        Intent(
                                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }.onFailure {
                                    runCatching {
                                        batteryLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SetupPermissionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    granted: Boolean,
    position: ConnectedGroupPosition,
    onGrant: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    ConnectedGroupItem(
        title = title,
        subtitle = subtitle,
        icon = icon,
        iconBg = if (granted) vault.verifiedContainer else cs.secondaryContainer,
        iconTint = if (granted) vault.onVerifiedContainer else cs.onSecondaryContainer,
        position = position,
        onClick = if (granted) null else onGrant,
        trailing = {
            if (granted) {
                StatusPill(
                    text = "Allowed",
                    icon = Icons.Rounded.Check,
                    color = vault.onVerifiedContainer,
                    containerColor = vault.verifiedContainer
                )
            } else {
                FilledTonalButton(
                    onClick = onGrant,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.defaultMinSize(minHeight = 36.dp)
                ) {
                    Text("Allow", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

/**
 * Onboarding Step 2: Simply ask user to pick a mode, then detect & verify cleanly.
 */
@Composable
fun AccessModeVerificationScreen(
    overview: EnvironmentOverview,
    shizukuStatus: ShizukuStatus = ShizukuStatus(),
    onRequestShizukuPermission: () -> Unit = {},
    onSelectMode: (String) -> Unit = {},
    onRecheck: () -> Unit,
    onBack: () -> Unit,
    onComplete: (selectedMode: String) -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val vault = LocalVaultColors.current
    val isExpressive = LocalIsM3Expressive.current
    val scope = rememberCoroutineScope()

    var selectedMode by rememberSaveable { mutableStateOf<String?>("auto") }
    var isDetecting by remember { mutableStateOf(false) }
    var hasDetectedForMode by rememberSaveable { mutableStateOf<String?>(null) }

    BackHandler(onBack = onBack)

    fun runDetectionFor(mode: String) {
        selectedMode = mode
        onSelectMode(mode)
        if (mode == "local") {
            isDetecting = false
            hasDetectedForMode = "local"
            return
        }
        scope.launch {
            isDetecting = true
            hasDetectedForMode = null
            onRecheck()
            delay(450L)
            isDetecting = false
            hasDetectedForMode = mode
        }
    }

    LaunchedEffect(Unit) {
        if (hasDetectedForMode == null && selectedMode != null) {
            runDetectionFor(selectedMode ?: "auto")
        }
    }

    val shizukuReady = shizukuStatus.running && shizukuStatus.permissionGranted
    val modeReady = when (selectedMode) {
        "auto" -> true
        "root" -> overview.isRooted
        "shizuku" -> shizukuReady
        "local", "standard" -> true
        else -> false
    }

    Scaffold(
        containerColor = cs.background,
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                val ctaEnabled = selectedMode != null && !isDetecting && (selectedMode == "auto" || selectedMode == "local" || modeReady)
                val ctaLabel = when {
                    selectedMode == null -> "Select a mode to continue"
                    isDetecting -> "Detecting ${selectedMode?.replaceFirstChar { it.uppercase() }}..."
                    selectedMode == "root" && !overview.isRooted -> "Root not detected"
                    selectedMode == "shizuku" && !shizukuReady -> "Shizuku not ready"
                    else -> "Finish setup"
                }
                if (isExpressive && !isDetecting) {
                    M3ExpressiveButton(
                        text = ctaLabel,
                        onClick = { selectedMode?.let { onComplete(it) } },
                        icon = if (ctaEnabled) Icons.Rounded.Check else null,
                        enabled = ctaEnabled,
                        size = M3ButtonSize.MEDIUM,
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .testTag("onboarding_complete_button")
                    )
                } else {
                    Button(
                        onClick = {
                            selectedMode?.let { onComplete(it) }
                        },
                        enabled = ctaEnabled,
                        shape = CircleShape,
                        modifier = Modifier
                            .widthIn(max = 560.dp)
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("onboarding_complete_button")
                    ) {
                        if (isDetecting) {
                            if (isExpressive) {
                                M3ExpressiveLoadingIndicator(size = 20.dp, indicatorColor = cs.onPrimary)
                            } else {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = cs.onPrimary
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                        }
                        Text(
                            text = ctaLabel,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (ctaEnabled) {
                            Spacer(Modifier.width(8.dp))
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { pad ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                // Header: Back + Step 2 of 2
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Back",
                            tint = cs.onSurface
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(cs.primary.copy(alpha = 0.65f))
                        )
                        Box(
                            modifier = Modifier
                                .width(28.dp)
                                .height(8.dp)
                                .clip(CircleShape)
                                .background(cs.primary)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "Step 2 of 2",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }

                // Clean Title
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Choose backup mode",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = cs.onSurface
                    )
                    Text(
                        text = "Pick how RevBackup should access your apps. We will verify your chosen mode right away.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )
                }

                // 4 Clean Mode Selection Cards (Auto / Root / Shizuku / Local)
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    ModeSelectionCard(
                        title = "Auto mode",
                        subtitle = "Automatically uses Root or Shizuku when granted, or Local mode",
                        badge = "Recommended",
                        icon = Icons.Rounded.AutoAwesome,
                        selected = selectedMode == "auto",
                        onClick = { runDetectionFor("auto") },
                        testTag = "mode_option_auto"
                    )

                    ModeSelectionCard(
                        title = "Root mode",
                        subtitle = "Full apps + private data, permissions, Wi-Fi & system backups",
                        badge = "Full access",
                        icon = Icons.Rounded.AdminPanelSettings,
                        selected = selectedMode == "root",
                        onClick = { runDetectionFor("root") },
                        testTag = "mode_option_root"
                    )

                    ModeSelectionCard(
                        title = "Shizuku mode",
                        subtitle = "Silent installs & batch APK backups without root",
                        badge = "Enhanced",
                        icon = Icons.Rounded.Bolt,
                        selected = selectedMode == "shizuku",
                        onClick = { runDetectionFor("shizuku") },
                        testTag = "mode_option_shizuku"
                    )

                    ModeSelectionCard(
                        title = "Local mode",
                        subtitle = "Apps (APKs), messages, contacts, wallpapers & folders",
                        badge = "No root",
                        icon = Icons.Rounded.PhoneAndroid,
                        selected = selectedMode == "local",
                        onClick = { runDetectionFor("local") },
                        testTag = "mode_option_standard"
                    )
                }

                // Clean Detection Result Banner (only shown AFTER user picks a mode!)
                AnimatedVisibility(visible = selectedMode != null) {
                    val mode = selectedMode ?: return@AnimatedVisibility
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = when {
                            isDetecting -> cs.surfaceContainerHigh
                            modeReady -> vault.verifiedContainer
                            else -> cs.surfaceContainerHigh
                        },
                        border = BorderStroke(
                            1.dp,
                            when {
                                isDetecting -> cs.outlineVariant.copy(alpha = 0.65f)
                                modeReady -> vault.verified.copy(alpha = 0.65f)
                                else -> vault.warning.copy(alpha = 0.65f)
                            }
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                if (isDetecting) {
                                    if (isExpressive) {
                                        M3ExpressiveLoadingIndicator(size = 26.dp, indicatorColor = cs.primary)
                                    } else {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(22.dp),
                                            strokeWidth = 2.4.dp,
                                            color = cs.primary
                                        )
                                    }
                                } else {
                                    Icon(
                                        imageVector = if (modeReady) Icons.Rounded.CheckCircle else Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = if (modeReady) vault.onVerifiedContainer else vault.warning,
                                        modifier = Modifier.size(24.dp)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    val statusTitle = when {
                                        isDetecting -> "Checking ${mode.replaceFirstChar { it.uppercase() }} access..."
                                        mode == "auto" && overview.isRooted ->
                                            "Auto selected Root (${overview.rootBackend.displayName})"
                                        mode == "auto" && shizukuReady ->
                                            "Auto selected Shizuku"
                                        mode == "auto" ->
                                            "Auto selected Local mode"
                                        mode == "root" && overview.isRooted ->
                                            "Root ready (${overview.rootBackend.displayName})"
                                        mode == "root" ->
                                            "Root access not detected"
                                        mode == "shizuku" && modeReady ->
                                            "Shizuku ready"
                                        mode == "shizuku" && shizukuStatus.running ->
                                            "Shizuku running — permission required"
                                        mode == "shizuku" ->
                                            "Shizuku service not running"
                                        else ->
                                            "Local mode ready"
                                    }
                                    val statusDesc = when {
                                        isDetecting -> "Verifying permissions and system bridge..."
                                        mode == "auto" && overview.isRooted ->
                                            "Full app data, permissions, and system backups are unlocked."
                                        mode == "auto" && shizukuReady ->
                                            "Shizuku bridge active for silent installs & batch jobs."
                                        mode == "auto" ->
                                            "Ready for APKs, phone data, and folders. Root or Shizuku will auto-enable if granted later."
                                        mode == "root" && overview.isRooted ->
                                            "Full app data, permissions, and system backups are unlocked."
                                        mode == "root" ->
                                            "Approve RevBackup in Magisk, KernelSU, or APatch and tap Retry, or choose Local mode."
                                        mode == "shizuku" && modeReady ->
                                            "Shizuku bridge verified for silent app restores and batch jobs."
                                        mode == "shizuku" && shizukuStatus.running ->
                                            "Grant permission to RevBackup inside Shizuku."
                                        mode == "shizuku" ->
                                            "Start Shizuku first, then tap Retry — or choose Local mode."
                                        else ->
                                            "Ready to back up APKs, messages, contacts, wallpapers, and folders."
                                    }
                                    Text(
                                        text = statusTitle,
                                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                        color = if (!isDetecting && modeReady) vault.onVerifiedContainer else cs.onSurface
                                    )
                                    Text(
                                        text = statusDesc,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (!isDetecting && modeReady) {
                                            vault.onVerifiedContainer.copy(alpha = 0.88f)
                                        } else {
                                            cs.onSurfaceVariant
                                        }
                                    )
                                }
                            }

                            if (!isDetecting && !modeReady && hasDetectedForMode == mode) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (mode == "shizuku" && shizukuStatus.running && !shizukuStatus.permissionGranted) {
                                        Button(
                                            onClick = {
                                                onRequestShizukuPermission()
                                                runDetectionFor("shizuku")
                                            },
                                            shape = CircleShape,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("Grant Shizuku", fontWeight = FontWeight.SemiBold)
                                        }
                                    } else {
                                        Button(
                                            onClick = { runDetectionFor(mode) },
                                            shape = CircleShape,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Retry", fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                    FilledTonalButton(
                                        onClick = { runDetectionFor("local") },
                                        shape = CircleShape,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Use Local", fontWeight = FontWeight.Medium)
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

@Composable
private fun ModeSelectionCard(
    title: String,
    subtitle: String,
    badge: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    val cs = MaterialTheme.colorScheme
    val isExpressive = LocalIsM3Expressive.current
    val scheme = LocalRevMotionScheme.current
    val interaction = remember { MutableInteractionSource() }
    val cardRadius by animateDpAsState(
        targetValue = if (isExpressive) (if (selected) 28.dp else 20.dp) else 20.dp,
        animationSpec = scheme.fastSpatial(),
        label = "mode_card_r"
    )
    val border = if (isExpressive) {
        null
    } else if (selected) {
        BorderStroke(1.8.dp, cs.primary)
    } else {
        BorderStroke(1.dp, cs.outlineVariant)
    }
    val container by animateColorAsState(
        targetValue = when {
            selected -> cs.secondaryContainer
            isExpressive -> cs.surfaceContainerLow
            else -> cs.surfaceContainer
        },
        animationSpec = scheme.fastEffects(),
        label = "mode_card_bg"
    )
    val shapeKind = when (testTag) {
        "mode_option_auto" -> M3ShapeKind.COOKIE_12_SIDED
        "mode_option_root" -> M3ShapeKind.SOFT_BURST
        "mode_option_shizuku" -> M3ShapeKind.SUNNY
        else -> M3ShapeKind.CLOVER_4_LEAF
    }

    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = RoundedCornerShape(cardRadius),
        color = container,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isExpressive) Modifier.pressBounce(interaction, 0.98f) else Modifier)
            .testTag(testTag)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (isExpressive) {
                    M3ExpressiveShapeBadge(
                        icon = icon,
                        shapeKind = shapeKind,
                        containerColor = if (selected) cs.primary else cs.surfaceContainerHigh,
                        iconTint = if (selected) cs.onPrimary else cs.primary,
                        size = 44.dp,
                        iconSize = 20.dp,
                        morphed = selected
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) cs.primary else cs.surfaceContainerHigh),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = if (selected) cs.onPrimary else cs.primary,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = title,
                        style = if (isExpressive) MaterialTheme.emphasizedTypography.titleMedium else MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = if (selected) cs.onSecondaryContainer else cs.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    StatusPill(
                        text = badge,
                        color = if (selected) cs.onPrimary else cs.onSurfaceVariant,
                        containerColor = if (selected) cs.primary else cs.surfaceContainerHighest
                    )
                }
                RadioButton(
                    selected = selected,
                    onClick = onClick
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) cs.onSecondaryContainer.copy(alpha = 0.92f) else cs.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
