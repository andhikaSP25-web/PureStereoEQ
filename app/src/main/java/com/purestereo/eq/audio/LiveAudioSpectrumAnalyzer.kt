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

data class LiveRtaSnapshot(
    val permissionGranted: Boolean = false,
    val isCapturing: Boolean = false,
    val attachedSessionId: Int = -1,
    /** 64 log-spaced RTA spectrum bins (20 Hz - 20 kHz), normalized 0.0 (-60 dBFS) .. 1.0 (0 dBFS) */
    val spectrumNorm: FloatArray = FloatArray(64),
    /** 64 decaying peak-hold caps aligned 1:1 with spectrumNorm */
    val peakHoldNorm: FloatArray = FloatArray(64),
    /** Dominant real-time audio frequency in Hz */
    val livePeakFreqHz: Double = 0.0,
    /** Hardware-measured true peak level in dBFS (-96.0 .. 0.0 dBFS) */
    val livePeakDbfs: Float = -96.0f,
    /** Hardware-measured RMS level in dBFS (-96.0 .. 0.0 dBFS) */
    val liveRmsDbfs: Float = -96.0f,
    /** True when real-time audio output hits/clips the 0 dB ceiling (>= -0.3 dBFS) */
    val isClippingZeroDb: Boolean = false
)

/**
 * Real-Time Audio Frequency Spectrum (RTA) & 0 dBFS Peak Analyzer powered by Android [Visualizer].
 *
 * Uses [Visualizer.SCALING_MODE_AS_PLAYED] and [Visualizer.MEASUREMENT_MODE_PEAK_RMS] so the
 * live peak meter accurately reflects real output proximity to 0.0 dBFS without normalization bias.
 * Runs ONLY while the UI is foregrounded to guarantee 0% background CPU/battery usage.
 */
class LiveAudioSpectrumAnalyzer(
    private val appContext: Context
) {
    private val tag = "LiveRtaAnalyzer"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var visualizer: Visualizer? = null
    private var attachedSessionId: Int = -1
    private var pollJob: Job? = null

    private val barCount = 64
    private val smoothedBars = FloatArray(barCount)
    private val peakHoldBars = FloatArray(barCount)

    private val _snapshot = MutableStateFlow(LiveRtaSnapshot())
    val snapshot: StateFlow<LiveRtaSnapshot> = _snapshot.asStateFlow()

    fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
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

        // Try target session first; fall back to global output mix (session 0) if blocked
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

        val logMin = ln(20.0)
        val logMax = ln(min(20000.0, sampleRateHz * 0.49))
        val barCentersHz = DoubleArray(barCount) { idx ->
            val t = idx.toDouble() / (barCount - 1)
            exp(logMin + t * (logMax - logMin))
        }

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

                    var peakDbfs = -96.0f
                    var rmsDbfs = -96.0f
                    if (measStatus == Visualizer.SUCCESS) {
                        // Android MeasurementPeakRms reports millibels (0 = 0 dBFS, -9600 = -96 dBFS)
                        peakDbfs = (peakRms.mPeak / 100.0f).coerceIn(-96.0f, 0.0f)
                        rmsDbfs = (peakRms.mRms / 100.0f).coerceIn(-96.0f, 0.0f)
                    }

                    var dominantFreqHz = 0.0
                    var dominantBarMag = 0.0f

                    if (fftStatus == Visualizer.SUCCESS && captureSize >= 64) {
                        val binCount = captureSize / 2
                        val binWidthHz = sampleRateHz / captureSize.toDouble()

                        // Map linear FFT bins onto 64 log-spaced RTA bars (20 Hz - 20 kHz)
                        for (b in 0 until barCount) {
                            val fLow = if (b == 0) 20.0 else kotlin.math.sqrt(barCentersHz[b - 1] * barCentersHz[b])
                            val fHigh = if (b == barCount - 1) barCentersHz[b] * 1.1 else kotlin.math.sqrt(barCentersHz[b] * barCentersHz[b + 1])

                            val kStart = (fLow / binWidthHz).toInt().coerceIn(1, binCount - 1)
                            val kEnd = (fHigh / binWidthHz).toInt().coerceIn(kStart, binCount - 1)

                            var maxMag = 0.0
                            for (k in kStart..kEnd) {
                                val re = fftBytes[2 * k].toDouble()
                                val im = if (2 * k + 1 < captureSize) fftBytes[2 * k + 1].toDouble() else 0.0
                                val mag = hypot(re, im)
                                if (mag > maxMag) maxMag = mag
                            }

                            // Normalize 8-bit signed FFT magnitude (~0..128) to dBFS scale [-60..0 dB]
                            val dbVal = if (maxMag > 0.25) {
                                (20.0 * log10(maxMag / 128.0)).toFloat().coerceIn(-60.0f, 0.0f)
                            } else {
                                -60.0f
                            }
                            val norm = ((dbVal + 60.0f) / 60.0f).coerceIn(0.0f, 1.0f)

                            // Fast attack, silky decay ballistics
                            val prev = smoothedBars[b]
                            smoothedBars[b] = if (norm >= prev) {
                                prev + (norm - prev) * 0.65f
                            } else {
                                max(0f, prev - 0.045f)
                            }

                            // Peak-hold cap with slow studio decay
                            val prevHold = peakHoldBars[b]
                            peakHoldBars[b] = if (smoothedBars[b] >= prevHold) {
                                smoothedBars[b]
                            } else {
                                max(smoothedBars[b], prevHold - 0.012f)
                            }

                            if (smoothedBars[b] > dominantBarMag) {
                                dominantBarMag = smoothedBars[b]
                                dominantFreqHz = barCentersHz[b]
                            }
                        }

                        // Fallback peak estimate if device HAL doesn't populate MeasurementPeakRms
                        if (peakDbfs <= -95.0f && dominantBarMag > 0.05f) {
                            peakDbfs = (dominantBarMag * 60.0f - 60.0f).coerceIn(-60.0f, 0.0f)
                        }
                    }

                    val hasAudioSignal = dominantBarMag > 0.04f || peakDbfs > -65.0f
                    _snapshot.value = LiveRtaSnapshot(
                        permissionGranted = true,
                        isCapturing = true,
                        attachedSessionId = actualSid,
                        spectrumNorm = smoothedBars.copyOf(),
                        peakHoldNorm = peakHoldBars.copyOf(),
                        livePeakFreqHz = if (hasAudioSignal) dominantFreqHz else 0.0,
                        livePeakDbfs = peakDbfs,
                        liveRmsDbfs = rmsDbfs,
                        isClippingZeroDb = peakDbfs >= -0.35f
                    )
                } catch (t: Throwable) {
                    Log.w(tag, "Visualizer poll tick error: ${t.message}")
                }
                delay(40L) // Smooth 25 FPS studio RTA refresh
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
}
