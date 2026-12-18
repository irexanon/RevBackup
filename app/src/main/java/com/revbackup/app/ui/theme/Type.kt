package com.revbackup.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.revbackup.app.R

/**
 * Swift Backup's exact 3-weight Geist typeface family (Regular 400, Medium 500, Bold 700) + Geist Mono.
 * Preserved 100% intact for AppThemeStyle.SWIFT.
 */
val GeistFontFamily = FontFamily(
    Font(R.font.geist, FontWeight.Normal),
    Font(R.font.geist_500, FontWeight.Medium),
    Font(R.font.geist_500, FontWeight.SemiBold),
    Font(R.font.geist_700, FontWeight.Bold)
)

/**
 * M3 Expressive Brand typeface: Plus Jakarta Sans (rounded geometric silhouette echoing M3 Expressive shapes).
 */
val ExpressiveBrandFontFamily = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans_500, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans_600, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans_700, FontWeight.Bold)
)

/**
 * M3 Expressive Plain typeface: DM Sans (clean high-legibility geometric grotesque for body & labels).
 */
val ExpressivePlainFontFamily = FontFamily(
    Font(R.font.dm_sans, FontWeight.Normal),
    Font(R.font.dm_sans_500, FontWeight.Medium),
    Font(R.font.dm_sans_600, FontWeight.SemiBold),
    Font(R.font.dm_sans_700, FontWeight.Bold)
)

val DisplayFontFamily: FontFamily = ExpressiveBrandFontFamily
val BodyFontFamily: FontFamily = ExpressivePlainFontFamily
val SwiftFontFamily: FontFamily = GeistFontFamily

val MonoFontFamily = FontFamily(
    Font(R.font.geist_mono, FontWeight.Normal),
    Font(R.font.geist_mono_500, FontWeight.Medium),
    Font(R.font.geist_mono_500, FontWeight.SemiBold),
    Font(R.font.geist_mono_700, FontWeight.Bold)
)

/** Enforce tabular (fixed-width) numerals so counters, percentages, and timers never jitter horizontally. */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

private fun role(
    family: FontFamily,
    weight: FontWeight,
    size: Float,
    line: Float,
    tracking: Float = 0f
) = TextStyle(
    fontFamily = family,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = tracking.sp
)

/**
 * Universal typography scale matched 1:1 to Swift Backup v5.1.1 dimens.xml & styles.xml.
 * Preserved 100% untouched for Swift theme (and verified by SwiftParityUiAndServiceAcceptanceTest).
 */
private fun buildSwiftTypography(display: FontFamily, body: FontFamily) = Typography(
    displayLarge = role(display, FontWeight.Normal, 48f, 54f, -0.25f),
    displayMedium = role(display, FontWeight.Normal, 38f, 44f),
    displaySmall = role(display, FontWeight.Medium, 32f, 38f),
    headlineLarge = role(display, FontWeight.Medium, 24f, 30f),
    headlineMedium = role(display, FontWeight.Medium, 20f, 26f),
    headlineSmall = role(display, FontWeight.Medium, 18f, 24f),
    titleLarge = role(display, FontWeight.Medium, 18f, 24f),
    titleMedium = role(body, FontWeight.Medium, 16f, 22f, 0f),
    titleSmall = role(body, FontWeight.Medium, 14f, 20f, 0f),
    bodyLarge = role(body, FontWeight.Normal, 16f, 22f, 0f),
    bodyMedium = role(body, FontWeight.Normal, 14f, 20f, 0f),
    bodySmall = role(body, FontWeight.Normal, 13f, 18f, 0.05f),
    labelLarge = role(body, FontWeight.Medium, 14f, 19f, 0.05f),
    labelMedium = role(body, FontWeight.Medium, 12f, 16f, 0.4f),
    labelSmall = role(body, FontWeight.Medium, 11f, 15f, 0.3f)
)

/**
 * Official Google Material 3 Expressive Baseline Type Scale (15 styles — tokens.md).
 * Major Second (1.125) scale ratio, base 14sp. Brand typeface on Display/Headline/TitleLarge;
 * Plain typeface on TitleMedium/Small, Body, and Label.
 */
val M3ExpressiveTypography = Typography(
    displayLarge = role(ExpressiveBrandFontFamily, FontWeight.Normal, 57f, 64f, -0.2f),
    displayMedium = role(ExpressiveBrandFontFamily, FontWeight.Normal, 45f, 52f, 0f),
    displaySmall = role(ExpressiveBrandFontFamily, FontWeight.Normal, 36f, 44f, 0f),
    headlineLarge = role(ExpressiveBrandFontFamily, FontWeight.Normal, 32f, 40f, 0f),
    headlineMedium = role(ExpressiveBrandFontFamily, FontWeight.Normal, 28f, 36f, 0f),
    headlineSmall = role(ExpressiveBrandFontFamily, FontWeight.Normal, 24f, 32f, 0f),
    titleLarge = role(ExpressiveBrandFontFamily, FontWeight.Normal, 22f, 28f, 0f),
    titleMedium = role(ExpressivePlainFontFamily, FontWeight.Medium, 16f, 24f, 0.2f),
    titleSmall = role(ExpressivePlainFontFamily, FontWeight.Medium, 14f, 20f, 0.1f),
    bodyLarge = role(ExpressivePlainFontFamily, FontWeight.Normal, 16f, 24f, 0.5f),
    bodyMedium = role(ExpressivePlainFontFamily, FontWeight.Normal, 14f, 20f, 0.2f),
    bodySmall = role(ExpressivePlainFontFamily, FontWeight.Normal, 12f, 16f, 0.4f),
    labelLarge = role(ExpressivePlainFontFamily, FontWeight.Medium, 14f, 20f, 0.1f),
    labelMedium = role(ExpressivePlainFontFamily, FontWeight.Medium, 12f, 16f, 0.5f),
    labelSmall = role(ExpressivePlainFontFamily, FontWeight.Medium, 11f, 16f, 0.5f)
)

/**
 * Official Google Material 3 Expressive Emphasized Type Scale (15 styles — May 2025, tokens.md).
 * Identical sizes and line heights to baseline; heavier weight + normalized tracking.
 * Used selectively alongside baseline for primary actions, selected states, badges, and hero headlines.
 */
val M3EmphasizedTypography = Typography(
    displayLarge = role(ExpressiveBrandFontFamily, FontWeight.Medium, 57f, 64f, 0f),
    displayMedium = role(ExpressiveBrandFontFamily, FontWeight.Medium, 45f, 52f, 0f),
    displaySmall = role(ExpressiveBrandFontFamily, FontWeight.Medium, 36f, 44f, 0f),
    headlineLarge = role(ExpressiveBrandFontFamily, FontWeight.Medium, 32f, 40f, 0f),
    headlineMedium = role(ExpressiveBrandFontFamily, FontWeight.Medium, 28f, 36f, 0f),
    headlineSmall = role(ExpressiveBrandFontFamily, FontWeight.Medium, 24f, 32f, 0f),
    titleLarge = role(ExpressiveBrandFontFamily, FontWeight.Medium, 22f, 28f, 0f),
    titleMedium = role(ExpressivePlainFontFamily, FontWeight.Bold, 16f, 24f, 0.15f),
    titleSmall = role(ExpressivePlainFontFamily, FontWeight.Bold, 14f, 20f, 0.1f),
    bodyLarge = role(ExpressivePlainFontFamily, FontWeight.Medium, 16f, 24f, 0.15f),
    bodyMedium = role(ExpressivePlainFontFamily, FontWeight.Medium, 14f, 20f, 0.25f),
    bodySmall = role(ExpressivePlainFontFamily, FontWeight.Medium, 12f, 16f, 0.4f),
    labelLarge = role(ExpressivePlainFontFamily, FontWeight.Bold, 14f, 20f, 0.1f),
    labelMedium = role(ExpressivePlainFontFamily, FontWeight.Bold, 12f, 16f, 0.5f),
    labelSmall = role(ExpressivePlainFontFamily, FontWeight.Bold, 11f, 16f, 0.5f)
)

/** Exact Swift Backup Geist typography (kept untouched for Swift theme). */
val SwiftTypography = buildSwiftTypography(SwiftFontFamily, SwiftFontFamily)

/** Legacy alias pointing to M3 Expressive baseline typography. */
val Typography = M3ExpressiveTypography

/** CompositionLocal providing the active Emphasized typography set (M3EmphasizedTypography or SwiftTypography). */
val LocalEmphasizedTypography = staticCompositionLocalOf { M3EmphasizedTypography }

val MaterialTheme.emphasizedTypography: Typography
    @Composable
    @ReadOnlyComposable
    get() = LocalEmphasizedTypography.current
