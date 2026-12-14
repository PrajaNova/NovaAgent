package dev.draco.launcher.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.draco.launcher.settings.FontScale
import dev.draco.launcher.settings.Theme

/** Every surface role is the background, so menus and containers never turn grey or tinted. */
private fun flat(bg: Color, fg: Color, dark: Boolean): ColorScheme {
    val muted = fg.copy(alpha = 0.6f)
    return if (dark) {
        darkColorScheme(
            primary = fg, onPrimary = bg,
            background = bg, onBackground = fg,
            surface = bg, onSurface = fg,
            surfaceVariant = bg, onSurfaceVariant = muted,
            surfaceTint = bg,
            surfaceBright = bg, surfaceDim = bg,
            surfaceContainerLowest = bg, surfaceContainerLow = bg, surfaceContainer = bg,
            surfaceContainerHigh = bg, surfaceContainerHighest = bg,
            outline = fg.copy(alpha = 0.3f), outlineVariant = fg.copy(alpha = 0.15f),
        )
    } else {
        lightColorScheme(
            primary = fg, onPrimary = bg,
            background = bg, onBackground = fg,
            surface = bg, onSurface = fg,
            surfaceVariant = bg, onSurfaceVariant = muted,
            surfaceTint = bg,
            surfaceBright = bg, surfaceDim = bg,
            surfaceContainerLowest = bg, surfaceContainerLow = bg, surfaceContainer = bg,
            surfaceContainerHigh = bg, surfaceContainerHighest = bg,
            outline = fg.copy(alpha = 0.3f), outlineVariant = fg.copy(alpha = 0.15f),
        )
    }
}

private val BlackScheme = flat(Color.Black, Color.White, dark = true)
private val DarkScheme = flat(Color(0xFF121212), Color.White, dark = true)
private val LightScheme = flat(Color.White, Color.Black, dark = false)

@Composable
fun DracoTheme(theme: Theme, fontScale: FontScale, content: @Composable () -> Unit) {
    val scheme = when (theme) {
        Theme.BLACK -> BlackScheme
        Theme.DARK -> DarkScheme
        Theme.LIGHT -> LightScheme
    }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale * fontScale.factor),
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
