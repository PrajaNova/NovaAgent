package dev.draco.launcher.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import dev.draco.launcher.settings.FontScale
import dev.draco.launcher.settings.Theme

/** Teal accent for the main action (Stitch). */
val Teal = Color(0xFF1F6F78)

/**
 * Colours for the glass components (spec §6A). [card] is the dark panel, [lightCard] the light pill used for
 * the search field, chips and the typed request. [blur] is true only for GLASS.
 */
@Immutable
data class GlassTokens(
    val blur: Boolean,
    val card: Color,
    val cardBorder: Color,
    val lightCard: Color,
    val onLightCard: Color,
    val fg: Color,
    val fgMuted: Color,
    /** Fill of an icon circle sitting on a card or the backdrop. */
    val circle: Color,
    val circleBorder: Color,
    val accent: Color = Teal,
    val onAccent: Color = Color.White,
    /** Opaque colour behind the blur, close to the backdrop's average. */
    val hazeBase: Color = Color(0xFF0E1417),
)

private val GlassDark = GlassTokens(
    blur = true,
    card = Color(0xFF1E2226).copy(alpha = 0.55f),
    cardBorder = Color.White.copy(alpha = 0.15f),
    lightCard = Color.White.copy(alpha = 0.85f),
    onLightCard = Color(0xFF1B2023),
    fg = Color.White,
    fgMuted = Color.White.copy(alpha = 0.7f),
    circle = Color.White.copy(alpha = 0.10f),
    circleBorder = Color.White.copy(alpha = 0.22f),
)

private val BlackTokens = GlassTokens(
    blur = false,
    card = Color(0xFF121212),
    cardBorder = Color.White.copy(alpha = 0.10f),
    lightCard = Color(0xFF1E1E1E),
    onLightCard = Color.White,
    fg = Color.White,
    fgMuted = Color.White.copy(alpha = 0.6f),
    circle = Color(0xFF1E1E1E),
    circleBorder = Color.White.copy(alpha = 0.12f),
    hazeBase = Color.Black,
)

private val LightTokens = GlassTokens(
    blur = false,
    card = Color.White.copy(alpha = 0.72f),
    cardBorder = Color.Black.copy(alpha = 0.08f),
    lightCard = Color.White,
    onLightCard = Color(0xFF1B2023),
    fg = Color(0xFF14181B),
    fgMuted = Color(0xFF14181B).copy(alpha = 0.6f),
    circle = Color.Black.copy(alpha = 0.05f),
    circleBorder = Color.Black.copy(alpha = 0.12f),
    hazeBase = Color(0xFFDDE4E6),
)

fun glassTokens(theme: Theme): GlassTokens = when (theme) {
    Theme.GLASS -> GlassDark
    Theme.BLACK -> BlackTokens
    Theme.LIGHT -> LightTokens
}

val LocalGlass = staticCompositionLocalOf { GlassDark }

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

private val GlassScheme = flat(Color(0xFF0E1417), Color.White, dark = true)
private val BlackScheme = flat(Color.Black, Color.White, dark = true)
private val LightScheme = flat(Color.White, Color.Black, dark = false)

@Composable
fun DracoTheme(theme: Theme, fontScale: FontScale, content: @Composable () -> Unit) {
    val scheme = when (theme) {
        Theme.GLASS -> GlassScheme
        Theme.BLACK -> BlackScheme
        Theme.LIGHT -> LightScheme
    }
    val density = LocalDensity.current
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale * fontScale.factor),
        LocalGlass provides glassTokens(theme),
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
