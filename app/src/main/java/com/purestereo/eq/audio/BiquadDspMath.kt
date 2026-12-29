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
 * 64-bit IEEE-754 Double Precision Biquad DSP Engine.
 *
 * Implements RBJ Audio EQ Cookbook transfer functions with high-frequency Nyquist cramping
 * compensation and numerically stable sin^2(w/2) magnitude evaluation so sub-bass (20 Hz)
 * and air frequencies (16-20 kHz) remain silky smooth without quantization noise or harshness.
 */
object BiquadDspMath {

    /** Number of high-resolution internal DynamicsProcessing FFT/FIR sub-bands per channel. */
    const val INTERNAL_DSP_BANDS = 64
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
         * Avoids catastrophic floating-point cancellation at 20-80 Hz (where cos(w) ~ 0.999996).
         */
        fun magnitudeSquaredAt(freqHz: Double, sampleRateHz: Double): Double {
            val nyquist = sampleRateHz * 0.5
            val clampedFreq = freqHz.coerceIn(1.0, nyquist * 0.995)
            val halfOmega = PI * clampedFreq / sampleRateHz
            val s = sin(halfOmega)
            val phi = s * s // sin^2(w / 2)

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

    data class SubBandSpec(
        val index: Int,
        val centerFreqHz: Double,
        val cutoffFreqHz: Float,
        val gainDb: Float
    )

    data class EffectiveChannelComputation(
        val subBands: List<SubBandSpec>,
        val peakBoostDb: Double,
        val effectiveInputGainDb: Float,
        val autoHeadroomAppliedDb: Double
    )

    /**
     * Computes normalized 64-bit Biquad coefficients for a single EQ band with
     * Nyquist cramping Q-compensation near fs/2 so 10kHz-20kHz bands don't pinch harshly.
     */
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
        // Clamp center frequency safely below Nyquist to keep digital pole locations stable
        val f0 = band.frequencyHz.coerceIn(10.0, nyquist * 0.94)
        val baseQ = (band.q * qMultiplier).coerceIn(0.1, 16.0)

        // Gentle Orfanidis-style high-frequency Q de-cramping above 0.25 * fs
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
        val aAmp = 10.0.pow(band.gainDb / 40.0) // sqrt(10^(dB/20))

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
     * Builds the complete biquad cascade for a single channel (Left or Right),
     * combining active Graphic/Parametric bands plus linear Bass/Treble shelf sliders.
     */
    fun buildChannelCascade(
        channel: ChannelProfile,
        mode: EqMode,
        sampleRateHz: Double,
        smoothnessQMultiplier: Double
    ): List<BiquadCoeffs> {
        val qMult = if (mode == EqMode.GRAPHIC) smoothnessQMultiplier else 1.0
        val activeFilters = ArrayList<BiquadCoeffs>(channel.activeBands(mode).size + 2)

        for (band in channel.activeBands(mode)) {
            val coeffs = designBiquad(band, sampleRateHz, qMult)
            if (coeffs !== BiquadCoeffs.IDENTITY) {
                activeFilters.add(coeffs)
            }
        }

        // Linear Bass Low-Shelf control (replaces rotary knob with pure shelf filter)
        if (abs(channel.bassToneDb) >= 0.05) {
            val bassShelf = EqBand(
                id = -10,
                frequencyHz = channel.bassFreqHz.coerceIn(30.0, 250.0),
                gainDb = channel.bassToneDb,
                q = 0.707,
                filterType = FilterType.LOW_SHELF,
                enabled = true
            )
            activeFilters.add(designBiquad(bassShelf, sampleRateHz, 1.0))
        }

        // Linear Treble High-Shelf control (replaces rotary knob with pure shelf filter)
        if (abs(channel.trebleToneDb) >= 0.05) {
            val trebleShelf = EqBand(
                id = -11,
                frequencyHz = channel.trebleFreqHz.coerceIn(2500.0, 16000.0),
                gainDb = channel.trebleToneDb,
                q = 0.707,
                filterType = FilterType.HIGH_SHELF,
                enabled = true
            )
            activeFilters.add(designBiquad(trebleShelf, sampleRateHz, 1.0))
        }

        return activeFilters
    }

    /**
     * Evaluates composite dB gain of a biquad cascade at an arbitrary frequency in Hz.
     */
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
        return (10.0 * log10(max(productMagSq, 1e-12))).coerceIn(-48.0, 36.0)
    }

    /**
     * Generates log-spaced frequency points between 20 Hz and 20 kHz for smooth UI curve rendering.
     */
    fun generateLogFrequencies(pointCount: Int): DoubleArray {
        val logMin = ln(MIN_FREQ_HZ)
        val logMax = ln(MAX_FREQ_HZ)
        return DoubleArray(pointCount) { i ->
            val t = i.toDouble() / (pointCount - 1).coerceAtLeast(1)
            exp(logMin + t * (logMax - logMin))
        }
    }

    /**
     * Samples the exact frequency response curve (excluding or including preamp) for UI plotting.
     */
    fun computeResponseCurveDb(
        channel: ChannelProfile,
        mode: EqMode,
        smoothnessQMultiplier: Double,
        sampleRateHz: Double = 48000.0,
        pointCount: Int = 180,
        includePreamp: Boolean = false
    ): FloatArray {
        val cascade = buildChannelCascade(channel, mode, sampleRateHz, smoothnessQMultiplier)
        val freqs = generateLogFrequencies(pointCount)
        val offset = if (includePreamp) channel.preampDb + channel.trimDb else 0.0
        return FloatArray(pointCount) { idx ->
            (evaluateCascadeDb(cascade, freqs[idx], sampleRateHz) + offset).toFloat()
        }
    }

    /**
     * Synthesizes 64 high-resolution DynamicsProcessing PreEQ sub-bands per channel
     * using 3-point Simpson integration across each sub-band's log-frequency interval.
     *
     * Also computes exact Zero-Compression Auto-Preamp Headroom across both Left and Right channels
     * so stereo balance is preserved while preventing digital clipping (> 0 dBFS).
     */
    fun computeStereoDynamicsSpecs(
        left: ChannelProfile,
        right: ChannelProfile,
        mode: EqMode,
        smoothnessQMultiplier: Double,
        autoPreampHeadroom: Boolean,
        headroomMarginDb: Double,
        sampleRateHz: Double,
        bandCount: Int = INTERNAL_DSP_BANDS
    ): Pair<EffectiveChannelComputation, EffectiveChannelComputation> {
        val fs = max(sampleRateHz, 44100.0)
        val cascadeL = buildChannelCascade(left, mode, fs, smoothnessQMultiplier)
        val cascadeR = buildChannelCascade(right, mode, fs, smoothnessQMultiplier)

        val logMin = ln(MIN_FREQ_HZ)
        // Upper cutoff edge slightly above 20 kHz so the top DynamicsProcessing bin covers 20 kHz cleanly
        val upperEdgeMax = min(20480.0, fs * 0.49)
        val logMax = ln(upperEdgeMax)

        val subBandsL = ArrayList<SubBandSpec>(bandCount)
        val subBandsR = ArrayList<SubBandSpec>(bandCount)

        var peakPositiveL = 0.0
        var peakPositiveR = 0.0

        for (i in 0 until bandCount) {
            val tLow = i.toDouble() / bandCount
            val tMid = (i + 0.5) / bandCount
            val tHigh = (i + 1.0) / bandCount

            val fLow = exp(logMin + tLow * (logMax - logMin))
            val fMid = exp(logMin + tMid * (logMax - logMin))
            val fHigh = exp(logMin + tHigh * (logMax - logMin))

            // 3-point Simpson integration in dB domain for ultra-smooth bin mapping
            val gainL = (
                evaluateCascadeDb(cascadeL, fLow, fs) +
                    4.0 * evaluateCascadeDb(cascadeL, fMid, fs) +
                    evaluateCascadeDb(cascadeL, fHigh, fs)
                ) / 6.0

            val gainR = (
                evaluateCascadeDb(cascadeR, fLow, fs) +
                    4.0 * evaluateCascadeDb(cascadeR, fMid, fs) +
                    evaluateCascadeDb(cascadeR, fHigh, fs)
                ) / 6.0

            // Track maximum effective boost including channel's manual preamp + trim
            val netPeakAtBinL = gainL + left.preampDb + left.trimDb
            val netPeakAtBinR = gainR + right.preampDb + right.trimDb
            if (netPeakAtBinL > peakPositiveL) peakPositiveL = netPeakAtBinL
            if (netPeakAtBinR > peakPositiveR) peakPositiveR = netPeakAtBinR

            // DynamicsProcessing EqBand uses upper cutoffFrequency of each band
            val cutoffHz = if (i == bandCount - 1) (fs * 0.495).toFloat() else fHigh.toFloat()

            subBandsL.add(
                SubBandSpec(
                    index = i,
                    centerFreqHz = fMid,
                    cutoffFreqHz = cutoffHz,
                    gainDb = gainL.toFloat()
                )
            )
            subBandsR.add(
                SubBandSpec(
                    index = i,
                    centerFreqHz = fMid,
                    cutoffFreqHz = cutoffHz,
                    gainDb = gainR.toFloat()
                )
            )
        }

        // Shared stereo headroom attenuation preserves relative L/R balance while keeping max(L,R) <= 0 dBFS
        val worstStereoOvershoot = max(peakPositiveL, peakPositiveR)
        val autoAttenuationDb = if (autoPreampHeadroom && worstStereoOvershoot > 0.0) {
            -(worstStereoOvershoot + abs(headroomMarginDb))
        } else {
            0.0
        }

        val finalInputGainL = (left.preampDb + left.trimDb + autoAttenuationDb).coerceIn(-36.0, 18.0).toFloat()
        val finalInputGainR = (right.preampDb + right.trimDb + autoAttenuationDb).coerceIn(-36.0, 18.0).toFloat()

        return Pair(
            EffectiveChannelComputation(
                subBands = subBandsL,
                peakBoostDb = subBandsL.maxOfOrNull { it.gainDb.toDouble() }?.coerceAtLeast(0.0) ?: 0.0,
                effectiveInputGainDb = finalInputGainL,
                autoHeadroomAppliedDb = autoAttenuationDb
            ),
            EffectiveChannelComputation(
                subBands = subBandsR,
                peakBoostDb = subBandsR.maxOfOrNull { it.gainDb.toDouble() }?.coerceAtLeast(0.0) ?: 0.0,
                effectiveInputGainDb = finalInputGainR,
                autoHeadroomAppliedDb = autoAttenuationDb
            )
        )
    }
}
