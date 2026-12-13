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
    Font(R.font.plus_jakarta_sans, FontWeight.Medium),
    Font(R.font.plus_jakarta_sans, FontWeight.SemiBold),
    Font(R.font.plus_jakarta_sans, FontWeight.Bold)
)

val BodyFontFamily = FontFamily(
    Font(R.font.inter, FontWeight.Normal),
    Font(R.font.inter, FontWeight.Medium),
    Font(R.font.inter, FontWeight.SemiBold),
    Font(R.font.inter, FontWeight.Bold)
)

val MonoFontFamily = FontFamily(
    Font(R.font.jetbrains_mono, FontWeight.Normal),
    Font(R.font.jetbrains_mono, FontWeight.Medium),
    Font(R.font.jetbrains_mono, FontWeight.Bold)
)

private fun role(
    family: FontFamily,
    weight: FontWeight,
    size: Int,
    line: Int,
    tracking: Double = 0.0
) = TextStyle(
    fontFamily = family,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = tracking.sp
)

/** The Material 3 type scale (all 15 roles, spec sizes and line heights). */
val Typography = Typography(
    displayLarge = role(DisplayFontFamily, FontWeight.Normal, 57, 64, -0.25),
    displayMedium = role(DisplayFontFamily, FontWeight.Normal, 45, 52),
    displaySmall = role(DisplayFontFamily, FontWeight.Medium, 36, 44),
    headlineLarge = role(DisplayFontFamily, FontWeight.SemiBold, 32, 40),
    headlineMedium = role(DisplayFontFamily, FontWeight.SemiBold, 28, 36),
    headlineSmall = role(DisplayFontFamily, FontWeight.SemiBold, 24, 32),
    titleLarge = role(DisplayFontFamily, FontWeight.SemiBold, 22, 28),
    titleMedium = role(BodyFontFamily, FontWeight.SemiBold, 16, 24, 0.15),
    titleSmall = role(BodyFontFamily, FontWeight.SemiBold, 14, 20, 0.1),
    bodyLarge = role(BodyFontFamily, FontWeight.Normal, 16, 24, 0.5),
    bodyMedium = role(BodyFontFamily, FontWeight.Normal, 14, 20, 0.25),
    bodySmall = role(BodyFontFamily, FontWeight.Normal, 12, 16, 0.4),
    labelLarge = role(BodyFontFamily, FontWeight.Medium, 14, 20, 0.1),
    labelMedium = role(BodyFontFamily, FontWeight.Medium, 12, 16, 0.5),
    labelSmall = role(BodyFontFamily, FontWeight.Medium, 11, 16, 0.5)
)
