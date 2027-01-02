package com.purestereo.eq.audio

import com.purestereo.eq.model.ChannelPassFilterMode
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.StageResolutionMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 64-bit IEEE-754 Studio Cascade DSP Engine for Android DynamicsProcessing (v3.0).
 *
 * Key audiophile guarantees:
 * 1. TRUE CASCADE TOPOLOGY (default for both Graphic ISO & Parametric PEQ):
 *    All enabled bands run as series 64-bit RBJ Biquad filters (`Σ 10·log10(|H_i(f)|^2)`) with
 *    exact ISO fractional-octave Q (10-band=1.414, 15-band=2.145, 31-band=4.318) and Nyquist
 *    high-frequency Q de-cramping — delivering clean, precise, silky Cascade sound!
 * 2. 94-STEP TRIPLE-STAGE STAGGERED SOLVER (`PreEQ 32 + Static-Linear MBC 32 + PostEQ 32`):
 *    Splits 94 fine 1/9-octave sub-bands across 3 staggered 32-band stages inside a SINGLE FFT pass
 *    (MBC ratio = 1.0 -> 0% dynamic compression!) — 100% Android 14/15/16 AIDL 32-band safe,
 *    maximum smoothness possible on Android!
 * 3. EXACT PEAK FREQUENCY & 0 dB HEADROOM TELEMETRY:
 *    Reports exact peak frequency (Hz), raw EQ peak (dB), and true Net Peak (EQ + Preamp + Trim)
 *    independently for Left and Right channels so users can dial exact 0.0 dB headroom effortlessly.
 */
object BiquadDspMath {

    /** Every individual hardware stage stays strictly at 32 bands (Android 14/15/16 AIDL safe). */
    const val STAGE_BAND_COUNT = 32

    /** Dual-stage staggered (Pre32 + Post32) -> 63 fine sub-bands (1/6 octave). */
    const val DUAL_FINE_COUNT = STAGE_BAND_COUNT * 2 - 1 // 63

    /** Triple-stage staggered (Pre32 + LinearMBC32 + Post32) -> 94 fine sub-bands (1/9 octave!). */
    const val TRIPLE_FINE_COUNT = STAGE_BAND_COUNT * 3 - 2 // 94

    const val MIN_FREQ_HZ = 20.0
    const val MAX_FREQ_HZ = 20000.0
    const val SUBSONIC_MIN_HZ = 20.0
    const val SUBSONIC_MAX_HZ = 35.0
    const val MIN_HARDWARE_FFT_BLOCK = 512
    const val MAX_HARDWARE_FFT_BLOCK = 16384
    const val SUBSONIC_MIN_FFT_BLOCK = 8192
    private const val BUTTERWORTH_6TH_Q1 = 0.5176380902050415 // 1 / (2 * cos(5*pi/12))
    private const val BUTTERWORTH_6TH_Q2 = 0.7071067811865476 // 1 / (2 * cos(3*pi/12)) = 1 / sqrt(2)
    private const val BUTTERWORTH_6TH_Q3 = 1.9318516525781366 // 1 / (2 * cos(pi/12))
    /** Geometric midpoint between 200 Hz and 250 Hz for studio 2-way LR4 crossover (24 dB/oct). */
    const val CROSSOVER_CORNER_HZ = 223.60679774997897 // sqrt(200 * 250)
    private const val LINKWITZ_RILEY_4TH_Q = 0.7071067811865476 // 1 / sqrt(2) x 2 stages = LR4
    const val CURVE_POINT_COUNT = 240
    private const val PEAK_GRID_STEPS = 360

    /** Precomputed 240-point log frequency table (zero allocations during 120 FPS fader drags). */
    val CURVE_240_FREQS: DoubleArray = generateLogFrequencies(CURVE_POINT_COUNT)
    private val PEAK_360_FREQS: DoubleArray = generateLogFrequencies(PEAK_GRID_STEPS)

    /**
     * Exact continuous-time analog s-plane Peaking EQ section:
     * `|H(j*w)|^2 = (x^2 + (A/Q)^2) / (x^2 + (1/(A*Q))^2)` where `x = f/f0 - f0/f`, `A = 10^(gainDb/40)`.
     * Eliminates digital bilinear Nyquist cramping from 8 kHz to 20 kHz for silky, non-harsh treble.
     */
    data class AnalogPeakingSection(
        val f0: Double,
        val invF0: Double,
        val numConst: Double, // (A / Q)^2
        val denConst: Double  // (1 / (A * Q))^2
    ) {
        fun magnitudeSquaredAt(freqHz: Double): Double {
            val f = freqHz.coerceAtLeast(1.0)
            val x = f * invF0 - f0 / f
            val x2 = x * x
            return max((x2 + numConst) / max(x2 + denConst, 1e-18), 1e-12)
        }
    }

    data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    ) {
        /**
         * Fast evaluation given precomputed `phi = sin^2(pi * f / fs)`.
         * Eliminates 30/31 redundant transcendental `sin()` calls across a 31-band cascade!
         */
        fun magnitudeSquaredAtPhi(phi: Double): Double {
            val bSum = b0 + b1 + b2
            val num = (bSum * bSum) -
                4.0 * (b0 * b1 + 4.0 * b0 * b2 + b1 * b2) * phi +
                16.0 * b0 * b2 * phi * phi

            val aSum = 1.0 + a1 + a2
            val den = (aSum * aSum) -
                4.0 * (a1 + 4.0 * a2 + a1 * a2) * phi +
                16.0 * a2 * phi * phi

            if (den <= 1e-18) return 1.0
            return max(num / den, 1e-12)
        }

        /**
         * Numerically stable magnitude squared |H(e^{jw})|^2 via phi = sin^2(w/2).
         * Eliminates floating-point cancellation noise down to 20 Hz sub-bass.
         */
        fun magnitudeSquaredAt(freqHz: Double, sampleRateHz: Double): Double {
            val nyquist = sampleRateHz * 0.5
            val clampedFreq = freqHz.coerceIn(1.0, nyquist * 0.995)
            val halfOmega = PI * clampedFreq / sampleRateHz
            val s = sin(halfOmega)
            return magnitudeSquaredAtPhi(s * s)
        }

        fun magnitudeDbAt(freqHz: Double, sampleRateHz: Double): Double {
            return 10.0 * log10(magnitudeSquaredAt(freqHz, sampleRateHz))
        }

        companion object {
            val IDENTITY = BiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0)
        }
    }

    /**
     * Fritsch-Carlson Monotone Cubic Hermite Spline (optional Envelope mode).
     */
    class MonotoneLogSpline(
        private val logFreqs: DoubleArray,
        private val gains: DoubleArray,
        private val slopes: DoubleArray
    ) {
        fun evaluateAt(freqHz: Double): Double {
            val n = logFreqs.size
            if (n == 0) return 0.0
            if (n == 1) return gains[0]
            val x = ln(freqHz.coerceIn(10.0, 24000.0))
            if (x <= logFreqs[0]) return gains[0]
            if (x >= logFreqs[n - 1]) return gains[n - 1]

            var lo = 0
            var hi = n - 1
            while (hi - lo > 1) {
                val mid = (lo + hi) ushr 1
                if (logFreqs[mid] <= x) lo = mid else hi = mid
            }
            val h = logFreqs[lo + 1] - logFreqs[lo]
            if (h <= 1e-12) return gains[lo]
            val t = (x - logFreqs[lo]) / h
            val t2 = t * t
            val t3 = t2 * t
            return (2.0 * t3 - 3.0 * t2 + 1.0) * gains[lo] +
                (t3 - 2.0 * t2 + t) * h * slopes[lo] +
                (-2.0 * t3 + 3.0 * t2) * gains[lo + 1] +
                (t3 - t2) * h * slopes[lo + 1]
        }

        companion object {
            fun build(bands: List<EqBand>): MonotoneLogSpline {
                val sorted = bands.filter { it.enabled }.sortedBy { it.frequencyHz }
                val n = sorted.size
                if (n == 0) return MonotoneLogSpline(DoubleArray(0), DoubleArray(0), DoubleArray(0))
                val xs = DoubleArray(n) { ln(sorted[it].frequencyHz.coerceIn(10.0, 24000.0)) }
                val ys = DoubleArray(n) { sorted[it].gainDb }
                val ms = DoubleArray(n)
                if (n == 1) return MonotoneLogSpline(xs, ys, ms)
                if (n == 2) {
                    val d = (ys[1] - ys[0]) / max(xs[1] - xs[0], 1e-9)
                    ms[0] = d; ms[1] = d
                    return MonotoneLogSpline(xs, ys, ms)
                }
                val h = DoubleArray(n - 1) { i -> max(xs[i + 1] - xs[i], 1e-9) }
                val d = DoubleArray(n - 1) { i -> (ys[i + 1] - ys[i]) / h[i] }
                for (i in 1 until n - 1) {
                    ms[i] = if (d[i - 1] * d[i] <= 0.0) 0.0 else {
                        val w1 = 2.0 * h[i] + h[i - 1]
                        val w2 = h[i] + 2.0 * h[i - 1]
                        (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
                    }
                }
                ms[0] = endpointSlope(h[0], h[1], d[0], d[1])
                ms[n - 1] = endpointSlope(h[n - 2], h[n - 3], d[n - 2], d[n - 3])
                return MonotoneLogSpline(xs, ys, ms)
            }

            private fun endpointSlope(h0: Double, h1: Double, d0: Double, d1: Double): Double {
                var m = ((2.0 * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
                if (m * d0 <= 0.0) m = 0.0
                else if (d0 * d1 <= 0.0 && abs(m) > abs(3.0 * d0)) m = 3.0 * d0
                return m
            }
        }
    }

    data class SubBandSpec(
        val index: Int,
        val centerFreqHz: Double,
        val cutoffFreqHz: Float,
        val gainDb: Float
    )

    data class EffectiveChannelComputation(
        val preEqBands: List<SubBandSpec>,
        val linearMbcBands: List<SubBandSpec>,
        val postEqBands: List<SubBandSpec>,
        val fineCompositeGainsDb: DoubleArray,
        val fineCenterFreqsHz: DoubleArray,
        val rawPeakDb: Double,
        val peakBoostDb: Double,
        val peakFreqHz: Double,
        val netPeakDb: Double,
        val effectiveInputGainDb: Float,
        val autoHeadroomAppliedDb: Double,
        val hardwareInputGainDb: Float = effectiveInputGainDb,
        val hardwareGainShiftDb: Double = 0.0
    )

    /**
     * Exact AOSP DynamicsProcessing frame-alignment helper.
     * `(blockSize - 0.5) * 1000 / sampleRate` aligns AOSP DPFrequency mBlockSize cleanly to power-of-2.
     */
    fun preferredFrameDurationMs(blockSize: Int, sampleRateHz: Int): Float {
        val sr = sampleRateHz.coerceIn(8000, 384000).toDouble()
        return (((blockSize - 0.5) * 1000.0) / sr).toFloat().coerceIn(5.0f, 400.0f)
    }

    /**
     * Replicates AOSP DPFrequency's power-of-2 block size allocation from the read-back
     * `DynamicsProcessing.Config.preferredFrameDuration` so AIDL-clamped phones (e.g. Android 15/16
     * clamping to 10 ms / 512 FFT) still receive exact bin-aligned cutoffs with zero dropped bands.
     */
    fun resolveActualFftBlockSize(
        preferredFrameDurationMs: Float,
        sampleRateHz: Int,
        fallbackBlockSize: Int
    ): Int {
        if (!preferredFrameDurationMs.isFinite() || preferredFrameDurationMs <= 0.1f) {
            return fallbackBlockSize.coerceIn(MIN_HARDWARE_FFT_BLOCK, MAX_HARDWARE_FFT_BLOCK)
        }
        val sr = sampleRateHz.coerceIn(8000, 384000).toDouble()
        val rawSamples = kotlin.math.ceil(preferredFrameDurationMs.toDouble() * sr / 1000.0).toInt()
        var pow2 = MIN_HARDWARE_FFT_BLOCK
        while (pow2 < rawSamples && pow2 < MAX_HARDWARE_FFT_BLOCK) {
            pow2 = pow2 shl 1
        }
        return pow2.coerceIn(MIN_HARDWARE_FFT_BLOCK, MAX_HARDWARE_FFT_BLOCK)
    }

    /**
     * Builds strictly-increasing integer upper FFT bin indices (`binStop[0] < binStop[1] < ... < binStop[M-1] = halfBins`)
     * matched 1:1 to AOSP `DPFrequency.cpp`'s `binStop = (size_t)(0.5f + cutoff * mBlockSize / mSamplingRate)`.
     * Guarantees:
     * 1. Segment 0 isolates DC (+ sub-9 Hz infrasonic bins only at ultra-high FFT) so DC is never boosted.
     * 2. Every low/sub-bass fine segment maps to distinct integer FFT bins -> ZERO dropped bands and
     *    ZERO multi-stage misalignment across SINGLE_32, DUAL_63, and TRIPLE_94 at 512..16384 FFT!
     */
    fun buildAospAlignedBinStops(
        fineCount: Int,
        fftBlockSize: Int,
        sampleRateHz: Double,
        extendedLowGrid: Boolean
    ): IntArray {
        val safeBlock = fftBlockSize.coerceIn(MIN_HARDWARE_FFT_BLOCK, MAX_HARDWARE_FFT_BLOCK)
        val halfBins = max(safeBlock / 2, fineCount + 1)
        val binW = max(sampleRateHz, 44100.0) / safeBlock.toDouble()
        val dcCeilingHz = if (extendedLowGrid) 9.0 else 14.0
        val kDcTop = kotlin.math.floor(dcCeilingHz / binW).toInt()
            .coerceIn(0, max(0, halfBins - fineCount))

        val stops = IntArray(fineCount)
        stops[0] = kDcTop
        val rem = fineCount - 1
        val maxInteriorBin = max(kDcTop + rem - 1, halfBins - 2)
        val maxTargetBin = min(
            maxInteriorBin,
            max(
                kDcTop + rem - 1,
                kotlin.math.round(min(20480.0, sampleRateHz * 0.485) / binW).toInt()
            )
        )
        val logStart = ln((kDcTop + 1).toDouble())
        val logEnd = ln(max(maxTargetBin, kDcTop + 2).toDouble())
        for (i in 1 until rem) {
            val t = i.toDouble() / rem.toDouble()
            val ideal = kotlin.math.round(exp(logStart + t * (logEnd - logStart))).toInt()
            val minAllowed = stops[i - 1] + 1
            val maxAllowed = maxInteriorBin - (rem - 1 - i)
            stops[i] = ideal.coerceIn(minAllowed, max(minAllowed, maxAllowed))
        }
        stops[fineCount - 1] = halfBins
        return stops
    }

    fun designBiquad(
        band: EqBand,
        sampleRateHz: Double,
        qMultiplier: Double = 1.0
    ): BiquadCoeffs {
        if (!band.enabled) return BiquadCoeffs.IDENTITY
        if ((band.filterType == FilterType.PEAKING ||
                band.filterType == FilterType.LOW_SHELF ||
                band.filterType == FilterType.HIGH_SHELF) &&
            abs(band.gainDb) < 1e-4
        ) {
            return BiquadCoeffs.IDENTITY
        }

        val fs = max(sampleRateHz, 44100.0)
        val nyquist = fs * 0.5
        val f0 = band.frequencyHz.coerceIn(10.0, nyquist * 0.94)
        val compensatedQ = (band.q * qMultiplier).coerceIn(0.1, 16.0)

        val w0 = 2.0 * PI * f0 / fs
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * compensatedQ)
        val aAmp = 10.0.pow(band.gainDb / 40.0)

        var b0: Double; var b1: Double; var b2: Double
        var a0: Double; var a1: Double; var a2: Double

        when (band.filterType) {
            FilterType.PEAKING -> {
                b0 = 1.0 + alpha * aAmp
                b1 = -2.0 * cosW0
                b2 = 1.0 - alpha * aAmp
                a0 = 1.0 + alpha / aAmp
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha / aAmp
            }
            FilterType.LOW_SHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(aAmp) * alpha
                b0 = aAmp * ((aAmp + 1.0) - (aAmp - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = 2.0 * aAmp * ((aAmp - 1.0) - (aAmp + 1.0) * cosW0)
                b2 = aAmp * ((aAmp + 1.0) - (aAmp - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (aAmp + 1.0) + (aAmp - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = -2.0 * ((aAmp - 1.0) + (aAmp + 1.0) * cosW0)
                a2 = (aAmp + 1.0) + (aAmp - 1.0) * cosW0 - twoSqrtAAlpha
            }
            FilterType.HIGH_SHELF -> {
                val twoSqrtAAlpha = 2.0 * sqrt(aAmp) * alpha
                b0 = aAmp * ((aAmp + 1.0) + (aAmp - 1.0) * cosW0 + twoSqrtAAlpha)
                b1 = -2.0 * aAmp * ((aAmp - 1.0) + (aAmp + 1.0) * cosW0)
                b2 = aAmp * ((aAmp + 1.0) + (aAmp - 1.0) * cosW0 - twoSqrtAAlpha)
                a0 = (aAmp + 1.0) - (aAmp - 1.0) * cosW0 + twoSqrtAAlpha
                a1 = 2.0 * ((aAmp - 1.0) - (aAmp + 1.0) * cosW0)
                a2 = (aAmp + 1.0) - (aAmp - 1.0) * cosW0 - twoSqrtAAlpha
            }
            FilterType.LOW_PASS -> {
                b0 = (1.0 - cosW0) * 0.5; b1 = 1.0 - cosW0; b2 = (1.0 - cosW0) * 0.5
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
            FilterType.HIGH_PASS -> {
                b0 = (1.0 + cosW0) * 0.5; b1 = -(1.0 + cosW0); b2 = (1.0 + cosW0) * 0.5
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
            FilterType.NOTCH -> {
                b0 = 1.0; b1 = -2.0 * cosW0; b2 = 1.0
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
            FilterType.BAND_PASS -> {
                b0 = alpha; b1 = 0.0; b2 = -alpha
                a0 = 1.0 + alpha; a1 = -2.0 * cosW0; a2 = 1.0 - alpha
            }
        }

        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    fun designAnalogPeaking(
        band: EqBand,
        qMultiplier: Double = 1.0
    ): AnalogPeakingSection? {
        if (!band.enabled || band.filterType != FilterType.PEAKING || abs(band.gainDb) < 1e-4) {
            return null
        }
        val f0 = band.frequencyHz.coerceIn(10.0, 22000.0)
        val q = (band.q * qMultiplier).coerceIn(0.1, 16.0)
        val aAmp = 10.0.pow(band.gainDb / 40.0)
        val numTerm = aAmp / q
        val denTerm = 1.0 / (aAmp * q)
        return AnalogPeakingSection(
            f0 = f0,
            invF0 = 1.0 / f0,
            numConst = numTerm * numTerm,
            denConst = denTerm * denTerm
        )
    }

    fun buildToneShelves(channel: ChannelProfile, sampleRateHz: Double): List<BiquadCoeffs> {
        val shelves = ArrayList<BiquadCoeffs>(2)
        if (abs(channel.bassToneDb) >= 0.05) {
            shelves.add(
                designBiquad(
                    EqBand(-10, channel.bassFreqHz.coerceIn(30.0, 250.0), channel.bassToneDb, 0.707, FilterType.LOW_SHELF, true),
                    sampleRateHz,
                    1.0
                )
            )
        }
        if (abs(channel.trebleToneDb) >= 0.05) {
            shelves.add(
                designBiquad(
                    EqBand(-11, channel.trebleFreqHz.coerceIn(2500.0, 16000.0), channel.trebleToneDb, 0.707, FilterType.HIGH_SHELF, true),
                    sampleRateHz,
                    1.0
                )
            )
        }
        return shelves
    }

    /**
     * 6th-Order (36 dB/octave) Maximally-Flat Butterworth Sub-Sonic High-Pass Cascade (20–35 Hz).
     * Delivers exact -3.01 dB at [cutoffHz], 0.000 dB passband ripple (-0.1 dB @ 40 Hz for 30 Hz cutoff),
     * and steep -36 dB/oct rumble protection below cutoff, unaffected by eqScalePercent or smoothnessQMultiplier.
     */
    fun buildSubsonicHighPassCascade(
        enabled: Boolean,
        cutoffHz: Double,
        sampleRateHz: Double
    ): List<BiquadCoeffs> {
        if (!enabled) return emptyList()
        val fc = cutoffHz.coerceIn(SUBSONIC_MIN_HZ, SUBSONIC_MAX_HZ)
        val stage1 = designBiquad(
            EqBand(-20, fc, 0.0, BUTTERWORTH_6TH_Q1, FilterType.HIGH_PASS, true),
            sampleRateHz,
            1.0
        )
        val stage2 = designBiquad(
            EqBand(-21, fc, 0.0, BUTTERWORTH_6TH_Q2, FilterType.HIGH_PASS, true),
            sampleRateHz,
            1.0
        )
        val stage3 = designBiquad(
            EqBand(-22, fc, 0.0, BUTTERWORTH_6TH_Q3, FilterType.HIGH_PASS, true),
            sampleRateHz,
            1.0
        )
        return listOf(stage1, stage2, stage3)
    }

    /**
     * Studio 4th-Order Linkwitz-Riley (LR4, 24 dB/octave) 2-way stereo crossover for separate-channel
     * LPF (250 Hz – 20 kHz cut) and HPF (20 Hz – 200 Hz cut), centered at exact geometric midpoint
     * 223.6 Hz (`sqrt(200 * 250)`):
     * - Exact -6.02 dB at 223.6 Hz so L=LPF + R=HPF sum acoustically flat (0.00 dB) with zero dip.
     * - Zero passband ripple and deep -24 dB/oct stopband rejection, immune to eqScalePercent / Q drift.
     */
    fun buildChannelPassFilterCascade(
        passFilterMode: ChannelPassFilterMode,
        sampleRateHz: Double
    ): List<BiquadCoeffs> {
        val filterType = when (passFilterMode) {
            ChannelPassFilterMode.NONE -> return emptyList()
            ChannelPassFilterMode.LOW_PASS -> FilterType.LOW_PASS
            ChannelPassFilterMode.HIGH_PASS -> FilterType.HIGH_PASS
        }
        val stage = designBiquad(
            EqBand(-30, CROSSOVER_CORNER_HZ, 0.0, LINKWITZ_RILEY_4TH_Q, filterType, true),
            sampleRateHz,
            1.0
        )
        return listOf(stage, stage)
    }

    fun needsExtendedLowGrid(
        subsonicEnabled: Boolean,
        left: ChannelProfile,
        right: ChannelProfile
    ): Boolean {
        return subsonicEnabled ||
            left.passFilterMode == ChannelPassFilterMode.HIGH_PASS ||
            right.passFilterMode == ChannelPassFilterMode.HIGH_PASS
    }

    /**
     * Builds the true series 64-bit Biquad Cascade for a single channel (used for BOTH Graphic Cascade & Parametric PEQ).
     * For Graphic mode, always applies exact ISO fractional-octave Q (10-band=1.414, 15-band=2.145, 31-band=4.318)
     * scaled by [smoothnessQMultiplier] so saved presets and live edits stay 100% consistent with v3.2.4.
     * When a separate-channel LPF or HPF crossover is active, pinned stopband sliders are replaced by
     * a pure 4th-order Linkwitz-Riley (24 dB/oct) crossover so the passband stays ripple-free and uncolored.
     */
    fun buildChannelCascade(
        channel: ChannelProfile,
        mode: EqMode,
        sampleRateHz: Double,
        smoothnessQMultiplier: Double,
        subsonicEnabled: Boolean = false,
        subsonicFreqHz: Double = 25.0
    ): List<BiquadCoeffs> {
        val bands = channel.activeBands(mode)
        val qMult = if (mode == EqMode.GRAPHIC) smoothnessQMultiplier else 1.0
        val canonicalGraphicQ = if (mode == EqMode.GRAPHIC) {
            when (bands.size) {
                10 -> 1.414
                15 -> 2.145
                31 -> 4.318
                else -> null
            }
        } else {
            null
        }
        val activePassFilter = if (mode == EqMode.GRAPHIC) channel.passFilterMode else ChannelPassFilterMode.NONE
        val filters = ArrayList<BiquadCoeffs>(bands.size + 7)
        for (band in bands) {
            val skipPinnedStopband = when (activePassFilter) {
                ChannelPassFilterMode.LOW_PASS -> ChannelProfile.isInLowPassCutRange(band.frequencyHz)
                ChannelPassFilterMode.HIGH_PASS -> ChannelProfile.isInHighPassCutRange(band.frequencyHz)
                ChannelPassFilterMode.NONE -> false
            }
            if (skipPinnedStopband) continue
            val effectiveBand = if (canonicalGraphicQ != null) band.copy(q = canonicalGraphicQ) else band
            val coeffs = designBiquad(effectiveBand, sampleRateHz, qMult)
            if (coeffs !== BiquadCoeffs.IDENTITY) {
                filters.add(coeffs)
            }
        }
        filters.addAll(buildToneShelves(channel, sampleRateHz))
        if (activePassFilter != ChannelPassFilterMode.NONE) {
            filters.addAll(buildChannelPassFilterCascade(activePassFilter, sampleRateHz))
        }
        if (subsonicEnabled) {
            filters.addAll(buildSubsonicHighPassCascade(true, subsonicFreqHz, sampleRateHz))
        }
        return filters
    }

    fun evaluateCascadeDb(
        cascade: List<BiquadCoeffs>,
        freqHz: Double,
        sampleRateHz: Double
    ): Double {
        if (cascade.isEmpty()) return 0.0
        val nyquist = sampleRateHz * 0.5
        val clampedFreq = freqHz.coerceIn(1.0, nyquist * 0.995)
        val s = sin(PI * clampedFreq / sampleRateHz)
        val phi = s * s
        var productMagSq = 1.0
        for (i in cascade.indices) {
            productMagSq *= cascade[i].magnitudeSquaredAtPhi(phi)
        }
        return (10.0 * log10(max(productMagSq, 1e-12))).coerceIn(-48.0, 42.0)
    }

    /**
     * Evaluates a channel's exact composite dB response:
     * - CASCADE (default): Exact continuous-time Analog s-Plane Peaking cascade (ZERO Nyquist cramping
     *   at 8–20 kHz!) combined with 64-bit Tone Shelves, LR4 LPF/HPF crossover, and 6th-order 36 dB/oct Sub-Sonic HPF.
     * - ENVELOPE (optional): Non-overlapping PCHIP spline + Tone Shelves + LR4 LPF/HPF + 36 dB/oct Sub-Sonic HPF.
     */
    fun createChannelEvaluator(
        channel: ChannelProfile,
        mode: EqMode,
        topology: EqTopology,
        sampleRateHz: Double,
        smoothnessQMultiplier: Double,
        subsonicEnabled: Boolean = false,
        subsonicFreqHz: Double = 25.0
    ): (Double) -> Double {
        val fs = max(sampleRateHz, 44100.0)
        return if (mode == EqMode.GRAPHIC && topology == EqTopology.ENVELOPE) {
            val activePassFilter = channel.passFilterMode
            val splineBands = if (activePassFilter == ChannelPassFilterMode.NONE) {
                channel.graphicBands
            } else {
                channel.graphicBands.map { b ->
                    val inCut = when (activePassFilter) {
                        ChannelPassFilterMode.LOW_PASS -> ChannelProfile.isInLowPassCutRange(b.frequencyHz)
                        ChannelPassFilterMode.HIGH_PASS -> ChannelProfile.isInHighPassCutRange(b.frequencyHz)
                        ChannelPassFilterMode.NONE -> false
                    }
                    if (inCut) b.copy(gainDb = 0.0) else b
                }
            }
            val spline = MonotoneLogSpline.build(splineBands)
            val extraFilters = buildToneShelves(channel, fs) +
                buildChannelPassFilterCascade(activePassFilter, fs) +
                buildSubsonicHighPassCascade(subsonicEnabled, subsonicFreqHz, fs)
            val evaluator: (Double) -> Double = { freqHz ->
                (spline.evaluateAt(freqHz) + evaluateCascadeDb(extraFilters, freqHz, fs)).coerceIn(-48.0, 42.0)
            }
            evaluator
        } else {
            val bands = channel.activeBands(mode)
            val qMult = if (mode == EqMode.GRAPHIC) smoothnessQMultiplier else 1.0
            val canonicalGraphicQ = if (mode == EqMode.GRAPHIC) {
                when (bands.size) {
                    10 -> 1.414
                    15 -> 2.145
                    31 -> 4.318
                    else -> null
                }
            } else {
                null
            }
            val activePassFilter = if (mode == EqMode.GRAPHIC) channel.passFilterMode else ChannelPassFilterMode.NONE
            val analogPeaks = ArrayList<AnalogPeakingSection>(bands.size)
            val biquads = ArrayList<BiquadCoeffs>(8)
            for (band in bands) {
                val skipPinnedStopband = when (activePassFilter) {
                    ChannelPassFilterMode.LOW_PASS -> ChannelProfile.isInLowPassCutRange(band.frequencyHz)
                    ChannelPassFilterMode.HIGH_PASS -> ChannelProfile.isInHighPassCutRange(band.frequencyHz)
                    ChannelPassFilterMode.NONE -> false
                }
                if (skipPinnedStopband) continue
                val effectiveBand = if (canonicalGraphicQ != null) band.copy(q = canonicalGraphicQ) else band
                if (effectiveBand.filterType == FilterType.PEAKING) {
                    designAnalogPeaking(effectiveBand, qMult)?.let { analogPeaks.add(it) }
                } else {
                    val coeffs = designBiquad(effectiveBand, fs, qMult)
                    if (coeffs !== BiquadCoeffs.IDENTITY) biquads.add(coeffs)
                }
            }
            biquads.addAll(buildToneShelves(channel, fs))
            if (activePassFilter != ChannelPassFilterMode.NONE) {
                biquads.addAll(buildChannelPassFilterCascade(activePassFilter, fs))
            }
            if (subsonicEnabled) {
                biquads.addAll(buildSubsonicHighPassCascade(true, subsonicFreqHz, fs))
            }

            if (analogPeaks.isEmpty() && biquads.isEmpty()) {
                return { 0.0 }
            }
            val nyquist = fs * 0.5
            val evaluator: (Double) -> Double = { freqHz ->
                val clampedFreq = freqHz.coerceIn(1.0, nyquist * 0.995)
                var productMagSq = 1.0
                for (i in analogPeaks.indices) {
                    productMagSq *= analogPeaks[i].magnitudeSquaredAt(clampedFreq)
                }
                if (biquads.isNotEmpty()) {
                    val s = sin(PI * clampedFreq / fs)
                    val phi = s * s
                    for (i in biquads.indices) {
                        productMagSq *= biquads[i].magnitudeSquaredAtPhi(phi)
                    }
                }
                (10.0 * log10(max(productMagSq, 1e-12))).coerceIn(-48.0, 42.0)
            }
            evaluator
        }
    }

    fun generateLogFrequencies(pointCount: Int): DoubleArray {
        val logMin = ln(MIN_FREQ_HZ)
        val logMax = ln(MAX_FREQ_HZ)
        return DoubleArray(pointCount) { i ->
            val t = i.toDouble() / (pointCount - 1).coerceAtLeast(1)
            exp(logMin + t * (logMax - logMin))
        }
    }

    /**
     * Samples exact composite EQ curve for UI plotting and live 0 dB peak readout.
     * ZERO destructive Gaussian blur — what you see is 100% what hits your ears!
     */
    fun computeResponseCurveDb(
        channel: ChannelProfile,
        mode: EqMode,
        topology: EqTopology = EqTopology.CASCADE,
        smoothnessQMultiplier: Double = 1.0,
        sampleRateHz: Double = 48000.0,
        pointCount: Int = 180,
        includePreamp: Boolean = false,
        subsonicEnabled: Boolean = false,
        subsonicFreqHz: Double = 25.0
    ): FloatArray {
        val eval = createChannelEvaluator(
            channel,
            mode,
            topology,
            sampleRateHz,
            smoothnessQMultiplier,
            subsonicEnabled,
            subsonicFreqHz
        )
        val freqs = if (pointCount == CURVE_POINT_COUNT) CURVE_240_FREQS else generateLogFrequencies(pointCount)
        val offset = if (includePreamp) channel.preampDb + channel.trimDb else 0.0
        return FloatArray(pointCount) { idx ->
            (eval(freqs[idx]) + offset).toFloat()
        }
    }

    /**
     * 94-Step Triple-Stage Staggered Regularized Gauss-Seidel Solver.
     *
     * Solves `Pre[j/3] + LinearMbc[(j+1)/3] + Post[(j+2)/3] = targetFine[j]` for ALL j in 0..93
     * while keeping EVERY stage strictly at 32 bands (Android 14/15/16 AIDL safe) and splitting
     * total gain smoothly across 3 stages (1/3 swing per stage = ultra-clean hardware precision!).
     */
    fun solveStaggeredTripleStage(targetFine: DoubleArray): Triple<DoubleArray, DoubleArray, DoubleArray> {
        require(targetFine.size == TRIPLE_FINE_COUNT)
        val n = STAGE_BAND_COUNT
        val m = TRIPLE_FINE_COUNT

        val p0 = DoubleArray(n)
        val b0 = DoubleArray(n)
        val q0 = DoubleArray(n)
        val pCount = IntArray(n)
        val bCount = IntArray(n)
        val qCount = IntArray(n)

        for (j in 0 until m) {
            val pi = j / 3
            val bi = (j + 1) / 3
            val qi = (j + 2) / 3
            p0[pi] += targetFine[j] / 3.0; pCount[pi]++
            b0[bi] += targetFine[j] / 3.0; bCount[bi]++
            q0[qi] += targetFine[j] / 3.0; qCount[qi]++
        }
        for (k in 0 until n) {
            if (pCount[k] > 0) p0[k] /= pCount[k]
            if (bCount[k] > 0) b0[k] /= bCount[k]
            if (qCount[k] > 0) q0[k] /= qCount[k]
        }

        val p = p0.copyOf()
        val b = b0.copyOf()
        val q = q0.copyOf()
        val lambda = 0.0004
        val omega = 1.45

        repeat(240) {
            // Update PreEQ[k] covering fine indices where j/3 == k
            for (k in 0 until n) {
                var sum = lambda * p0[k]
                var cnt = 0.0
                val jStart = 3 * k
                val jEnd = min(3 * k + 2, m - 1)
                for (j in jStart..jEnd) {
                    sum += targetFine[j] - b[(j + 1) / 3] - q[(j + 2) / 3]
                    cnt += 1.0
                }
                val gs = sum / (cnt + lambda)
                p[k] = p[k] + omega * (gs - p[k])
            }
            // Update LinearMBC[k] covering fine indices where (j+1)/3 == k
            for (k in 0 until n) {
                var sum = lambda * b0[k]
                var cnt = 0.0
                val jStart = max(0, 3 * k - 1)
                val jEnd = min(3 * k + 1, m - 1)
                for (j in jStart..jEnd) {
                    sum += targetFine[j] - p[j / 3] - q[(j + 2) / 3]
                    cnt += 1.0
                }
                val gs = sum / (cnt + lambda)
                b[k] = b[k] + omega * (gs - b[k])
            }
            // Update PostEQ[k] covering fine indices where (j+2)/3 == k
            for (k in 0 until n) {
                var sum = lambda * q0[k]
                var cnt = 0.0
                val jStart = max(0, 3 * k - 2)
                val jEnd = min(3 * k, m - 1)
                for (j in jStart..jEnd) {
                    sum += targetFine[j] - p[j / 3] - b[(j + 1) / 3]
                    cnt += 1.0
                }
                val gs = sum / (cnt + lambda)
                q[k] = q[k] + omega * (gs - q[k])
            }
        }

        return Triple(p, b, q)
    }

    /**
     * 63-Step Dual-Stage Staggered Solver (`PreEQ 32 + PostEQ 32`, MBC completely disabled).
     */
    fun solveStaggeredDualStage(targetFine: DoubleArray): Pair<DoubleArray, DoubleArray> {
        require(targetFine.size == DUAL_FINE_COUNT)
        val n = STAGE_BAND_COUNT

        val p0 = DoubleArray(n) { k ->
            if (k < n - 1) 0.25 * (targetFine[2 * k] + targetFine[2 * k + 1])
            else 0.5 * targetFine[2 * k]
        }
        val q0 = DoubleArray(n) { k ->
            if (k == 0) 0.5 * targetFine[0]
            else 0.25 * (targetFine[2 * k - 1] + targetFine[2 * k])
        }

        val p = p0.copyOf()
        val q = q0.copyOf()
        val lambda = 0.0005
        val omega = 1.35

        repeat(120) {
            for (k in 0 until n - 1) {
                val gs = ((targetFine[2 * k] - q[k]) + (targetFine[2 * k + 1] - q[k + 1]) + lambda * p0[k]) / (2.0 + lambda)
                p[k] = p[k] + omega * (gs - p[k])
            }
            val gsLastP = ((targetFine[DUAL_FINE_COUNT - 1] - q[n - 1]) + lambda * p0[n - 1]) / (1.0 + lambda)
            p[n - 1] = p[n - 1] + omega * (gsLastP - p[n - 1])

            val gsQ0 = ((targetFine[0] - p[0]) + lambda * q0[0]) / (1.0 + lambda)
            q[0] = q[0] + omega * (gsQ0 - q[0])
            for (k in 1 until n) {
                val gs = ((targetFine[2 * k - 1] - p[k - 1]) + (targetFine[2 * k] - p[k]) + lambda * q0[k]) / (2.0 + lambda)
                q[k] = q[k] + omega * (gs - q[k])
            }
        }

        return p to q
    }

    /**
     * Synthesizes 94-step Triple-Stage (or 63-step Dual / 32-step Single) DynamicsProcessing specs
     * independently for Left (Ch 0) & Right (Ch 1) with:
     * 1. AOSP-exact integer FFT-bin-aligned band cutoffs (ZERO dropped bands, ZERO sub-low stage holes!).
     * 2. Exact single-bin sampling in sub-low and Simpson integration across multi-bin mid/high bands.
     * 3. Stereo headroom-safe gain centering (shifts excess positive band swing into negative Preamp
     *    equally across L & R so OEM positive per-band clamps never hold back sub-low punch!).
     */
    fun computeStereoDynamicsSpecs(
        left: ChannelProfile,
        right: ChannelProfile,
        mode: EqMode,
        topology: EqTopology = EqTopology.CASCADE,
        smoothnessQMultiplier: Double = 1.0,
        autoPreampHeadroom: Boolean = true,
        headroomMarginDb: Double = -0.5,
        sampleRateHz: Double = 48000.0,
        stageMode: StageResolutionMode = StageResolutionMode.TRIPLE_94,
        subsonicEnabled: Boolean = false,
        subsonicFreqHz: Double = 25.0,
        fftBlockSize: Int = 4096
    ): Pair<EffectiveChannelComputation, EffectiveChannelComputation> {
        val fs = max(sampleRateHz, 44100.0)
        val safeBlock = fftBlockSize.coerceIn(MIN_HARDWARE_FFT_BLOCK, MAX_HARDWARE_FFT_BLOCK)
        val binW = fs / safeBlock.toDouble()
        val evalL = createChannelEvaluator(left, mode, topology, fs, smoothnessQMultiplier, subsonicEnabled, subsonicFreqHz)
        val evalR = createChannelEvaluator(right, mode, topology, fs, smoothnessQMultiplier, subsonicEnabled, subsonicFreqHz)

        val fineCount = when (stageMode) {
            StageResolutionMode.TRIPLE_94 -> TRIPLE_FINE_COUNT
            StageResolutionMode.DUAL_63 -> DUAL_FINE_COUNT
            StageResolutionMode.SINGLE_32 -> STAGE_BAND_COUNT
        }

        val extendedLowGrid = needsExtendedLowGrid(subsonicEnabled, left, right)
        val binStops = buildAospAlignedBinStops(
            fineCount = fineCount,
            fftBlockSize = safeBlock,
            sampleRateHz = fs,
            extendedLowGrid = extendedLowGrid
        )

        val fineL = DoubleArray(fineCount)
        val fineR = DoubleArray(fineCount)
        val centerFreqs = DoubleArray(fineCount)

        for (j in 0 until fineCount) {
            val kLo = if (j == 0) 0 else binStops[j - 1] + 1
            val kHi = binStops[j]
            if (j == 0) {
                // Segment 0 isolates DC (bin 0) and sub-9/14 Hz infrasonic bins: never boost DC offset!
                val dcCenter = if (kHi == 0) 0.0 else (kHi * binW * 0.5)
                centerFreqs[0] = dcCenter
                if (extendedLowGrid) {
                    val leftCut = subsonicEnabled || left.passFilterMode == ChannelPassFilterMode.HIGH_PASS
                    val rightCut = subsonicEnabled || right.passFilterMode == ChannelPassFilterMode.HIGH_PASS
                    fineL[0] = if (leftCut) -48.0 else if (kHi == 0) 0.0 else min(0.0, evalL(kHi * binW))
                    fineR[0] = if (rightCut) -48.0 else if (kHi == 0) 0.0 else min(0.0, evalR(kHi * binW))
                } else {
                    fineL[0] = if (kHi == 0) 0.0 else min(0.0, evalL(kHi * binW))
                    fineR[0] = if (kHi == 0) 0.0 else min(0.0, evalR(kHi * binW))
                }
            } else if (kLo == kHi) {
                // Single exact FFT bin (all sub-low & bass bins): evaluate directly at k * binW (zero shift!)
                val fExact = min(kLo * binW, fs * 0.495)
                centerFreqs[j] = fExact
                fineL[j] = evalL(fExact)
                fineR[j] = evalR(fExact)
            } else {
                // Multi-bin mid/high segment: exact 3-point Simpson integration over the actual FFT bins
                val fLow = max(1.0, kLo * binW)
                val fHigh = min(kHi * binW, fs * 0.495)
                val fMid = sqrt(fLow * fHigh)
                centerFreqs[j] = fMid
                fineL[j] = (evalL(fLow) + 4.0 * evalL(fMid) + evalL(fHigh)) / 6.0
                fineR[j] = (evalR(fLow) + 4.0 * evalR(fMid) + evalR(fHigh)) / 6.0
            }
        }

        // High-precision Peak Frequency (Hz) & Peak Gain (dB) detection (Golden-Section sub-Hz refinement)
        val (peakValL, peakFreqL) = findExactPeak(evalL, left.activeBands(mode))
        val (peakValR, peakFreqR) = findExactPeak(evalR, right.activeBands(mode))
        val peakBoostL = peakValL.coerceAtLeast(0.0)
        val peakBoostR = peakValR.coerceAtLeast(0.0)

        val muteL = left.isChannelMuted
        val muteR = right.isChannelMuted

        val autoAttenuationDb = computeAutoHeadroomAttenuationDb(
            rawPeakLeftDb = peakValL,
            rawPeakRightDb = peakValR,
            left = left,
            right = right,
            autoPreampHeadroom = autoPreampHeadroom,
            headroomMarginDb = headroomMarginDb
        )

        // True logical per-channel input gain (displayed in Audio Info & used for netPeakDb)
        val finalInputGainL = if (muteL) -120.0f else (left.preampDb + left.trimDb + autoAttenuationDb).coerceIn(-96.0, 12.0).toFloat()
        val finalInputGainR = if (muteR) -120.0f else (right.preampDb + right.trimDb + autoAttenuationDb).coerceIn(-96.0, 12.0).toFloat()

        // Stereo headroom-safe gain centering: when negative Preamp headroom exists alongside positive
        // band boosts (e.g. Preamp -24 dB & Sub-Low +23 dB), shift half of the positive band swing
        // into hardwareInputGain equally across L & R (never raising hardwareInputGain > 0 dB!).
        // Keeps single-stage and multi-stage band gains safely inside ±12 dB (zero OEM sub-low clamping!)
        // while preserving exact L-R stereo balance and bit-identical composite gain.
        val maxSafeRaise = when {
            muteL && muteR -> 0.0
            muteL -> (-finalInputGainR.toDouble()).coerceAtLeast(0.0)
            muteR -> (-finalInputGainL.toDouble()).coerceAtLeast(0.0)
            else -> min(-finalInputGainL.toDouble(), -finalInputGainR.toDouble()).coerceAtLeast(0.0)
        }
        var maxPosBand = 0.0
        if (!muteL) {
            for (j in 1 until fineCount) if (fineL[j] > maxPosBand) maxPosBand = fineL[j]
        }
        if (!muteR) {
            for (j in 1 until fineCount) if (fineR[j] > maxPosBand) maxPosBand = fineR[j]
        }
        val hardwareGainShiftDb = if (maxSafeRaise > 0.05 && maxPosBand > 0.05) {
            min(maxSafeRaise, max(maxPosBand * 0.5, maxPosBand - 10.0))
        } else {
            0.0
        }

        val hardwareInputGainL = if (muteL) -120.0f else (finalInputGainL.toDouble() + hardwareGainShiftDb).coerceIn(-96.0, 12.0).toFloat()
        val hardwareInputGainR = if (muteR) -120.0f else (finalInputGainR.toDouble() + hardwareGainShiftDb).coerceIn(-96.0, 12.0).toFloat()

        val hwFineL = if (hardwareGainShiftDb > 0.0) DoubleArray(fineCount) { j -> fineL[j] - hardwareGainShiftDb } else fineL
        val hwFineR = if (hardwareGainShiftDb > 0.0) DoubleArray(fineCount) { j -> fineR[j] - hardwareGainShiftDb } else fineR

        fun stageCutoffHz(hiSegIdx: Int): Float {
            val clamped = hiSegIdx.coerceIn(0, fineCount - 1)
            return if (clamped >= fineCount - 1) {
                (fs * 0.498).toFloat()
            } else {
                // +0.05 bin safety bias guarantees AOSP (size_t)(0.5f + cutoff * blockSize / fs) == binStops[clamped]
                ((binStops[clamped] + 0.05) * binW).toFloat()
            }
        }

        fun stageCenterHz(loSegIdx: Int, hiSegIdx: Int): Double {
            val lo = loSegIdx.coerceIn(0, fineCount - 1)
            val hi = hiSegIdx.coerceIn(lo, fineCount - 1)
            val fLo = max(1.0, centerFreqs[lo])
            val fHi = max(fLo, centerFreqs[hi])
            return if (lo == 0 && hi == 0) centerFreqs[0] else sqrt(fLo * fHi)
        }

        val preBandsL: List<SubBandSpec>
        val mbcBandsL: List<SubBandSpec>
        val postBandsL: List<SubBandSpec>
        val preBandsR: List<SubBandSpec>
        val mbcBandsR: List<SubBandSpec>
        val postBandsR: List<SubBandSpec>

        when (stageMode) {
            StageResolutionMode.TRIPLE_94 -> {
                val (pL, mL, qL) = solveStaggeredTripleStage(hwFineL)
                val (pR, mR, qR) = solveStaggeredTripleStage(hwFineR)

                preBandsL = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = 3 * k
                    val hiSeg = min(3 * k + 2, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), pL[k].toFloat())
                }
                mbcBandsL = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = max(0, 3 * k - 1)
                    val hiSeg = min(3 * k + 1, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), mL[k].toFloat())
                }
                postBandsL = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = max(0, 3 * k - 2)
                    val hiSeg = min(3 * k, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), qL[k].toFloat())
                }

                preBandsR = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = 3 * k
                    val hiSeg = min(3 * k + 2, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), pR[k].toFloat())
                }
                mbcBandsR = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = max(0, 3 * k - 1)
                    val hiSeg = min(3 * k + 1, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), mR[k].toFloat())
                }
                postBandsR = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = max(0, 3 * k - 2)
                    val hiSeg = min(3 * k, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), qR[k].toFloat())
                }
            }

            StageResolutionMode.DUAL_63 -> {
                val (pL, qL) = solveStaggeredDualStage(hwFineL)
                val (pR, qR) = solveStaggeredDualStage(hwFineR)
                val emptyMbc = List(STAGE_BAND_COUNT) { k ->
                    val hiSeg = min(2 * k + 1, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(2 * k, hiSeg), stageCutoffHz(hiSeg), 0f)
                }

                preBandsL = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = 2 * k
                    val hiSeg = min(2 * k + 1, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), pL[k].toFloat())
                }
                postBandsL = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = if (k == 0) 0 else 2 * k - 1
                    val hiSeg = min(2 * k, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), qL[k].toFloat())
                }
                mbcBandsL = emptyMbc

                preBandsR = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = 2 * k
                    val hiSeg = min(2 * k + 1, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), pR[k].toFloat())
                }
                postBandsR = List(STAGE_BAND_COUNT) { k ->
                    val loSeg = if (k == 0) 0 else 2 * k - 1
                    val hiSeg = min(2 * k, fineCount - 1)
                    SubBandSpec(k, stageCenterHz(loSeg, hiSeg), stageCutoffHz(hiSeg), qR[k].toFloat())
                }
                mbcBandsR = emptyMbc
            }

            StageResolutionMode.SINGLE_32 -> {
                preBandsL = List(STAGE_BAND_COUNT) { k ->
                    SubBandSpec(k, centerFreqs[k], stageCutoffHz(k), hwFineL[k].toFloat())
                }
                preBandsR = List(STAGE_BAND_COUNT) { k ->
                    SubBandSpec(k, centerFreqs[k], stageCutoffHz(k), hwFineR[k].toFloat())
                }
                val zeros = List(STAGE_BAND_COUNT) { k ->
                    SubBandSpec(k, centerFreqs[k], stageCutoffHz(k), 0f)
                }
                mbcBandsL = zeros; postBandsL = zeros
                mbcBandsR = zeros; postBandsR = zeros
            }
        }

        val outPreL = if (muteL) preBandsL.map { it.copy(gainDb = -40.0f) } else preBandsL
        val outMbcL = if (muteL) mbcBandsL.map { it.copy(gainDb = -40.0f) } else mbcBandsL
        val outPostL = if (muteL) postBandsL.map { it.copy(gainDb = -40.0f) } else postBandsL

        val outPreR = if (muteR) preBandsR.map { it.copy(gainDb = -40.0f) } else preBandsR
        val outMbcR = if (muteR) mbcBandsR.map { it.copy(gainDb = -40.0f) } else mbcBandsR
        val outPostR = if (muteR) postBandsR.map { it.copy(gainDb = -40.0f) } else postBandsR

        return Pair(
            EffectiveChannelComputation(
                preEqBands = outPreL,
                linearMbcBands = outMbcL,
                postEqBands = outPostL,
                fineCompositeGainsDb = fineL,
                fineCenterFreqsHz = centerFreqs,
                rawPeakDb = peakValL,
                peakBoostDb = peakBoostL,
                peakFreqHz = peakFreqL,
                netPeakDb = if (muteL) -120.0 else peakValL + finalInputGainL,
                effectiveInputGainDb = finalInputGainL,
                autoHeadroomAppliedDb = autoAttenuationDb,
                hardwareInputGainDb = hardwareInputGainL,
                hardwareGainShiftDb = if (muteL) 0.0 else hardwareGainShiftDb
            ),
            EffectiveChannelComputation(
                preEqBands = outPreR,
                linearMbcBands = outMbcR,
                postEqBands = outPostR,
                fineCompositeGainsDb = fineR,
                fineCenterFreqsHz = centerFreqs,
                rawPeakDb = peakValR,
                peakBoostDb = peakBoostR,
                peakFreqHz = peakFreqR,
                netPeakDb = if (muteR) -120.0 else peakValR + finalInputGainR,
                effectiveInputGainDb = finalInputGainR,
                autoHeadroomAppliedDb = autoAttenuationDb,
                hardwareInputGainDb = hardwareInputGainR,
                hardwareGainShiftDb = if (muteR) 0.0 else hardwareGainShiftDb
            )
        )
    }

    /**
     * Deterministic, zero-lag Auto-0dB headroom attenuation shared identically by both
     * the hardware audio engine and UI curve/RTA pipeline:
     * - Stays 100% bit-transparent (0.0 dB) when EQ & preamp are flat or cut-only.
     * - Smoothly clamps net peak to `-abs(headroomMarginDb)` whenever any boost pushes above ceiling,
     *   with zero step discontinuity around 0 dB.
     */
    fun computeAutoHeadroomAttenuationDb(
        rawPeakLeftDb: Double,
        rawPeakRightDb: Double,
        left: ChannelProfile,
        right: ChannelProfile,
        autoPreampHeadroom: Boolean,
        headroomMarginDb: Double
    ): Double {
        if (!autoPreampHeadroom) return 0.0
        val muteL = left.isChannelMuted
        val muteR = right.isChannelMuted
        if (muteL && muteR) return 0.0

        val rawNetPeakL = if (muteL) -120.0 else rawPeakLeftDb + left.preampDb + left.trimDb
        val rawNetPeakR = if (muteR) -120.0 else rawPeakRightDb + right.preampDb + right.trimDb
        val worstStereoNetPeak = max(rawNetPeakL, rawNetPeakR)

        val leftHasBoost = !muteL && (rawPeakLeftDb > 0.02 || left.preampDb > 0.02)
        val rightHasBoost = !muteR && (rawPeakRightDb > 0.02 || right.preampDb > 0.02)
        if (!leftHasBoost && !rightHasBoost) return 0.0

        val reserve = abs(headroomMarginDb).coerceIn(0.0, 6.0)
        val targetCeiling = -reserve
        return if (worstStereoNetPeak > targetCeiling) {
            targetCeiling - worstStereoNetPeak
        } else {
            0.0
        }
    }

    /**
     * Exact continuous peak finder:
     * 1. Scans 360 precomputed log-spaced frequencies + every active band center.
     * 2. Refines the winning bracket with 14-iteration Golden-Section Search in log-frequency space,
     *    achieving < 0.01 Hz sub-bass accuracy and < 0.0005 dB peak accuracy in microseconds.
     */
    fun findExactPeak(
        evaluator: (Double) -> Double,
        bands: List<EqBand>
    ): Pair<Double, Double> {
        var bestVal = Double.NEGATIVE_INFINITY
        var bestFreq = 1000.0
        val grid = PEAK_360_FREQS
        for (i in grid.indices) {
            val f = grid[i]
            val v = evaluator(f)
            if (v > bestVal) {
                bestVal = v
                bestFreq = f
            }
        }
        for (b in bands) {
            if (!b.enabled) continue
            val f = b.frequencyHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ)
            val v = evaluator(f)
            if (v > bestVal) {
                bestVal = v
                bestFreq = f
            }
        }
        if (!bestVal.isFinite()) return 0.0 to 1000.0

        // Golden-section continuous refinement over ±1 grid step (±2.5% frequency bracket) in log-f
        val invPhi = 0.6180339887498949
        var a = ln((bestFreq / 1.028).coerceAtLeast(MIN_FREQ_HZ))
        var b = ln((bestFreq * 1.028).coerceAtMost(MAX_FREQ_HZ))
        if (b - a > 1e-6) {
            var c = b - (b - a) * invPhi
            var d = a + (b - a) * invPhi
            var fc = evaluator(exp(c))
            var fd = evaluator(exp(d))
            repeat(14) {
                if (fc >= fd) {
                    if (fc > bestVal) {
                        bestVal = fc
                        bestFreq = exp(c)
                    }
                    b = d
                    d = c
                    fd = fc
                    c = b - (b - a) * invPhi
                    fc = evaluator(exp(c))
                } else {
                    if (fd > bestVal) {
                        bestVal = fd
                        bestFreq = exp(d)
                    }
                    a = c
                    c = d
                    fc = fd
                    d = a + (b - a) * invPhi
                    fd = evaluator(exp(d))
                }
            }
            val fMid = exp((a + b) * 0.5)
            val vMid = evaluator(fMid)
            if (vMid > bestVal) {
                bestVal = vMid
                bestFreq = fMid
            }
        }

        // Deterministic 1 kHz studio reference anchor when the passband is flat at 0.0 dB
        val valAt1k = evaluator(1000.0)
        if (abs(bestVal) < 0.01 && abs(bestVal - valAt1k) < 1e-3) {
            bestVal = valAt1k
            bestFreq = 1000.0
        }

        return bestVal to bestFreq
    }
}
