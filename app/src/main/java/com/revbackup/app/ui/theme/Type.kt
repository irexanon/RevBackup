package com.revbackup.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.revbackup.app.R

/**
 * Swift Backup's exact 3-weight Geist typeface family (Regular 400, Medium 500, Bold 700) + Geist Mono.
 * Mapping FontWeight.SemiBold to geist_500 ensures every heading, toolbar, and action across all screens
 * renders with Swift Backup's crisp Medium weight rather than heavy 600 weight.
 */
val GeistFontFamily = FontFamily(
    Font(R.font.geist, FontWeight.Normal),
    Font(R.font.geist_500, FontWeight.Medium),
    Font(R.font.geist_500, FontWeight.SemiBold),
    Font(R.font.geist_700, FontWeight.Bold)
)

val DisplayFontFamily: FontFamily = GeistFontFamily
val BodyFontFamily: FontFamily = GeistFontFamily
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
 * Universal typography scale matched 1:1 to Swift Backup v5.1.1 dimens.xml & styles.xml:
 * - Toolbar / screen title (@dimen/toolbar_title): 18sp Medium (titleLarge)
 * - Row & card titles (@dimen/title): 16sp Medium (titleMedium) / 14sp Medium (titleSmall)
 * - Row subtitles & body (@dimen/subtitle): 14sp Regular (bodyMedium) / 16sp Regular (bodyLarge)
 * - Secondary captions (@dimen/subtitle_small): 13sp Regular (bodySmall)
 * - Section headers (@dimen/subtitle_smaller): 12sp Medium (labelMedium)
 * - Buttons & category pills: 14sp Medium (labelLarge)
 */
private fun buildRevTypography(display: FontFamily, body: FontFamily) = Typography(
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

/** Universal RevBackup typography matched 1:1 to Swift Backup's Geist font family and scale. */
val Typography = buildRevTypography(DisplayFontFamily, BodyFontFamily)

/** Exact Swift Backup Geist typography applied globally across all color themes. */
val SwiftTypography = buildRevTypography(SwiftFontFamily, SwiftFontFamily)
