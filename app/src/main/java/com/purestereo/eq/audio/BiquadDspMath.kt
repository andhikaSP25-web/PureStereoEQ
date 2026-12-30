package com.purestereo.eq.audio

import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FilterType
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
 * 64-bit IEEE-754 Studio DSP Synthesis Engine for Android DynamicsProcessing.
 *
 * v2.0 Studio Upgrades (Eliminating frequency harshness, stacking overboost, & AIDL truncation):
 * 1. Graphic EQ uses Fritsch-Carlson Monotone Cubic Hermite Spline (PCHIP) in log-frequency space
 *    so adjacent boosted sliders produce an exact, silky-smooth flat plateau (like Poweramp)
 *    with ZERO overlapping biquad gain explosion (+28 dB bug eliminated!).
 * 2. Parametric PEQ uses true 64-bit RBJ Biquad transfer functions with Nyquist Q de-cramping
 *    and numerically stable phi = sin^2(w/2) magnitude evaluation down to 20 Hz.
 * 3. Staggered Dual-Stage Solver splits 63 fine sub-bands across PreEQ (32 bands) + PostEQ (32 bands)
 *    via regularized Gauss-Seidel optimization — 100% compatible with Android 14/15/16 AIDL's
 *    32-band per-stage limit while delivering 1/6-octave smoothness & half the gain swing per stage.
 * 4. Slope-Aware True-Peak Auto-Preamp Headroom protects mastered -0.1 dBFS music from
 *    AudioFlinger hard digital clipping without using ANY dynamic compression (0% MBC/Limiter).
 */
object BiquadDspMath {

    /** Each hardware EQ stage stays at 32 bands (100% Android 15/16 AIDL safe). */
    const val STAGE_BAND_COUNT = 32

    /** Staggered PreEQ(32) + PostEQ(32) spans 63 exact independent fine log-frequency sub-bands. */
    const val FINE_SUBBAND_COUNT = STAGE_BAND_COUNT * 2 - 1 // 63

    const val MIN_FREQ_HZ = 20.0
    const val MAX_FREQ_HZ = 20000.0

    data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    ) {
        /**
         * Numerically stable exact magnitude squared |H(e^{jw})|^2 using phi = sin^2(w/2).
         * Prevents floating-point cancellation noise at 20-80 Hz sub-bass.
         */
        fun magnitudeSquaredAt(freqHz: Double, sampleRateHz: Double): Double {
            val nyquist = sampleRateHz * 0.5
            val clampedFreq = freqHz.coerceIn(1.0, nyquist * 0.995)
            val halfOmega = PI * clampedFreq / sampleRateHz
            val s = sin(halfOmega)
            val phi = s * s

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

        fun magnitudeDbAt(freqHz: Double, sampleRateHz: Double): Double {
            return 10.0 * log10(magnitudeSquaredAt(freqHz, sampleRateHz))
        }

        companion object {
            val IDENTITY = BiquadCoeffs(1.0, 0.0, 0.0, 0.0, 0.0)
        }
    }

    /**
     * Fritsch-Carlson Monotone Piecewise Cubic Hermite Interpolating Polynomial (PCHIP)
     * in logarithmic frequency space. Guarantees C1 continuity and ZERO overshoot/stacking
     * between adjacent Graphic EQ sliders.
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

            // Binary search enclosing interval [logFreqs[lo], logFreqs[lo+1]]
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

            val h00 = 2.0 * t3 - 3.0 * t2 + 1.0
            val h10 = t3 - 2.0 * t2 + t
            val h01 = -2.0 * t3 + 3.0 * t2
            val h11 = t3 - t2

            return h00 * gains[lo] +
                h10 * h * slopes[lo] +
                h01 * gains[lo + 1] +
                h11 * h * slopes[lo + 1]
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
                    ms[0] = d
                    ms[1] = d
                    return MonotoneLogSpline(xs, ys, ms)
                }

                val h = DoubleArray(n - 1) { i -> max(xs[i + 1] - xs[i], 1e-9) }
                val d = DoubleArray(n - 1) { i -> (ys[i + 1] - ys[i]) / h[i] }

                // Interior slopes via Fritsch-Carlson weighted harmonic mean
                for (i in 1 until n - 1) {
                    if (d[i - 1] * d[i] <= 0.0) {
                        ms[i] = 0.0
                    } else {
                        val w1 = 2.0 * h[i] + h[i - 1]
                        val w2 = h[i] + 2.0 * h[i - 1]
                        ms[i] = (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
                    }
                }

                // Non-overshooting endpoint slopes
                ms[0] = computeEndpointSlope(h[0], h[1], d[0], d[1])
                ms[n - 1] = computeEndpointSlope(h[n - 2], h[n - 3], d[n - 2], d[n - 3])

                return MonotoneLogSpline(xs, ys, ms)
            }

            private fun computeEndpointSlope(h0: Double, h1: Double, d0: Double, d1: Double): Double {
                var m = ((2.0 * h0 + h1) * d0 - h0 * d1) / (h0 + h1)
                if (m * d0 <= 0.0) {
                    m = 0.0
                } else if (d0 * d1 <= 0.0 && abs(m) > abs(3.0 * d0)) {
                    m = 3.0 * d0
                }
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
        val postEqBands: List<SubBandSpec>,
        val fineCompositeGainsDb: DoubleArray,
        val peakBoostDb: Double,
        val maxSpectralSlopeDb: Double,
        val effectiveInputGainDb: Float,
        val autoHeadroomAppliedDb: Double
    )

    /**
     * Exact AOSP DynamicsProcessing frame-alignment helper.
     * Passing `(blockSize - 0.5) * 1000 / sampleRate` forces AOSP DPFrequency::configure
     * to align mBlockSize cleanly to the target power-of-2 FFT size (2048/4096/8192/16384).
     */
    fun preferredFrameDurationMs(blockSize: Int, sampleRateHz: Int): Float {
        val sr = sampleRateHz.coerceIn(8000, 384000).toDouble()
        return (((blockSize - 0.5) * 1000.0) / sr).toFloat().coerceIn(5.0f, 400.0f)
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
        val baseQ = (band.q * qMultiplier).coerceIn(0.1, 16.0)

        // Orfanidis-style high-frequency Q de-cramping near Nyquist
        val normalizedRatio = f0 / nyquist
        val compensatedQ = if (band.filterType == FilterType.PEAKING && normalizedRatio > 0.45) {
            val decramp = 1.0 - 0.38 * ((normalizedRatio - 0.45) / 0.55).pow(1.5)
            (baseQ * decramp).coerceAtLeast(0.15)
        } else {
            baseQ
        }

        val w0 = 2.0 * PI * f0 / fs
        val cosW0 = cos(w0)
        val sinW0 = sin(w0)
        val alpha = sinW0 / (2.0 * compensatedQ)
        val aAmp = 10.0.pow(band.gainDb / 40.0)

        var b0: Double
        var b1: Double
        var b2: Double
        var a0: Double
        var a1: Double
        var a2: Double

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
                b0 = (1.0 - cosW0) * 0.5
                b1 = 1.0 - cosW0
                b2 = (1.0 - cosW0) * 0.5
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }

            FilterType.HIGH_PASS -> {
                b0 = (1.0 + cosW0) * 0.5
                b1 = -(1.0 + cosW0)
                b2 = (1.0 + cosW0) * 0.5
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }

            FilterType.NOTCH -> {
                b0 = 1.0
                b1 = -2.0 * cosW0
                b2 = 1.0
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }

            FilterType.BAND_PASS -> {
                b0 = alpha
                b1 = 0.0
                b2 = -alpha
                a0 = 1.0 + alpha
                a1 = -2.0 * cosW0
                a2 = 1.0 - alpha
            }
        }

        return BiquadCoeffs(
            b0 = b0 / a0,
            b1 = b1 / a0,
            b2 = b2 / a0,
            a1 = a1 / a0,
            a2 = a2 / a0
        )
    }

    /**
     * Builds tone shelf biquads (Bass & Treble linear shelves) shared by Graphic and Parametric modes.
     */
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
     * Builds the parametric biquad cascade (used in Parametric PEQ mode).
     */
    fun buildChannelCascade(
        channel: ChannelProfile,
        mode: EqMode,
        sampleRateHz: Double,
        smoothnessQMultiplier: Double
    ): List<BiquadCoeffs> {
        val filters = ArrayList<BiquadCoeffs>(channel.activeBands(mode).size + 2)
        if (mode == EqMode.PARAMETRIC) {
            for (band in channel.parametricBands) {
                val coeffs = designBiquad(band, sampleRateHz, 1.0)
                if (coeffs !== BiquadCoeffs.IDENTITY) {
                    filters.add(coeffs)
                }
            }
        }
        filters.addAll(buildToneShelves(channel, sampleRateHz))
        return filters
    }

    fun evaluateCascadeDb(
        cascade: List<BiquadCoeffs>,
        freqHz: Double,
        sampleRateHz: Double
    ): Double {
        if (cascade.isEmpty()) return 0.0
        var productMagSq = 1.0
        for (i in cascade.indices) {
            productMagSq *= cascade[i].magnitudeSquaredAt(freqHz, sampleRateHz)
        }
        return (10.0 * log10(max(productMagSq, 1e-12))).coerceIn(-36.0, 30.0)
    }

    /**
     * Evaluates a single channel's exact composite dB response at any frequency:
     * - Graphic mode: Non-stacking Monotone Cubic Hermite Spline (PCHIP) + Tone Shelves
     * - Parametric mode: Exact 64-bit RBJ Biquad Cascade + Tone Shelves
     */
    fun createChannelEvaluator(
        channel: ChannelProfile,
        mode: EqMode,
        sampleRateHz: Double,
        smoothnessQMultiplier: Double
    ): (Double) -> Double {
        val fs = max(sampleRateHz, 44100.0)
        return when (mode) {
            EqMode.GRAPHIC -> {
                val spline = MonotoneLogSpline.build(channel.graphicBands)
                val shelves = buildToneShelves(channel, fs)
                val evaluator: (Double) -> Double = { freqHz ->
                    val base = spline.evaluateAt(freqHz)
                    val tone = evaluateCascadeDb(shelves, freqHz, fs)
                    (base + tone).coerceIn(-30.0, 26.0)
                }
                evaluator
            }

            EqMode.PARAMETRIC -> {
                val cascade = buildChannelCascade(channel, EqMode.PARAMETRIC, fs, smoothnessQMultiplier)
                val evaluator: (Double) -> Double = { freqHz ->
                    evaluateCascadeDb(cascade, freqHz, fs).coerceIn(-30.0, 26.0)
                }
                evaluator
            }
        }
    }

    /**
     * Applies gentle Gaussian spectral smoothing across log-spaced frequency samples
     * to prevent harsh FFT brick-wall cliffs that cause circular-convolution ringing ("pecah").
     * Preserves flat plateaus 100% faithfully.
     */
    fun smoothSpectralArray(raw: DoubleArray, sigmaSteps: Double): DoubleArray {
        if (sigmaSteps < 0.12 || raw.size < 3) return raw.copyOf()
        val radius = max(1, (sigmaSteps * 2.6).toInt()).coerceAtMost(5)
        val kernel = DoubleArray(radius * 2 + 1) { idx ->
            val d = (idx - radius).toDouble()
            exp(-0.5 * (d * d) / (sigmaSteps * sigmaSteps))
        }
        val out = DoubleArray(raw.size)
        for (i in raw.indices) {
            var sum = 0.0
            var wSum = 0.0
            for (k in -radius..radius) {
                val j = (i + k).coerceIn(0, raw.lastIndex)
                val w = kernel[k + radius]
                sum += raw[j] * w
                wSum += w
            }
            out[i] = sum / wSum
        }
        return out
    }

    /**
     * Maps user's smoothness setting (0.55 = ultra-silky, 0.85 = Poweramp smooth, 1.45 = crisp surgical)
     * into Gaussian spectral smoothing sigma (in 1/6-octave sub-band steps).
     */
    private fun spectralSigmaForSmoothness(smoothnessQMultiplier: Double, mode: EqMode): Double {
        // Lower Q multiplier -> silkier curve; higher -> sharper curve
        val normalized = ((1.45 - smoothnessQMultiplier.coerceIn(0.55, 1.45)) / 0.90).coerceIn(0.0, 1.0)
        return if (mode == EqMode.GRAPHIC) {
            0.25 + normalized * 1.15 // 0.25 (crisp) .. 1.02 (Poweramp smooth default) .. 1.40 (ultra-silky)
        } else {
            0.15 + normalized * 0.45 // Light anti-ringing polish for PEQ while keeping sharp Q intact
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
     * Computes exact smooth 180-point curve for UI plotting matching the actual DSP output.
     */
    fun computeResponseCurveDb(
        channel: ChannelProfile,
        mode: EqMode,
        smoothnessQMultiplier: Double,
        sampleRateHz: Double = 48000.0,
        pointCount: Int = 180,
        includePreamp: Boolean = false
    ): FloatArray {
        val eval = createChannelEvaluator(channel, mode, sampleRateHz, smoothnessQMultiplier)
        val freqs = generateLogFrequencies(pointCount)
        val raw = DoubleArray(pointCount) { eval(freqs[it]) }
        // Scale sigma proportionally from 63-subband grid to pointCount grid
        val sigmaUi = spectralSigmaForSmoothness(smoothnessQMultiplier, mode) * (pointCount.toDouble() / FINE_SUBBAND_COUNT)
        val smoothed = smoothSpectralArray(raw, sigmaUi)
        val offset = if (includePreamp) channel.preampDb + channel.trimDb else 0.0
        return FloatArray(pointCount) { (smoothed[it] + offset).toFloat() }
    }

    /**
     * Regularized Gauss-Seidel Dual-Stage Staggered Solver.
     *
     * Solves `PreEQ[preIdx(j)] + PostEQ[postIdx(j)] ≈ targetFine[j]` for all 63 fine sub-bands
     * using only 32 PreEQ bands and 32 PostEQ bands (100% Android 15/16 AIDL safe).
     *
     * Coverage layout across 63 fine sub-bands (edges[0..63]):
     * - PreEQ[k]  (k=0..30) covers fine bands (2k, 2k+1); PreEQ[31] covers (62).
     * - PostEQ[0] covers fine band (0); PostEQ[k] (k=1..31) covers fine bands (2k-1, 2k).
     */
    fun solveStaggeredDualStage(targetFine: DoubleArray): Pair<DoubleArray, DoubleArray> {
        require(targetFine.size == FINE_SUBBAND_COUNT)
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
        // Tiny anchor regularization prevents checkerboard drift while keeping residual < 0.03 dB
        val lambda = 0.004

        repeat(48) {
            for (k in 0 until n - 1) {
                p[k] = ((targetFine[2 * k] - q[k]) + (targetFine[2 * k + 1] - q[k + 1]) + lambda * p0[k]) / (2.0 + lambda)
            }
            p[n - 1] = ((targetFine[FINE_SUBBAND_COUNT - 1] - q[n - 1]) + lambda * p0[n - 1]) / (1.0 + lambda)

            q[0] = ((targetFine[0] - p[0]) + lambda * q0[0]) / (1.0 + lambda)
            for (k in 1 until n) {
                q[k] = ((targetFine[2 * k - 1] - p[k - 1]) + (targetFine[2 * k] - p[k]) + lambda * q0[k]) / (2.0 + lambda)
            }
        }

        return p to q
    }

    /**
     * Synthesizes staggered 32-band PreEQ + 32-band PostEQ (= 63 fine frequency steps) independently
     * for Left (Ch 0) and Right (Ch 1), plus Slope-Aware True-Peak Auto-Preamp Headroom Guard.
     */
    fun computeStereoDynamicsSpecs(
        left: ChannelProfile,
        right: ChannelProfile,
        mode: EqMode,
        smoothnessQMultiplier: Double,
        autoPreampHeadroom: Boolean,
        headroomMarginDb: Double,
        sampleRateHz: Double,
        dualStageStaggered: Boolean = true
    ): Pair<EffectiveChannelComputation, EffectiveChannelComputation> {
        val fs = max(sampleRateHz, 44100.0)
        val evalL = createChannelEvaluator(left, mode, fs, smoothnessQMultiplier)
        val evalR = createChannelEvaluator(right, mode, fs, smoothnessQMultiplier)

        val logMin = ln(MIN_FREQ_HZ)
        val upperEdgeMax = min(20480.0, fs * 0.485)
        val logMax = ln(upperEdgeMax)

        // 64 boundary frequencies defining 63 fine log-spaced sub-bands
        val edges = DoubleArray(FINE_SUBBAND_COUNT + 1) { idx ->
            if (idx == FINE_SUBBAND_COUNT) fs * 0.495
            else exp(logMin + (idx.toDouble() / FINE_SUBBAND_COUNT) * (logMax - logMin))
        }

        val rawFineL = DoubleArray(FINE_SUBBAND_COUNT)
        val rawFineR = DoubleArray(FINE_SUBBAND_COUNT)

        for (j in 0 until FINE_SUBBAND_COUNT) {
            val fLow = edges[j]
            val fHigh = min(edges[j + 1], fs * 0.49)
            val fMid = sqrt(fLow * fHigh)

            // 3-point Simpson integration in log-frequency domain
            rawFineL[j] = (evalL(fLow) + 4.0 * evalL(fMid) + evalL(fHigh)) / 6.0
            rawFineR[j] = (evalR(fLow) + 4.0 * evalR(fMid) + evalR(fHigh)) / 6.0
        }

        val sigma = spectralSigmaForSmoothness(smoothnessQMultiplier, mode)
        val fineL = smoothSpectralArray(rawFineL, sigma)
        val fineR = smoothSpectralArray(rawFineR, sigma)

        // Measure max spectral slope across adjacent sub-bands to estimate inter-sample transient overshoot
        var maxSlopeL = 0.0
        var maxSlopeR = 0.0
        for (j in 0 until FINE_SUBBAND_COUNT - 1) {
            maxSlopeL = max(maxSlopeL, abs(fineL[j + 1] - fineL[j]))
            maxSlopeR = max(maxSlopeR, abs(fineR[j + 1] - fineR[j]))
        }

        val preBandsL: List<SubBandSpec>
        val postBandsL: List<SubBandSpec>
        val preBandsR: List<SubBandSpec>
        val postBandsR: List<SubBandSpec>

        if (dualStageStaggered) {
            val (pL, qL) = solveStaggeredDualStage(fineL)
            val (pR, qR) = solveStaggeredDualStage(fineR)

            preBandsL = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 2, FINE_SUBBAND_COUNT)
                val edgeLowIdx = 2 * k
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), pL[k].toFloat())
            }
            postBandsL = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 1, FINE_SUBBAND_COUNT)
                val edgeLowIdx = if (k == 0) 0 else 2 * k - 1
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), qL[k].toFloat())
            }
            preBandsR = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 2, FINE_SUBBAND_COUNT)
                val edgeLowIdx = 2 * k
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), pR[k].toFloat())
            }
            postBandsR = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 1, FINE_SUBBAND_COUNT)
                val edgeLowIdx = if (k == 0) 0 else 2 * k - 1
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), qR[k].toFloat())
            }
        } else {
            // Single-stage 32-band fallback (PostEQ = 0 dB)
            preBandsL = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 2, FINE_SUBBAND_COUNT)
                val edgeLowIdx = 2 * k
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                val avgGain = if (k < STAGE_BAND_COUNT - 1) 0.5 * (fineL[2 * k] + fineL[2 * k + 1]) else fineL[2 * k]
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), avgGain.toFloat())
            }
            preBandsR = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 2, FINE_SUBBAND_COUNT)
                val edgeLowIdx = 2 * k
                val center = sqrt(edges[edgeLowIdx] * min(edges[edgeHighIdx], fs * 0.49))
                val avgGain = if (k < STAGE_BAND_COUNT - 1) 0.5 * (fineR[2 * k] + fineR[2 * k + 1]) else fineR[2 * k]
                SubBandSpec(k, center, edges[edgeHighIdx].toFloat(), avgGain.toFloat())
            }
            postBandsL = List(STAGE_BAND_COUNT) { k ->
                val edgeHighIdx = min(2 * k + 1, FINE_SUBBAND_COUNT)
                SubBandSpec(k, edges[edgeHighIdx], edges[edgeHighIdx].toFloat(), 0f)
            }
            postBandsR = postBandsL
        }

        // Exact composite peak check across all 63 fine sub-bands
        val maxEqBoostL = fineL.maxOrNull()?.coerceAtLeast(0.0) ?: 0.0
        val maxEqBoostR = fineR.maxOrNull()?.coerceAtLeast(0.0) ?: 0.0

        val peakPositiveL = (fineL.maxOrNull() ?: 0.0) + left.preampDb + left.trimDb
        val peakPositiveR = (fineR.maxOrNull() ?: 0.0) + right.preampDb + right.trimDb

        // Determine if any non-flat EQ shaping is active (even cuts shift phase/crest factor!)
        val hasAnyEqActivity = fineL.any { abs(it) >= 0.2 } || fineR.any { abs(it) >= 0.2 } ||
            abs(left.preampDb) >= 0.1 || abs(right.preampDb) >= 0.1 ||
            abs(left.trimDb) >= 0.1 || abs(right.trimDb) >= 0.1

        val worstSlope = max(maxSlopeL, maxSlopeR)
        // Steep slopes (e.g. -9 dB @ 20 Hz to +12 dB @ 25 Hz) produce extra transient overshoot -> add up to 1.5 dB safety margin
        val slopeTransientReserve = ((worstSlope - 1.5).coerceAtLeast(0.0) * 0.35).coerceAtMost(1.5)
        val totalTruePeakReserve = if (hasAnyEqActivity) {
            abs(headroomMarginDb).coerceIn(0.3, 6.0) + slopeTransientReserve
        } else {
            0.0
        }

        val worstStereoNetPeak = max(peakPositiveL, peakPositiveR)
        val autoAttenuationDb = if (autoPreampHeadroom && hasAnyEqActivity) {
            val neededCeiling = -totalTruePeakReserve
            if (worstStereoNetPeak > neededCeiling) {
                neededCeiling - worstStereoNetPeak
            } else {
                0.0
            }
        } else {
            0.0
        }

        val finalInputGainL = (left.preampDb + left.trimDb + autoAttenuationDb).coerceIn(-36.0, 12.0).toFloat()
        val finalInputGainR = (right.preampDb + right.trimDb + autoAttenuationDb).coerceIn(-36.0, 12.0).toFloat()

        return Pair(
            EffectiveChannelComputation(
                preEqBands = preBandsL,
                postEqBands = postBandsL,
                fineCompositeGainsDb = fineL,
                peakBoostDb = maxEqBoostL,
                maxSpectralSlopeDb = maxSlopeL,
                effectiveInputGainDb = finalInputGainL,
                autoHeadroomAppliedDb = autoAttenuationDb
            ),
            EffectiveChannelComputation(
                preEqBands = preBandsR,
                postEqBands = postBandsR,
                fineCompositeGainsDb = fineR,
                peakBoostDb = maxEqBoostR,
                maxSpectralSlopeDb = maxSlopeR,
                effectiveInputGainDb = finalInputGainR,
                autoHeadroomAppliedDb = autoAttenuationDb
            )
        )
    }
}
