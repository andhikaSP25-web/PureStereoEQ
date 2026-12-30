package com.purestereo.eq.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

data class SwatchColorOption(
    val index: Int,
    val name: String,
    val color: Color
)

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

    /**
     * Strictly reserved ONLY for Clipping (> 0 dBFS) and Over-0dB curve warnings.
     * None of the 12 user-selectable palette colors use red or red-orange.
     */
    val ClipRed = Color(0xFFFF1744)
    val HeadroomWarnYellow = Color(0xFFFFEA00)

    // Default semantic accents
    val LeftCyan = Color(0xFF00E5FF)
    val RightOrange = Color(0xFFFFAB00)
    val PureEmerald = Color(0xFF00E676)
    val GainCutBlue = Color(0xFF00B8D4)
    val GainZeroBlue = Color(0xFF2979FF)
    val GainLowLime = Color(0xFF76FF03)
    val GainMidYellow = Color(0xFFFFD600)
    val GainHighOrange = Color(0xFFFFAB00)

    /**
     * 12 distinct, high-contrast AMOLED colors — deliberately zero red hues so ClipRed never clashes.
     */
    val Palette12: List<SwatchColorOption> = listOf(
        SwatchColorOption(0, "Cyan", Color(0xFF00E5FF)),
        SwatchColorOption(1, "Biru", Color(0xFF2979FF)),
        SwatchColorOption(2, "Indigo", Color(0xFF651FFF)),
        SwatchColorOption(3, "Ungu", Color(0xFFD500F9)),
        SwatchColorOption(4, "Magenta", Color(0xFFF500A3)),
        SwatchColorOption(5, "Zamrud", Color(0xFF00E676)),
        SwatchColorOption(6, "Hijau Neon", Color(0xFF76FF03)),
        SwatchColorOption(7, "Toska", Color(0xFF1DE9B6)),
        SwatchColorOption(8, "Akuamarin", Color(0xFF00B8D4)),
        SwatchColorOption(9, "Kuning", Color(0xFFFFD600)),
        SwatchColorOption(10, "Amber", Color(0xFFFFAB00)),
        SwatchColorOption(11, "Perak", Color(0xFFECEFF1))
    )

    fun paletteColor(index: Int): Color {
        return Palette12[index.coerceIn(0, Palette12.lastIndex)].color
    }

    fun paletteName(index: Int): String {
        return Palette12[index.coerceIn(0, Palette12.lastIndex)].name
    }
}

@Composable
fun PureStereoTheme(
    primaryAccent: Color = PowerAmoledColors.LeftCyan,
    secondaryAccent: Color = PowerAmoledColors.PureEmerald,
    tertiaryAccent: Color = PowerAmoledColors.RightOrange,
    content: @Composable () -> Unit
) {
    val scheme = darkColorScheme(
        primary = primaryAccent,
        secondary = secondaryAccent,
        tertiary = tertiaryAccent,
        background = PowerAmoledColors.BgPitchBlack,
        surface = PowerAmoledColors.SurfaceDark,
        surfaceVariant = PowerAmoledColors.SurfaceCard,
        onBackground = PowerAmoledColors.TextPrimary,
        onSurface = PowerAmoledColors.TextPrimary,
        onSurfaceVariant = PowerAmoledColors.TextSecondary,
        outline = PowerAmoledColors.BorderSubtle
    )
    MaterialTheme(
        colorScheme = scheme,
        content = content
    )
}
