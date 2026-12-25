package com.ahian.agent.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Matte dark palette. No gradients, no glows, no glass. One neutral accent only.
 */
object AhianColors {
    val Background = Color(0xFF0B0B0C)
    val Surface = Color(0xFF141416)
    val Input = Color(0xFF1C1C1F)
    val Border = Color(0xFF262629)
    val TextPrimary = Color(0xFFF4F4F5)
    val TextSecondary = Color(0xFF9A9AA2)
    val Accent = Color(0xFFE4E4E7)
    val Danger = Color(0xFFE0A0A0)
}

private val DarkColors = darkColorScheme(
    primary = AhianColors.Accent,
    onPrimary = AhianColors.Background,
    primaryContainer = AhianColors.Input,
    onPrimaryContainer = AhianColors.TextPrimary,
    secondary = AhianColors.TextSecondary,
    onSecondary = AhianColors.Background,
    secondaryContainer = AhianColors.Input,
    onSecondaryContainer = AhianColors.TextPrimary,
    tertiary = AhianColors.TextSecondary,
    background = AhianColors.Background,
    onBackground = AhianColors.TextPrimary,
    surface = AhianColors.Surface,
    onSurface = AhianColors.TextPrimary,
    surfaceVariant = AhianColors.Input,
    onSurfaceVariant = AhianColors.TextSecondary,
    outline = AhianColors.Border,
    outlineVariant = AhianColors.Border,
    error = AhianColors.Danger,
    onError = AhianColors.Background
)

@Composable
fun AhianTheme(content: @Composable () -> Unit) {
    // Ahian is always the matte dark shell, whatever the system setting is.
    MaterialTheme(
        colorScheme = DarkColors,
        content = content
    )
}
