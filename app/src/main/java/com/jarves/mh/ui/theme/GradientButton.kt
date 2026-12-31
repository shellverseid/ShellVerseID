package com.jarves.mh.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/** Horizontal logo gradient: pink-magenta -> galaxy purple -> cyan. */
val ShellGradientBrush: Brush = Brush.horizontalGradient(
    colors = listOf(ShellPink, ShellPurple, ShellCyan),
)

/** Dark text that stays readable across the whole pink-to-cyan gradient. */
val ShellOnGradient = Color(0xFF160A24)

/**
 * Primary call-to-action button filled with the logo gradient instead of the
 * flat primary color. Same layout/content contract as Material [Button], so
 * call sites keep their size, shape and content unchanged.
 */
@Composable
fun GradientButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = RoundedCornerShape(14.dp),
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = ShellOnGradient,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        modifier = modifier.background(
            brush = if (enabled) {
                ShellGradientBrush
            } else {
                Brush.horizontalGradient(
                    listOf(
                        MaterialTheme.colorScheme.surfaceVariant,
                        MaterialTheme.colorScheme.surfaceVariant,
                    ),
                )
            },
            shape = shape,
        ),
        content = content,
    )
}
