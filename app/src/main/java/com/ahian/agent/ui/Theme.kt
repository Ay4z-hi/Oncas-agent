package com.ahian.agent.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6EE7B7),
    onPrimary = Color(0xFF06281C),
    primaryContainer = Color(0xFF134E4A),
    onPrimaryContainer = Color(0xFFB7F5DF),
    secondary = Color(0xFF7DD3FC),
    onSecondary = Color(0xFF062433),
    background = Color(0xFF0B0F14),
    onBackground = Color(0xFFE5E7EB),
    surface = Color(0xFF101720),
    onSurface = Color(0xFFE5E7EB),
    surfaceVariant = Color(0xFF1B2430),
    onSurfaceVariant = Color(0xFFB6C2CF),
    outline = Color(0xFF3B4956),
    error = Color(0xFFFFB4AB)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F766E),
    onPrimary = Color.White,
    secondary = Color(0xFF0369A1),
    background = Color(0xFFF7FAFC),
    surface = Color.White
)

@Composable
fun AhianTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content
    )
}
