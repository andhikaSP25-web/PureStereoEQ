package com.purestereo.eq.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.util.Log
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

data class LiveRtaSnapshot(
    val permissionGranted: Boolean = false,
    val isCapturing: Boolean = false,
    val attachedSessionId: Int = -1,
    /** 64 log-spaced Combined L+R post-EQ spectrum bins (for the wide overview graph), 0.0 (-60 dB) .. 1.0 (0 dB) */
    val combinedSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val combinedPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val combinedClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.COMBINED_BAR_COUNT),
    val isCombinedClipping: Boolean = false,
    /** 32 log-spaced Left post-EQ spectrum bins (RTA L), 0.0 (-60 dB) .. 1.0 (0 dB) */
    val leftSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val leftPeakFreqHz: Double = 0.0,
    val leftPeakDbfs: Float = -96.0f,
    val isLeftClipping: Boolean = false,
    /** 32 log-spaced Right post-EQ spectrum bins (RTA R), 0.0 (-60 dB) .. 1.0 (0 dB) */
    val rightSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightClipMask: BooleanArray = BooleanArray(LiveAudioSpectrumAnalyzer.SPLIT_BAR_COUNT),
    val rightPeakFreqHz: Double = 0.0,
    val rightPeakDbfs: Float = -96.0f,
    val isRightClipping: Boolean = false
)

/**
 * Thread-safe Post-EQ Real-Time Audio Spectrum Analyzer for:
 * 1. Combined L+R 64-bar spectrum inside the wide frequency curve box
 * 2. Separate side-by-side 32-bar RTA L and RTA R cards
 *
 * Serializes all native [Visualizer] calls (`getFft`, `getMeasurementPeakRms`, `release`) behind
 * [visLock] to prevent native crashes across session switches or fast lifecycle transitions.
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
        masterEnabled: Boolean
    ) {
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

        // If Visualizer fell back to Global Mix (0) while DynamicsProcessing runs on a per-app session (>0),
        // the tapped mix is already post-EQ so we avoid double-applying common Preamp attenuation.
        val alreadyPostEqFallback = (actualSid == 0 && sessionId > 0)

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

                        var maxRawBinDb = -72.0f
                        val dcMag = abs(fftBytes[0].toDouble()) * 0.65
                        rawLinearBinsDb[0] = if (dcMag > 0.5) {
                            (20.0 * log10(dcMag / 181.02)).toFloat().coerceIn(-72.0f, 0.0f)
                        } else {
                            -72.0f
                        }

                        for (k in 1 until binCount) {
                            val re = fftBytes[2 * k].toDouble()
                            val im = if (2 * k + 1 < captureSize) fftBytes[2 * k + 1].toDouble() else 0.0
                            val mag = hypot(re, im)
                            val db = if (mag > 0.4) {
                                (20.0 * log10(mag / 181.02)).toFloat().coerceIn(-72.0f, 0.0f)
                            } else {
                                -72.0f
                            }
                            rawLinearBinsDb[k] = db
                            if (db > maxRawBinDb) maxRawBinDb = db
                        }

                        val calOffsetDb = if (hasHwPeak && maxRawBinDb > -68.0f && maxRawBinDb > hwPeakDbfs) {
                            hwPeakDbfs - maxRawBinDb
                        } else {
                            0.0f
                        }
                        if (calOffsetDb != 0.0f) {
                            for (k in 0 until binCount) {
                                if (rawLinearBinsDb[k] > -71.5f) {
                                    rawLinearBinsDb[k] = (rawLinearBinsDb[k] + calOffsetDb).coerceIn(-72.0f, 0.0f)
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
                                val avg = (curGainL32[b] + curGainR32[b]) * 0.5f
                                effGainL = (curGainL32[b] - avg).coerceIn(-24f, 12f)
                                effGainR = (curGainR32[b] - avg).coerceIn(-24f, 12f)
                            } else {
                                effGainL = curGainL32[b]
                                effGainR = curGainR32[b]
                            }

                            val eval = evaluatePostEqBin(
                                rawInputDbfs = rawDb,
                                netGainLeftDb = effGainL,
                                netGainRightDb = effGainR,
                                trueNetGainLeftDb = curGainL32[b],
                                trueNetGainRightDb = curGainR32[b]
                            )

                            if (eval.hasSignal) {
                                anySignalL = true
                                anySignalR = true
                                if (eval.unclampedLeftDb > maxUnclampedL) {
                                    maxUnclampedL = eval.unclampedLeftDb
                                    domFreqL = fCenter
                                }
                                if (eval.unclampedRightDb > maxUnclampedR) {
                                    maxUnclampedR = eval.unclampedRightDb
                                    domFreqR = fCenter
                                }
                            }

                            clipMaskL[b] = eval.isLeftClipping
                            clipMaskR[b] = eval.isRightClipping

                            val prevL = smoothedLeft[b]
                            smoothedLeft[b] = if (eval.normLeft >= prevL) prevL + (eval.normLeft - prevL) * 0.62f else max(0f, prevL - 0.045f)
                            val prevHoldL = peakHoldLeft[b]
                            peakHoldLeft[b] = if (smoothedLeft[b] >= prevHoldL) smoothedLeft[b] else max(smoothedLeft[b], prevHoldL - 0.012f)

                            val prevR = smoothedRight[b]
                            smoothedRight[b] = if (eval.normRight >= prevR) prevR + (eval.normRight - prevR) * 0.62f else max(0f, prevR - 0.045f)
                            val prevHoldR = peakHoldRight[b]
                            peakHoldRight[b] = if (smoothedRight[b] >= prevHoldR) smoothedRight[b] else max(smoothedRight[b], prevHoldR - 0.012f)
                        }

                        for (i in 0 until COMBINED_BAR_COUNT) {
                            val fCenter = centers64Hz[i]
                            val fLow = if (i == 0) 20.0 else sqrt(centers64Hz[i - 1] * fCenter)
                            val fHigh = if (i == COMBINED_BAR_COUNT - 1) fCenter * 1.08 else sqrt(fCenter * centers64Hz[i + 1])

                            val rawDb = sampleLogInterpolatedBinDb(rawLinearBinsDb, binCount, binWidthHz, fLow, fCenter, fHigh)
                            val effGainL: Float
                            val effGainR: Float
                            if (alreadyPostEqFallback) {
                                val avg = (curGainL64[i] + curGainR64[i]) * 0.5f
                                effGainL = (curGainL64[i] - avg).coerceIn(-24f, 12f)
                                effGainR = (curGainR64[i] - avg).coerceIn(-24f, 12f)
                            } else {
                                effGainL = curGainL64[i]
                                effGainR = curGainR64[i]
                            }

                            val eval = evaluatePostEqBin(
                                rawInputDbfs = rawDb,
                                netGainLeftDb = effGainL,
                                netGainRightDb = effGainR,
                                trueNetGainLeftDb = curGainL64[i],
                                trueNetGainRightDb = curGainR64[i]
                            )

                            val combinedClip = eval.isLeftClipping || eval.isRightClipping
                            clipMaskC[i] = combinedClip
                            if (combinedClip) anyCombinedClip = true

                            val prevC = smoothedCombined[i]
                            smoothedCombined[i] = if (eval.normCombined >= prevC) prevC + (eval.normCombined - prevC) * 0.62f else max(0f, prevC - 0.045f)
                            val prevHoldC = peakHoldCombined[i]
                            peakHoldCombined[i] = if (smoothedCombined[i] >= prevHoldC) smoothedCombined[i] else max(smoothedCombined[i], prevHoldC - 0.012f)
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
                        rightSpectrumNorm = smoothedRight.copyOf(),
                        rightPeakHoldNorm = peakHoldRight.copyOf(),
                        rightClipMask = clipMaskR,
                        rightPeakFreqHz = if (anySignalR) domFreqR else 0.0,
                        rightPeakDbfs = dispPeakR,
                        isRightClipping = isClipR
                    )
                } catch (t: Throwable) {
                    Log.w(tag, "Visualizer poll tick error: ${t.message}")
                }
                delay(40L)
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
            if (binCount <= 1 || binWidthHz <= 0.0) return -72.0f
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
                var best = -72.0f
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
            trueNetGainRightDb: Float = netGainRightDb
        ): PostEqBinEval {
            if (rawInputDbfs <= -68.0f) {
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
            val postL = clampedRaw + netGainLeftDb
            val postR = clampedRaw + netGainRightDb

            val pLinL = 10.0.pow(postL.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val pLinR = 10.0.pow(postR.toDouble().coerceIn(-96.0, 24.0) / 10.0)
            val postCombined = (10.0 * log10(max((pLinL + pLinR) * 0.5, 1e-10))).toFloat()

            val normL = ((postL.coerceIn(-60.0f, 0.0f) + 60.0f) / 60.0f).coerceIn(0f, 1f)
            val normR = ((postR.coerceIn(-60.0f, 0.0f) + 60.0f) / 60.0f).coerceIn(0f, 1f)
            val normC = ((postCombined.coerceIn(-60.0f, 0.0f) + 60.0f) / 60.0f).coerceIn(0f, 1f)

            val clipL = trueNetGainLeftDb > 0.05f && postL > 0.05f
            val clipR = trueNetGainRightDb > 0.05f && postR > 0.05f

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
    }
}
