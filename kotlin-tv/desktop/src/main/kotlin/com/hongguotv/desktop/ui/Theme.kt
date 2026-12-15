// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object CinemaColors {
    val Bg = Color(0xFF0E1016)
    val Sidebar = Color(0xFF13161F)
    val Surface = Color(0xFF181C27)
    val SurfaceElevated = Color(0xFF212636)
    val Border = Color(0xFF2A3042)
    val Accent = Color(0xFFFF4D4F)
    val AccentSoft = Color(0x33FF4D4F)
    val Gold = Color(0xFFFFB547)
    val TextPrimary = Color(0xFFF3F5FA)
    val TextSecondary = Color(0xFF9BA3B8)
    val TextMuted = Color(0xFF6B738A)
}

private val DarkPalette =
    darkColorScheme(
        primary = CinemaColors.Accent,
        onPrimary = Color.White,
        secondary = CinemaColors.Gold,
        background = CinemaColors.Bg,
        onBackground = CinemaColors.TextPrimary,
        surface = CinemaColors.Surface,
        onSurface = CinemaColors.TextPrimary,
        surfaceVariant = CinemaColors.SurfaceElevated,
        onSurfaceVariant = CinemaColors.TextSecondary,
        outline = CinemaColors.Border,
    )

@Composable
fun HongguoDesktopTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkPalette, content = content)
}

fun formatDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val hours = totalSec / 3600
    val minutes = (totalSec % 3600) / 60
    val seconds = totalSec % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%02d:%02d".format(minutes, seconds)
}
