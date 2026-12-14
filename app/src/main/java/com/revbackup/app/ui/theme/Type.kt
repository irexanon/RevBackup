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

private fun buildRevTypography(display: FontFamily, body: FontFamily) = Typography(
    displayLarge = role(display, FontWeight.Normal, 48f, 54f, -0.25f),
    displayMedium = role(display, FontWeight.Normal, 38f, 44f),
    displaySmall = role(display, FontWeight.Medium, 32f, 38f),
    headlineLarge = role(display, FontWeight.SemiBold, 26f, 32f),
    headlineMedium = role(display, FontWeight.SemiBold, 23f, 29f),
    headlineSmall = role(display, FontWeight.SemiBold, 20f, 26f),
    titleLarge = role(display, FontWeight.SemiBold, 19.5f, 25f),
    titleMedium = role(body, FontWeight.SemiBold, 15.5f, 21f, 0.1f),
    titleSmall = role(body, FontWeight.SemiBold, 13.5f, 18.5f, 0.1f),
    bodyLarge = role(body, FontWeight.Normal, 15f, 21f, 0.15f),
    bodyMedium = role(body, FontWeight.Normal, 13.5f, 19f, 0.15f),
    bodySmall = role(body, FontWeight.Normal, 12f, 16.5f, 0.2f),
    labelLarge = role(body, FontWeight.Medium, 13.5f, 18f, 0.1f),
    labelMedium = role(body, FontWeight.Medium, 11.5f, 15.5f, 0.35f),
    labelSmall = role(body, FontWeight.Medium, 10.5f, 14f, 0.45f)
)

/** Unified RevBackup typography matched to Swift Backup's crisp proportions. */
val Typography = buildRevTypography(DisplayFontFamily, BodyFontFamily)

/** Exact Swift Backup geometric sans typography (DM Sans multi-weight). */
val SwiftTypography = buildRevTypography(SwiftFontFamily, SwiftFontFamily)
