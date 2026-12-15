// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object MobileColors {
    val Bg = Color(0xFF0E1016)
    val Bar = Color(0xFF13161F)
    val Surface = Color(0xFF181C27)
    val Elevated = Color(0xFF212636)
    val Border = Color(0xFF2A3042)
    val Accent = Color(0xFFFF4D4F)
    val AccentSoft = Color(0x33FF4D4F)
    val Gold = Color(0xFFFFB547)
    val TextPrimary = Color(0xFFF3F5FA)
    val TextSecondary = Color(0xFF9BA3B8)
    val TextMuted = Color(0xFF6B738A)
}

private val MobileDarkPalette =
    darkColorScheme(
        primary = MobileColors.Accent,
        onPrimary = Color.White,
        secondary = MobileColors.Gold,
        background = MobileColors.Bg,
        onBackground = MobileColors.TextPrimary,
        surface = MobileColors.Surface,
        onSurface = MobileColors.TextPrimary,
        surfaceVariant = MobileColors.Elevated,
        onSurfaceVariant = MobileColors.TextSecondary,
        outline = MobileColors.Border,
    )

@Composable
fun HongguoMobileTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = MobileDarkPalette, content = content)
}

fun formatDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}
