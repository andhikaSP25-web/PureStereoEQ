package com.purestereo.eq.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.random.Random

enum class TestSignalType(val label: String) {
    PINK_NOISE("Pink Noise (-18 dBFS)"),
    LOG_SWEEP("20Hz–20kHz Log Sweep"),
    SUB_BASS_45("Sub-Bass 45 Hz"),
    MID_1KHZ("Reference 1 kHz")
}

enum class TestRoutingMode(val label: String) {
    STEREO("L + R"),
    LEFT_ONLY("Left Only"),
    RIGHT_ONLY("Right Only"),
    ALTERNATING("Alt L ↔ R")
}

data class TestSignalState(
    val isPlaying: Boolean = false,
    val signalType: TestSignalType = TestSignalType.PINK_NOISE,
    val routingMode: TestRoutingMode = TestRoutingMode.STEREO,
    val currentFreqHz: Int = 0,
    val audioSessionId: Int = -1
)

/**
 * Built-in 32-bit Float PCM Stereo Test Signal Generator with smooth cosine fade-in
 * and clean -18 dBFS reference amplitude for distortion-free L/R EQ verification.
 */
class StereoTestToneGenerator(
    private val packageName: String,
    private val onSessionOpened: (Int, String) -> Unit,
    private val onSessionClosed: (Int, String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var playJob: Job? = null

    private val _state = MutableStateFlow(TestSignalState())
    val state: StateFlow<TestSignalState> = _state.asStateFlow()

    fun setSignalType(type: TestSignalType) {
        _state.value = _state.value.copy(signalType = type)
    }

    fun setRoutingMode(mode: TestRoutingMode) {
        _state.value = _state.value.copy(routingMode = mode)
    }

    fun togglePlayback() {
        if (_state.value.isPlaying) stop() else start()
    }

    fun start() {
        if (playJob?.isActive == true) return
        val sampleRate = 48000
        val minBufBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(8192)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBufBytes * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val sessionId = track.audioSessionId
        onSessionOpened(sessionId, packageName)
        _state.value = _state.value.copy(isPlaying = true, audioSessionId = sessionId)

        playJob = scope.launch {
            val framesPerChunk = 1024
            val stereoBuffer = FloatArray(framesPerChunk * 2)
            val amplitude = 0.125f // -18 dBFS reference amplitude for clean, zero-clipping headroom
            val fadeSamples = sampleRate / 40 // 25 ms click-free fade-in

            var b0L = 0.0; var b1L = 0.0; var b2L = 0.0; var b3L = 0.0; var b4L = 0.0; var b5L = 0.0; var b6L = 0.0
            var b0R = 0.0; var b1R = 0.0; var b2R = 0.0; var b3R = 0.0; var b4R = 0.0; var b5R = 0.0; var b6R = 0.0

            var phase = 0.0
            var sweepProgress = 0.0
            val sweepDurationSamples = sampleRate * 10.0 // 10-second silky log sweep
            var totalFrames = 0L
            var gainSmoothL = 1.0f
            var gainSmoothR = 1.0f

            try {
                track.play()
                while (isActive && _state.value.isPlaying) {
                    val cfg = _state.value
                    var instantaneousFreq = 0.0

                    for (frame in 0 until framesPerChunk) {
                        var sampleL: Float
                        var sampleR: Float

                        when (cfg.signalType) {
                            TestSignalType.PINK_NOISE -> {
                                val whiteL = Random.nextDouble(-1.0, 1.0)
                                b0L = 0.99886 * b0L + whiteL * 0.0555179
                                b1L = 0.99332 * b1L + whiteL * 0.0750759
                                b2L = 0.96900 * b2L + whiteL * 0.1538520
                                b3L = 0.86650 * b3L + whiteL * 0.3104856
                                b4L = 0.55000 * b4L + whiteL * 0.5329522
                                b5L = -0.7616 * b5L - whiteL * 0.0168980
                                val pinkL = (b0L + b1L + b2L + b3L + b4L + b5L + b6L + whiteL * 0.5362) * 0.11
                                b6L = whiteL * 0.115926

                                val whiteR = Random.nextDouble(-1.0, 1.0)
                                b0R = 0.99886 * b0R + whiteR * 0.0555179
                                b1R = 0.99332 * b1R + whiteR * 0.0750759
                                b2R = 0.96900 * b2R + whiteR * 0.1538520
                                b3R = 0.86650 * b3R + whiteR * 0.3104856
                                b4R = 0.55000 * b4R + whiteR * 0.5329522
                                b5R = -0.7616 * b5R - whiteR * 0.0168980
                                val pinkR = (b0R + b1R + b2R + b3R + b4R + b5R + b6R + whiteR * 0.5362) * 0.11
                                b6R = whiteR * 0.115926

                                sampleL = (pinkL * amplitude * 1.25).toFloat().coerceIn(-0.85f, 0.85f)
                                sampleR = (pinkR * amplitude * 1.25).toFloat().coerceIn(-0.85f, 0.85f)
                            }

                            TestSignalType.LOG_SWEEP -> {
                                val t = (sweepProgress % sweepDurationSamples) / sweepDurationSamples
                                instantaneousFreq = 20.0 * exp(t * ln(20000.0 / 20.0))
                                phase += 2.0 * PI * instantaneousFreq / sampleRate
                                if (phase > 2.0 * PI) phase -= 2.0 * PI
                                val s = (sin(phase) * amplitude).toFloat()
                                sampleL = s
                                sampleR = s
                                sweepProgress += 1.0
                            }

                            TestSignalType.SUB_BASS_45 -> {
                                instantaneousFreq = 45.0
                                phase += 2.0 * PI * 45.0 / sampleRate
                                if (phase > 2.0 * PI) phase -= 2.0 * PI
                                val s = (sin(phase) * amplitude).toFloat()
                                sampleL = s
                                sampleR = s
                            }

                            TestSignalType.MID_1KHZ -> {
                                instantaneousFreq = 1000.0
                                phase += 2.0 * PI * 1000.0 / sampleRate
                                if (phase > 2.0 * PI) phase -= 2.0 * PI
                                val s = (sin(phase) * amplitude).toFloat()
                                sampleL = s
                                sampleR = s
                            }
                        }

                        // Smooth channel-switch envelope (zero pop when switching L / R / Alt)
                        val targetL = when (cfg.routingMode) {
                            TestRoutingMode.RIGHT_ONLY -> 0f
                            TestRoutingMode.ALTERNATING -> if (((totalFrames / (sampleRate * 3 / 2)) % 2L) == 0L) 1f else 0f
                            else -> 1f
                        }
                        val targetR = when (cfg.routingMode) {
                            TestRoutingMode.LEFT_ONLY -> 0f
                            TestRoutingMode.ALTERNATING -> if (((totalFrames / (sampleRate * 3 / 2)) % 2L) == 1L) 1f else 0f
                            else -> 1f
                        }
                        gainSmoothL += (targetL - gainSmoothL) * 0.004f
                        gainSmoothR += (targetR - gainSmoothR) * 0.004f

                        val startEnv = if (totalFrames < fadeSamples) {
                            (totalFrames.toFloat() / fadeSamples.toFloat())
                        } else 1f

                        stereoBuffer[frame * 2] = sampleL * gainSmoothL * startEnv
                        stereoBuffer[frame * 2 + 1] = sampleR * gainSmoothR * startEnv
                        totalFrames++
                    }

                    if (instantaneousFreq > 0.0) {
                        _state.value = _state.value.copy(currentFreqHz = instantaneousFreq.toInt())
                    } else if (_state.value.currentFreqHz != 0) {
                        _state.value = _state.value.copy(currentFreqHz = 0)
                    }

                    track.write(stereoBuffer, 0, stereoBuffer.size, AudioTrack.WRITE_BLOCKING)
                }
            } catch (_: Throwable) {
            } finally {
                try {
                    track.pause()
                    track.flush()
                    track.release()
                } catch (_: Throwable) {
                }
                onSessionClosed(sessionId, packageName)
                _state.value = _state.value.copy(isPlaying = false, currentFreqHz = 0, audioSessionId = -1)
            }
        }
    }

    fun stop() {
        _state.value = _state.value.copy(isPlaying = false)
        playJob?.cancel()
        playJob = null
    }
}
