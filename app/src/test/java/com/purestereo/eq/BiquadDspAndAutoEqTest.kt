package com.purestereo.eq

import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.data.AutoEqParser
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BiquadDspAndAutoEqTest {

    @Test
    fun flatChannelsProduceZeroDbAcrossAll64SubBands() {
        val flat = ChannelProfile()
        val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = flat,
            right = flat,
            mode = EqMode.GRAPHIC,
            smoothnessQMultiplier = 0.85,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.3,
            sampleRateHz = 48000.0
        )

        assertEquals(64, leftSpec.subBands.size)
        assertEquals(64, rightSpec.subBands.size)
        assertEquals(0f, leftSpec.effectiveInputGainDb, 0.001f)
        assertEquals(0f, rightSpec.effectiveInputGainDb, 0.001f)
        assertTrue(leftSpec.subBands.all { abs(it.gainDb) < 0.001f })
        assertTrue(rightSpec.subBands.all { abs(it.gainDb) < 0.001f })
    }

    @Test
    fun leftAndRightChannelsProcessFrequenciesIndependentlyWithoutBleed() {
        val left = ChannelProfile(
            parametricBands = listOf(
                EqBand(0, 63.0, 9.0, 1.4, FilterType.PEAKING, true),
                EqBand(1, 8000.0, 0.0, 1.4, FilterType.PEAKING, true)
            )
        )
        val right = ChannelProfile(
            parametricBands = listOf(
                EqBand(0, 63.0, -6.0, 1.4, FilterType.PEAKING, true),
                EqBand(1, 8000.0, 7.5, 1.4, FilterType.PEAKING, true)
            )
        )

        val cascadeL = BiquadDspMath.buildChannelCascade(left, EqMode.PARAMETRIC, 48000.0, 1.0)
        val cascadeR = BiquadDspMath.buildChannelCascade(right, EqMode.PARAMETRIC, 48000.0, 1.0)

        assertEquals(9.0, BiquadDspMath.evaluateCascadeDb(cascadeL, 63.0, 48000.0), 0.05)
        assertEquals(-6.0, BiquadDspMath.evaluateCascadeDb(cascadeR, 63.0, 48000.0), 0.05)
        assertEquals(0.0, BiquadDspMath.evaluateCascadeDb(cascadeL, 8000.0, 48000.0), 0.15)
        assertEquals(7.5, BiquadDspMath.evaluateCascadeDb(cascadeR, 8000.0, 48000.0), 0.05)
    }

    @Test
    fun subBass20HzRemainsNumericallyAccurateIn64BitPrecision() {
        val subBand = EqBand(
            id = 0,
            frequencyHz = 20.0,
            gainDb = 12.0,
            q = 2.0,
            filterType = FilterType.PEAKING,
            enabled = true
        )
        val biquad = BiquadDspMath.designBiquad(subBand, 48000.0)
        val centerDb = biquad.magnitudeDbAt(20.0, 48000.0)
        val farHighDb = biquad.magnitudeDbAt(4000.0, 48000.0)

        assertEquals(12.0, centerDb, 0.02)
        assertEquals(0.0, farHighDb, 0.02)
    }

    @Test
    fun zeroCompressionAutoPreampProtectsHeadroomWhilePreservingStereoBalance() {
        val left = ChannelProfile(
            trimDb = 1.0,
            parametricBands = listOf(EqBand(0, 100.0, 8.0, 0.8, FilterType.PEAKING, true))
        )
        val right = ChannelProfile(
            trimDb = -1.0,
            parametricBands = listOf(EqBand(0, 100.0, 2.0, 0.8, FilterType.PEAKING, true))
        )

        val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = left,
            right = right,
            mode = EqMode.PARAMETRIC,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.3,
            sampleRateHz = 48000.0
        )

        // Relative 2.0 dB trim difference between L (+1) and R (-1) must remain intact
        assertEquals(2.0f, leftSpec.effectiveInputGainDb - rightSpec.effectiveInputGainDb, 0.02f)
        // Worst channel (Left ~ +8 dB EQ + 1 dB trim = +9 dB) must be attenuated below 0 dBFS
        val maxOutputPeakL = leftSpec.peakBoostDb + leftSpec.effectiveInputGainDb
        assertTrue("Expected net peak <= 0 dBFS, got $maxOutputPeakL", maxOutputPeakL <= 0.01)
    }

    @Test
    fun autoEqParserParsesParametricAndGraphicProfiles() {
        val peqText = """
            Preamp: -6.2 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.8 dB Q 0.70
            Filter 2: ON PK Fc 3200 Hz Gain -2.4 dB Q 1.85
            Filter 3: ON HSC Fc 11000 Hz Gain 3.0 dB Q 0.71
        """.trimIndent()

        val peqParsed = AutoEqParser.parse(peqText)
        assertNotNull(peqParsed)
        assertEquals(EqMode.PARAMETRIC, peqParsed!!.detectedMode)
        assertEquals(-6.2, peqParsed.profile.preampDb, 0.01)
        assertEquals(3, peqParsed.profile.parametricBands.size)
        assertEquals(FilterType.LOW_SHELF, peqParsed.profile.parametricBands[0].filterType)
        assertEquals(FilterType.HIGH_SHELF, peqParsed.profile.parametricBands[2].filterType)

        val geqText = "GraphicEQ: 20 -3.0; 100 4.0; 1000 0.0; 10000 2.5; 20000 1.0"
        val geqParsed = AutoEqParser.parse(geqText)
        assertNotNull(geqParsed)
        assertEquals(EqMode.GRAPHIC, geqParsed!!.detectedMode)
        assertEquals(31, geqParsed.profile.graphicBands.size)
    }
}
