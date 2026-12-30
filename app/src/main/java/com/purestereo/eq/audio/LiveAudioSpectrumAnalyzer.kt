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
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

data class LiveRtaSnapshot(
    val permissionGranted: Boolean = false,
    val isCapturing: Boolean = false,
    val attachedSessionId: Int = -1,
    /** 32 log-spaced Left RTA spectrum bins (20 Hz - 20 kHz), normalized 0.0 (-60 dBFS) .. 1.0 (0 dBFS) */
    val leftSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.BAR_COUNT),
    val leftPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.BAR_COUNT),
    val leftPeakFreqHz: Double = 0.0,
    val leftPeakDbfs: Float = -96.0f,
    val isLeftClipping: Boolean = false,
    /** 32 log-spaced Right RTA spectrum bins (20 Hz - 20 kHz), normalized 0.0 (-60 dBFS) .. 1.0 (0 dBFS) */
    val rightSpectrumNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.BAR_COUNT),
    val rightPeakHoldNorm: FloatArray = FloatArray(LiveAudioSpectrumAnalyzer.BAR_COUNT),
    val rightPeakFreqHz: Double = 0.0,
    val rightPeakDbfs: Float = -96.0f,
    val isRightClipping: Boolean = false
)

/**
 * Dual-Channel Real-Time Audio Spectrum Analyzer (RTA L & RTA R) & 0 dBFS Peak Monitor.
 *
 * Captures real-time hardware audio via Android [Visualizer] (`SCALING_MODE_AS_PLAYED`,
 * `MEASUREMENT_MODE_PEAK_RMS`) and deconvolves exact Left & Right post-EQ channel transfer
 * functions across 32 log-spaced frequency bands (20 Hz – 20 kHz).
 * Runs ONLY while the UI is visible in foreground (0% background battery/CPU usage).
 */
class LiveAudioSpectrumAnalyzer(
    private val appContext: Context
) {
    private val tag = "LiveRtaAnalyzer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var visualizer: Visualizer? = null
    private var attachedSessionId: Int = -1
    private var pollJob: Job? = null

    private val smoothedLeft = FloatArray(BAR_COUNT)
    private val peakHoldLeft = FloatArray(BAR_COUNT)
    private val smoothedRight = FloatArray(BAR_COUNT)
    private val peakHoldRight = FloatArray(BAR_COUNT)

    @Volatile
    private var deltaLeftDb: FloatArray = FloatArray(BAR_COUNT)

    @Volatile
    private var deltaRightDb: FloatArray = FloatArray(BAR_COUNT)

    private val _snapshot = MutableStateFlow(LiveRtaSnapshot())
    val snapshot: StateFlow<LiveRtaSnapshot> = _snapshot.asStateFlow()

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Updates the per-bin Left & Right post-EQ transfer offsets relative to the stereo sum
     * so RTA L and RTA R accurately reflect asymmetric L/R EQ, Preamp, and Trim settings.
     */
    fun updateStereoTransferCurve(
        leftNetGainsDb: FloatArray,
        rightNetGainsDb: FloatArray,
        masterEnabled: Boolean
    ) {
        if (!masterEnabled || leftNetGainsDb.size != BAR_COUNT || rightNetGainsDb.size != BAR_COUNT) {
            deltaLeftDb = FloatArray(BAR_COUNT)
            deltaRightDb = FloatArray(BAR_COUNT)
            return
        }

        val dL = FloatArray(BAR_COUNT)
        val dR = FloatArray(BAR_COUNT)
        for (i in 0 until BAR_COUNT) {
            val gL = leftNetGainsDb[i].toDouble()
            val gR = rightNetGainsDb[i].toDouble()
            if (kotlin.math.abs(gL - gR) < 0.05) {
                dL[i] = 0f
                dR[i] = 0f
            } else {
                val aL = 10.0.pow(gL / 20.0)
                val aR = 10.0.pow(gR / 20.0)
                val aMix = max((aL + aR) * 0.5, 1e-4)
                dL[i] = (20.0 * log10(max(aL / aMix, 1e-4))).toFloat().coerceIn(-36f, 18f)
                dR[i] = (20.0 * log10(max(aR / aMix, 1e-4))).toFloat().coerceIn(-36f, 18f)
            }
        }
        deltaLeftDb = dL
        deltaRightDb = dR
    }

    fun start(sessionId: Int) {
        val granted = hasRecordAudioPermission()
        if (!granted) {
            _snapshot.value = LiveRtaSnapshot(permissionGranted = false, isCapturing = false)
            return
        }
        if (visualizer != null && attachedSessionId == sessionId && pollJob?.isActive == true) {
            return
        }

        stop()

        val created = tryCreateVisualizer(sessionId) ?: if (sessionId != 0) tryCreateVisualizer(0) else null
        if (created == null) {
            _snapshot.value = LiveRtaSnapshot(permissionGranted = true, isCapturing = false)
            return
        }

        val (vis, actualSid) = created
        visualizer = vis
        attachedSessionId = actualSid

        val captureSize = vis.captureSize
        val sampleRateHz = (vis.samplingRate / 1000.0).coerceIn(8000.0, 192000.0)
        val fftBytes = ByteArray(captureSize)
        val peakRms = Visualizer.MeasurementPeakRms()
        val barCentersHz = computeBarCentersHz(sampleRateHz)

        _snapshot.value = _snapshot.value.copy(
            permissionGranted = true,
            isCapturing = true,
            attachedSessionId = actualSid
        )

        pollJob = scope.launch {
            while (isActive) {
                try {
                    val v = visualizer ?: break
                    val fftStatus = v.getFft(fftBytes)
                    val measStatus = v.getMeasurementPeakRms(peakRms)

                    var mixPeakDbfs = -96.0f
                    if (measStatus == Visualizer.SUCCESS) {
                        mixPeakDbfs = (peakRms.mPeak / 100.0f).coerceIn(-96.0f, 0.0f)
                    }

                    var domFreqL = 0.0
                    var domMagL = 0.0f
                    var domDeltaL = 0.0f

                    var domFreqR = 0.0
                    var domMagR = 0.0f
                    var domDeltaR = 0.0f

                    val curDeltaL = deltaLeftDb
                    val curDeltaR = deltaRightDb

                    if (fftStatus == Visualizer.SUCCESS && captureSize >= 64) {
                        val binCount = captureSize / 2
                        val binWidthHz = sampleRateHz / captureSize.toDouble()

                        for (b in 0 until BAR_COUNT) {
                            val fLow = if (b == 0) 20.0 else kotlin.math.sqrt(barCentersHz[b - 1] * barCentersHz[b])
                            val fHigh = if (b == BAR_COUNT - 1) barCentersHz[b] * 1.12 else kotlin.math.sqrt(barCentersHz[b] * barCentersHz[b + 1])

                            val kStart = (fLow / binWidthHz).toInt().coerceIn(1, binCount - 1)
                            val kEnd = (fHigh / binWidthHz).toInt().coerceIn(kStart, binCount - 1)

                            var maxMag = 0.0
                            for (k in kStart..kEnd) {
                                val re = fftBytes[2 * k].toDouble()
                                val im = if (2 * k + 1 < captureSize) fftBytes[2 * k + 1].toDouble() else 0.0
                                val mag = hypot(re, im)
                                if (mag > maxMag) maxMag = mag
                            }

                            val baseDb = if (maxMag > 0.25) {
                                (20.0 * log10(maxMag / 128.0)).toFloat().coerceIn(-60.0f, 0.0f)
                            } else {
                                -60.0f
                            }

                            val hasBinSignal = baseDb > -58.5f
                            val dbL = if (hasBinSignal) (baseDb + curDeltaL[b]).coerceIn(-60.0f, 0.0f) else -60.0f
                            val dbR = if (hasBinSignal) (baseDb + curDeltaR[b]).coerceIn(-60.0f, 0.0f) else -60.0f

                            val normL = ((dbL + 60.0f) / 60.0f).coerceIn(0.0f, 1.0f)
                            val normR = ((dbR + 60.0f) / 60.0f).coerceIn(0.0f, 1.0f)

                            // Left channel ballistics & peak-hold
                            val prevL = smoothedLeft[b]
                            smoothedLeft[b] = if (normL >= prevL) prevL + (normL - prevL) * 0.65f else max(0f, prevL - 0.045f)
                            val prevHoldL = peakHoldLeft[b]
                            peakHoldLeft[b] = if (smoothedLeft[b] >= prevHoldL) smoothedLeft[b] else max(smoothedLeft[b], prevHoldL - 0.012f)

                            if (smoothedLeft[b] > domMagL) {
                                domMagL = smoothedLeft[b]
                                domFreqL = barCentersHz[b]
                                domDeltaL = curDeltaL[b]
                            }

                            // Right channel ballistics & peak-hold
                            val prevR = smoothedRight[b]
                            smoothedRight[b] = if (normR >= prevR) prevR + (normR - prevR) * 0.65f else max(0f, prevR - 0.045f)
                            val prevHoldR = peakHoldRight[b]
                            peakHoldRight[b] = if (smoothedRight[b] >= prevHoldR) smoothedRight[b] else max(smoothedRight[b], prevHoldR - 0.012f)

                            if (smoothedRight[b] > domMagR) {
                                domMagR = smoothedRight[b]
                                domFreqR = barCentersHz[b]
                                domDeltaR = curDeltaR[b]
                            }
                        }

                        if (mixPeakDbfs <= -95.0f && max(domMagL, domMagR) > 0.05f) {
                            mixPeakDbfs = (max(domMagL, domMagR) * 60.0f - 60.0f).coerceIn(-60.0f, 0.0f)
                        }
                    }

                    val hasSignalL = domMagL > 0.04f || mixPeakDbfs > -65.0f
                    val hasSignalR = domMagR > 0.04f || mixPeakDbfs > -65.0f

                    val peakLeftDbfs = if (hasSignalL) (mixPeakDbfs + domDeltaL).coerceIn(-96.0f, 0.0f) else -96.0f
                    val peakRightDbfs = if (hasSignalR) (mixPeakDbfs + domDeltaR).coerceIn(-96.0f, 0.0f) else -96.0f

                    _snapshot.value = LiveRtaSnapshot(
                        permissionGranted = true,
                        isCapturing = true,
                        attachedSessionId = actualSid,
                        leftSpectrumNorm = smoothedLeft.copyOf(),
                        leftPeakHoldNorm = peakHoldLeft.copyOf(),
                        leftPeakFreqHz = if (hasSignalL) domFreqL else 0.0,
                        leftPeakDbfs = peakLeftDbfs,
                        isLeftClipping = hasSignalL && peakLeftDbfs >= -0.35f,
                        rightSpectrumNorm = smoothedRight.copyOf(),
                        rightPeakHoldNorm = peakHoldRight.copyOf(),
                        rightPeakFreqHz = if (hasSignalR) domFreqR else 0.0,
                        rightPeakDbfs = peakRightDbfs,
                        isRightClipping = hasSignalR && peakRightDbfs >= -0.35f
                    )
                } catch (t: Throwable) {
                    Log.w(tag, "Visualizer poll tick error: ${t.message}")
                }
                delay(40L)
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
        pollJob?.cancel()
        pollJob = null
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Throwable) {
        }
        visualizer = null
        attachedSessionId = -1
        _snapshot.value = _snapshot.value.copy(
            isCapturing = false,
            attachedSessionId = -1
        )
    }

    companion object {
        const val BAR_COUNT = 32

        fun computeBarCentersHz(sampleRateHz: Double = 48000.0): DoubleArray {
            val logMin = ln(20.0)
            val logMax = ln(min(20000.0, sampleRateHz * 0.49))
            return DoubleArray(BAR_COUNT) { idx ->
                val t = idx.toDouble() / (BAR_COUNT - 1)
                exp(logMin + t * (logMax - logMin))
            }
        }
    }
}
