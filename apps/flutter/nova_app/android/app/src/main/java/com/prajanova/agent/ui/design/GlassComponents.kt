package com.prajanova.agent.ui.design

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val CardCorner = 24.dp
val PillHeight = 40.dp
val CardShape = RoundedCornerShape(CardCorner)

/** Solid [fill] background with a 1 dp border for [shape]. */
fun Modifier.glass(shape: Shape, fill: Color, border: Color): Modifier =
    this.clip(shape).background(fill).border(1.dp, border, shape)

/** A dark panel (24 dp corners). [light] gives the light card used for the typed request. */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    light: Boolean = false,
    shape: Shape = CardShape,
    content: @Composable BoxScope.() -> Unit,
) {
    val g = LocalGlass.current
    Box(
        modifier.glass(shape, if (light) g.lightCard else g.card, g.cardBorder),
        content = content,
    )
}

enum class PillStyle { Glass, Light, Accent, Outline }

/**
 * A 40 dp pill. [PillStyle.Glass] is the dark bar, [PillStyle.Light] the light pill,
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
        PillStyle.Light -> modifier.glass(shape, g.lightCard, g.cardBorder)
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

/** Line icons for the UI. */
object GlassIcons {
    val Menu: ImageVector = strokeIcon("M4,6 H20 M4,12 H20 M4,18 H20")
    val ChevronDown: ImageVector = strokeIcon("M6,9 L12,15 L18,9")
    val Download: ImageVector = strokeIcon(
        "M12,4 V15 M7,10 L12,15 L17,10 M4,16 V19 A2,2 0 0,0 6,21 H18 A2,2 0 0,0 20,19 V16",
    )
    val Tune: ImageVector = strokeIcon(
        "M4,6 H12 M16,4 V8 M16,6 H20 M4,12 H8 M8,10 V14 M12,12 H20 M4,18 H10 M14,16 V20 M14,18 H20",
    )
    val Shelves: ImageVector = strokeIcon(
        "M4,3 V21 M20,3 V21 M4,10 H20 M4,18 H20 M7,10 V5 H11 V10 M13,18 V13 H17 V18",
    )
    val SupportAgent: ImageVector = strokeIcon(
        "M4,12 A8,8 0 0,1 20,12 " +
            "M3,12 H5.5 V17 H3 A1,1 0 0,1 2,16 V13 A1,1 0 0,1 3,12 Z " +
            "M18.5,12 H21 A1,1 0 0,1 22,13 V16 A1,1 0 0,1 21,17 H18.5 Z " +
            "M20,17 V18.5 A2.5,2.5 0 0,1 17.5,21 H12 " +
            "M16,13 A4,4 0 1,1 8,13 A4,4 0 1,1 16,13 " +
            "M10.5,12.5 V12.7 M13.5,12.5 V12.7",
    )
    val Schedule: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M12,7 V12 L15.5,14.5",
    )
    val FilterList: ImageVector = strokeIcon("M3,6 H21 M6,12 H18 M10,18 H14")
    val Settings: ImageVector = strokeIcon(
        "M10.5,2.5 H13.5 L14.0,5.1 L15.9,5.9 L17.6,4.3 L19.7,6.4 L18.1,8.1 L18.9,10.0 " +
            "L21.5,10.5 V13.5 L18.9,14.0 L18.1,15.9 L19.7,17.6 L17.6,19.7 L15.9,18.1 L14.0,18.9 " +
            "L13.5,21.5 H10.5 L10.0,18.9 L8.1,18.1 L6.4,19.7 L4.3,17.6 L5.9,15.9 L5.1,14.0 " +
            "L2.5,13.5 V10.5 L5.1,10.0 L5.9,8.1 L4.3,6.4 L6.4,4.3 L8.1,5.9 L10.0,5.1 Z " +
            "M15,12 A3,3 0 1,1 9,12 A3,3 0 1,1 15,12",
    )
    val ChatBubble: ImageVector = strokeIcon(
        "M6,4 H19 A2,2 0 0,1 21,6 V16 A2,2 0 0,1 19,18 H8 L4,21 V6 A2,2 0 0,1 6,4 Z",
    )
    val Mic: ImageVector = strokeIcon(
        "M9,5 A3,3 0 0,1 15,5 V12 A3,3 0 0,1 9,12 Z M19,10 V12 A7,7 0 0,1 5,12 V10 M12,19 V22 M8,22 H16",
    )
    val Waveform: ImageVector = strokeIcon("M4,10 V14 M8,6 V18 M12,3 V21 M16,6 V18 M20,10 V14")
    val Spark: ImageVector = icon(
        "M10,3 L11.9,8.6 L17.5,10.5 L11.9,12.4 L10,18 L8.1,12.4 L2.5,10.5 L8.1,8.6 Z" +
            "M18,13 L18.9,15.1 L21,16 L18.9,16.9 L18,19 L17.1,16.9 L15,16 L17.1,15.1 Z" +
            "M17.5,2.5 L18.2,4.3 L20,5 L18.2,5.7 L17.5,7.5 L16.8,5.7 L15,5 L16.8,4.3 Z",
    )
    val Check: ImageVector = icon(
        "M9,16.17 L4.83,12 L3.41,13.41 L9,19 L21,7 L19.59,5.59 Z",
    )
    val Plus: ImageVector = strokeIcon("M12,5 V19 M5,12 H19")
    val ArrowUp: ImageVector = strokeIcon("M12,19 V5 M6,11 L12,5 L18,11")
    val Widgets: ImageVector = strokeIcon(
        "M4,4 H10 V10 H4 Z M4,14 H10 V20 H4 Z M14,14 H20 V20 H14 Z M17,2.75 L21.25,7 L17,11.25 L12.75,7 Z",
    )
    val Image: ImageVector = strokeIcon(
        "M5,3 H19 A2,2 0 0,1 21,5 V19 A2,2 0 0,1 19,21 H5 A2,2 0 0,1 3,19 V5 A2,2 0 0,1 5,3 Z " +
            "M7,8.5 A1.5,1.5 0 1,1 10,8.5 A1.5,1.5 0 1,1 7,8.5 Z M21,16 L15.5,10.5 L6,21",
    )
    val Search: ImageVector = strokeIcon("M18,11 A7,7 0 1,1 4,11 A7,7 0 1,1 18,11 Z M16,16 L20.5,20.5")
    val ExpandMore: ImageVector = strokeIcon("M6,9 L12,15 L18,9")
    val ExpandLess: ImageVector = strokeIcon("M6,15 L12,9 L18,15")
    val Key: ImageVector = strokeIcon("M12,12 A4,4 0 1,1 4,12 A4,4 0 1,1 12,12 Z M12,12 L21,12 M17,12 L17,15 M20,12 L20,14.5")
    val Calendar: ImageVector = strokeIcon(
        "M5,5 H19 A2,2 0 0,1 21,7 V19 A2,2 0 0,1 19,21 H5 A2,2 0 0,1 3,19 V7 A2,2 0 0,1 5,5 Z " +
            "M8,3 V7 M16,3 V7 M3,10 H21",
    )
    val Close: ImageVector = icon(
        "M19,6.41 L17.59,5 L12,10.59 L6.41,5 L5,6.41 L10.59,12 L5,17.59 L6.41,19 L12,13.41 L17.59,19 L19,17.59 L13.41,12 Z",
    )
    val EditSquare: ImageVector = strokeIcon(
        "M11,4 H5 A2,2 0 0,0 3,6 V19 A2,2 0 0,0 5,21 H18 A2,2 0 0,0 20,19 V13 " +
            "M18.5,2.5 A2.12,2.12 0 0,1 21.5,5.5 L12,15 L8,16 L9,12 Z",
    )
    val MoreVert: ImageVector = icon(
        "M10.5,6 A1.5,1.5 0 1,0 13.5,6 A1.5,1.5 0 1,0 10.5,6 Z " +
            "M10.5,12 A1.5,1.5 0 1,0 13.5,12 A1.5,1.5 0 1,0 10.5,12 Z " +
            "M10.5,18 A1.5,1.5 0 1,0 13.5,18 A1.5,1.5 0 1,0 10.5,18 Z",
    )
    val MoreHoriz: ImageVector = icon(
        "M4.5,12 A1.5,1.5 0 1,0 7.5,12 A1.5,1.5 0 1,0 4.5,12 Z " +
            "M10.5,12 A1.5,1.5 0 1,0 13.5,12 A1.5,1.5 0 1,0 10.5,12 Z " +
            "M16.5,12 A1.5,1.5 0 1,0 19.5,12 A1.5,1.5 0 1,0 16.5,12 Z",
    )
    val ThumbUp: ImageVector = strokeIcon(
        "M7,22 H4 A2,2 0 0,1 2,20 V13 A2,2 0 0,1 4,11 H7 " +
            "M14,9 V5 A3,3 0 0,0 11,2 L7,11 V22 H18.28 A2,2 0 0,0 20.28,20.3 L21.6,11.3 A2,2 0 0,0 19.6,9 Z",
    )
    val ThumbDown: ImageVector = strokeIcon(
        "M7,2 H4 A2,2 0 0,0 2,4 V11 A2,2 0 0,0 4,13 H7 " +
            "M14,15 V19 A3,3 0 0,1 11,22 L7,13 V2 H18.28 A2,2 0 0,1 20.28,3.7 L21.6,12.7 A2,2 0 0,1 19.6,15 Z",
    )
    val Refresh: ImageVector = strokeIcon(
        "M20,12 A8,8 0 1,1 17.66,6.34 L19.5,8.5 M19.5,4 V8.5 H15",
    )
    val Save: ImageVector = strokeIcon(
        "M17,3 H5 A2,2 0 0,0 3,5 V19 A2,2 0 0,0 5,21 H19 A2,2 0 0,0 21,19 V7 Z " +
            "M17,21 V13 H7 V21 M7,3 V8 H15 V3",
    )
    val Share: ImageVector = strokeIcon(
        "M9,12 A3,3 0 1,1 3,12 A3,3 0 1,1 9,12 " +
            "M21,5 A3,3 0 1,1 15,5 A3,3 0 1,1 21,5 " +
            "M21,19 A3,3 0 1,1 15,19 A3,3 0 1,1 21,19 " +
            "M8.6,10.5 L15.4,6.5 M8.6,13.5 L15.4,17.5",
    )
    val Copy: ImageVector = strokeIcon(
        "M6,15 A2,2 0 0,1 4,13 V6 A2,2 0 0,1 6,4 H13 A2,2 0 0,1 15,6 " +
            "M11,9 H18 A2,2 0 0,1 20,11 V18 A2,2 0 0,1 18,20 H11 A2,2 0 0,1 9,18 V11 A2,2 0 0,1 11,9 Z",
    )
    val VolumeUp: ImageVector = strokeIcon(
        "M11,5 L6,9 H3 A1,1 0 0,0 2,10 V14 A1,1 0 0,0 3,15 H6 L11,19 Z " +
            "M15.5,8.5 A5,5 0 0,1 15.5,15.5 M18.5,5.5 A9,9 0 0,1 18.5,18.5",
    )
    val Stop: ImageVector = strokeIcon(
        "M8,6 H16 A2,2 0 0,1 18,8 V16 A2,2 0 0,1 16,18 H8 A2,2 0 0,1 6,16 V8 A2,2 0 0,1 8,6 Z",
    )
    val PhotoLibrary: ImageVector = strokeIcon(
        "M9,3 H19 A2,2 0 0,1 21,5 V15 A2,2 0 0,1 19,17 H9 A2,2 0 0,1 7,15 V5 A2,2 0 0,1 9,3 Z " +
            "M10.5,7.5 A1,1 0 1,1 12.5,7.5 A1,1 0 1,1 10.5,7.5 Z " +
            "M21,13.5 L16.5,9 L9.5,17 M3,7 V19 A2,2 0 0,0 5,21 H17",
    )
    val PhotoCamera: ImageVector = strokeIcon(
        "M4,7 H7.5 L9,4.5 H15 L16.5,7 H20 A2,2 0 0,1 22,9 V18 A2,2 0 0,1 20,20 H4 A2,2 0 0,1 2,18 V9 A2,2 0 0,1 4,7 Z " +
            "M15.5,13.5 A3.5,3.5 0 1,1 8.5,13.5 A3.5,3.5 0 1,1 15.5,13.5 Z",
    )
    val Folder: ImageVector = strokeIcon(
        "M4,5 H9.5 L11.5,7.5 H20 A2,2 0 0,1 22,9.5 V18 A2,2 0 0,1 20,20 H4 A2,2 0 0,1 2,18 V7 A2,2 0 0,1 4,5 Z",
    )
    val DocumentScanner: ImageVector = strokeIcon(
        "M3,7 V5 A2,2 0 0,1 5,3 H7 M17,3 H19 A2,2 0 0,1 21,5 V7 " +
            "M21,17 V19 A2,2 0 0,1 19,21 H17 M7,21 H5 A2,2 0 0,1 3,19 V17 " +
            "M8,7 H16 A1,1 0 0,1 17,8 V16 A1,1 0 0,1 16,17 H8 A1,1 0 0,1 7,16 V8 A1,1 0 0,1 8,7 Z " +
            "M9.5,10.5 H14.5 M9.5,13.5 H14.5",
    )
    val Movie: ImageVector = strokeIcon(
        "M5,4 H19 A2,2 0 0,1 21,6 V18 A2,2 0 0,1 19,20 H5 A2,2 0 0,1 3,18 V6 A2,2 0 0,1 5,4 Z " +
            "M3,9 H21 M7,4 L9,9 M12,4 L14,9 M17,4 L19,9",
    )
    val MusicNote: ImageVector = strokeIcon(
        "M12,17 A3,3 0 1,1 6,17 A3,3 0 1,1 12,17 V4 H17 V7.5 H12",
    )
    val NoteAdd: ImageVector = strokeIcon(
        "M6,3 H14 L19,8 V19 A2,2 0 0,1 17,21 H6 A2,2 0 0,1 4,19 V5 A2,2 0 0,1 6,3 Z " +
            "M14,3 V8 H19 M11.5,11.5 V16.5 M9,14 H14",
    )
    val TravelExplore: ImageVector = strokeIcon(
        "M11,19 A8,8 0 1,1 19,11 M3,11 H19 " +
            "M11,3 A3.5,8 0 0,0 11,19 M11,3 A3.5,8 0 0,1 14.5,11 " +
            "M19.5,16.5 A3,3 0 1,1 13.5,16.5 A3,3 0 1,1 19.5,16.5 Z M18.6,18.6 L21,21",
    )
    val WaterDrop: ImageVector = strokeIcon(
        "M12,3 C12,3 6,10.2 6,14.5 A6,6 0 1,0 18,14.5 C18,10.2 12,3 12,3 Z",
    )
    val CheckCircle: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M8.5,12.5 L11,15 L15.5,9.5",
    )
    val Error: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M12,7.5 V12.5 M12,16.2 V16.4",
    )
    val PartlyCloudyDay: ImageVector = strokeIcon(
        "M6.5,19 H17 A3,3 0 0,0 17,13 H16.5 A4.5,4.5 0 0,0 8,11.5 A4,4 0 0,0 6.5,19 Z " +
            "M13.2,8.8 A3,3 0 0,1 18.8,11.2 M16,4.5 V5.5 M20.5,6 L19.7,6.8 M21.5,10 H20.5",
    )
    val Landscape: ImageVector = strokeIcon(
        "M2.5,18 L8,10 L11.5,14.5 L15.5,7 L21.5,18 Z",
    )
    val Rainy: ImageVector = strokeIcon(
        "M6.5,14.5 H17 A3,3 0 0,0 17,8.5 H16.5 A4.5,4.5 0 0,0 8,7.5 A3.8,3.8 0 0,0 6.5,14.5 Z " +
            "M8.5,17.5 L7.5,20.5 M12.5,17.5 L11.5,20.5 M16.5,17.5 L15.5,20.5",
    )
    val LocalCafe: ImageVector = strokeIcon(
        "M5,5 H15 V12 A5,5 0 0,1 5,12 Z M15,6 H17.5 A2.5,2.5 0 0,1 17.5,11 H15 M4,20 H18",
    )
    val Headphones: ImageVector = strokeIcon(
        "M4,15 V12 A8,8 0 0,1 20,12 V15 " +
            "M4,13 H6.5 A1.5,1.5 0 0,1 8,14.5 V18.5 A1.5,1.5 0 0,1 6.5,20 H5.5 A1.5,1.5 0 0,1 4,18.5 Z " +
            "M20,13 H17.5 A1.5,1.5 0 0,0 16,14.5 V18.5 A1.5,1.5 0 0,0 17.5,20 H18.5 A1.5,1.5 0 0,0 20,18.5 Z",
    )
    val Piano: ImageVector = strokeIcon(
        "M5,4 H19 A2,2 0 0,1 21,6 V18 A2,2 0 0,1 19,20 H5 A2,2 0 0,1 3,18 V6 A2,2 0 0,1 5,4 Z " +
            "M9,13 V20 M15,13 V20 M7.5,4 V13 H10.5 V4 M13.5,4 V13 H16.5 V4",
    )
    val NorthWest: ImageVector = strokeIcon(
        "M17,17 L7,7 M7,14.5 V7 H14.5",
    )
    val UnfoldMore: ImageVector = strokeIcon(
        "M7.5,9.5 L12,5 L16.5,9.5 M7.5,14.5 L12,19 L16.5,14.5",
    )
    val UnfoldLess: ImageVector = strokeIcon(
        "M7.5,5.5 L12,10 L16.5,5.5 M7.5,18.5 L12,14 L16.5,18.5",
    )
    val PushPin: ImageVector = strokeIcon(
        "M8,4 H16 M9.5,4 V11 L7,14.5 H17 L14.5,11 V4 M12,14.5 V21",
    )
    val Edit: ImageVector = strokeIcon(
        "M4,20 L5.5,15.5 L16.5,4.5 A2.12,2.12 0 0,1 19.5,7.5 L8.5,18.5 Z M14,7 L17,10",
    )
    val Delete: ImageVector = strokeIcon(
        "M4,6 H20 M9,6 V4 A1,1 0 0,1 10,3 H14 A1,1 0 0,1 15,4 V6 " +
            "M6.5,6 V19 A2,2 0 0,0 8.5,21 H15.5 A2,2 0 0,0 17.5,19 V6 M10,10 V17 M14,10 V17",
    )
    val ArrowBack: ImageVector = strokeIcon("M19,12 H5 M11,6 L5,12 L11,18")
    val Visibility: ImageVector = strokeIcon(
        "M2,12 C4.8,7.2 8.2,5.5 12,5.5 C15.8,5.5 19.2,7.2 22,12 C19.2,16.8 15.8,18.5 12,18.5 C8.2,18.5 4.8,16.8 2,12 Z " +
            "M15,12 A3,3 0 1,1 9,12 A3,3 0 1,1 15,12",
    )
    val VisibilityOff: ImageVector = strokeIcon(
        "M9.9,5.8 C10.6,5.6 11.3,5.5 12,5.5 C15.8,5.5 19.2,7.2 22,12 C21.2,13.4 20.3,14.6 19.3,15.6 " +
            "M16.3,17.5 C15.0,18.2 13.5,18.5 12,18.5 C8.2,18.5 4.8,16.8 2,12 C3.1,10.1 4.4,8.6 5.9,7.5 " +
            "M9.9,9.9 A3,3 0 0,0 14.1,14.1 M3,3 L21,21",
    )
    val ChevronRight: ImageVector = strokeIcon("M9,6 L15,12 L9,18")
    val Person: ImageVector = strokeIcon(
        "M12,11 A3.5,3.5 0 1,1 12,4 A3.5,3.5 0 1,1 12,11 Z " +
            "M5,20 C5,16.5 8,14.5 12,14.5 C16,14.5 19,16.5 19,20",
    )
    val Notifications: ImageVector = strokeIcon(
        "M18,16 V11 A6,6 0 0,0 6,11 V16 L4,18 H20 Z M10,20 A2,2 0 0,0 14,20",
    )
    val Psychology: ImageVector = strokeIcon(
        "M9,21 V18 H7 A2,2 0 0,1 5,16 V13 L3.5,12 L5,10 A6.5,6.5 0 0,1 18,10 C18,13.2 16.5,15.2 15,16.5 V21 " +
            "M13.5,10.5 A2,2 0 1,1 9.5,10.5 A2,2 0 1,1 13.5,10.5",
    )
    val DarkMode: ImageVector = strokeIcon(
        "M19.5,14.5 A7.5,7.5 0 0,1 9.5,4.5 A8,8 0 1,0 19.5,14.5 Z",
    )
    val FormatSize: ImageVector = strokeIcon("M9,5 H21 M15,5 V19 M3,11 H11 M7,11 V19")
    val Smartphone: ImageVector = strokeIcon(
        "M7,3 H17 A2,2 0 0,1 19,5 V19 A2,2 0 0,1 17,21 H7 A2,2 0 0,1 5,19 V5 A2,2 0 0,1 7,3 Z M11,18 H13",
    )
    /** Waiting for the user (an "ask me first" run). */
    val Hourglass: ImageVector = strokeIcon(
        "M7,3 H17 M7,21 H17 M8,3 C8,9 12,10 12,12 C12,14 8,15 8,21 M16,3 C16,9 12,10 12,12 C12,14 16,15 16,21",
    )
    val History: ImageVector = strokeIcon(
        "M4,12 A8,8 0 1,0 6.3,6.3 L4,8.5 M4,4 V8.5 H8.5 M12,8 V12 L15,14",
    )
    val Description: ImageVector = strokeIcon(
        "M6,3 H14 L19,8 V19 A2,2 0 0,1 17,21 H6 A2,2 0 0,1 4,19 V5 A2,2 0 0,1 6,3 Z " +
            "M14,3 V8 H19 M8,12 H15 M8,16 H15",
    )
    val Contacts: ImageVector = strokeIcon(
        "M5,4 H19 A2,2 0 0,1 21,6 V18 A2,2 0 0,1 19,20 H5 A2,2 0 0,1 3,18 V6 A2,2 0 0,1 5,4 Z " +
            "M14.5,10 A2.5,2.5 0 1,1 9.5,10 A2.5,2.5 0 1,1 14.5,10 " +
            "M7.5,17.5 C8,15.2 9.8,14.2 12,14.2 C14.2,14.2 16,15.2 16.5,17.5",
    )
    val TouchApp: ImageVector = strokeIcon(
        "M9,11 V5 A2,2 0 0,1 13,5 V11 L17.5,12.5 A2,2 0 0,1 19,14.4 V18 A4,4 0 0,1 15,22 H10.5 " +
            "A4,4 0 0,1 7,19.8 L4.5,15.5 A1.5,1.5 0 0,1 6.7,13.6 L9,15 V11 M6.5,7 A5.5,5.5 0 0,1 15.5,7",
    )
    val WbSunny: ImageVector = strokeIcon(
        "M15.5,12 A3.5,3.5 0 1,1 8.5,12 A3.5,3.5 0 1,1 15.5,12 " +
            "M12,3 V5 M12,19 V21 M3,12 H5 M19,12 H21 " +
            "M5.6,5.6 L7,7 M17,17 L18.4,18.4 M18.4,5.6 L17,7 M7,17 L5.6,18.4",
    )
    val LocationOn: ImageVector = strokeIcon(
        "M12,21 C12,21 18,14.5 18,9.5 A6,6 0 1,0 6,9.5 C6,14.5 12,21 12,21 Z " +
            "M14.5,9.5 A2.5,2.5 0 1,1 9.5,9.5 A2.5,2.5 0 1,1 14.5,9.5",
    )
    val PlayCircle: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M10,8.5 L16,12 L10,15.5 Z",
    )
    val Mail: ImageVector = strokeIcon(
        "M4,5 H20 A2,2 0 0,1 22,7 V17 A2,2 0 0,1 20,19 H4 A2,2 0 0,1 2,17 V7 A2,2 0 0,1 4,5 Z M3,7 L12,13 L21,7",
    )
    val Home: ImageVector = strokeIcon(
        "M4,10 L12,3.5 L20,10 V19 A2,2 0 0,1 18,21 H6 A2,2 0 0,1 4,19 Z M9.5,21 V14 H14.5 V21",
    )
    val School: ImageVector = strokeIcon(
        "M12,4 L2,9.5 L12,15 L22,9.5 Z " +
            "M6,11.7 V16.5 C6,18.5 8.7,20 12,20 C15.3,20 18,18.5 18,16.5 V11.7 " +
            "M20,10.6 V17",
    )
    val Restaurant: ImageVector = strokeIcon(
        "M5,4 V8.5 A2,2 0 0,0 9,8.5 V4 M7,4 V20 " +
            "M17,20 V4 C14.5,4 13.5,7 13.5,11.5 V14 H17",
    )
    val EditNote: ImageVector = strokeIcon(
        "M3,7 H14 M3,11.5 H14 M3,16 H9 " +
            "M12.5,19.5 L13.5,16.5 L19,11 A1.4,1.4 0 0,1 21,13 L15.5,18.5 Z",
    )
    val PictureAsPdf: ImageVector = strokeIcon(
        "M8,3 H17 L21,7 V16 A2,2 0 0,1 19,18 H8 A2,2 0 0,1 6,16 V5 A2,2 0 0,1 8,3 Z " +
            "M17,3 V7 H21 M3,7 V19 A2,2 0 0,0 5,21 H17 M10,12 H17 M10,15 H14",
    )
    val Link: ImageVector = strokeIcon(
        "M10,15 H7 A3,3 0 0,1 7,9 H10 M14,9 H17 A3,3 0 0,1 17,15 H14 M8.5,12 H15.5",
    )
    val QuestionMark: ImageVector = strokeIcon(
        "M9,8.5 A3,3 0 1,1 14.4,10.3 C13.6,11.3 12,11.8 12,13.5 V14.8 M12,18.2 V18.5",
    )
    val Storefront: ImageVector = strokeIcon(
        "M4,6 H20 M3.5,10 L4.5,6 H19.5 L20.5,10 A2,2 0 0,1 18.5,12 A2,2 0 0,1 16.5,10 " +
            "A2,2 0 0,1 14.5,12 A2,2 0 0,1 12.5,10 A2,2 0 0,1 10.5,12 A2,2 0 0,1 8.5,10 " +
            "A2,2 0 0,1 6.5,12 A2,2 0 0,1 3.5,10 Z M5,12 V20 H19 V12 M10,20 V15 H14 V20",
    )
    val Article: ImageVector = strokeIcon(
        "M5,3 H19 A2,2 0 0,1 21,5 V19 A2,2 0 0,1 19,21 H5 A2,2 0 0,1 3,19 V5 A2,2 0 0,1 5,3 Z " +
            "M7,8 H17 M7,12 H17 M7,16 H13",
    )
    val Build: ImageVector = strokeIcon(
        "M14.7,6.3 A1,1 0 0,0 14.7,7.7 L16.3,9.3 A1,1 0 0,0 17.7,9.3 L20.2,6.8 " +
            "A5.5,5.5 0 0,1 12.6,13.8 L5.7,20.7 A1.5,1.5 0 0,1 3.5,18.5 L10.4,11.6 " +
            "A5.5,5.5 0 0,1 17.4,4.0 Z",
    )
    val HardDrive: ImageVector = strokeIcon(
        "M4,6 H20 A2,2 0 0,1 22,8 V16 A2,2 0 0,1 20,18 H4 A2,2 0 0,1 2,16 V8 A2,2 0 0,1 4,6 Z " +
            "M2,13 H22 M17,15.5 H17.2",
    )
    val Dns: ImageVector = strokeIcon(
        "M4,4 H20 A1,1 0 0,1 21,5 V9 A1,1 0 0,1 20,10 H4 A1,1 0 0,1 3,9 V5 A1,1 0 0,1 4,4 Z " +
            "M4,14 H20 A1,1 0 0,1 21,15 V19 A1,1 0 0,1 20,20 H4 A1,1 0 0,1 3,19 V15 A1,1 0 0,1 4,14 Z " +
            "M7,7 H7.2 M7,17 H7.2",
    )
    val WifiTethering: ImageVector = strokeIcon(
        "M12,11.5 A1.5,1.5 0 1,1 12,14.5 A1.5,1.5 0 1,1 12,11.5 " +
            "M8.5,16 A5,5 0 1,1 15.5,16 M5.5,18.5 A9,9 0 1,1 18.5,18.5",
    )
    val Block: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M5.6,5.6 L18.4,18.4",
    )
    val RadioButtonChecked: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12 M15.5,12 A3.5,3.5 0 1,1 8.5,12 A3.5,3.5 0 1,1 15.5,12",
    )
    val RadioButtonUnchecked: ImageVector = strokeIcon(
        "M21,12 A9,9 0 1,1 3,12 A9,9 0 1,1 21,12",
    )

    /** Waveform at the bubble's 2 dp stroke. */
    val WaveformBold: ImageVector = strokeIcon("M4,10 V14 M8,6 V18 M12,3 V21 M16,6 V18 M20,10 V14", strokeWidth = 2f)

    /** The open spinner arc (rotate it to spin). */
    val Spinner: ImageVector = strokeIcon("M21,12 A9,9 0 1,1 14.8,3.4", strokeWidth = 2.4f)

    /** A line check, for done steps. */
    val CheckLine: ImageVector = strokeIcon("M20,6 L9,17 L4,12", strokeWidth = 2.4f)

    /** A raised hand: the screen task hands back to the user. */
    val Hand: ImageVector = strokeIcon(
        "M18,11 V6 A2,2 0 0,0 14,6 M14,10 V4 A2,2 0 0,0 10,4 V6 M10,10.5 V6 A2,2 0 0,0 6,6 V14 " +
            "M18,8 A2,2 0 1,1 22,8 V14 A8,8 0 0,1 14,22 H12 C9.2,22 7.5,21.1 6,19.6 L2.4,16 A2,2 0 0,1 5.2,13.2 L7,15",
        strokeWidth = 1.8f,
    )

    /** The NovaAgent mark (`designs/logo` as a vector; the canvas's `viewBox 212 212 600 600`). */
    val Logo: ImageVector = ImageVector.Builder(
        defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 600f, viewportHeight = 600f,
    ).addGroup(translationX = -212f, translationY = -212f).apply {
        LOGO_PATHS.forEach { addPath(pathData = addPathNodes(it), fill = SolidColor(Color.White)) }
    }.clearGroup().build()

    private val LOGO_PATHS get() = listOf(
        "M527.39,340.86c60.44,6.11,120.58,47.27,139.92,106.14,4.05,12.34,11.23,35.22-8.86,35.81-21.11.62-23.89-24.26-32.13-38.79-58.82-103.67-218.48-76.78-244.39,38.71-24.68,110.02,85.78,198.5,187.93,153.17.61-2.6-.87-2.75-2.35-4.01-8.86-7.58-33.35-27.05-43.87-28.47-23.36-3.14-33.78-.32-55.78-13.71-84.88-51.63-39.67-178.81,61.22-166.17,29.19,3.66,62.21,29.65,68.76,58.89,4.2,18.79-.54,44.41,23.88,51.29,28.29,7.96,34.08-16.03,54.97-25.7,10.09-4.67,21.37-5.55,32.16-7.55,4.29-3.54,4.77-9.29,7.6-13.68,31.92-49.61,106.47-9.36,85.29,45.57-12.45,32.27-55.43,40.39-79.25,15.47-8.94-9.35-5.66-18.44-21.06-16.5-28.07,3.54-22.49,22.22-29.03,43.29-18.6,59.88-82.13,103.99-143.74,108.71l-1.38,26.8c54.79,19.99,40.48,100.22-19.15,96.02-43.83-3.09-61.13-59.4-26.86-86.53,5.28-4.18,10.81-5.74,16.09-9.44l-.42-26.14c-60.23-9.27-117.51-44.97-141.47-102.48-7.18-17.24-10.4-34.57-13.84-52.82l-28.24-.38c-11.62,36.51-59.42,46.84-83.87,16.04-27.35-34.46-.18-84.81,44.25-79.7,20.04,2.3,31.88,16.17,41.13,32.7l26.72.33c5.3-37.38,17.48-70.77,42.41-99.41,29.26-33.61,69.12-51.06,112.88-57.31l.45-28.3c-44.98-12.91-45.37-78.16-.62-92.42,39.2-12.49,74.8,21.59,62.79,61.37-4.94,16.37-17.31,24.6-31.54,32.28l-.61,26.91ZM637.93,573.53c-25.54,2.19-52.36-9.23-65.83-31.33-15.62-25.63-5.72-62.68-41-76.72-56.95-22.67-97.09,52.97-51.27,88.15,20.45,15.7,40.1,5.57,61.64,13.52,19.19,7.09,33.12,24.64,49.78,33.9,21.4,11.89,41.18-7.39,46.68-27.53Z",
        "M334.05,623.5c19.43-3.17,24.84,19.65,37.19,31.63,14.15,13.71,40.54,16.56,28.19,42.26-20.73,43.13-93.42,26.45-96.26-25.23-1.06-19.23,9.88-45.23,30.88-48.65Z",
        "M681.53,623.48c13.94-2.83,30.52,10.66,36.09,22.83,15.85,34.58-10.66,74.94-48.16,75.74-17.16.37-42.21-11.98-45.36-30.44-4.19-24.61,12.52-21.15,26.62-33.69,9.71-8.63,20.57-32.36,30.81-34.45Z",
        "M660.29,303c40.98-5.52,72.62,36.07,55.93,74.36-3.72,8.54-13.96,19.75-23.22,22.16-23.9,6.23-25.32-12.65-38-26.73-2.66-2.96-6.31-6.6-9.5-8.94-12.42-9.1-26.29-8.1-22.51-28.68,3.1-16.88,20.81-29.96,37.3-32.18Z",
        "M350.95,397.15c-14.54,13.37-38.52-7.94-43.73-22.63-14.95-42.15,26.12-84.12,68.32-68.32,9.93,3.72,20.46,12.33,24.42,22.39,10.36,26.34-9.44,26.09-24.41,38.56-10.57,8.8-16.22,22.31-24.6,30.01Z",
    )

    private fun icon(path: String): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.White))
            .build()

    private fun strokeIcon(path: String, strokeWidth: Float = 1.5f): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(
                pathData = addPathNodes(path),
                stroke = SolidColor(Color.White),
                strokeLineWidth = strokeWidth,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
}
