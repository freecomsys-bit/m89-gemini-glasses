package com.parkjunuk.dreampark.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Fairway = Color(0xFF2E7D46)
private val FairwayLight = Color(0xFF6FD08C)
private val Sand = Color(0xFFE8D9A8)
private val Ink = Color(0xFF0B1410)
private val Card = Color(0xFF16211B)

private val colors = darkColorScheme(
    primary = FairwayLight,
    onPrimary = Ink,
    primaryContainer = Fairway,
    onPrimaryContainer = Color.White,
    secondary = Sand,
    onSecondary = Ink,
    background = Ink,
    onBackground = Color(0xFFE7EFE9),
    surface = Card,
    onSurface = Color(0xFFE7EFE9),
    surfaceVariant = Color(0xFF243029),
    onSurfaceVariant = Color(0xFFC3D2C8),
    error = Color(0xFFFF8A80),
)

@Composable
fun DreamTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
