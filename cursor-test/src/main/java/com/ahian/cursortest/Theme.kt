package com.ahian.cursortest

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * The same matte dark palette as Ahian: flat surfaces, one hairline, one neutral accent.
 */
object CursorTestColors {
    val Background = Color(0xFF0B0B0C)
    val Surface = Color(0xFF141416)
    val Input = Color(0xFF1C1C1F)
    val Border = Color(0xFF262629)
    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFF9A9AA2)
    val Accent = Color(0xFFE4E4E7)
}

private val DarkColors = darkColorScheme(
    primary = CursorTestColors.Accent,
    onPrimary = CursorTestColors.Background,
    primaryContainer = CursorTestColors.Input,
    onPrimaryContainer = CursorTestColors.TextPrimary,
    secondary = CursorTestColors.TextSecondary,
    onSecondary = CursorTestColors.Background,
    background = CursorTestColors.Background,
    onBackground = CursorTestColors.TextPrimary,
    surface = CursorTestColors.Surface,
    onSurface = CursorTestColors.TextPrimary,
    surfaceVariant = CursorTestColors.Input,
    onSurfaceVariant = CursorTestColors.TextSecondary,
    outline = CursorTestColors.Border,
    outlineVariant = CursorTestColors.Border
)

@Composable
fun CursorTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkColors, content = content)
}
