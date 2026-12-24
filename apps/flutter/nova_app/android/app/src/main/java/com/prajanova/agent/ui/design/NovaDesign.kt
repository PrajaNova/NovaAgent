package com.prajanova.agent.ui.design

import android.graphics.BlurMaskFilter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.R

/** "Morning Glass" colours (DESIGN.md `colors`). */
object NovaColors {
    val ground = Color(0xFFF3F6FF)
    val blobBlue = Color(0x8C60A5FA)
    val blobPink = Color(0x66F472B6)
    val blobPeach = Color(0x73FDBA74)
    val blobMint = Color(0x666EE7B7)
    val ink = Color(0xFF0F172A)
    val ink2 = Color(0xFF334155)
    val muted = Color(0xFF4A5572)
    val faint = Color(0xFF6F7B9C)
    val indigo = Color(0xFF3E63DD)
    val indigoDeep = Color(0xFF3358D4)
    val indigoText = Color(0xFF3A5BC7)
    val indigoTint = Color(0x1A3E63DD)
    val selected = Color(0xFFE8EDFF)
    val surface = Color(0xFFFFFFFF)
    val glassTop = Color(0x9EFFFFFF)
    val glassBottom = Color(0x4DFFFFFF)
    val glassEdge = Color(0xA6FFFFFF)
    val lite = Color(0x8CFFFFFF)
    val liteEdge = Color(0xCCFFFFFF)
    val userBubble = Color(0xBFFFFFFF)
    val line = Color(0x140F172A)
    val lineStrong = Color(0x240F172A)
    val switchOff = Color(0xFFC5CDE3)
    val scrim = Color(0x470F172A)
    val success = Color(0xFF18794E)
    val successTint = Color(0x1F30A46C)
    val warning = Color(0xFFAB6400)
    val warningTint = Color(0x29FFBA18)
    val danger = Color(0xFFCE2C31)
    val dangerTint = Color(0x1AE5484D)
}

/** A CSS-like `0 y blur color` drop shadow. */
data class NovaShadow(val blur: Dp, val y: Dp, val color: Color)

/** Bubble-only values from apps/flutter/BUBBLE.md that DESIGN.md has no name for. */
object BubbleTokens {
    /** Listening, working, result and task cards. */
    val cardFill = Color(0xF0FFFFFF)
    val cardEdge = Color(0xCCFFFFFF)
    /** The No / Keep it button border. */
    val outlineEdge = Color(0xFFD5DCEE)
    /** A step not started yet. */
    val stepRing = Color(0xFFC5CDE3)
    /** Over the other app while a confirm card is up (lighter than [NovaColors.scrim]). */
    val scrim = Color(0x2E0F172A)
    val shadowNeutral = NovaShadow(blur = 24.dp, y = 8.dp, color = Color(0x2E0F172A))
    val shadowIndigo = NovaShadow(blur = 24.dp, y = 8.dp, color = Color(0x663E63DD))
    val shadowFloat = NovaShadow(blur = 40.dp, y = 12.dp, color = Color(0x2E0F172A))
}

/**
 * Draws [shadow] behind [shape] with a blurred paint (Compose's `shadow()` has no blur radius). Leave room around
 * the element for the blur: it draws outside the element's bounds.
 */
@Suppress("DEPRECATION") // asFrameworkPaint: the blur needs the platform Paint
fun Modifier.novaShadow(shadow: NovaShadow, shape: Shape): Modifier = drawBehind {
    val outline = shape.createOutline(size, layoutDirection, this)
    val blurPx = shadow.blur.toPx() / 2f
    val paint = Paint().apply { color = shadow.color }
    if (blurPx > 0f) paint.asFrameworkPaint().maskFilter = BlurMaskFilter(blurPx, BlurMaskFilter.Blur.NORMAL)
    translate(top = shadow.y.toPx()) {
        drawIntoCanvas { it.drawOutline(outline, paint) }
    }
}

@OptIn(ExperimentalTextApi::class)
private fun variable(res: Int, weight: Int) =
    Font(res, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

/** Plus Jakarta Sans (variable TTF in `res/font`), weights 400 to 700. */
val JakartaSans = FontFamily(
    variable(R.font.plus_jakarta_sans, 400),
    variable(R.font.plus_jakarta_sans, 500),
    variable(R.font.plus_jakarta_sans, 600),
    variable(R.font.plus_jakarta_sans, 700),
)

/** Geist Mono (variable TTF in `res/font`), for numbers and data. */
val GeistMono = FontFamily(
    variable(R.font.geist_mono, 400),
    variable(R.font.geist_mono, 500),
)

private fun jakarta(size: Int, line: Int, weight: Int, tracking: Float = 0f) = TextStyle(
    fontFamily = JakartaSans,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    letterSpacing = tracking.sp,
)

/** DESIGN.md `typography`. */
object NovaType {
    val display = jakarta(40, 48, 600, -1f)
    val headline = jakarta(30, 38, 600, -0.7f)
    val titleLg = jakarta(20, 28, 600, -0.2f)
    val title = jakarta(16, 24, 600)
    val bodyLg = jakarta(16, 24, 400)
    val body = jakarta(15, 24, 400)
    val label = jakarta(14, 20, 600)
    val caption = jakarta(13, 18, 400)
    val overline = jakarta(12, 16, 500)
    val data = TextStyle(
        fontFamily = GeistMono,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
        fontFeatureSettings = "tnum",
    )
}

/** The Morning Glass ground: pale blue with four soft colour blobs (DESIGN.md `ground`, `blob-*`). */
@Composable
fun NovaGlow(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxSize()
            .background(NovaColors.ground)
            .drawBehind {
                val r = size.minDimension * 0.75f
                fun blob(c: Color, x: Float, y: Float) {
                    val center = Offset(size.width * x, size.height * y)
                    drawCircle(Brush.radialGradient(listOf(c, Color.Transparent), center, r), r, center)
                }
                blob(NovaColors.blobBlue, 0.1f, 0.1f)
                blob(NovaColors.blobPink, 0.95f, 0.25f)
                blob(NovaColors.blobPeach, 0.15f, 0.85f)
                blob(NovaColors.blobMint, 0.9f, 0.9f)
            },
    )
}
