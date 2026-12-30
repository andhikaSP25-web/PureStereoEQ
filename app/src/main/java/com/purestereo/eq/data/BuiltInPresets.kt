package com.purestereo.eq.data

import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StereoPreset

object BuiltInPresets {

    private fun build31Bands(gainByFreq: Map<Double, Double>): List<EqBand> {
        return GraphicBandCount.BANDS_31.frequencies().mapIndexed { index, freq ->
            val matchedGain = gainByFreq.entries.minByOrNull { kotlin.math.abs(it.key - freq) }
                ?.takeIf { kotlin.math.abs(it.key - freq) / freq < 0.08 }
                ?.value ?: 0.0
            EqBand(
                id = index,
                frequencyHz = freq,
                gainDb = matchedGain,
                q = GraphicBandCount.BANDS_31.baseQ,
                filterType = FilterType.PEAKING,
                enabled = true
            )
        }
    }

    val all: List<StereoPreset> by lazy {
        val flatProfile = ChannelProfile()

        // Matches the deep sub-bass punch curve from the Poweramp reference screenshot without compression
        val deepCleanSubBassBands = build31Bands(
            mapOf(
                20.0 to -6.0,
                25.0 to 10.5,
                31.5 to 10.5,
                40.0 to 8.0,
                50.0 to 5.5,
                63.0 to 4.5,
                80.0 to 3.0,
                100.0 to 1.5,
                200.0 to -1.5,
                250.0 to -1.8,
                3150.0 to 1.5,
                6300.0 to 2.0,
                10000.0 to 2.5,
                16000.0 to 2.0
            )
        )
        val deepSubProfile = ChannelProfile(
            preampDb = -11.0,
            graphicBands = deepCleanSubBassBands
        )

        // Harman Target IEM Smooth Curve
        val harmanBands = build31Bands(
            mapOf(
                20.0 to 5.5, 25.0 to 5.5, 31.5 to 5.2, 40.0 to 4.8, 50.0 to 4.0,
                63.0 to 3.0, 80.0 to 2.0, 100.0 to 1.0, 160.0 to -0.8, 200.0 to -1.2,
                250.0 to -1.0, 1000.0 to 0.5, 2000.0 to 2.2, 2500.0 to 3.0, 3150.0 to 3.2,
                4000.0 to 2.2, 6300.0 to -1.2, 8000.0 to 0.8, 12500.0 to 2.5, 16000.0 to 2.0
            )
        )
        val harmanProfile = ChannelProfile(preampDb = -5.8, graphicBands = harmanBands)

        // Warm Audiophile Vocal
        val vocalBands = build31Bands(
            mapOf(
                31.5 to 2.0, 40.0 to 2.5, 50.0 to 2.2, 63.0 to 1.5,
                200.0 to -1.2, 500.0 to 1.0, 800.0 to 1.8, 1000.0 to 2.4,
                1250.0 to 2.6, 1600.0 to 2.5, 2000.0 to 2.0, 2500.0 to 1.5,
                6300.0 to -1.8, 8000.0 to -1.0, 12500.0 to 2.0, 16000.0 to 2.5
            )
        )
        val vocalProfile = ChannelProfile(preampDb = -3.0, graphicBands = vocalBands)

        // Hi-Res Air & Clarity (Parametric PEQ Showcase)
        val hiResPeq = listOf(
            EqBand(0, 36.0, 4.2, 0.72, FilterType.LOW_SHELF, true),
            EqBand(1, 210.0, -2.0, 1.45, FilterType.PEAKING, true),
            EqBand(2, 1400.0, 1.4, 1.20, FilterType.PEAKING, true),
            EqBand(3, 3200.0, 2.2, 1.50, FilterType.PEAKING, true),
            EqBand(4, 6800.0, -1.6, 2.60, FilterType.PEAKING, true),
            EqBand(5, 13500.0, 3.4, 0.75, FilterType.HIGH_SHELF, true)
        )
        val hiResProfile = ChannelProfile(
            preampDb = -4.5,
            parametricBands = hiResPeq,
            graphicBands = harmanBands
        )

        // Dual-Channel Stereo Stage Imaging (Subtle asymmetric L vs R spectral contour)
        val stageLeft = ChannelProfile(
            preampDb = -3.8,
            graphicBands = build31Bands(
                mapOf(
                    31.5 to 3.2, 40.0 to 3.0, 50.0 to 2.5,
                    250.0 to -1.0, 800.0 to 1.2, 1600.0 to -0.6,
                    3150.0 to 2.2, 6300.0 to 0.8, 12500.0 to 2.8, 16000.0 to 2.2
                )
            )
        )
        val stageRight = ChannelProfile(
            preampDb = -3.8,
            graphicBands = build31Bands(
                mapOf(
                    31.5 to 3.0, 40.0 to 3.2, 50.0 to 2.5,
                    250.0 to -0.8, 800.0 to -0.5, 1600.0 to 1.3,
                    3150.0 to 1.0, 5000.0 to 2.1, 10000.0 to 2.6, 16000.0 to 3.0
                )
            )
        )

        // Asymmetric Driver / Ear Calibration Demo (Right +1.8 dB upper-mid/air balance)
        val calLeft = ChannelProfile(
            preampDb = -2.5,
            trimDb = -0.5,
            graphicBands = build31Bands(mapOf(40.0 to 2.0, 50.0 to 2.0, 3150.0 to 1.0, 10000.0 to 1.5))
        )
        val calRight = ChannelProfile(
            preampDb = -2.5,
            trimDb = 0.0,
            graphicBands = build31Bands(mapOf(40.0 to 2.0, 50.0 to 2.0, 2500.0 to 2.0, 4000.0 to 2.2, 10000.0 to 2.8, 12500.0 to 2.5))
        )

        listOf(
            StereoPreset(
                id = "builtin_flat",
                name = "Flat Reference (0 dB)",
                category = "Reference",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = flatProfile,
                rightChannel = flatProfile
            ),
            StereoPreset(
                id = "builtin_deep_sub",
                name = "Power Sub-Bass Clean",
                category = "Bass",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = deepSubProfile,
                rightChannel = deepSubProfile
            ),
            StereoPreset(
                id = "builtin_harman_iem",
                name = "Harman Target Smooth",
                category = "Audiophile",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = harmanProfile,
                rightChannel = harmanProfile
            ),
            StereoPreset(
                id = "builtin_vocal_warm",
                name = "Warm Audiophile Vocal",
                category = "Vocal",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = vocalProfile,
                rightChannel = vocalProfile
            ),
            StereoPreset(
                id = "builtin_hires_peq",
                name = "Hi-Res Parametric Air",
                category = "Parametric",
                isBuiltIn = true,
                eqMode = EqMode.PARAMETRIC,
                leftChannel = hiResProfile,
                rightChannel = hiResProfile
            ),
            StereoPreset(
                id = "builtin_stereo_stage",
                name = "Stereo Stage L≠R Imaging",
                category = "Dual L/R",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = stageLeft,
                rightChannel = stageRight
            ),
            StereoPreset(
                id = "builtin_lr_calibration",
                name = "L/R Driver Balance Cal",
                category = "Dual L/R",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = calLeft,
                rightChannel = calRight
            )
        )
    }
}
