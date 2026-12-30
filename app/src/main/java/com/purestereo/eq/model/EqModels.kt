package com.purestereo.eq.model

import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
enum class EqMode(val label: String) {
    GRAPHIC("Graphic ISO"),
    PARAMETRIC("Parametric PEQ")
}

/**
 * Band Overlap Topology (matching Poweramp Equalizer's Band Overlap setting):
 * - CASCADE: True series 64-bit Biquad cascade (adjacent bands sum organically for bold, significant impact)
 * - ENVELOPE: Monotone Cubic Hermite Spline (non-overlapping flat plateaus)
 */
@Serializable
enum class EqTopology(val label: String, val shortLabel: String) {
    CASCADE("Cascade (Poweramp Bold)", "Cascade"),
    ENVELOPE("Envelope (Flat Plateau)", "Envelope")
}

/**
 * Multi-stage DynamicsProcessing resolution architecture (all stages <= 32 bands for Android 14/15/16 AIDL safety).
 * All stages multiply inside the SAME single FFT pass -> 0% extra latency and 0% dynamic compression (MBC ratio = 1.0).
 */
@Serializable
enum class StageResolutionMode(val label: String, val steps: Int, val detail: String) {
    TRIPLE_94("94-Step Ultra-Max (Pre+LinMBC+Post)", 94, "1/9-oktaf • 3×32 band tergeser • Kehalusan Maksimal"),
    DUAL_63("63-Step Dual-Stage (Pre+Post)", 63, "1/6-oktaf • 2×32 band tergeser • Tanpa tahap MBC"),
    SINGLE_32("32-Step Classic (PreEQ)", 32, "1/3-oktaf • 1×32 band • Kompatibilitas dasar")
}

/**
 * FFT Block Size for Android DynamicsProcessing (VARIANT_FAVOR_FREQUENCY_RESOLUTION).
 */
@Serializable
enum class FftBlockSize(
    val samples: Int,
    val label: String,
    val detail: String
) {
    FAST_2048(2048, "2048 (Low Latency)", "~42 ms • 23.4 Hz/bin (Video/Game)"),
    SMOOTH_4096(4096, "4096 (Hi-Fi Smooth)", "~85 ms • 11.7 Hz/bin (Balanced)"),
    ULTRA_8192(8192, "8192 (Poweramp Ultra)", "~170 ms • 5.9 Hz/bin (Halus & Bersih)"),
    MASTER_16384(16384, "16384 (Studio Max)", "~341 ms • 2.9 Hz/bin (Halus Maksimal 20 Hz)")
}

@Serializable
enum class GraphicBandCount(
    val count: Int,
    val label: String,
    val baseQ: Double
) {
    // Exact ISO fractional-octave Q factors for rich, natural, non-muddy Cascade summing
    BANDS_10(10, "10 Band", 1.414),  // 1-octave Q
    BANDS_15(15, "15 Band", 2.145),  // 2/3-octave Q
    BANDS_31(31, "31 Band", 4.318);  // Exact ISO 1/3-octave Q = sqrt(2^(1/3)) / (2^(1/3) - 1)

    fun frequencies(): List<Double> = when (this) {
        BANDS_10 -> ISO_10_FREQS
        BANDS_15 -> ISO_15_FREQS
        BANDS_31 -> ISO_31_FREQS
    }

    companion object {
        val ISO_10_FREQS = listOf(
            31.5, 63.0, 125.0, 250.0, 500.0,
            1000.0, 2000.0, 4000.0, 8000.0, 16000.0
        )

        val ISO_15_FREQS = listOf(
            25.0, 40.0, 63.0, 100.0, 160.0,
            250.0, 400.0, 630.0, 1000.0, 1600.0,
            2500.0, 4000.0, 6300.0, 10000.0, 16000.0
        )

        val ISO_31_FREQS = listOf(
            20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0,
            200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0,
            2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0,
            20000.0
        )
    }
}

@Serializable
enum class FilterType(val shortLabel: String, val fullName: String) {
    PEAKING("PK", "Peaking Bell"),
    LOW_SHELF("LS", "Low Shelf"),
    HIGH_SHELF("HS", "High Shelf"),
    LOW_PASS("LP", "Low Pass"),
    HIGH_PASS("HP", "High Pass"),
    NOTCH("NT", "Notch Cut"),
    BAND_PASS("BP", "Band Pass")
}

@Serializable
enum class StereoChannelMode(val label: String, val badge: String) {
    LINKED("Stereo Linked (L+R)", "L+R"),
    LEFT_ONLY("Left Channel Only", "LEFT"),
    RIGHT_ONLY("Right Channel Only", "RIGHT"),
    SPLIT_VIEW("Dual Split L / R", "L | R")
}

@Serializable
data class EqBand(
    val id: Int,
    val frequencyHz: Double,
    val gainDb: Double = 0.0,
    val q: Double = 1.414,
    val filterType: FilterType = FilterType.PEAKING,
    val enabled: Boolean = true
)

@Serializable
data class ChannelProfile(
    val preampDb: Double = 0.0,
    val trimDb: Double = 0.0,
    val bassToneDb: Double = 0.0,
    val bassFreqHz: Double = 90.0,
    val trebleToneDb: Double = 0.0,
    val trebleFreqHz: Double = 10000.0,
    val graphicBands: List<EqBand> = createDefaultGraphicBands(GraphicBandCount.BANDS_31),
    val parametricBands: List<EqBand> = createDefaultParametricBands()
) {
    fun activeBands(mode: EqMode): List<EqBand> = when (mode) {
        EqMode.GRAPHIC -> graphicBands
        EqMode.PARAMETRIC -> parametricBands
    }

    companion object {
        fun createDefaultGraphicBands(bandCount: GraphicBandCount): List<EqBand> {
            return bandCount.frequencies().mapIndexed { index, freq ->
                EqBand(
                    id = index,
                    frequencyHz = freq,
                    gainDb = 0.0,
                    q = bandCount.baseQ,
                    filterType = FilterType.PEAKING,
                    enabled = true
                )
            }
        }

        fun createDefaultParametricBands(): List<EqBand> = listOf(
            EqBand(0, 32.0, 0.0, 0.75, FilterType.LOW_SHELF, true),
            EqBand(1, 64.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(2, 125.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(3, 250.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(4, 500.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(5, 1000.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(6, 2000.0, 0.0, 1.40, FilterType.PEAKING, true),
            EqBand(7, 4000.0, 0.0, 1.60, FilterType.PEAKING, true),
            EqBand(8, 8000.0, 0.0, 1.80, FilterType.PEAKING, true),
            EqBand(9, 14000.0, 0.0, 0.75, FilterType.HIGH_SHELF, true)
        )
    }
}

@Serializable
data class StereoEqState(
    val masterEnabled: Boolean = true,
    val eqMode: EqMode = EqMode.GRAPHIC,
    // TRUE CASCADE by default for bold, significant Poweramp-grade response!
    val eqTopology: EqTopology = EqTopology.CASCADE,
    val graphicBandCount: GraphicBandCount = GraphicBandCount.BANDS_31,
    val channelMode: StereoChannelMode = StereoChannelMode.LINKED,
    val leftChannel: ChannelProfile = ChannelProfile(),
    val rightChannel: ChannelProfile = ChannelProfile(),
    // Auto-0dB Headroom Guard (crisp -0.5 dB ceiling by default so boosts stay bold & never clip!)
    val autoPreampHeadroom: Boolean = true,
    // Hardware post-limiter OFF by default -> 0% dynamic range compression
    val safetyCeilingLimiter: Boolean = false,
    // Cascade Q-width multiplier (1.00 = authentic ISO Cascade, < 1.0 = warmer/bolder overlap, > 1.0 = tighter)
    val smoothnessQMultiplier: Double = 1.00,
    // Studio Max 16384 FFT (2.9 Hz/bin down to 20 Hz) by default for maximum smoothness!
    val fftBlockSize: FftBlockSize = FftBlockSize.MASTER_16384,
    // 94-Step Triple-Stage (Pre32 + LinearMBC32 + Post32) default for maximum smoothness (1/9 octave)
    val stageResolutionMode: StageResolutionMode = StageResolutionMode.TRIPLE_94,
    // Legacy compatibility flag synced with stageResolutionMode
    val dualStageStaggeredEq: Boolean = true,
    // Live Real-Time Audio Spectrum (RTA) & 0 dB Peak Meter overlay
    val liveSpectrumEnabled: Boolean = true,
    // ADB DUMP AudioFlinger advanced session & sample-rate tracker
    val adbDumpTrackingEnabled: Boolean = true,
    // Global output mix (Session 0) fallback ONLY when no per-app sessions are active
    val globalMixFallback: Boolean = true,
    // Crisp -0.5 dB default reserve so Cascade EQ changes feel bold & significant without clipping
    val headroomMarginDb: Double = -0.5,
    // Max fader range (+/- 15 dB default like Poweramp, expandable to +/- 24 dB)
    val maxGainRangeDb: Double = 15.0,
    val startOnBoot: Boolean = true,
    val activePresetName: String = "Flat Reference (0 dB)"
) {
    val isChannelsIdentical: Boolean
        get() = leftChannel == rightChannel
}

@Serializable
data class StereoPreset(
    val id: String,
    val name: String,
    val category: String = "Custom",
    val isBuiltIn: Boolean = false,
    val eqMode: EqMode = EqMode.GRAPHIC,
    val graphicBandCount: GraphicBandCount = GraphicBandCount.BANDS_31,
    val leftChannel: ChannelProfile,
    val rightChannel: ChannelProfile,
    val smoothnessQMultiplier: Double = 1.00
)

data class ActiveAudioSessionInfo(
    val sessionId: Int,
    val packageName: String,
    val appLabel: String,
    val isAttached: Boolean,
    val source: String = "Broadcast",
    val streamSampleRateHz: Int = 0,
    val openedAtMillis: Long = System.currentTimeMillis()
)

data class OutputDeviceProfile(
    val deviceKey: String,
    val displayName: String,
    val routeType: String,
    val sampleRateHz: Int
)

fun formatFrequencyCompact(freqHz: Double): String {
    return when {
        freqHz >= 10000.0 -> {
            val khz = freqHz / 1000.0
            if ((khz * 10).roundToInt() % 10 == 0) "${khz.roundToInt()}K"
            else String.format(java.util.Locale.US, "%.1fK", khz)
        }
        freqHz >= 1000.0 -> {
            val khz = freqHz / 1000.0
            when {
                (khz * 100).roundToInt() % 100 == 0 -> "${khz.roundToInt()}K"
                (khz * 10).roundToInt() % 10 == 0 -> String.format(java.util.Locale.US, "%.1fK", khz)
                else -> String.format(java.util.Locale.US, "%.2fK", khz).trimEnd('0').trimEnd('.') + ""
            }.let { formatted ->
                if (formatted.endsWith("K")) formatted else "${formatted}K"
            }
        }
        freqHz in 31.0..32.0 -> "32"
        else -> freqHz.roundToInt().toString()
    }
}

fun formatDbOneDecimal(db: Double): String {
    val clamped = if (kotlin.math.abs(db) < 0.05) 0.0 else db
    return String.format(java.util.Locale.US, "%.1f", clamped)
}
