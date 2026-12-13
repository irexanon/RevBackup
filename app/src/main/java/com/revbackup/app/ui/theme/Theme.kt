package com.revbackup.app.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

enum class ThemePreference {
    SYSTEM,
    DARK,
    LIGHT
}

enum class AppThemeStyle(
    val displayName: String,
    val subtitle: String,
    val previewPrimaryDark: Color,
    val previewSecondaryDark: Color,
    val previewTertiaryDark: Color,
    val previewSurfaceDark: Color,
    val previewPrimaryLight: Color,
    val previewSecondaryLight: Color,
    val previewTertiaryLight: Color,
    val previewSurfaceLight: Color
) {
    OBSIDIAN_MINT(
        displayName = "Emerald Mint",
        subtitle = "Obsidian & mint",
        previewPrimaryDark = MintDarkPrimary,
        previewSecondaryDark = MintDarkSecondary,
        previewTertiaryDark = MintDarkTertiary,
        previewSurfaceDark = MintDarkSurfaceContainer,
        previewPrimaryLight = MintLightPrimary,
        previewSecondaryLight = MintLightSecondary,
        previewTertiaryLight = MintLightTertiary,
        previewSurfaceLight = MintLightSurfaceContainer
    ),
    SWIFTVAULT(
        displayName = "SwiftVault",
        subtitle = "Slate-navy & sky",
        previewPrimaryDark = SwiftDarkPrimary,
        previewSecondaryDark = SwiftDarkSecondary,
        previewTertiaryDark = SwiftDarkTertiary,
        previewSurfaceDark = SwiftDarkSurfaceContainer,
        previewPrimaryLight = SwiftLightPrimary,
        previewSecondaryLight = SwiftLightSecondary,
        previewTertiaryLight = SwiftLightTertiary,
        previewSurfaceLight = SwiftLightSurfaceContainer
    ),
    REVWIND(
        displayName = "RevBackup",
        subtitle = "Obsidian & azure",
        previewPrimaryDark = RevDarkPrimary,
        previewSecondaryDark = RevDarkSecondary,
        previewTertiaryDark = RevDarkTertiary,
        previewSurfaceDark = RevDarkSurfaceContainer,
        previewPrimaryLight = RevLightPrimary,
        previewSecondaryLight = RevLightSecondary,
        previewTertiaryLight = RevLightTertiary,
        previewSurfaceLight = RevLightSurfaceContainer
    ),
    CRIMSON(
        displayName = "Crimson",
        subtitle = "Obsidian & coral",
        previewPrimaryDark = RevDarkTertiary,
        previewSecondaryDark = RevDarkPrimary,
        previewTertiaryDark = RevDarkSecondary,
        previewSurfaceDark = RevDarkSurfaceContainer,
        previewPrimaryLight = RevLightTertiary,
        previewSecondaryLight = RevLightPrimary,
        previewTertiaryLight = RevLightSecondary,
        previewSurfaceLight = RevLightSurfaceContainer
    ),
    SWIFT(
        displayName = "Swift",
        subtitle = "OLED & emerald",
        previewPrimaryDark = OrigSwiftGreen,
        previewSecondaryDark = OrigSwiftCloud,
        previewTertiaryDark = OrigSwiftWallpaper,
        previewSurfaceDark = OrigSwiftCard,
        previewPrimaryLight = OrigSwiftLightPrimary,
        previewSecondaryLight = Color(0xFF0277BD),
        previewTertiaryLight = Color(0xFFD97706),
        previewSurfaceLight = OrigSwiftLightCard
    ),
    NOIR(
        displayName = "Noir",
        subtitle = "Pure monochrome",
        previewPrimaryDark = NoirDarkPrimary,
        previewSecondaryDark = NoirDarkSecondary,
        previewTertiaryDark = NoirDarkTertiary,
        previewSurfaceDark = NoirDarkSurfaceContainer,
        previewPrimaryLight = NoirLightPrimary,
        previewSecondaryLight = NoirLightSecondary,
        previewTertiaryLight = NoirLightTertiary,
        previewSurfaceLight = NoirLightSurfaceContainer
    )
}

// --- 0. Emerald Mint (Stitch Redesign Default — Obsidian & Mint) ---
private val MintDarkColorScheme = darkColorScheme(
    primary = MintDarkPrimary,
    onPrimary = MintDarkOnPrimary,
    primaryContainer = MintDarkPrimaryContainer,
    onPrimaryContainer = MintDarkOnPrimaryContainer,
    secondary = MintDarkSecondary,
    onSecondary = MintDarkOnSecondary,
    secondaryContainer = MintDarkSecondaryContainer,
    onSecondaryContainer = MintDarkOnSecondaryContainer,
    tertiary = MintDarkTertiary,
    onTertiary = MintDarkOnTertiary,
    tertiaryContainer = MintDarkTertiaryContainer,
    onTertiaryContainer = MintDarkOnTertiaryContainer,
    background = MintDarkBackground,
    onBackground = MintDarkOnSurface,
    surface = MintDarkSurface,
    onSurface = MintDarkOnSurface,
    surfaceDim = MintDarkSurfaceDim,
    surfaceBright = MintDarkSurfaceBright,
    surfaceVariant = MintDarkSurfaceVariant,
    onSurfaceVariant = MintDarkOnSurfaceVariant,
    surfaceContainerLowest = MintDarkSurfaceLowest,
    surfaceContainerLow = MintDarkSurfaceLow,
    surfaceContainer = MintDarkSurfaceContainer,
    surfaceContainerHigh = MintDarkSurfaceHigh,
    surfaceContainerHighest = MintDarkSurfaceHighest,
    outline = MintDarkOutline,
    outlineVariant = MintDarkOutlineVariant,
    error = MintDarkError,
    onError = MintDarkOnError,
    errorContainer = MintDarkErrorContainer,
    onErrorContainer = MintDarkOnErrorContainer,
    inverseSurface = MintDarkInverseSurface,
    inverseOnSurface = MintDarkInverseOnSurface,
    inversePrimary = MintDarkInversePrimary
)

private val MintLightColorScheme = lightColorScheme(
    primary = MintLightPrimary,
    onPrimary = MintLightOnPrimary,
    primaryContainer = MintLightPrimaryContainer,
    onPrimaryContainer = MintLightOnPrimaryContainer,
    secondary = MintLightSecondary,
    onSecondary = MintLightOnSecondary,
    secondaryContainer = MintLightSecondaryContainer,
    onSecondaryContainer = MintLightOnSecondaryContainer,
    tertiary = MintLightTertiary,
    onTertiary = MintLightOnTertiary,
    tertiaryContainer = MintLightTertiaryContainer,
    onTertiaryContainer = MintLightOnTertiaryContainer,
    background = MintLightBackground,
    onBackground = MintLightOnSurface,
    surface = MintLightSurface,
    onSurface = MintLightOnSurface,
    surfaceDim = MintLightSurfaceDim,
    surfaceBright = MintLightSurfaceBright,
    surfaceVariant = MintLightSurfaceVariant,
    onSurfaceVariant = MintLightOnSurfaceVariant,
    surfaceContainerLowest = MintLightSurfaceLowest,
    surfaceContainerLow = MintLightSurfaceLow,
    surfaceContainer = MintLightSurfaceContainer,
    surfaceContainerHigh = MintLightSurfaceHigh,
    surfaceContainerHighest = MintLightSurfaceHighest,
    outline = MintLightOutline,
    outlineVariant = MintLightOutlineVariant,
    error = MintLightError,
    onError = MintLightOnError,
    errorContainer = MintLightErrorContainer,
    onErrorContainer = MintLightOnErrorContainer,
    inverseSurface = MintLightInverseSurface,
    inverseOnSurface = MintLightInverseOnSurface,
    inversePrimary = MintLightInversePrimary
)

// --- 1. SwiftVault (Expressive Slate-Navy) ---
private val SwiftVaultDarkColorScheme = darkColorScheme(
    primary = SwiftDarkPrimary,
    onPrimary = SwiftDarkOnPrimary,
    primaryContainer = SwiftDarkPrimaryContainer,
    onPrimaryContainer = SwiftDarkOnPrimaryContainer,
    secondary = SwiftDarkSecondary,
    onSecondary = SwiftDarkOnSecondary,
    secondaryContainer = SwiftDarkSecondaryContainer,
    onSecondaryContainer = SwiftDarkOnSecondaryContainer,
    tertiary = SwiftDarkTertiary,
    onTertiary = SwiftDarkOnTertiary,
    tertiaryContainer = SwiftDarkTertiaryContainer,
    onTertiaryContainer = SwiftDarkOnTertiaryContainer,
    background = SwiftDarkBackground,
    onBackground = SwiftDarkOnSurface,
    surface = SwiftDarkSurface,
    onSurface = SwiftDarkOnSurface,
    surfaceDim = SwiftDarkSurfaceDim,
    surfaceBright = SwiftDarkSurfaceBright,
    surfaceVariant = SwiftDarkSurfaceVariant,
    onSurfaceVariant = SwiftDarkOnSurfaceVariant,
    surfaceContainerLowest = SwiftDarkSurfaceLowest,
    surfaceContainerLow = SwiftDarkSurfaceLow,
    surfaceContainer = SwiftDarkSurfaceContainer,
    surfaceContainerHigh = SwiftDarkSurfaceHigh,
    surfaceContainerHighest = SwiftDarkSurfaceHighest,
    outline = SwiftDarkOutline,
    outlineVariant = SwiftDarkOutlineVariant,
    error = SwiftDarkError,
    onError = SwiftDarkOnError,
    errorContainer = SwiftDarkErrorContainer,
    onErrorContainer = SwiftDarkOnErrorContainer
)

private val SwiftVaultLightColorScheme = lightColorScheme(
    primary = SwiftLightPrimary,
    onPrimary = SwiftLightOnPrimary,
    primaryContainer = SwiftLightPrimaryContainer,
    onPrimaryContainer = SwiftLightOnPrimaryContainer,
    secondary = SwiftLightSecondary,
    onSecondary = SwiftLightOnSecondary,
    secondaryContainer = SwiftLightSecondaryContainer,
    onSecondaryContainer = SwiftLightOnSecondaryContainer,
    tertiary = SwiftLightTertiary,
    onTertiary = SwiftLightOnTertiary,
    tertiaryContainer = SwiftLightTertiaryContainer,
    onTertiaryContainer = SwiftLightOnTertiaryContainer,
    background = SwiftLightBackground,
    onBackground = SwiftLightOnSurface,
    surface = SwiftLightSurface,
    onSurface = SwiftLightOnSurface,
    surfaceDim = SwiftLightSurfaceDim,
    surfaceBright = SwiftLightSurfaceBright,
    surfaceVariant = SwiftLightSurfaceVariant,
    onSurfaceVariant = SwiftLightOnSurfaceVariant,
    surfaceContainerLowest = SwiftLightSurfaceLowest,
    surfaceContainerLow = SwiftLightSurfaceLow,
    surfaceContainer = SwiftLightSurfaceContainer,
    surfaceContainerHigh = SwiftLightSurfaceHigh,
    surfaceContainerHighest = SwiftLightSurfaceHighest,
    outline = SwiftLightOutline,
    outlineVariant = SwiftLightOutlineVariant,
    error = SwiftLightError,
    onError = Color.White,
    errorContainer = SwiftLightErrorContainer,
    onErrorContainer = SwiftLightOnErrorContainer
)

// --- 2. Revwind (Workspace revwind_design_system.md — Obsidian, Sky Azure & Teal) ---
private val RevwindDarkColorScheme = darkColorScheme(
    primary = RevDarkPrimary,
    onPrimary = RevDarkOnPrimary,
    primaryContainer = RevDarkPrimaryContainer,
    onPrimaryContainer = RevDarkOnPrimaryContainer,
    secondary = RevDarkSecondary,
    onSecondary = RevDarkOnSecondary,
    secondaryContainer = RevDarkSecondaryContainer,
    onSecondaryContainer = RevDarkOnSecondaryContainer,
    tertiary = RevDarkTertiary,
    onTertiary = RevDarkOnTertiary,
    tertiaryContainer = RevDarkTertiaryContainer,
    onTertiaryContainer = RevDarkOnTertiaryContainer,
    background = RevDarkBackground,
    onBackground = RevDarkOnSurface,
    surface = RevDarkSurface,
    onSurface = RevDarkOnSurface,
    surfaceDim = RevDarkSurfaceDim,
    surfaceBright = RevDarkSurfaceBright,
    surfaceVariant = RevDarkSurfaceVariant,
    onSurfaceVariant = RevDarkOnSurfaceVariant,
    surfaceContainerLowest = RevDarkSurfaceLowest,
    surfaceContainerLow = RevDarkSurfaceLow,
    surfaceContainer = RevDarkSurfaceContainer,
    surfaceContainerHigh = RevDarkSurfaceHigh,
    surfaceContainerHighest = RevDarkSurfaceHighest,
    outline = RevDarkOutline,
    outlineVariant = RevDarkOutlineVariant,
    error = RevDarkError,
    onError = RevDarkOnError,
    errorContainer = RevDarkErrorContainer,
    onErrorContainer = RevDarkOnErrorContainer
)

private val RevwindLightColorScheme = lightColorScheme(
    primary = RevLightPrimary,
    onPrimary = RevLightOnPrimary,
    primaryContainer = RevLightPrimaryContainer,
    onPrimaryContainer = RevLightOnPrimaryContainer,
    secondary = RevLightSecondary,
    onSecondary = RevLightOnSecondary,
    secondaryContainer = RevLightSecondaryContainer,
    onSecondaryContainer = RevLightOnSecondaryContainer,
    tertiary = RevLightTertiary,
    onTertiary = RevLightOnTertiary,
    tertiaryContainer = RevLightTertiaryContainer,
    onTertiaryContainer = RevLightOnTertiaryContainer,
    background = RevLightBackground,
    onBackground = RevLightOnSurface,
    surface = RevLightSurface,
    onSurface = RevLightOnSurface,
    surfaceDim = RevLightSurfaceDim,
    surfaceBright = RevLightSurfaceBright,
    surfaceVariant = RevLightSurfaceVariant,
    onSurfaceVariant = RevLightOnSurfaceVariant,
    surfaceContainerLowest = RevLightSurfaceLowest,
    surfaceContainerLow = RevLightSurfaceLow,
    surfaceContainer = RevLightSurfaceContainer,
    surfaceContainerHigh = RevLightSurfaceHigh,
    surfaceContainerHighest = RevLightSurfaceHighest,
    outline = RevLightOutline,
    outlineVariant = RevLightOutlineVariant,
    error = SwiftLightError,
    onError = Color.White,
    errorContainer = SwiftLightErrorContainer,
    onErrorContainer = SwiftLightOnErrorContainer
)

// --- 3. Crimson (Workspace revwind_design_system.md — Coral Crimson lead on Obsidian) ---
private val CrimsonDarkColorScheme = darkColorScheme(
    primary = RevDarkTertiary,
    onPrimary = RevDarkOnTertiary,
    primaryContainer = RevDarkTertiaryContainer,
    onPrimaryContainer = RevDarkOnTertiaryContainer,
    secondary = RevDarkPrimary,
    onSecondary = RevDarkOnPrimary,
    secondaryContainer = RevDarkPrimaryContainer,
    onSecondaryContainer = RevDarkOnPrimaryContainer,
    tertiary = RevDarkSecondary,
    onTertiary = RevDarkOnSecondary,
    tertiaryContainer = RevDarkSecondaryContainer,
    onTertiaryContainer = RevDarkOnSecondaryContainer,
    background = RevDarkBackground,
    onBackground = RevDarkOnSurface,
    surface = RevDarkSurface,
    onSurface = RevDarkOnSurface,
    surfaceDim = RevDarkSurfaceDim,
    surfaceBright = RevDarkSurfaceBright,
    surfaceVariant = RevDarkSurfaceVariant,
    onSurfaceVariant = RevDarkOnSurfaceVariant,
    surfaceContainerLowest = RevDarkSurfaceLowest,
    surfaceContainerLow = RevDarkSurfaceLow,
    surfaceContainer = RevDarkSurfaceContainer,
    surfaceContainerHigh = RevDarkSurfaceHigh,
    surfaceContainerHighest = RevDarkSurfaceHighest,
    outline = RevDarkOutline,
    outlineVariant = RevDarkOutlineVariant,
    error = RevDarkError,
    onError = RevDarkOnError,
    errorContainer = RevDarkErrorContainer,
    onErrorContainer = RevDarkOnErrorContainer
)

private val CrimsonLightColorScheme = lightColorScheme(
    primary = RevLightTertiary,
    onPrimary = RevLightOnTertiary,
    primaryContainer = RevLightTertiaryContainer,
    onPrimaryContainer = RevLightOnTertiaryContainer,
    secondary = RevLightPrimary,
    onSecondary = RevLightOnPrimary,
    secondaryContainer = RevLightPrimaryContainer,
    onSecondaryContainer = RevLightOnPrimaryContainer,
    tertiary = RevLightSecondary,
    onTertiary = RevLightOnSecondary,
    tertiaryContainer = RevLightSecondaryContainer,
    onTertiaryContainer = RevLightOnSecondaryContainer,
    background = RevLightBackground,
    onBackground = RevLightOnSurface,
    surface = RevLightSurface,
    onSurface = RevLightOnSurface,
    surfaceDim = RevLightSurfaceDim,
    surfaceBright = RevLightSurfaceBright,
    surfaceVariant = RevLightSurfaceVariant,
    onSurfaceVariant = RevLightOnSurfaceVariant,
    surfaceContainerLowest = RevLightSurfaceLowest,
    surfaceContainerLow = RevLightSurfaceLow,
    surfaceContainer = RevLightSurfaceContainer,
    surfaceContainerHigh = RevLightSurfaceHigh,
    surfaceContainerHighest = RevLightSurfaceHighest,
    outline = RevLightOutline,
    outlineVariant = RevLightOutlineVariant,
    error = SwiftLightError,
    onError = Color.White,
    errorContainer = SwiftLightErrorContainer,
    onErrorContainer = SwiftLightOnErrorContainer
)

// --- 4. Swift (Original v1.0 Flagship OLED Black + Emerald Green) ---
private val SwiftOrigDarkColorScheme = darkColorScheme(
    primary = OrigSwiftGreen,
    onPrimary = OrigSwiftOnGreen,
    primaryContainer = OrigSwiftGreenDarkContainer,
    onPrimaryContainer = OrigSwiftGreenPillText,
    secondary = OrigSwiftGreen,
    onSecondary = OrigSwiftOnGreen,
    secondaryContainer = OrigSwiftCardSelected,
    onSecondaryContainer = Color(0xFFD5E8CF),
    tertiary = OrigSwiftWallpaper,
    onTertiary = Color(0xFF2B2100),
    tertiaryContainer = OrigSwiftWarningContainer,
    onTertiaryContainer = Color(0xFFFDE68A),
    background = OrigSwiftBlack,
    onBackground = OrigSwiftTextPrimary,
    surface = OrigSwiftBlack,
    onSurface = OrigSwiftTextPrimary,
    surfaceVariant = OrigSwiftCardHigh,
    onSurfaceVariant = OrigSwiftTextSecondary,
    surfaceContainerLowest = Color(0xFF141613),
    surfaceContainerLow = OrigSwiftSurface,
    surfaceContainer = OrigSwiftCard,
    surfaceContainerHigh = OrigSwiftCardHigh,
    surfaceContainerHighest = OrigSwiftCardHighest,
    outline = OrigSwiftOutline,
    outlineVariant = OrigSwiftDivider,
    error = OrigSwiftDanger,
    onError = Color(0xFF450A0A),
    errorContainer = OrigSwiftDangerContainer,
    onErrorContainer = Color(0xFFFFB4AB)
)

private val SwiftOrigLightColorScheme = lightColorScheme(
    primary = OrigSwiftLightPrimary,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD5F2D7),
    onPrimaryContainer = Color(0xFF0A330D),
    secondary = Color(0xFF0277BD),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCFE9FC),
    onSecondaryContainer = Color(0xFF002D4A),
    tertiary = Color(0xFFD97706),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF78350F),
    background = OrigSwiftLightCanvas,
    onBackground = OrigSwiftLightOnSurface,
    surface = OrigSwiftLightSurface,
    onSurface = OrigSwiftLightOnSurface,
    surfaceVariant = OrigSwiftLightCardHigh,
    onSurfaceVariant = OrigSwiftLightTextSecondary,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = OrigSwiftLightCanvas,
    surfaceContainer = OrigSwiftLightCard,
    surfaceContainerHigh = OrigSwiftLightCardHigh,
    surfaceContainerHighest = OrigSwiftLightCardHighest,
    outline = Color(0xFFB5C0B5),
    outlineVariant = OrigSwiftLightOutline,
    error = Color(0xFFDC2626),
    onError = Color.White,
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D)
)

// --- 5. Noir (100% Monochromatic) ---
private val NoirDarkColorScheme = darkColorScheme(
    primary = NoirDarkPrimary,
    onPrimary = NoirDarkOnPrimary,
    primaryContainer = NoirDarkPrimaryContainer,
    onPrimaryContainer = NoirDarkOnPrimaryContainer,
    secondary = NoirDarkSecondary,
    onSecondary = NoirDarkOnSecondary,
    secondaryContainer = NoirDarkSecondaryContainer,
    onSecondaryContainer = NoirDarkOnSecondaryContainer,
    tertiary = NoirDarkTertiary,
    onTertiary = NoirDarkOnTertiary,
    tertiaryContainer = NoirDarkTertiaryContainer,
    onTertiaryContainer = NoirDarkOnTertiaryContainer,
    background = NoirDarkBackground,
    onBackground = NoirDarkOnSurface,
    surface = NoirDarkSurface,
    onSurface = NoirDarkOnSurface,
    surfaceDim = NoirDarkSurfaceDim,
    surfaceBright = NoirDarkSurfaceBright,
    surfaceVariant = NoirDarkSurfaceVariant,
    onSurfaceVariant = NoirDarkOnSurfaceVariant,
    surfaceContainerLowest = NoirDarkSurfaceLowest,
    surfaceContainerLow = NoirDarkSurfaceLow,
    surfaceContainer = NoirDarkSurfaceContainer,
    surfaceContainerHigh = NoirDarkSurfaceHigh,
    surfaceContainerHighest = NoirDarkSurfaceHighest,
    outline = NoirDarkOutline,
    outlineVariant = NoirDarkOutlineVariant,
    error = Color(0xFFE5E5E5),
    onError = Color(0xFF121212),
    errorContainer = Color(0xFF2E2E2E),
    onErrorContainer = Color(0xFFFAFAFA)
)

private val NoirLightColorScheme = lightColorScheme(
    primary = NoirLightPrimary,
    onPrimary = NoirLightOnPrimary,
    primaryContainer = NoirLightPrimaryContainer,
    onPrimaryContainer = NoirLightOnPrimaryContainer,
    secondary = NoirLightSecondary,
    onSecondary = NoirLightOnSecondary,
    secondaryContainer = NoirLightSecondaryContainer,
    onSecondaryContainer = NoirLightOnSecondaryContainer,
    tertiary = NoirLightTertiary,
    onTertiary = NoirLightOnTertiary,
    tertiaryContainer = NoirLightTertiaryContainer,
    onTertiaryContainer = NoirLightOnTertiaryContainer,
    background = NoirLightBackground,
    onBackground = NoirLightOnSurface,
    surface = NoirLightSurface,
    onSurface = NoirLightOnSurface,
    surfaceDim = NoirLightSurfaceDim,
    surfaceBright = NoirLightSurfaceBright,
    surfaceVariant = NoirLightSurfaceVariant,
    onSurfaceVariant = NoirLightOnSurfaceVariant,
    surfaceContainerLowest = NoirLightSurfaceLowest,
    surfaceContainerLow = NoirLightSurfaceLow,
    surfaceContainer = NoirLightSurfaceContainer,
    surfaceContainerHigh = NoirLightSurfaceHigh,
    surfaceContainerHighest = NoirLightSurfaceHighest,
    outline = NoirLightOutline,
    outlineVariant = NoirLightOutlineVariant,
    error = Color(0xFF262626),
    onError = Color.White,
    errorContainer = Color(0xFFE2E2E2),
    onErrorContainer = Color(0xFF111111)
)

private fun extendedColorsFor(
    style: AppThemeStyle,
    useDark: Boolean
): VaultExtendedColors = when (style) {
    AppThemeStyle.OBSIDIAN_MINT -> if (useDark) {
        VaultExtendedColors(
            verified = MintDarkSuccess,
            onVerified = MintDarkOnSuccess,
            verifiedContainer = MintDarkSuccessContainer,
            onVerifiedContainer = MintDarkOnSuccessContainer,
            warning = MintDarkTertiary,
            warningContainer = MintDarkTertiaryContainer,
            onWarningContainer = MintDarkOnTertiaryContainer,
            danger = MintDarkError,
            onDanger = MintDarkOnError,
            dangerContainer = MintDarkErrorContainer,
            onDangerContainer = MintDarkOnErrorContainer,
            cloudAccent = MintDarkPrimary,
            cloudContainer = MintDarkSecondaryContainer,
            onCloudContainer = MintDarkOnSecondaryContainer,
            rootAccent = MintDarkPrimary,
            cardSelected = MintDarkSecondaryContainer,
            cardBorder = MintDarkOutlineVariant,
            subtleDivider = MintDarkOutlineVariant,
            tintApps = MintCatApps,
            tintMessages = MintCatMessages,
            tintContacts = MintCatCalls,
            tintPaths = MintCatFolders,
            tintWallpaper = MintCatWallpapers,
            tintWifi = MintCatWifi,
            tintCloud = MintDarkPrimary,
            tintAdb = MintDarkPrimary
        )
    } else {
        VaultExtendedColors(
            verified = SwiftLightSuccess,
            onVerified = Color.White,
            verifiedContainer = SwiftLightSuccessContainer,
            onVerifiedContainer = SwiftLightOnSuccessContainer,
            warning = MintLightTertiary,
            warningContainer = MintLightTertiaryContainer,
            onWarningContainer = MintLightOnTertiaryContainer,
            danger = MintLightError,
            onDanger = MintLightOnError,
            dangerContainer = MintLightErrorContainer,
            onDangerContainer = MintLightOnErrorContainer,
            cloudAccent = MintLightPrimary,
            cloudContainer = MintLightSecondaryContainer,
            onCloudContainer = MintLightOnSecondaryContainer,
            rootAccent = MintLightPrimary,
            cardSelected = MintLightSecondaryContainer,
            cardBorder = MintLightOutlineVariant,
            subtleDivider = MintLightOutlineVariant,
            tintApps = MintCatAppsLight,
            tintMessages = MintCatMessagesLight,
            tintContacts = MintCatCallsLight,
            tintPaths = MintCatFoldersLight,
            tintWallpaper = MintCatWallpapersLight,
            tintWifi = MintCatWifiLight,
            tintCloud = MintLightPrimary,
            tintAdb = MintLightPrimary
        )
    }

    AppThemeStyle.SWIFTVAULT -> if (useDark) {
        VaultExtendedColors()
    } else {
        VaultExtendedColors(
            verified = SwiftLightSuccess,
            onVerified = Color.White,
            verifiedContainer = SwiftLightSuccessContainer,
            onVerifiedContainer = SwiftLightOnSuccessContainer,
            warning = SwiftLightWarning,
            warningContainer = SwiftLightWarningContainer,
            onWarningContainer = SwiftLightOnWarningContainer,
            danger = SwiftLightError,
            onDanger = Color.White,
            dangerContainer = SwiftLightErrorContainer,
            onDangerContainer = SwiftLightOnErrorContainer,
            cloudAccent = SwiftLightTertiary,
            cloudContainer = SwiftLightTertiaryContainer,
            onCloudContainer = SwiftLightOnTertiaryContainer,
            rootAccent = SwiftLightWarning,
            cardSelected = SwiftLightPrimaryContainer,
            cardBorder = SwiftLightOutlineVariant,
            subtleDivider = SwiftLightOutlineVariant,
            tintApps = SwiftLightPrimary,
            tintMessages = SwiftLightSuccess,
            tintContacts = SwiftLightSecondary,
            tintPaths = SwiftLightWarning,
            tintWallpaper = SwiftLightTertiary,
            tintWifi = SwiftLightTertiary,
            tintCloud = SwiftLightTertiary,
            tintAdb = SwiftLightWarning
        )
    }

    AppThemeStyle.REVWIND -> if (useDark) {
        VaultExtendedColors(
            verified = RevDarkSuccess,
            onVerified = RevDarkOnSuccess,
            verifiedContainer = RevDarkSuccessContainer,
            onVerifiedContainer = RevDarkOnSuccessContainer,
            warning = RevDarkWarning,
            warningContainer = RevDarkWarningContainer,
            onWarningContainer = RevDarkOnWarningContainer,
            danger = RevDarkError,
            onDanger = RevDarkOnError,
            dangerContainer = RevDarkErrorContainer,
            onDangerContainer = RevDarkOnErrorContainer,
            cloudAccent = RevDarkSecondary,
            cloudContainer = RevDarkSecondaryContainer,
            onCloudContainer = RevDarkOnSecondaryContainer,
            rootAccent = RevDarkWarning,
            cardSelected = RevDarkPrimaryContainer,
            cardBorder = RevDarkOutlineVariant,
            subtleDivider = RevDarkOutlineVariant,
            tintApps = RevDarkPrimary,
            tintMessages = RevDarkSuccess,
            tintContacts = RevDarkTertiary,
            tintPaths = RevDarkWarning,
            tintWallpaper = RevDarkSecondary,
            tintWifi = RevDarkSecondary,
            tintCloud = RevDarkSecondary,
            tintAdb = RevDarkWarning
        )
    } else {
        VaultExtendedColors(
            verified = SwiftLightSuccess,
            onVerified = Color.White,
            verifiedContainer = SwiftLightSuccessContainer,
            onVerifiedContainer = SwiftLightOnSuccessContainer,
            warning = SwiftLightWarning,
            warningContainer = SwiftLightWarningContainer,
            onWarningContainer = SwiftLightOnWarningContainer,
            danger = SwiftLightError,
            onDanger = Color.White,
            dangerContainer = SwiftLightErrorContainer,
            onDangerContainer = SwiftLightOnErrorContainer,
            cloudAccent = RevLightSecondary,
            cloudContainer = RevLightSecondaryContainer,
            onCloudContainer = RevLightOnSecondaryContainer,
            rootAccent = SwiftLightWarning,
            cardSelected = RevLightPrimaryContainer,
            cardBorder = RevLightOutlineVariant,
            subtleDivider = RevLightOutlineVariant,
            tintApps = RevLightPrimary,
            tintMessages = SwiftLightSuccess,
            tintContacts = RevLightTertiary,
            tintPaths = SwiftLightWarning,
            tintWallpaper = RevLightSecondary,
            tintWifi = RevLightSecondary,
            tintCloud = RevLightSecondary,
            tintAdb = SwiftLightWarning
        )
    }

    AppThemeStyle.CRIMSON -> if (useDark) {
        VaultExtendedColors(
            verified = RevDarkSuccess,
            onVerified = RevDarkOnSuccess,
            verifiedContainer = RevDarkSuccessContainer,
            onVerifiedContainer = RevDarkOnSuccessContainer,
            warning = RevDarkWarning,
            warningContainer = RevDarkWarningContainer,
            onWarningContainer = RevDarkOnWarningContainer,
            danger = RevDarkError,
            onDanger = RevDarkOnError,
            dangerContainer = RevDarkErrorContainer,
            onDangerContainer = RevDarkOnErrorContainer,
            cloudAccent = RevDarkPrimary,
            cloudContainer = RevDarkPrimaryContainer,
            onCloudContainer = RevDarkOnPrimaryContainer,
            rootAccent = RevDarkTertiary,
            cardSelected = RevDarkTertiaryContainer,
            cardBorder = RevDarkOutlineVariant,
            subtleDivider = RevDarkOutlineVariant,
            tintApps = RevDarkTertiary,
            tintMessages = RevDarkSuccess,
            tintContacts = RevDarkPrimary,
            tintPaths = RevDarkWarning,
            tintWallpaper = RevDarkSecondary,
            tintWifi = RevDarkPrimary,
            tintCloud = RevDarkPrimary,
            tintAdb = RevDarkTertiary
        )
    } else {
        VaultExtendedColors(
            verified = SwiftLightSuccess,
            onVerified = Color.White,
            verifiedContainer = SwiftLightSuccessContainer,
            onVerifiedContainer = SwiftLightOnSuccessContainer,
            warning = SwiftLightWarning,
            warningContainer = SwiftLightWarningContainer,
            onWarningContainer = SwiftLightOnWarningContainer,
            danger = SwiftLightError,
            onDanger = Color.White,
            dangerContainer = SwiftLightErrorContainer,
            onDangerContainer = SwiftLightOnErrorContainer,
            cloudAccent = RevLightPrimary,
            cloudContainer = RevLightPrimaryContainer,
            onCloudContainer = RevLightOnPrimaryContainer,
            rootAccent = RevLightTertiary,
            cardSelected = RevLightTertiaryContainer,
            cardBorder = RevLightOutlineVariant,
            subtleDivider = RevLightOutlineVariant,
            tintApps = RevLightTertiary,
            tintMessages = SwiftLightSuccess,
            tintContacts = RevLightPrimary,
            tintPaths = SwiftLightWarning,
            tintWallpaper = RevLightSecondary,
            tintWifi = RevLightPrimary,
            tintCloud = RevLightPrimary,
            tintAdb = RevLightTertiary
        )
    }

    AppThemeStyle.SWIFT -> if (useDark) {
        VaultExtendedColors(
            verified = OrigSwiftGreen,
            onVerified = OrigSwiftOnGreen,
            verifiedContainer = OrigSwiftGreenDarkContainer,
            onVerifiedContainer = OrigSwiftGreenPillText,
            warning = OrigSwiftWarning,
            warningContainer = OrigSwiftWarningContainer,
            onWarningContainer = Color(0xFFFDE68A),
            danger = OrigSwiftDanger,
            onDanger = Color(0xFF450A0A),
            dangerContainer = OrigSwiftDangerContainer,
            onDangerContainer = Color(0xFFFFD8D6),
            cloudAccent = OrigSwiftCloud,
            cloudContainer = Color(0xFF102836),
            onCloudContainer = Color(0xFFC5ECFF),
            rootAccent = OrigSwiftGreen,
            cardSelected = OrigSwiftCardSelected,
            cardBorder = OrigSwiftCardBorder,
            subtleDivider = OrigSwiftDivider,
            tintApps = OrigSwiftCloud,
            tintMessages = OrigSwiftGreen,
            tintContacts = OrigSwiftContacts,
            tintPaths = OrigSwiftPaths,
            tintWallpaper = OrigSwiftWallpaper,
            tintWifi = OrigSwiftWifi,
            tintCloud = OrigSwiftCloud,
            tintAdb = OrigSwiftAdb,
            navBarContainer = OrigSwiftNavBar
        )
    } else {
        VaultExtendedColors(
            verified = OrigSwiftLightPrimary,
            onVerified = Color.White,
            verifiedContainer = Color(0xFFD5F2D7),
            onVerifiedContainer = Color(0xFF0A330D),
            warning = Color(0xFFD97706),
            warningContainer = Color(0xFFFEF3C7),
            onWarningContainer = Color(0xFF78350F),
            danger = Color(0xFFDC2626),
            onDanger = Color.White,
            dangerContainer = Color(0xFFFEE2E2),
            onDangerContainer = Color(0xFF7F1D1D),
            cloudAccent = Color(0xFF0284C7),
            cloudContainer = Color(0xFFE0F2FE),
            onCloudContainer = Color(0xFF0C4A6E),
            rootAccent = OrigSwiftLightPrimary,
            cardSelected = Color(0xFFCCE9CE),
            cardBorder = OrigSwiftLightOutline,
            subtleDivider = OrigSwiftLightOutline,
            tintApps = Color(0xFF0284C7),
            tintMessages = OrigSwiftLightPrimary,
            tintContacts = Color(0xFFEA580C),
            tintPaths = Color(0xFFDC2626),
            tintWallpaper = Color(0xFFD97706),
            tintWifi = Color(0xFF7C3AED),
            tintCloud = Color(0xFF0284C7),
            tintAdb = Color(0xFF0D9488)
        )
    }

    AppThemeStyle.NOIR -> if (useDark) {
        VaultExtendedColors(
            verified = Color(0xFFF5F5F5),
            onVerified = Color(0xFF0A0A0A),
            verifiedContainer = Color(0xFF292929),
            onVerifiedContainer = Color(0xFFFAFAFA),
            warning = Color(0xFFD4D4D4),
            warningContainer = Color(0xFF232323),
            onWarningContainer = Color(0xFFE5E5E5),
            danger = Color(0xFFE5E5E5),
            onDanger = Color(0xFF0F0F0F),
            dangerContainer = Color(0xFF2F2F2F),
            onDangerContainer = Color(0xFFFFFFFF),
            cloudAccent = Color(0xFFE5E5E5),
            cloudContainer = Color(0xFF242424),
            onCloudContainer = Color(0xFFF5F5F5),
            rootAccent = Color(0xFFFFFFFF),
            cardSelected = Color(0xFF282828),
            cardBorder = NoirDarkOutlineVariant,
            subtleDivider = Color(0xFF222222),
            tintApps = Color(0xFFFFFFFF),
            tintMessages = Color(0xFFE5E5E5),
            tintContacts = Color(0xFFD4D4D4),
            tintPaths = Color(0xFFBDBDBD),
            tintWallpaper = Color(0xFFE5E5E5),
            tintWifi = Color(0xFFD4D4D4),
            tintCloud = Color(0xFFF5F5F5),
            tintAdb = Color(0xFFC4C4C4)
        )
    } else {
        VaultExtendedColors(
            verified = Color(0xFF171717),
            onVerified = Color.White,
            verifiedContainer = Color(0xFFE3E3E3),
            onVerifiedContainer = Color(0xFF111111),
            warning = Color(0xFF404040),
            warningContainer = Color(0xFFEAEAEA),
            onWarningContainer = Color(0xFF171717),
            danger = Color(0xFF262626),
            onDanger = Color.White,
            dangerContainer = Color(0xFFE0E0E0),
            onDangerContainer = Color(0xFF111111),
            cloudAccent = Color(0xFF262626),
            cloudContainer = Color(0xFFE5E5E5),
            onCloudContainer = Color(0xFF141414),
            rootAccent = Color(0xFF111111),
            cardSelected = Color(0xFFDFDFDF),
            cardBorder = NoirLightOutlineVariant,
            subtleDivider = Color(0xFFD9D9D9),
            tintApps = Color(0xFF111111),
            tintMessages = Color(0xFF262626),
            tintContacts = Color(0xFF404040),
            tintPaths = Color(0xFF525252),
            tintWallpaper = Color(0xFF333333),
            tintWifi = Color(0xFF4A4A4A),
            tintCloud = Color(0xFF1C1C1C),
            tintAdb = Color(0xFF454545)
        )
    }
}

private fun colorSchemeFor(style: AppThemeStyle, useDark: Boolean): ColorScheme = when (style) {
    AppThemeStyle.OBSIDIAN_MINT -> if (useDark) MintDarkColorScheme else MintLightColorScheme
    AppThemeStyle.SWIFTVAULT -> if (useDark) SwiftVaultDarkColorScheme else SwiftVaultLightColorScheme
    AppThemeStyle.REVWIND -> if (useDark) RevwindDarkColorScheme else RevwindLightColorScheme
    AppThemeStyle.CRIMSON -> if (useDark) CrimsonDarkColorScheme else CrimsonLightColorScheme
    AppThemeStyle.SWIFT -> if (useDark) SwiftOrigDarkColorScheme else SwiftOrigLightColorScheme
    AppThemeStyle.NOIR -> if (useDark) NoirDarkColorScheme else NoirLightColorScheme
}

/** Material 3 shape scale. */
val RevShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun RevBackupTheme(
    themePreference: ThemePreference = ThemePreference.DARK,
    themeStyle: AppThemeStyle = AppThemeStyle.OBSIDIAN_MINT,
    dynamicColor: Boolean = false,
    amoledBlack: Boolean = false,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themePreference) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> systemDark
    }

    val context = LocalContext.current
    val baseScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        else -> colorSchemeFor(themeStyle, useDark)
    }

    val colorScheme = if (useDark && amoledBlack) {
        baseScheme.copy(
            background = Color.Black,
            surface = Color.Black,
            surfaceDim = Color.Black,
            surfaceContainerLowest = Color.Black,
            surfaceContainerLow = Color(0xFF0A0C10),
            surfaceContainer = Color(0xFF101319),
            surfaceContainerHigh = Color(0xFF161A22),
            surfaceContainerHighest = Color(0xFF1E232E)
        )
    } else {
        baseScheme
    }

    val extendedColors = extendedColorsFor(themeStyle, useDark)

    CompositionLocalProvider(LocalVaultColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = if (themeStyle == AppThemeStyle.SWIFT) SwiftTypography else Typography,
            shapes = RevShapes,
            content = content
        )
    }
}
