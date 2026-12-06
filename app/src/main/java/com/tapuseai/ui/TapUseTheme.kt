package com.tapuseai.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object TapUseColors {
    val Canvas = Color(0xFF09090B)
    val Sidebar = Color(0xFF0E0F14)
    val Card = Color(0xFF13151C)
    val CardElevated = Color(0xFF1B1E28)
    val Border = Color(0x18FFFFFF)
    val BorderStrong = Color(0x28FFFFFF)
    val TextPrimary = Color(0xFFFAFAFA)
    val TextSecondary = Color(0xFFA1A1AA)
    val TextMuted = Color(0xFF71717A)
    val Emerald = Color(0xFF10B981)
    val EmeraldSoft = Color(0x2210B981)
    val Sky = Color(0xFF38BDF8)
    val SkySoft = Color(0x2238BDF8)
    val Amber = Color(0xFFF59E0B)
    val AmberSoft = Color(0x22F59E0B)
    val Red = Color(0xFFEF4444)
    val RedSoft = Color(0x22EF4444)
    val Indigo = Color(0xFF818CF8)
}

private val TapUseDarkColors = darkColorScheme(
    primary = TapUseColors.Emerald,
    onPrimary = Color(0xFF042F2E),
    secondary = TapUseColors.Sky,
    onSecondary = Color(0xFF082F49),
    tertiary = TapUseColors.Indigo,
    background = TapUseColors.Canvas,
    onBackground = TapUseColors.TextPrimary,
    surface = TapUseColors.Card,
    onSurface = TapUseColors.TextPrimary,
    surfaceVariant = TapUseColors.CardElevated,
    onSurfaceVariant = TapUseColors.TextSecondary,
    outline = TapUseColors.BorderStrong,
    error = TapUseColors.Red
)

@Composable
fun TapUseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = TapUseDarkColors,
        content = content
    )
}
