package com.revbackup.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.revbackup.app.R

/**
 * Swift Backup's exact bundled typeface family (Geist Regular/Medium/SemiBold/Bold + Geist Mono).
 */
val GeistFontFamily = FontFamily(
    Font(R.font.geist, FontWeight.Normal),
    Font(R.font.geist_500, FontWeight.Medium),
    Font(R.font.geist_600, FontWeight.SemiBold),
    Font(R.font.geist_700, FontWeight.Bold)
)

val DisplayFontFamily: FontFamily = GeistFontFamily
val BodyFontFamily: FontFamily = GeistFontFamily
val SwiftFontFamily: FontFamily = GeistFontFamily

val MonoFontFamily = FontFamily(
    Font(R.font.geist_mono, FontWeight.Normal),
    Font(R.font.geist_mono_500, FontWeight.Medium),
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
 * Typography scale matched 1:1 to Swift Backup v5.1.1 resources (Geist multi-weight):
 * - Toolbar / screen title: 18sp Medium (titleLarge)
 * - Card titles (style/Title): 16sp Medium (titleMedium) / 14.5sp Medium (titleSmall)
 * - Card subtitles & body (style/Subtitle): 14sp Regular (bodyMedium) / 15sp Regular (bodyLarge)
 * - Section headers (style/TextCaption - OVERVIEW, QUICK ACTIONS): 12sp Medium, 0.06em tracking (labelMedium)
 * - Pill & category labels: 14sp Medium (labelLarge)
 */
private fun buildRevTypography(display: FontFamily, body: FontFamily) = Typography(
    displayLarge = role(display, FontWeight.Normal, 48f, 54f, -0.25f),
    displayMedium = role(display, FontWeight.Normal, 38f, 44f),
    displaySmall = role(display, FontWeight.Medium, 32f, 38f),
    headlineLarge = role(display, FontWeight.Medium, 26f, 32f),
    headlineMedium = role(display, FontWeight.Medium, 22f, 28f),
    headlineSmall = role(display, FontWeight.Medium, 20f, 26f),
    titleLarge = role(display, FontWeight.Medium, 18f, 24f),
    titleMedium = role(body, FontWeight.Medium, 16f, 21.5f, 0f),
    titleSmall = role(body, FontWeight.Medium, 14.5f, 19.5f, 0.05f),
    bodyLarge = role(body, FontWeight.Normal, 15f, 20.5f, 0.05f),
    bodyMedium = role(body, FontWeight.Normal, 14f, 19.5f, 0.05f),
    bodySmall = role(body, FontWeight.Normal, 12.5f, 17.5f, 0.1f),
    labelLarge = role(body, FontWeight.Medium, 14f, 18.5f, 0.05f),
    labelMedium = role(body, FontWeight.Medium, 12f, 16f, 0.5f),
    labelSmall = role(body, FontWeight.Medium, 11f, 14.5f, 0.5f)
)

/** Unified RevBackup typography matched 1:1 to Swift Backup's Geist font family and compact scale. */
val Typography = buildRevTypography(DisplayFontFamily, BodyFontFamily)

/** Exact Swift Backup Geist typography. */
val SwiftTypography = buildRevTypography(SwiftFontFamily, SwiftFontFamily)
