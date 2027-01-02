package com.purestereo.eq

import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.audio.DualChannelDynamicsEngine
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.data.AutoEqParser
import com.purestereo.eq.data.EqRepository
import com.purestereo.eq.data.PresetBackupCodec
import com.purestereo.eq.model.ActiveAudioSessionInfo
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.service.AdbAudioFlingerTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

        // Verify combined Pre + LinearMBC + Post + hardwareGainShiftDb matches exact 94-band target within 0.15 dB
        assertEquals(spec.hardwareGainShiftDb, (spec.hardwareInputGainDb - spec.effectiveInputGainDb).toDouble(), 0.02)
        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.TRIPLE_FINE_COUNT) {
            val combined = spec.preEqBands[j / 3].gainDb +
                spec.linearMbcBands[(j + 1) / 3].gainDb +
                spec.postEqBands[(j + 2) / 3].gainDb +
                spec.hardwareGainShiftDb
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

        assertEquals(spec.hardwareGainShiftDb, (spec.hardwareInputGainDb - spec.effectiveInputGainDb).toDouble(), 0.02)
        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.DUAL_FINE_COUNT) {
            val combined = spec.preEqBands[min(j / 2, 31)].gainDb +
                spec.postEqBands[min((j + 1) / 2, 31)].gainDb +
                spec.hardwareGainShiftDb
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
    fun restoredIsoQPreservesSharpSubBassAndSupportsFrequencyStrengthUpTo200Percent() {
        assertEquals(1.414, GraphicBandCount.BANDS_10.baseQ, 0.001)
        assertEquals(2.145, GraphicBandCount.BANDS_15.baseQ, 0.001)
        assertEquals(4.318, GraphicBandCount.BANDS_31.baseQ, 0.001)

        // Exact user sub-bass profile: 20=-24, 25=-24, 31.5=+15.6, 40=+12.5, 50=+9.0, 63=+3.0
        val userBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
            val g = when (f) {
                20.0 -> -24.0
                25.0 -> -24.0
                31.5 -> 15.6
                40.0 -> 12.5
                50.0 -> 9.0
                63.0 -> 3.0
                else -> 0.0
            }
            EqBand(idx, f, g, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
        }
        val baseProfile = ChannelProfile(graphicBands = userBands)
        val eval100 = BiquadDspMath.createChannelEvaluator(baseProfile, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        // With v3.2.4 ISO Q=4.318, 31.5 Hz stays sharp & punchy (> +9.0 dB) despite -24 dB @ 25 Hz
        assertTrue("Expected crisp 31.5 Hz > 9.0 dB with ISO Q=4.318, got ${eval100(31.5)}", eval100(31.5) > 9.0)

        // 94-step solver reconstructs the steep -24/+15.6 dB cliff within < 0.12 dB
        val (spec94, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = baseProfile,
            right = baseProfile,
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
                spec94.postEqBands[(j + 2) / 3].gainDb +
                spec94.hardwareGainShiftDb
            val err = abs(combined - spec94.fineCompositeGainsDb[j])
            if (err > maxErr94) maxErr94 = err
        }
        assertTrue("Expected steep cliff 94-step error < 0.12 dB, got $maxErr94 dB", maxErr94 < 0.12)

        // Kekuatan Frekuensi setting at 200% doubles band & shelf strength without mutating preamp or Vol L/R
        val scaled200 = baseProfile.copy(preampDb = -10.0, trimDb = -3.0, bassToneDb = 4.0).scaledForDsp(200)
        assertEquals(-10.0, scaled200.preampDb, 0.001)
        assertEquals(-3.0, scaled200.trimDb, 0.001)
        assertEquals(8.0, scaled200.bassToneDb, 0.001)
        assertEquals(25.0, scaled200.graphicBands.first { it.frequencyHz == 40.0 }.gainDb, 0.001)
        // Clamping beyond 200% stays safely capped at 200%
        val scaledOver = baseProfile.scaledForDsp(300)
        assertEquals(25.0, scaledOver.graphicBands.first { it.frequencyHz == 40.0 }.gainDb, 0.001)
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

    @Test
    fun hannFloat4096FftAndParabolicPeakInterpolationAreExactAcross20HzTo19kHz() {
        val nFft = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.FFT_SIZE
        val binCount = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.FFT_BIN_COUNT
        val fs = 48000.0
        val binW = fs / nFft
        val nyquist = fs * 0.495

        val ring = FloatArray(nFft)
        val re = FloatArray(nFft)
        val im = FloatArray(nFft)
        val binsDb = FloatArray(binCount)
        val centers32 = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.SPLIT_CENTERS_HZ

        val testTones = listOf(
            25.0 to 0.0,
            31.5 to 0.0,
            40.0 to -3.0,
            100.0 to -12.0,
            362.0 to -14.2,
            1000.0 to 0.0,
            1000.0 to -24.0,
            10000.0 to -6.0
        )

        for ((targetHz, targetDb) in testTones) {
            // Simulate exact AOSP EffectVisualizer 16-bit stereo -> 8-bit unsigned PCM quantization
            val amp16 = 32767.0 * Math.pow(10.0, targetDb / 20.0)
            for (n in 0 until nFft) {
                val s16 = kotlin.math.round(amp16 * kotlin.math.sin(2.0 * Math.PI * targetHz * n / fs + 0.3)).toInt()
                val smp = (((s16 + s16) + (1 shl 8)) shr 9).coerceIn(-128, 127)
                ring[n] = smp / 127.5f
            }

            com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeHannFloatFftBinsDb(
                ringPcm = ring,
                validSamples = nFft,
                fftRe = re,
                fftIm = im,
                outBinsDb = binsDb
            )

            var bestDb = -96.0f
            var bestHz = 0.0
            for (b in centers32.indices) {
                val fc = centers32[b]
                val fl = if (b == 0) 20.0 else kotlin.math.sqrt(centers32[b - 1] * fc)
                val fh = if (b == centers32.lastIndex) fc * 1.12 else kotlin.math.sqrt(fc * centers32[b + 1])
                val (db, hz) = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.sampleParabolicBandPeak(
                    rawBinsDb = binsDb,
                    binCount = binCount,
                    binWidthHz = binW,
                    nyquistHz = nyquist,
                    fLow = fl,
                    fCenter = fc,
                    fHigh = fh
                )
                if (db > bestDb) {
                    bestDb = db
                    bestHz = hz
                }
            }

            assertTrue(
                "Tone ${targetHz}Hz@${targetDb}dB: expected freq within ±0.45Hz, got ${bestHz}Hz",
                abs(bestHz - targetHz) <= 0.45
            )
            assertTrue(
                "Tone ${targetHz}Hz@${targetDb}dB: expected level within ±0.45dB, got ${bestDb}dB",
                abs(bestDb.toDouble() - targetDb) <= 0.45
            )
        }
    }

    @Test
    fun signedRawPeakDbContinuousAutoHeadroomAndCompactFrequencyFormatterAreExact() {
        // 1. All-cut profile must preserve negative signed rawPeakDb so `-> 0dB` aligns negative curves too
        val allCutBands = GraphicBandCount.BANDS_10.frequencies().mapIndexed { i, f ->
            EqBand(i, f, if (f == 1000.0) -3.0 else -9.0, GraphicBandCount.BANDS_10.baseQ, FilterType.PEAKING, true)
        }
        val cutProfile = ChannelProfile(graphicBands = allCutBands)
        val (cutSpec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = cutProfile,
            right = cutProfile,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            autoPreampHeadroom = true,
            headroomMarginDb = -0.5
        )
        assertTrue("Expected negative signed rawPeakDb for all-cut EQ, got ${cutSpec.rawPeakDb}", cutSpec.rawPeakDb < -1.0)
        assertEquals(0.0, cutSpec.autoHeadroomAppliedDb, 0.001)

        // 2. Auto-0dB must enforce custom -2.0 dB ceiling smoothly without jump discontinuity across 0 dB
        val smallBoost = ChannelProfile(
            preampDb = -2.0,
            parametricBands = listOf(EqBand(0, 1000.0, 1.5, 1.4, FilterType.PEAKING, true))
        )
        // rawPeak = +1.5 dB, preamp = -2.0 dB -> rawNetPeak = -0.5 dB, ceiling = -2.0 dB -> must attenuate by -1.5 dB!
        val attDb = BiquadDspMath.computeAutoHeadroomAttenuationDb(
            rawPeakLeftDb = 1.5,
            rawPeakRightDb = 1.5,
            left = smallBoost,
            right = smallBoost,
            autoPreampHeadroom = true,
            headroomMarginDb = -2.0
        )
        assertEquals(-1.5, attDb, 0.01)

        // 3. Compact frequency formatter trims trailing zeros before 'K' and handles boundaries cleanly
        assertEquals("1.2K", com.purestereo.eq.model.formatFrequencyCompact(1204.0))
        assertEquals("2K", com.purestereo.eq.model.formatFrequencyCompact(1999.7))
        assertEquals("3.15K", com.purestereo.eq.model.formatFrequencyCompact(3150.0))
        assertEquals("10K", com.purestereo.eq.model.formatFrequencyCompact(9996.0))
        assertEquals("32", com.purestereo.eq.model.formatFrequencyCompact(31.5, useIso32Label = true))
        assertEquals("31", com.purestereo.eq.model.formatFrequencyCompact(31.2, useIso32Label = false))
    }

    @Test
    fun subsonicSixthOrderButterworthFilterDeliversExactMinus3DbCutoffZeroRippleAnd94StepFidelity() {
        val flat = ChannelProfile()
        // Flat EQ without Sub-Sonic anchors deterministically at 1000 Hz (0.0 dB)
        val flatEval = BiquadDspMath.createChannelEvaluator(flat, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        val (flatPeakDb, flatPeakHz) = BiquadDspMath.findExactPeak(flatEval, flat.graphicBands)
        assertEquals(0.0, flatPeakDb, 0.001)
        assertEquals(1000.0, flatPeakHz, 0.001)

        for (fc in listOf(20.0, 25.0, 30.0, 35.0)) {
            val eval = BiquadDspMath.createChannelEvaluator(
                channel = flat,
                mode = EqMode.GRAPHIC,
                topology = EqTopology.CASCADE,
                sampleRateHz = 48000.0,
                smoothnessQMultiplier = 1.0,
                subsonicEnabled = true,
                subsonicFreqHz = fc
            )
            // Exact -3.01 dB 6th-order Butterworth cutoff
            assertEquals("Expected -3.01 dB at fc=$fc Hz", -3.0103, eval(fc), 0.02)
            // Zero passband ripple and < 0.005 dB attenuation at 2 * fc (punchy sub-bass untouched!)
            assertEquals("Expected flat passband at 2*fc=${2 * fc} Hz", 0.0, eval(fc * 2.0), 0.005)
            assertEquals(0.0, eval(1000.0), 0.0005)
            // Steep 36 dB/octave rumble rejection one octave below cutoff
            assertTrue("Expected <= -35.8 dB at fc/2=${fc * 0.5} Hz, got ${eval(fc * 0.5)}", eval(fc * 0.5) <= -35.8)

            // Flat passband above Sub-Sonic still anchors Peak EQ cleanly to 1000 Hz (0.0 dB)
            val (subFlatPeakDb, subFlatPeakHz) = BiquadDspMath.findExactPeak(eval, flat.graphicBands)
            assertEquals(0.0, subFlatPeakDb, 0.001)
            assertEquals(1000.0, subFlatPeakHz, 0.001)
        }

        // Verify 94-step triple-stage solver extends hardware grid cleanly at 8192 FFT with < 0.15 dB error
        val (specSub, _) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = flat,
            right = flat,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94,
            subsonicEnabled = true,
            subsonicFreqHz = 30.0,
            fftBlockSize = 8192
        )
        assertTrue("Expected lowest fine center < 13.5 Hz when Sub-Sonic active, got ${specSub.fineCenterFreqsHz.first()}",
            specSub.fineCenterFreqsHz.first() < 13.5)
        for (k in 0 until 31) {
            assertTrue(specSub.preEqBands[k].cutoffFreqHz < specSub.preEqBands[k + 1].cutoffFreqHz)
            assertTrue(specSub.linearMbcBands[k].cutoffFreqHz < specSub.linearMbcBands[k + 1].cutoffFreqHz)
            assertTrue(specSub.postEqBands[k].cutoffFreqHz < specSub.postEqBands[k + 1].cutoffFreqHz)
        }
        var maxErr = 0.0
        for (j in 0 until BiquadDspMath.TRIPLE_FINE_COUNT) {
            val combined = specSub.preEqBands[j / 3].gainDb +
                specSub.linearMbcBands[(j + 1) / 3].gainDb +
                specSub.postEqBands[(j + 2) / 3].gainDb +
                specSub.hardwareGainShiftDb
            val err = abs(combined - specSub.fineCompositeGainsDb[j])
            if (err > maxErr) maxErr = err
        }
        assertTrue("Expected Sub-Sonic 94-step reconstruction error < 0.15 dB, got $maxErr dB", maxErr < 0.15)
    }

    @Test
    fun perBinPostEqRtaResolvesIndependentStereoPeaksAcrossSteepSlopesWithoutAmplifyingSilence() {
        val nFft = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.FFT_SIZE
        val binCount = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.FFT_BIN_COUNT
        val fs = 48000.0
        val binW = fs / nFft

        // 1. Two simultaneous tones inside one 1/3-octave band (180 Hz @ -10 dBFS & 225 Hz @ -12 dBFS, 3.84 bins apart)
        val ring = FloatArray(nFft)
        val re = FloatArray(nFft)
        val im = FloatArray(nFft)
        val rawBinsDb = FloatArray(binCount)
        val ampLow = 32767.0 * Math.pow(10.0, -10.0 / 20.0)
        val ampHigh = 32767.0 * Math.pow(10.0, -12.0 / 20.0)
        for (n in 0 until nFft) {
            val s16 = kotlin.math.round(
                ampLow * kotlin.math.sin(2.0 * Math.PI * 180.0 * n / fs) +
                    ampHigh * kotlin.math.sin(2.0 * Math.PI * 225.0 * n / fs + 0.7)
            ).toInt().coerceIn(-32768, 32767)
            val smp = (((s16 + s16) + (1 shl 8)) shr 9).coerceIn(-128, 127)
            ring[n] = smp / 127.5f
        }
        com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeHannFloatFftBinsDb(
            ringPcm = ring,
            validSamples = nFft,
            fftRe = re,
            fftIm = im,
            outBinsDb = rawBinsDb
        )

        // Left channel boosts >200 Hz (+8 dB) and cuts <200 Hz (-12 dB); Right channel does the exact opposite
        val gainL = FloatArray(binCount) { k -> if (k * binW >= 200.0) 8.0f else -12.0f }
        val gainR = FloatArray(binCount) { k -> if (k * binW < 200.0) 6.0f else -12.0f }

        val (postDbL, postHzL) = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.samplePostEqParabolicBandPeak(
            rawBinsDb = rawBinsDb,
            binGainOffsetDb = gainL,
            binCount = binCount,
            binWidthHz = binW,
            nyquistHz = 20000.0,
            fLow = 170.0,
            fCenter = 202.0,
            fHigh = 238.0
        )
        val (postDbR, postHzR) = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.samplePostEqParabolicBandPeak(
            rawBinsDb = rawBinsDb,
            binGainOffsetDb = gainR,
            binCount = binCount,
            binWidthHz = binW,
            nyquistHz = 20000.0,
            fLow = 170.0,
            fCenter = 202.0,
            fHigh = 238.0
        )

        assertTrue("Expected Left post-EQ peak at 225 Hz ± 0.45 Hz, got $postHzL Hz", abs(postHzL - 225.0) <= 0.45)
        assertEquals(-4.0f, postDbL, 0.45f)
        assertTrue("Expected Right post-EQ peak at 180 Hz ± 0.45 Hz, got $postHzR Hz", abs(postHzR - 180.0) <= 0.45)
        assertEquals(-4.0f, postDbR, 0.45f)

        // Silent band (5 kHz..6 kHz) with +24 dB EQ boost must NOT amplify noise floor into fake RTA bars
        val hugeBoost = FloatArray(binCount) { 24.0f }
        val (silentDb, _) = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.samplePostEqParabolicBandPeak(
            rawBinsDb = rawBinsDb,
            binGainOffsetDb = hugeBoost,
            binCount = binCount,
            binWidthHz = binW,
            nyquistHz = 20000.0,
            fLow = 5000.0,
            fCenter = 5500.0,
            fHigh = 6000.0
        )
        val resolvedSilent = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.evaluateResolvedPostEqPair(
            postLeftDb = silentDb,
            postRightDb = silentDb,
            trueNetGainLeftDb = 24.0f,
            trueNetGainRightDb = 24.0f,
            leftMuted = false,
            rightMuted = false
        )
        assertTrue(!resolvedSilent.hasSignal)
        assertEquals(0f, resolvedSilent.normLeft, 0.0001f)
    }

    @Test
    fun outputRouteCategoriesCoverAllFourHardwareOutputsCleanly() {
        val categories = com.purestereo.eq.model.OutputRouteCategory.entries
        assertEquals(4, categories.size)
        assertEquals(4, categories.map { it.routeKey }.distinct().size)
        val labels = categories.map { it.label }.toSet()
        assertTrue("Speaker HP" in labels)
        assertTrue("Headset Kabel" in labels)
        assertTrue("Bluetooth" in labels)
        assertTrue("USB Audio / DAC" in labels)
    }

    @Test
    fun separateChannelPassFiltersPinExactFrequencyRangesAndSwitchCleanly() {
        val base31 = ChannelProfile(
            graphicBands = ChannelProfile.createDefaultGraphicBands(GraphicBandCount.BANDS_31).map { b ->
                when (b.frequencyHz) {
                    40.0 -> b.copy(gainDb = 6.0)
                    4000.0 -> b.copy(gainDb = 3.0)
                    else -> b
                }
            }
        )

        // 1. Low Pass Filter: 250 Hz .. 20 kHz all drop to bottom (-24.0 dB), 20..200 Hz preserved
        val lpfLeft = base31.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS, -24.0)
        assertEquals(com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS, lpfLeft.passFilterMode)
        val lpfCutBands = lpfLeft.graphicBands.filter { it.frequencyHz >= 250.0 }
        val lpfPassBands = lpfLeft.graphicBands.filter { it.frequencyHz <= 200.0 }
        assertEquals(20, lpfCutBands.size)
        assertEquals(11, lpfPassBands.size)
        assertTrue(lpfCutBands.all { it.gainDb == -24.0 })
        assertEquals(6.0, lpfLeft.graphicBands.first { it.frequencyHz == 40.0 }.gainDb, 0.001)

        // 2. High Pass Filter: 20 Hz .. 200 Hz all drop to bottom (-24.0 dB), 250..20k Hz preserved
        val hpfRight = base31.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, -24.0)
        assertEquals(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, hpfRight.passFilterMode)
        val hpfCutBands = hpfRight.graphicBands.filter { it.frequencyHz <= 200.0 }
        val hpfPassBands = hpfRight.graphicBands.filter { it.frequencyHz >= 250.0 }
        assertEquals(11, hpfCutBands.size)
        assertEquals(20, hpfPassBands.size)
        assertTrue(hpfCutBands.all { it.gainDb == -24.0 })
        assertEquals(3.0, hpfRight.graphicBands.first { it.frequencyHz == 4000.0 }.gainDb, 0.001)

        // 3. Switching LPF -> HPF restores 250..20k Hz to 0.0 dB and drops 20..200 Hz to -15.0 dB
        val switchedToHpf = lpfLeft.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, -15.0)
        assertTrue(switchedToHpf.graphicBands.filter { it.frequencyHz >= 250.0 }.all { it.gainDb == 0.0 })
        assertTrue(switchedToHpf.graphicBands.filter { it.frequencyHz <= 200.0 }.all { it.gainDb == -15.0 })

        // 4. Turning filter off restores cut zone to 0.0 dB while preserving passband edits
        val restored = lpfLeft.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.NONE, -24.0)
        assertEquals(com.purestereo.eq.model.ChannelPassFilterMode.NONE, restored.passFilterMode)
        assertTrue(restored.graphicBands.filter { it.frequencyHz >= 250.0 }.all { it.gainDb == 0.0 })
        assertEquals(6.0, restored.graphicBands.first { it.frequencyHz == 40.0 }.gainDb, 0.001)

        // 5. Verify 10-band & 15-band coverage too
        for (bandCount in listOf(GraphicBandCount.BANDS_10, GraphicBandCount.BANDS_15)) {
            val p = ChannelProfile(graphicBands = ChannelProfile.createDefaultGraphicBands(bandCount))
            val lpf = p.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS, -24.0)
            val hpf = p.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, -24.0)
            assertTrue(lpf.graphicBands.filter { it.frequencyHz >= 250.0 }.all { it.gainDb == -24.0 })
            assertTrue(lpf.graphicBands.filter { it.frequencyHz <= 200.0 }.all { it.gainDb == 0.0 })
            assertTrue(hpf.graphicBands.filter { it.frequencyHz <= 200.0 }.all { it.gainDb == -24.0 })
            assertTrue(hpf.graphicBands.filter { it.frequencyHz >= 250.0 }.all { it.gainDb == 0.0 })
        }

        // 6. Verify 2-way stereo crossover DSP (Left=LPF Sub, Right=HPF Mid-High) solves cleanly
        val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = lpfLeft,
            right = hpfRight,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.TRIPLE_94
        )
        assertTrue("Left LPF should peak in low band (<=200 Hz), got ${specL.peakFreqHz}", specL.peakFreqHz <= 200.0)
        assertTrue("Right HPF should peak in mid-high band (>=250 Hz), got ${specR.peakFreqHz}", specR.peakFreqHz >= 250.0)
    }

    @Test
    fun freshInstallDefaultsAndBuiltInPresetsMatchUserSpec() {
        val def = com.purestereo.eq.model.StereoEqState()
        assertTrue(!def.masterEnabled)
        assertTrue(!def.globalMixFallback)
        assertTrue(def.adbDumpTrackingEnabled)
        assertEquals(GraphicBandCount.BANDS_15, def.graphicBandCount)
        assertEquals(15, def.leftChannel.graphicBands.size)
        assertEquals(15, def.rightChannel.graphicBands.size)
        assertEquals(com.purestereo.eq.model.StereoChannelMode.LINKED, def.channelMode)
        assertEquals("Flat", def.activePresetName)
        assertEquals(EqTopology.CASCADE, def.eqTopology)
        assertEquals(100, def.eqScalePercent)
        assertEquals(1.0, def.smoothnessQMultiplier, 0.001)
        assertTrue(!def.subsonicEnabled)
        assertTrue(!def.combinedRtaEnabled)
        assertTrue(!def.liveSpectrumEnabled)
        assertTrue(def.outputPeakMeterEnabled)
        assertTrue(!def.autoDevicePresetEnabled)
        assertEquals(StageResolutionMode.SINGLE_32, def.stageResolutionMode)
        assertTrue(!def.dualStageStaggeredEq)
        assertEquals(com.purestereo.eq.model.FftBlockSize.FAST_2048, def.fftBlockSize)
        assertTrue(!def.autoPreampHeadroom)
        assertTrue(!def.slidersLocked)
        assertTrue(!def.safetyCeilingLimiter)
        assertEquals(15.0, def.maxGainRangeDb, 0.001)
        assertTrue(!def.startOnBoot)
        assertTrue(!def.keepScreenOn)

        // Exact 5 default palette indices and human-readable Indonesian names
        val palette = com.purestereo.eq.ui.theme.PowerAmoledColors.Palette36
        assertEquals(0, def.eqFaderColorIndex)
        assertEquals(1, def.leftChannelColorIndex)
        assertEquals(11, def.rightChannelColorIndex)
        assertEquals(9, def.curveAndMainRtaColorIndex)
        assertEquals(24, def.uiAccentColorIndex)
        assertEquals("Biru Muda", palette[def.eqFaderColorIndex].name)
        assertEquals("Biru", palette[def.leftChannelColorIndex].name)
        assertEquals("Putih", palette[def.rightChannelColorIndex].name)
        assertEquals("Kuning", palette[def.curveAndMainRtaColorIndex].name)
        assertEquals("Biru Langit", palette[def.uiAccentColorIndex].name)

        // All built-in presets must be synchronized to 15-band ISO frequencies
        val iso15 = GraphicBandCount.BANDS_15.frequencies()
        assertTrue(com.purestereo.eq.data.BuiltInPresets.all.isNotEmpty())
        for (preset in com.purestereo.eq.data.BuiltInPresets.all) {
            assertEquals("Built-in '${preset.name}' must be BANDS_15", GraphicBandCount.BANDS_15, preset.graphicBandCount)
            assertEquals(15, preset.leftChannel.graphicBands.size)
            assertEquals(15, preset.rightChannel.graphicBands.size)
            assertEquals(iso15, preset.leftChannel.graphicBands.map { it.frequencyHz })
            assertEquals(iso15, preset.rightChannel.graphicBands.map { it.frequencyHz })
        }
    }

    @Test
    fun broadbandTotalOutputPeakMeterTracksParsevalSumAndClipThreshold() {
        val binCount = 64
        val rawBinsFlat = FloatArray(binCount) { -96.0f }
        rawBinsFlat[8] = -12.0f
        rawBinsFlat[16] = -12.0f
        val zeroGains = FloatArray(binCount) { 0.0f }

        // 1. Flat 0 dB EQ preserves exact hardware broadband waveform peak (-8.5 dBFS)
        val flatPeak = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = -8.5f,
            rawBinsDb = rawBinsFlat,
            binGainOffsetDb = zeroGains,
            binCount = binCount,
            maxSingleBinPostEqDb = -12.0f,
            channelMuted = false
        )
        assertEquals(-8.5f, flatPeak, 0.05f)

        // 2. Single sine -6.0 dBFS with +6.0 dB boost hits exact 0.0 dBFS (no clip)
        val sineBins = FloatArray(binCount) { -96.0f }.apply { this[10] = -6.0f }
        val boost6 = FloatArray(binCount) { 6.0f }
        val sineZero = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = -6.0f,
            rawBinsDb = sineBins,
            binGainOffsetDb = boost6,
            binCount = binCount,
            maxSingleBinPostEqDb = 0.0f,
            channelMuted = false
        )
        assertEquals(0.0f, sineZero, 0.05f)
        assertTrue(sineZero <= 0.05f)

        // 3. Multi-tone broadband clip: 2 tones at -6 dBFS each -> waveform peak 0.0 dBFS; +3 dB boost -> +3.0 dBFS clip
        //    even though every single FFT bin is still only -3.0 dBFS!
        val dualToneBins = FloatArray(binCount) { -96.0f }.apply {
            this[6] = -6.0f
            this[22] = -6.0f
        }
        val boost3 = FloatArray(binCount) { 3.0f }
        val broadbandClip = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = 0.0f,
            rawBinsDb = dualToneBins,
            binGainOffsetDb = boost3,
            binCount = binCount,
            maxSingleBinPostEqDb = -3.0f,
            channelMuted = false
        )
        assertEquals(3.0f, broadbandClip, 0.05f)
        assertTrue("Expected broadband clip > 0.05 dBFS, got $broadbandClip", broadbandClip > 0.05f)

        // 4. Narrow single-bin peak floor guarantees broadband meter never under-reads an individual bin
        val narrowPeak = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = -10.0f,
            rawBinsDb = dualToneBins,
            binGainOffsetDb = zeroGains,
            binCount = binCount,
            maxSingleBinPostEqDb = 2.5f,
            channelMuted = false
        )
        assertEquals(2.5f, narrowPeak, 0.05f)

        // 5. Muted channel and silence return -96.0 dBFS
        val mutedPeak = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = 0.0f,
            rawBinsDb = dualToneBins,
            binGainOffsetDb = boost6,
            binCount = binCount,
            maxSingleBinPostEqDb = 0.0f,
            channelMuted = true
        )
        assertEquals(-96.0f, mutedPeak, 0.01f)

        val silencePeak = com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer.computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs = -96.0f,
            rawBinsDb = FloatArray(binCount) { -96.0f },
            binGainOffsetDb = boost6,
            binCount = binCount,
            maxSingleBinPostEqDb = -96.0f,
            channelMuted = false
        )
        assertEquals(-96.0f, silencePeak, 0.01f)
    }

    @Test
    fun presetJsonRoundTripPreservesDualChannelAndPassFilterMetadata() {
        val left = ChannelProfile(
            preampDb = -4.5,
            trimDb = -1.5,
            bassToneDb = 3.0,
            passFilterMode = com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS,
            graphicBands = ChannelProfile.createDefaultGraphicBands(GraphicBandCount.BANDS_15)
        ).withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS, -15.0)

        val right = ChannelProfile(
            preampDb = -4.5,
            trimDb = 0.0,
            bassToneDb = 0.0,
            passFilterMode = com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS,
            graphicBands = ChannelProfile.createDefaultGraphicBands(GraphicBandCount.BANDS_15)
        ).withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, -15.0)

        val preset = com.purestereo.eq.model.StereoPreset(
            id = "custom_test_1",
            name = "2-Way Crossover",
            category = "Dual L/R Custom",
            isBuiltIn = false,
            eqMode = EqMode.GRAPHIC,
            graphicBandCount = GraphicBandCount.BANDS_15,
            leftChannel = left,
            rightChannel = right,
            smoothnessQMultiplier = 1.0
        )

        val jsonCodec = kotlinx.serialization.json.Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        val encoded = jsonCodec.encodeToString(com.purestereo.eq.model.StereoPreset.serializer(), preset)
        val decoded = jsonCodec.decodeFromString(com.purestereo.eq.model.StereoPreset.serializer(), encoded)
        assertEquals(preset, decoded)

        var invalidRejected = false
        try {
            jsonCodec.decodeFromString(com.purestereo.eq.model.StereoPreset.serializer(), "{}")
        } catch (_: Throwable) {
            invalidRejected = true
        }
        assertTrue("Empty JSON object must be rejected as invalid StereoPreset", invalidRejected)
    }

    @Test
    fun linkwitzRiley4thOrderChannelCrossoverDeliversExactFlatPassbandAndMinus6DbAcousticSum() {
        val base15 = ChannelProfile(
            graphicBands = ChannelProfile.createDefaultGraphicBands(GraphicBandCount.BANDS_15)
        )
        val lpf = base15.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.LOW_PASS, -15.0)
        val hpf = base15.withPassFilterApplied(com.purestereo.eq.model.ChannelPassFilterMode.HIGH_PASS, -15.0)

        for (topology in listOf(EqTopology.CASCADE, EqTopology.ENVELOPE)) {
            val evalLpf = BiquadDspMath.createChannelEvaluator(lpf, EqMode.GRAPHIC, topology, 48000.0, 1.0)
            val evalHpf = BiquadDspMath.createChannelEvaluator(hpf, EqMode.GRAPHIC, topology, 48000.0, 1.0)

            val lpfAtFc = evalLpf(BiquadDspMath.CROSSOVER_CORNER_HZ)
            val hpfAtFc = evalHpf(BiquadDspMath.CROSSOVER_CORNER_HZ)

            // Exact -6.02 dB Linkwitz-Riley 4th-order corner for both LPF & HPF
            assertEquals("[$topology] LPF at 223.6Hz must be -6.02 dB", -6.0206, lpfAtFc, 0.08)
            assertEquals("[$topology] HPF at 223.6Hz must be -6.02 dB", -6.0206, hpfAtFc, 0.08)

            // Exact 0.00 dB acoustic linear amplitude sum at crossover corner (0.5 + 0.5 = 1.0)
            val linearSum = Math.pow(10.0, lpfAtFc / 20.0) + Math.pow(10.0, hpfAtFc / 20.0)
            assertEquals("[$topology] LR4 LPF+HPF acoustic sum at crossover must equal 1.00", 1.0, linearSum, 0.015)

            // Zero passband bleed / flat passband
            assertTrue("[$topology] LPF 63 Hz passband should be >= -0.1 dB, got ${evalLpf(63.0)}", evalLpf(63.0) >= -0.1)
            assertTrue("[$topology] HPF 1000 Hz passband should be >= -0.1 dB, got ${evalHpf(1000.0)}", evalHpf(1000.0) >= -0.1)

            // Steep 24 dB/oct stopband rejection even with ±15 dB slider range
            assertTrue("[$topology] LPF at 1000 Hz should be <= -46 dB, got ${evalLpf(1000.0)}", evalLpf(1000.0) <= -46.0)
            assertTrue("[$topology] HPF at 50 Hz should be <= -46 dB, got ${evalHpf(50.0)}", evalHpf(50.0) <= -46.0)
        }

        // LR4 crossover corner remains immune to eqScalePercent (160%)
        val lpfScaled160 = lpf.scaledForDsp(160)
        val evalScaled = BiquadDspMath.createChannelEvaluator(lpfScaled160, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        assertEquals(-6.0206, evalScaled(BiquadDspMath.CROSSOVER_CORNER_HZ), 0.08)

        // Extended 12 Hz low-end DSP grid engages automatically for HPF even when Sub-Sonic is OFF
        assertTrue(BiquadDspMath.needsExtendedLowGrid(false, lpf, hpf))
        assertTrue(!BiquadDspMath.needsExtendedLowGrid(false, base15, base15))
        val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = lpf,
            right = hpf,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.SINGLE_32,
            subsonicEnabled = false
        )
        assertTrue("Expected extended low grid < 15 Hz for HPF, got ${specR.fineCenterFreqsHz.first()}", specR.fineCenterFreqsHz.first() < 15.0)
        assertTrue("Left LPF peak should remain <= 200 Hz, got ${specL.peakFreqHz}", specL.peakFreqHz <= 200.0)
        assertTrue("Right HPF peak should remain >= 250 Hz, got ${specR.peakFreqHz}", specR.peakFreqHz >= 250.0)
    }

    @Test
    fun aospBinAlignedStagesHaveZeroDroppedBandsAndExactSubLowAccuracy() {
        // Exact AOSP frameworks/av/media/libeffects/dynamicsproc/dsp/DPFrequency.cpp bin assignment simulator
        fun simulateAospStage(
            bands: List<BiquadDspMath.SubBandSpec>,
            blockSize: Int,
            sampleRateHz: Double
        ): Pair<DoubleArray, Int> {
            val half = blockSize / 2
            val out = DoubleArray(half + 1)
            var binStart = 0
            var dropped = 0
            for (b in bands) {
                val binStop = min(half, (0.5 + b.cutoffFreqHz.toDouble() * blockSize / sampleRateHz).toInt())
                if (binStart > binStop) {
                    dropped++
                    continue
                }
                for (k in binStart..binStop) {
                    out[k] = b.gainDb.toDouble()
                }
                binStart = binStop + 1
            }
            return out to dropped
        }

        val fs = 48000.0
        val user31Gains = mapOf(20.0 to -24.0, 25.0 to -24.0, 31.5 to 15.6, 40.0 to 12.5, 50.0 to 9.0, 63.0 to 3.0)
        val profile = ChannelProfile(
            preampDb = -24.0,
            bassToneDb = 9.5,
            graphicBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
                EqBand(idx, f, user31Gains[f] ?: 0.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
            }
        )

        for (stageMode in StageResolutionMode.entries) {
            for (blockSize in listOf(512, 1024, 2048, 4096, 8192, 16384)) {
                for (subOn in listOf(false, true)) {
                    val (spec, _) = BiquadDspMath.computeStereoDynamicsSpecs(
                        left = profile,
                        right = profile,
                        mode = EqMode.GRAPHIC,
                        topology = EqTopology.CASCADE,
                        smoothnessQMultiplier = 1.0,
                        autoPreampHeadroom = false,
                        sampleRateHz = fs,
                        stageMode = stageMode,
                        subsonicEnabled = subOn,
                        subsonicFreqHz = 30.0,
                        fftBlockSize = blockSize
                    )

                    // Strictly monotonic cutoffs < Nyquist on every active stage
                    for (k in 0 until 31) {
                        assertTrue("Pre cutoff non-monotonic at $stageMode/$blockSize", spec.preEqBands[k].cutoffFreqHz < spec.preEqBands[k + 1].cutoffFreqHz)
                        if (stageMode == StageResolutionMode.TRIPLE_94) {
                            assertTrue("MBC cutoff non-monotonic at $stageMode/$blockSize", spec.linearMbcBands[k].cutoffFreqHz < spec.linearMbcBands[k + 1].cutoffFreqHz)
                        }
                        if (stageMode != StageResolutionMode.SINGLE_32) {
                            assertTrue("Post cutoff non-monotonic at $stageMode/$blockSize", spec.postEqBands[k].cutoffFreqHz < spec.postEqBands[k + 1].cutoffFreqHz)
                        }
                    }

                    val (hwPre, dropPre) = simulateAospStage(spec.preEqBands, blockSize, fs)
                    val (hwMbc, dropMbc) = if (stageMode == StageResolutionMode.TRIPLE_94) {
                        simulateAospStage(spec.linearMbcBands, blockSize, fs)
                    } else DoubleArray(blockSize / 2 + 1) to 0
                    val (hwPost, dropPost) = if (stageMode != StageResolutionMode.SINGLE_32) {
                        simulateAospStage(spec.postEqBands, blockSize, fs)
                    } else DoubleArray(blockSize / 2 + 1) to 0

                    assertEquals("PreEQ dropped bands at $stageMode/$blockSize/sub=$subOn", 0, dropPre)
                    assertEquals("MBC dropped bands at $stageMode/$blockSize/sub=$subOn", 0, dropMbc)
                    assertEquals("PostEQ dropped bands at $stageMode/$blockSize/sub=$subOn", 0, dropPost)

                    // Verify exact sub-low bin fidelity (20..120 Hz) in TRIPLE_94 at 2048/4096/8192 FFT
                    if (stageMode == StageResolutionMode.TRIPLE_94 && blockSize in listOf(2048, 4096, 8192)) {
                        val eval = BiquadDspMath.createChannelEvaluator(profile, EqMode.GRAPHIC, EqTopology.CASCADE, fs, 1.0, subOn, 30.0)
                        val binW = fs / blockSize
                        var maxErr = 0.0
                        for (k in 1..(blockSize / 2)) {
                            val f = k * binW
                            if (f in 20.0..120.0) {
                                val hwTotal = spec.hardwareInputGainDb + hwPre[k] + hwMbc[k] + hwPost[k]
                                val expectedTotal = spec.effectiveInputGainDb + eval(f)
                                val err = abs(hwTotal - expectedTotal)
                                if (err > maxErr) maxErr = err
                            }
                        }
                        assertTrue("Expected AOSP TRIPLE_94 sub-low error < 0.12 dB at FFT=$blockSize sub=$subOn, got $maxErr dB", maxErr < 0.12)
                    }
                }
            }
        }
    }

    @Test
    fun stereoHeadroomSafeGainCenteringPreventsOemSubLowClampWhilePreservingBalance() {
        val leftHeavyBass = ChannelProfile(
            preampDb = -24.0,
            trimDb = 0.0,
            bassToneDb = 9.5,
            graphicBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { idx, f ->
                val g = when (f) {
                    31.5 -> 15.6
                    40.0 -> 12.5
                    50.0 -> 9.0
                    63.0 -> 3.0
                    else -> 0.0
                }
                EqBand(idx, f, g, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
            }
        )
        val rightTrimmed = leftHeavyBass.copy(trimDb = -3.0)

        val (specL, specR) = BiquadDspMath.computeStereoDynamicsSpecs(
            left = leftHeavyBass,
            right = rightTrimmed,
            mode = EqMode.GRAPHIC,
            topology = EqTopology.CASCADE,
            autoPreampHeadroom = false,
            sampleRateHz = 48000.0,
            stageMode = StageResolutionMode.SINGLE_32,
            fftBlockSize = 8192
        )

        // Gain centering must shift positive sub-low swing into negative preamp headroom, never > 0 dB
        assertTrue("Expected positive gain centering shift > 10 dB, got ${specL.hardwareGainShiftDb}", specL.hardwareGainShiftDb > 10.0)
        assertTrue("Hardware input gain must stay <= 0 dB, got ${specL.hardwareInputGainDb}", specL.hardwareInputGainDb <= 0.01f)
        // Single-stage max band gain stays comfortably inside ±12.5 dB instead of hitting +23.3 dB OEM clamp!
        val maxPreBandL = specL.preEqBands.maxOf { it.gainDb }
        assertTrue("Expected centered SINGLE_32 peak band <= 12.5 dB, got $maxPreBandL dB", maxPreBandL <= 12.5f)
        // Exact 3.0 dB L-R stereo trim delta preserved identically on both logical & hardware input gains
        assertEquals(3.0f, specL.effectiveInputGainDb - specR.effectiveInputGainDb, 0.01f)
        assertEquals(3.0f, specL.hardwareInputGainDb - specR.hardwareInputGainDb, 0.01f)
        // Composite transfer gain is bit-identical across every band
        for (k in 0 until 32) {
            val hwTotal = specL.hardwareInputGainDb + specL.preEqBands[k].gainDb
            val logicalTotal = specL.effectiveInputGainDb + specL.fineCompositeGainsDb[k]
            assertEquals(logicalTotal, hwTotal.toDouble(), 0.05)
        }
    }

    @Test
    fun analogPeakingEliminatesHighFrequencyNyquistCrampingAndResolvesAidlBlockSizes() {
        // 1. All 31 bands at +6 dB: continuous analog s-plane peaking keeps 8-18 kHz smooth (no 18 kHz +1.3 dB Nyquist plunge!)
        val allPlus6 = ChannelProfile(
            graphicBands = GraphicBandCount.BANDS_31.frequencies().mapIndexed { i, f ->
                EqBand(i, f, 6.0, GraphicBandCount.BANDS_31.baseQ, FilterType.PEAKING, true)
            }
        )
        val eval = BiquadDspMath.createChannelEvaluator(allPlus6, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        assertTrue("Expected smooth 12.5 kHz >= +9.0 dB, got ${eval(12500.0)}", eval(12500.0) >= 9.0)
        assertTrue("Expected smooth 16 kHz >= +8.5 dB, got ${eval(16000.0)}", eval(16000.0) >= 8.5)
        assertTrue("Expected smooth 18 kHz >= +6.8 dB (no Nyquist cramping dip), got ${eval(18000.0)}", eval(18000.0) >= 6.8)

        // 2. Android 15/16 AIDL frame duration readback resolves exact power-of-2 hardware FFT block sizes
        assertEquals(512, BiquadDspMath.resolveActualFftBlockSize(10.0f, 48000, 8192))
        assertEquals(2048, BiquadDspMath.resolveActualFftBlockSize(BiquadDspMath.preferredFrameDurationMs(2048, 48000), 48000, 2048))
        assertEquals(4096, BiquadDspMath.resolveActualFftBlockSize(BiquadDspMath.preferredFrameDurationMs(4096, 48000), 48000, 4096))
        assertEquals(8192, BiquadDspMath.resolveActualFftBlockSize(BiquadDspMath.preferredFrameDurationMs(8192, 48000), 48000, 8192))
        assertEquals(16384, BiquadDspMath.resolveActualFftBlockSize(BiquadDspMath.preferredFrameDurationMs(16384, 48000), 48000, 16384))
    }

    @Test
    fun safetyCeilingLimiterCalibrationIsTransparentBelowThresholdAndClampsHotPeaks() {
        assertEquals(-0.3f, DualChannelDynamicsEngine.SAFETY_LIMITER_THRESHOLD_DB, 0.001f)
        assertEquals(20.0f, DualChannelDynamicsEngine.SAFETY_LIMITER_RATIO, 0.001f)
        assertEquals(0.5f, DualChannelDynamicsEngine.SAFETY_LIMITER_ATTACK_MS, 0.001f)
        assertEquals(60.0f, DualChannelDynamicsEngine.SAFETY_LIMITER_RELEASE_MS, 0.001f)

        // 100% transparent up to -0.3 dBFS
        assertEquals(-6.0, DualChannelDynamicsEngine.computeSafetyLimiterSteadyStateOutputDb(-6.0), 1e-6)
        assertEquals(-0.3, DualChannelDynamicsEngine.computeSafetyLimiterSteadyStateOutputDb(-0.3), 1e-6)

        // +3.0 dBFS peak stays strictly below 0 dBFS; +5.7 dBFS sits right at 0.0 dBFS
        val outAtPlus3 = DualChannelDynamicsEngine.computeSafetyLimiterSteadyStateOutputDb(3.0)
        assertTrue("Expected +3 dBFS limited strictly below 0 dBFS, got $outAtPlus3", outAtPlus3 < -0.1)
        val outAtPlus5 = DualChannelDynamicsEngine.computeSafetyLimiterSteadyStateOutputDb(5.0)
        assertTrue("Expected +5 dBFS limited strictly below 0 dBFS, got $outAtPlus5", outAtPlus5 < 0.0)
    }

    @Test
    fun selectableBassShelfFrequencyShapesSubBassVsUpperBassAccurately() {
        val bass50 = ChannelProfile(bassToneDb = 8.0, bassFreqHz = 50.0)
        val bass120 = ChannelProfile(bassToneDb = 8.0, bassFreqHz = 120.0)

        val eval50 = BiquadDspMath.createChannelEvaluator(bass50, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        val eval120 = BiquadDspMath.createChannelEvaluator(bass120, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)

        // At 120 Hz, the 120 Hz shelf has much more boost (~+4 dB half-gain) than the 50 Hz sub shelf
        assertTrue("Expected 120Hz shelf > 50Hz shelf at 120Hz by >= 2.5 dB", eval120(120.0) - eval50(120.0) >= 2.5)
        // Both still deliver full low-shelf energy down at 25 Hz
        assertTrue("Expected 50Hz shelf >= +6.5 dB at 25Hz, got ${eval50(25.0)}", eval50(25.0) >= 6.5)
        assertTrue("Expected 120Hz shelf >= +7.5 dB at 25Hz, got ${eval120(25.0)}", eval120(25.0) >= 7.5)
    }

    @Test
    fun engineTelemetryDetectsOsFftClampingOnlyWhenActiveSessionIsClamped() {
        val session0 = ActiveAudioSessionInfo(0, "android.global.mix", "Output Global", true, "Output Global", 48000)

        val idle = EngineTelemetry(activeFftBlockSize = 512, requestedFftBlockSize = 8192, attachedSessions = emptyList())
        assertFalse("Idle telemetry with no attached sessions must not show OS clamp", idle.isFftClampedByOs)

        val matching = EngineTelemetry(activeFftBlockSize = 8192, requestedFftBlockSize = 8192, attachedSessions = listOf(session0))
        assertFalse("Matching FFT block size must not show OS clamp", matching.isFftClampedByOs)

        val clamped = EngineTelemetry(activeFftBlockSize = 512, requestedFftBlockSize = 8192, attachedSessions = listOf(session0))
        assertTrue("Active session clamped to 512 vs requested 8192 must report isFftClampedByOs", clamped.isFftClampedByOs)
    }

    @Test
    fun bulkPresetBackupCodecRoundTripsOrderConflictsDeviceBindingsAndEdgeCases() {
        val bands15Boost = GraphicBandCount.BANDS_15.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, if (idx == 0) 6.0 else 0.0, GraphicBandCount.BANDS_15.baseQ, FilterType.PEAKING, true)
        }
        val bands15Extreme = GraphicBandCount.BANDS_15.frequencies().mapIndexed { idx, f ->
            EqBand(idx, f, if (idx == 1) 18.5 else 0.0, GraphicBandCount.BANDS_15.baseQ, FilterType.PEAKING, true)
        }
        val p1 = StereoPreset(
            id = "custom_1",
            name = "Bluetooth Mobil",
            graphicBandCount = GraphicBandCount.BANDS_15,
            leftChannel = ChannelProfile(bassToneDb = 4.0, bassFreqHz = 60.0, graphicBands = bands15Boost),
            rightChannel = ChannelProfile(bassToneDb = 4.0, bassFreqHz = 60.0, graphicBands = bands15Boost)
        )
        val p2 = StereoPreset(
            id = "custom_2",
            name = "Subwoofer Rumah",
            graphicBandCount = GraphicBandCount.BANDS_15,
            leftChannel = ChannelProfile(bassToneDb = 7.0, bassFreqHz = 50.0, graphicBands = bands15Extreme),
            rightChannel = ChannelProfile(bassToneDb = 7.0, bassFreqHz = 50.0, graphicBands = bands15Extreme)
        )

        // Empty custom list returns null
        assertNull(PresetBackupCodec.encodeCustomBackup(emptyList(), emptyList()))
        assertNull(PresetBackupCodec.decodeBackupOrSinglePresets("not valid json"))

        // Encode preserves explicit drag order (p2 first, p1 second)
        val jsonBackup = PresetBackupCodec.encodeCustomBackup(
            customPresets = listOf(p1, p2),
            presetOrderIds = listOf("custom_2", "custom_1"),
            exportedAtMillis = 1700000000000L
        )
        assertNotNull(jsonBackup)

        val decoded = PresetBackupCodec.decodeBackupOrSinglePresets(jsonBackup!!)
        assertNotNull(decoded)
        assertTrue(decoded!!.isBulkBundle)
        assertEquals(listOf("Subwoofer Rumah", "Bluetooth Mobil"), decoded.presets.map { it.name })
        assertEquals(50.0, decoded.presets[0].leftChannel.bassFreqHz, 0.01)

        // Fresh restore on empty device: 0 conflicts, unlocks 24dB because p2 has +18.5 dB
        val freshPreview = PresetBackupCodec.previewBulkImport(decoded, emptyList())
        assertEquals(2, freshPreview.newCount)
        assertEquals(0, freshPreview.identicalCount)
        assertTrue(freshPreview.conflictNames.isEmpty())

        var seq = 100
        val freshOutcome = PresetBackupCodec.mergeBulkImport(
            incoming = decoded.presets,
            existingCustom = emptyList(),
            existingDeletedBuiltInIds = emptySet(),
            existingOrderIds = emptyList(),
            existingBindings = emptyMap(),
            visibleBuiltIns = emptyList(),
            replaceConflicts = false,
            idGenerator = { "restored_${seq++}" }
        )
        assertEquals(2, freshOutcome.result.addedCount)
        assertEquals(0, freshOutcome.result.replacedCount)
        assertEquals(0, freshOutcome.result.skippedCount)
        assertTrue(freshOutcome.needs24DbRange)
        assertEquals(listOf("Subwoofer Rumah", "Bluetooth Mobil"), freshOutcome.updatedCustomPresets.map { it.name })

        // Re-importing exact same backup is idempotent (all skipped, 0 conflicts)
        val repeatPreview = PresetBackupCodec.previewBulkImport(decoded, freshOutcome.updatedCustomPresets)
        assertEquals(0, repeatPreview.newCount)
        assertEquals(2, repeatPreview.identicalCount)
        assertTrue(repeatPreview.conflictNames.isEmpty())

        // Modifying "Bluetooth Mobil" locally produces 1 conflict; replacing preserves existing ID & device binding!
        val editedExisting = freshOutcome.updatedCustomPresets.map {
            if (it.name == "Bluetooth Mobil") {
                it.copy(leftChannel = it.leftChannel.copy(bassToneDb = 1.0))
            } else it
        }
        val btId = editedExisting.first { it.name == "Bluetooth Mobil" }.id
        val conflictPreview = PresetBackupCodec.previewBulkImport(decoded, editedExisting)
        assertEquals(listOf("Bluetooth Mobil"), conflictPreview.conflictNames)
        assertEquals(1, conflictPreview.identicalCount)

        val replaceOutcome = PresetBackupCodec.mergeBulkImport(
            incoming = decoded.presets,
            existingCustom = editedExisting,
            existingDeletedBuiltInIds = emptySet(),
            existingOrderIds = editedExisting.map { it.id },
            existingBindings = mapOf("route_bluetooth" to btId),
            visibleBuiltIns = emptyList(),
            replaceConflicts = true
        )
        assertEquals(0, replaceOutcome.result.addedCount)
        assertEquals(1, replaceOutcome.result.replacedCount)
        assertEquals(1, replaceOutcome.result.skippedCount)
        val restoredBt = replaceOutcome.updatedCustomPresets.first { it.name == "Bluetooth Mobil" }
        assertEquals(btId, restoredBt.id)
        assertEquals(btId, replaceOutcome.updatedDeviceBindings["route_bluetooth"])
        assertEquals(4.0, restoredBt.leftChannel.bassToneDb, 0.01)
    }

    @Test
    fun adbAntiKillCommandIncludesWhitelistAppOpsAndStandbyBucket() {
        val cmd = AdbAudioFlingerTracker.BREVENT_ANTI_KILL_CMD
        assertTrue(cmd.contains("deviceidle whitelist +com.purestereo.eq"))
        assertTrue(cmd.contains("RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(cmd.contains("set-standby-bucket com.purestereo.eq active"))
    }

    @Test
    fun adbConflictingOemEffectParserFlagsOnlyActiveOemEffectsAndIgnoresOwnEngine() {
        val dump = """
            Effect Chains:
              1 effects for session 0
              Effect 0:
                Effect ID: 11
                Name: Dynamics Processing
                State: ACTIVE
                Enabled: YES
              Effect 1:
                Effect ID: 12
                Name: Visualizer
                Enabled: YES
              Effect 2:
                Effect ID: 13
                Name: Dolby Atmos
                State: ACTIVE
                Enabled: YES
              Effect 3:
                Effect ID: 14
                Name: Dirac Sound
                State: INACTIVE
                Enabled: NO
              Effect 4:
                Effect ID: 15
                Name: MiSound
                Enabled: YES
              Effect 5:
                Effect ID: 16
                Name: Volume
                Enabled: YES
        """.trimIndent()

        val conflicts = AdbAudioFlingerTracker.parseConflictingOemEffects(dump)
        assertEquals(listOf("Dolby Atmos", "Mi Sound"), conflicts)
    }

    @Test
    fun adbPipelineAndBluetoothCodecParsersExtractActiveFormatMixerAndCodec() {
        val afDump = """
            Output thread 0x70001000, name AudioOut_D, tid 1001, type 0 (MIXER):
              Standby: yes
              Format: 0x1 (pcm16)
            Output thread 0x70002000, name AudioOut_15, tid 1002, type 0 (MIXER):
              Standby: no
              Active tracks: 1
              Format: 0x5 (float)
              FastMixer: state=HOT
        """.trimIndent()

        val (fmt, mixer) = AdbAudioFlingerTracker.parseAudioPipelineFormatAndMixer(afDump)
        assertEquals("PCM Float 32-bit", fmt)
        assertEquals("Fast Mixer", mixer)

        val btDumpLdac = """
            mCodecSelectableCapabilities: [{codecName:SBC},{codecName:AAC},{codecName:LDAC}]
            mCurrentCodecConfig: {codecName:LDAC,mCodecType:4,mSampleRate:0x8(96000),mBitsPerSample:0x2(24),mChannelMode:0x2(STEREO),mCodecSpecific1:1000}
        """.trimIndent()
        assertEquals("LDAC 990kbps • 24-bit", AdbAudioFlingerTracker.parseBluetoothCodecFromDump(btDumpLdac))

        val btDumpAac = """
            SelectableCapabilities: {codecName:SBC}
            Current Codec:
              codecName: AAC
              bitsPerSample: 16
        """.trimIndent()
        assertEquals("AAC • 16-bit", AdbAudioFlingerTracker.parseBluetoothCodecFromDump(btDumpAac))
    }

    @Test
    fun perBluetoothDevicePresetResolutionPrioritizesSpecificDeviceOverGenericRoute() {
        val xfwBt = OutputDeviceProfile(
            deviceKey = "route_bluetooth_xfw_bt",
            displayName = "Bluetooth • XFW-BT",
            routeType = "Bluetooth",
            sampleRateHz = 44100,
            routeCategory = OutputRouteCategory.BLUETOOTH
        )
        val tws = OutputDeviceProfile(
            deviceKey = "route_bluetooth_tws_buds",
            displayName = "Bluetooth • TWS Buds",
            routeType = "Bluetooth",
            sampleRateHz = 48000,
            routeCategory = OutputRouteCategory.BLUETOOTH
        )

        val bindings = mapOf(
            OutputRouteCategory.BLUETOOTH.routeKey to "preset_bt_generic",
            "route_bluetooth_xfw_bt" to "preset_xfw_sound_system"
        )

        assertEquals("preset_xfw_sound_system", EqRepository.resolveBoundPresetIdForDevice(xfwBt, bindings))
        assertEquals("preset_bt_generic", EqRepository.resolveBoundPresetIdForDevice(tws, bindings))
        assertEquals("route_bluetooth_xfw_bt", EqRepository.resolveAutoRememberKey(xfwBt))
    }

    @Test
    fun autoEqParserFitsParametricAndGraphicTxtAccuratelyTo31BandCascade() {
        val peqTxt = """
            # Sony WH-1000XM4 ParametricEQ
            Preamp: -6.2 dB
            Filter 1: ON LSC Fc 105 Hz Gain 4.5 dB Q 0.70
            Filter 2: ON PK Fc 250 Hz Gain -3.5 dB Q 1.20
            Filter 3: ON PK Fc 3200 Hz Gain 4.0 dB Q 2.00
            Filter 4: ON HSC Fc 10000 Hz Gain 2.0 dB Q 0.70
        """.trimIndent()

        assertEquals("Sony WH-1000XM4", AutoEqParser.extractSuggestedName(peqTxt))
        assertEquals("Moondrop Chu II", AutoEqParser.extractSuggestedName("", "Moondrop_Chu_II_GraphicEQ.txt"))

        val peqResult = AutoEqParser.parseToGraphic31Profile(peqTxt)
        assertNotNull(peqResult)
        assertEquals(EqMode.GRAPHIC, peqResult!!.detectedMode)
        assertEquals(31, peqResult.profile.graphicBands.size)

        // Compare fitted 31-band Cascade response against original PEQ target across audible spectrum
        val origPeq = AutoEqParser.parse(peqTxt)!!
        val origEval = BiquadDspMath.createChannelEvaluator(origPeq.profile, EqMode.PARAMETRIC, EqTopology.CASCADE, 48000.0, 1.0)
        val fitEval = BiquadDspMath.createChannelEvaluator(peqResult.profile, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        val checkFreqs = listOf(40.0, 100.0, 250.0, 1000.0, 3150.0, 10000.0)
        for (f in checkFreqs) {
            val err = abs(fitEval(f) - origEval(f))
            assertTrue("Expected AutoEQ 31-band cascade fit error < 0.7 dB at ${f}Hz, got $err dB", err < 0.7)
        }
        // Safe preamp must keep net peak <= 0.1 dB (zero clipping!)
        val (peakDb, _) = BiquadDspMath.findExactPeak(fitEval, peqResult.profile.graphicBands)
        assertTrue("Expected net peak <= 0.1 dB after auto-preamp, got ${peakDb + peqResult.profile.preampDb}", peakDb + peqResult.profile.preampDb <= 0.1)

        val graphicTxt = "GraphicEQ: 20 3.0; 40 3.0; 100 1.5; 250 -2.0; 1000 0.0; 4000 2.5; 10000 1.0; 20000 0.0"
        val graphicResult = AutoEqParser.parseToGraphic31Profile(graphicTxt)
        assertNotNull(graphicResult)
        assertEquals(31, graphicResult!!.profile.graphicBands.size)
        val gEval = BiquadDspMath.createChannelEvaluator(graphicResult.profile, EqMode.GRAPHIC, EqTopology.CASCADE, 48000.0, 1.0)
        assertTrue("Expected fitted GraphicEQ 40Hz close to +3.0 dB, got ${gEval(40.0)}", abs(gEval(40.0) - 3.0) < 0.6)
        assertTrue("Expected fitted GraphicEQ 250Hz close to -2.0 dB, got ${gEval(250.0)}", abs(gEval(250.0) - (-2.0)) < 0.6)
    }

    @Test
    fun systemHardwareMonitorParsersDecodeProcStatDumpsysAndThermalAccurately() {
        // 1. /proc/stat line parsing (total vs idle+iowait jiffies)
        val stat1 = com.purestereo.eq.service.SystemHardwareMonitor.parseProcStatLine(
            "cpu  1000 100 500 8000 400 0 0 0 0 0"
        )
        assertNotNull(stat1)
        assertEquals(10000L, stat1!!.first)
        assertEquals(8400L, stat1.second)
        assertEquals(null, com.purestereo.eq.service.SystemHardwareMonitor.parseProcStatLine("cpu0 100 0 50 850"))

        // 2. dumpsys cpuinfo TOTAL% parsing
        val cpuDump = """
            Load: 3.12 / 2.88 / 2.40
            CPU usage from 5021ms to 15ms ago:
              12% 2401/audioserver: 8% user + 4% kernel
            24.6% TOTAL: 14.1% user + 9.8% kernel + 0.7% softirq
        """.trimIndent()
        assertEquals(25, com.purestereo.eq.service.SystemHardwareMonitor.parseDumpsysCpuInfoPercent(cpuDump))
        assertEquals(null, com.purestereo.eq.service.SystemHardwareMonitor.parseDumpsysCpuInfoPercent("no total line"))

        // 3. dumpsys thermalservice priority parsing (CPU > Skin > GPU > Battery)
        val thermalDump = """
            Current temperatures from HAL:
              Temperature{mValue=34.2, mType=2, mName=battery, mStatus=0}
              Temperature{mValue=38.5, mType=3, mName=skin-therm, mStatus=0}
              Temperature{mValue=41.8, mType=0, mName=cpu-0-0, mStatus=0}
              Temperature{mValue=40.1, mType=1, mName=gpuss-0, mStatus=0}
        """.trimIndent()
        val parsedThermal = com.purestereo.eq.service.SystemHardwareMonitor.parseDumpsysThermalCelsius(thermalDump)
        assertNotNull(parsedThermal)
        assertEquals(41.8f, parsedThermal!!.first, 0.01f)
        assertEquals("CPU", parsedThermal.second)

        val skinOnlyThermal = com.purestereo.eq.service.SystemHardwareMonitor.parseDumpsysThermalCelsius(
            "Temperature{mValue=36.4, mType=3, mName=xo-therm-skin, mStatus=0}"
        )
        assertNotNull(skinOnlyThermal)
        assertEquals(36.4f, skinOnlyThermal!!.first, 0.01f)
        assertEquals("Perangkat", skinOnlyThermal.second)

        // 4. GPU busy percentage parsers (Adreno kgsl, MediaTek GED, dumpsys gpu)
        assertEquals(37, com.purestereo.eq.service.SystemHardwareMonitor.parseSinglePercentToken(" 37 %"))
        assertEquals(42, com.purestereo.eq.service.SystemHardwareMonitor.parseSinglePercentToken("42 100 0"))
        assertEquals(null, com.purestereo.eq.service.SystemHardwareMonitor.parseSinglePercentToken("145"))
        assertEquals(25, com.purestereo.eq.service.SystemHardwareMonitor.parseBusyTotalPairPercent("250000 1000000"))
        assertEquals(64, com.purestereo.eq.service.SystemHardwareMonitor.parseDumpsysGpuPercent("GPU status: gpu_busy: 63.7%"))

        // 5. sysfs thermal normalization (millidegrees, decidegrees, whole degrees, bogus values)
        assertEquals(42.5f, com.purestereo.eq.service.SystemHardwareMonitor.normalizeThermalValueCelsius(42500L)!!, 0.01f)
        assertEquals(35.8f, com.purestereo.eq.service.SystemHardwareMonitor.normalizeThermalValueCelsius(358L)!!, 0.01f)
        assertEquals(39.0f, com.purestereo.eq.service.SystemHardwareMonitor.normalizeThermalValueCelsius(39L)!!, 0.01f)
        assertEquals(null, com.purestereo.eq.service.SystemHardwareMonitor.normalizeThermalValueCelsius(-5000L))
        assertEquals(null, com.purestereo.eq.service.SystemHardwareMonitor.normalizeThermalValueCelsius(500000L))
    }

    @Test
    fun appStringsCoversAll16LanguagesWithNonBlankCriticalLabels() {
        val languages = com.purestereo.eq.model.AppLanguage.entries
        assertEquals(16, languages.size)
        assertEquals(16, languages.map { it.code }.distinct().size)

        for (lang in languages) {
            val s = com.purestereo.eq.ui.i18n.AppStrings.forLanguage(lang)
            assertTrue("Blank tabEqualizer for $lang", s.tabEqualizer.isNotBlank())
            assertTrue("Blank tabSettings for $lang", s.tabSettings.isNotBlank())
            assertTrue("Blank hardwareMonitorTitle for $lang", s.hardwareMonitorTitle.isNotBlank())
            assertTrue("Blank languageTitle for $lang", s.languageTitle.isNotBlank())
            assertTrue("Blank secOutputSystem for $lang", s.secOutputSystem.isNotBlank())
            assertTrue("Blank audioInfoTitle for $lang", s.audioInfoTitle.isNotBlank())
            assertTrue("Blank savePreset for $lang", s.savePreset.isNotBlank())

            for (cat in OutputRouteCategory.entries) {
                assertTrue("Blank routeLabel($cat) for $lang", s.routeLabel(cat).isNotBlank())
            }
            for (stage in StageResolutionMode.entries) {
                assertTrue("Blank stageLabel($stage) for $lang", s.stageLabel(stage).isNotBlank())
                assertTrue("Blank stageDetail($stage) for $lang", s.stageDetail(stage).isNotBlank())
            }
            for (fft in com.purestereo.eq.model.FftBlockSize.entries) {
                assertTrue("Blank fftLabel($fft) for $lang", s.fftLabel(fft).isNotBlank())
                assertTrue("Blank fftDetail($fft) for $lang", s.fftDetail(fft).isNotBlank())
            }
            for (target in com.purestereo.eq.model.ThemeColorTarget.entries) {
                assertTrue("Blank colorTargetLabel($target) for $lang", s.colorTargetLabel(target).isNotBlank())
            }
            for (pf in com.purestereo.eq.model.ChannelPassFilterMode.entries) {
                assertTrue("Blank passFilterLabel($pf) for $lang", s.passFilterLabel(pf).isNotBlank())
            }
        }

        val idStrings = com.purestereo.eq.ui.i18n.AppStrings.forLanguage(com.purestereo.eq.model.AppLanguage.INDONESIAN)
        val enStrings = com.purestereo.eq.ui.i18n.AppStrings.forLanguage(com.purestereo.eq.model.AppLanguage.ENGLISH)
        val jaStrings = com.purestereo.eq.ui.i18n.AppStrings.forLanguage(com.purestereo.eq.model.AppLanguage.JAPANESE)
        assertEquals("Pengaturan", idStrings.tabSettings)
        assertEquals("Settings", enStrings.tabSettings)
        assertTrue(jaStrings.tabSettings != enStrings.tabSettings)
    }
}





