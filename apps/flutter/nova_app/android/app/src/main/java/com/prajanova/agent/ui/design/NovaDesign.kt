package com.prajanova.agent.ui.design

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object NovaColors {
    val primary = Color(0xFF1F6F78)
    val onPrimary = Color(0xFFFFFFFF)
    val accent = Color(0xFF4FA3AD)
    val glowDeep = Color(0xFF0A2226)
    val surface = Color(0xFF000000)
    val onSurface = Color(0xFFE6E6E6)
    val onSurfaceVariant = Color(0xFF9A9A9A)
    val surfaceContainerLow = Color(0xFF141414)
    val surfaceContainer = Color(0xFF1C1C1C)
    val surfaceContainerHigh = Color(0xFF2A2A2A)
    val outline = Color(0xFF6E6E6E)
    val destructive = Color(0xFFFF8A80)
    val warning = Color(0xFFF5B041)
    val endCall = Color(0xFFC5362F)
    val widgetSand = Color(0xFF2B251D)
}

object NovaType {
    val headlineLg = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 32.sp,
        lineHeight = 40.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = (-0.25).sp,
    )
    val headlineMd = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 26.sp,
        lineHeight = 34.sp,
        fontWeight = FontWeight.Light,
        letterSpacing = (-0.15).sp,
    )
    val titleLg = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 20.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val titleMd = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.sp,
    )
    val bodyLg = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp,
    )
    val bodyMd = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.15.sp,
    )
    val bodySm = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.2.sp,
    )
    val labelLg = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    )
    val labelSm = TextStyle(
        fontFamily = FontFamily.Default,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 0.25.sp,
    )
}

/** Full-width 420dp bottom teal glow shared across NovaAgent screens. */
@Composable
fun NovaGlow(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(420.dp)
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.5f to NovaColors.glowDeep.copy(alpha = 0.75f),
                    1f to NovaColors.primary.copy(alpha = 0.35f),
                ),
            ),
    )
}
