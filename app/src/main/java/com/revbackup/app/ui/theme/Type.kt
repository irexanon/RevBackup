package com.revbackup.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.revbackup.app.R

val DisplayFontFamily = FontFamily(
    Font(R.font.plus_jakarta_sans, FontWeight.Normal),
    Font(R.font.plus_jakarta_sans_500, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans_600, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans_700, FontWeight.Bold)
)

val BodyFontFamily = FontFamily(
    Font(R.font.dm_sans, FontWeight.Normal),
    Font(R.font.dm_sans_500, FontWeight.Medium),
    Font(R.font.dm_sans_600, FontWeight.SemiBold),
    Font(R.font.dm_sans_700, FontWeight.Bold)
)

val SwiftFontFamily = FontFamily(
    Font(R.font.dm_sans, FontWeight.Normal),
    Font(R.font.dm_sans_500, FontWeight.Medium),
    Font(R.font.dm_sans_600, FontWeight.SemiBold),
    Font(R.font.dm_sans_700, FontWeight.Bold)
)

val MonoFontFamily = FontFamily(
    Font(R.font.jetbrains_mono, FontWeight.Normal)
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
 * Typography scale matched 1:1 to Swift Backup's readable visual hierarchy:
 * - Card titles: 16.5sp SemiBold (titleMedium) / 15.5sp (titleSmall)
 * - Card subtitles & body: 14sp Regular (bodyMedium) / 13sp (bodySmall)
 * - Section headers (OVERVIEW, QUICK ACTIONS): 12sp Medium (labelMedium)
 * - Nav / button labels: 14sp (labelLarge) / 12sp (labelMedium)
 */
private fun buildRevTypography(display: FontFamily, body: FontFamily) = Typography(
    displayLarge = role(display, FontWeight.Normal, 48f, 54f, -0.25f),
    displayMedium = role(display, FontWeight.Normal, 38f, 44f),
    displaySmall = role(display, FontWeight.Medium, 32f, 38f),
    headlineLarge = role(display, FontWeight.SemiBold, 26f, 32f),
    headlineMedium = role(display, FontWeight.SemiBold, 24f, 30f),
    headlineSmall = role(display, FontWeight.SemiBold, 21f, 27f),
    titleLarge = role(display, FontWeight.SemiBold, 20.5f, 26f),
    titleMedium = role(body, FontWeight.SemiBold, 16.5f, 22.5f, 0.1f),
    titleSmall = role(body, FontWeight.SemiBold, 15f, 20.5f, 0.1f),
    bodyLarge = role(body, FontWeight.Normal, 15.5f, 22f, 0.15f),
    bodyMedium = role(body, FontWeight.Normal, 14f, 19.5f, 0.15f),
    bodySmall = role(body, FontWeight.Normal, 13f, 18f, 0.2f),
    labelLarge = role(body, FontWeight.Medium, 14f, 18.5f, 0.1f),
    labelMedium = role(body, FontWeight.Medium, 12f, 16f, 0.35f),
    labelSmall = role(body, FontWeight.Medium, 11f, 14.5f, 0.45f)
)

/** Unified RevBackup typography matched to Swift Backup's crisp proportions. */
val Typography = buildRevTypography(DisplayFontFamily, BodyFontFamily)

/** Exact Swift Backup geometric sans typography (DM Sans multi-weight). */
val SwiftTypography = buildRevTypography(SwiftFontFamily, SwiftFontFamily)
