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
     * Dedicated highlight color for Clipping (> 0 dBFS) and Over-0dB curve warnings.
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
     * 36 standard, universally recognized colors (Merah, Kuning, Hijau, Biru, Coklat, Oranye,
     * Ungu, Pink, Putih, Abu-Abu, dll.) with clean light/medium/dark variations for AMOLED displays.
     */
    val Palette36: List<SwatchColorOption> = listOf(
        // 0..11: Warna Standar Utama (terlihat langsung di baris awal & serasi dengan default)
        SwatchColorOption(0, "Biru Muda", Color(0xFF00E5FF)),
        SwatchColorOption(1, "Biru", Color(0xFF2979FF)),
        SwatchColorOption(2, "Biru Tua", Color(0xFF1E40AF)),
        SwatchColorOption(3, "Ungu", Color(0xFF9C27B0)),
        SwatchColorOption(4, "Pink", Color(0xFFFF4081)),
        SwatchColorOption(5, "Hijau", Color(0xFF00E676)),
        SwatchColorOption(6, "Hijau Terang", Color(0xFF76FF03)),
        SwatchColorOption(7, "Hijau Toska", Color(0xFF1DE9B6)),
        SwatchColorOption(8, "Merah", Color(0xFFFF3B30)),
        SwatchColorOption(9, "Kuning", Color(0xFFFFD600)),
        SwatchColorOption(10, "Oranye", Color(0xFFFF9800)),
        SwatchColorOption(11, "Putih", Color(0xFFFFFFFF)),
        // 12..23: Warna Standar Populer (Merah, Oranye, Kuning, Emas, Coklat, Krem, Abu-Abu)
        SwatchColorOption(12, "Merah Muda", Color(0xFFFF80AB)),
        SwatchColorOption(13, "Merah Tua", Color(0xFFC62828)),
        SwatchColorOption(14, "Oranye Muda", Color(0xFFFFB74D)),
        SwatchColorOption(15, "Oranye Tua", Color(0xFFE65100)),
        SwatchColorOption(16, "Kuning Muda", Color(0xFFFFF176)),
        SwatchColorOption(17, "Kuning Emas", Color(0xFFFFC107)),
        SwatchColorOption(18, "Coklat Muda", Color(0xFFBCAAA4)),
        SwatchColorOption(19, "Coklat", Color(0xFF8D6E63)),
        SwatchColorOption(20, "Coklat Tua", Color(0xFF5D4037)),
        SwatchColorOption(21, "Krem", Color(0xFFFFE0B2)),
        SwatchColorOption(22, "Abu Muda", Color(0xFFCFD8DC)),
        SwatchColorOption(23, "Abu-Abu", Color(0xFF90A4AE)),
        // 24..35: Variasi Biru, Hijau, Ungu, Pink & Perak yang Umum Dikenal
        SwatchColorOption(24, "Biru Langit", Color(0xFF40C4FF)),
        SwatchColorOption(25, "Biru Laut", Color(0xFF0288D1)),
        SwatchColorOption(26, "Biru Dongker", Color(0xFF303F9F)),
        SwatchColorOption(27, "Hijau Muda", Color(0xFFAEEA00)),
        SwatchColorOption(28, "Hijau Daun", Color(0xFF4CAF50)),
        SwatchColorOption(29, "Hijau Tua", Color(0xFF2E7D32)),
        SwatchColorOption(30, "Ungu Muda", Color(0xFFCE93D8)),
        SwatchColorOption(31, "Ungu Terang", Color(0xFFD500F9)),
        SwatchColorOption(32, "Ungu Tua", Color(0xFF6A1B9A)),
        SwatchColorOption(33, "Pink Muda", Color(0xFFF8BBD0)),
        SwatchColorOption(34, "Pink Tua", Color(0xFFC2185B)),
        SwatchColorOption(35, "Perak", Color(0xFFECEFF1))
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
