package com.purestereo.eq.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

object PowerAmoledColors {
    val BgPitchBlack = Color(0xFF000000)
    val SurfaceDark = Color(0xFF111114)
    val SurfaceCard = Color(0xFF18181D)
    val SurfaceGraph = Color(0xFF1E1E23)
    val SurfaceThumb = Color(0xFF27272C)
    val BorderSubtle = Color(0xFF33333B)
    val BorderThumb = Color(0xFF565660)
    val TrackInactive = Color(0xFF3A3A42)
    val TextPrimary = Color(0xFFF5F5F7)
    val TextSecondary = Color(0xFF9E9EA8)
    val TextMuted = Color(0xFF686873)

    // Channel identity accents
    val LeftCyan = Color(0xFF00D2FF)
    val RightOrange = Color(0xFFFF7A29)
    val PureEmerald = Color(0xFF00E676)

    // Poweramp gain-mapped thermal spectrum colors (matches reference screenshot!)
    val GainCutBlue = Color(0xFF00AEEF)      // Negative dB (e.g. -16.0, -9.0)
    val GainZeroBlue = Color(0xFF2979FF)     // 0.0 dB flat
    val GainLowLime = Color(0xFF9CFF00)      // +1 to +6 dB (50..100 Hz @ 6.0)
    val GainMidYellow = Color(0xFFFFD600)    // +7 to +9.5 dB (40 Hz @ 9.0)
    val GainHighOrange = Color(0xFFFF5500)   // +10 to +15 dB (25, 32 Hz @ 12.0)

    /**
     * Maps dB gain (-15..+15 dB) to Poweramp's signature glowing track/curve color.
     */
    fun colorForGainDb(gainDb: Float, maxRangeDb: Float = 15f): Color {
        if (gainDb < -0.15f) {
            val t = (-gainDb / maxRangeDb).coerceIn(0f, 1f)
            return lerp(Color(0xFF1E88E5), GainCutBlue, t)
        }
        if (gainDb <= 0.15f) {
            return GainZeroBlue
        }
        val norm = (gainDb / maxRangeDb).coerceIn(0f, 1f)
        return when {
            norm <= 0.45f -> lerp(Color(0xFF00E676), GainLowLime, norm / 0.45f)
            norm <= 0.68f -> lerp(GainLowLime, GainMidYellow, (norm - 0.45f) / 0.23f)
            else -> lerp(GainMidYellow, GainHighOrange, (norm - 0.68f) / 0.32f)
        }
    }
}

private val AmoledColorScheme = darkColorScheme(
    primary = PowerAmoledColors.LeftCyan,
    secondary = PowerAmoledColors.GainLowLime,
    tertiary = PowerAmoledColors.RightOrange,
    background = PowerAmoledColors.BgPitchBlack,
    surface = PowerAmoledColors.SurfaceDark,
    surfaceVariant = PowerAmoledColors.SurfaceCard,
    onBackground = PowerAmoledColors.TextPrimary,
    onSurface = PowerAmoledColors.TextPrimary,
    onSurfaceVariant = PowerAmoledColors.TextSecondary,
    outline = PowerAmoledColors.BorderSubtle
)

@Composable
fun PureStereoTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AmoledColorScheme,
        content = content
    )
}
