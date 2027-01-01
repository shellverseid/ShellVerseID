package com.jarves.mh.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlin.random.Random

private data class Star(val x: Float, val y: Float, val radius: Float, val alpha: Float)

/** True when the dim galaxy backdrop is on; screens read it to go transparent. */
val LocalGalaxyBackground = compositionLocalOf { true }

/** Scaffold/top-bar container: transparent over galaxy, plain background when off. */
@Composable
fun galaxyScaffoldColor(): Color =
    if (LocalGalaxyBackground.current) Color.Transparent else MaterialTheme.colorScheme.background

/** Bottom-bar container: translucent surface over galaxy, plain surface when off. */
@Composable
fun galaxyBarColor(): Color =
    if (LocalGalaxyBackground.current) MaterialTheme.colorScheme.surface.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.surface

/**
 * Dim galaxy backdrop for the chat screen: pink/cyan nebula glows plus a fixed field
 * of small stars, drawn on Canvas so it costs no APK size. Alphas stay low
 * enough that message text keeps its contrast.
 */
@Composable
fun GalaxyBackground(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val background = MaterialTheme.colorScheme.background
    if (!enabled) {
        Box(modifier.background(background)) {
            CompositionLocalProvider(LocalGalaxyBackground provides enabled) { content() }
        }
        return
    }
    val stars = remember {
        val random = Random(20270101)
        List(110) {
            Star(
                x = random.nextFloat(),
                y = random.nextFloat(),
                radius = 0.8f + random.nextFloat() * 1.7f,
                alpha = 0.10f + random.nextFloat() * 0.38f,
            )
        }
    }
    Box(modifier.background(background)) {
        Canvas(Modifier.fillMaxSize()) {
            // Nebula glows: magenta top-right, cyan bottom-left, purple centre.
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(ShellPink.copy(alpha = 0.12f), Color.Transparent),
                    center = Offset(size.width * 0.88f, size.height * 0.06f),
                    radius = size.maxDimension * 0.55f,
                ),
            )
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(ShellCyan.copy(alpha = 0.08f), Color.Transparent),
                    center = Offset(size.width * 0.08f, size.height * 0.94f),
                    radius = size.maxDimension * 0.50f,
                ),
            )
            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(ShellPurple.copy(alpha = 0.08f), Color.Transparent),
                    center = Offset(size.width * 0.45f, size.height * 0.45f),
                    radius = size.maxDimension * 0.60f,
                ),
            )
            for (star in stars) {
                drawCircle(
                    color = Color.White.copy(alpha = star.alpha),
                    radius = star.radius,
                    center = Offset(star.x * size.width, star.y * size.height),
                )
            }
        }
        CompositionLocalProvider(LocalGalaxyBackground provides enabled) { content() }
    }
}
