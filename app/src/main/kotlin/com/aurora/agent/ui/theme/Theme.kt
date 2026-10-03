package com.aurora.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * The palette every screen draws with. The stock values below are the app's own; a plugin theme
 * only replaces the slots it names, through [applyTheme], and the state backing makes every reader
 * recompose when that happens. Safe mode and the boot window call [applyTheme] with nothing, which
 * restores the stock palette instantly.
 */
object Aurora {

    private val overrides = mutableStateOf<Map<String, Long>>(emptyMap())

    /** Applies plugin theme slots (slot name → packed 0xAARRGGBB); an empty map restores stock. */
    fun applyTheme(slots: Map<String, Long>) {
        overrides.value = slots
    }

    private fun slot(name: String, stock: Long): Color = Color(overrides.value[name] ?: stock)

    val Bg: Color get() = slot("bg", 0xFF07040F)
    val Ink: Color get() = slot("ink", 0xFFF4EEFF)
    val InkDim: Color get() = slot("ink_dim", 0xFFB9ADD6)
    val InkFaint: Color get() = slot("ink_faint", 0xFF8A7FA8)

    val Magenta: Color get() = slot("magenta", 0xFFFF3D9A)
    val Violet: Color get() = slot("violet", 0xFF8B5CFF)
    val Cyan: Color get() = slot("cyan", 0xFF22D3EE)
    val Peach: Color get() = slot("peach", 0xFFFFA36B)
    val Mint: Color get() = slot("mint", 0xFF4ADE9C)
    val Amber: Color get() = slot("amber", 0xFFFFC857)
    val Danger: Color get() = slot("danger", 0xFFFF5C7A)

    /** Panels sit on the moving background, so they get a dark tint for legibility. */
    val Panel: Color get() = slot("panel", 0xFF0E0820)
    val CodeBg: Color get() = slot("code_bg", 0xFF080515)

    val Accent: Brush get() = Brush.linearGradient(listOf(Magenta, Violet))
    val AccentWarm: Brush get() = Brush.linearGradient(listOf(Peach, Magenta))
}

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
    // Rebuilt from the active palette on every change, so Material components follow a plugin theme too.
    val scheme = darkColorScheme(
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
    MaterialTheme(colorScheme = scheme, typography = AuroraTypography, content = content)
}
