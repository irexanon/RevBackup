package com.revbackup.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.revbackup.app.R

val DisplayFontFamily: FontFamily = FontFamily.SansSerif
val BodyFontFamily: FontFamily = FontFamily.SansSerif
val SwiftFontFamily: FontFamily = FontFamily.SansSerif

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
 * Typography scale matched 1:1 to Swift Backup's native Android SansSerif hierarchy:
 * - Card titles: 17.5sp Medium (titleMedium) / 16sp Medium (titleSmall)
 * - Card subtitles & body: 15.5sp Regular (bodyMedium) / 16sp Regular (bodyLarge)
 * - Section headers (OVERVIEW, QUICK ACTIONS): 13sp Normal/Medium (labelMedium)
 * - Pill & category labels: 15.5sp Medium (labelLarge)
 */
private fun buildRevTypography(display: FontFamily, body: FontFamily) = Typography(
    displayLarge = role(display, FontWeight.Normal, 48f, 54f, -0.25f),
    displayMedium = role(display, FontWeight.Normal, 38f, 44f),
    displaySmall = role(display, FontWeight.Normal, 32f, 38f),
    headlineLarge = role(display, FontWeight.Medium, 27f, 33f),
    headlineMedium = role(display, FontWeight.Medium, 24f, 30f),
    headlineSmall = role(display, FontWeight.Medium, 21f, 27f),
    titleLarge = role(display, FontWeight.Medium, 20f, 26f),
    titleMedium = role(body, FontWeight.Medium, 17.5f, 23f, 0f),
    titleSmall = role(body, FontWeight.Medium, 16f, 21.5f, 0.05f),
    bodyLarge = role(body, FontWeight.Normal, 16f, 22f, 0.1f),
    bodyMedium = role(body, FontWeight.Normal, 15.5f, 21.5f, 0.1f),
    bodySmall = role(body, FontWeight.Normal, 13.5f, 18.5f, 0.15f),
    labelLarge = role(body, FontWeight.Medium, 15.5f, 20f, 0.1f),
    labelMedium = role(body, FontWeight.Normal, 13f, 17f, 0.4f),
    labelSmall = role(body, FontWeight.Medium, 11f, 14.5f, 0.45f)
)

/** Unified RevBackup typography matched 100% to Swift Backup's proportions. */
val Typography = buildRevTypography(DisplayFontFamily, BodyFontFamily)

/** Exact Swift Backup native sans typography. */
val SwiftTypography = buildRevTypography(SwiftFontFamily, SwiftFontFamily)
