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
import androidx.compose.runtime.staticCompositionLocalOf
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
    );

    val usesSwiftDesign: Boolean
        get() = this == SWIFT
}

// --- 1. Revwind / RevBackup Default (Obsidian, Sky Azure & Teal) ---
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

// --- 2. Crimson (Coral Crimson lead on Obsidian) ---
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

// --- 3. Swift (100% Matched Swift Backup Olive-Charcoal + Emerald Green) ---
private val SwiftOrigDarkColorScheme = darkColorScheme(
    primary = OrigSwiftGreen,
    onPrimary = OrigSwiftOnGreen,
    primaryContainer = OrigSwiftGreenDarkContainer,
    onPrimaryContainer = OrigSwiftGreenPillText,
    secondary = OrigSwiftGreen,
    onSecondary = OrigSwiftOnGreen,
    secondaryContainer = OrigSwiftCardSelected,
    onSecondaryContainer = OrigSwiftNavOnPill,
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
    secondaryContainer = Color(0xFFCCE9CE),
    onSecondaryContainer = Color(0xFF0A330D),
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

// --- 4. Noir (100% Monochromatic) ---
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
    useDark: Boolean,
    amoledBlack: Boolean = false
): VaultExtendedColors = when (style) {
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
            actionPillContainer = RevDarkPrimaryContainer,
            progressTrack = RevDarkOutlineVariant,
            scallopAccent = RevDarkSuccess,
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
            actionPillContainer = RevLightPrimaryContainer,
            progressTrack = RevLightOutlineVariant,
            scallopAccent = SwiftLightSuccess,
            cardBorder = RevLightOutlineVariant,
            subtleDivider = RevLightOutlineVariant,
            tintApps = RevLightPrimary,
            tintMessages = SwiftLightSuccess,
            tintContacts = Color(0xFFEA580C),
            tintPaths = Color(0xFFDC2626),
            tintWallpaper = Color(0xFFD97706),
            tintWifi = Color(0xFF7C3AED),
            tintCloud = Color(0xFF0284C7),
            tintAdb = Color(0xFF0D9488)
        )
    }

    AppThemeStyle.SWIFT -> if (useDark) {
        val pillContainer = if (amoledBlack) OrigSwiftActionPillAmoled else OrigSwiftActionPillDark
        val dividerColor = if (amoledBlack) OrigSwiftAmoledDivider else OrigSwiftDivider
        VaultExtendedColors(
            verified = OrigSwiftGreen,
            onVerified = OrigSwiftOnGreen,
            verifiedContainer = pillContainer,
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
            actionPillContainer = pillContainer,
            progressTrack = OrigSwiftCardSelected,
            scallopAccent = OrigSwiftScallopGreen,
            cardBorder = OrigSwiftCardBorder,
            subtleDivider = dividerColor,
            tintApps = OrigSwiftCloud,
            tintMessages = OrigSwiftMessages,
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
            actionPillContainer = Color(0xFFD5F2D7),
            progressTrack = Color(0xFFCCE9CE),
            scallopAccent = OrigSwiftLightPrimary,
            cardBorder = Color.Transparent,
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
            actionPillContainer = RevDarkTertiaryContainer,
            progressTrack = RevDarkOutlineVariant,
            scallopAccent = RevDarkTertiary,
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
            actionPillContainer = RevLightTertiaryContainer,
            progressTrack = RevLightOutlineVariant,
            scallopAccent = RevLightTertiary,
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
            actionPillContainer = Color(0xFF282828),
            progressTrack = NoirDarkOutlineVariant,
            scallopAccent = Color(0xFFFFFFFF),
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
            actionPillContainer = Color(0xFFDFDFDF),
            progressTrack = NoirLightOutlineVariant,
            scallopAccent = Color(0xFF111111),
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
    AppThemeStyle.REVWIND -> if (useDark) RevwindDarkColorScheme else RevwindLightColorScheme
    AppThemeStyle.CRIMSON -> if (useDark) CrimsonDarkColorScheme else CrimsonLightColorScheme
    AppThemeStyle.SWIFT -> if (useDark) SwiftOrigDarkColorScheme else SwiftOrigLightColorScheme
    AppThemeStyle.NOIR -> if (useDark) NoirDarkColorScheme else NoirLightColorScheme
}

/** Material 3 shape scale & Expressive 10-step corner tokens (tokens.md). */
val LocalThemeStyle = staticCompositionLocalOf { AppThemeStyle.REVWIND }
val LocalDynamicColor = staticCompositionLocalOf { false }
val LocalIsM3Expressive = staticCompositionLocalOf { true }

/**
 * Official M3 Expressive 10-step corner radius scale (May 2025):
 * 0 / 4 / 8 / 12 / 16 / 20 (LargeIncreased) / 28 (ExtraLarge) / 32 (ExtraLargeIncreased) / 48 (ExtraExtraLarge) / Full
 */
data class ExpressiveShapeTokens(
    val none: RoundedCornerShape = RoundedCornerShape(0.dp),
    val extraSmall: RoundedCornerShape = RoundedCornerShape(4.dp),
    val small: RoundedCornerShape = RoundedCornerShape(8.dp),
    val medium: RoundedCornerShape = RoundedCornerShape(12.dp),
    val large: RoundedCornerShape = RoundedCornerShape(16.dp),
    val largeIncreased: RoundedCornerShape = RoundedCornerShape(20.dp),
    val extraLarge: RoundedCornerShape = RoundedCornerShape(28.dp),
    val extraLargeTop: RoundedCornerShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    val extraLargeIncreased: RoundedCornerShape = RoundedCornerShape(32.dp),
    val extraExtraLarge: RoundedCornerShape = RoundedCornerShape(48.dp)
)

val LocalExpressiveShapes = staticCompositionLocalOf { ExpressiveShapeTokens() }

/**
 * Mandatory M3 Expressive optical roundness rule (shape.md):
 * inner radius = outer radius - padding (never reuse parent corner radius on nested elements).
 */
fun opticalInnerRadius(outer: androidx.compose.ui.unit.Dp, padding: androidx.compose.ui.unit.Dp): androidx.compose.ui.unit.Dp =
    (outer - padding).coerceAtLeast(4.dp)

val RevShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

val M3ExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun RevBackupTheme(
    themePreference: ThemePreference = ThemePreference.DARK,
    themeStyle: AppThemeStyle = AppThemeStyle.REVWIND,
    dynamicColor: Boolean = false,
    amoledBlack: Boolean = false,
    reduceMotion: Boolean = false,
    hapticsEnabled: Boolean = true,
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

    val isSwiftPalette = themeStyle.usesSwiftDesign && !dynamicColor
    val isM3Expressive = !isSwiftPalette
    val colorScheme = if (useDark && amoledBlack) {
        if (isSwiftPalette) {
            baseScheme.copy(
                background = Color.Black,
                surface = Color.Black,
                surfaceDim = Color.Black,
                surfaceContainerLowest = Color(0xFF0A0A0A),
                surfaceContainerLow = Color(0xFF0E0E0E),
                surfaceContainer = Color(0xFF121212),
                surfaceContainerHigh = Color(0xFF1A1A1A),
                surfaceContainerHighest = Color(0xFF222222),
                surfaceVariant = Color(0xFF1A1A1A),
                outlineVariant = OrigSwiftAmoledDivider,
                primaryContainer = OrigSwiftActionPillAmoled
            )
        } else {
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
        }
    } else {
        baseScheme
    }

    val extendedColors = extendedColorsFor(themeStyle, useDark, useDark && amoledBlack)
    val motionBudget = if (reduceMotion) MotionBudget.Paused else MotionBudget.Full
    val motionScheme = when {
        reduceMotion -> RevMotionScheme.Reduced
        isM3Expressive -> RevMotionScheme.Expressive
        else -> RevMotionScheme.Standard
    }
    val activeTypography = if (isM3Expressive) M3ExpressiveTypography else SwiftTypography
    val activeEmphasizedTypography = if (isM3Expressive) M3EmphasizedTypography else SwiftTypography
    val activeShapes = if (isM3Expressive) M3ExpressiveShapes else RevShapes

    CompositionLocalProvider(
        LocalVaultColors provides extendedColors,
        LocalThemeStyle provides themeStyle,
        LocalDynamicColor provides dynamicColor,
        LocalIsM3Expressive provides isM3Expressive,
        LocalMotionBudget provides motionBudget,
        LocalRevMotionScheme provides motionScheme,
        LocalEmphasizedTypography provides activeEmphasizedTypography,
        LocalExpressiveShapes provides ExpressiveShapeTokens(),
        LocalHapticsEnabled provides hapticsEnabled
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = activeTypography,
            shapes = activeShapes,
            content = content
        )
    }
}
