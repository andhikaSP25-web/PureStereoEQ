package com.purestereo.eq.data

import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StereoPreset

object BuiltInPresets {

    private fun build15Bands(gainByFreq: Map<Double, Double>): List<EqBand> {
        return GraphicBandCount.BANDS_15.frequencies().mapIndexed { index, freq ->
            val matchedGain = gainByFreq.entries.minByOrNull { kotlin.math.abs(it.key - freq) }
                ?.takeIf { kotlin.math.abs(it.key - freq) / freq < 0.08 }
                ?.value ?: 0.0
            EqBand(
                id = index,
                frequencyHz = freq,
                gainDb = matchedGain,
                q = GraphicBandCount.BANDS_15.baseQ,
                filterType = FilterType.PEAKING,
                enabled = true
            )
        }
    }

    val all: List<StereoPreset> by lazy {
        val flatProfile = ChannelProfile(
            graphicBands = ChannelProfile.createDefaultGraphicBands(GraphicBandCount.BANDS_15)
        )

        val bassBands = build15Bands(
            mapOf(
                25.0 to 7.0,
                40.0 to 6.5,
                63.0 to 4.0,
                100.0 to 1.5,
                250.0 to -1.2,
                4000.0 to 1.2,
                10000.0 to 2.0,
                16000.0 to 1.8
            )
        )
        val bassProfile = ChannelProfile(preampDb = -9.0, graphicBands = bassBands)

        val harmanBands = build15Bands(
            mapOf(
                25.0 to 4.8,
                40.0 to 4.2,
                63.0 to 2.6,
                100.0 to 1.0,
                160.0 to -0.8,
                2500.0 to 2.6,
                4000.0 to 2.0,
                6300.0 to -1.0,
                10000.0 to 2.0,
                16000.0 to 1.8
            )
        )
        val harmanProfile = ChannelProfile(preampDb = -6.0, graphicBands = harmanBands)

        val vocalBands = build15Bands(
            mapOf(
                40.0 to 1.8,
                63.0 to 1.2,
                250.0 to -1.0,
                630.0 to 1.2,
                1000.0 to 2.4,
                1600.0 to 2.4,
                2500.0 to 1.5,
                6300.0 to -1.0,
                10000.0 to 1.6,
                16000.0 to 1.8
            )
        )
        val vocalProfile = ChannelProfile(preampDb = -3.5, graphicBands = vocalBands)

        val clearBands = build15Bands(
            mapOf(
                40.0 to 3.0,
                63.0 to 1.5,
                250.0 to -1.2,
                2500.0 to 1.5,
                4000.0 to 2.2,
                6300.0 to 1.5,
                10000.0 to 3.2,
                16000.0 to 3.0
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
                graphicBandCount = GraphicBandCount.BANDS_15,
                leftChannel = flatProfile,
                rightChannel = flatProfile
            ),
            StereoPreset(
                id = "builtin_deep_sub",
                name = "Extra Bass",
                category = "Bass",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = GraphicBandCount.BANDS_15,
                leftChannel = bassProfile,
                rightChannel = bassProfile
            ),
            StereoPreset(
                id = "builtin_harman_iem",
                name = "Harman",
                category = "Seimbang",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = GraphicBandCount.BANDS_15,
                leftChannel = harmanProfile,
                rightChannel = harmanProfile
            ),
            StereoPreset(
                id = "builtin_vocal_warm",
                name = "Vokal",
                category = "Vokal",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = GraphicBandCount.BANDS_15,
                leftChannel = vocalProfile,
                rightChannel = vocalProfile
            ),
            StereoPreset(
                id = "builtin_hires_peq",
                name = "Jernih",
                category = "Treble",
                isBuiltIn = true,
                eqMode = EqMode.GRAPHIC,
                graphicBandCount = GraphicBandCount.BANDS_15,
                leftChannel = clearProfile,
                rightChannel = clearProfile
            )
        )
    }
}
