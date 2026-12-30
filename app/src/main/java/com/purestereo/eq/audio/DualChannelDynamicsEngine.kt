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
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.service.DumpedAudioSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

data class EngineTelemetry(
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 256,
    val activeFftBlockSize: Int = FftBlockSize.ULTRA_8192.samples,
    val activeDualStage: Boolean = true,
    val attachedSessions: List<ActiveAudioSessionInfo> = emptyList(),
    val globalMixAttached: Boolean = false,
    val globalMixSuspendedForPerApp: Boolean = false,
    val globalMixSupported: Boolean = true,
    val adbDumpGranted: Boolean = false,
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
 * Studio-Grade Android Global Dual-Channel Equalizer Engine built on [DynamicsProcessing].
 *
 * v2.0 Ultra-Smooth Architecture:
 * 1. Frame-aligned high-resolution FFT block size (8192 default = 5.9 Hz/bin, up to 16384 = 2.9 Hz/bin)
 *    eliminates low-frequency circular-convolution distortion ("suara pecah").
 * 2. Dual-Stage Staggered PreEQ (32 bands) + PostEQ (32 bands) = 63 independent fine steps per channel
 *    (Left Ch 0 & Right Ch 1), 100% immune to Android 14/15/16 AIDL's 32-band per-stage cap.
 * 3. Exclusive Session Routing: automatically suspends Global Session 0 whenever dedicated per-app
 *    sessions are active so audio NEVER undergoes double-EQ processing.
 * 4. Diff-only coalesced Binder IPC updates (~33 ms): only sends bands that changed >= 0.04 dB,
 *    preventing audioserver IPC stalls, pops, and crackles while sliding faders live.
 * 5. Zero Compression: MBC completely disabled at native construction (`mbcInUse = false`) and
 *    Limiter bypassed by default, guarded by linear Slope-Aware True-Peak Auto-Preamp Headroom.
 */
class DualChannelDynamicsEngine(
    private val appContext: Context
) {
    private val tag = "DualChannelDynamics"
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineMutex = Mutex()

    private val stageBandCount = BiquadDspMath.STAGE_BAND_COUNT // 32 per stage (AIDL safe)

    private class SessionHolder(
        val sessionId: Int,
        val packageName: String,
        val appLabel: String,
        val source: String,
        val streamSampleRateHz: Int,
        val fftBlockSize: Int,
        val dualStageActive: Boolean,
        val dp: DynamicsProcessing,
        val preEqLeft: DynamicsProcessing.Eq,
        val preEqRight: DynamicsProcessing.Eq,
        val postEqLeft: DynamicsProcessing.Eq?,
        val postEqRight: DynamicsProcessing.Eq?,
        val lastPreGainsL: FloatArray,
        val lastPreGainsR: FloatArray,
        val lastPostGainsL: FloatArray,
        val lastPostGainsR: FloatArray,
        var lastInputGainL: Float = Float.NaN,
        var lastInputGainR: Float = Float.NaN,
        var lastEnabled: Boolean = false,
        var lastLimiterEnabled: Boolean = false,
        val openedAtMillis: Long = System.currentTimeMillis()
    )

    private data class KnownSessionMeta(
        val packageName: String,
        val source: String,
        val sampleRateHz: Int
    )

    private val sessions = ConcurrentHashMap<Int, SessionHolder>()
    private val knownAppSessions = ConcurrentHashMap<Int, KnownSessionMeta>()

    private var latestState: StereoEqState = StereoEqState()
    private var globalMixBlockedByOem: Boolean = false
    private var lastBuiltBlockSize: Int = FftBlockSize.ULTRA_8192.samples
    private var lastBuiltDualStage: Boolean = true

    private var pendingUpdateJob: Job? = null
    private var latestComputation: Pair<BiquadDspMath.EffectiveChannelComputation, BiquadDspMath.EffectiveChannelComputation>? = null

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

    fun setAdbDumpGranted(granted: Boolean) {
        if (_telemetry.value.adbDumpGranted != granted) {
            _telemetry.value = _telemetry.value.copy(adbDumpGranted = granted)
        }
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
     * Registers or attaches an app's audio session ID (from Broadcast, Control Panel, or Test Tone).
     */
    fun onAudioSessionOpened(
        sessionId: Int,
        packageName: String,
        source: String = "Broadcast",
        streamSampleRateHz: Int = 0
    ) {
        if (sessionId < 0) return
        val effectiveSr = if (streamSampleRateHz in 8000..384000) streamSampleRateHz else _telemetry.value.sampleRateHz
        if (sessionId > 0) {
            knownAppSessions[sessionId] = KnownSessionMeta(
                packageName = packageName.ifBlank { "media.session.$sessionId" },
                source = source,
                sampleRateHz = effectiveSr
            )
        }
        scope.launch {
            engineMutex.withLock {
                attachSessionLocked(sessionId, packageName, source, effectiveSr)
                reconcileGlobalMixExclusivityLocked()
                applyLatestComputationToSessionLocked(sessionId, forceFullPush = true)
                publishTelemetryLocked()
            }
        }
    }

    fun onAudioSessionClosed(sessionId: Int, packageName: String? = null) {
        if (sessionId <= 0) return
        knownAppSessions.remove(sessionId)
        scope.launch {
            engineMutex.withLock {
                releaseSessionLocked(sessionId)
                reconcileGlobalMixExclusivityLocked()
                publishTelemetryLocked()
            }
        }
    }

    /**
     * Synchronizes active playback sessions discovered by ADB `dumpsys media.audio_flinger`.
     * Automatically attaches newly discovered players and cleans up stale ADB-discovered sessions.
     */
    fun syncAdbDumpedSessions(dumped: List<DumpedAudioSession>) {
        scope.launch {
            engineMutex.withLock {
                val activeIds = dumped.map { it.sessionId }.toSet()

                // Remove stale ADB-discovered sessions that stopped playing
                val toRemove = knownAppSessions.entries
                    .filter { (sid, meta) -> meta.source == "ADB DUMP" && sid !in activeIds }
                    .map { it.key }
                for (sid in toRemove) {
                    knownAppSessions.remove(sid)
                    releaseSessionLocked(sid)
                }

                // Attach newly playing sessions with their exact hardware stream sample rate!
                var changed = toRemove.isNotEmpty()
                for (item in dumped) {
                    val existing = sessions[item.sessionId]
                    val srChanged = existing != null && item.sampleRateHz in 8000..384000 &&
                        existing.streamSampleRateHz != item.sampleRateHz

                    if (srChanged) {
                        releaseSessionLocked(item.sessionId)
                    }

                    if (!sessions.containsKey(item.sessionId)) {
                        knownAppSessions[item.sessionId] = KnownSessionMeta(
                            packageName = item.packageName,
                            source = "ADB DUMP",
                            sampleRateHz = item.sampleRateHz
                        )
                        attachSessionLocked(
                            sessionId = item.sessionId,
                            packageName = item.packageName,
                            source = "ADB DUMP",
                            streamSampleRateHz = item.sampleRateHz
                        )
                        applyLatestComputationToSessionLocked(item.sessionId, forceFullPush = true)
                        changed = true
                    }
                }

                if (changed) {
                    reconcileGlobalMixExclusivityLocked()
                    publishTelemetryLocked()
                }
            }
        }
    }

    /**
     * Updates the stereo EQ configuration with 33 ms coalesced diff-only Binder IPC
     * (zero audioserver IPC flooding, zero clicks/pops while dragging faders).
     */
    fun updateState(newState: StereoEqState, immediate: Boolean = false) {
        latestState = newState
        if (immediate) {
            pendingUpdateJob?.cancel()
            scope.launch { applyStateNow(newState) }
            return
        }
        // Coalesce rapid drag gestures into clean ~30 Hz diff-only hardware updates
        if (pendingUpdateJob?.isActive == true) return
        pendingUpdateJob = scope.launch {
            delay(32L)
            applyStateNow(latestState)
        }
    }

    private suspend fun applyStateNow(state: StereoEqState) {
        engineMutex.withLock {
            val structuralChange =
                state.fftBlockSize.samples != lastBuiltBlockSize ||
                    state.dualStageStaggeredEq != lastBuiltDualStage

            if (structuralChange) {
                lastBuiltBlockSize = state.fftBlockSize.samples
                lastBuiltDualStage = state.dualStageStaggeredEq
                rebuildAllSessionsLocked()
            }

            // Ensure known per-app sessions are attached
            for ((sid, meta) in knownAppSessions) {
                if (!sessions.containsKey(sid)) {
                    attachSessionLocked(sid, meta.packageName, meta.source, meta.sampleRateHz)
                }
            }

            // Guarantee NO double-EQ processing between Global Session 0 and per-app sessions!
            reconcileGlobalMixExclusivityLocked()

            val sr = resolvePrimarySampleRateHzLocked().toDouble()
            val computed = BiquadDspMath.computeStereoDynamicsSpecs(
                left = state.leftChannel,
                right = state.rightChannel,
                mode = state.eqMode,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                autoPreampHeadroom = state.autoPreampHeadroom,
                headroomMarginDb = state.headroomMarginDb,
                sampleRateHz = sr,
                dualStageStaggered = state.dualStageStaggeredEq
            )
            latestComputation = computed
            val (leftSpec, rightSpec) = computed

            for (holder in sessions.values) {
                pushSpecDiffToHolderLocked(holder, leftSpec, rightSpec, state, forceFullPush = structuralChange)
            }

            _telemetry.value = _telemetry.value.copy(
                sampleRateHz = sr.toInt(),
                activeFftBlockSize = state.fftBlockSize.samples,
                activeDualStage = sessions.values.firstOrNull()?.dualStageActive ?: state.dualStageStaggeredEq,
                effectivePreampLeftDb = leftSpec.effectiveInputGainDb,
                effectivePreampRightDb = rightSpec.effectiveInputGainDb,
                peakBoostLeftDb = leftSpec.peakBoostDb.toFloat(),
                peakBoostRightDb = rightSpec.peakBoostDb.toFloat(),
                autoHeadroomDb = leftSpec.autoHeadroomAppliedDb.toFloat(),
                isPureUncompressed = !state.safetyCeilingLimiter
            )
            publishTelemetryLocked()
        }
    }

    /**
     * Prevents DOUBLE-EQ distortion:
     * - If ANY dedicated per-app session (sid > 0) is attached -> release Global Mix Session 0!
     * - If NO per-app sessions are attached and globalMixFallback is ON -> attach Session 0 cleanly.
     */
    private fun reconcileGlobalMixExclusivityLocked() {
        val hasDedicatedPerApp = sessions.keys.any { it > 0 }
        val wantGlobalMix = latestState.globalMixFallback &&
            latestState.masterEnabled &&
            !globalMixBlockedByOem &&
            !hasDedicatedPerApp

        if (wantGlobalMix) {
            if (!sessions.containsKey(0)) {
                attachSessionLocked(0, "android.global.mix", "Global Mix", _telemetry.value.sampleRateHz)
            }
        } else {
            if (sessions.containsKey(0)) {
                releaseSessionLocked(0)
            }
        }
    }

    private fun rebuildAllSessionsLocked() {
        val snapshot = sessions.values.map {
            Triple(it.sessionId, it.packageName, Pair(it.source, it.streamSampleRateHz))
        }
        for (sid in sessions.keys.toList()) {
            releaseSessionLocked(sid)
        }
        for ((sid, pkg, extra) in snapshot) {
            attachSessionLocked(sid, pkg, extra.first, extra.second)
        }
    }

    private fun resolvePrimarySampleRateHzLocked(): Int {
        return sessions.values
            .firstOrNull { it.sessionId > 0 && it.streamSampleRateHz in 8000..384000 }
            ?.streamSampleRateHz
            ?: _telemetry.value.sampleRateHz
    }

    private fun attachSessionLocked(
        sessionId: Int,
        packageName: String,
        source: String,
        streamSampleRateHz: Int
    ) {
        if (sessions.containsKey(sessionId)) return

        val effectiveSr = if (streamSampleRateHz in 8000..384000) streamSampleRateHz else _telemetry.value.sampleRateHz
        val blockSize = latestState.fftBlockSize.samples
        val wantDualStage = latestState.dualStageStaggeredEq
        val frameDurationMs = BiquadDspMath.preferredFrameDurationMs(blockSize, effectiveSr)

        // Attempt 1: Dual-stage Staggered PreEQ(32) + PostEQ(32) (= 63 fine steps, AIDL 32-band safe!)
        // Attempt 2 (fallback if an OEM HAL rejects PostEQ): PreEQ(32) only
        var dp: DynamicsProcessing? = null
        var actualDualStage = wantDualStage

        try {
            dp = createDynamicsProcessing(sessionId, frameDurationMs, dualStage = wantDualStage)
        } catch (firstErr: Throwable) {
            if (wantDualStage) {
                Log.w(tag, "Dual-stage Pre+PostEQ rejected on session=$sessionId, falling back to 32-band PreEQ: ${firstErr.message}")
                try {
                    dp = createDynamicsProcessing(sessionId, frameDurationMs, dualStage = false)
                    actualDualStage = false
                } catch (secondErr: Throwable) {
                    handleAttachFailureLocked(sessionId, packageName, secondErr)
                    return
                }
            } else {
                handleAttachFailureLocked(sessionId, packageName, firstErr)
                return
            }
        }

        val createdDp = dp ?: return
        try {
            val preEqL = DynamicsProcessing.Eq(true, true, stageBandCount)
            val preEqR = DynamicsProcessing.Eq(true, true, stageBandCount)
            val postEqL = if (actualDualStage) DynamicsProcessing.Eq(true, true, stageBandCount) else null
            val postEqR = if (actualDualStage) DynamicsProcessing.Eq(true, true, stageBandCount) else null

            // Initialize flat 0 dB with staggered cutoffs
            val initSpecs = latestComputation ?: BiquadDspMath.computeStereoDynamicsSpecs(
                left = latestState.leftChannel,
                right = latestState.rightChannel,
                mode = latestState.eqMode,
                smoothnessQMultiplier = latestState.smoothnessQMultiplier,
                autoPreampHeadroom = latestState.autoPreampHeadroom,
                headroomMarginDb = latestState.headroomMarginDb,
                sampleRateHz = effectiveSr.toDouble(),
                dualStageStaggered = actualDualStage
            )
            val (leftSpec, rightSpec) = initSpecs

            for (i in 0 until stageBandCount) {
                preEqL.getBand(i).apply {
                    isEnabled = true
                    cutoffFrequency = leftSpec.preEqBands[i].cutoffFreqHz
                    gain = leftSpec.preEqBands[i].gainDb
                }
                preEqR.getBand(i).apply {
                    isEnabled = true
                    cutoffFrequency = rightSpec.preEqBands[i].cutoffFreqHz
                    gain = rightSpec.preEqBands[i].gainDb
                }
                if (actualDualStage && postEqL != null && postEqR != null) {
                    postEqL.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = leftSpec.postEqBands[i].cutoffFreqHz
                        gain = leftSpec.postEqBands[i].gainDb
                    }
                    postEqR.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = rightSpec.postEqBands[i].cutoffFreqHz
                        gain = rightSpec.postEqBands[i].gainDb
                    }
                }
            }

            createdDp.setPreEqByChannelIndex(0, preEqL)
            createdDp.setPreEqByChannelIndex(1, preEqR)
            if (actualDualStage && postEqL != null && postEqR != null) {
                createdDp.setPostEqByChannelIndex(0, postEqL)
                createdDp.setPostEqByChannelIndex(1, postEqR)
            }
            createdDp.setInputGainbyChannel(0, leftSpec.effectiveInputGainDb)
            createdDp.setInputGainbyChannel(1, rightSpec.effectiveInputGainDb)
            createdDp.setLimiterAllChannelsTo(buildSafetyLimiter(latestState.safetyCeilingLimiter))
            createdDp.enabled = latestState.masterEnabled

            // OEM auto-recovery listener: if ROM audio HAL silently disables effect on song change, re-sync
            createdDp.setEnableStatusListener { _, isEnabled ->
                if (!isEnabled && latestState.masterEnabled) {
                    scope.launch {
                        delay(180L)
                        engineMutex.withLock {
                            sessions[sessionId]?.let { h ->
                                try {
                                    if (latestState.masterEnabled) {
                                        h.dp.enabled = true
                                        h.lastEnabled = true
                                    }
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                }
            }

            val appLabel = resolveAppLabel(sessionId, packageName)
            sessions[sessionId] = SessionHolder(
                sessionId = sessionId,
                packageName = packageName,
                appLabel = appLabel,
                source = source,
                streamSampleRateHz = effectiveSr,
                fftBlockSize = blockSize,
                dualStageActive = actualDualStage,
                dp = createdDp,
                preEqLeft = preEqL,
                preEqRight = preEqR,
                postEqLeft = postEqL,
                postEqRight = postEqR,
                lastPreGainsL = FloatArray(stageBandCount) { leftSpec.preEqBands[it].gainDb },
                lastPreGainsR = FloatArray(stageBandCount) { rightSpec.preEqBands[it].gainDb },
                lastPostGainsL = FloatArray(stageBandCount) { leftSpec.postEqBands[it].gainDb },
                lastPostGainsR = FloatArray(stageBandCount) { rightSpec.postEqBands[it].gainDb },
                lastInputGainL = leftSpec.effectiveInputGainDb,
                lastInputGainR = rightSpec.effectiveInputGainDb,
                lastEnabled = latestState.masterEnabled,
                lastLimiterEnabled = latestState.safetyCeilingLimiter
            )
            Log.i(
                tag,
                "Attached studio DP session=$sessionId ($appLabel, $source) sr=${effectiveSr}Hz block=$blockSize (${frameDurationMs}ms) dualStage=$actualDualStage"
            )
        } catch (t: Throwable) {
            try {
                createdDp.release()
            } catch (_: Throwable) {
            }
            handleAttachFailureLocked(sessionId, packageName, t)
        }
    }

    private fun createDynamicsProcessing(
        sessionId: Int,
        preferredFrameDurationMs: Float,
        dualStage: Boolean
    ): DynamicsProcessing {
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            /* channelCount = */ 2,
            /* preEqInUse = */ true,
            /* preEqBandCount = */ stageBandCount,
            /* mbcInUse = */ false, // 0% Multiband Compression!
            /* mbcBandCount = */ 0,
            /* postEqInUse = */ dualStage,
            /* postEqBandCount = */ if (dualStage) stageBandCount else 0,
            /* limiterInUse = */ true
        )
            .setPreferredFrameDuration(preferredFrameDurationMs)
            .build()

        return DynamicsProcessing(1000, sessionId, config)
    }

    private fun handleAttachFailureLocked(sessionId: Int, packageName: String, t: Throwable) {
        if (sessionId == 0) {
            globalMixBlockedByOem = true
            Log.w(tag, "OEM blocks DynamicsProcessing on Global Session 0; per-app & ADB DUMP sessions active.")
        } else {
            Log.e(tag, "Failed attaching DynamicsProcessing to session=$sessionId ($packageName)", t)
            _telemetry.value = _telemetry.value.copy(lastError = t.message)
        }
    }

    private fun applyLatestComputationToSessionLocked(sessionId: Int, forceFullPush: Boolean) {
        val holder = sessions[sessionId] ?: return
        val computed = latestComputation ?: BiquadDspMath.computeStereoDynamicsSpecs(
            left = latestState.leftChannel,
            right = latestState.rightChannel,
            mode = latestState.eqMode,
            smoothnessQMultiplier = latestState.smoothnessQMultiplier,
            autoPreampHeadroom = latestState.autoPreampHeadroom,
            headroomMarginDb = latestState.headroomMarginDb,
            sampleRateHz = holder.streamSampleRateHz.toDouble(),
            dualStageStaggered = holder.dualStageActive
        )
        pushSpecDiffToHolderLocked(holder, computed.first, computed.second, latestState, forceFullPush)
    }

    /**
     * Diff-only Binder IPC updater: pushes ONLY changed bands (>= 0.04 dB) to prevent
     * audioserver audio-thread lock contention and zipper crackles.
     */
    private fun pushSpecDiffToHolderLocked(
        holder: SessionHolder,
        leftSpec: BiquadDspMath.EffectiveChannelComputation,
        rightSpec: BiquadDspMath.EffectiveChannelComputation,
        state: StereoEqState,
        forceFullPush: Boolean
    ) {
        try {
            // 1. Update InputGain FIRST when reducing headroom (prevents transient clip before EQ boost!)
            val inL = leftSpec.effectiveInputGainDb
            val inR = rightSpec.effectiveInputGainDb
            val reducingHeadroom = (!holder.lastInputGainL.isNaN() && inL < holder.lastInputGainL) ||
                (!holder.lastInputGainR.isNaN() && inR < holder.lastInputGainR)

            if (reducingHeadroom) {
                pushInputGainsIfChanged(holder, inL, inR, forceFullPush)
            }

            // 2. Push ONLY PreEQ bands whose gain changed >= 0.04 dB
            for (i in 0 until stageBandCount) {
                val targetPreL = leftSpec.preEqBands[i].gainDb
                val cutoffPreL = leftSpec.preEqBands[i].cutoffFreqHz
                if (forceFullPush || abs(targetPreL - holder.lastPreGainsL[i]) >= 0.04f) {
                    val b = holder.preEqLeft.getBand(i)
                    b.isEnabled = true
                    b.cutoffFrequency = cutoffPreL
                    b.gain = targetPreL
                    holder.dp.setPreEqBandByChannelIndex(0, i, b)
                    holder.lastPreGainsL[i] = targetPreL
                }

                val targetPreR = rightSpec.preEqBands[i].gainDb
                val cutoffPreR = rightSpec.preEqBands[i].cutoffFreqHz
                if (forceFullPush || abs(targetPreR - holder.lastPreGainsR[i]) >= 0.04f) {
                    val b = holder.preEqRight.getBand(i)
                    b.isEnabled = true
                    b.cutoffFrequency = cutoffPreR
                    b.gain = targetPreR
                    holder.dp.setPreEqBandByChannelIndex(1, i, b)
                    holder.lastPreGainsR[i] = targetPreR
                }
            }

            // 3. Push ONLY PostEQ staggered bands that changed >= 0.04 dB (when dual-stage active)
            if (holder.dualStageActive && holder.postEqLeft != null && holder.postEqRight != null) {
                for (i in 0 until stageBandCount) {
                    val targetPostL = leftSpec.postEqBands[i].gainDb
                    val cutoffPostL = leftSpec.postEqBands[i].cutoffFreqHz
                    if (forceFullPush || abs(targetPostL - holder.lastPostGainsL[i]) >= 0.04f) {
                        val b = holder.postEqLeft.getBand(i)
                        b.isEnabled = true
                        b.cutoffFrequency = cutoffPostL
                        b.gain = targetPostL
                        holder.dp.setPostEqBandByChannelIndex(0, i, b)
                        holder.lastPostGainsL[i] = targetPostL
                    }

                    val targetPostR = rightSpec.postEqBands[i].gainDb
                    val cutoffPostR = rightSpec.postEqBands[i].cutoffFreqHz
                    if (forceFullPush || abs(targetPostR - holder.lastPostGainsR[i]) >= 0.04f) {
                        val b = holder.postEqRight.getBand(i)
                        b.isEnabled = true
                        b.cutoffFrequency = cutoffPostR
                        b.gain = targetPostR
                        holder.dp.setPostEqBandByChannelIndex(1, i, b)
                        holder.lastPostGainsR[i] = targetPostR
                    }
                }
            }

            // 4. If increasing headroom (making louder), apply InputGain AFTER EQ bands drop
            if (!reducingHeadroom) {
                pushInputGainsIfChanged(holder, inL, inR, forceFullPush)
            }

            // 5. Update optional soft safety limiter only when toggled
            if (forceFullPush || holder.lastLimiterEnabled != state.safetyCeilingLimiter) {
                holder.dp.setLimiterAllChannelsTo(buildSafetyLimiter(state.safetyCeilingLimiter))
                holder.lastLimiterEnabled = state.safetyCeilingLimiter
            }

            // 6. Update master enable state only when toggled
            if (forceFullPush || holder.lastEnabled != state.masterEnabled) {
                holder.dp.enabled = state.masterEnabled
                holder.lastEnabled = state.masterEnabled
            }
        } catch (t: Throwable) {
            Log.w(tag, "Error pushing diff gains to session ${holder.sessionId}: ${t.message}")
        }
    }

    private fun pushInputGainsIfChanged(
        holder: SessionHolder,
        inL: Float,
        inR: Float,
        force: Boolean
    ) {
        if (force || holder.lastInputGainL.isNaN() || abs(inL - holder.lastInputGainL) >= 0.03f) {
            holder.dp.setInputGainbyChannel(0, inL)
            holder.lastInputGainL = inL
        }
        if (force || holder.lastInputGainR.isNaN() || abs(inR - holder.lastInputGainR) >= 0.03f) {
            holder.dp.setInputGainbyChannel(1, inR)
            holder.lastInputGainR = inR
        }
    }

    private fun buildSafetyLimiter(enabled: Boolean): DynamicsProcessing.Limiter {
        // When enabled == false (default), Limiter stage is completely bypassed -> 0% compression!
        // When enabled == true, uses gentle transparent soft-knee mastering ceiling (-0.8 dBFS).
        return DynamicsProcessing.Limiter(
            /* inUse = */ true,
            /* enabled = */ enabled,
            /* linkGroup = */ 0,
            /* attackTime = */ 2.0f,
            /* releaseTime = */ 120.0f,
            /* ratio = */ 4.0f,
            /* threshold = */ -0.8f,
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
        val hasDedicatedPerApp = sessions.keys.any { it > 0 }
        val list = sessions.values
            .sortedBy { it.sessionId }
            .map { holder ->
                ActiveAudioSessionInfo(
                    sessionId = holder.sessionId,
                    packageName = holder.packageName,
                    appLabel = holder.appLabel,
                    isAttached = true,
                    source = holder.source,
                    streamSampleRateHz = holder.streamSampleRateHz,
                    openedAtMillis = holder.openedAtMillis
                )
            }
        _telemetry.value = _telemetry.value.copy(
            attachedSessions = list,
            globalMixAttached = sessions.containsKey(0),
            globalMixSuspendedForPerApp = hasDedicatedPerApp && latestState.globalMixFallback,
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
        pendingUpdateJob?.cancel()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        for (sid in sessions.keys.toList()) {
            releaseSessionLocked(sid)
        }
    }
}
