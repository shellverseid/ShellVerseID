package com.jarves.mh.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// ShellVerseID galaxy palette, matched to the launcher logo.
val ShellPink = Color(0xFFFF2E88)
val ShellPurple = Color(0xFF8B5CF6)
val ShellCyan = Color(0xFF00E5FF)
val ShellBackground = Color(0xFF0A0614)
val ShellSurface = Color(0xFF140B26)
val ShellSurfaceVariant = Color(0xFF1E1238)
val ShellOutline = Color(0xFF3D2A6B)

// Legacy accent names kept so existing call sites pick up the new palette.
val PocketOrange = ShellPink
val PocketBlue = ShellCyan
val PocketGreen = ShellCyan
val PocketBackground = ShellBackground
val PocketSurface = ShellSurface
val PocketSurfaceVariant = ShellSurfaceVariant
val PocketOutline = ShellOutline

private val DarkColors = darkColorScheme(
    primary = ShellPink,
    onPrimary = Color(0xFF2B0016),
    primaryContainer = Color(0xFF4A0E2E),
    onPrimaryContainer = Color(0xFFFFD1E3),
    secondary = ShellCyan,
    onSecondary = Color(0xFF00222B),
    secondaryContainer = Color(0xFF3B1D6E),
    onSecondaryContainer = Color(0xFFE9D5FF),
    tertiary = ShellPurple,
    onTertiary = Color(0xFF160A33),
    background = ShellBackground,
    onBackground = Color(0xFFF3EFFF),
    surface = ShellSurface,
    onSurface = Color(0xFFF3EFFF),
    surfaceVariant = ShellSurfaceVariant,
    onSurfaceVariant = Color(0xFFC4B5E8),
    // Container tones must be defined explicitly: Material defaults are light
    // and would make bottom sheets/dialogs render white with light text.
    surfaceDim = Color(0xFF0A0614),
    surfaceBright = Color(0xFF2A1A4D),
    surfaceContainerLowest = Color(0xFF070410),
    surfaceContainerLow = Color(0xFF120826),
    surfaceContainer = Color(0xFF180D30),
    surfaceContainerHigh = Color(0xFF1E1238),
    surfaceContainerHighest = Color(0xFF26184A),
    inverseSurface = Color(0xFFF3EFFF),
    inverseOnSurface = Color(0xFF1B0F38),
    inversePrimary = Color(0xFFC2185B),
    outline = ShellOutline,
    outlineVariant = Color(0xFF2E1F52),
)

// Light mode stays in the same galaxy family, just lifted a shade, so the
// app never falls back to a white/orange look.
private val LightColors = lightColorScheme(
    primary = Color(0xFFFF5CA3),
    onPrimary = Color(0xFF2B0016),
    primaryContainer = Color(0xFF4A0E2E),
    onPrimaryContainer = Color(0xFFFFD1E3),
    secondary = ShellCyan,
    onSecondary = Color(0xFF00222B),
    secondaryContainer = Color(0xFF3B1D6E),
    onSecondaryContainer = Color(0xFFE9D5FF),
    tertiary = ShellPurple,
    onTertiary = Color(0xFF160A33),
    background = Color(0xFF120826),
    onBackground = Color(0xFFF3EFFF),
    surface = Color(0xFF1B0F38),
    onSurface = Color(0xFFF3EFFF),
    surfaceVariant = Color(0xFF26154A),
    onSurfaceVariant = Color(0xFFD6C9F5),
    surfaceDim = Color(0xFF120826),
    surfaceBright = Color(0xFF382263),
    surfaceContainerLowest = Color(0xFF0D0619),
    surfaceContainerLow = Color(0xFF180D30),
    surfaceContainer = Color(0xFF1E1238),
    surfaceContainerHigh = Color(0xFF26154A),
    surfaceContainerHighest = Color(0xFF2F1D57),
    inverseSurface = Color(0xFFF3EFFF),
    inverseOnSurface = Color(0xFF1B0F38),
    inversePrimary = Color(0xFFC2185B),
    outline = Color(0xFF4C3680),
    outlineVariant = Color(0xFF3A2766),
)

enum class AppThemeMode { SYSTEM, DARK, LIGHT }

@Composable
fun PocketTheme(themeMode: AppThemeMode = AppThemeMode.SYSTEM, content: @Composable () -> Unit) {
    val isDark = when (themeMode) {
        AppThemeMode.DARK -> true
        AppThemeMode.LIGHT -> false
        AppThemeMode.SYSTEM -> isSystemInDarkTheme()
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            // Both schemes are dark galaxy, so system bars always use light icons.
            insetsController.isAppearanceLightStatusBars = false
            insetsController.isAppearanceLightNavigationBars = false
        }
    }

    MaterialTheme(
        colorScheme = if (isDark) DarkColors else LightColors,
        content = content,
    )
}
