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
    fun dualAndCombinedRtaBarCentersSpan20HzTo20kHzLogarithmically() {
        val split32 = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBarCentersHz(32, 48000.0)
        val comb64 = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBarCentersHz(64, 48000.0)
        assertEquals(32, split32.size)
        assertEquals(64, comb64.size)
        assertEquals(20.0, split32.first(), 0.05)
        assertEquals(20000.0, split32.last(), 5.0)
        assertEquals(20.0, comb64.first(), 0.05)
        assertEquals(20000.0, comb64.last(), 5.0)
        for (i in 0 until split32.lastIndex) assertTrue(split32[i] < split32[i + 1])
        for (i in 0 until comb64.lastIndex) assertTrue(comb64[i] < comb64[i + 1])
    }

    @Test
    fun postEqRtaNeverFalseClipsBelowZeroDbAndClipsOnlyOnTruePositiveOvers() {
        // Exact user screenshot scenario: Peak L = -1.8 dB, Peak R = -13.8 dB (Trim R = -12 dB), full-scale 0.0 dBFS song
        val belowZero = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = 0.0f,
            netGainLeftDb = -1.8f,
            netGainRightDb = -13.8f
        )
        assertTrue(belowZero.hasSignal)
        assertEquals(-1.8f, belowZero.unclampedLeftDb, 0.01f)
        assertEquals(-13.8f, belowZero.unclampedRightDb, 0.01f)
        assertTrue("Expected NO false Left clip when Peak EQ is -1.8 dB", !belowZero.isLeftClipping)
        assertTrue("Expected NO false Right clip when Peak EQ is -13.8 dB", !belowZero.isRightClipping)

        // Flat 0.0 dB EQ on brickwall-mastered 0.0 dBFS song -> NOT EQ clipping
        val flatZero = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = 0.0f,
            netGainLeftDb = 0.0f,
            netGainRightDb = 0.0f
        )
        assertTrue(!flatZero.isLeftClipping && !flatZero.isRightClipping)

        // Boosted +4.0 dB EQ on quiet -15.0 dBFS passage -> post = -11.0 dBFS -> NOT clipping
        val quietBoost = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -15.0f,
            netGainLeftDb = 4.0f,
            netGainRightDb = 0.0f
        )
        assertTrue(!quietBoost.isLeftClipping)

        // Boosted +4.0 dB EQ on loud -1.5 dBFS hit -> post = +2.5 dBFS (> 0 dBFS) -> TRUE CLIP!
        val trueClip = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -1.5f,
            netGainLeftDb = 4.0f,
            netGainRightDb = -2.0f
        )
        assertTrue("Expected Left channel to flag true >0 dBFS clipping", trueClip.isLeftClipping)
        assertTrue("Expected Right channel (-3.5 dBFS) NOT to clip", !trueClip.isRightClipping)
    }

    @Test
    fun palette36HasThirtySixStandardRecognizableColorsAndClampsSafely() {
        val palette = com.purestereo.eq.ui.theme.PowerAmoledColors.Palette36
        assertEquals(36, palette.size)
        assertEquals(36, palette.map { it.name }.distinct().size)
        // Verify safe index clamping
        assertEquals(palette.first().color, com.purestereo.eq.ui.theme.PowerAmoledColors.paletteColor(-5))
        assertEquals(palette.last().color, com.purestereo.eq.ui.theme.PowerAmoledColors.paletteColor(99))

        // Verify essential everyday Indonesian standard colors are present
        val names = palette.map { it.name }.toSet()
        val requiredStandard = listOf("Merah", "Kuning", "Hijau", "Biru", "Coklat", "Oranye", "Ungu", "Pink", "Putih", "Abu-Abu")
        for (req in requiredStandard) {
            assertTrue("Expected standard color '$req' in Palette36", req in names)
        }
    }

    @Test
    fun upgradedStandardBandModesDeliverStrongCascadePunchWithLowRipple() {
        // 31-band (Q=2.80): 3 adjacent sub-bass bands at +10 dB must sum boldly > +17.0 dB
        val bands31 = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            val g = if (f in listOf(25.0, 31.5, 40.0)) 10.0 else 0.0
            EqBand(idx, f, g, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val eval31 = BiquadDspMath.createChannelEvaluator(
            ChannelProfile(graphicBands = bands31),
            EqMode.GRAPHIC,
            EqTopology.CASCADE,
            48000.0,
            1.0
        )
        assertTrue("Expected strong 31-band cascade sum > 17.0 dB, got ${eval31(31.5)}", eval31(31.5) > 17.0)

        // 15-band (Q=1.40): 2 adjacent bands (40, 63 Hz) at +10 dB sum > +13.5 dB smoothly across midpoint
        val bands15 = GraphicBandCount.BANDS_15.frequencies().mapIndexed { idx, f ->
            val g = if (f in listOf(40.0, 63.0)) 10.0 else 0.0
            EqBand(idx, f, g, GraphicBandCount.BANDS_15.baseQ, FilterType.PEAKING, true)
        }
        val eval15 = BiquadDspMath.createChannelEvaluator(
            ChannelProfile(graphicBands = bands15),
            EqMode.GRAPHIC,
            EqTopology.CASCADE,
            48000.0,
            1.0
        )
        assertTrue("Expected strong 15-band cascade midpoint > 13.5 dB, got ${eval15(50.0)}", eval15(50.0) > 13.5)

        // 10-band (Q=0.90): 2 adjacent bands (31.5, 63 Hz) at +10 dB sum > +13.5 dB smoothly
        val bands10 = GraphicBandCount.BANDS_10.frequencies().mapIndexed { idx, f ->
            val g = if (f in listOf(31.5, 63.0)) 10.0 else 0.0
            EqBand(idx, f, g, GraphicBandCount.BANDS_10.baseQ, FilterType.PEAKING, true)
        }
        val eval10 = BiquadDspMath.createChannelEvaluator(
            ChannelProfile(graphicBands = bands10),
            EqMode.GRAPHIC,
            EqTopology.CASCADE,
            48000.0,
            1.0
        )
        assertTrue("Expected strong 10-band cascade midpoint > 13.5 dB, got ${eval10(44.5)}", eval10(44.5) > 13.5)

        // Steep cliff (-24 dB @ 25 Hz next to +15 dB @ 31.5 Hz) reconstructed cleanly by 94-step solver (< 0.12 dB)
        val cliffBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            val g = when (f) {
                25.0 -> -24.0
                31.5 -> 15.0
                40.0 -> 12.0
                else -> 0.0
            }
            EqBand(idx, f, g, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val cliffProfile = ChannelProfile(graphicBands = cliffBands)
        val (spec94, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = cliffProfile,
            right = cliffProfile,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )
        var maxErr94 = 0.0
        for (j in 0 until BiquadDspMath.TRIPLE_FINE_COUNT) {
            val combined = spec94.preEqBands[j / 3].gainDb +
                spec94.linearMbcBands[(j + 1) / 3].gainDb +
                spec94.postEqBands[(j + 2) / 3].gainDb
            val err = abs(combined - spec94.fineCompositeGainsDb[j])
            if (err > maxErr94) maxErr94 = err
        }
        assertTrue("Expected steep cliff 94-step error < 0.12 dB, got $maxErr94 dB", maxErr94 < 0.12)
    }

    @Test
    fun sessionZeroPostEqRtaClipDetectionIsAccurateWithoutFalsePositives() {
        // Global Session 0 already post-EQ: EQ net gain <= 0 dB MUST NEVER clip even at 0.0 dBFS input
        val safeGlobal = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = 0.0f,
            netGainLeftDb = 0.0f,
            netGainRightDb = 0.0f,
            trueNetGainLeftDb = -1.8f,
            trueNetGainRightDb = -6.0f,
            isAlreadyPostEq = true
        )
        assertTrue(!safeGlobal.isLeftClipping && !safeGlobal.isRightClipping)

        // Global Session 0 with +6 dB EQ pushing mixer into 0 dBFS ceiling (-0.2 dBFS) -> TRUE CLIP!
        val hotGlobal = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -0.2f,
            netGainLeftDb = 0.0f,
            netGainRightDb = 0.0f,
            trueNetGainLeftDb = 6.0f,
            trueNetGainRightDb = -2.0f,
            isAlreadyPostEq = true
        )
        assertTrue("Expected Left clip on Session 0 ceiling hit with +6 dB EQ", hotGlobal.isLeftClipping)
        assertTrue("Expected Right NOT to clip when Right EQ is -2 dB", !hotGlobal.isRightClipping)

        // Global Session 0 with +6 dB EQ during quiet passage (-18 dBFS) -> NO CLIP!
        val quietGlobal = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -18.0f,
            netGainLeftDb = 0.0f,
            netGainRightDb = 0.0f,
            trueNetGainLeftDb = 6.0f,
            trueNetGainRightDb = 6.0f,
            isAlreadyPostEq = true
        )
        assertTrue(!quietGlobal.isLeftClipping && !quietGlobal.isRightClipping)
    }

    @Test
    fun eqScalePercentScalesBandsAndShelvesWithoutMutatingPreampOrTrim() {
        val base = ChannelProfile(
            preampDb = -6.0,
            trimDb = -3.0,
            bassToneDb = 4.0,
            trebleToneDb = 2.0,
            graphicBands = GraphicBandCount.BANDS_10.frequencies().mapIndexed { i, f ->
                EqBand(i, f, if (i == 0) 10.0 else -4.0, 1.414, FilterType.PEAKING, true)
            }
        )
        val half = base.scaledForDsp(50)
        assertEquals(-6.0, half.preampDb, 0.001)
        assertEquals(-3.0, half.trimDb, 0.001)
        assertEquals(2.0, half.bassToneDb, 0.001)
        assertEquals(1.0, half.trebleToneDb, 0.001)
        assertEquals(5.0, half.graphicBands[0].gainDb, 0.001)
        assertEquals(-2.0, half.graphicBands[1].gainDb, 0.001)
    }

    @Test
    fun volChannelMuteProducesAbsoluteDigitalSilenceWithoutHurtingOppositeChannel() {
        val leftMuted = ChannelProfile(
            trimDb = ChannelProfile.VOL_MIN_DB,
            graphicBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { i, f ->
                EqBand(i, f, if (f == 63.0) 10.0 else 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
            }
        )
        val rightActive = ChannelProfile(
            trimDb = 0.0,
            graphicBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { i, f ->
                EqBand(i, f, if (f == 100.0) 6.0 else 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
            }
        )
        assertTrue(leftMuted.isChannelMuted)
        assertTrue(!rightActive.isChannelMuted)

        val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = leftMuted,
            right = rightActive,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            smoothnessQMultiplier = 1.0,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )

        // Left channel must be completely silenced (-120 dB input + -40 dB x 3 stages = -240 dB)
        assertEquals(-120.0f, specL.effectiveInputGainDb, 0.01f)
        assertTrue(specL.preEqBands.all { it.gainDb <= -39.9f })
        assertTrue(specL.linearMbcBands.all { it.gainDb <= -39.9f })
        assertTrue(specL.postEqBands.all { it.gainDb <= -39.9f })

        // Right channel keeps its exact independent Auto-0dB ceiling at -0.5 dB
        assertEquals(-0.5, specR.netPeakDb, 0.08)
        assertTrue("Right peak expected ~100 Hz, got ${specR.peakFreqHz}", specR.peakFreqHz in 92.0..108.0)

        // Post-EQ RTA bin evaluation cleanly zeroes muted Left while preserving Right
        val rtaEval = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -6.0f,
            netGainLeftDb = -120.0f,
            netGainRightDb = 0.0f,
            leftMuted = true,
            rightMuted = false
        )
        assertEquals(0f, rtaEval.normLeft, 0.0001f)
        assertTrue(!rtaEval.isLeftClipping)
        assertTrue("Expected Right bar active (> 0.8), got ${rtaEval.normRight}", rtaEval.normRight > 0.8f)
    }

    @Test
    fun exactPeakFinderMatchesSharpBandCenterWithinPointZeroFiveDb() {
        val sharp = ChannelProfile(
            parametricBands = listOf(
                EqBand(0, 1250.0, 11.5, 4.0, FilterType.PEAKING, true)
            )
        )
        val eval = BiquadDspMath.createChannelEvaluator(
            channel = sharp,
            mode = EqMode.PARAMETRIC,
            topology = EqTopology.CASCADE,
            sampleRateHz = 48000.0,
            smoothnessQMultiplier = 1.0
        )
        val (peakGain, peakFreq) = BiquadDspMath.findExactPeak(eval, sharp.parametricBands)
        assertEquals(11.5, peakGain, 0.05)
        assertTrue("Expected peak near 1250 Hz, got $peakFreq", peakFreq in 1235.0..1265.0)
    }

    @Test
    fun calibratedAospFftReferenceAndSessionZeroFallbackDeltaAreAccurate() {
        assertEquals(128.0, com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.AOSP_FFT_FULL_SCALE, 0.001)
        assertEquals(66.0f, com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.RTA_FLOOR_DB, 0.001f)

        // Low-level -62 dBFS signal remains visible above widened -66 dB floor
        val quiet = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluatePostEqBin(
            rawInputDbfs = -38.0f,
            netGainLeftDb = -24.0f,
            netGainRightDb = -24.0f
        )
        assertTrue("Expected -62 dBFS signal visible above -66 dB floor, got ${quiet.normLeft}", quiet.normLeft > 0.04f)

        // Session 0 fallback with Left muted and Right at 0 dB must never falsely boost Right beyond +6.02 dB
        val (dL, dR) = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computePostEqFallbackDeltaDb(
            gainLeftDb = -120.0f,
            gainRightDb = 0.0f,
            leftMuted = true,
            rightMuted = false
        )
        assertEquals(-120.0f, dL, 0.01f)
        assertTrue("Expected exact mono-mix compensation <= 6.03 dB, got $dR", dR in 0.0f..6.03f)
    }
}

