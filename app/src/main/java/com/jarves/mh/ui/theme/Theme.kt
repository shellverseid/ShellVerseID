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

// ShellVerseID ink palette, taken from the spiral shell logo: sumi-e ink on
// warm paper. Light is cream paper with ink text; dark is ink black with
// cream text. No pink/cyan gradients anywhere in the UI.
val ShellInk = Color(0xFF1A1712)
val ShellCream = Color(0xFFF3EEE3)
val ShellPaper = Color(0xFFF7F2E7)
val ShellInkSurface = Color(0xFF171410)
val ShellInkSurfaceVariant = Color(0xFF221E18)

// Legacy accent names kept so existing call sites pick up the ink palette.
// They are mid warm grays that stay readable on both paper and ink.
val ShellPink = Color(0xFF8A7B63)
val ShellPurple = Color(0xFF6E6252)
val ShellCyan = Color(0xFF7D7263)
val ShellBackground = Color(0xFF0D0B09)
val ShellSurface = ShellInkSurface
val ShellSurfaceVariant = ShellInkSurfaceVariant
val ShellOutline = Color(0xFF4A4338)
val PocketOrange = ShellPink
val PocketBlue = ShellCyan
val PocketGreen = ShellCyan
val PocketBackground = ShellBackground
val PocketSurface = ShellSurface
val PocketSurfaceVariant = ShellSurfaceVariant
val PocketOutline = ShellOutline

private val DarkColors = darkColorScheme(
    primary = ShellCream,
    onPrimary = ShellInk,
    primaryContainer = Color(0xFF332C22),
    onPrimaryContainer = Color(0xFFF0E7D3),
    secondary = Color(0xFFCBBFA3),
    onSecondary = Color(0xFF241E14),
    secondaryContainer = Color(0xFF2C261D),
    onSecondaryContainer = Color(0xFFE9DFC9),
    tertiary = Color(0xFFB7A888),
    onTertiary = Color(0xFF241E14),
    background = Color(0xFF0D0B09),
    onBackground = Color(0xFFF1EADA),
    surface = ShellInkSurface,
    onSurface = Color(0xFFF1EADA),
    surfaceVariant = ShellInkSurfaceVariant,
    onSurfaceVariant = Color(0xFFB9AE99),
    surfaceDim = Color(0xFF0D0B09),
    surfaceBright = Color(0xFF2E2820),
    surfaceContainerLowest = Color(0xFF0D0B09),
    surfaceContainerLow = Color(0xFF14110E),
    surfaceContainer = ShellInkSurface,
    surfaceContainerHigh = ShellInkSurfaceVariant,
    surfaceContainerHighest = Color(0xFF2E2820),
    inverseSurface = ShellCream,
    inverseOnSurface = ShellInk,
    inversePrimary = Color(0xFF5C5040),
    outline = ShellOutline,
    outlineVariant = Color(0xFF332C22),
)

private val LightColors = lightColorScheme(
    primary = ShellInk,
    onPrimary = ShellCream,
    primaryContainer = Color(0xFFE7DCC4),
    onPrimaryContainer = Color(0xFF2A2318),
    secondary = Color(0xFF5C5040),
    onSecondary = ShellCream,
    secondaryContainer = Color(0xFFEDE4D0),
    onSecondaryContainer = Color(0xFF332C22),
    tertiary = Color(0xFF6E6252),
    onTertiary = ShellCream,
    background = ShellPaper,
    onBackground = ShellInk,
    surface = Color(0xFFFCF8EF),
    onSurface = ShellInk,
    surfaceVariant = Color(0xFFF0E8D8),
    onSurfaceVariant = Color(0xFF5F5546),
    surfaceDim = Color(0xFFEDE4D0),
    surfaceBright = Color(0xFFFCF8EF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAF5EA),
    surfaceContainer = Color(0xFFFCF8EF),
    surfaceContainerHigh = Color(0xFFF3ECDC),
    surfaceContainerHighest = Color(0xFFEDE4D0),
    inverseSurface = ShellInk,
    inverseOnSurface = ShellCream,
    inversePrimary = Color(0xFFCBBFA3),
    outline = Color(0xFFA2937A),
    outlineVariant = Color(0xFFD8CCB2),
)

enum class AppThemeMode { SYSTEM, DARK, LIGHT }

@Composable
fun PocketTheme(themeMode: AppThemeMode = AppThemeMode.DARK, content: @Composable () -> Unit) {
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
            insetsController.isAppearanceLightStatusBars = !isDark
            insetsController.isAppearanceLightNavigationBars = !isDark
        }
    }

    MaterialTheme(
        colorScheme = if (isDark) DarkColors else LightColors,
        content = content,
    )
}
