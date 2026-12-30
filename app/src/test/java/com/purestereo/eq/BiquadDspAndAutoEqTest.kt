package com.purestereo.eq

import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.data.AutoEqParser
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

class BiquadDspAndAutoEqTest {

    @Test
    fun flatChannelsProduceZeroDbAcrossBoth32BandStages() {
        val flat = ChannelProfile()
        val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = flat,
            right = flat,
            mode = EqMode.GRAPHIC,
            smoothnessQMultiplier = 0.85,
            autoPreampHeadroom = true,
            headroomMarginDb = -2.5,
            sampleRateHz = 48000.0,
            dualStageStaggered = true
        )

        assertEquals(32, leftSpec.preEqBands.size)
        assertEquals(32, leftSpec.postEqBands.size)
        assertEquals(32, rightSpec.preEqBands.size)
        assertEquals(32, rightSpec.postEqBands.size)
        assertEquals(63, leftSpec.fineCompositeGainsDb.size)
        assertEquals(0f, leftSpec.effectiveInputGainDb, 0.001f)
        assertEquals(0f, rightSpec.effectiveInputGainDb, 0.001f)
        assertTrue(leftSpec.preEqBands.all { abs(it.gainDb) < 0.001f })
        assertTrue(leftSpec.postEqBands.all { abs(it.gainDb) < 0.001f })
    }

    @Test
    fun powerampScreenshotBassCurveHasZeroStackingOverboostAndTruePeakHeadroom() {
        // Exact Poweramp screenshot settings: 20Hz=-9, 25Hz=+12, 32Hz=+12, 40Hz=+9, 50..100Hz=+6
        val gains = mapOf(
            20.0 to -9.0, 25.0 to 12.0, 31.5 to 12.0, 40.0 to 9.0,
            50.0 to 6.0, 63.0 to 6.0, 80.0 to 6.0, 100.0 to 6.0
        )
        val bands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, gains[f] ?: 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val profile = ChannelProfile(preampDb = 0.0, graphicBands = bands)

        // 1. Verify PCHIP spline never overshoots +12 dB (no v1.0 +28 dB stacking bug!)
        val eval = BiquadDspMath.createChannelEvaluator(profile, EqMode.GRAPHIC, 48000.0, 0.85)
        assertEquals(12.0, eval(25.0), 0.05)
        assertEquals(12.0, eval(31.5), 0.05)
        assertEquals(6.0, eval(63.0), 0.05)
        assertEquals(6.0, eval(80.0), 0.05)
        assertTrue("Expected plateau at 71 Hz to be ~6.0 dB, got ${eval(71.0)}", abs(eval(71.0) - 6.0) < 0.05)

        // 2. Verify staggered 32+32 dual-stage synthesis & True-Peak zero-clipping headroom
        val (leftSpec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = profile,
            right = profile,
            mode = EqMode.GRAPHIC,
            smoothnessQMultiplier = 0.85,
            autoPreampHeadroom = true,
            headroomMarginDb = -2.5,
            sampleRateHz = 48000.0,
            dualStageStaggered = true
        )

        assertTrue("Peak boost must never exceed +12.05 dB, got ${leftSpec.peakBoostDb}", leftSpec.peakBoostDb <= 12.05)
        val netTruePeakCeiling = leftSpec.peakBoostDb + leftSpec.effectiveInputGainDb
        assertTrue(
            "Expected >= 2.5 dB true-peak anti-clip reserve (net peak <= -2.45 dBFS), got $netTruePeakCeiling",
            netTruePeakCeiling <= -2.45
        )
    }

    @Test
    fun staggered32Plus32DualStageReconstructsAll63FineSubBandsAccurately() {
        val gains = mapOf(
            20.0 to -9.0, 25.0 to 12.0, 31.5 to 12.0, 40.0 to 9.0,
            50.0 to 6.0, 63.0 to 6.0, 80.0 to 6.0, 100.0 to 6.0,
            3150.0 to 3.5, 10000.0 to -4.0, 16000.0 to 5.0
        )
        val bands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, gains[f] ?: 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val profile = ChannelProfile(graphicBands = bands)

        val (spec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = profile,
            right = profile,
            mode = EqMode.GRAPHIC,
            smoothnessQMultiplier = 0.85,
            autoPreampHeadroom = true,
            headroomMarginDb = -2.5,
            sampleRateHz = 48000.0,
            dualStageStaggered = true
        )

        // Verify strictly increasing cutoffs on both 32-band stages
        for (k in 0 until 31) {
            assertTrue(spec.preEqBands[k].cutoffFreqHz < spec.preEqBands[k + 1].cutoffFreqHz)
            assertTrue(spec.postEqBands[k].cutoffFreqHz < spec.postEqBands[k + 1].cutoffFreqHz)
        }

        // Verify combined PreEQ + PostEQ matches target fine curve across all 63 sub-bands within 0.15 dB
        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.FINE_SUBBAND_COUNT) {
            val preIdx = min(j / 2, 31)
            val postIdx = min((j + 1) / 2, 31)
            val combined = spec.preEqBands[preIdx].gainDb + spec.postEqBands[postIdx].gainDb
            val err = abs(combined - spec.fineCompositeGainsDb[j])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected dual-stage reconstruction error < 0.15 dB across 63 fine bands, got $maxErr dB", maxErr < 0.15)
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
        val subBand = EqBand(0, 20.0, 12.0, 2.0, FilterType.PEAKING, true)
        val biquad = BiquadDspMath.designBiquad(subBand, 48000.0)
        assertEquals(12.0, biquad.magnitudeDbAt(20.0, 48000.0), 0.02)
        assertEquals(0.0, biquad.magnitudeDbAt(4000.0, 48000.0), 0.02)
    }

    @Test
    fun zeroCompressionAutoPreampPreservesRelativeStereoTrimBalance() {
        val left = ChannelProfile(
            trimDb = 1.5,
            parametricBands = listOf(EqBand(0, 100.0, 8.0, 0.8, FilterType.PEAKING, true))
        )
        val right = ChannelProfile(
            trimDb = -1.5,
            parametricBands = listOf(EqBand(0, 100.0, 2.0, 0.8, FilterType.PEAKING, true))
        )

        val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = left,
            right = right,
            mode = EqMode.PARAMETRIC,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -2.5,
            sampleRateHz = 48000.0,
            dualStageStaggered = true
        )

        assertEquals(3.0f, leftSpec.effectiveInputGainDb - rightSpec.effectiveInputGainDb, 0.02f)
        val maxOutputPeakL = leftSpec.peakBoostDb + leftSpec.effectiveInputGainDb
        assertTrue("Expected net peak <= -2.4 dBFS, got $maxOutputPeakL", maxOutputPeakL <= -2.4)
    }

    @Test
    fun fftPreferredFrameDurationAlignsCleanlyToPowerOfTwoBlockSizes() {
        val ms8192 = BiquadDspMath.preferredFrameDurationMs(8192, 48000)
        val ms16384 = BiquadDspMath.preferredFrameDurationMs(16384, 48000)
        // Must be strictly just below exact power-of-2 duration so AOSP nextPow2 lands cleanly on target
        assertTrue("8192 @ 48kHz expected ~170.65ms, got $ms8192", ms8192 in 170.60f..170.67f)
        assertTrue("16384 @ 48kHz expected ~341.32ms, got $ms16384", ms16384 in 341.25f..341.34f)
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

        val geqText = "GraphicEQ: 20 -3.0; 100 4.0; 1000 0.0; 10000 2.5; 20000 1.0"
        val geqParsed = AutoEqParser.parse(geqText)
        assertNotNull(geqParsed)
        assertEquals(EqMode.GRAPHIC, geqParsed!!.detectedMode)
        assertEquals(31, geqParsed.profile.graphicBands.size)
    }
}
