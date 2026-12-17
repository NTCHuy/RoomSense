package com.roomsense.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val RoomSenseDarkScheme = darkColorScheme(
    primary = Color(0xFF38BDF8),
    onPrimary = Color(0xFF04131E),
    secondary = Color(0xFF818CF8),
    onSecondary = Color(0xFF0B1024),
    tertiary = Color(0xFF34D399),
    onTertiary = Color(0xFF031C12),
    background = Color(0xFF0A0F16),
    onBackground = Color(0xFFF1F5F9),
    surface = Color(0xFF0F1722),
    onSurface = Color(0xFFF1F5F9),
    surfaceVariant = Color(0xFF162131),
    onSurfaceVariant = Color(0xFF94A3B8),
    outline = Color(0xFF334155),
    error = Color(0xFFF87171),
    onError = Color(0xFF2B0707),
)

@Composable
fun RoomSenseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RoomSenseDarkScheme,
        content = content,
    )
}
