package dev.draco.launcher.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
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

private val BlackScheme = darkColorScheme(
    background = Color.Black,
    surface = Color.Black,
    onBackground = Color.White,
    onSurface = Color.White,
)

private val DarkScheme = darkColorScheme(
    background = Color(0xFF121212),
    surface = Color(0xFF121212),
    onBackground = Color.White,
    onSurface = Color.White,
)

private val LightScheme = lightColorScheme(
    background = Color.White,
    surface = Color.White,
    onBackground = Color.Black,
    onSurface = Color.Black,
)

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
