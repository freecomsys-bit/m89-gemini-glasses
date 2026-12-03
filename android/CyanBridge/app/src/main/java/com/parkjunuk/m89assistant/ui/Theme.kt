package com.parkjunuk.m89assistant.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Cyan = Color(0xFF5BD1FF)
private val CyanDark = Color(0xFF0A7EA4)
private val Navy = Color(0xFF0B0F14)
private val NavyCard = Color(0xFF141B23)

private val DarkColors = darkColorScheme(
    primary = Cyan,
    onPrimary = Color(0xFF00232E),
    primaryContainer = Color(0xFF063A4A),
    onPrimaryContainer = Color(0xFFC7F0FF),
    secondary = Color(0xFF9FD8C0),
    background = Navy,
    onBackground = Color(0xFFE8EEF4),
    surface = Navy,
    onSurface = Color(0xFFE8EEF4),
    surfaceVariant = NavyCard,
    onSurfaceVariant = Color(0xFFB6C2CE),
    error = Color(0xFFFF8A80),
)

private val LightColors = lightColorScheme(
    primary = CyanDark,
    secondary = Color(0xFF2E7D64),
)

@Composable
fun M89Theme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        content = content,
    )
}
