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

/** Horizontal muted gradient: dusty rose -> soft purple -> soft cyan. */
val ShellGradientBrush: Brush = Brush.horizontalGradient(
    colors = listOf(Color(0xFFD94F96), Color(0xFF9B6FE0), Color(0xFF2FB9D4)),
)

/** Soft light text that stays readable across the muted gradient. */
val ShellOnGradient = Color(0xFFF7F0F7)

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
