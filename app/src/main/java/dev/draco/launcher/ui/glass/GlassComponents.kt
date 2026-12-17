package dev.draco.launcher.ui.glass

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppIconLoader
import dev.draco.launcher.ui.theme.LocalGlass

val CardCorner = 24.dp
val PillHeight = 40.dp
val CardShape = RoundedCornerShape(CardCorner)

/** Where app icons come from; null draws letters only (previews, tests). */
val LocalAppIconLoader = staticCompositionLocalOf<AppIconLoader?> { null }

/**
 * Glass background for [shape]: in GLASS a Haze blur of the backdrop tinted with [fill]; otherwise a solid
 * [fill]. Always a 1 dp border.
 */
@Composable
fun Modifier.glass(shape: Shape, fill: Color, border: Color, blur: Boolean = true): Modifier {
    val g = LocalGlass.current
    val haze = LocalHazeState.current
    val bg = if (blur && g.blur && haze != null) {
        Modifier.clip(shape).hazeEffect(
            state = haze,
            style = HazeStyle(backgroundColor = g.hazeBase, tint = HazeTint(fill), blurRadius = 28.dp, noiseFactor = 0.05f),
        )
    } else {
        Modifier.clip(shape).background(fill)
    }
    return this.then(bg).border(1.dp, border, shape)
}

/** A dark frosted panel (24 dp corners). [light] gives the light card used for the typed request. */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    light: Boolean = false,
    shape: Shape = CardShape,
    content: @Composable BoxScope.() -> Unit,
) {
    val g = LocalGlass.current
    Box(
        modifier.glass(shape, if (light) g.lightCard else g.card, g.cardBorder, blur = !light),
        content = content,
    )
}

enum class PillStyle { Glass, Light, Accent, Outline }

/**
 * A 40 dp pill. [PillStyle.Glass] is the frosted bar, [PillStyle.Light] the search field,
 * [PillStyle.Accent] the teal main action and [PillStyle.Outline] the secondary one.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun GlassPill(
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Glass,
    onClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 16.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val g = LocalGlass.current
    val shape = RoundedCornerShape(50)
    val base = when (style) {
        PillStyle.Glass -> modifier.glass(shape, g.card, g.cardBorder)
        PillStyle.Light -> modifier.glass(shape, g.lightCard, g.cardBorder, blur = false)
        PillStyle.Accent -> modifier.clip(shape).background(g.accent)
        PillStyle.Outline -> modifier.clip(shape).border(1.dp, g.fg.copy(alpha = 0.35f), shape)
    }
    val click = if (onClick != null || onLongClick != null) {
        Modifier.combinedClickable(role = Role.Button, onClick = onClick ?: {}, onLongClick = onLongClick)
    } else Modifier
    Row(
        base.then(click).height(PillHeight).padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** A teal or outlined action pill with a label. */
@Composable
fun PillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, primary: Boolean = true) {
    val g = LocalGlass.current
    GlassPill(modifier, if (primary) PillStyle.Accent else PillStyle.Outline, onClick) {
        Text(text, color = if (primary) g.onAccent else g.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

/** A filter chip: teal when selected, light otherwise. */
@Composable
fun GlassChip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .clip(shape)
            .background(if (selected) g.accent else g.lightCard)
            .border(1.dp, g.cardBorder, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .height(32.dp)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) g.onAccent else g.onLightCard,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

/**
 * A round glass icon button with a label below. [tag] ("work", "hidden") shows as a small badge.
 * Circles are not blurred themselves: they sit on a blurred card or straight on the backdrop.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun IconCircle(
    label: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    tag: String? = null,
    size: Dp = 52.dp,
    accent: Boolean = false,
    icon: @Composable () -> Unit,
) {
    val g = LocalGlass.current
    Column(
        modifier
            .widthIn(max = 76.dp)
            .clip(RoundedCornerShape(16.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(size)) {
            Box(
                Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(if (accent) g.accent else g.circle)
                    .border(1.dp, g.circleBorder, CircleShape),
                contentAlignment = Alignment.Center,
                content = { icon() },
            )
            if (tag != null) Tag(tag, Modifier.align(Alignment.BottomEnd).padding(bottom = 0.dp))
        }
        Text(
            label,
            color = g.fg,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp, end = 2.dp),
        )
    }
}

/** A tiny monospace badge, e.g. "work" or "hidden". */
@Composable
fun Tag(text: String, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    Text(
        text,
        color = g.onAccent,
        fontSize = 9.sp,
        fontFamily = FontFamily.Monospace,
        lineHeight = 10.sp,
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(g.accent)
            .border(1.dp, g.cardBorder, RoundedCornerShape(50))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

/** The app's themed icon tinted with the theme colour, or its first letter. */
@Composable
fun AppIcon(app: AppEntry, size: Dp = 30.dp) {
    val g = LocalGlass.current
    val loader = LocalAppIconLoader.current
    val generation by (loader?.generation ?: NoGeneration).collectAsState()
    val icon by produceState(loader?.peek(app), app.id, loader, generation) {
        if (loader != null) value = loader.icon(app)
    }
    val bmp = icon
    if (bmp != null) {
        Image(bmp, contentDescription = null, colorFilter = ColorFilter.tint(g.fg), modifier = Modifier.size(size))
    } else {
        Text(
            app.label.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
            color = g.fg,
            fontSize = 18.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}

private val NoGeneration = kotlinx.coroutines.flow.MutableStateFlow(0)

/** IconCircle for an app, with the work tag. */
@Composable
fun AppTile(
    app: AppEntry,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    hidden: Boolean = false,
) {
    IconCircle(
        label = app.label,
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier,
        tag = when {
            hidden -> "hidden"
            app.isWork -> "work"
            else -> null
        },
        icon = { AppIcon(app) },
    )
}

/** Line icons for the bar and search pill (Material paths, Apache 2.0). */
object GlassIcons {
    val Search: ImageVector = icon(
        "M15.5,14h-0.79l-0.28,-0.27C15.41,12.59 16,11.11 16,9.5 16,5.91 13.09,3 9.5,3S3,5.91 3,9.5 5.91,16 9.5,16" +
            "c1.61,0 3.09,-0.59 4.23,-1.57l0.27,0.28v0.79l5,4.99L20.49,19l-4.99,-5zM9.5,14C7.01,14 5,11.99 5,9.5" +
            "S7.01,5 9.5,5 14,7.01 14,9.5 11.99,14 9.5,14z",
    )
    val Mic: ImageVector = icon(
        "M12,14c1.66,0 2.99,-1.34 2.99,-3L15,5c0,-1.66 -1.34,-3 -3,-3S9,3.34 9,5v6c0,1.66 1.34,3 3,3zM17.3,11" +
            "c0,3 -2.54,5.1 -5.3,5.1S6.7,14 6.7,11L5,11c0,3.41 2.72,6.23 6,6.72L11,21h2v-3.28c3.28,-0.48 6,-3.3 6,-6.72h-1.7z",
    )
    val Spark: ImageVector = icon(
        "M10,3 L11.9,8.6 L17.5,10.5 L11.9,12.4 L10,18 L8.1,12.4 L2.5,10.5 L8.1,8.6 Z" +
            "M18,13 L18.9,15.1 L21,16 L18.9,16.9 L18,19 L17.1,16.9 L15,16 L17.1,15.1 Z" +
            "M17.5,2.5 L18.2,4.3 L20,5 L18.2,5.7 L17.5,7.5 L16.8,5.7 L15,5 L16.8,4.3 Z",
    )
    val Check: ImageVector = icon(
        "M9,16.17 L4.83,12 L3.41,13.41 L9,19 L21,7 L19.59,5.59 Z",
    )
    val Plus: ImageVector = icon("M19,13 L13,13 L13,19 L11,19 L11,13 L5,13 L5,11 L11,11 L11,5 L13,5 L13,11 L19,11 Z")
    val Close: ImageVector = icon(
        "M19,6.41 L17.59,5 L12,10.59 L6.41,5 L5,6.41 L10.59,12 L5,17.59 L6.41,19 L12,13.41 L17.59,19 L19,17.59 L13.41,12 Z",
    )

    private fun icon(path: String): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.White))
            .build()
}
