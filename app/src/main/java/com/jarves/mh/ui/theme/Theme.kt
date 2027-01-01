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

// ShellVerseID calm palette: soft plum surfaces with muted pink-cyan accents,
// easy on the eyes while keeping the launcher logo identity.
val ShellPink = Color(0xFFE86AA8)
val ShellPurple = Color(0xFFB79CED)
val ShellCyan = Color(0xFF4FD2E8)
val ShellBackground = Color(0xFF000000)
val ShellSurface = Color(0xFF261D38)
val ShellSurfaceVariant = Color(0xFF2E2444)
val ShellOutline = Color(0xFF4E3E6B)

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
    primaryContainer = Color(0xFF472B4D),
    onPrimaryContainer = Color(0xFFF0D7E6),
    secondary = ShellCyan,
    onSecondary = Color(0xFF00222B),
    secondaryContainer = Color(0xFF2C3A52),
    onSecondaryContainer = Color(0xFFD7E6EC),
    tertiary = ShellPurple,
    onTertiary = Color(0xFF160A33),
    background = ShellBackground,
    onBackground = Color(0xFFECE6F2),
    surface = ShellSurface,
    onSurface = Color(0xFFECE6F2),
    surfaceVariant = ShellSurfaceVariant,
    onSurfaceVariant = Color(0xFFB7A9C6),
    // Container tones must be defined explicitly: Material defaults are light
    // and would make bottom sheets/dialogs render white with light text.
    surfaceDim = Color(0xFF000000),
    surfaceBright = Color(0xFF44365C),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF211833),
    surfaceContainer = Color(0xFF261D38),
    surfaceContainerHigh = Color(0xFF2E2444),
    surfaceContainerHighest = Color(0xFF3A2E54),
    inverseSurface = Color(0xFFECE6F2),
    inverseOnSurface = Color(0xFF241B33),
    inversePrimary = Color(0xFFC05C8E),
    outline = ShellOutline,
    outlineVariant = Color(0xFF44365C),
)

// Light mode stays in the same galaxy family, just lifted a shade, so the
// app never falls back to a white/orange look.
private val LightColors = lightColorScheme(
    primary = Color(0xFFF2A8CC),
    onPrimary = Color(0xFF2B0016),
    primaryContainer = Color(0xFF472B4D),
    onPrimaryContainer = Color(0xFFF0D7E6),
    secondary = ShellCyan,
    onSecondary = Color(0xFF00222B),
    secondaryContainer = Color(0xFF2C3A52),
    onSecondaryContainer = Color(0xFFD7E6EC),
    tertiary = ShellPurple,
    onTertiary = Color(0xFF160A33),
    background = Color(0xFF000000),
    onBackground = Color(0xFFECE6F2),
    surface = Color(0xFF2E2444),
    onSurface = Color(0xFFECE6F2),
    surfaceVariant = Color(0xFF3A2E54),
    onSurfaceVariant = Color(0xFFC9BCD8),
    surfaceDim = Color(0xFF000000),
    surfaceBright = Color(0xFF55466E),
    surfaceContainerLowest = Color(0xFF000000),
    surfaceContainerLow = Color(0xFF261D38),
    surfaceContainer = Color(0xFF2E2444),
    surfaceContainerHigh = Color(0xFF3A2E54),
    surfaceContainerHighest = Color(0xFF463861),
    inverseSurface = Color(0xFFECE6F2),
    inverseOnSurface = Color(0xFF241B33),
    inversePrimary = Color(0xFFC05C8E),
    outline = Color(0xFF65538A),
    outlineVariant = Color(0xFF4E3E6B),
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
