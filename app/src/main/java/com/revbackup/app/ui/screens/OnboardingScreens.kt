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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import com.revbackup.app.R
import com.revbackup.app.data.model.EnvironmentOverview
import com.revbackup.app.ui.components.*
import com.revbackup.app.ui.theme.LocalVaultColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Animated RevBackup Splash Screen matching stitch_swift_backup_ui_ux_design/splash_screen/code.html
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
        // Subtle radial ambient aura + decorative M3E scallop watermarks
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
                    shadowElevation = 14.dp,
                    border = BorderStroke(1.dp, primary.copy(alpha = 0.25f)),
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
                    Text(
                        text = "RevBackup",
                        style = MaterialTheme.typography.displaySmall.copy(fontWeight = FontWeight.ExtraBold),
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
                WavyProgressBar(
                    progress = 0.68f,
                    waveColor = primary,
                    trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    animated = true,
                    modifier = Modifier.width(148.dp)
                )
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
 * Onboarding Step 1 matching stitch_swift_backup_ui_ux_design/getting_started_setup/code.html
 */
@Composable
fun GettingStartedScreen(
    onGetStarted: () -> Unit,
    onSkip: () -> Unit
) {
    val vault = LocalVaultColors.current
    val primary = MaterialTheme.colorScheme.primary

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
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
                        text = "Get started",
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
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                // Top progress pill & Skip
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
                                .background(primary)
                        )
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = "Step 1 of 2",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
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
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Expressive Welcome Banner
                Surface(
                    shape = RoundedCornerShape(30.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        ScallopShapeCanvas(
                            color = primary.copy(alpha = 0.08f),
                            lobes = 8,
                            modifier = Modifier
                                .size(170.dp)
                                .align(Alignment.TopEnd)
                                .offset(x = 46.dp, y = (-38).dp)
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp)
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(20.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                    modifier = Modifier.size(60.dp)
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.revbackup_logo),
                                        contentDescription = "RevBackup emblem",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                                StatusPill(
                                    text = "Welcome to RevBackup",
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer
                                )
                            }

                            Text(
                                text = "Keep your apps & memories safe in one tap",
                                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Back up apps, contacts, wallpapers, and more to your phone or cloud — ready to restore anytime.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                // 3 Expressive M3E Highlights (Connected Group)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    ConnectedGroupItem(
                        title = "Apps, contacts & personal data",
                        subtitle = "Save apps, calendars, wallpapers, and custom folders",
                        icon = Icons.Rounded.Apps,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.TOP
                    )
                    ConnectedGroupItem(
                        title = "Automatic cloud sync",
                        subtitle = "Keep an extra encrypted copy in your cloud or NAS",
                        icon = Icons.Rounded.CloudSync,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE
                    )
                    ConnectedGroupItem(
                        title = "Works with or without root",
                        subtitle = "Automatically unlocks deeper backups if your phone is rooted",
                        icon = Icons.Rounded.VerifiedUser,
                        iconBg = vault.verifiedContainer,
                        iconTint = vault.onVerifiedContainer,
                        position = ConnectedGroupPosition.BOTTOM
                    )
                }
            }
        }
    }
}

/**
 * Onboarding Step 2 matching stitch_swift_backup_ui_ux_design/access_mode_verification/code.html
 */
@Composable
fun AccessModeVerificationScreen(
    overview: EnvironmentOverview,
    onRecheck: () -> Unit,
    onBack: () -> Unit,
    onComplete: (selectedMode: String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val vault = LocalVaultColors.current
    val scope = rememberCoroutineScope()
    var selectedMode by remember(overview.isRooted) {
        mutableStateOf(if (overview.isRooted) "root" else "standard")
    }
    var isChecking by remember { mutableStateOf(false) }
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

    val ignoringBattery = remember(isChecking, resumeTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(context.packageName) ?: true
            }.getOrDefault(true)
        } else true
    }

    BackHandler(onBack = onBack)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center
            ) {
                ConnectedSplitButtons(
                    leftText = if (isChecking) "Checking…" else "Re-check",
                    leftIcon = Icons.Rounded.Refresh,
                    onLeftClick = {
                        scope.launch {
                            isChecking = true
                            onRecheck()
                            delay(550)
                            isChecking = false
                        }
                    },
                    rightText = "Verify & continue",
                    rightIcon = Icons.Rounded.Check,
                    onRightClick = { onComplete(selectedMode) },
                    leftContainer = MaterialTheme.colorScheme.surfaceContainerHigh,
                    leftContent = MaterialTheme.colorScheme.onSurface,
                    rightContainer = MaterialTheme.colorScheme.primary,
                    rightContent = MaterialTheme.colorScheme.onPrimary,
                    leftTag = "onboarding_recheck_button",
                    rightTag = "onboarding_continue_button",
                    leftWeight = 0.85f,
                    rightWeight = 1.35f,
                    modifier = Modifier.widthIn(max = 560.dp)
                )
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
                // Header Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularIconButton(
                        icon = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = "Back",
                        onClick = onBack
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                        )
                        Box(
                            modifier = Modifier
                                .width(28.dp)
                                .height(8.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                        )
                    }
                    StatusPill(
                        text = "Step 2 of 2",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Choose access mode",
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "RevBackup detects your root provider automatically and adapts cleanly when running without root.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Mode Cards — show the best-matching mode first
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val renderRootCard: @Composable () -> Unit = {
                        AccessModeChoiceCard(
                            title = "Root mode",
                            badge = when {
                                overview.isRooted -> "${overview.rootBackend.displayName} Ready"
                                overview.rootBinaryDenied -> "Permission Needed"
                                else -> "Root Only"
                            },
                            badgeColor = if (overview.isRooted) vault.onVerifiedContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            badgeBg = if (overview.isRooted) vault.verifiedContainer else MaterialTheme.colorScheme.surfaceContainerHighest,
                            subtitle = "Complete app data & logins, RCS, Wi-Fi passwords, Bluetooth & system settings.",
                            icon = Icons.Rounded.AdminPanelSettings,
                            selected = selectedMode == "root",
                            onClick = { selectedMode = "root" },
                            tag = "access_mode_root_card"
                        )
                    }
                    val renderStandardCard: @Composable () -> Unit = {
                        AccessModeChoiceCard(
                            title = "Standard mode",
                            badge = if (overview.isRooted) "No Root Needed" else "Recommended",
                            badgeColor = if (!overview.isRooted) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSecondaryContainer,
                            badgeBg = if (!overview.isRooted) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
                            subtitle = "Installed apps, SMS & call history, Contacts, Calendar, Wallpapers, Folders & Cloud.",
                            icon = Icons.Rounded.Smartphone,
                            selected = selectedMode == "standard",
                            onClick = { selectedMode = "standard" },
                            tag = "access_mode_standard_card"
                        )
                    }
                    if (overview.isRooted) {
                        renderRootCard()
                        renderStandardCard()
                    } else {
                        renderStandardCard()
                        renderRootCard()
                    }
                }

                // Live Quick Setup Checklist
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        text = "Quick setup checklist",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                    )

                    val rootSubtitle = when {
                        overview.isRooted -> "Connected via ${overview.rootBackend.displayName}"
                        overview.rootBinaryDenied -> "Grant access in Magisk, KernelSU, or APatch"
                        selectedMode == "standard" -> "Standard Android mode active"
                        else -> "No root detected — Standard mode will be used"
                    }
                    ConnectedGroupItem(
                        title = if (selectedMode == "root") "Root access" else "Standard backup mode",
                        subtitle = rootSubtitle,
                        icon = if (overview.isRooted || selectedMode == "standard") Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
                        iconBg = if (overview.isRooted || selectedMode == "standard") vault.verifiedContainer else vault.warningContainer,
                        iconTint = if (overview.isRooted || selectedMode == "standard") vault.onVerifiedContainer else vault.onWarningContainer,
                        position = ConnectedGroupPosition.TOP,
                        trailing = {
                            StatusPill(
                                text = when {
                                    overview.isRooted -> "Ready"
                                    selectedMode == "standard" -> "Ready"
                                    else -> "Optional"
                                },
                                color = if (overview.isRooted || selectedMode == "standard") vault.onVerifiedContainer else vault.onWarningContainer,
                                containerColor = if (overview.isRooted || selectedMode == "standard") vault.verifiedContainer else vault.warningContainer
                            )
                        }
                    )

                    ConnectedGroupItem(
                        title = "Progress notifications",
                        subtitle = if (hasNotifications) "Shows live backup progress & completion alerts" else "Allow alerts so backups stay visible in the background",
                        icon = Icons.Rounded.NotificationsActive,
                        iconBg = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            if (hasNotifications || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                                StatusPill(
                                    text = "Ready",
                                    color = vault.onVerifiedContainer,
                                    containerColor = vault.verifiedContainer
                                )
                            } else {
                                FilledTonalButton(
                                    onClick = { notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .height(40.dp)
                                        .minimumInteractiveComponentSize()
                                ) {
                                    Text("Allow", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    )

                    ConnectedGroupItem(
                        title = "Local backup storage",
                        subtitle = "Private app vault & Android folder picker ready",
                        icon = Icons.Rounded.FolderOpen,
                        iconBg = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        position = ConnectedGroupPosition.MIDDLE,
                        trailing = {
                            StatusPill(
                                text = "Ready",
                                color = vault.onVerifiedContainer,
                                containerColor = vault.verifiedContainer
                            )
                        }
                    )

                    ConnectedGroupItem(
                        title = "Background schedules",
                        subtitle = if (ignoringBattery) "Allowed to run nightly backups reliably" else "Exclude from battery saver so nightly backups run on time",
                        icon = Icons.Rounded.BatteryChargingFull,
                        iconBg = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        position = ConnectedGroupPosition.BOTTOM,
                        trailing = {
                            if (ignoringBattery || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                                StatusPill(
                                    text = "Ready",
                                    color = vault.onVerifiedContainer,
                                    containerColor = vault.verifiedContainer
                                )
                            } else {
                                FilledTonalButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier
                                        .height(40.dp)
                                        .minimumInteractiveComponentSize()
                                ) {
                                    Text("Allow", style = MaterialTheme.typography.labelMedium)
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
private fun AccessModeChoiceCard(
    title: String,
    badge: String,
    badgeColor: Color,
    badgeBg: Color,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    tag: String
) {
    val border = if (selected) {
        BorderStroke(1.8.dp, MaterialTheme.colorScheme.primary)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
    }
    val container = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(24.dp),
        color = container,
        border = border,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(tag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(text = badge, color = badgeColor, containerColor = badgeBg)
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
