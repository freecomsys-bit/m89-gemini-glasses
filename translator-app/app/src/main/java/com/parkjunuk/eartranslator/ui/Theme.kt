package com.parkjunuk.eartranslator.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * 1.0.6 design tokens.
 *
 * One calm light palette for the whole app: a soft off-white page, pure white cards held by a
 * hairline border instead of heavy elevation, a deep indigo for what can be pressed and an
 * emerald-teal for what the app has already produced. The old screen mixed the Material default
 * lavender (`surfaceVariant`) with a heavy petro-teal and several grey text weights, which is what
 * made it look unfinished.
 */
object EarPalette {
    /** The page behind every card. */
    val Background = Color(0xFFF7F8FA)

    /** Cards, sheets and the raised segment of a pill control. */
    val Surface = Color(0xFFFFFFFF)

    /** The recessed track of a segmented control and the empty transcript area. */
    val SurfaceMuted = Color(0xFFF0F2F5)

    /** Hairline around a card: 1 dp, never a shadow. */
    val Border = Color(0xFFE5E8EB)
    val BorderStrong = Color(0xFFD6DCE3)

    /** Point colour: deep indigo, used for the active state and the main action. */
    val Primary = Color(0xFF1D4ED8)
    val PrimaryDeep = Color(0xFF1640B8)
    val PrimarySoft = Color(0xFFEDF1FE)

    /** Secondary point colour: emerald-teal, used for output and camera results. */
    val Teal = Color(0xFF0D9488)
    val TealSoft = Color(0xFFE6F6F3)
    val TealInk = Color(0xFF0B6B62)

    /** Text hierarchy: three steps, nothing in between. */
    val TextPrimary = Color(0xFF111827)
    val TextSecondary = Color(0xFF4B5563)
    val TextTertiary = Color(0xFF98A2B3)

    /** Live state and warnings. */
    val Live = Color(0xFF12B886)
    val Danger = Color(0xFFDC2626)
    val DangerSoft = Color(0xFFFDECEC)
    val Amber = Color(0xFFB45309)
    val AmberSoft = Color(0xFFFEF3C7)
}

private val EarbudColors = lightColorScheme(
    primary = EarPalette.Primary,
    onPrimary = Color.White,
    primaryContainer = EarPalette.PrimarySoft,
    onPrimaryContainer = EarPalette.PrimaryDeep,
    secondary = EarPalette.Teal,
    onSecondary = Color.White,
    secondaryContainer = EarPalette.TealSoft,
    onSecondaryContainer = EarPalette.TealInk,
    tertiary = EarPalette.Teal,
    onTertiary = Color.White,
    background = EarPalette.Background,
    onBackground = EarPalette.TextPrimary,
    surface = EarPalette.Surface,
    onSurface = EarPalette.TextPrimary,
    surfaceVariant = EarPalette.SurfaceMuted,
    onSurfaceVariant = EarPalette.TextSecondary,
    surfaceContainer = EarPalette.Surface,
    surfaceContainerHigh = EarPalette.Surface,
    surfaceContainerLow = EarPalette.Background,
    outline = EarPalette.Border,
    outlineVariant = EarPalette.Border,
    error = EarPalette.Danger,
    onError = Color.White,
    errorContainer = EarPalette.DangerSoft,
    onErrorContainer = Color(0xFF7F1D1D),
    scrim = Color(0x660B1220),
)

/** A compact, even type scale: the screen is read at arm's length in a conversation. */
private val EarbudTypography = Typography(
    headlineSmall = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium),
)

/**
 * The app is light-only on purpose: the palette is one designed light theme, so a phone in system
 * dark mode still shows the same screen instead of an unreviewed inversion of it.
 */
@Composable
fun EarTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = EarbudColors,
        typography = EarbudTypography,
        content = content,
    )
}
