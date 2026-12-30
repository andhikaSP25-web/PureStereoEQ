package com.purestereo.eq

import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.data.AutoEqParser
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StageResolutionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

class BiquadDspAndAutoEqTest {

    @Test
    fun flatChannelsProduceZeroDbAcrossAllThree32BandStages() {
        val flat = ChannelProfile()
        val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = flat,
            right = flat,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )

        assertEquals(32, leftSpec.preEqBands.size)
        assertEquals(32, leftSpec.linearMbcBands.size)
        assertEquals(32, leftSpec.postEqBands.size)
        assertEquals(94, leftSpec.fineCompositeGainsDb.size)
        assertEquals(0f, leftSpec.effectiveInputGainDb, 0.001f)
        assertEquals(0f, rightSpec.effectiveInputGainDb, 0.001f)
        assertTrue(leftSpec.preEqBands.all { abs(it.gainDb) < 0.001f })
        assertTrue(leftSpec.linearMbcBands.all { abs(it.gainDb) < 0.001f })
        assertTrue(leftSpec.postEqBands.all { abs(it.gainDb) < 0.001f })
    }

    @Test
    fun cascadeTopologySumsAdjacentBandsSignificantlyWhileEnvelopeStaysFlat() {
        val gains = mapOf(25.0 to 10.0, 31.5 to 10.0, 40.0 to 10.0)
        val bands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, gains[f] ?: 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val profile = ChannelProfile(graphicBands = bands)

        val cascadeEval = BiquadDspMath.createChannelEvaluator(profile, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        val envelopeEval = BiquadDspMath.createChannelEvaluator(profile, EqMode.GRAPHIC, EqTopology.ENVELOPE, 48000.0, 1.0)

        // Cascade produces significant bold organic summing (> +13 dB at center 31.5 Hz)
        assertTrue("Expected Cascade bold summing > 13.0 dB at 31.5 Hz, got ${cascadeEval(31.5)}", cascadeEval(31.5) > 13.0)
        // Envelope stays flat at exactly +10.0 dB
        assertEquals(10.0, envelopeEval(31.5), 0.05)
    }

    @Test
    fun tripleStage94StepSolverReconstructsAll94FineSubBandsAccurately() {
        val gains = mapOf(
            20.0 to -6.0, 25.0 to 9.0, 31.5 to 10.0, 40.0 to 7.0,
            50.0 to 5.0, 63.0 to 4.0, 80.0 to 3.0, 100.0 to 2.0,
            3150.0 to 4.5, 10000.0 to -3.5, 16000.0 to 5.5
        )
        val bands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, gains[f] ?: 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val profile = ChannelProfile(graphicBands = bands)

        val (spec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = profile,
            right = profile,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )

        // All 3 stages must have strictly increasing cutoffs (Android 14/15/16 AIDL requirement)
        for (k in 0 until 31) {
            assertTrue(spec.preEqBands[k].cutoffFreqHz < spec.preEqBands[k + 1].cutoffFreqHz)
            assertTrue(spec.linearMbcBands[k].cutoffFreqHz < spec.linearMbcBands[k + 1].cutoffFreqHz)
            assertTrue(spec.postEqBands[k].cutoffFreqHz < spec.postEqBands[k + 1].cutoffFreqHz)
        }

        // Verify combined Pre + LinearMBC + Post matches exact 94-band target within 0.15 dB
        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.TRIPLE_FINE_COUNT) {
            val combined = spec.preEqBands[j / 3].gainDb +
                spec.linearMbcBands[(j + 1) / 3].gainDb +
                spec.postEqBands[(j + 2) / 3].gainDb
            val err = abs(combined - spec.fineCompositeGainsDb[j])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected 94-step triple-stage error < 0.15 dB, got $maxErr dB", maxErr < 0.15)

        // Verify peak frequency detected near sub-bass ~31.5 Hz and net peak aligned to -0.5 dB
        assertTrue("Expected peak freq in 25..42 Hz, got ${spec.peakFreqHz}", spec.peakFreqHz in 25.0..42.0)
        assertEquals(-0.5, spec.netPeakDb, 0.08)
    }

    @Test
    fun staggeredDualStage63StepFallbackReconstructsAll63SubBandsAccurately() {
        val left = ChannelProfile(
            parametricBands = listOf(
                EqBand(0, 60.0, 8.0, 1.2, FilterType.PEAKING, true),
                EqBand(1, 6000.0, -4.0, 2.0, FilterType.PEAKING, true)
            )
        )
        val (spec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = left,
            right = left,
            mode = EqMode.PARAMETRIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.DUAL_63
        )

        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.DUAL_FINE_COUNT) {
            val combined = spec.preEqBands[min(j / 2, 31)].gainDb + spec.postEqBands[min((j + 1) / 2, 31)].gainDb
            val err = abs(combined - spec.fineCompositeGainsDb[j])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected 63-step dual-stage error < 0.15 dB, got $maxErr dB", maxErr < 0.15)
    }

    @Test
    fun leftAndRightChannelsProcessIndependentlyWithExactPeakTelemetry() {
        val left = ChannelProfile(
            trimDb = 1.0,
            parametricBands = listOf(EqBand(0, 63.0, 9.0, 1.4, FilterType.PEAKING, true))
        )
        val right = ChannelProfile(
            trimDb = -1.0,
            parametricBands = listOf(EqBand(0, 8000.0, 7.5, 1.4, FilterType.PEAKING, true))
        )

        val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = left,
            right = right,
            mode = EqMode.PARAMETRIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )

        assertTrue("Left peak expected ~63 Hz, got ${specL.peakFreqHz}", specL.peakFreqHz in 55.0..72.0)
        assertTrue("Right peak expected ~8000 Hz, got ${specR.peakFreqHz}", specR.peakFreqHz in 7200.0..8900.0)
        assertEquals(2.0f, specL.effectiveInputGainDb - specR.effectiveInputGainDb, 0.02f)
        assertTrue("Worst channel net peak must stay <= -0.45 dBFS, got ${specL.netPeakDb}", specL.netPeakDb <= -0.45)
    }

    @Test
    fun subBass20HzAndFftFrameDurationAlignmentAreAccurate() {
        val subBand = EqBand(0, 20.0, 12.0, 2.0, FilterType.PEAKING, true)
        val biquad = BiquadDspMath.designBiquad(subBand, 48000.0)
        assertEquals(12.0, biquad.magnitudeDbAt(20.0, 48000.0), 0.02)
        assertEquals(0.0, biquad.magnitudeDbAt(4000.0, 48000.0), 0.02)

        val ms16384 = BiquadDspMath.preferredFrameDurationMs(16384, 48000)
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

    @Test
    fun dualRtaBarCentersSpan20HzTo20kHzLogarithmically() {
        val centers = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBarCentersHz(48000.0)
        assertEquals(32, centers.size)
        assertEquals(20.0, centers.first(), 0.05)
        assertEquals(20000.0, centers.last(), 5.0)
        for (i in 0 until centers.lastIndex) {
            assertTrue(centers[i] < centers[i + 1])
        }
    }
}
