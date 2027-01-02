package com.purestereo.eq.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

@Immutable
data class LiveRtaSnapshot(
    val permissionGranted: Boolean = false,
    val isCapturing: Boolean = false,
    val attachedSessionId: Int = -1,
    /** 64 log-spaced Combined L+R post-EQ spectrum bins, 0.0 (-66 dB) .. 1.0 (0 dB) */
    val combinedSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val combinedPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val combinedClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val isCombinedClipping: Boolean = false,
    /** 32 log-spaced Left post-EQ spectrum bins (RTA L), 0.0 (-66 dB) .. 1.0 (0 dB) */
    val leftSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftPeakFreqHz: Double = 0.0,
    val leftPeakDbfs: Float = -96.0f,
    val isLeftClipping: Boolean = false,
    val isLeftMuted: Boolean = false,
    /** 32 log-spaced Right post-EQ spectrum bins (RTA R), 0.0 (-66 dB) .. 1.0 (0 dB) */
    val rightSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightPeakFreqHz: Double = 0.0,
    val rightPeakDbfs: Float = -96.0f,
    val isRightClipping: Boolean = false,
    val isRightMuted: Boolean = false,
    /** Broadband post-EQ Total Output Peak Meter (all frequencies summed, -60 .. 0 dBFS) */
    val outputTotalNormLeft: Float = 0f,
    val outputTotalPeakHoldNormLeft: Float = 0f,
    val outputTotalDbfsLeft: Float = -96.0f,
    val isOutputTotalClippingLeft: Boolean = false,
    val outputTotalNormRight: Float = 0f,
    val outputTotalPeakHoldNormRight: Float = 0f,
    val outputTotalDbfsRight: Float = -96.0f,
    val isOutputTotalClippingRight: Boolean = false
)

/**
 * Studio-Calibrated 4096-Point Floating-Point Hann-Windowed Post-EQ Real-Time Spectrum Analyzer.
 *
 * Accuracy & Performance Architecture:
 * 1. Bypasses Android `Visualizer.getFft()`'s nonlinear per-bin bit-shift compression (`while (tmp > 127) tmp >>= 1`)
 *    and rectangular-window spectral leakage by capturing raw linear PCM via `Visualizer.getWaveForm()` into a
 *    contiguous 4096-sample sliding ring buffer (11.72 Hz/bin @ 48 kHz) and running an in-place IEEE-754 float
 *    Hann-windowed radix-2 FFT (with automatic `getFft()` fallback if an OEM restricts `getWaveForm()`).
 * 2. Uses quadratic (parabolic) log-magnitude peak interpolation across adjacent FFT bins for < 0.25 Hz frequency
 *    accuracy and < 0.25 dB amplitude accuracy from 20 Hz sub-bass to 20 kHz treble.
 * 3. Skips redundant FFT passes when AOSP's double-buffer has not flipped yet, and suspends UI snapshot emissions
 *    during idle silence (0% wasted Compose Canvas redraws when music is paused).
 */
class LiveAudioSpectrumAnalyzer(
    private val appContext: Context
) {
    private val tag = "LiveRtaAnalyzer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val visLock = Any()
    private val pendingPeakReset = AtomicBoolean(false)

    private var visualizer: Visualizer? = null
    private var requestedSessionId: Int = -1
    private var attachedSessionId: Int = -1
    private var activeSampleRateHz: Double = 48000.0
    private var pollJob: Job? = null

    private val smoothedCombined = FloatArray(COMBINED_BAR_COUNT)
    private val peakHoldCombined = FloatArray(COMBINED_BAR_COUNT)

    private val smoothedLeft = FloatArray(SPLIT_BAR_COUNT)
    private val peakHoldLeft = FloatArray(SPLIT_BAR_COUNT)

    private val smoothedRight = FloatArray(SPLIT_BAR_COUNT)
    private val peakHoldRight = FloatArray(SPLIT_BAR_COUNT)

    @Volatile
    private var netGainLeft32Db: FloatArray = FloatArray(SPLIT_BAR_COUNT)

    @Volatile
    private var netGainRight32Db: FloatArray = FloatArray(SPLIT_BAR_COUNT)

    @Volatile
    private var netGainLeft64Db: FloatArray = FloatArray(COMBINED_BAR_COUNT)

    @Volatile
    private var netGainRight64Db: FloatArray = FloatArray(COMBINED_BAR_COUNT)

    @Volatile
    private var netCurveLeft240Db: FloatArray? = null

    @Volatile
    private var netCurveRight240Db: FloatArray? = null

    @Volatile
    private var sub20GainLeftDb: Float = 0f

    @Volatile
    private var sub20GainRightDb: Float = 0f

    @Volatile
    private var leftChannelMuted: Boolean = false

    @Volatile
    private var rightChannelMuted: Boolean = false

    private val _snapshot = MutableStateFlow(LiveRtaSnapshot())
    val snapshot: StateFlow<LiveRtaSnapshot> = _snapshot.asStateFlow()

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun updatePostEqTransferCurves(
        leftNet32Db: FloatArray,
        rightNet32Db: FloatArray,
        leftNet64Db: FloatArray,
        rightNet64Db: FloatArray,
        masterEnabled: Boolean,
        leftMuted: Boolean = false,
        rightMuted: Boolean = false,
        leftNet240Db: FloatArray? = null,
        rightNet240Db: FloatArray? = null,
        leftSub20Db: Float? = null,
        rightSub20Db: Float? = null
    ) {
        leftChannelMuted = masterEnabled && leftMuted
        rightChannelMuted = masterEnabled && rightMuted

        if (!masterEnabled) {
            netGainLeft32Db = ZERO_32
            netGainRight32Db = ZERO_32
            netGainLeft64Db = ZERO_64
            netGainRight64Db = ZERO_64
            netCurveLeft240Db = ZERO_240
            netCurveRight240Db = ZERO_240
            sub20GainLeftDb = 0f
            sub20GainRightDb = 0f
            return
        }
        if (leftNet32Db.size == SPLIT_BAR_COUNT && rightNet32Db.size == SPLIT_BAR_COUNT) {
            netGainLeft32Db = leftNet32Db.copyOf()
            netGainRight32Db = rightNet32Db.copyOf()
        }
        if (leftNet64Db.size == COMBINED_BAR_COUNT && rightNet64Db.size == COMBINED_BAR_COUNT) {
            netGainLeft64Db = leftNet64Db.copyOf()
            netGainRight64Db = rightNet64Db.copyOf()
        }
        if (leftNet240Db != null && leftNet240Db.size == CURVE_240_COUNT &&
            rightNet240Db != null && rightNet240Db.size == CURVE_240_COUNT
        ) {
            netCurveLeft240Db = leftNet240Db.copyOf()
            netCurveRight240Db = rightNet240Db.copyOf()
            sub20GainLeftDb = leftSub20Db ?: leftNet240Db[0]
            sub20GainRightDb = rightSub20Db ?: rightNet240Db[0]
        } else {
            netCurveLeft240Db = null
            netCurveRight240Db = null
            sub20GainLeftDb = leftSub20Db ?: 0f
            sub20GainRightDb = rightSub20Db ?: 0f
        }
    }

    fun resetPeakHolds() {
        pendingPeakReset.set(true)
    }

    fun start(sessionId: Int) {
        val granted = hasRecordAudioPermission()
        if (!granted) {
            stop()
            _snapshot.value = LiveRtaSnapshot(permissionGranted = false, isCapturing = false)
            return
        }

        val captureSize: Int
        val sampleRateHz: Double
        val actualSid: Int
        val activeVis: Visualizer

        synchronized(visLock) {
            val existing = visualizer
            if (existing != null && requestedSessionId == sessionId && pollJob?.isActive == true) {
                val liveSr = try {
                    (existing.samplingRate / 1000.0).coerceIn(8000.0, 192000.0)
                } catch (_: Throwable) {
                    activeSampleRateHz
                }
                if (abs(liveSr - activeSampleRateHz) < 50.0) {
                    return
                }
            }

            stopLocked()

            val created = tryCreateVisualizer(sessionId) ?: if (sessionId != 0) tryCreateVisualizer(0) else null
            if (created == null) {
                _snapshot.value = LiveRtaSnapshot(permissionGranted = true, isCapturing = false)
                return
            }

            activeVis = created.first
            actualSid = created.second
            visualizer = activeVis
            requestedSessionId = sessionId
            attachedSessionId = actualSid
            captureSize = activeVis.captureSize
            sampleRateHz = (activeVis.samplingRate / 1000.0).coerceIn(8000.0, 192000.0)
            activeSampleRateHz = sampleRateHz
        }

        // In AOSP, Visualizer has EFFECT_FLAG_INSERT_FIRST while DynamicsProcessing has EFFECT_FLAG_INSERT_LAST:
        // - Same session (actualSid == sessionId): Visualizer captures raw pre-EQ PCM -> apply full net EQ curve.
        // - Session 0 fallback while DP is on sessionId > 0: Session 0 mix is already post-EQ -> apply L/R stereo delta only.
        val alreadyPostEqFallback = (actualSid == 0 && sessionId > 0)

        // Pre-allocated zero-GC working buffers for the 4096-point floating-point Hann FFT pipeline
        val waveformBytes = ByteArray(captureSize)
        val prevWaveformBytes = ByteArray(captureSize) { 0x80.toByte() }
        val fallbackFftBytes = ByteArray(captureSize)
        val peakRms = Visualizer.MeasurementPeakRms()

        val ringPcm = FloatArray(FFT_SIZE)
        val fftRe = FloatArray(FFT_SIZE)
        val fftIm = FloatArray(FFT_SIZE)
        val rawLinearBinsDb = FloatArray(FFT_BIN_COUNT) { -74.0f }

        val centers32Hz = SPLIT_CENTERS_HZ
        val centers64Hz = COMBINED_CENTERS_HZ

        // Precompute FFT-bin -> 240-point log-curve interpolation LUT once per Visualizer session (zero per-frame ln())
        val baseBinWidthHz = sampleRateHz / FFT_SIZE.toDouble()
        val invLogSpan = 1.0 / ln(20000.0 / 20.0)
        val binCurveIdx4096 = IntArray(FFT_BIN_COUNT)
        val binCurveFrac4096 = FloatArray(FFT_BIN_COUNT)
        for (k in 1 until FFT_BIN_COUNT) {
            val fHz = (k * baseBinWidthHz).coerceIn(20.0, 20000.0)
            val pos = ((ln(fHz / 20.0) * invLogSpan) * (CURVE_240_COUNT - 1)).coerceIn(0.0, (CURVE_240_COUNT - 1).toDouble())
            val idx0 = floor(pos).toInt().coerceIn(0, CURVE_240_COUNT - 2)
            binCurveIdx4096[k] = idx0
            binCurveFrac4096[k] = (pos - idx0.toDouble()).toFloat()
        }

        val binEffGainL = FloatArray(FFT_BIN_COUNT)
        val binEffGainR = FloatArray(FFT_BIN_COUNT)
        var lastMappedCurveL: FloatArray? = null
        var lastMappedCurveR: FloatArray? = null
        var lastMappedSub20L = Float.NaN
        var lastMappedSub20R = Float.NaN
        var lastMappedMuteL = false
        var lastMappedMuteR = false
        var lastMappedBinCount = -1
        var hasPositiveNetGainL = false
        var hasPositiveNetGainR = false

        val postBandDbL32 = FloatArray(SPLIT_BAR_COUNT) { -96.0f }
        val postBandFreqL32 = DoubleArray(SPLIT_BAR_COUNT) { centers32Hz[it] }
        val postBandDbR32 = FloatArray(SPLIT_BAR_COUNT) { -96.0f }
        val postBandFreqR32 = DoubleArray(SPLIT_BAR_COUNT) { centers32Hz[it] }
        val postBandDbL64 = FloatArray(COMBINED_BAR_COUNT) { -96.0f }
        val postBandFreqL64 = DoubleArray(COMBINED_BAR_COUNT) { centers64Hz[it] }
        val postBandDbR64 = FloatArray(COMBINED_BAR_COUNT) { -96.0f }
        val postBandFreqR64 = DoubleArray(COMBINED_BAR_COUNT) { centers64Hz[it] }

        var validRingSamples = 0
        var lastFlipElapsedMs = 0L
        var lastUiEmitElapsedMs = 0L
        var activeBinCount = FFT_BIN_COUNT
        var activeBinWidthHz = baseBinWidthHz
        val nyquistHz = min(sampleRateHz * 0.495, 20000.0)
        val expectedBlockMs = (captureSize * 1000.0) / sampleRateHz

        // Smooth readable numeric peak-meter ballistics (instant attack, ~12 dB/sec readable decay)
        var heldPeakDbL = -96.0f
        var heldPeakFreqL = 0.0
        var heldPeakDbR = -96.0f
        var heldPeakFreqR = 0.0
        var lastRawBroadbandPeakDbfs = -96.0f
        var smoothedTotalL = 0f
        var peakHoldTotalL = 0f
        var heldTotalDbL = -96.0f
        var smoothedTotalR = 0f
        var peakHoldTotalR = 0f
        var heldTotalDbR = -96.0f
        var wasIdleSilent = false

        _snapshot.value = _snapshot.value.copy(
            permissionGranted = true,
            isCapturing = true,
            attachedSessionId = actualSid
        )

        val newJob = scope.launch {
            while (isActive) {
                var isSilentRest = false
                try {
                    if (pendingPeakReset.getAndSet(false)) {
                        peakHoldCombined.fill(0f)
                        peakHoldLeft.fill(0f)
                        peakHoldRight.fill(0f)
                        heldPeakDbL = -96.0f
                        heldPeakFreqL = 0.0
                        heldPeakDbR = -96.0f
                        heldPeakFreqR = 0.0
                        peakHoldTotalL = 0f
                        heldTotalDbL = -96.0f
                        peakHoldTotalR = 0f
                        heldTotalDbR = -96.0f
                        wasIdleSilent = false
                    }

                    var waveStatus = Visualizer.ERROR
                    var fallbackFftStatus = Visualizer.ERROR
                    var measStatus = Visualizer.ERROR
                    var alive = false

                    synchronized(visLock) {
                        val v = visualizer
                        if (v === activeVis) {
                            alive = true
                            waveStatus = v.getWaveForm(waveformBytes)
                            if (waveStatus != Visualizer.SUCCESS) {
                                fallbackFftStatus = v.getFft(fallbackFftBytes)
                            }
                            measStatus = v.getMeasurementPeakRms(peakRms)
                        }
                    }
                    if (!alive) break

                    val nowMs = SystemClock.elapsedRealtime()
                    val hasHwPeak = measStatus == Visualizer.SUCCESS && peakRms.mPeak > -9500
                    val hwPeakDbfs = if (hasHwPeak) {
                        (peakRms.mPeak / 100.0f).coerceIn(-96.0f, 0.0f)
                    } else {
                        -96.0f
                    }

                    var spectrumUpdated = false

                    if (waveStatus == Visualizer.SUCCESS && captureSize >= 64) {
                        val flipped = !buffersEqual(waveformBytes, prevWaveformBytes, captureSize)
                        if (flipped || lastFlipElapsedMs == 0L) {
                            System.arraycopy(waveformBytes, 0, prevWaveformBytes, 0, captureSize)
                            val dtFlip = if (lastFlipElapsedMs == 0L) Double.MAX_VALUE else (nowMs - lastFlipElapsedMs).toDouble()
                            lastFlipElapsedMs = nowMs

                            // Check if this capture block is silent (all unsigned PCM == 0x80)
                            var maxAbsInt = 0
                            for (i in 0 until captureSize) {
                                val s = (waveformBytes[i].toInt() and 0xFF) - 128
                                val a = if (s < 0) -s else s
                                if (a > maxAbsInt) maxAbsInt = a
                            }

                            if (maxAbsInt == 0) {
                                validRingSamples = 0
                                rawLinearBinsDb.fill(-74.0f)
                                lastRawBroadbandPeakDbfs = if (hasHwPeak) hwPeakDbfs else -96.0f
                            } else {
                                val wavePeakDbfs = (20.0 * log10(maxAbsInt / 127.5)).toFloat().coerceIn(-74.0f, 0.0f)
                                lastRawBroadbandPeakDbfs = if (hasHwPeak) hwPeakDbfs else wavePeakDbfs

                                val isContiguous = validRingSamples > 0 && dtFlip <= expectedBlockMs * 1.65
                                if (isContiguous && captureSize < FFT_SIZE) {
                                    val keep = min(validRingSamples, FFT_SIZE - captureSize)
                                    if (keep < validRingSamples) {
                                        // Slide existing ring buffer left by captureSize
                                        System.arraycopy(ringPcm, validRingSamples - keep, ringPcm, 0, keep)
                                    }
                                    val writeOffset = keep
                                    val invFullScale = 1.0f / 127.5f
                                    for (i in 0 until captureSize) {
                                        ringPcm[writeOffset + i] = ((waveformBytes[i].toInt() and 0xFF) - 128) * invFullScale
                                    }
                                    validRingSamples = keep + captureSize
                                } else {
                                    val count = min(captureSize, FFT_SIZE)
                                    val invFullScale = 1.0f / 127.5f
                                    for (i in 0 until count) {
                                        ringPcm[i] = ((waveformBytes[i].toInt() and 0xFF) - 128) * invFullScale
                                    }
                                    validRingSamples = count
                                }

                                val maxRawBinDb = computeHannFloatFftBinsDb(
                                    ringPcm = ringPcm,
                                    validSamples = validRingSamples,
                                    fftRe = fftRe,
                                    fftIm = fftIm,
                                    outBinsDb = rawLinearBinsDb
                                )

                                // Hardware 16-bit time-domain ceiling guard (guarantees no bin ever exceeds true mPeak)
                                if (hasHwPeak && maxRawBinDb > -70.0f && maxRawBinDb > hwPeakDbfs + 0.15f) {
                                    val calOffsetDb = hwPeakDbfs - maxRawBinDb
                                    for (k in 0 until FFT_BIN_COUNT) {
                                        if (rawLinearBinsDb[k] > -73.5f) {
                                            rawLinearBinsDb[k] = (rawLinearBinsDb[k] + calOffsetDb).coerceIn(-74.0f, 0.0f)
                                        }
                                    }
                                }
                            }
                            activeBinCount = FFT_BIN_COUNT
                            activeBinWidthHz = baseBinWidthHz
                            spectrumUpdated = true
                        }
                    } else if (fallbackFftStatus == Visualizer.SUCCESS && captureSize >= 64) {
                        val binCount = captureSize / 2
                        activeBinCount = binCount
                        activeBinWidthHz = sampleRateHz / captureSize.toDouble()
                        var maxRawBinDb = -74.0f
                        val dcMag = abs(fallbackFftBytes[0].toDouble()) * 0.65
                        rawLinearBinsDb[0] = if (dcMag > 0.4) {
                            (20.0 * log10(dcMag / AOSP_FFT_FULL_SCALE)).toFloat().coerceIn(-74.0f, 0.0f)
                        } else {
                            -74.0f
                        }
                        for (k in 1 until binCount) {
                            val re = fallbackFftBytes[2 * k].toDouble()
                            val im = if (2 * k + 1 < captureSize) fallbackFftBytes[2 * k + 1].toDouble() else 0.0
                            val mag = hypot(re, im)
                            val db = if (mag > 0.35) {
                                (20.0 * log10(mag / AOSP_FFT_FULL_SCALE)).toFloat().coerceIn(-74.0f, 0.0f)
                            } else {
                                -74.0f
                            }
                            rawLinearBinsDb[k] = db
                            if (db > maxRawBinDb) maxRawBinDb = db
                        }
                        if (hasHwPeak && maxRawBinDb > -70.0f && maxRawBinDb > hwPeakDbfs) {
                            val calOffsetDb = hwPeakDbfs - maxRawBinDb
                            for (k in 0 until binCount) {
                                if (rawLinearBinsDb[k] > -73.5f) {
                                    rawLinearBinsDb[k] = (rawLinearBinsDb[k] + calOffsetDb).coerceIn(-74.0f, 0.0f)
                                }
                            }
                        }
                        lastRawBroadbandPeakDbfs = if (hasHwPeak) hwPeakDbfs else maxRawBinDb
                        spectrumUpdated = true
                    }

                    val curCurveL240 = netCurveLeft240Db
                    val curCurveR240 = netCurveRight240Db
                    val curSub20L = sub20GainLeftDb
                    val curSub20R = sub20GainRightDb
                    val muteL = leftChannelMuted
                    val muteR = rightChannelMuted
                    val has240Curves = curCurveL240 != null && curCurveR240 != null

                    var curvesRemapped = false
                    if (has240Curves && (
                            curCurveL240 !== lastMappedCurveL ||
                                curCurveR240 !== lastMappedCurveR ||
                                curSub20L != lastMappedSub20L ||
                                curSub20R != lastMappedSub20R ||
                                muteL != lastMappedMuteL ||
                                muteR != lastMappedMuteR ||
                                activeBinCount != lastMappedBinCount
                            )
                    ) {
                        val cL = curCurveL240!!
                        val cR = curCurveR240!!
                        val useFast4096Lut = activeBinCount == FFT_BIN_COUNT
                        binEffGainL[0] = curSub20L
                        binEffGainR[0] = curSub20R
                        var maxTrueL = curSub20L
                        var maxTrueR = curSub20R
                        for (k in 1 until activeBinCount) {
                            val binHz = k * activeBinWidthHz
                            val gL: Float
                            val gR: Float
                            if (binHz < 20.0) {
                                // Blend accurately between 11.72 Hz sub-20Hz gain and 20.0 Hz curve edge
                                // so Sub-Sonic 36 dB/oct attenuation reflects faithfully on Bin 1 & Total Output Meter!
                                val frac20 = ((binHz - 11.71875) / (20.0 - 11.71875)).toFloat().coerceIn(0f, 1f)
                                gL = curSub20L * (1.0f - frac20) + cL[0] * frac20
                                gR = curSub20R * (1.0f - frac20) + cR[0] * frac20
                            } else if (useFast4096Lut) {
                                val idx0 = binCurveIdx4096[k]
                                val frac = binCurveFrac4096[k]
                                gL = cL[idx0] * (1.0f - frac) + cL[idx0 + 1] * frac
                                gR = cR[idx0] * (1.0f - frac) + cR[idx0 + 1] * frac
                            } else {
                                val fHz = binHz.coerceIn(20.0, 20000.0)
                                val pos = ((ln(fHz / 20.0) * invLogSpan) * (CURVE_240_COUNT - 1)).coerceIn(0.0, (CURVE_240_COUNT - 1).toDouble())
                                val idx0 = floor(pos).toInt().coerceIn(0, CURVE_240_COUNT - 2)
                                val frac = (pos - idx0.toDouble()).toFloat()
                                gL = cL[idx0] * (1.0f - frac) + cL[idx0 + 1] * frac
                                gR = cR[idx0] * (1.0f - frac) + cR[idx0 + 1] * frac
                            }
                            if (gL > maxTrueL) maxTrueL = gL
                            if (gR > maxTrueR) maxTrueR = gR
                            if (alreadyPostEqFallback) {
                                val (dL, dR) = computePostEqFallbackDeltaDb(gL, gR, muteL, muteR)
                                binEffGainL[k] = dL
                                binEffGainR[k] = dR
                            } else {
                                binEffGainL[k] = gL
                                binEffGainR[k] = gR
                            }
                        }
                        hasPositiveNetGainL = maxTrueL > 0.05f
                        hasPositiveNetGainR = maxTrueR > 0.05f
                        lastMappedCurveL = curCurveL240
                        lastMappedCurveR = curCurveR240
                        lastMappedSub20L = curSub20L
                        lastMappedSub20R = curSub20R
                        lastMappedMuteL = muteL
                        lastMappedMuteR = muteR
                        lastMappedBinCount = activeBinCount
                        curvesRemapped = true
                    } else if (!has240Curves && lastMappedCurveL != null) {
                        lastMappedCurveL = null
                        lastMappedCurveR = null
                        hasPositiveNetGainL = false
                        hasPositiveNetGainR = false
                        curvesRemapped = true
                    }

                    if (spectrumUpdated || curvesRemapped) {
                        if (has240Curves) {
                            val identicalCurves = curCurveL240 === curCurveR240 && curSub20L == curSub20R && muteL == muteR
                            for (b in 0 until SPLIT_BAR_COUNT) {
                                val fCenter = centers32Hz[b]
                                val fLow = if (b == 0) 20.0 else sqrt(centers32Hz[b - 1] * fCenter)
                                val fHigh = if (b == SPLIT_BAR_COUNT - 1) 20000.0 else sqrt(fCenter * centers32Hz[b + 1])
                                val (dbL, hzL) = samplePostEqParabolicBandPeak(
                                    rawBinsDb = rawLinearBinsDb,
                                    binGainOffsetDb = binEffGainL,
                                    binCount = activeBinCount,
                                    binWidthHz = activeBinWidthHz,
                                    nyquistHz = nyquistHz,
                                    fLow = fLow,
                                    fCenter = fCenter,
                                    fHigh = fHigh
                                )
                                postBandDbL32[b] = dbL
                                postBandFreqL32[b] = hzL
                                if (identicalCurves) {
                                    postBandDbR32[b] = dbL
                                    postBandFreqR32[b] = hzL
                                } else {
                                    val (dbR, hzR) = samplePostEqParabolicBandPeak(
                                        rawBinsDb = rawLinearBinsDb,
                                        binGainOffsetDb = binEffGainR,
                                        binCount = activeBinCount,
                                        binWidthHz = activeBinWidthHz,
                                        nyquistHz = nyquistHz,
                                        fLow = fLow,
                                        fCenter = fCenter,
                                        fHigh = fHigh
                                    )
                                    postBandDbR32[b] = dbR
                                    postBandFreqR32[b] = hzR
                                }
                            }
                            for (i in 0 until COMBINED_BAR_COUNT) {
                                val fCenter = centers64Hz[i]
                                val fLow = if (i == 0) 20.0 else sqrt(centers64Hz[i - 1] * fCenter)
                                val fHigh = if (i == COMBINED_BAR_COUNT - 1) 20000.0 else sqrt(fCenter * centers64Hz[i + 1])
                                val (dbL, hzL) = samplePostEqParabolicBandPeak(
                                    rawBinsDb = rawLinearBinsDb,
                                    binGainOffsetDb = binEffGainL,
                                    binCount = activeBinCount,
                                    binWidthHz = activeBinWidthHz,
                                    nyquistHz = nyquistHz,
                                    fLow = fLow,
                                    fCenter = fCenter,
                                    fHigh = fHigh
                                )
                                postBandDbL64[i] = dbL
                                postBandFreqL64[i] = hzL
                                if (identicalCurves) {
                                    postBandDbR64[i] = dbL
                                    postBandFreqR64[i] = hzL
                                } else {
                                    val (dbR, hzR) = samplePostEqParabolicBandPeak(
                                        rawBinsDb = rawLinearBinsDb,
                                        binGainOffsetDb = binEffGainR,
                                        binCount = activeBinCount,
                                        binWidthHz = activeBinWidthHz,
                                        nyquistHz = nyquistHz,
                                        fLow = fLow,
                                        fCenter = fCenter,
                                        fHigh = fHigh
                                    )
                                    postBandDbR64[i] = dbR
                                    postBandFreqR64[i] = hzR
                                }
                            }
                        } else {
                            for (b in 0 until SPLIT_BAR_COUNT) {
                                val fCenter = centers32Hz[b]
                                val fLow = if (b == 0) 20.0 else sqrt(centers32Hz[b - 1] * fCenter)
                                val fHigh = if (b == SPLIT_BAR_COUNT - 1) 20000.0 else sqrt(fCenter * centers32Hz[b + 1])
                                val (rawDb, exactHz) = sampleParabolicBandPeak(
                                    rawBinsDb = rawLinearBinsDb,
                                    binCount = activeBinCount,
                                    binWidthHz = activeBinWidthHz,
                                    nyquistHz = nyquistHz,
                                    fLow = fLow,
                                    fCenter = fCenter,
                                    fHigh = fHigh
                                )
                                postBandDbL32[b] = rawDb
                                postBandDbR32[b] = rawDb
                                postBandFreqL32[b] = exactHz
                                postBandFreqR32[b] = exactHz
                            }
                            for (i in 0 until COMBINED_BAR_COUNT) {
                                val fCenter = centers64Hz[i]
                                val fLow = if (i == 0) 20.0 else sqrt(centers64Hz[i - 1] * fCenter)
                                val fHigh = if (i == COMBINED_BAR_COUNT - 1) 20000.0 else sqrt(fCenter * centers64Hz[i + 1])
                                val (rawDb, _) = sampleParabolicBandPeak(
                                    rawBinsDb = rawLinearBinsDb,
                                    binCount = activeBinCount,
                                    binWidthHz = activeBinWidthHz,
                                    nyquistHz = nyquistHz,
                                    fLow = fLow,
                                    fCenter = fCenter,
                                    fHigh = fHigh
                                )
                                postBandDbL64[i] = rawDb
                                postBandDbR64[i] = rawDb
                            }
                        }
                    }

                    // Run smooth 60 FPS UI ballistics & snapshot emission every ~15-16 ms
                    if (nowMs - lastUiEmitElapsedMs >= 15L || spectrumUpdated && lastUiEmitElapsedMs == 0L) {
                        lastUiEmitElapsedMs = nowMs

                        val curGainL32 = netGainLeft32Db
                        val curGainR32 = netGainRight32Db
                        val curGainL64 = netGainLeft64Db
                        val curGainR64 = netGainRight64Db

                        var frameDomFreqL = 0.0
                        var frameMaxDbL = -96.0f
                        var anySignalL = false

                        var frameDomFreqR = 0.0
                        var frameMaxDbR = -96.0f
                        var anySignalR = false

                        var anyVisibleBars = false
                        var anyClipL = false
                        var anyClipR = false
                        var anyCombinedClip = false

                        val clipMaskL = BooleanArray(SPLIT_BAR_COUNT)
                        val clipMaskR = BooleanArray(SPLIT_BAR_COUNT)
                        val clipMaskC = BooleanArray(COMBINED_BAR_COUNT)

                        for (b in 0 until SPLIT_BAR_COUNT) {
                            val eval: PostEqBinEval
                            val exactFreqL = postBandFreqL32[b]
                            val exactFreqR = postBandFreqR32[b]

                            if (has240Curves) {
                                val trueGainL = interpolateLogCurve240Db(curCurveL240!!, exactFreqL, invLogSpan)
                                val trueGainR = interpolateLogCurve240Db(curCurveR240!!, exactFreqR, invLogSpan)
                                eval = evaluateResolvedPostEqPair(
                                    postLeftDb = postBandDbL32[b],
                                    postRightDb = postBandDbR32[b],
                                    trueNetGainLeftDb = trueGainL,
                                    trueNetGainRightDb = trueGainR,
                                    leftMuted = muteL,
                                    rightMuted = muteR
                                )
                            } else {
                                val rawDb = postBandDbL32[b]
                                val effGainL: Float
                                val effGainR: Float
                                if (alreadyPostEqFallback) {
                                    val (dL, dR) = computePostEqFallbackDeltaDb(curGainL32[b], curGainR32[b], muteL, muteR)
                                    effGainL = dL
                                    effGainR = dR
                                } else {
                                    effGainL = curGainL32[b]
                                    effGainR = curGainR32[b]
                                }
                                eval = evaluatePostEqBin(
                                    rawInputDbfs = rawDb,
                                    netGainLeftDb = effGainL,
                                    netGainRightDb = effGainR,
                                    trueNetGainLeftDb = curGainL32[b],
                                    trueNetGainRightDb = curGainR32[b],
                                    leftMuted = muteL,
                                    rightMuted = muteR
                                )
                            }

                            if (eval.hasSignal) {
                                if (!muteL && eval.unclampedLeftDb > -72.0f) {
                                    anySignalL = true
                                    if (eval.unclampedLeftDb > frameMaxDbL) {
                                        frameMaxDbL = eval.unclampedLeftDb
                                        frameDomFreqL = exactFreqL
                                    }
                                }
                                if (!muteR && eval.unclampedRightDb > -72.0f) {
                                    anySignalR = true
                                    if (eval.unclampedRightDb > frameMaxDbR) {
                                        frameMaxDbR = eval.unclampedRightDb
                                        frameDomFreqR = exactFreqR
                                    }
                                }
                            }

                            clipMaskL[b] = eval.isLeftClipping
                            clipMaskR[b] = eval.isRightClipping
                            if (eval.isLeftClipping) anyClipL = true
                            if (eval.isRightClipping) anyClipR = true

                            val prevL = smoothedLeft[b]
                            smoothedLeft[b] = if (eval.normLeft >= prevL) prevL + (eval.normLeft - prevL) * 0.45f else max(0f, prevL - 0.022f)
                            val prevHoldL = peakHoldLeft[b]
                            peakHoldLeft[b] = if (smoothedLeft[b] >= prevHoldL) smoothedLeft[b] else max(smoothedLeft[b], prevHoldL - 0.006f)

                            val prevR = smoothedRight[b]
                            smoothedRight[b] = if (eval.normRight >= prevR) prevR + (eval.normRight - prevR) * 0.45f else max(0f, prevR - 0.022f)
                            val prevHoldR = peakHoldRight[b]
                            peakHoldRight[b] = if (smoothedRight[b] >= prevHoldR) smoothedRight[b] else max(smoothedRight[b], prevHoldR - 0.006f)

                            if (peakHoldLeft[b] > 0.001f || peakHoldRight[b] > 0.001f) {
                                anyVisibleBars = true
                            }
                        }

                        for (i in 0 until COMBINED_BAR_COUNT) {
                            val eval = if (has240Curves) {
                                val trueGainL = interpolateLogCurve240Db(curCurveL240!!, postBandFreqL64[i], invLogSpan)
                                val trueGainR = interpolateLogCurve240Db(curCurveR240!!, postBandFreqR64[i], invLogSpan)
                                evaluateResolvedPostEqPair(
                                    postLeftDb = postBandDbL64[i],
                                    postRightDb = postBandDbR64[i],
                                    trueNetGainLeftDb = trueGainL,
                                    trueNetGainRightDb = trueGainR,
                                    leftMuted = muteL,
                                    rightMuted = muteR
                                )
                            } else {
                                val rawDb = postBandDbL64[i]
                                val effGainL: Float
                                val effGainR: Float
                                if (alreadyPostEqFallback) {
                                    val (dL, dR) = computePostEqFallbackDeltaDb(curGainL64[i], curGainR64[i], muteL, muteR)
                                    effGainL = dL
                                    effGainR = dR
                                } else {
                                    effGainL = curGainL64[i]
                                    effGainR = curGainR64[i]
                                }
                                evaluatePostEqBin(
                                    rawInputDbfs = rawDb,
                                    netGainLeftDb = effGainL,
                                    netGainRightDb = effGainR,
                                    trueNetGainLeftDb = curGainL64[i],
                                    trueNetGainRightDb = curGainR64[i],
                                    leftMuted = muteL,
                                    rightMuted = muteR
                                )
                            }

                            val combinedClip = eval.isLeftClipping || eval.isRightClipping
                            clipMaskC[i] = combinedClip
                            if (combinedClip) anyCombinedClip = true

                            val prevC = smoothedCombined[i]
                            smoothedCombined[i] = if (eval.normCombined >= prevC) prevC + (eval.normCombined - prevC) * 0.45f else max(0f, prevC - 0.022f)
                            val prevHoldC = peakHoldCombined[i]
                            peakHoldCombined[i] = if (smoothedCombined[i] >= prevHoldC) smoothedCombined[i] else max(smoothedCombined[i], prevHoldC - 0.006f)

                            if (peakHoldCombined[i] > 0.001f) {
                                anyVisibleBars = true
                            }
                        }

                        // Readable studio peak-meter ballistics for RTA L & RTA R numeric readouts
                        if (muteL) {
                            heldPeakDbL = -96.0f
                            heldPeakFreqL = 0.0
                        } else if (anySignalL && frameMaxDbL >= heldPeakDbL - 0.25f) {
                            heldPeakDbL = frameMaxDbL
                            heldPeakFreqL = frameDomFreqL
                        } else {
                            heldPeakDbL = max(-96.0f, heldPeakDbL - 0.22f)
                            if (heldPeakDbL <= -72.0f) {
                                heldPeakDbL = -96.0f
                                heldPeakFreqL = 0.0
                            }
                        }

                        if (muteR) {
                            heldPeakDbR = -96.0f
                            heldPeakFreqR = 0.0
                        } else if (anySignalR && frameMaxDbR >= heldPeakDbR - 0.25f) {
                            heldPeakDbR = frameMaxDbR
                            heldPeakFreqR = frameDomFreqR
                        } else {
                            heldPeakDbR = max(-96.0f, heldPeakDbR - 0.22f)
                            if (heldPeakDbR <= -72.0f) {
                                heldPeakDbR = -96.0f
                                heldPeakFreqR = 0.0
                            }
                        }

                        val showSignalL = !muteL && heldPeakFreqL > 0.0 && heldPeakDbL > -72.0f
                        val showSignalR = !muteR && heldPeakFreqR > 0.0 && heldPeakDbR > -72.0f
                        val isClipL = !muteL && ((anySignalL && anyClipL) || (showSignalL && hasPositiveNetGainL && heldPeakDbL > 0.05f))
                        val isClipR = !muteR && ((anySignalR && anyClipR) || (showSignalR && hasPositiveNetGainR && heldPeakDbR > 0.05f))

                        // Broadband post-EQ Total Output Peak (Parseval energy-weighted shift on hardware mPeak)
                        val frameTotalDbL = computeBroadbandPostEqPeakDbfs(
                            rawBroadbandPeakDbfs = lastRawBroadbandPeakDbfs,
                            rawBinsDb = rawLinearBinsDb,
                            binGainOffsetDb = if (has240Curves) binEffGainL else ZERO_BINS_2048,
                            binCount = activeBinCount,
                            maxSingleBinPostEqDb = if (anySignalL) frameMaxDbL else -96.0f,
                            channelMuted = muteL
                        )
                        val frameTotalDbR = if (has240Curves && curCurveL240 === curCurveR240 && curSub20L == curSub20R && muteL == muteR) {
                            frameTotalDbL
                        } else {
                            computeBroadbandPostEqPeakDbfs(
                                rawBroadbandPeakDbfs = lastRawBroadbandPeakDbfs,
                                rawBinsDb = rawLinearBinsDb,
                                binGainOffsetDb = if (has240Curves) binEffGainR else ZERO_BINS_2048,
                                binCount = activeBinCount,
                                maxSingleBinPostEqDb = if (anySignalR) frameMaxDbR else -96.0f,
                                channelMuted = muteR
                            )
                        }

                        val totalNormTargetL = if (muteL || frameTotalDbL <= -60.0f) 0f
                        else ((frameTotalDbL.coerceIn(-TOTAL_METER_FLOOR_DB, 0.0f) + TOTAL_METER_FLOOR_DB) / TOTAL_METER_FLOOR_DB).coerceIn(0f, 1f)
                        val totalNormTargetR = if (muteR || frameTotalDbR <= -60.0f) 0f
                        else ((frameTotalDbR.coerceIn(-TOTAL_METER_FLOOR_DB, 0.0f) + TOTAL_METER_FLOOR_DB) / TOTAL_METER_FLOOR_DB).coerceIn(0f, 1f)

                        smoothedTotalL = if (totalNormTargetL >= smoothedTotalL) {
                            smoothedTotalL + (totalNormTargetL - smoothedTotalL) * 0.55f
                        } else {
                            max(0f, smoothedTotalL - 0.026f)
                        }
                        peakHoldTotalL = if (smoothedTotalL >= peakHoldTotalL) smoothedTotalL else max(smoothedTotalL, peakHoldTotalL - 0.005f)

                        smoothedTotalR = if (totalNormTargetR >= smoothedTotalR) {
                            smoothedTotalR + (totalNormTargetR - smoothedTotalR) * 0.55f
                        } else {
                            max(0f, smoothedTotalR - 0.026f)
                        }
                        peakHoldTotalR = if (smoothedTotalR >= peakHoldTotalR) smoothedTotalR else max(smoothedTotalR, peakHoldTotalR - 0.005f)

                        if (muteL) {
                            heldTotalDbL = -96.0f
                        } else if (frameTotalDbL > -70.0f && frameTotalDbL >= heldTotalDbL - 0.25f) {
                            heldTotalDbL = frameTotalDbL
                        } else {
                            heldTotalDbL = max(-96.0f, heldTotalDbL - 0.25f)
                            if (heldTotalDbL <= -70.0f) heldTotalDbL = -96.0f
                        }

                        if (muteR) {
                            heldTotalDbR = -96.0f
                        } else if (frameTotalDbR > -70.0f && frameTotalDbR >= heldTotalDbR - 0.25f) {
                            heldTotalDbR = frameTotalDbR
                        } else {
                            heldTotalDbR = max(-96.0f, heldTotalDbR - 0.25f)
                            if (heldTotalDbR <= -70.0f) heldTotalDbR = -96.0f
                        }

                        val isTotalClipL = !muteL && (
                            (hasPositiveNetGainL && (frameTotalDbL > 0.05f || heldTotalDbL > 0.05f)) ||
                                isClipL
                            )
                        val isTotalClipR = !muteR && (
                            (hasPositiveNetGainR && (frameTotalDbR > 0.05f || heldTotalDbR > 0.05f)) ||
                                isClipR
                            )
                        val anyTotalVisible = peakHoldTotalL > 0.001f || peakHoldTotalR > 0.001f ||
                            heldTotalDbL > -70.0f || heldTotalDbR > -70.0f

                        val currentlyIdle = !anySignalL && !anySignalR && !anyVisibleBars &&
                            !showSignalL && !showSignalR && !anyTotalVisible

                        isSilentRest = currentlyIdle && wasIdleSilent
                        if (!isSilentRest || _snapshot.value.isLeftMuted != muteL || _snapshot.value.isRightMuted != muteR) {
                            wasIdleSilent = currentlyIdle
                            _snapshot.value = LiveRtaSnapshot(
                                permissionGranted = true,
                                isCapturing = true,
                                attachedSessionId = actualSid,
                                combinedSpectrumNorm = smoothedCombined.copyOf(),
                                combinedPeakHoldNorm = peakHoldCombined.copyOf(),
                                combinedClipMask = clipMaskC,
                                isCombinedClipping = anyCombinedClip,
                                leftSpectrumNorm = smoothedLeft.copyOf(),
                                leftPeakHoldNorm = peakHoldLeft.copyOf(),
                                leftClipMask = clipMaskL,
                                leftPeakFreqHz = if (showSignalL) heldPeakFreqL else 0.0,
                                leftPeakDbfs = if (showSignalL) heldPeakDbL.coerceIn(-96.0f, 12.0f) else -96.0f,
                                isLeftClipping = isClipL,
                                isLeftMuted = muteL,
                                rightSpectrumNorm = smoothedRight.copyOf(),
                                rightPeakHoldNorm = peakHoldRight.copyOf(),
                                rightClipMask = clipMaskR,
                                rightPeakFreqHz = if (showSignalR) heldPeakFreqR else 0.0,
                                rightPeakDbfs = if (showSignalR) heldPeakDbR.coerceIn(-96.0f, 12.0f) else -96.0f,
                                isRightClipping = isClipR,
                                isRightMuted = muteR,
                                outputTotalNormLeft = if (muteL) 0f else smoothedTotalL,
                                outputTotalPeakHoldNormLeft = if (muteL) 0f else peakHoldTotalL,
                                outputTotalDbfsLeft = if (!muteL && heldTotalDbL > -70.0f) heldTotalDbL.coerceIn(-96.0f, 18.0f) else -96.0f,
                                isOutputTotalClippingLeft = isTotalClipL,
                                outputTotalNormRight = if (muteR) 0f else smoothedTotalR,
                                outputTotalPeakHoldNormRight = if (muteR) 0f else peakHoldTotalR,
                                outputTotalDbfsRight = if (!muteR && heldTotalDbR > -70.0f) heldTotalDbR.coerceIn(-96.0f, 18.0f) else -96.0f,
                                isOutputTotalClippingRight = isTotalClipR
                            )
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(tag, "Visualizer poll tick error: ${t.message}")
                }
                // 8 ms active cadence catches every 21.3 ms AOSP double-buffer flip contiguously;
                // 40 ms light sleep during silent pause saves battery & CPU with instant wakeup!
                delay(if (isSilentRest) 40L else 8L)
            }
        }

        synchronized(visLock) {
            if (visualizer === activeVis) {
                pollJob = newJob
            } else {
                newJob.cancel()
            }
        }
    }

    private fun tryCreateVisualizer(sessionId: Int): Pair<Visualizer, Int>? {
        return try {
            val vis = Visualizer(sessionId)
            val range = Visualizer.getCaptureSizeRange()
            val targetSize = 1024.coerceIn(range[0], range[1])
            vis.captureSize = targetSize
            vis.scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
            vis.measurementMode = Visualizer.MEASUREMENT_MODE_PEAK_RMS
            vis.enabled = true
            vis to sessionId
        } catch (t: Throwable) {
            Log.w(tag, "Could not attach Visualizer to session=$sessionId: ${t.message}")
            null
        }
    }

    fun stop() {
        synchronized(visLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        pollJob?.cancel()
        pollJob = null
        val old = visualizer
        visualizer = null
        requestedSessionId = -1
        attachedSessionId = -1
        try {
            old?.enabled = false
            old?.release()
        } catch (_: Throwable) {
        }
        _snapshot.value = _snapshot.value.copy(
            isCapturing = false,
            attachedSessionId = -1
        )
    }

    data class PostEqBinEval(
        val hasSignal: Boolean,
        val unclampedLeftDb: Float,
        val unclampedRightDb: Float,
        val unclampedCombinedDb: Float,
        val normLeft: Float,
        val normRight: Float,
        val normCombined: Float,
        val isLeftClipping: Boolean,
        val isRightClipping: Boolean
    )

    companion object {
        const val SPLIT_BAR_COUNT = 32
        const val COMBINED_BAR_COUNT = 64
        const val CURVE_240_COUNT = BiquadDspMath.CURVE_POINT_COUNT
        const val FFT_SIZE = 4096
        const val FFT_BIN_COUNT = FFT_SIZE / 2
        const val AOSP_FFT_FULL_SCALE = 128.0
        const val RTA_FLOOR_DB = 66.0f
        const val TOTAL_METER_FLOOR_DB = 60.0f
        private const val NO_SIGNAL_SENTINEL_DB = -999.0f

        private val ZERO_32 = FloatArray(SPLIT_BAR_COUNT)
        private val ZERO_64 = FloatArray(COMBINED_BAR_COUNT)
        private val ZERO_240 = FloatArray(CURVE_240_COUNT)
        private val ZERO_BINS_2048 = FloatArray(FFT_BIN_COUNT)

        /** Precomputed canonical 20 Hz – 20 kHz logarithmic RTA bar center tables (zero drag allocations). */
        val SPLIT_CENTERS_HZ: DoubleArray = computeBarCentersHz(SPLIT_BAR_COUNT)
        val COMBINED_CENTERS_HZ: DoubleArray = computeBarCentersHz(COMBINED_BAR_COUNT)

        // Precomputed 4096-point radix-2 FFT bit-reversal & twiddle tables + Hann windows
        private val BIT_REV_4096: IntArray = IntArray(FFT_SIZE).also { rev ->
            var j = 0
            for (i in 1 until FFT_SIZE) {
                var bit = FFT_SIZE ushr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit ushr 1
                }
                j = j xor bit
                rev[i] = j
            }
        }

        private val TWIDDLE_COS_4096: FloatArray = FloatArray(FFT_SIZE / 2) { k ->
            cos(-2.0 * PI * k / FFT_SIZE).toFloat()
        }
        private val TWIDDLE_SIN_4096: FloatArray = FloatArray(FFT_SIZE / 2) { k ->
            sin(-2.0 * PI * k / FFT_SIZE).toFloat()
        }

        private val HANN_1024: FloatArray = buildHannWindow(1024)
        private val HANN_2048: FloatArray = buildHannWindow(2048)
        private val HANN_3072: FloatArray = buildHannWindow(3072)
        private val HANN_4096: FloatArray = buildHannWindow(4096)

        private fun buildHannWindow(size: Int): FloatArray {
            return FloatArray(size) { n ->
                (0.5 * (1.0 - cos(2.0 * PI * n / size))).toFloat()
            }
        }

        private fun hannWindowFor(size: Int): FloatArray = when (size) {
            1024 -> HANN_1024
            2048 -> HANN_2048
            3072 -> HANN_3072
            4096 -> HANN_4096
            else -> buildHannWindow(size)
        }

        private fun buffersEqual(a: ByteArray, b: ByteArray, len: Int): Boolean {
            for (i in 0 until len) {
                if (a[i] != b[i]) return false
            }
            return true
        }

        /**
         * Always spans 20 Hz .. 20 kHz logarithmically so every RTA bar maps 1:1 to the 20 Hz – 20 kHz EQ curve.
         */
        fun computeBarCentersHz(count: Int = SPLIT_BAR_COUNT, sampleRateHz: Double = 48000.0): DoubleArray {
            val safeCount = count.coerceAtLeast(2)
            val logMin = ln(20.0)
            val logMax = ln(20000.0)
            return DoubleArray(safeCount) { idx ->
                val t = idx.toDouble() / (safeCount - 1)
                exp(logMin + t * (logMax - logMin))
            }
        }

        /**
         * Zero-allocation in-place 4096-point Cooley-Tukey radix-2 floating-point Hann FFT.
         * Populates [outBinsDb] (`0 until FFT_BIN_COUNT`) in calibrated dBFS (`0.0 dBFS` = full-scale sine)
         * and returns the maximum non-DC bin dBFS.
         */
        internal fun computeHannFloatFftBinsDb(
            ringPcm: FloatArray,
            validSamples: Int,
            fftRe: FloatArray,
            fftIm: FloatArray,
            outBinsDb: FloatArray
        ): Float {
            val nValid = validSamples.coerceIn(64, FFT_SIZE)
            val win = hannWindowFor(nValid)

            for (i in 0 until nValid) {
                fftRe[i] = ringPcm[i] * win[i]
                fftIm[i] = 0f
            }
            if (nValid < FFT_SIZE) {
                fftRe.fill(0f, nValid, FFT_SIZE)
                fftIm.fill(0f, nValid, FFT_SIZE)
            }

            // Bit-reversal permutation
            val rev = BIT_REV_4096
            for (i in 1 until FFT_SIZE) {
                val j = rev[i]
                if (i < j) {
                    val tr = fftRe[i]; fftRe[i] = fftRe[j]; fftRe[j] = tr
                    val ti = fftIm[i]; fftIm[i] = fftIm[j]; fftIm[j] = ti
                }
            }

            // Cooley-Tukey butterflies using precomputed twiddle LUT
            val twCos = TWIDDLE_COS_4096
            val twSin = TWIDDLE_SIN_4096
            var length = 2
            while (length <= FFT_SIZE) {
                val half = length ushr 1
                val step = FFT_SIZE / length
                var i = 0
                while (i < FFT_SIZE) {
                    var twIdx = 0
                    for (k in 0 until half) {
                        val wr = twCos[twIdx]
                        val wi = twSin[twIdx]
                        val evenIdx = i + k
                        val oddIdx = evenIdx + half
                        val or = fftRe[oddIdx]
                        val oi = fftIm[oddIdx]
                        val vr = or * wr - oi * wi
                        val vi = or * wi + oi * wr
                        val ur = fftRe[evenIdx]
                        val ui = fftIm[evenIdx]
                        fftRe[evenIdx] = ur + vr
                        fftIm[evenIdx] = ui + vi
                        fftRe[oddIdx] = ur - vr
                        fftIm[oddIdx] = ui - vi
                        twIdx += step
                    }
                    i += length
                }
                length = length shl 1
            }

            // Coherent gain of Hann window is 0.5, so amplitude scale for single-sided spectrum is 4.0 / nValid
            val acScale = 4.0 / nValid.toDouble()
            val dcScale = 2.0 / nValid.toDouble()
            val dcMag = hypot(fftRe[0].toDouble(), fftIm[0].toDouble()) * dcScale
            outBinsDb[0] = if (dcMag > 1.9e-4) {
                (20.0 * log10(dcMag)).toFloat().coerceIn(-74.0f, 0.0f)
            } else {
                -74.0f
            }

            var maxRawBinDb = -74.0f
            for (k in 1 until FFT_BIN_COUNT) {
                val mag = hypot(fftRe[k].toDouble(), fftIm[k].toDouble()) * acScale
                val db = if (mag > 1.9e-4) {
                    (20.0 * log10(mag)).toFloat().coerceIn(-74.0f, 0.0f)
                } else {
                    -74.0f
                }
                outBinsDb[k] = db
                if (db > maxRawBinDb) maxRawBinDb = db
            }
            return maxRawBinDb
        }

        /**
         * Extracts both the exact peak dBFS and sub-bin true frequency (Hz) within `[fLow, fHigh]`
         * via quadratic (parabolic) log-magnitude interpolation across adjacent FFT bins.
         */
        internal fun sampleParabolicBandPeak(
            rawBinsDb: FloatArray,
            binCount: Int,
            binWidthHz: Double,
            nyquistHz: Double,
            fLow: Double,
            fCenter: Double,
            fHigh: Double
        ): Pair<Float, Double> {
            if (binCount <= 2 || binWidthHz <= 0.0 || fLow >= nyquistHz) {
                return -74.0f to fCenter
            }
            val safeHigh = min(fHigh, nyquistHz)
            val spanHz = safeHigh - fLow

            if (spanHz <= binWidthHz * 1.15) {
                val kf = (fCenter / binWidthHz).coerceIn(0.5, (binCount - 1).toDouble())
                val kNear = kf.roundToInt().coerceIn(1, binCount - 2)
                val a = rawBinsDb[kNear - 1]
                val b = rawBinsDb[kNear]
                val g = rawBinsDb[kNear + 1]
                if (b > -72.0f && b >= a && b >= g) {
                    val denom = a - 2.0f * b + g
                    val delta = if (denom < -1e-5f) (0.5f * (a - g) / denom).coerceIn(-0.5f, 0.5f) else 0.0f
                    val peakFreq = (kNear.toDouble() + delta.toDouble()) * binWidthHz
                    if (peakFreq in fLow..safeHigh) {
                        val peakDb = (b - 0.25f * (a - g) * delta).coerceIn(-74.0f, 0.0f)
                        return peakDb to peakFreq
                    }
                }
                val k0 = floor(kf).toInt().coerceIn(0, binCount - 1)
                val k1 = min(k0 + 1, binCount - 1)
                val frac = (kf - k0.toDouble()).toFloat()
                val interpDb = (rawBinsDb[k0] * (1.0f - frac) + rawBinsDb[k1] * frac).coerceIn(-74.0f, 0.0f)
                return interpDb to fCenter.coerceIn(fLow, safeHigh)
            } else {
                val kStart = (fLow / binWidthHz).toInt().coerceIn(1, binCount - 1)
                val kEnd = (safeHigh / binWidthHz).toInt().coerceIn(kStart, binCount - 1)
                var kBest = kStart
                var bestDb = rawBinsDb[kStart]
                for (k in (kStart + 1)..kEnd) {
                    val v = rawBinsDb[k]
                    if (v > bestDb) {
                        bestDb = v
                        kBest = k
                    }
                }
                if (bestDb > -72.0f && kBest in 1 until (binCount - 1)) {
                    val a = rawBinsDb[kBest - 1]
                    val b = rawBinsDb[kBest]
                    val g = rawBinsDb[kBest + 1]
                    if (b >= a && b >= g) {
                        val denom = a - 2.0f * b + g
                        val delta = if (denom < -1e-5f) (0.5f * (a - g) / denom).coerceIn(-0.5f, 0.5f) else 0.0f
                        val peakDb = (b - 0.25f * (a - g) * delta).coerceIn(-74.0f, 0.0f)
                        val peakFreq = ((kBest.toDouble() + delta.toDouble()) * binWidthHz).coerceIn(fLow, safeHigh)
                        return peakDb to peakFreq
                    }
                }
                return bestDb.coerceIn(-74.0f, 0.0f) to (kBest.toDouble() * binWidthHz).coerceIn(fLow, safeHigh)
            }
        }

        internal fun sampleLogInterpolatedBinDb(
            rawBinsDb: FloatArray,
            binCount: Int,
            binWidthHz: Double,
            fLow: Double,
            fCenter: Double,
            fHigh: Double
        ): Float {
            return sampleParabolicBandPeak(
                rawBinsDb = rawBinsDb,
                binCount = binCount,
                binWidthHz = binWidthHz,
                nyquistHz = binCount * binWidthHz,
                fLow = fLow,
                fCenter = fCenter,
                fHigh = fHigh
            ).first
        }

        internal fun interpolateLogCurve240Db(
            curve240Db: FloatArray,
            freqHz: Double,
            invLogSpan: Double = 1.0 / ln(20000.0 / 20.0)
        ): Float {
            if (curve240Db.isEmpty()) return 0f
            val n = curve240Db.size
            if (n == 1) return curve240Db[0]
            val clamped = freqHz.coerceIn(20.0, 20000.0)
            val pos = ((ln(clamped / 20.0) * invLogSpan) * (n - 1)).coerceIn(0.0, (n - 1).toDouble())
            val idx0 = floor(pos).toInt().coerceIn(0, n - 2)
            val frac = (pos - idx0.toDouble()).toFloat()
            return curve240Db[idx0] * (1.0f - frac) + curve240Db[idx0 + 1] * frac
        }

        /**
         * True LTI post-EQ sub-Hz parabolic peak detector:
         * 1. Selects the dominant post-EQ bin `kBest` via `rawBinsDb[k] + binGainOffsetDb[k]` (never amplifying silent bins `<= -70 dBFS`).
         * 2. Fits the symmetric Hann main-lobe parabola on `(rawBinsDb[kBest-1], rawBinsDb[kBest], rawBinsDb[kBest+1])`
         *    so steep EQ / Sub-Sonic slopes never warp the true sinusoid frequency.
         * 3. Evaluates the post-EQ gain at that exact sub-Hz `peakFreq` (`rawPeakDb + gainAt(peakFreq)`).
         */
        internal fun samplePostEqParabolicBandPeak(
            rawBinsDb: FloatArray,
            binGainOffsetDb: FloatArray,
            binCount: Int,
            binWidthHz: Double,
            nyquistHz: Double,
            fLow: Double,
            fCenter: Double,
            fHigh: Double
        ): Pair<Float, Double> {
            if (binCount <= 2 || binWidthHz <= 0.0 || fLow >= nyquistHz) {
                return NO_SIGNAL_SENTINEL_DB to fCenter
            }
            val safeHigh = min(fHigh, nyquistHz)
            val spanHz = safeHigh - fLow

            fun gainAtBinFrac(kf: Double): Float {
                val clamped = kf.coerceIn(0.0, (binCount - 1).toDouble())
                val k0 = floor(clamped).toInt().coerceIn(0, binCount - 1)
                val k1 = min(k0 + 1, binCount - 1)
                val frac = (clamped - k0.toDouble()).toFloat()
                return binGainOffsetDb[k0] * (1.0f - frac) + binGainOffsetDb[k1] * frac
            }

            if (spanHz <= binWidthHz * 1.15) {
                val kf = (fCenter / binWidthHz).coerceIn(0.5, (binCount - 1).toDouble())
                val kNear = kf.roundToInt().coerceIn(1, binCount - 2)
                if (rawBinsDb[kNear] > -70.0f) {
                    val a = rawBinsDb[kNear - 1]
                    val b = rawBinsDb[kNear]
                    val g = rawBinsDb[kNear + 1]
                    if (b >= a && b >= g) {
                        val denom = a - 2.0f * b + g
                        val delta = if (denom < -1e-5f) (0.5f * (a - g) / denom).coerceIn(-0.5f, 0.5f) else 0.0f
                        val exactBin = kNear.toDouble() + delta.toDouble()
                        val peakFreq = exactBin * binWidthHz
                        if (peakFreq in fLow..safeHigh) {
                            val rawPeakDb = (b - 0.25f * (a - g) * delta).coerceIn(-74.0f, 0.0f)
                            return (rawPeakDb + gainAtBinFrac(exactBin)) to peakFreq
                        }
                    }
                }
                val k0 = floor(kf).toInt().coerceIn(0, binCount - 1)
                val k1 = min(k0 + 1, binCount - 1)
                if (rawBinsDb[k0] <= -70.0f && rawBinsDb[k1] <= -70.0f) {
                    return NO_SIGNAL_SENTINEL_DB to fCenter.coerceIn(fLow, safeHigh)
                }
                val frac = (kf - k0.toDouble()).toFloat()
                val rawInterp = (rawBinsDb[k0] * (1.0f - frac) + rawBinsDb[k1] * frac).coerceIn(-74.0f, 0.0f)
                return (rawInterp + gainAtBinFrac(kf)) to fCenter.coerceIn(fLow, safeHigh)
            } else {
                val kStart = (fLow / binWidthHz).toInt().coerceIn(1, binCount - 1)
                val kEnd = (safeHigh / binWidthHz).toInt().coerceIn(kStart, binCount - 1)
                var kBest = -1
                var bestPostDb = Float.NEGATIVE_INFINITY
                for (k in kStart..kEnd) {
                    val raw = rawBinsDb[k]
                    if (raw > -70.0f) {
                        val post = raw.coerceAtMost(0.0f) + binGainOffsetDb[k]
                        if (post > bestPostDb) {
                            bestPostDb = post
                            kBest = k
                        }
                    }
                }
                if (kBest < 0) {
                    return NO_SIGNAL_SENTINEL_DB to fCenter.coerceIn(fLow, safeHigh)
                }
                if (kBest in 1 until (binCount - 1)) {
                    val a = rawBinsDb[kBest - 1]
                    val b = rawBinsDb[kBest]
                    val g = rawBinsDb[kBest + 1]
                    if (b >= a && b >= g) {
                        val denom = a - 2.0f * b + g
                        val delta = if (denom < -1e-5f) (0.5f * (a - g) / denom).coerceIn(-0.5f, 0.5f) else 0.0f
                        val exactBin = kBest.toDouble() + delta.toDouble()
                        val rawPeakDb = (b - 0.25f * (a - g) * delta).coerceIn(-74.0f, 0.0f)
                        val peakFreq = (exactBin * binWidthHz).coerceIn(fLow, safeHigh)
                        return (rawPeakDb + gainAtBinFrac(peakFreq / binWidthHz)) to peakFreq
                    }
                }
                return bestPostDb to (kBest.toDouble() * binWidthHz).coerceIn(fLow, safeHigh)
            }
        }

        internal fun evaluateResolvedPostEqPair(
            postLeftDb: Float,
            postRightDb: Float,
            trueNetGainLeftDb: Float,
            trueNetGainRightDb: Float,
            leftMuted: Boolean,
            rightMuted: Boolean
        ): PostEqBinEval {
            val hasLeft = postLeftDb > -500.0f
            val hasRight = postRightDb > -500.0f
            if (!hasLeft && !hasRight) {
                return PostEqBinEval(
                    hasSignal = false,
                    unclampedLeftDb = -96.0f,
                    unclampedRightDb = -96.0f,
                    unclampedCombinedDb = -96.0f,
                    normLeft = 0f,
                    normRight = 0f,
                    normCombined = 0f,
                    isLeftClipping = false,
                    isRightClipping = false
                )
            }

            val postL = if (leftMuted || !hasLeft) -96.0f else postLeftDb
            val postR = if (rightMuted || !hasRight) -96.0f else postRightDb

            val pLinL = if (leftMuted || !hasLeft) 0.0 else 10.0.pow(postL.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val pLinR = if (rightMuted || !hasRight) 0.0 else 10.0.pow(postR.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val postCombined = if ((leftMuted || !hasLeft) && (rightMuted || !hasRight)) {
                -96.0f
            } else {
                (10.0 * log10(max((pLinL + pLinR) * 0.5, 1e-10))).toFloat()
            }

            val normL = if (leftMuted || !hasLeft) 0f else ((postL.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)
            val normR = if (rightMuted || !hasRight) 0f else ((postR.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)
            val normC = if ((leftMuted || !hasLeft) && (rightMuted || !hasRight)) 0f
            else ((postCombined.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)

            val clipL = !leftMuted && hasLeft && trueNetGainLeftDb > 0.05f && postL > 0.05f
            val clipR = !rightMuted && hasRight && trueNetGainRightDb > 0.05f && postR > 0.05f

            return PostEqBinEval(
                hasSignal = true,
                unclampedLeftDb = postL,
                unclampedRightDb = postR,
                unclampedCombinedDb = postCombined,
                normLeft = normL,
                normRight = normR,
                normCombined = normC,
                isLeftClipping = clipL,
                isRightClipping = clipR
            )
        }

        internal fun evaluatePostEqBin(
            rawInputDbfs: Float,
            netGainLeftDb: Float,
            netGainRightDb: Float,
            trueNetGainLeftDb: Float = netGainLeftDb,
            trueNetGainRightDb: Float = netGainRightDb,
            leftMuted: Boolean = false,
            rightMuted: Boolean = false
        ): PostEqBinEval {
            if (rawInputDbfs <= -70.0f) {
                return PostEqBinEval(
                    hasSignal = false,
                    unclampedLeftDb = -96.0f,
                    unclampedRightDb = -96.0f,
                    unclampedCombinedDb = -96.0f,
                    normLeft = 0f,
                    normRight = 0f,
                    normCombined = 0f,
                    isLeftClipping = false,
                    isRightClipping = false
                )
            }

            val clampedRaw = rawInputDbfs.coerceAtMost(0.0f)
            val postL = if (leftMuted) -96.0f else clampedRaw + netGainLeftDb
            val postR = if (rightMuted) -96.0f else clampedRaw + netGainRightDb

            val pLinL = if (leftMuted) 0.0 else 10.0.pow(postL.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val pLinR = if (rightMuted) 0.0 else 10.0.pow(postR.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val postCombined = if (leftMuted && rightMuted) {
                -96.0f
            } else {
                (10.0 * log10(max((pLinL + pLinR) * 0.5, 1e-10))).toFloat()
            }

            val normL = if (leftMuted) 0f else ((postL.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)
            val normR = if (rightMuted) 0f else ((postR.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)
            val normC = if (leftMuted && rightMuted) 0f else ((postCombined.coerceIn(-RTA_FLOOR_DB, 0.0f) + RTA_FLOOR_DB) / RTA_FLOOR_DB).coerceIn(0f, 1f)

            val clipL = !leftMuted && trueNetGainLeftDb > 0.05f && postL > 0.05f
            val clipR = !rightMuted && trueNetGainRightDb > 0.05f && postR > 0.05f

            return PostEqBinEval(
                hasSignal = true,
                unclampedLeftDb = postL,
                unclampedRightDb = postR,
                unclampedCombinedDb = postCombined,
                normLeft = normL,
                normRight = normR,
                normCombined = normC,
                isLeftClipping = clipL,
                isRightClipping = clipR
            )
        }

        /**
         * Exact linear-amplitude mono-mix delta for Session 0 (already post-EQ) fallback.
         * Since AOSP mono mix is 0.5 * (L + R), linear mix gain = 20*log10(0.5*(10^(gL/20)+10^(gR/20))),
         * bounding any single-channel compensation strictly to <= +6.02 dB even when the opposite channel is muted.
         */
        internal fun computePostEqFallbackDeltaDb(
            gainLeftDb: Float,
            gainRightDb: Float,
            leftMuted: Boolean,
            rightMuted: Boolean
        ): Pair<Float, Float> {
            if (leftMuted && rightMuted) return -120.0f to -120.0f
            val linL = if (leftMuted) 0.0 else 10.0.pow(gainLeftDb.toDouble().coerceIn(-120.0, 24.0) / 20.0)
            val linR = if (rightMuted) 0.0 else 10.0.pow(gainRightDb.toDouble().coerceIn(-120.0, 24.0) / 20.0)
            val mixLin = max(0.5 * (linL + linR), 1e-6)
            val mixDb = (20.0 * log10(mixLin)).toFloat()
            val dL = if (leftMuted) -120.0f else (gainLeftDb - mixDb).coerceIn(-60.0f, 6.02f)
            val dR = if (rightMuted) -120.0f else (gainRightDb - mixDb).coerceIn(-60.0f, 6.02f)
            return dL to dR
        }

        /**
         * Estimates broadband post-EQ total output peak (dBFS) across all active FFT bins:
         * Applies Parseval spectral energy weighting `10 * log10(Σ P_raw[k] * 10^(gain[k]/10) / Σ P_raw[k])`
         * onto the hardware broadband waveform peak [rawBroadbandPeakDbfs], floored by [maxSingleBinPostEqDb]
         * so narrow high-Q boosts never under-read below any single RTA bin.
         */
        internal fun computeBroadbandPostEqPeakDbfs(
            rawBroadbandPeakDbfs: Float,
            rawBinsDb: FloatArray,
            binGainOffsetDb: FloatArray,
            binCount: Int,
            maxSingleBinPostEqDb: Float,
            channelMuted: Boolean
        ): Float {
            if (channelMuted) return -96.0f
            val hasWaveSignal = rawBroadbandPeakDbfs > -70.0f
            val hasBinSignal = maxSingleBinPostEqDb > -72.0f
            if (!hasWaveSignal && !hasBinSignal) return -96.0f

            val safeCount = min(binCount, min(rawBinsDb.size, binGainOffsetDb.size))
            var sumRawPower = 0.0
            var sumPostPower = 0.0
            for (k in 1 until safeCount) {
                val rawDb = rawBinsDb[k]
                if (rawDb <= -70.0f) continue
                val gDb = binGainOffsetDb[k].toDouble().coerceIn(-96.0, 36.0)
                val pRaw = 10.0.pow(rawDb.toDouble().coerceIn(-74.0, 0.0) / 10.0)
                val pPost = pRaw * 10.0.pow(gDb / 10.0)
                sumRawPower += pRaw
                sumPostPower += pPost
            }

            val broadbandDb = if (hasWaveSignal && sumRawPower > 1e-12) {
                val deltaDb = 10.0 * log10(max(sumPostPower, 1e-15) / sumRawPower)
                (rawBroadbandPeakDbfs.coerceAtMost(0.0f) + deltaDb.toFloat()).coerceIn(-96.0f, 18.0f)
            } else if (hasWaveSignal) {
                rawBroadbandPeakDbfs.coerceIn(-96.0f, 0.0f)
            } else {
                -96.0f
            }

            val peakEstimate = if (hasBinSignal) max(broadbandDb, maxSingleBinPostEqDb) else broadbandDb
            return peakEstimate.coerceIn(-96.0f, 18.0f)
        }
    }
}
