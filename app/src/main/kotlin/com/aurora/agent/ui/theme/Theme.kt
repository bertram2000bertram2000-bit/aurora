package com.aurora.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object Aurora {
    val Bg = Color(0xFF07040F)
    val Ink = Color(0xFFF4EEFF)
    val InkDim = Color(0xFFB9ADD6)
    val InkFaint = Color(0xFF8A7FA8)

    val Magenta = Color(0xFFFF3D9A)
    val Violet = Color(0xFF8B5CFF)
    val Cyan = Color(0xFF22D3EE)
    val Peach = Color(0xFFFFA36B)
    val Mint = Color(0xFF4ADE9C)
    val Amber = Color(0xFFFFC857)
    val Danger = Color(0xFFFF5C7A)

    /** Panels sit on the moving background, so they get a dark tint for legibility. */
    val Panel = Color(0xFF0E0820)
    val CodeBg = Color(0xFF080515)

    val Accent: Brush = Brush.linearGradient(listOf(Magenta, Violet))
    val AccentWarm: Brush = Brush.linearGradient(listOf(Peach, Magenta))
}

private val Scheme = darkColorScheme(
    primary = Aurora.Magenta,
    secondary = Aurora.Violet,
    tertiary = Aurora.Cyan,
    background = Aurora.Bg,
    surface = Color(0xFF150C2B),
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = Aurora.Ink,
    onSurface = Aurora.Ink,
    error = Aurora.Danger,
)

private val AuroraTypography = Typography(
    titleLarge = TextStyle(fontSize = 24.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp),
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.5.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.4.sp),
)

@Composable
fun AuroraTheme(content: @Composable () -> Unit) {
    // Dark-first: the graphics are designed for a dark canvas, so there is no light variant.
    @Suppress("UNUSED_VARIABLE") val systemDark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = Scheme, typography = AuroraTypography, content = content)
}
