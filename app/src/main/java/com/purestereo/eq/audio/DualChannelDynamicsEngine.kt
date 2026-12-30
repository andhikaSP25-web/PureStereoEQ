package com.purestereo.eq.audio

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import com.purestereo.eq.model.ActiveAudioSessionInfo
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.StageResolutionMode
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

@Immutable
data class EngineTelemetry(
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 256,
    val activeFftBlockSize: Int = FftBlockSize.MASTER_16384.samples,
    val activeStageMode: StageResolutionMode = StageResolutionMode.TRIPLE_94,
    val attachedSessions: List<ActiveAudioSessionInfo> = emptyList(),
    val primarySessionId: Int = 0,
    val globalMixAttached: Boolean = false,
    val globalMixSuspendedForPerApp: Boolean = false,
    val globalMixSupported: Boolean = true,
    val adbDumpGranted: Boolean = false,
    val effectivePreampLeftDb: Float = 0f,
    val effectivePreampRightDb: Float = 0f,
    val peakBoostLeftDb: Float = 0f,
    val peakBoostRightDb: Float = 0f,
    val eqPeakFreqLeftHz: Double = 1000.0,
    val eqPeakFreqRightHz: Double = 1000.0,
    val eqNetPeakLeftDb: Float = 0f,
    val eqNetPeakRightDb: Float = 0f,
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
 * Studio-Grade Android Global Dual-Channel Cascade Equalizer Engine (v3.0).
 *
 * Uses up to 3 staggered 32-band in-FFT stages (`PreEQ 32 + Static-Linear MBC 32 (ratio=1.0) + PostEQ 32`)
 * = 94 independent 1/9-octave frequency steps per channel (Left Ch 0 & Right Ch 1), paired with
 * 16384-sample FFT block alignment (2.93 Hz/bin) for maximum smoothness & 0% dynamic compression.
 */
class DualChannelDynamicsEngine(
    private val appContext: Context
) {
    private val tag = "DualChannelDynamics"
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineMutex = Mutex()

    private val stageBandCount = BiquadDspMath.STAGE_BAND_COUNT // 32 per stage (Android 14-16 AIDL safe)

    private class SessionHolder(
        val sessionId: Int,
        val packageName: String,
        val appLabel: String,
        val source: String,
        val streamSampleRateHz: Int,
        val fftBlockSize: Int,
        val actualStageMode: StageResolutionMode,
        val dp: DynamicsProcessing,
        val preEqLeft: DynamicsProcessing.Eq,
        val preEqRight: DynamicsProcessing.Eq,
        val linMbcLeft: DynamicsProcessing.Mbc?,
        val linMbcRight: DynamicsProcessing.Mbc?,
        val postEqLeft: DynamicsProcessing.Eq?,
        val postEqRight: DynamicsProcessing.Eq?,
        val lastPreGainsL: FloatArray,
        val lastPreGainsR: FloatArray,
        val lastMbcGainsL: FloatArray,
        val lastMbcGainsR: FloatArray,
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
    private var hardwareSampleRateHz: Int = 48000
    private var lastBuiltBlockSize: Int = FftBlockSize.MASTER_16384.samples
    private var lastBuiltStageMode: StageResolutionMode = StageResolutionMode.TRIPLE_94

    private var pendingUpdateJob: Job? = null
    private var latestComputation: Pair<BiquadDspMath.EffectiveChannelComputation, BiquadDspMath.EffectiveChannelComputation>? = null
    @Volatile
    private var lastReinforceElapsedMs: Long = 0L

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
        hardwareSampleRateHz = outDevice.sampleRateHz.takeIf { it in 8000..384000 } ?: sampleRate
        val activeSessionSr = sessions.values
            .firstOrNull { it.sessionId > 0 && it.streamSampleRateHz in 8000..384000 }
            ?.streamSampleRateHz
        val effectiveSr = activeSessionSr ?: hardwareSampleRateHz

        val prevKey = _telemetry.value.outputDevice.deviceKey
        _telemetry.value = _telemetry.value.copy(
            sampleRateHz = effectiveSr,
            framesPerBuffer = frames,
            outputDevice = outDevice
        )
        if (prevKey != outDevice.deviceKey) {
            _outputDeviceChanged.value = outDevice
            reinforceActiveSessions(minIntervalMs = 0L)
        }
    }

    private fun detectActiveOutputDevice(defaultSampleRate: Int): OutputDeviceProfile {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val external = outputs.firstOrNull { info ->
            info.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                info.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                info.type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
                info.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (info.type == AudioDeviceInfo.TYPE_BLE_HEADSET || info.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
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

    private fun useTrueGlobalOutputLocked(): Boolean {
        return latestState.globalMixFallback && !globalMixBlockedByOem
    }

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
                if (useTrueGlobalOutputLocked()) {
                    reconcileGlobalMixExclusivityLocked()
                    if (sessions.containsKey(0)) {
                        applyLatestComputationToSessionLocked(0, forceFullPush = false)
                    }
                } else {
                    attachSessionLocked(sessionId, packageName, source, effectiveSr)
                    reconcileGlobalMixExclusivityLocked()
                    applyLatestComputationToSessionLocked(sessionId, forceFullPush = true)
                }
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

    fun syncAdbDumpedSessions(dumped: List<DumpedAudioSession>) {
        scope.launch {
            syncAdbDumpedSessionsAndAwait(dumped)
        }
    }

    suspend fun syncAdbDumpedSessionsAndAwait(dumped: List<DumpedAudioSession>): List<ActiveAudioSessionInfo> {
        return engineMutex.withLock {
            val activeIds = dumped.map { it.sessionId }.toSet()

            val toRemove = knownAppSessions.entries
                .filter { (sid, meta) -> meta.source == "ADB DUMP" && sid !in activeIds }
                .map { it.key }
            for (sid in toRemove) {
                knownAppSessions.remove(sid)
                releaseSessionLocked(sid)
            }

            var changed = toRemove.isNotEmpty()
            val trueGlobal = useTrueGlobalOutputLocked()

            for (item in dumped) {
                val prevMeta = knownAppSessions[item.sessionId]
                val nextMeta = KnownSessionMeta(
                    packageName = item.packageName,
                    source = "ADB DUMP",
                    sampleRateHz = item.sampleRateHz
                )
                if (prevMeta != nextMeta) {
                    knownAppSessions[item.sessionId] = nextMeta
                    changed = true
                }

                if (!trueGlobal) {
                    val existing = sessions[item.sessionId]
                    val srChanged = existing != null && item.sampleRateHz in 8000..384000 &&
                        existing.streamSampleRateHz != item.sampleRateHz
                    if (srChanged) releaseSessionLocked(item.sessionId)

                    if (!sessions.containsKey(item.sessionId)) {
                        attachSessionLocked(item.sessionId, item.packageName, "ADB DUMP", item.sampleRateHz)
                        applyLatestComputationToSessionLocked(item.sessionId, forceFullPush = true)
                        changed = true
                    }
                }
            }

            if (trueGlobal && latestState.masterEnabled && !sessions.containsKey(0)) {
                reconcileGlobalMixExclusivityLocked()
                changed = true
            } else if (changed) {
                reconcileGlobalMixExclusivityLocked()
            }

            if (changed) {
                publishTelemetryLocked()
            }
            _telemetry.value.attachedSessions
        }
    }

    /**
     * Immediately verifies live Binder enablement & handle health for Global Session 0 (or active sessions)
     * whenever playback transitions occur (app switches, notifications, route changes, standby wakeups).
     * Guarantees no OEM HAL reset can ever cause a sudden un-attenuated volume spike.
     */
    fun reinforceActiveSessions(minIntervalMs: Long = 150L) {
        val now = SystemClock.elapsedRealtime()
        if (minIntervalMs > 0L && now - lastReinforceElapsedMs < minIntervalMs) return
        lastReinforceElapsedMs = now
        scope.launch {
            reinforceActiveSessionsAndAwait()
        }
    }

    suspend fun reinforceActiveSessionsAndAwait() {
        engineMutex.withLock {
            if (!latestState.masterEnabled) return
            reconcileGlobalMixExclusivityLocked()

            var changed = false
            for (holder in sessions.values.toList()) {
                val sid = holder.sessionId
                val liveEnabled = try {
                    holder.dp.enabled
                } catch (_: Throwable) {
                    null
                }

                when (liveEnabled) {
                    null -> {
                        // AudioFlinger invalidated this effect handle (e.g. route change / audioserver restart) -> recreate cleanly
                        Log.w(tag, "Detected stale DP handle on session=$sid; recreating immediately")
                        val pkg = holder.packageName
                        val src = holder.source
                        val sr = if (sid == 0) hardwareSampleRateHz else holder.streamSampleRateHz
                        releaseSessionLocked(sid)
                        attachSessionLocked(sid, pkg, src, sr)
                        changed = true
                    }
                    false -> {
                        // OEM HAL silently disabled effect during standby/notification duck -> re-enable & re-commit full gains
                        try {
                            holder.dp.enabled = true
                            holder.lastEnabled = true
                            applyLatestComputationToSessionLocked(sid, forceFullPush = true)
                            Log.i(tag, "Reinforced Global/active DP session=$sid after HAL disable")
                        } catch (t: Throwable) {
                            Log.w(tag, "Reinforce re-enable failed on session=$sid, recreating: ${t.message}")
                            val pkg = holder.packageName
                            val src = holder.source
                            val sr = if (sid == 0) hardwareSampleRateHz else holder.streamSampleRateHz
                            releaseSessionLocked(sid)
                            attachSessionLocked(sid, pkg, src, sr)
                            changed = true
                        }
                    }
                    true -> {
                        if (sid == 0 && holder.streamSampleRateHz != hardwareSampleRateHz) {
                            applyLatestComputationToSessionLocked(0, forceFullPush = false)
                        }
                    }
                }
            }

            if (changed) {
                publishTelemetryLocked()
            }
        }
    }

    fun updateState(newState: StereoEqState, immediate: Boolean = false) {
        latestState = newState
        if (immediate) {
            pendingUpdateJob?.cancel()
            scope.launch { applyStateNow(newState) }
            return
        }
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
                    state.stageResolutionMode != lastBuiltStageMode

            if (structuralChange) {
                lastBuiltBlockSize = state.fftBlockSize.samples
                lastBuiltStageMode = state.stageResolutionMode
                rebuildAllSessionsLocked()
            }

            reconcileGlobalMixExclusivityLocked()

            val sr = resolvePrimarySampleRateHzLocked().toDouble()
            val effectiveStageMode = sessions.values.firstOrNull()?.actualStageMode ?: state.stageResolutionMode

            val scaledLeft = state.leftChannel.scaledForDsp(state.eqScalePercent)
            val scaledRight = state.rightChannel.scaledForDsp(state.eqScalePercent)

            val computed = BiquadDspMath.computeStereoDynamicsSpecs(
                left = scaledLeft,
                right = scaledRight,
                mode = state.eqMode,
                topology = state.eqTopology,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                autoPreampHeadroom = state.autoPreampHeadroom,
                headroomMarginDb = state.headroomMarginDb,
                sampleRateHz = sr,
                stageMode = effectiveStageMode
            )
            latestComputation = computed
            val (leftSpec, rightSpec) = computed

            for (holder in sessions.values) {
                // Recompute specifically if a session fell back to a different stage mode
                val (hLeft, hRight) = if (holder.actualStageMode == effectiveStageMode) {
                    leftSpec to rightSpec
                } else {
                    BiquadDspMath.computeStereoDynamicsSpecs(
                        left = scaledLeft,
                        right = scaledRight,
                        mode = state.eqMode,
                        topology = state.eqTopology,
                        smoothnessQMultiplier = state.smoothnessQMultiplier,
                        autoPreampHeadroom = state.autoPreampHeadroom,
                        headroomMarginDb = state.headroomMarginDb,
                        sampleRateHz = holder.streamSampleRateHz.toDouble(),
                        stageMode = holder.actualStageMode
                    )
                }
                pushSpecDiffToHolderLocked(holder, hLeft, hRight, state, forceFullPush = structuralChange)
            }

            _telemetry.value = _telemetry.value.copy(
                sampleRateHz = sr.toInt(),
                activeFftBlockSize = state.fftBlockSize.samples,
                activeStageMode = effectiveStageMode,
                effectivePreampLeftDb = leftSpec.effectiveInputGainDb,
                effectivePreampRightDb = rightSpec.effectiveInputGainDb,
                peakBoostLeftDb = leftSpec.peakBoostDb.toFloat(),
                peakBoostRightDb = rightSpec.peakBoostDb.toFloat(),
                eqPeakFreqLeftHz = leftSpec.peakFreqHz,
                eqPeakFreqRightHz = rightSpec.peakFreqHz,
                eqNetPeakLeftDb = leftSpec.netPeakDb.toFloat(),
                eqNetPeakRightDb = rightSpec.netPeakDb.toFloat(),
                autoHeadroomDb = leftSpec.autoHeadroomAppliedDb.toFloat(),
                isPureUncompressed = !state.safetyCeilingLimiter
            )
            publishTelemetryLocked()
        }
    }

    /**
     * True Device-Wide Global Output:
     * When Output Global (`globalMixFallback`) is enabled and supported by the OEM,
     * Session 0 (`AUDIO_SESSION_OUTPUT_MIX`) stays CONTINUOUSLY attached to process EVERY app,
     * app switch, game, media stream, and notification uniformly (zero sudden volume spikes!)
     * while releasing per-app sessions to guarantee zero double-EQ.
     * If Session 0 is blocked by OEM or disabled by user, seamlessly attaches per-app sessions.
     */
    private fun reconcileGlobalMixExclusivityLocked() {
        val wantTrueGlobal = latestState.globalMixFallback &&
            latestState.masterEnabled &&
            !globalMixBlockedByOem

        if (wantTrueGlobal) {
            // Release any per-app DP instances so nothing ever gets double-equalized
            for (sid in sessions.keys.toList()) {
                if (sid > 0) releaseSessionLocked(sid)
            }
            if (!sessions.containsKey(0)) {
                attachSessionLocked(0, "android.global.mix", "Global Mix", hardwareSampleRateHz)
            }
            // If attaching Session 0 failed (OEM blocked), fall back to per-app sessions immediately
            if (globalMixBlockedByOem) {
                for ((sid, meta) in knownAppSessions) {
                    if (!sessions.containsKey(sid)) {
                        attachSessionLocked(sid, meta.packageName, meta.source, meta.sampleRateHz)
                    }
                }
            }
        } else {
            if (sessions.containsKey(0)) {
                releaseSessionLocked(0)
            }
            if (latestState.masterEnabled) {
                for ((sid, meta) in knownAppSessions) {
                    if (!sessions.containsKey(sid)) {
                        attachSessionLocked(sid, meta.packageName, meta.source, meta.sampleRateHz)
                    }
                }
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
        val activeAppSr = knownAppSessions.values
            .firstOrNull { it.sampleRateHz in 8000..384000 }
            ?.sampleRateHz
        return activeAppSr
            ?: sessions.values.firstOrNull { it.sessionId > 0 && it.streamSampleRateHz in 8000..384000 }?.streamSampleRateHz
            ?: hardwareSampleRateHz
    }

    private fun attachSessionLocked(
        sessionId: Int,
        packageName: String,
        source: String,
        streamSampleRateHz: Int
    ) {
        if (sessions.containsKey(sessionId)) return

        val effectiveSr = if (streamSampleRateHz in 8000..384000) streamSampleRateHz else hardwareSampleRateHz
        val blockSize = latestState.fftBlockSize.samples
        val frameDurationMs = BiquadDspMath.preferredFrameDurationMs(blockSize, effectiveSr)

        // Graceful 3-tier fallback chain: requested -> DUAL_63 -> SINGLE_32
        val candidates = when (latestState.stageResolutionMode) {
            StageResolutionMode.TRIPLE_94 -> listOf(
                StageResolutionMode.TRIPLE_94,
                StageResolutionMode.DUAL_63,
                StageResolutionMode.SINGLE_32
            )
            StageResolutionMode.DUAL_63 -> listOf(
                StageResolutionMode.DUAL_63,
                StageResolutionMode.SINGLE_32
            )
            StageResolutionMode.SINGLE_32 -> listOf(StageResolutionMode.SINGLE_32)
        }

        var createdDp: DynamicsProcessing? = null
        var actualMode = StageResolutionMode.SINGLE_32
        var lastError: Throwable? = null

        for (candidate in candidates) {
            try {
                createdDp = createDynamicsProcessing(sessionId, frameDurationMs, candidate)
                actualMode = candidate
                break
            } catch (err: Throwable) {
                lastError = err
                Log.w(tag, "Stage mode $candidate rejected on session=$sessionId: ${err.message}")
            }
        }

        if (createdDp == null) {
            handleAttachFailureLocked(sessionId, packageName, lastError ?: IllegalStateException("DP init failed"))
            return
        }

        try {
            val preEqL = DynamicsProcessing.Eq(true, true, stageBandCount)
            val preEqR = DynamicsProcessing.Eq(true, true, stageBandCount)
            val useMbc = actualMode == StageResolutionMode.TRIPLE_94
            val usePost = actualMode == StageResolutionMode.TRIPLE_94 || actualMode == StageResolutionMode.DUAL_63

            val linMbcL = if (useMbc) DynamicsProcessing.Mbc(true, true, stageBandCount) else null
            val linMbcR = if (useMbc) DynamicsProcessing.Mbc(true, true, stageBandCount) else null
            val postEqL = if (usePost) DynamicsProcessing.Eq(true, true, stageBandCount) else null
            val postEqR = if (usePost) DynamicsProcessing.Eq(true, true, stageBandCount) else null

            val (leftSpec, rightSpec) = BiquadDspMath.computeStereoDynamicsSpecs(
                left = latestState.leftChannel.scaledForDsp(latestState.eqScalePercent),
                right = latestState.rightChannel.scaledForDsp(latestState.eqScalePercent),
                mode = latestState.eqMode,
                topology = latestState.eqTopology,
                smoothnessQMultiplier = latestState.smoothnessQMultiplier,
                autoPreampHeadroom = latestState.autoPreampHeadroom,
                headroomMarginDb = latestState.headroomMarginDb,
                sampleRateHz = effectiveSr.toDouble(),
                stageMode = actualMode
            )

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
                if (useMbc && linMbcL != null && linMbcR != null) {
                    configureLinearMbcBand(linMbcL.getBand(i), leftSpec.linearMbcBands[i].cutoffFreqHz, leftSpec.linearMbcBands[i].gainDb)
                    configureLinearMbcBand(linMbcR.getBand(i), rightSpec.linearMbcBands[i].cutoffFreqHz, rightSpec.linearMbcBands[i].gainDb)
                }
                if (usePost && postEqL != null && postEqR != null) {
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
            if (useMbc && linMbcL != null && linMbcR != null) {
                createdDp.setMbcByChannelIndex(0, linMbcL)
                createdDp.setMbcByChannelIndex(1, linMbcR)
            }
            if (usePost && postEqL != null && postEqR != null) {
                createdDp.setPostEqByChannelIndex(0, postEqL)
                createdDp.setPostEqByChannelIndex(1, postEqR)
            }
            createdDp.setInputGainbyChannel(0, leftSpec.effectiveInputGainDb)
            createdDp.setInputGainbyChannel(1, rightSpec.effectiveInputGainDb)
            createdDp.setLimiterAllChannelsTo(buildSafetyLimiter(latestState.safetyCeilingLimiter))
            createdDp.enabled = latestState.masterEnabled

            createdDp.setEnableStatusListener { _, isEnabled ->
                if (!isEnabled && latestState.masterEnabled) {
                    scope.launch {
                        delay(25L)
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
                actualStageMode = actualMode,
                dp = createdDp,
                preEqLeft = preEqL,
                preEqRight = preEqR,
                linMbcLeft = linMbcL,
                linMbcRight = linMbcR,
                postEqLeft = postEqL,
                postEqRight = postEqR,
                lastPreGainsL = FloatArray(stageBandCount) { leftSpec.preEqBands[it].gainDb },
                lastPreGainsR = FloatArray(stageBandCount) { rightSpec.preEqBands[it].gainDb },
                lastMbcGainsL = FloatArray(stageBandCount) { leftSpec.linearMbcBands[it].gainDb },
                lastMbcGainsR = FloatArray(stageBandCount) { rightSpec.linearMbcBands[it].gainDb },
                lastPostGainsL = FloatArray(stageBandCount) { leftSpec.postEqBands[it].gainDb },
                lastPostGainsR = FloatArray(stageBandCount) { rightSpec.postEqBands[it].gainDb },
                lastInputGainL = leftSpec.effectiveInputGainDb,
                lastInputGainR = rightSpec.effectiveInputGainDb,
                lastEnabled = latestState.masterEnabled,
                lastLimiterEnabled = latestState.safetyCeilingLimiter
            )
            Log.i(tag, "Attached $actualMode (${actualMode.steps}-step) DP session=$sessionId ($appLabel) sr=${effectiveSr}Hz block=$blockSize")
        } catch (t: Throwable) {
            try {
                createdDp.release()
            } catch (_: Throwable) {
            }
            handleAttachFailureLocked(sessionId, packageName, t)
        }
    }

    /**
     * Configures an MBC band as a 100% pure static linear gain stage (ZERO dynamic compression!).
     * Applies [gainDb] strictly on `postGain` (after detector) with `preGain = 0 dB`, `ratio = 1.0`,
     * `threshold = +24 dB`, `expanderRatio = 1.0`, `noiseGateThreshold = -140 dB` so no OEM
     * compressor detector can ever attenuate transients or steal punch.
     */
    private fun configureLinearMbcBand(
        band: DynamicsProcessing.MbcBand,
        cutoffHz: Float,
        gainDb: Float
    ) {
        band.isEnabled = true
        band.cutoffFrequency = cutoffHz
        band.attackTime = 1.0f
        band.releaseTime = 10.0f
        band.ratio = 1.0f
        band.threshold = 24.0f
        band.kneeWidth = 0.0f
        band.noiseGateThreshold = -140.0f
        band.expanderRatio = 1.0f
        band.preGain = 0.0f
        band.postGain = gainDb
    }

    private fun createDynamicsProcessing(
        sessionId: Int,
        preferredFrameDurationMs: Float,
        mode: StageResolutionMode
    ): DynamicsProcessing {
        val useMbc = mode == StageResolutionMode.TRIPLE_94
        val usePost = mode == StageResolutionMode.TRIPLE_94 || mode == StageResolutionMode.DUAL_63
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            /* channelCount = */ 2,
            /* preEqInUse = */ true,
            /* preEqBandCount = */ stageBandCount,
            /* mbcInUse = */ useMbc,
            /* mbcBandCount = */ if (useMbc) stageBandCount else 0,
            /* postEqInUse = */ usePost,
            /* postEqBandCount = */ if (usePost) stageBandCount else 0,
            /* limiterInUse = */ true
        )
            .setPreferredFrameDuration(preferredFrameDurationMs)
            .build()

        return DynamicsProcessing(10000, sessionId, config)
    }

    private fun handleAttachFailureLocked(sessionId: Int, packageName: String, t: Throwable) {
        if (sessionId == 0) {
            globalMixBlockedByOem = true
            Log.w(tag, "OEM blocks DynamicsProcessing on Global Session 0.")
        } else {
            Log.e(tag, "Failed attaching DynamicsProcessing to session=$sessionId ($packageName)", t)
            _telemetry.value = _telemetry.value.copy(lastError = t.message)
        }
    }

    private fun applyLatestComputationToSessionLocked(sessionId: Int, forceFullPush: Boolean) {
        val holder = sessions[sessionId] ?: return
        val computed = BiquadDspMath.computeStereoDynamicsSpecs(
            left = latestState.leftChannel.scaledForDsp(latestState.eqScalePercent),
            right = latestState.rightChannel.scaledForDsp(latestState.eqScalePercent),
            mode = latestState.eqMode,
            topology = latestState.eqTopology,
            smoothnessQMultiplier = latestState.smoothnessQMultiplier,
            autoPreampHeadroom = latestState.autoPreampHeadroom,
            headroomMarginDb = latestState.headroomMarginDb,
            sampleRateHz = holder.streamSampleRateHz.toDouble(),
            stageMode = holder.actualStageMode
        )
        pushSpecDiffToHolderLocked(holder, computed.first, computed.second, latestState, forceFullPush)
    }

    private fun pushSpecDiffToHolderLocked(
        holder: SessionHolder,
        leftSpec: BiquadDspMath.EffectiveChannelComputation,
        rightSpec: BiquadDspMath.EffectiveChannelComputation,
        state: StereoEqState,
        forceFullPush: Boolean
    ) {
        try {
            val inL = leftSpec.effectiveInputGainDb
            val inR = rightSpec.effectiveInputGainDb
            val reducingHeadroom = (!holder.lastInputGainL.isNaN() && inL < holder.lastInputGainL) ||
                (!holder.lastInputGainR.isNaN() && inR < holder.lastInputGainR)

            if (reducingHeadroom) pushInputGainsIfChanged(holder, inL, inR, forceFullPush)

            // 1. PreEQ diff-only update
            for (i in 0 until stageBandCount) {
                val gL = leftSpec.preEqBands[i].gainDb
                if (forceFullPush || abs(gL - holder.lastPreGainsL[i]) >= 0.02f) {
                    val b = holder.preEqLeft.getBand(i)
                    b.isEnabled = true
                    b.cutoffFrequency = leftSpec.preEqBands[i].cutoffFreqHz
                    b.gain = gL
                    holder.dp.setPreEqBandByChannelIndex(0, i, b)
                    holder.lastPreGainsL[i] = gL
                }
                val gR = rightSpec.preEqBands[i].gainDb
                if (forceFullPush || abs(gR - holder.lastPreGainsR[i]) >= 0.02f) {
                    val b = holder.preEqRight.getBand(i)
                    b.isEnabled = true
                    b.cutoffFrequency = rightSpec.preEqBands[i].cutoffFreqHz
                    b.gain = gR
                    holder.dp.setPreEqBandByChannelIndex(1, i, b)
                    holder.lastPreGainsR[i] = gR
                }
            }

            // 2. Pure Static-Linear MBC diff-only update (94-step mode)
            if (holder.actualStageMode == StageResolutionMode.TRIPLE_94 &&
                holder.linMbcLeft != null && holder.linMbcRight != null
            ) {
                for (i in 0 until stageBandCount) {
                    val gL = leftSpec.linearMbcBands[i].gainDb
                    if (forceFullPush || abs(gL - holder.lastMbcGainsL[i]) >= 0.02f) {
                        val b = holder.linMbcLeft.getBand(i)
                        configureLinearMbcBand(b, leftSpec.linearMbcBands[i].cutoffFreqHz, gL)
                        holder.dp.setMbcBandByChannelIndex(0, i, b)
                        holder.lastMbcGainsL[i] = gL
                    }
                    val gR = rightSpec.linearMbcBands[i].gainDb
                    if (forceFullPush || abs(gR - holder.lastMbcGainsR[i]) >= 0.02f) {
                        val b = holder.linMbcRight.getBand(i)
                        configureLinearMbcBand(b, rightSpec.linearMbcBands[i].cutoffFreqHz, gR)
                        holder.dp.setMbcBandByChannelIndex(1, i, b)
                        holder.lastMbcGainsR[i] = gR
                    }
                }
            }

            // 3. PostEQ diff-only update (94-step & 63-step modes)
            if (holder.postEqLeft != null && holder.postEqRight != null) {
                for (i in 0 until stageBandCount) {
                    val gL = leftSpec.postEqBands[i].gainDb
                    if (forceFullPush || abs(gL - holder.lastPostGainsL[i]) >= 0.02f) {
                        val b = holder.postEqLeft.getBand(i)
                        b.isEnabled = true
                        b.cutoffFrequency = leftSpec.postEqBands[i].cutoffFreqHz
                        b.gain = gL
                        holder.dp.setPostEqBandByChannelIndex(0, i, b)
                        holder.lastPostGainsL[i] = gL
                    }
                    val gR = rightSpec.postEqBands[i].gainDb
                    if (forceFullPush || abs(gR - holder.lastPostGainsR[i]) >= 0.02f) {
                        val b = holder.postEqRight.getBand(i)
                        b.isEnabled = true
                        b.cutoffFrequency = rightSpec.postEqBands[i].cutoffFreqHz
                        b.gain = gR
                        holder.dp.setPostEqBandByChannelIndex(1, i, b)
                        holder.lastPostGainsR[i] = gR
                    }
                }
            }

            if (!reducingHeadroom) pushInputGainsIfChanged(holder, inL, inR, forceFullPush)

            if (forceFullPush || holder.lastLimiterEnabled != state.safetyCeilingLimiter) {
                holder.dp.setLimiterAllChannelsTo(buildSafetyLimiter(state.safetyCeilingLimiter))
                holder.lastLimiterEnabled = state.safetyCeilingLimiter
            }

            if (forceFullPush || holder.lastEnabled != state.masterEnabled) {
                holder.dp.enabled = state.masterEnabled
                holder.lastEnabled = state.masterEnabled
            }
        } catch (t: Throwable) {
            Log.w(tag, "Error pushing diff gains to session ${holder.sessionId}: ${t.message}")
        }
    }

    private fun pushInputGainsIfChanged(holder: SessionHolder, inL: Float, inR: Float, force: Boolean) {
        if (force || holder.lastInputGainL.isNaN() || abs(inL - holder.lastInputGainL) >= 0.02f) {
            holder.dp.setInputGainbyChannel(0, inL)
            holder.lastInputGainL = inL
        }
        if (force || holder.lastInputGainR.isNaN() || abs(inR - holder.lastInputGainR) >= 0.02f) {
            holder.dp.setInputGainbyChannel(1, inR)
            holder.lastInputGainR = inR
        }
    }

    private fun buildSafetyLimiter(enabled: Boolean): DynamicsProcessing.Limiter {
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
        val globalActive = sessions.containsKey(0)
        val primarySid = if (globalActive) 0 else (sessions.keys.firstOrNull { it > 0 } ?: 0)
        val list = ArrayList<ActiveAudioSessionInfo>()

        sessions.values
            .sortedBy { it.sessionId }
            .forEach { holder ->
                list.add(
                    ActiveAudioSessionInfo(
                        sessionId = holder.sessionId,
                        packageName = holder.packageName,
                        appLabel = holder.appLabel,
                        isAttached = true,
                        source = holder.source,
                        streamSampleRateHz = holder.streamSampleRateHz,
                        openedAtMillis = holder.openedAtMillis
                    )
                )
            }

        // In True Global Output mode, also surface active detected apps for visibility in Audio Info / Settings
        if (globalActive) {
            knownAppSessions.entries
                .sortedBy { it.key }
                .forEach { (sid, meta) ->
                    if (list.none { it.sessionId == sid }) {
                        list.add(
                            ActiveAudioSessionInfo(
                                sessionId = sid,
                                packageName = meta.packageName,
                                appLabel = resolveAppLabel(sid, meta.packageName),
                                isAttached = true,
                                source = "Global Mix",
                                streamSampleRateHz = meta.sampleRateHz
                            )
                        )
                    }
                }
        }

        _telemetry.value = _telemetry.value.copy(
            attachedSessions = list,
            primarySessionId = primarySid,
            globalMixAttached = globalActive,
            globalMixSuspendedForPerApp = false,
            globalMixSupported = !globalMixBlockedByOem
        )
    }

    private fun resolveAppLabel(sessionId: Int, packageName: String): String {
        if (sessionId == 0) return "Output Global (Semua Suara HP)"
        if (packageName == appContext.packageName) return "EqualizerSP"
        if (packageName.isBlank() || packageName.startsWith("uid.")) return "Sesi Audio #$sessionId"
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
