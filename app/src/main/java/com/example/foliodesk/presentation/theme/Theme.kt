package com.example.foliodesk.presentation.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.example.foliodesk.core.shared.domain.model.AppThemeMode

@Immutable
data class FolioExtendedColors(
    val accentCopper: Color,
    val accentCopperContainer: Color,
    val onAccentCopperContainer: Color,
    val success: Color,
    val successContainer: Color,
    val notice: Color,
    val noticeContainer: Color,
    val subtleBorder: Color,
    val heroScrimStart: Color,
    val heroScrimEnd: Color,
    val heroContent: Color,
    val heroSubtleContent: Color
)

private val LightExtendedColors = FolioExtendedColors(
    accentCopper = FolioPalette.TerracottaCopper,
    accentCopperContainer = FolioPalette.CopperContainerLight,
    onAccentCopperContainer = FolioPalette.OnCopperContainerLight,
    success = FolioPalette.ArchiveGreenLight,
    successContainer = FolioPalette.ArchiveGreenContainerLight,
    notice = FolioPalette.AmberNoticeLight,
    noticeContainer = FolioPalette.AmberNoticeContainerLight,
    subtleBorder = FolioPalette.SubtleHairline,
    heroScrimStart = Color(0xE60E1B2A),
    heroScrimEnd = Color(0xBF16263A),
    heroContent = Color(0xFFFAF8F4),
    heroSubtleContent = Color(0xFFD5DDE6)
)

private val DarkExtendedColors = FolioExtendedColors(
    accentCopper = FolioPalette.SoftCopperDark,
    accentCopperContainer = FolioPalette.CopperContainerDark,
    onAccentCopperContainer = Color(0xFFFFD8C8),
    success = FolioPalette.ArchiveGreenDark,
    successContainer = FolioPalette.ArchiveGreenContainerDark,
    notice = FolioPalette.AmberNoticeDark,
    noticeContainer = FolioPalette.AmberNoticeContainerDark,
    subtleBorder = FolioPalette.DarkSubtleBorder,
    heroScrimStart = Color(0xEB0A111A),
    heroScrimEnd = Color(0xCC131F2E),
    heroContent = Color(0xFFF2EEE6),
    heroSubtleContent = Color(0xFFB7C2CE)
)

val LocalFolioExtendedColors = staticCompositionLocalOf { LightExtendedColors }

private val FolioLightColorScheme = lightColorScheme(
    primary = FolioPalette.MidnightInk,
    onPrimary = FolioPalette.AlabasterCanvas,
    primaryContainer = FolioPalette.DeepSlateNavy,
    onPrimaryContainer = FolioPalette.AlabasterCanvas,
    secondary = FolioPalette.SlateTeal,
    onSecondary = Color.White,
    secondaryContainer = FolioPalette.TealContainerLight,
    onSecondaryContainer = FolioPalette.OnTealContainerLight,
    tertiary = FolioPalette.TerracottaCopper,
    onTertiary = Color.White,
    tertiaryContainer = FolioPalette.CopperContainerLight,
    onTertiaryContainer = FolioPalette.OnCopperContainerLight,
    background = FolioPalette.AlabasterCanvas,
    onBackground = FolioPalette.MidnightInk,
    surface = FolioPalette.WarmPaper,
    onSurface = FolioPalette.MidnightInk,
    surfaceVariant = FolioPalette.LinenSurface,
    onSurfaceVariant = FolioPalette.MutedInk,
    surfaceContainerLowest = FolioPalette.WarmPaper,
    surfaceContainerLow = FolioPalette.AlabasterCanvas,
    surfaceContainer = FolioPalette.LinenSurface,
    surfaceContainerHigh = FolioPalette.ParchmentContainer,
    surfaceContainerHighest = FolioPalette.SandstoneOutline,
    outline = FolioPalette.SandstoneOutline,
    outlineVariant = FolioPalette.SubtleHairline,
    error = FolioPalette.CrimsonErrorLight,
    onError = Color.White,
    errorContainer = FolioPalette.CrimsonErrorContainerLight,
    onErrorContainer = FolioPalette.CrimsonErrorLight
)

private val FolioDarkColorScheme = darkColorScheme(
    primary = FolioPalette.WarmIvoryText,
    onPrimary = FolioPalette.ObsidianInk,
    primaryContainer = FolioPalette.ElevatedNavy,
    onPrimaryContainer = FolioPalette.WarmIvoryText,
    secondary = FolioPalette.SoftTealDark,
    onSecondary = FolioPalette.ObsidianInk,
    secondaryContainer = FolioPalette.TealContainerDark,
    onSecondaryContainer = FolioPalette.SoftTealDark,
    tertiary = FolioPalette.SoftCopperDark,
    onTertiary = FolioPalette.ObsidianInk,
    tertiaryContainer = FolioPalette.CopperContainerDark,
    onTertiaryContainer = Color(0xFFFFD8C8),
    background = FolioPalette.ObsidianInk,
    onBackground = FolioPalette.WarmIvoryText,
    surface = FolioPalette.DarkDeck,
    onSurface = FolioPalette.WarmIvoryText,
    surfaceVariant = FolioPalette.DarkCard,
    onSurfaceVariant = FolioPalette.SoftLinenText,
    surfaceContainerLowest = FolioPalette.ObsidianInk,
    surfaceContainerLow = FolioPalette.DarkDeck,
    surfaceContainer = FolioPalette.DarkCard,
    surfaceContainerHigh = FolioPalette.DarkElevated,
    surfaceContainerHighest = FolioPalette.DarkOutline,
    outline = FolioPalette.DarkOutline,
    outlineVariant = FolioPalette.DarkSubtleBorder,
    error = FolioPalette.CrimsonErrorDark,
    onError = FolioPalette.ObsidianInk,
    errorContainer = FolioPalette.CrimsonErrorContainerDark,
    onErrorContainer = FolioPalette.CrimsonErrorDark
)

@Composable
fun FolioDeskTheme(
    themeMode: AppThemeMode = AppThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val isDark = when (themeMode) {
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
        AppThemeMode.LIGHT -> false
        AppThemeMode.DARK -> true
    }

    val colorScheme = if (isDark) FolioDarkColorScheme else FolioLightColorScheme
    val extendedColors = if (isDark) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalFolioExtendedColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = FolioDeskTypography,
            shapes = FolioDeskShapes,
            content = content
        )
    }
}

object FolioTheme {
    val extended: FolioExtendedColors
        @Composable get() = LocalFolioExtendedColors.current
}
