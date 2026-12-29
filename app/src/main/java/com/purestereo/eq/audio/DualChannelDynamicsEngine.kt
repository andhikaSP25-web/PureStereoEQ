package com.purestereo.eq.audio

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.util.Log
import com.purestereo.eq.model.ActiveAudioSessionInfo
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.StereoEqState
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

data class EngineTelemetry(
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 256,
    val attachedSessions: List<ActiveAudioSessionInfo> = emptyList(),
    val globalMixAttached: Boolean = false,
    val globalMixSupported: Boolean = true,
    val effectivePreampLeftDb: Float = 0f,
    val effectivePreampRightDb: Float = 0f,
    val peakBoostLeftDb: Float = 0f,
    val peakBoostRightDb: Float = 0f,
    val autoHeadroomDb: Float = 0f,
    val isPureUncompressed: Boolean = true,
    val outputDevice: OutputDeviceProfile = OutputDeviceProfile(
        deviceKey = "speaker",
        displayName = "Device Speaker",
        routeType = "Speaker",
        sampleRateHz = 48000
    ),
    val lastError: String? = null
)

/**
 * Hardware-accelerated Android Global Dual-Channel Equalizer Engine built on [DynamicsProcessing].
 *
 * Key audiophile guarantees:
 * 1. Independent Channel 0 (Left) and Channel 1 (Right) 64-band PreEQ tables.
 * 2. Multi-Band Compressor (MBC) and PostEQ are disabled at native pipeline construction
 *    for zero dynamic pumping and minimal FFT filterbank passes.
 * 3. Limiter is bypassed by default (`isEnabled = false`), relying on exact linear Auto-Preamp
 *    headroom calculation so output stays 100% uncompressed and below 0.0 dBFS.
 * 4. Anti-zipper exponential gain interpolator prevents clicks while scrubbing faders live.
 */
class DualChannelDynamicsEngine(
    private val appContext: Context
) {
    private val tag = "DualChannelDynamics"
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineMutex = Mutex()

    private class SessionHolder(
        val sessionId: Int,
        val packageName: String,
        val appLabel: String,
        val dp: DynamicsProcessing,
        val preEqLeft: DynamicsProcessing.Eq,
        val preEqRight: DynamicsProcessing.Eq,
        val openedAtMillis: Long = System.currentTimeMillis()
    )

    private val sessions = ConcurrentHashMap<Int, SessionHolder>()
    private val knownAppSessions = ConcurrentHashMap<Int, String>() // sessionId -> packageName

    private var latestState: StereoEqState = StereoEqState()
    private var globalMixBlockedByOem: Boolean = false

    // Smoothed DSP gain state (64 bands per channel + 2 input gains) to eliminate zipper noise
    private val bandCount = BiquadDspMath.INTERNAL_DSP_BANDS
    private val currentGainsL = FloatArray(bandCount)
    private val currentGainsR = FloatArray(bandCount)
    private val targetGainsL = FloatArray(bandCount)
    private val targetGainsR = FloatArray(bandCount)
    private val cutoffFreqs = FloatArray(bandCount)

    private var currentInputGainL = 0f
    private var currentInputGainR = 0f
    private var targetInputGainL = 0f
    private var targetInputGainR = 0f
    private var smoothingInitialized = false
    private var smootherJob: Job? = null

    private val _telemetry = MutableStateFlow(EngineTelemetry())
    val telemetry: StateFlow<EngineTelemetry> = _telemetry.asStateFlow()

    private val _outputDeviceChanged = MutableStateFlow<OutputDeviceProfile?>(null)
    val outputDeviceChanged: StateFlow<OutputDeviceProfile?> = _outputDeviceChanged.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshHardwareAudioInfo()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshHardwareAudioInfo()
        }
    }

    init {
        refreshHardwareAudioInfo()
        audioManager.registerAudioDeviceCallback(deviceCallback, null)
    }

    fun refreshHardwareAudioInfo() {
        val srProp = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
        val fpbProp = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        val sampleRate = srProp?.toIntOrNull()?.takeIf { it in 8000..384000 } ?: 48000
        val frames = fpbProp?.toIntOrNull()?.takeIf { it > 0 } ?: 256

        val outDevice = detectActiveOutputDevice(sampleRate)
        val prevKey = _telemetry.value.outputDevice.deviceKey
        _telemetry.value = _telemetry.value.copy(
            sampleRateHz = sampleRate,
            framesPerBuffer = frames,
            outputDevice = outDevice
        )
        if (prevKey != outDevice.deviceKey) {
            _outputDeviceChanged.value = outDevice
        }
    }

    private fun detectActiveOutputDevice(defaultSampleRate: Int): OutputDeviceProfile {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)

        // Prioritize external high-priority audio sinks over built-in speaker
        val external = outputs.firstOrNull { info ->
            info.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                info.type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER) ||
                info.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                info.type == AudioDeviceInfo.TYPE_LINE_ANALOG
        }

        if (external != null) {
            val routeType = when (external.type) {
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB DAC"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_LINE_ANALOG -> "Wired Jack"
                else -> "Bluetooth LE"
            }
            val rawName = try {
                external.productName?.toString()?.trim().orEmpty()
            } catch (_: SecurityException) {
                ""
            }
            val friendly = if (rawName.isNotBlank() && !rawName.equals(Build.MODEL, ignoreCase = true)) {
                "$routeType • $rawName"
            } else {
                routeType
            }
            val maxRate = external.sampleRates?.maxOrNull()?.takeIf { it in 44100..384000 } ?: defaultSampleRate
            val safeKey = "${routeType.lowercase().replace(' ', '_')}_${rawName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}"
            return OutputDeviceProfile(
                deviceKey = safeKey.ifBlank { routeType.lowercase() },
                displayName = friendly,
                routeType = routeType,
                sampleRateHz = defaultSampleRate.coerceAtMost(maxRate)
            )
        }

        return OutputDeviceProfile(
            deviceKey = "builtin_speaker",
            displayName = "Phone Speaker",
            routeType = "Speaker",
            sampleRateHz = defaultSampleRate
        )
    }

    /**
     * Registers or attaches an app's audio session ID to a dedicated dual-channel DynamicsProcessing instance.
     */
    fun onAudioSessionOpened(sessionId: Int, packageName: String) {
        if (sessionId < 0) return
        if (sessionId > 0) {
            knownAppSessions[sessionId] = packageName.ifBlank { "media.session.$sessionId" }
        }
        scope.launch {
            engineMutex.withLock {
                attachSessionLocked(sessionId, packageName)
                applyCurrentTargetsImmediateLocked(sessionId)
                publishTelemetryLocked()
            }
        }
    }

    /**
     * Releases the DynamicsProcessing effect when an app closes its audio session.
     */
    fun onAudioSessionClosed(sessionId: Int, packageName: String? = null) {
        if (sessionId <= 0) return
        knownAppSessions.remove(sessionId)
        scope.launch {
            engineMutex.withLock {
                releaseSessionLocked(sessionId)
                publishTelemetryLocked()
            }
        }
    }

    /**
     * Updates the stereo EQ configuration and schedules click-free smooth DSP gain ramping.
     */
    fun updateState(newState: StereoEqState, immediate: Boolean = false) {
        scope.launch {
            engineMutex.withLock {
                latestState = newState

                // Sync Global Output Mix (Session 0) attachment based on user setting
                if (newState.globalMixFallback && newState.masterEnabled && !globalMixBlockedByOem) {
                    if (!sessions.containsKey(0)) {
                        attachSessionLocked(0, "android.global.mix")
                    }
                } else if (!newState.globalMixFallback && sessions.containsKey(0)) {
                    releaseSessionLocked(0)
                }

                // Re-attach any known open app sessions if needed
                for ((sid, pkg) in knownAppSessions) {
                    if (!sessions.containsKey(sid)) {
                        attachSessionLocked(sid, pkg)
                    }
                }

                val sr = _telemetry.value.sampleRateHz.toDouble()
                val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
                    left = newState.leftChannel,
                    right = newState.rightChannel,
                    mode = newState.eqMode,
                    smoothnessQMultiplier = newState.smoothnessQMultiplier,
                    autoPreampHeadroom = newState.autoPreampHeadroom,
                    headroomMarginDb = newState.headroomMarginDb,
                    sampleRateHz = sr,
                    bandCount = bandCount
                )

                for (i in 0 until bandCount) {
                    targetGainsL[i] = leftSpec.subBands[i].gainDb
                    targetGainsR[i] = rightSpec.subBands[i].gainDb
                    cutoffFreqs[i] = leftSpec.subBands[i].cutoffFreqHz
                }
                targetInputGainL = leftSpec.effectiveInputGainDb
                targetInputGainR = rightSpec.effectiveInputGainDb

                // Update master enable & optional safety ceiling limiter state across all sessions
                val limiterConfig = buildSafetyLimiter(newState.safetyCeilingLimiter)
                for (holder in sessions.values) {
                    try {
                        holder.dp.enabled = newState.masterEnabled
                        holder.dp.setLimiterAllChannelsTo(limiterConfig)
                    } catch (t: Throwable) {
                        Log.w(tag, "Failed updating enable/limiter on session ${holder.sessionId}", t)
                    }
                }

                if (!smoothingInitialized || immediate) {
                    System.arraycopy(targetGainsL, 0, currentGainsL, 0, bandCount)
                    System.arraycopy(targetGainsR, 0, currentGainsR, 0, bandCount)
                    currentInputGainL = targetInputGainL
                    currentInputGainR = targetInputGainR
                    smoothingInitialized = true
                    pushCurrentGainsToAllSessionsLocked()
                } else {
                    ensureSmootherRunningLocked()
                }

                _telemetry.value = _telemetry.value.copy(
                    effectivePreampLeftDb = leftSpec.effectiveInputGainDb,
                    effectivePreampRightDb = rightSpec.effectiveInputGainDb,
                    peakBoostLeftDb = leftSpec.peakBoostDb.toFloat(),
                    peakBoostRightDb = rightSpec.peakBoostDb.toFloat(),
                    autoHeadroomDb = leftSpec.autoHeadroomAppliedDb.toFloat(),
                    isPureUncompressed = !newState.safetyCeilingLimiter
                )
                publishTelemetryLocked()
            }
        }
    }

    private fun ensureSmootherRunningLocked() {
        if (smootherJob?.isActive == true) return
        smootherJob = scope.launch {
            val alpha = 0.36f // Converges smoothly within ~75ms at 60Hz ticks
            while (isActive) {
                var maxDelta = 0f
                engineMutex.withLock {
                    for (i in 0 until bandCount) {
                        val dL = targetGainsL[i] - currentGainsL[i]
                        val dR = targetGainsR[i] - currentGainsR[i]
                        maxDelta = max(maxDelta, max(abs(dL), abs(dR)))
                        currentGainsL[i] = if (abs(dL) < 0.015f) targetGainsL[i] else currentGainsL[i] + dL * alpha
                        currentGainsR[i] = if (abs(dR) < 0.015f) targetGainsR[i] else currentGainsR[i] + dR * alpha
                    }

                    val dInL = targetInputGainL - currentInputGainL
                    val dInR = targetInputGainR - currentInputGainR
                    maxDelta = max(maxDelta, max(abs(dInL), abs(dInR)))
                    currentInputGainL = if (abs(dInL) < 0.015f) targetInputGainL else currentInputGainL + dInL * alpha
                    currentInputGainR = if (abs(dInR) < 0.015f) targetInputGainR else currentInputGainR + dInR * alpha

                    pushCurrentGainsToAllSessionsLocked()
                }
                if (maxDelta < 0.015f) break
                delay(16L)
            }
        }
    }

    private fun attachSessionLocked(sessionId: Int, packageName: String) {
        if (sessions.containsKey(sessionId)) return

        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                /* channelCount = */ 2,
                /* preEqInUse = */ true,
                /* preEqBandCount = */ bandCount,
                /* mbcInUse = */ false,
                /* mbcBandCount = */ 0,
                /* postEqInUse = */ false,
                /* postEqBandCount = */ 0,
                /* limiterInUse = */ true
            )
                .setPreferredFrameDuration(10.0f) // High frequency resolution down to sub-bass 20 Hz
                .build()

            // High priority (1000) ensures PureStereo overrides generic stock 5-band equalizers
            val dp = DynamicsProcessing(1000, sessionId, config)
            val preEqL = DynamicsProcessing.Eq(true, true, bandCount)
            val preEqR = DynamicsProcessing.Eq(true, true, bandCount)

            val sr = _telemetry.value.sampleRateHz.toDouble()
            val logMin = kotlin.math.ln(BiquadDspMath.MIN_FREQ_HZ)
            val logMax = kotlin.math.ln(kotlin.math.min(20480.0, sr * 0.49))
            for (i in 0 until bandCount) {
                val tHigh = (i + 1).toDouble() / bandCount
                val cutoff = if (i == bandCount - 1) {
                    (sr * 0.495).toFloat()
                } else if (cutoffFreqs[i] > 0f) {
                    cutoffFreqs[i]
                } else {
                    kotlin.math.exp(logMin + tHigh * (logMax - logMin)).toFloat()
                }
                val bandL = preEqL.getBand(i)
                bandL.isEnabled = true
                bandL.cutoffFrequency = cutoff
                bandL.gain = currentGainsL[i]

                val bandR = preEqR.getBand(i)
                bandR.isEnabled = true
                bandR.cutoffFrequency = cutoff
                bandR.gain = currentGainsR[i]
            }

            dp.setPreEqByChannelIndex(0, preEqL) // Channel 0 = LEFT
            dp.setPreEqByChannelIndex(1, preEqR) // Channel 1 = RIGHT
            dp.setInputGainbyChannel(0, currentInputGainL)
            dp.setInputGainbyChannel(1, currentInputGainR)
            dp.setLimiterAllChannelsTo(buildSafetyLimiter(latestState.safetyCeilingLimiter))
            dp.enabled = latestState.masterEnabled

            val appLabel = resolveAppLabel(sessionId, packageName)
            sessions[sessionId] = SessionHolder(
                sessionId = sessionId,
                packageName = packageName,
                appLabel = appLabel,
                dp = dp,
                preEqLeft = preEqL,
                preEqRight = preEqR
            )
            Log.i(tag, "Attached dual-channel 64-band DynamicsProcessing to session=$sessionId ($appLabel)")
        } catch (t: Throwable) {
            if (sessionId == 0) {
                globalMixBlockedByOem = true
                Log.w(tag, "OEM blocks DynamicsProcessing on Global Session 0; per-app sessions remain active.")
            } else {
                Log.e(tag, "Failed attaching DynamicsProcessing to session=$sessionId ($packageName)", t)
                _telemetry.value = _telemetry.value.copy(lastError = t.message)
            }
        }
    }

    private fun applyCurrentTargetsImmediateLocked(sessionId: Int) {
        val holder = sessions[sessionId] ?: return
        pushGainsToHolder(holder)
    }

    private fun pushCurrentGainsToAllSessionsLocked() {
        for (holder in sessions.values) {
            pushGainsToHolder(holder)
        }
    }

    private fun pushGainsToHolder(holder: SessionHolder) {
        try {
            for (i in 0 until bandCount) {
                val cutoff = cutoffFreqs[i]
                val bL = holder.preEqLeft.getBand(i)
                if (cutoff > 0f) bL.cutoffFrequency = cutoff
                bL.gain = currentGainsL[i]

                val bR = holder.preEqRight.getBand(i)
                if (cutoff > 0f) bR.cutoffFrequency = cutoff
                bR.gain = currentGainsR[i]
            }
            // Independent Left (0) & Right (1) DSP updates
            holder.dp.setPreEqByChannelIndex(0, holder.preEqLeft)
            holder.dp.setPreEqByChannelIndex(1, holder.preEqRight)
            holder.dp.setInputGainbyChannel(0, currentInputGainL)
            holder.dp.setInputGainbyChannel(1, currentInputGainR)
        } catch (t: Throwable) {
            Log.w(tag, "Error pushing L/R gains to session ${holder.sessionId}", t)
        }
    }

    private fun buildSafetyLimiter(enabled: Boolean): DynamicsProcessing.Limiter {
        // When enabled == false, DynamicsProcessing skips limiting completely -> 0% compression!
        return DynamicsProcessing.Limiter(
            /* inUse = */ true,
            /* enabled = */ enabled,
            /* linkGroup = */ 0,
            /* attackTime = */ 1.5f,
            /* releaseTime = */ 60.0f,
            /* ratio = */ 10.0f,
            /* threshold = */ -0.2f,
            /* postGain = */ 0.0f
        )
    }

    private fun releaseSessionLocked(sessionId: Int) {
        val removed = sessions.remove(sessionId) ?: return
        try {
            removed.dp.enabled = false
            removed.dp.release()
        } catch (_: Throwable) {
        }
    }

    private fun publishTelemetryLocked() {
        val list = sessions.values
            .sortedBy { it.sessionId }
            .map { holder ->
                ActiveAudioSessionInfo(
                    sessionId = holder.sessionId,
                    packageName = holder.packageName,
                    appLabel = holder.appLabel,
                    isAttached = true,
                    openedAtMillis = holder.openedAtMillis
                )
            }
        _telemetry.value = _telemetry.value.copy(
            attachedSessions = list,
            globalMixAttached = sessions.containsKey(0),
            globalMixSupported = !globalMixBlockedByOem
        )
    }

    private fun resolveAppLabel(sessionId: Int, packageName: String): String {
        if (sessionId == 0) return "Global Output Mix (Session 0)"
        if (packageName == appContext.packageName) return "PureStereo Built-in Test Signal"
        if (packageName.isBlank()) return "Audio Session #$sessionId"
        return try {
            val pm = appContext.packageManager
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(packageName, 0)
            }
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Throwable) {
            packageName.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }

    fun releaseAll() {
        smootherJob?.cancel()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        for (sid in sessions.keys.toList()) {
            releaseSessionLocked(sid)
        }
    }
}
