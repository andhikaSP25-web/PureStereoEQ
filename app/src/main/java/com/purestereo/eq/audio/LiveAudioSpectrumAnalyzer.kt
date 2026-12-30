package com.purestereo.eq.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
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
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
    val isRightMuted: Boolean = false
)

/**
 * Thread-safe, 60 FPS Calibrated Post-EQ Real-Time Audio Spectrum Analyzer:
 * - Combined 64-bar L+R spectrum inside the wide frequency curve box
 * - Separate 32-bar RTA L and RTA R cards
 *
 * Uses exact AOSP Visualizer 0 dBFS sine reference (128.0), hardware MeasurementPeakRms ceiling
 * calibration, fractional sub-bass interpolation, and per-channel Vol L / Vol R mute tracking.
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
        rightMuted: Boolean = false
    ) {
        leftChannelMuted = masterEnabled && leftMuted
        rightChannelMuted = masterEnabled && rightMuted

        if (!masterEnabled) {
            netGainLeft32Db = FloatArray(SPLIT_BAR_COUNT)
            netGainRight32Db = FloatArray(SPLIT_BAR_COUNT)
            netGainLeft64Db = FloatArray(COMBINED_BAR_COUNT)
            netGainRight64Db = FloatArray(COMBINED_BAR_COUNT)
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
            if (visualizer != null && requestedSessionId == sessionId && pollJob?.isActive == true) {
                return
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
        }

        // Visualizer(0) taps the final AudioFlinger output mix (post-EQ for both Global Session 0 & per-app sessions)
        val alreadyPostEqFallback = (actualSid == 0)

        val fftBytes = ByteArray(captureSize)
        val peakRms = Visualizer.MeasurementPeakRms()
        val centers32Hz = computeBarCentersHz(SPLIT_BAR_COUNT, sampleRateHz)
        val centers64Hz = computeBarCentersHz(COMBINED_BAR_COUNT, sampleRateHz)
        val rawLinearBinsDb = FloatArray((captureSize / 2).coerceAtLeast(1))

        _snapshot.value = _snapshot.value.copy(
            permissionGranted = true,
            isCapturing = true,
            attachedSessionId = actualSid
        )

        val newJob = scope.launch {
            while (isActive) {
                try {
                    if (pendingPeakReset.getAndSet(false)) {
                        peakHoldCombined.fill(0f)
                        peakHoldLeft.fill(0f)
                        peakHoldRight.fill(0f)
                    }

                    var fftStatus = Visualizer.ERROR
                    var measStatus = Visualizer.ERROR
                    var alive = false

                    synchronized(visLock) {
                        val v = visualizer
                        if (v === activeVis) {
                            alive = true
                            fftStatus = v.getFft(fftBytes)
                            measStatus = v.getMeasurementPeakRms(peakRms)
                        }
                    }
                    if (!alive) break

                    val hasHwPeak = measStatus == Visualizer.SUCCESS && peakRms.mPeak > -9500
                    val hwPeakDbfs = if (hasHwPeak) {
                        (peakRms.mPeak / 100.0f).coerceIn(-96.0f, 0.0f)
                    } else {
                        -96.0f
                    }

                    val curGainL32 = netGainLeft32Db
                    val curGainR32 = netGainRight32Db
                    val curGainL64 = netGainLeft64Db
                    val curGainR64 = netGainRight64Db
                    val muteL = leftChannelMuted
                    val muteR = rightChannelMuted

                    val clipMaskL = BooleanArray(SPLIT_BAR_COUNT)
                    val clipMaskR = BooleanArray(SPLIT_BAR_COUNT)
                    val clipMaskC = BooleanArray(COMBINED_BAR_COUNT)

                    var domFreqL = 0.0
                    var maxUnclampedL = -96.0f
                    var anySignalL = false

                    var domFreqR = 0.0
                    var maxUnclampedR = -96.0f
                    var anySignalR = false

                    var anyCombinedClip = false

                    if (fftStatus == Visualizer.SUCCESS && captureSize >= 64) {
                        val binCount = captureSize / 2
                        val binWidthHz = sampleRateHz / captureSize.toDouble()

                        // Exact AOSP Visualizer full-scale reference (0 dBFS sine = 128.0)
                        var maxRawBinDb = -74.0f
                        val dcMag = abs(fftBytes[0].toDouble()) * 0.65
                        rawLinearBinsDb[0] = if (dcMag > 0.4) {
                            (20.0 * log10(dcMag / AOSP_FFT_FULL_SCALE)).toFloat().coerceIn(-74.0f, 0.0f)
                        } else {
                            -74.0f
                        }

                        for (k in 1 until binCount) {
                            val re = fftBytes[2 * k].toDouble()
                            val im = if (2 * k + 1 < captureSize) fftBytes[2 * k + 1].toDouble() else 0.0
                            val mag = hypot(re, im)
                            val db = if (mag > 0.35) {
                                (20.0 * log10(mag / AOSP_FFT_FULL_SCALE)).toFloat().coerceIn(-74.0f, 0.0f)
                            } else {
                                -74.0f
                            }
                            rawLinearBinsDb[k] = db
                            if (db > maxRawBinDb) maxRawBinDb = db
                        }

                        // Calibrate raw FFT ceiling so no bin exceeds actual hardware time-domain peak (<= 0.0 dBFS)
                        val calOffsetDb = if (hasHwPeak && maxRawBinDb > -70.0f && maxRawBinDb > hwPeakDbfs) {
                            hwPeakDbfs - maxRawBinDb
                        } else {
                            0.0f
                        }
                        if (calOffsetDb != 0.0f) {
                            for (k in 0 until binCount) {
                                if (rawLinearBinsDb[k] > -73.5f) {
                                    rawLinearBinsDb[k] = (rawLinearBinsDb[k] + calOffsetDb).coerceIn(-74.0f, 0.0f)
                                }
                            }
                        }

                        for (b in 0 until SPLIT_BAR_COUNT) {
                            val fCenter = centers32Hz[b]
                            val fLow = if (b == 0) 20.0 else sqrt(centers32Hz[b - 1] * fCenter)
                            val fHigh = if (b == SPLIT_BAR_COUNT - 1) fCenter * 1.12 else sqrt(fCenter * centers32Hz[b + 1])

                            val rawDb = sampleLogInterpolatedBinDb(rawLinearBinsDb, binCount, binWidthHz, fLow, fCenter, fHigh)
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

                            val eval = evaluatePostEqBin(
                                rawInputDbfs = rawDb,
                                netGainLeftDb = effGainL,
                                netGainRightDb = effGainR,
                                trueNetGainLeftDb = curGainL32[b],
                                trueNetGainRightDb = curGainR32[b],
                                leftMuted = muteL,
                                rightMuted = muteR,
                                isAlreadyPostEq = alreadyPostEqFallback
                            )

                            if (eval.hasSignal) {
                                if (!muteL && eval.unclampedLeftDb > -72.0f) {
                                    anySignalL = true
                                    if (eval.unclampedLeftDb > maxUnclampedL) {
                                        maxUnclampedL = eval.unclampedLeftDb
                                        domFreqL = fCenter
                                    }
                                }
                                if (!muteR && eval.unclampedRightDb > -72.0f) {
                                    anySignalR = true
                                    if (eval.unclampedRightDb > maxUnclampedR) {
                                        maxUnclampedR = eval.unclampedRightDb
                                        domFreqR = fCenter
                                    }
                                }
                            }

                            clipMaskL[b] = eval.isLeftClipping
                            clipMaskR[b] = eval.isRightClipping

                            // Silky 60 FPS exponential ballistics
                            val prevL = smoothedLeft[b]
                            smoothedLeft[b] = if (eval.normLeft >= prevL) prevL + (eval.normLeft - prevL) * 0.45f else max(0f, prevL - 0.022f)
                            val prevHoldL = peakHoldLeft[b]
                            peakHoldLeft[b] = if (smoothedLeft[b] >= prevHoldL) smoothedLeft[b] else max(smoothedLeft[b], prevHoldL - 0.006f)

                            val prevR = smoothedRight[b]
                            smoothedRight[b] = if (eval.normRight >= prevR) prevR + (eval.normRight - prevR) * 0.45f else max(0f, prevR - 0.022f)
                            val prevHoldR = peakHoldRight[b]
                            peakHoldRight[b] = if (smoothedRight[b] >= prevHoldR) smoothedRight[b] else max(smoothedRight[b], prevHoldR - 0.006f)
                        }

                        for (i in 0 until COMBINED_BAR_COUNT) {
                            val fCenter = centers64Hz[i]
                            val fLow = if (i == 0) 20.0 else sqrt(centers64Hz[i - 1] * fCenter)
                            val fHigh = if (i == COMBINED_BAR_COUNT - 1) fCenter * 1.08 else sqrt(fCenter * centers64Hz[i + 1])

                            val rawDb = sampleLogInterpolatedBinDb(rawLinearBinsDb, binCount, binWidthHz, fLow, fCenter, fHigh)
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

                            val eval = evaluatePostEqBin(
                                rawInputDbfs = rawDb,
                                netGainLeftDb = effGainL,
                                netGainRightDb = effGainR,
                                trueNetGainLeftDb = curGainL64[i],
                                trueNetGainRightDb = curGainR64[i],
                                leftMuted = muteL,
                                rightMuted = muteR,
                                isAlreadyPostEq = alreadyPostEqFallback
                            )

                            val combinedClip = eval.isLeftClipping || eval.isRightClipping
                            clipMaskC[i] = combinedClip
                            if (combinedClip) anyCombinedClip = true

                            val prevC = smoothedCombined[i]
                            smoothedCombined[i] = if (eval.normCombined >= prevC) prevC + (eval.normCombined - prevC) * 0.45f else max(0f, prevC - 0.022f)
                            val prevHoldC = peakHoldCombined[i]
                            peakHoldCombined[i] = if (smoothedCombined[i] >= prevHoldC) smoothedCombined[i] else max(smoothedCombined[i], prevHoldC - 0.006f)
                        }
                    }

                    val isClipL = anySignalL && clipMaskL.any { it }
                    val isClipR = anySignalR && clipMaskR.any { it }
                    val dispPeakL = if (anySignalL) maxUnclampedL.coerceIn(-96.0f, 12.0f) else -96.0f
                    val dispPeakR = if (anySignalR) maxUnclampedR.coerceIn(-96.0f, 12.0f) else -96.0f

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
                        leftPeakFreqHz = if (anySignalL) domFreqL else 0.0,
                        leftPeakDbfs = dispPeakL,
                        isLeftClipping = isClipL,
                        isLeftMuted = muteL,
                        rightSpectrumNorm = smoothedRight.copyOf(),
                        rightPeakHoldNorm = peakHoldRight.copyOf(),
                        rightClipMask = clipMaskR,
                        rightPeakFreqHz = if (anySignalR) domFreqR else 0.0,
                        rightPeakDbfs = dispPeakR,
                        isRightClipping = isClipR,
                        isRightMuted = muteR
                    )
                } catch (t: Throwable) {
                    Log.w(tag, "Visualizer poll tick error: ${t.message}")
                }
                delay(16L) // Silky 60 FPS studio RTA refresh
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
        const val AOSP_FFT_FULL_SCALE = 128.0
        const val RTA_FLOOR_DB = 66.0f

        fun computeBarCentersHz(count: Int = SPLIT_BAR_COUNT, sampleRateHz: Double = 48000.0): DoubleArray {
            val safeCount = count.coerceAtLeast(2)
            val logMin = ln(20.0)
            val logMax = ln(min(20000.0, sampleRateHz * 0.49))
            return DoubleArray(safeCount) { idx ->
                val t = idx.toDouble() / (safeCount - 1)
                exp(logMin + t * (logMax - logMin))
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
            if (binCount <= 1 || binWidthHz <= 0.0) return -74.0f
            val spanHz = fHigh - fLow
            if (spanHz <= binWidthHz * 1.15) {
                val kf = (fCenter / binWidthHz).coerceIn(0.35, (binCount - 1).toDouble())
                val k0 = floor(kf).toInt().coerceIn(0, binCount - 1)
                val k1 = min(k0 + 1, binCount - 1)
                val frac = (kf - k0.toDouble()).toFloat()
                return rawBinsDb[k0] * (1.0f - frac) + rawBinsDb[k1] * frac
            } else {
                val kStart = (fLow / binWidthHz).toInt().coerceIn(1, binCount - 1)
                val kEnd = (fHigh / binWidthHz).toInt().coerceIn(kStart, binCount - 1)
                var best = -74.0f
                for (k in kStart..kEnd) {
                    if (rawBinsDb[k] > best) best = rawBinsDb[k]
                }
                return best
            }
        }

        internal fun evaluatePostEqBin(
            rawInputDbfs: Float,
            netGainLeftDb: Float,
            netGainRightDb: Float,
            trueNetGainLeftDb: Float = netGainLeftDb,
            trueNetGainRightDb: Float = netGainRightDb,
            leftMuted: Boolean = false,
            rightMuted: Boolean = false,
            isAlreadyPostEq: Boolean = false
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

            // Session 0 Visualizer captures audio already hard-clipped at 0.0 dBFS by Android's mixer;
            // flag clip ONLY when EQ itself has net positive gain (> +0.15 dB) AND signal hits the 0 dBFS ceiling.
            val clipL = if (isAlreadyPostEq) {
                !leftMuted && trueNetGainLeftDb > 0.15f && postL >= -0.45f
            } else {
                !leftMuted && trueNetGainLeftDb > 0.05f && postL > 0.05f
            }
            val clipR = if (isAlreadyPostEq) {
                !rightMuted && trueNetGainRightDb > 0.15f && postR >= -0.45f
            } else {
                !rightMuted && trueNetGainRightDb > 0.05f && postR > 0.05f
            }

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
    }
}
