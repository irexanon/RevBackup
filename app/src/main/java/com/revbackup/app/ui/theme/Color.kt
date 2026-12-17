package com.revbackup.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

// ============================================================================
// 1. Shared Slate-Navy Palette (success/warning/error fallback tokens reused
//    by Revwind & Crimson themes; the standalone "SwiftVault" theme was removed)
// ============================================================================
val SwiftDarkBackground = Color(0xFF0F1117)
val SwiftDarkSurface = Color(0xFF0F1117)
val SwiftDarkSurfaceDim = Color(0xFF0B0D12)
val SwiftDarkSurfaceBright = Color(0xFF2A303E)
val SwiftDarkSurfaceLowest = Color(0xFF141720)
val SwiftDarkSurfaceLow = Color(0xFF1C212E)
val SwiftDarkSurfaceContainer = Color(0xFF232A38)
val SwiftDarkSurfaceHigh = Color(0xFF2C3446)
val SwiftDarkSurfaceHighest = Color(0xFF364056)
val SwiftDarkSurfaceVariant = Color(0xFF232938)

val SwiftDarkOnSurface = Color(0xFFF3F4F6)
val SwiftDarkOnSurfaceVariant = Color(0xFFA1A9B8)
val SwiftDarkOutline = Color(0xFF6B7280)
val SwiftDarkOutlineVariant = Color(0xFF3D475E)

val SwiftDarkPrimary = Color(0xFF8AB4F8)
val SwiftDarkOnPrimary = Color(0xFF041E49)
val SwiftDarkPrimaryContainer = Color(0xFF233B6E)
val SwiftDarkOnPrimaryContainer = Color(0xFFDCE8FF)

val SwiftDarkSecondary = Color(0xFFC4B5FD)
val SwiftDarkOnSecondary = Color(0xFF24144E)
val SwiftDarkSecondaryContainer = Color(0xFF36295E)
val SwiftDarkOnSecondaryContainer = Color(0xFFEDE9FE)

val SwiftDarkTertiary = Color(0xFF5EEAD4)
val SwiftDarkOnTertiary = Color(0xFF042F2E)
val SwiftDarkTertiaryContainer = Color(0xFF133E3A)
val SwiftDarkOnTertiaryContainer = Color(0xFFCCFBF1)

val SwiftLightBackground = Color(0xFFF7F9FC)
val SwiftLightSurface = Color(0xFFF7F9FC)
val SwiftLightSurfaceDim = Color(0xFFECEEF1)
val SwiftLightSurfaceBright = Color(0xFFFFFFFF)
val SwiftLightSurfaceLowest = Color(0xFFFFFFFF)
val SwiftLightSurfaceLow = Color(0xFFF2F4F7)
val SwiftLightSurfaceContainer = Color(0xFFECEEF1)
val SwiftLightSurfaceHigh = Color(0xFFE6E8EB)
val SwiftLightSurfaceHighest = Color(0xFFE0E3E6)
val SwiftLightSurfaceVariant = Color(0xFFE1E5F2)

val SwiftLightOnSurface = Color(0xFF191C1E)
val SwiftLightOnSurfaceVariant = Color(0xFF44474F)
val SwiftLightOutline = Color(0xFF74777F)
val SwiftLightOutlineVariant = Color(0xFFC4C7D0)

val SwiftLightPrimary = Color(0xFF1A56DB)
val SwiftLightOnPrimary = Color(0xFFFFFFFF)
val SwiftLightPrimaryContainer = Color(0xFFDBEAFE)
val SwiftLightOnPrimaryContainer = Color(0xFF1E3A8A)

val SwiftLightSecondary = Color(0xFF6D28D9)
val SwiftLightOnSecondary = Color(0xFFFFFFFF)
val SwiftLightSecondaryContainer = Color(0xFFEDE9FE)
val SwiftLightOnSecondaryContainer = Color(0xFF4C1D95)

val SwiftLightTertiary = Color(0xFF0D9488)
val SwiftLightOnTertiary = Color(0xFFFFFFFF)
val SwiftLightTertiaryContainer = Color(0xFFCCFBF1)
val SwiftLightOnTertiaryContainer = Color(0xFF134E4A)

val SwiftDarkSuccess = Color(0xFF6EE7B7)
val SwiftDarkOnSuccess = Color(0xFF022C22)
val SwiftDarkSuccessContainer = Color(0xFF103828)
val SwiftDarkOnSuccessContainer = Color(0xFFA7F3D0)

val SwiftDarkWarning = Color(0xFFFCD34D)
val SwiftDarkWarningContainer = Color(0xFF362812)
val SwiftDarkOnWarningContainer = Color(0xFFFDE68A)

val SwiftDarkError = Color(0xFFFDA4AF)
val SwiftDarkOnError = Color(0xFF4C0519)
val SwiftDarkErrorContainer = Color(0xFF3D1A22)
val SwiftDarkOnErrorContainer = Color(0xFFFFE4E6)

val SwiftLightSuccess = Color(0xFF15803D)
val SwiftLightSuccessContainer = Color(0xFFDCFCE7)
val SwiftLightOnSuccessContainer = Color(0xFF14532D)

val SwiftLightWarning = Color(0xFFB45309)
val SwiftLightWarningContainer = Color(0xFFFEF3C7)
val SwiftLightOnWarningContainer = Color(0xFF78350F)

val SwiftLightError = Color(0xFFBA1A1A)
val SwiftLightErrorContainer = Color(0xFFFFDAD6)
val SwiftLightOnErrorContainer = Color(0xFF93000A)

// ============================================================================
// 2. Revwind Workspace Design System (Obsidian + Sky Azure / Electric Teal / Coral Crimson)
// ============================================================================
val RevDarkBackground = Color(0xFF07090D)
val RevDarkSurface = Color(0xFF07090D)
val RevDarkSurfaceDim = Color(0xFF040508)
val RevDarkSurfaceBright = Color(0xFF202736)
val RevDarkSurfaceLowest = Color(0xFF0C0F16)
val RevDarkSurfaceLow = Color(0xFF10131C)
val RevDarkSurfaceContainer = Color(0xFF141822)
val RevDarkSurfaceHigh = Color(0xFF1A202D)
val RevDarkSurfaceHighest = Color(0xFF232B3B)
val RevDarkSurfaceVariant = Color(0xFF181E2B)

val RevDarkOnSurface = Color(0xFFF3F4F6)
val RevDarkOnSurfaceVariant = Color(0xFF9CA3AF)
val RevDarkOutline = Color(0xFF6B7280)
val RevDarkOutlineVariant = Color(0xFF1F2635)

val RevDarkPrimary = Color(0xFF38BDF8)
val RevDarkOnPrimary = Color(0xFF042436)
val RevDarkPrimaryContainer = Color(0xFF0E2A42)
val RevDarkOnPrimaryContainer = Color(0xFFE0F2FE)

val RevDarkSecondary = Color(0xFF2DD4BF)
val RevDarkOnSecondary = Color(0xFF042F2E)
val RevDarkSecondaryContainer = Color(0xFF0E3A38)
val RevDarkOnSecondaryContainer = Color(0xFFCCFBF1)

val RevDarkTertiary = Color(0xFFFB7185)
val RevDarkOnTertiary = Color(0xFF3F0816)
val RevDarkTertiaryContainer = Color(0xFF3D1522)
val RevDarkOnTertiaryContainer = Color(0xFFFFE4E6)

val RevDarkSuccess = Color(0xFF34D399)
val RevDarkOnSuccess = Color(0xFF022C22)
val RevDarkSuccessContainer = Color(0xFF0A291E)
val RevDarkOnSuccessContainer = Color(0xFFA7F3D0)

val RevDarkWarning = Color(0xFFFBBF24)
val RevDarkWarningContainer = Color(0xFF2E1F09)
val RevDarkOnWarningContainer = Color(0xFFFEF3C7)

val RevDarkError = Color(0xFFF87171)
val RevDarkOnError = Color(0xFF450A0A)
val RevDarkErrorContainer = Color(0xFF361015)
val RevDarkOnErrorContainer = Color(0xFFFEE2E2)

val RevLightBackground = Color(0xFFF7F9FC)
val RevLightSurface = Color(0xFFF7F9FC)
val RevLightSurfaceDim = Color(0xFFD8DADD)
val RevLightSurfaceBright = Color(0xFFFFFFFF)
val RevLightSurfaceLowest = Color(0xFFFFFFFF)
val RevLightSurfaceLow = Color(0xFFF2F4F7)
val RevLightSurfaceContainer = Color(0xFFECEEF1)
val RevLightSurfaceHigh = Color(0xFFE6E8EB)
val RevLightSurfaceHighest = Color(0xFFE0E3E6)
val RevLightSurfaceVariant = Color(0xFFE1E5F2)

val RevLightOnSurface = Color(0xFF191C1E)
val RevLightOnSurfaceVariant = Color(0xFF44474F)
val RevLightOutline = Color(0xFF74777F)
val RevLightOutlineVariant = Color(0xFFC4C7D0)

val RevLightPrimary = Color(0xFF027CBB) // M3 AA fix: darkened from #0284C7 (was 4.10:1 vs white, now 4.56:1)
val RevLightOnPrimary = Color(0xFFFFFFFF)
val RevLightPrimaryContainer = Color(0xFFE0F2FE)
val RevLightOnPrimaryContainer = Color(0xFF0C4A6E)

val RevLightSecondary = Color(0xFF0C857A) // M3 AA fix: darkened from #0D9488 (was 3.74:1 vs white, now 4.51:1)
val RevLightOnSecondary = Color(0xFFFFFFFF)
val RevLightSecondaryContainer = Color(0xFFCCFBF1)
val RevLightOnSecondaryContainer = Color(0xFF134E4A)

val RevLightTertiary = Color(0xFFE11D48)
val RevLightOnTertiary = Color(0xFFFFFFFF)
val RevLightTertiaryContainer = Color(0xFFFFE4E6)
val RevLightOnTertiaryContainer = Color(0xFF881337)

// ============================================================================
// 3. Swift Original Palette (100% Pixel-Matched Dark Olive-Charcoal + AMOLED + Emerald)
// ============================================================================
val OrigSwiftBlack = Color(0xFF1A1C19)
val OrigSwiftSurface = Color(0xFF1D201C)
val OrigSwiftCard = Color(0xFF292B28)
val OrigSwiftCardHigh = Color(0xFF313430)
val OrigSwiftCardHighest = Color(0xFF3A3E38)
val OrigSwiftNavBar = Color(0xFF1A1C19)
val OrigSwiftCardSelected = Color(0xFF3C4B38)
val OrigSwiftNavOnPill = Color(0xFFC2C8BE)
val OrigSwiftActionPillDark = Color(0xFF2D392D)
val OrigSwiftActionPillAmoled = Color(0xFF213222)
val OrigSwiftScallopGreen = Color(0xFF4AAF53)
val OrigSwiftCardBorder = Color.Transparent
val OrigSwiftOutline = Color(0xFF474E45)
val OrigSwiftDivider = Color(0xFF3A3D39)
val OrigSwiftAmoledDivider = Color(0xFF242424)

val OrigSwiftGreen = Color(0xFF5EAF62)
val OrigSwiftGreenDarkContainer = Color(0xFF2D392D)
val OrigSwiftGreenPillText = Color(0xFF5EAF62)
val OrigSwiftOnGreen = Color(0xFF062E0B)
val OrigSwiftTextPrimary = Color(0xFFE6E1E5)
val OrigSwiftTextSecondary = Color(0xFFCAC4D0)

val OrigSwiftCloud = Color(0xFF01ADDB)
val OrigSwiftMessages = Color(0xFF4AAF53)
val OrigSwiftWallpaper = Color(0xFFE9AB00)
val OrigSwiftWarning = Color(0xFFF0B43B)
val OrigSwiftWarningContainer = Color(0xFF34270D)
val OrigSwiftDanger = Color(0xFFF25C54)
val OrigSwiftDangerContainer = Color(0xFF452422)
val OrigSwiftContacts = Color(0xFFF6780A)
val OrigSwiftPaths = Color(0xFFEE444D)
val OrigSwiftWifi = Color(0xFF7E54FE)
val OrigSwiftAdb = Color(0xFF2DD4BF)

val OrigSwiftLightCanvas = Color(0xFFF6F8F6)
val OrigSwiftLightSurface = Color(0xFFFFFFFF)
val OrigSwiftLightCard = Color(0xFFEDF2ED)
val OrigSwiftLightCardHigh = Color(0xFFE3EAE3)
val OrigSwiftLightCardHighest = Color(0xFFD7E0D7)
val OrigSwiftLightPrimary = Color(0xFF237A2D)
val OrigSwiftLightOnSurface = Color(0xFF101510)
val OrigSwiftLightTextSecondary = Color(0xFF535E53)
val OrigSwiftLightOutline = Color(0xFFD4DCD4)

// ============================================================================
// 4. Noir Monochromatic Palette (100% Pure Black, Silver & White)
// ============================================================================
val NoirDarkBackground = Color(0xFF050505)
val NoirDarkSurface = Color(0xFF080808)
val NoirDarkSurfaceDim = Color(0xFF000000)
val NoirDarkSurfaceBright = Color(0xFF2B2B2B)
val NoirDarkSurfaceLowest = Color(0xFF0B0B0B)
val NoirDarkSurfaceLow = Color(0xFF111111)
val NoirDarkSurfaceContainer = Color(0xFF171717)
val NoirDarkSurfaceHigh = Color(0xFF1F1F1F)
val NoirDarkSurfaceHighest = Color(0xFF2A2A2A)
val NoirDarkSurfaceVariant = Color(0xFF1C1C1C)

val NoirDarkOnSurface = Color(0xFFFAFAFA)
val NoirDarkOnSurfaceVariant = Color(0xFFA3A3A3)
val NoirDarkOutline = Color(0xFF6E6E6E)
val NoirDarkOutlineVariant = Color(0xFF2B2B2B)

val NoirDarkPrimary = Color(0xFFFFFFFF)
val NoirDarkOnPrimary = Color(0xFF0A0A0A)
val NoirDarkPrimaryContainer = Color(0xFF2D2D2D)
val NoirDarkOnPrimaryContainer = Color(0xFFF5F5F5)

val NoirDarkSecondary = Color(0xFFD4D4D4)
val NoirDarkOnSecondary = Color(0xFF121212)
val NoirDarkSecondaryContainer = Color(0xFF242424)
val NoirDarkOnSecondaryContainer = Color(0xFFE5E5E5)

val NoirDarkTertiary = Color(0xFFA3A3A3)
val NoirDarkOnTertiary = Color(0xFF121212)
val NoirDarkTertiaryContainer = Color(0xFF1E1E1E)
val NoirDarkOnTertiaryContainer = Color(0xFFD4D4D4)

val NoirLightBackground = Color(0xFFFAFAFA)
val NoirLightSurface = Color(0xFFFAFAFA)
val NoirLightSurfaceDim = Color(0xFFE4E4E4)
val NoirLightSurfaceBright = Color(0xFFFFFFFF)
val NoirLightSurfaceLowest = Color(0xFFFFFFFF)
val NoirLightSurfaceLow = Color(0xFFF3F3F3)
val NoirLightSurfaceContainer = Color(0xFFEBEBEB)
val NoirLightSurfaceHigh = Color(0xFFE2E2E2)
val NoirLightSurfaceHighest = Color(0xFFD8D8D8)
val NoirLightSurfaceVariant = Color(0xFFE6E6E6)

val NoirLightOnSurface = Color(0xFF101010)
val NoirLightOnSurfaceVariant = Color(0xFF525252)
val NoirLightOutline = Color(0xFF737373)
val NoirLightOutlineVariant = Color(0xFFD1D1D1)

val NoirLightPrimary = Color(0xFF111111)
val NoirLightOnPrimary = Color(0xFFFFFFFF)
val NoirLightPrimaryContainer = Color(0xFFE0E0E0)
val NoirLightOnPrimaryContainer = Color(0xFF111111)

val NoirLightSecondary = Color(0xFF404040)
val NoirLightOnSecondary = Color(0xFFFFFFFF)
val NoirLightSecondaryContainer = Color(0xFFE9E9E9)
val NoirLightOnSecondaryContainer = Color(0xFF1E1E1E)

val NoirLightTertiary = Color(0xFF5C5C5C)
val NoirLightOnTertiary = Color(0xFFFFFFFF)
val NoirLightTertiaryContainer = Color(0xFFDADADA)
val NoirLightOnTertiaryContainer = Color(0xFF262626)

// Legacy category accent constants preserved for compatibility
val TintApps = SwiftDarkPrimary
val TintMessages = SwiftDarkSuccess
val TintContacts = SwiftDarkSecondary
val TintPaths = SwiftDarkWarning
val TintWallpaper = SwiftDarkTertiary
val TintWifi = SwiftDarkTertiary
val TintCloud = SwiftDarkTertiary
val TintAdb = SwiftDarkWarning

@Immutable
data class VaultExtendedColors(
    val verified: Color = SwiftDarkSuccess,
    val onVerified: Color = SwiftDarkOnSuccess,
    val verifiedContainer: Color = SwiftDarkSuccessContainer,
    val onVerifiedContainer: Color = SwiftDarkOnSuccessContainer,
    val warning: Color = SwiftDarkWarning,
    val warningContainer: Color = SwiftDarkWarningContainer,
    val onWarningContainer: Color = SwiftDarkOnWarningContainer,
    val danger: Color = SwiftDarkError,
    val onDanger: Color = SwiftDarkOnError,
    val dangerContainer: Color = SwiftDarkErrorContainer,
    val onDangerContainer: Color = SwiftDarkOnErrorContainer,
    val cloudAccent: Color = SwiftDarkTertiary,
    val cloudContainer: Color = SwiftDarkTertiaryContainer,
    val onCloudContainer: Color = SwiftDarkOnTertiaryContainer,
    val rootAccent: Color = SwiftDarkWarning,
    val cardSelected: Color = SwiftDarkPrimaryContainer,
    val actionPillContainer: Color = SwiftDarkPrimaryContainer,
    val progressTrack: Color = SwiftDarkOutlineVariant,
    val scallopAccent: Color = SwiftDarkSuccess,
    val cardBorder: Color = SwiftDarkOutlineVariant,
    val subtleDivider: Color = SwiftDarkOutlineVariant,
    val tintApps: Color = SwiftDarkPrimary,
    val tintMessages: Color = SwiftDarkSuccess,
    val tintContacts: Color = SwiftDarkSecondary,
    val tintPaths: Color = SwiftDarkWarning,
    val tintWallpaper: Color = SwiftDarkTertiary,
    val tintWifi: Color = SwiftDarkTertiary,
    val tintCloud: Color = SwiftDarkTertiary,
    val tintAdb: Color = SwiftDarkWarning,
    val navBarContainer: Color = Color.Unspecified
)

val LocalVaultColors = staticCompositionLocalOf { VaultExtendedColors() }
