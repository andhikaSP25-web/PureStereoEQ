package com.purestereo.eq.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
enum class EqMode(val label: String) {
    GRAPHIC("Graphic ISO"),
    PARAMETRIC("Parametric PEQ")
}

@Serializable
enum class EqTopology(val label: String, val shortLabel: String) {
    CASCADE("Cascade", "Cascade"),
    ENVELOPE("Envelope", "Envelope")
}

@Serializable
enum class StageResolutionMode(val label: String, val steps: Int, val detail: String) {
    TRIPLE_94("Maksimal (94-Titik)", 94, "Paling halus • Presisi 1/9 oktaf"),
    DUAL_63("Tinggi (63-Titik)", 63, "Halus • Presisi 1/6 oktaf"),
    SINGLE_32("Standar (32-Titik)", 32, "Ringan • Presisi 1/3 oktaf")
}

@Serializable
enum class FftBlockSize(
    val samples: Int,
    val label: String,
    val detail: String
) {
    FAST_2048(2048, "2048 • Cepat", "Respon cepat untuk video & game"),
    SMOOTH_4096(4096, "4096 • Seimbang", "Seimbang untuk harian"),
    ULTRA_8192(8192, "8192 • Halus", "Bass & vokal sangat bersih"),
    MASTER_16384(16384, "16384 • Maksimal", "Bass rendah paling halus")
}

@Serializable
enum class GraphicBandCount(
    val count: Int,
    val label: String,
    val baseQ: Double
) {
    BANDS_10(10, "10 Band", 1.414),
    BANDS_15(15, "15 Band", 2.145),
    BANDS_31(31, "31 Band", 4.318);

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

enum class ThemeColorTarget(val label: String) {
    EQ_FADERS("Slider Equalizer"),
    LEFT_CHANNEL("Jalur Kiri (L & RTA L)"),
    RIGHT_CHANNEL("Jalur Kanan (R & RTA R)"),
    CURVE_MAIN_RTA("Garis Kurva & RTA Gabungan"),
    UI_ACCENT("Tombol & Aksen Menu")
}

@Serializable
enum class ChannelPassFilterMode(
    val badge: String,
    val label: String,
    val rangeDesc: String
) {
    NONE("Filter", "Nonaktif", "Normal"),
    LOW_PASS("LPF", "Low Pass Filter", "250Hz – 20kHz ↓"),
    HIGH_PASS("HPF", "High Pass Filter", "20Hz – 200Hz ↓")
}

@Immutable
@Serializable
data class EqBand(
    val id: Int,
    val frequencyHz: Double,
    val gainDb: Double = 0.0,
    val q: Double = 1.414,
    val filterType: FilterType = FilterType.PEAKING,
    val enabled: Boolean = true
)

@Immutable
@Serializable
data class ChannelProfile(
    val preampDb: Double = 0.0,
    val trimDb: Double = 0.0,
    val bassToneDb: Double = 0.0,
    val bassFreqHz: Double = 90.0,
    val trebleToneDb: Double = 0.0,
    val trebleFreqHz: Double = 10000.0,
    val graphicBands: List<EqBand> = createDefaultGraphicBands(GraphicBandCount.BANDS_15),
    val parametricBands: List<EqBand> = createDefaultParametricBands(),
    val passFilterMode: ChannelPassFilterMode = ChannelPassFilterMode.NONE
) {
    val isChannelMuted: Boolean
        get() = trimDb <= MUTE_THRESHOLD_DB

    fun activeBands(mode: EqMode): List<EqBand> = when (mode) {
        EqMode.GRAPHIC -> graphicBands
        EqMode.PARAMETRIC -> parametricBands
    }

    /**
     * Scales band gains and tone shelves proportionally by [scalePercent] (50..200%)
     * without mutating the user's saved slider positions.
     */
    fun scaledForDsp(scalePercent: Int): ChannelProfile {
        val clampedPct = scalePercent.coerceIn(25, 200)
        if (clampedPct == 100) return this
        val factor = clampedPct / 100.0
        return copy(
            bassToneDb = bassToneDb * factor,
            trebleToneDb = trebleToneDb * factor,
            graphicBands = graphicBands.map { it.copy(gainDb = it.gainDb * factor) },
            parametricBands = parametricBands.map { it.copy(gainDb = it.gainDb * factor) }
        )
    }

    fun withPassFilterApplied(
        newMode: ChannelPassFilterMode,
        minSliderDb: Double
    ): ChannelProfile {
        val prevMode = passFilterMode
        val floorDb = (kotlin.math.round(minSliderDb * 10.0) / 10.0).coerceAtMost(0.0)
        val updatedGraphic = graphicBands.map { band ->
            val inLpfCut = isInLowPassCutRange(band.frequencyHz)
            val inHpfCut = isInHighPassCutRange(band.frequencyHz)
            val nextGain = when (newMode) {
                ChannelPassFilterMode.LOW_PASS -> when {
                    inLpfCut -> floorDb
                    prevMode == ChannelPassFilterMode.HIGH_PASS && inHpfCut -> 0.0
                    else -> band.gainDb
                }
                ChannelPassFilterMode.HIGH_PASS -> when {
                    inHpfCut -> floorDb
                    prevMode == ChannelPassFilterMode.LOW_PASS && inLpfCut -> 0.0
                    else -> band.gainDb
                }
                ChannelPassFilterMode.NONE -> when {
                    prevMode == ChannelPassFilterMode.LOW_PASS && inLpfCut -> 0.0
                    prevMode == ChannelPassFilterMode.HIGH_PASS && inHpfCut -> 0.0
                    else -> band.gainDb
                }
            }
            if (nextGain == band.gainDb) band else band.copy(gainDb = nextGain)
        }
        return copy(
            graphicBands = updatedGraphic,
            passFilterMode = newMode
        )
    }

    companion object {
        const val VOL_MIN_DB = -60.0
        const val MUTE_THRESHOLD_DB = -59.5
        const val LPF_CUT_MIN_HZ = 250.0
        const val LPF_CUT_MAX_HZ = 20000.0
        const val HPF_CUT_MIN_HZ = 20.0
        const val HPF_CUT_MAX_HZ = 200.0

        fun isInLowPassCutRange(freqHz: Double): Boolean = freqHz >= 249.5 && freqHz <= 20000.5

        fun isInHighPassCutRange(freqHz: Double): Boolean = freqHz >= 19.5 && freqHz <= 200.5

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
enum class AppLanguage(
    val code: String,
    val nativeName: String,
    val englishName: String
) {
    INDONESIAN("id", "Bahasa Indonesia", "Indonesian"),
    ENGLISH("en", "English", "English"),
    MALAY("ms", "Bahasa Melayu", "Malay"),
    SPANISH("es", "Español", "Spanish"),
    PORTUGUESE("pt", "Português", "Portuguese"),
    FRENCH("fr", "Français", "French"),
    GERMAN("de", "Deutsch", "German"),
    RUSSIAN("ru", "Русский", "Russian"),
    JAPANESE("ja", "日本語", "Japanese"),
    KOREAN("ko", "한국어", "Korean"),
    CHINESE("zh", "中文 (简体)", "Chinese (Simplified)"),
    ARABIC("ar", "العربية", "Arabic"),
    HINDI("hi", "हिन्दी", "Hindi"),
    THAI("th", "ไทย", "Thai"),
    VIETNAMESE("vi", "Tiếng Việt", "Vietnamese"),
    TURKISH("tr", "Türkçe", "Turkish")
}

@Immutable
@Serializable
data class StereoEqState(
    val masterEnabled: Boolean = false,
    val eqMode: EqMode = EqMode.GRAPHIC,
    val eqTopology: EqTopology = EqTopology.CASCADE,
    val graphicBandCount: GraphicBandCount = GraphicBandCount.BANDS_15,
    val channelMode: StereoChannelMode = StereoChannelMode.LINKED,
    val leftChannel: ChannelProfile = ChannelProfile(),
    val rightChannel: ChannelProfile = ChannelProfile(),
    val autoPreampHeadroom: Boolean = false,
    val safetyCeilingLimiter: Boolean = false,
    val smoothnessQMultiplier: Double = 1.00,
    val fftBlockSize: FftBlockSize = FftBlockSize.FAST_2048,
    val stageResolutionMode: StageResolutionMode = StageResolutionMode.SINGLE_32,
    val dualStageStaggeredEq: Boolean = false,
    val combinedRtaEnabled: Boolean = false,
    val liveSpectrumEnabled: Boolean = false,
    val outputPeakMeterEnabled: Boolean = true,
    val hardwareMonitorEnabled: Boolean = true,
    val adbDumpTrackingEnabled: Boolean = true,
    val globalMixFallback: Boolean = false,
    val headroomMarginDb: Double = -0.5,
    val maxGainRangeDb: Double = 15.0,
    val startOnBoot: Boolean = false,
    val keepScreenOn: Boolean = false,
    val appLanguage: AppLanguage = AppLanguage.INDONESIAN,
    val activePresetName: String = "Flat",
    val slidersLocked: Boolean = false,
    val eqScalePercent: Int = 100,
    val subsonicEnabled: Boolean = false,
    val subsonicFreqHz: Int = 25,
    val autoDevicePresetEnabled: Boolean = false,
    val eqFaderColorIndex: Int = DEFAULT_FADER_COLOR_INDEX,
    val leftChannelColorIndex: Int = DEFAULT_LEFT_COLOR_INDEX,
    val rightChannelColorIndex: Int = DEFAULT_RIGHT_COLOR_INDEX,
    val curveAndMainRtaColorIndex: Int = DEFAULT_CURVE_COLOR_INDEX,
    val uiAccentColorIndex: Int = DEFAULT_UI_ACCENT_COLOR_INDEX
) {
    val isChannelsIdentical: Boolean
        get() = leftChannel == rightChannel

    companion object {
        const val DEFAULT_FADER_COLOR_INDEX = 0      // Biru Muda
        const val DEFAULT_LEFT_COLOR_INDEX = 1       // Biru
        const val DEFAULT_RIGHT_COLOR_INDEX = 11     // Putih
        const val DEFAULT_CURVE_COLOR_INDEX = 9      // Kuning
        const val DEFAULT_UI_ACCENT_COLOR_INDEX = 24 // Biru Langit
    }
}

@Immutable
@Serializable
data class StereoPreset(
    val id: String,
    val name: String,
    val category: String = "Custom",
    val isBuiltIn: Boolean = false,
    val eqMode: EqMode = EqMode.GRAPHIC,
    val graphicBandCount: GraphicBandCount = GraphicBandCount.BANDS_15,
    val leftChannel: ChannelProfile,
    val rightChannel: ChannelProfile,
    val smoothnessQMultiplier: Double = 1.00
)

@Immutable
@Serializable
data class PresetBackupBundle(
    val app: String = "EqualizerSP",
    val formatVersion: Int = 1,
    val exportedAtMillis: Long = System.currentTimeMillis(),
    val presets: List<StereoPreset> = emptyList()
)

@Immutable
data class ActiveAudioSessionInfo(
    val sessionId: Int,
    val packageName: String,
    val appLabel: String,
    val isAttached: Boolean,
    val source: String = "Broadcast",
    val streamSampleRateHz: Int = 0,
    val openedAtMillis: Long = System.currentTimeMillis()
)

enum class OutputRouteCategory(
    val routeKey: String,
    val label: String
) {
    SPEAKER("route_speaker", "Speaker HP"),
    WIRED("route_wired", "Headset Kabel"),
    BLUETOOTH("route_bluetooth", "Bluetooth"),
    USB("route_usb", "USB Audio / DAC")
}

@Immutable
data class OutputDeviceProfile(
    val deviceKey: String,
    val displayName: String,
    val routeType: String,
    val sampleRateHz: Int,
    val routeCategory: OutputRouteCategory = OutputRouteCategory.SPEAKER
)

fun formatFrequencyCompact(freqHz: Double, useIso32Label: Boolean = false): String {
    return when {
        freqHz >= 9950.0 -> {
            val khz = freqHz / 1000.0
            val roundedTenth = (khz * 10.0).roundToInt()
            if (roundedTenth % 10 == 0) "${roundedTenth / 10}K"
            else String.format(java.util.Locale.US, "%.1fK", roundedTenth / 10.0)
        }
        freqHz >= 999.5 -> {
            val khz = freqHz / 1000.0
            val roundedHundredth = (khz * 100.0).roundToInt()
            when {
                roundedHundredth % 100 == 0 -> "${roundedHundredth / 100}K"
                roundedHundredth % 10 == 0 -> String.format(java.util.Locale.US, "%.1fK", roundedHundredth / 100.0)
                else -> "${String.format(java.util.Locale.US, "%.2f", roundedHundredth / 100.0).trimEnd('0').trimEnd('.')}K"
            }
        }
        useIso32Label && freqHz in 31.0..32.0 -> "32"
        else -> freqHz.roundToInt().toString()
    }
}

fun formatDbOneDecimal(db: Double): String {
    val clean = if (kotlin.math.abs(db) < 0.05) 0.0 else db
    return String.format(java.util.Locale.US, "%.1f", clean)
}
