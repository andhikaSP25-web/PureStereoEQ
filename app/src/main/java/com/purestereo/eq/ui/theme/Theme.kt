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
     * 36 distinct, high-contrast AMOLED colors (common + aesthetic) — deliberately zero red hues
     * so [ClipRed] (> 0 dB / CLIP!) never clashes. Indices 0..11 match v3.2.x defaults identically.
     */
    val Palette36: List<SwatchColorOption> = listOf(
        // 0..11: Classic v3.2 palette (preserved identically for existing users)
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
        SwatchColorOption(11, "Perak", Color(0xFFECEFF1)),
        // 12..23: Warna Umum Populer
        SwatchColorOption(12, "Putih", Color(0xFFFFFFFF)),
        SwatchColorOption(13, "Abu Terang", Color(0xFFB0BEC5)),
        SwatchColorOption(14, "Biru Langit", Color(0xFF40C4FF)),
        SwatchColorOption(15, "Biru Laut", Color(0xFF0288D1)),
        SwatchColorOption(16, "Kobalt", Color(0xFF3D5AFE)),
        SwatchColorOption(17, "Hijau Daun", Color(0xFF4CAF50)),
        SwatchColorOption(18, "Hijau Limau", Color(0xFFAEEA00)),
        SwatchColorOption(19, "Kuning Lemon", Color(0xFFFFEE58)),
        SwatchColorOption(20, "Emas", Color(0xFFFFC107)),
        SwatchColorOption(21, "Oranye", Color(0xFFFF9100)),
        SwatchColorOption(22, "Pink Pastel", Color(0xFFF48FB1)),
        SwatchColorOption(23, "Ungu Tua", Color(0xFF7C4DFF)),
        // 24..35: Warna Menarik / Estetik AMOLED
        SwatchColorOption(24, "Es Biru", Color(0xFF80D8FF)),
        SwatchColorOption(25, "Mint", Color(0xFF69F0AE)),
        SwatchColorOption(26, "Jade", Color(0xFF00C853)),
        SwatchColorOption(27, "Teal", Color(0xFF009688)),
        SwatchColorOption(28, "Safir", Color(0xFF304FFE)),
        SwatchColorOption(29, "Periwinkle", Color(0xFF8C9EFF)),
        SwatchColorOption(30, "Lavender", Color(0xFFB388FF)),
        SwatchColorOption(31, "Lilac", Color(0xFFEA80FC)),
        SwatchColorOption(32, "Orkid", Color(0xFFCE93D8)),
        SwatchColorOption(33, "Pistachio", Color(0xFFC6FF00)),
        SwatchColorOption(34, "Champagne", Color(0xFFFFE082)),
        SwatchColorOption(35, "Aprikot", Color(0xFFFFB74D))
    )

    val PALETTE_LAST_INDEX: Int get() = Palette36.lastIndex

    fun paletteColor(index: Int): Color {
        return Palette36[index.coerceIn(0, Palette36.lastIndex)].color
    }

    fun paletteName(index: Int): String {
        return Palette36[index.coerceIn(0, Palette36.lastIndex)].name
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
