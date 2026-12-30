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

        val bassBands = build31Bands(
            mapOf(
                25.0 to 7.5,
                31.5 to 8.0,
                40.0 to 6.5,
                50.0 to 5.0,
                63.0 to 3.5,
                80.0 to 2.0,
                100.0 to 1.0,
                200.0 to -1.2,
                250.0 to -1.2,
                4000.0 to 1.2,
                8000.0 to 2.0,
                12500.0 to 2.2
            )
        )
        val bassProfile = ChannelProfile(preampDb = -9.5, graphicBands = bassBands)

        val harmanBands = build31Bands(
            mapOf(
                20.0 to 5.0, 25.0 to 5.0, 31.5 to 4.8, 40.0 to 4.2, 50.0 to 3.5,
                63.0 to 2.5, 80.0 to 1.5, 160.0 to -0.8, 200.0 to -1.0,
                2000.0 to 2.0, 2500.0 to 2.8, 3150.0 to 3.0,
                4000.0 to 2.0, 6300.0 to -1.0, 10000.0 to 2.0, 16000.0 to 1.8
            )
        )
        val harmanProfile = ChannelProfile(preampDb = -6.0, graphicBands = harmanBands)

        val vocalBands = build31Bands(
            mapOf(
                40.0 to 2.0, 50.0 to 1.8, 63.0 to 1.2,
                200.0 to -1.2, 500.0 to 1.0, 800.0 to 1.8, 1000.0 to 2.4,
                1250.0 to 2.5, 1600.0 to 2.4, 2000.0 to 1.8, 2500.0 to 1.2,
                6300.0 to -1.2, 12500.0 to 1.8, 16000.0 to 2.0
            )
        )
        val vocalProfile = ChannelProfile(preampDb = -3.5, graphicBands = vocalBands)

        val clearBands = build31Bands(
            mapOf(
                31.5 to 3.0, 40.0 to 3.0, 50.0 to 2.0,
                200.0 to -1.5, 250.0 to -1.2,
                2500.0 to 1.5, 4000.0 to 2.2, 6300.0 to 1.5,
                10000.0 to 3.2, 12500.0 to 3.5, 16000.0 to 3.0
            )
        )
        val clearProfile = ChannelProfile(preampDb = -5.0, graphicBands = clearBands)

        listOf(
            StereoPreset(
                id = "builtin_flat",
                name = "Flat",
                category = "Standar",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = flatProfile,
                rightChannel = flatProfile
            ),
            StereoPreset(
                id = "builtin_deep_sub",
                name = "Extra Bass",
                category = "Bass",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = bassProfile,
                rightChannel = bassProfile
            ),
            StereoPreset(
                id = "builtin_harman_iem",
                name = "Harman",
                category = "Seimbang",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = harmanProfile,
                rightChannel = harmanProfile
            ),
            StereoPreset(
                id = "builtin_vocal_warm",
                name = "Vokal",
                category = "Vokal",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = vocalProfile,
                rightChannel = vocalProfile
            ),
            StereoPreset(
                id = "builtin_hires_peq",
                name = "Jernih",
                category = "Treble",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                leftChannel = clearProfile,
                rightChannel = clearProfile
            )
        )
    }
}
