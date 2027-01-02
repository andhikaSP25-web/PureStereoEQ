package com.purestereo.eq.audio

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import com.purestereo.eq.model.ActiveAudioSessionInfo
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.OutputDeviceProfile
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.service.DumpedAudioSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs

@Immutable
data class EngineTelemetry(
    val sampleRateHz: Int = 48000,
    val framesPerBuffer: Int = 256,
    val activeFftBlockSize: Int = FftBlockSize.FAST_2048.samples,
    val requestedFftBlockSize: Int = FftBlockSize.FAST_2048.samples,
    val activeStageMode: StageResolutionMode = StageResolutionMode.SINGLE_32,
    val attachedSessions: List<ActiveAudioSessionInfo> = emptyList(),
    val primarySessionId: Int = 0,
    val globalMixAttached: Boolean = false,
    val isPureGlobalMode: Boolean = false,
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
        deviceKey = OutputRouteCategory.SPEAKER.routeKey,
        displayName = "Speaker HP",
        routeType = "Speaker HP",
        sampleRateHz = 48000,
        routeCategory = OutputRouteCategory.SPEAKER
    ),
    val lastError: String? = null
) {
    val isFftClampedByOs: Boolean
        get() = attachedSessions.isNotEmpty() && activeFftBlockSize < requestedFftBlockSize
}

/**
 * Studio-Grade Android Global Dual-Channel Cascade Equalizer Engine (v3.0).
 *
 * Uses up to 3 staggered 32-band in-FFT stages (`PreEQ 32 + Static-Linear MBC 32 (ratio=1.0) + PostEQ 32`)
 * = 94 independent 1/9-octave frequency steps per channel (Left Ch 0 & Right Ch 1), paired with
 * configurable 2048..16384-sample FFT block alignment for clean, uncompressed playback.
 */
class DualChannelDynamicsEngine(
    private val appContext: Context
) {
    private val tag = "DualChannelDynamics"
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val dspDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Throwable) {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Throwable) {
                }
            }
            runnable.run()
        }, "EqualizerSP-DSP").apply {
            isDaemon = true
        }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + dspDispatcher)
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
        var lastExtendedLowGridActive: Boolean = false,
        var lastReclaimElapsedMs: Long = 0L,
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
    @Volatile
    private var hardwareSampleRateHz: Int = 48000
    private var lastBuiltBlockSize: Int = FftBlockSize.FAST_2048.samples
    private var lastBuiltStageMode: StageResolutionMode = StageResolutionMode.SINGLE_32

    private var pendingUpdateJob: Job? = null
    private var deviceRefreshFollowUpJob: Job? = null
    private var latestComputation: Pair<BiquadDspMath.EffectiveChannelComputation, BiquadDspMath.EffectiveChannelComputation>? = null

    private val _telemetry = MutableStateFlow(EngineTelemetry())
    val telemetry: StateFlow<EngineTelemetry> = _telemetry.asStateFlow()

    private val _outputDeviceChanged = MutableStateFlow<OutputDeviceProfile?>(null)
    val outputDeviceChanged: StateFlow<OutputDeviceProfile?> = _outputDeviceChanged.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshHardwareAudioInfo()
            scheduleDelayedHardwareRecheck()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshHardwareAudioInfo()
            scheduleDelayedHardwareRecheck()
        }
    }

    private fun scheduleDelayedHardwareRecheck() {
        deviceRefreshFollowUpJob?.cancel()
        deviceRefreshFollowUpJob = scope.launch {
            delay(260L)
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
        val newHardwareSr = outDevice.sampleRateHz.takeIf { it in 8000..384000 } ?: sampleRate
        hardwareSampleRateHz = newHardwareSr

        val activeAdbSessionSr = sessions.values
            .filter { it.sessionId > 0 && it.source == "ADB DUMP" && it.streamSampleRateHz in 8000..384000 }
            .maxByOrNull { it.openedAtMillis }
            ?.streamSampleRateHz
        val effectiveSr = activeAdbSessionSr ?: newHardwareSr

        val hasDriftedSession = sessions.values.any { holder ->
            (holder.sessionId == 0 || holder.source != "ADB DUMP") &&
                holder.streamSampleRateHz != newHardwareSr
        }

        val prevDevice = _telemetry.value.outputDevice
        _telemetry.value = _telemetry.value.copy(
            sampleRateHz = effectiveSr,
            framesPerBuffer = frames,
            outputDevice = outDevice
        )
        if (prevDevice.routeCategory != outDevice.routeCategory || prevDevice.deviceKey != outDevice.deviceKey) {
            _outputDeviceChanged.value = outDevice
        }
        if (hasDriftedSession && latestState.masterEnabled) {
            scope.launch { applyStateNow(latestState) }
        }
    }

    private fun classifyExternalOutputCategory(type: Int): Pair<OutputRouteCategory, Int>? {
        return when {
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                type == AudioDeviceInfo.TYPE_USB_ACCESSORY -> OutputRouteCategory.USB to 1
            type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                type == AudioDeviceInfo.TYPE_HEARING_AID ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (type == AudioDeviceInfo.TYPE_BLE_HEADSET || type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST) -> OutputRouteCategory.BLUETOOTH to 2
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                type == AudioDeviceInfo.TYPE_LINE_ANALOG -> OutputRouteCategory.WIRED to 3
            else -> null
        }
    }

    private fun detectActiveOutputDevice(defaultSampleRate: Int): OutputDeviceProfile {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        var bestExternal: AudioDeviceInfo? = null
        var bestCategory: OutputRouteCategory? = null
        var bestPriority = Int.MAX_VALUE

        for (info in outputs) {
            val classified = classifyExternalOutputCategory(info.type) ?: continue
            if (classified.second < bestPriority) {
                bestPriority = classified.second
                bestCategory = classified.first
                bestExternal = info
            }
        }

        val external = bestExternal
        val category = bestCategory
        if (external != null && category != null) {
            val routeType = category.label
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
            val slug = rawName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
            val safeKey = if (slug.isNotBlank()) "${category.routeKey}_$slug" else category.routeKey
            return OutputDeviceProfile(
                deviceKey = safeKey,
                displayName = friendly,
                routeType = routeType,
                sampleRateHz = defaultSampleRate.coerceAtMost(maxRate),
                routeCategory = category
            )
        }

        return OutputDeviceProfile(
            deviceKey = OutputRouteCategory.SPEAKER.routeKey,
            displayName = "Speaker HP",
            routeType = OutputRouteCategory.SPEAKER.label,
            sampleRateHz = defaultSampleRate,
            routeCategory = OutputRouteCategory.SPEAKER
        )
    }

    private fun isPureGlobalModeLocked(): Boolean {
        return latestState.globalMixFallback && !globalMixBlockedByOem
    }

    fun isPureGlobalOutputActive(): Boolean {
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
            // In Pure Global Output mode, all audio already flows through continuous Session 0
            // without per-app session attach/detach churn (prevents crackle/stutter on seek & pause).
            if (isPureGlobalOutputActive()) {
                if (sessions.containsKey(0) || !latestState.masterEnabled) return
                scope.launch {
                    engineMutex.withLock {
                        reconcileGlobalMixExclusivityLocked()
                        publishTelemetryLocked()
                    }
                }
                return
            }
        }
        scope.launch {
            engineMutex.withLock {
                if (sessionId > 0 && isPureGlobalModeLocked()) {
                    reconcileGlobalMixExclusivityLocked()
                    publishTelemetryLocked()
                    return@withLock
                }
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
        // Fast path: in Pure Global Output mode, never lock or disturb Session 0 when an app closes/pauses.
        if (isPureGlobalOutputActive() && !sessions.containsKey(sessionId)) return
        scope.launch {
            engineMutex.withLock {
                releaseSessionLocked(sessionId)
                reconcileGlobalMixExclusivityLocked()
                publishTelemetryLocked()
            }
        }
    }

    fun syncAdbDumpedSessions(dumped: List<DumpedAudioSession>) {
        if (isPureGlobalOutputActive() && sessions.keys.none { it > 0 } &&
            (sessions.containsKey(0) || !latestState.masterEnabled)
        ) {
            return
        }
        scope.launch {
            syncAdbDumpedSessionsAndAwait(dumped)
        }
    }

    suspend fun syncAdbDumpedSessionsAndAwait(dumped: List<DumpedAudioSession>): List<ActiveAudioSessionInfo> {
        return engineMutex.withLock {
            if (isPureGlobalModeLocked()) {
                val hadPerApp = sessions.keys.any { it > 0 }
                val hadGlobal = sessions.containsKey(0)
                reconcileGlobalMixExclusivityLocked()
                if (hadPerApp || hadGlobal != sessions.containsKey(0)) {
                    publishTelemetryLocked()
                }
                return@withLock _telemetry.value.attachedSessions
            }

            val activeIds = dumped.map { it.sessionId }.toSet()

            val toRemove = knownAppSessions.entries
                .filter { (sid, meta) -> meta.source == "ADB DUMP" && sid !in activeIds }
                .map { it.key }
            for (sid in toRemove) {
                knownAppSessions.remove(sid)
                releaseSessionLocked(sid)
            }

            var changed = toRemove.isNotEmpty()
            for (item in dumped) {
                val existing = sessions[item.sessionId]
                val srChanged = existing != null && item.sampleRateHz in 8000..384000 &&
                    existing.streamSampleRateHz != item.sampleRateHz
                if (srChanged) releaseSessionLocked(item.sessionId)

                if (!sessions.containsKey(item.sessionId)) {
                    knownAppSessions[item.sessionId] = KnownSessionMeta(
                        packageName = item.packageName,
                        source = "ADB DUMP",
                        sampleRateHz = item.sampleRateHz
                    )
                    attachSessionLocked(item.sessionId, item.packageName, "ADB DUMP", item.sampleRateHz)
                    applyLatestComputationToSessionLocked(item.sessionId, forceFullPush = true)
                    changed = true
                }
            }

            if (changed) {
                reconcileGlobalMixExclusivityLocked()
                publishTelemetryLocked()
            }
            _telemetry.value.attachedSessions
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

    private fun resolveEffectiveRequestedBlockSize(state: StereoEqState): Int {
        val needsSubBassResolution = BiquadDspMath.needsExtendedLowGrid(
            state.subsonicEnabled,
            state.leftChannel,
            state.rightChannel
        )
        return if (needsSubBassResolution) {
            kotlin.math.max(state.fftBlockSize.samples, BiquadDspMath.SUBSONIC_MIN_FFT_BLOCK)
        } else {
            state.fftBlockSize.samples
        }
    }

    private suspend fun applyStateNow(state: StereoEqState) {
        engineMutex.withLock {
            val requestedBlockSize = resolveEffectiveRequestedBlockSize(state)
            val currentHardwareSr = hardwareSampleRateHz
            val blockOrStageChanged =
                requestedBlockSize != lastBuiltBlockSize ||
                    state.stageResolutionMode != lastBuiltStageMode

            val driftedSessions = if (blockOrStageChanged) {
                emptyList()
            } else {
                sessions.values.filter { holder ->
                    (holder.sessionId == 0 || holder.source != "ADB DUMP") &&
                        holder.streamSampleRateHz != currentHardwareSr
                }
            }

            if (blockOrStageChanged) {
                lastBuiltBlockSize = requestedBlockSize
                lastBuiltStageMode = state.stageResolutionMode
                rebuildAllSessionsLocked()
            } else if (driftedSessions.isNotEmpty()) {
                for (drifted in driftedSessions) {
                    Log.i(
                        tag,
                        "Auto-resyncing session=${drifted.sessionId} sample rate ${drifted.streamSampleRateHz}Hz -> ${currentHardwareSr}Hz"
                    )
                    releaseSessionLocked(drifted.sessionId)
                    if (drifted.sessionId > 0 && knownAppSessions.containsKey(drifted.sessionId)) {
                        knownAppSessions[drifted.sessionId] = KnownSessionMeta(
                            packageName = drifted.packageName,
                            source = drifted.source,
                            sampleRateHz = currentHardwareSr
                        )
                    }
                    attachSessionLocked(drifted.sessionId, drifted.packageName, drifted.source, currentHardwareSr)
                }
            }

            val structuralChange = blockOrStageChanged || driftedSessions.isNotEmpty()

            reconcileGlobalMixExclusivityLocked()

            if (!isPureGlobalModeLocked()) {
                for ((sid, meta) in knownAppSessions) {
                    if (!sessions.containsKey(sid)) {
                        val attachSr = if (meta.source == "ADB DUMP") meta.sampleRateHz else currentHardwareSr
                        attachSessionLocked(sid, meta.packageName, meta.source, attachSr)
                    }
                }
                reconcileGlobalMixExclusivityLocked()
            }

            val sr = resolvePrimarySampleRateHzLocked().toDouble()
            val primaryHolder = sessions.values
                .filter { it.sessionId > 0 }
                .maxByOrNull { it.openedAtMillis }
                ?: sessions[0]
            val effectiveStageMode = primaryHolder?.actualStageMode ?: state.stageResolutionMode
            val effectiveBlockSize = primaryHolder?.fftBlockSize ?: requestedBlockSize

            val scaledLeft = state.leftChannel.scaledForDsp(state.eqScalePercent)
            val scaledRight = state.rightChannel.scaledForDsp(state.eqScalePercent)
            val subOn = state.subsonicEnabled
            val subHz = state.subsonicFreqHz.toDouble()

            val computed = BiquadDspMath.computeStereoDynamicsSpecs(
                left = scaledLeft,
                right = scaledRight,
                mode = state.eqMode,
                topology = state.eqTopology,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                autoPreampHeadroom = state.autoPreampHeadroom,
                headroomMarginDb = state.headroomMarginDb,
                sampleRateHz = sr,
                stageMode = effectiveStageMode,
                subsonicEnabled = subOn,
                subsonicFreqHz = subHz,
                fftBlockSize = effectiveBlockSize
            )
            latestComputation = computed
            val (leftSpec, rightSpec) = computed

            val failedSessions = ArrayList<SessionHolder>(2)
            for (holder in sessions.values.toList()) {
                // Recompute specifically if a session fell back to a different stage mode, block size, or sample rate
                val (hLeft, hRight) = if (holder.actualStageMode == effectiveStageMode &&
                    holder.streamSampleRateHz == sr.toInt() &&
                    holder.fftBlockSize == effectiveBlockSize
                ) {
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
                        stageMode = holder.actualStageMode,
                        subsonicEnabled = subOn,
                        subsonicFreqHz = subHz,
                        fftBlockSize = holder.fftBlockSize
                    )
                }
                val ok = pushSpecDiffToHolderLocked(holder, hLeft, hRight, state, forceFullPush = structuralChange)
                if (!ok) failedSessions.add(holder)
            }

            if (failedSessions.isNotEmpty()) {
                for (dead in failedSessions) {
                    Log.w(tag, "Auto-healing invalidated DP handle on session=${dead.sessionId}")
                    releaseSessionLocked(dead.sessionId)
                    val healSr = if (dead.sessionId == 0 || dead.source != "ADB DUMP") {
                        hardwareSampleRateHz
                    } else {
                        dead.streamSampleRateHz
                    }
                    attachSessionLocked(dead.sessionId, dead.packageName, dead.source, healSr)
                }
            }

            _telemetry.value = _telemetry.value.copy(
                sampleRateHz = sr.toInt(),
                activeFftBlockSize = effectiveBlockSize,
                requestedFftBlockSize = requestedBlockSize,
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
     * Periodic anti-kill & priority watchdog invoked by the Foreground Service:
     * ensures attached DynamicsProcessing instances were not silently disabled or preempted
     * by OEM audio managers, Bluetooth handoffs, or audioserver resets.
     */
    fun verifyAttachedSessionsHealthy() {
        val state = latestState
        if (!state.masterEnabled) return
        scope.launch {
            engineMutex.withLock {
                if (!latestState.masterEnabled) return@withLock
                reconcileGlobalMixExclusivityLocked()
                val nowMs = SystemClock.elapsedRealtime()
                val currentHardwareSr = hardwareSampleRateHz
                var changed = false
                for (holder in sessions.values.toList()) {
                    try {
                        val dpEnabled = holder.dp.enabled
                        val hasControl = holder.dp.hasControl()
                        val sampleRateDrifted = (holder.sessionId == 0 || holder.source != "ADB DUMP") &&
                            holder.streamSampleRateHz != currentHardwareSr
                        if (sampleRateDrifted) {
                            Log.i(tag, "Watchdog resyncing session=${holder.sessionId} sample rate ${holder.streamSampleRateHz}Hz -> ${currentHardwareSr}Hz")
                            releaseSessionLocked(holder.sessionId)
                            attachSessionLocked(holder.sessionId, holder.packageName, holder.source, currentHardwareSr)
                            changed = true
                        } else if (!hasControl && nowMs - holder.lastReclaimElapsedMs >= 2000L) {
                            Log.w(tag, "Reclaiming DSP priority control on session=${holder.sessionId}")
                            releaseSessionLocked(holder.sessionId)
                            val reclaimSr = if (holder.sessionId == 0 || holder.source != "ADB DUMP") currentHardwareSr else holder.streamSampleRateHz
                            attachSessionLocked(holder.sessionId, holder.packageName, holder.source, reclaimSr)
                            sessions[holder.sessionId]?.lastReclaimElapsedMs = nowMs
                            changed = true
                        } else if (!dpEnabled) {
                            holder.dp.enabled = true
                            holder.lastEnabled = true
                            applyLatestComputationToSessionLocked(holder.sessionId, forceFullPush = true)
                        }
                    } catch (t: Throwable) {
                        Log.w(tag, "Dead DP session=${holder.sessionId} detected during health check: ${t.message}")
                        releaseSessionLocked(holder.sessionId)
                        val recoverSr = if (holder.sessionId == 0 || holder.source != "ADB DUMP") currentHardwareSr else holder.streamSampleRateHz
                        attachSessionLocked(holder.sessionId, holder.packageName, holder.source, recoverSr)
                        changed = true
                    }
                }
                if (changed) {
                    val primaryHolder = sessions.values
                        .filter { it.sessionId > 0 }
                        .maxByOrNull { it.openedAtMillis }
                        ?: sessions[0]
                    val requestedBlockSize = resolveEffectiveRequestedBlockSize(latestState)
                    _telemetry.value = _telemetry.value.copy(
                        sampleRateHz = resolvePrimarySampleRateHzLocked(),
                        activeFftBlockSize = primaryHolder?.fftBlockSize ?: requestedBlockSize,
                        requestedFftBlockSize = requestedBlockSize,
                        activeStageMode = primaryHolder?.actualStageMode ?: latestState.stageResolutionMode
                    )
                    publishTelemetryLocked()
                }
            }
        }
    }

    /**
     * Rebuilds and re-attaches active DynamicsProcessing handles once a phone or VoIP
     * (WhatsApp/Telegram/etc.) call finishes and Android restores the media audio route.
     */
    fun recoverAfterVoiceCall() {
        refreshHardwareAudioInfo()
        if (!latestState.masterEnabled) return
        scope.launch {
            engineMutex.withLock {
                if (!latestState.masterEnabled) return@withLock
                Log.i(tag, "Recovering DSP sessions after voice call ended (sr=${hardwareSampleRateHz}Hz)")
                if (sessions.isNotEmpty()) {
                    rebuildAllSessionsLocked()
                }
                reconcileGlobalMixExclusivityLocked()
            }
            applyStateNow(latestState)
        }
    }

    private fun reconcileGlobalMixExclusivityLocked() {
        if (isPureGlobalModeLocked()) {
            // Pure Global Output mode: detach any per-app sessions so ALL audio flows through
            // one continuous Session 0 mix without session teardown/recreation clicks on seek/pause.
            for (sid in sessions.keys.toList()) {
                if (sid > 0) {
                    releaseSessionLocked(sid)
                }
            }
            if (latestState.masterEnabled) {
                if (!sessions.containsKey(0)) {
                    attachSessionLocked(0, "android.global.mix", "Output Global", hardwareSampleRateHz)
                }
            } else {
                if (sessions.containsKey(0)) {
                    releaseSessionLocked(0)
                }
            }
            return
        }

        // Fallback / explicit per-app session mode (when Output Global is disabled or blocked by OEM)
        val hasDedicatedPerApp = sessions.keys.any { it > 0 }
        val wantGlobalMix = latestState.globalMixFallback &&
            latestState.masterEnabled &&
            !globalMixBlockedByOem &&
            !hasDedicatedPerApp

        if (wantGlobalMix) {
            if (!sessions.containsKey(0)) {
                attachSessionLocked(0, "android.global.mix", "Output Global", hardwareSampleRateHz)
            }
        } else {
            if (sessions.containsKey(0)) {
                releaseSessionLocked(0)
            }
        }
    }

    private fun rebuildAllSessionsLocked() {
        val currentHardwareSr = hardwareSampleRateHz
        val snapshot = sessions.values.map {
            val targetSr = if (it.sessionId == 0 || it.source != "ADB DUMP") currentHardwareSr else it.streamSampleRateHz
            Triple(it.sessionId, it.packageName, Pair(it.source, targetSr))
        }
        for (sid in sessions.keys.toList()) {
            releaseSessionLocked(sid)
        }
        for ((sid, pkg, extra) in snapshot) {
            if (sid > 0 && extra.first != "ADB DUMP" && knownAppSessions.containsKey(sid)) {
                knownAppSessions[sid] = KnownSessionMeta(pkg, extra.first, extra.second)
            }
            attachSessionLocked(sid, pkg, extra.first, extra.second)
        }
    }

    private fun resolvePrimarySampleRateHzLocked(): Int {
        return sessions.values
            .filter { it.sessionId > 0 && it.source == "ADB DUMP" && it.streamSampleRateHz in 8000..384000 }
            .maxByOrNull { it.openedAtMillis }
            ?.streamSampleRateHz
            ?: hardwareSampleRateHz
    }

    private fun attachSessionLocked(
        sessionId: Int,
        packageName: String,
        source: String,
        streamSampleRateHz: Int
    ) {
        if (sessions.containsKey(sessionId)) return

        val effectiveSr = if (streamSampleRateHz in 8000..384000) streamSampleRateHz else _telemetry.value.sampleRateHz
        val requestedBlockSize = resolveEffectiveRequestedBlockSize(latestState)
        val frameDurationMs = BiquadDspMath.preferredFrameDurationMs(requestedBlockSize, effectiveSr)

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
            // Read back the actual frame duration accepted by the device HAL (Android 15/16 AIDL
            // EffectProxy can silently clamp preferredFrameDuration) so bin cutoffs always match 1:1.
            val actualBlockSize = try {
                BiquadDspMath.resolveActualFftBlockSize(
                    preferredFrameDurationMs = createdDp.config.preferredFrameDuration,
                    sampleRateHz = effectiveSr,
                    fallbackBlockSize = requestedBlockSize
                )
            } catch (_: Throwable) {
                requestedBlockSize
            }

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
                stageMode = actualMode,
                subsonicEnabled = latestState.subsonicEnabled,
                subsonicFreqHz = latestState.subsonicFreqHz.toDouble(),
                fftBlockSize = actualBlockSize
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
            createdDp.setInputGainbyChannel(0, leftSpec.hardwareInputGainDb)
            createdDp.setInputGainbyChannel(1, rightSpec.hardwareInputGainDb)
            createdDp.setLimiterAllChannelsTo(buildSafetyLimiter(latestState.safetyCeilingLimiter))
            createdDp.enabled = latestState.masterEnabled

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

            createdDp.setControlStatusListener { _, controlGranted ->
                if (!controlGranted && latestState.masterEnabled) {
                    scope.launch {
                        delay(350L)
                        engineMutex.withLock {
                            val h = sessions[sessionId] ?: return@withLock
                            val nowMs = SystemClock.elapsedRealtime()
                            if (latestState.masterEnabled && nowMs - h.lastReclaimElapsedMs >= 2000L) {
                                Log.w(tag, "Control preempted on session=$sessionId; reclaiming priority")
                                releaseSessionLocked(sessionId)
                                val reclaimSr = if (sessionId == 0 || h.source != "ADB DUMP") hardwareSampleRateHz else h.streamSampleRateHz
                                attachSessionLocked(sessionId, h.packageName, h.source, reclaimSr)
                                sessions[sessionId]?.lastReclaimElapsedMs = nowMs
                                publishTelemetryLocked()
                            }
                        }
                    }
                }
            }

            val extendedLowGrid = BiquadDspMath.needsExtendedLowGrid(
                latestState.subsonicEnabled,
                latestState.leftChannel,
                latestState.rightChannel
            )
            val appLabel = resolveAppLabel(sessionId, packageName)
            sessions[sessionId] = SessionHolder(
                sessionId = sessionId,
                packageName = packageName,
                appLabel = appLabel,
                source = source,
                streamSampleRateHz = effectiveSr,
                fftBlockSize = actualBlockSize,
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
                lastInputGainL = leftSpec.hardwareInputGainDb,
                lastInputGainR = rightSpec.hardwareInputGainDb,
                lastEnabled = latestState.masterEnabled,
                lastLimiterEnabled = latestState.safetyCeilingLimiter,
                lastExtendedLowGridActive = extendedLowGrid
            )
            Log.i(tag, "Attached $actualMode (${actualMode.steps}-step) DP session=$sessionId ($appLabel) sr=${effectiveSr}Hz block=$actualBlockSize (req=$requestedBlockSize)")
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
     * Places gain strictly in `postGain` (applied directly to FFT bins AFTER the MBC energy detector
     * in AOSP `DPFrequency.cpp`) with `preGain = 0.0f`, `ratio = 1.0f`, `expanderRatio = 1.0f`
     * so high-energy sub-low bands never trip vendor MBC detector limiting or clamping.
     */
    private fun configureLinearMbcBand(
        band: DynamicsProcessing.MbcBand,
        cutoffHz: Float,
        gainDb: Float
    ) {
        band.isEnabled = true
        band.cutoffFrequency = cutoffHz
        band.attackTime = 1.0f
        band.releaseTime = 20.0f
        band.ratio = 1.0f
        band.threshold = 0.0f
        band.kneeWidth = 0.0f
        band.noiseGateThreshold = -120.0f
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

        return try {
            DynamicsProcessing(Int.MAX_VALUE, sessionId, config)
        } catch (_: Throwable) {
            DynamicsProcessing(1000, sessionId, config)
        }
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
            stageMode = holder.actualStageMode,
            subsonicEnabled = latestState.subsonicEnabled,
            subsonicFreqHz = latestState.subsonicFreqHz.toDouble(),
            fftBlockSize = holder.fftBlockSize
        )
        pushSpecDiffToHolderLocked(holder, computed.first, computed.second, latestState, forceFullPush)
    }

    private fun pushSpecDiffToHolderLocked(
        holder: SessionHolder,
        leftSpec: BiquadDspMath.EffectiveChannelComputation,
        rightSpec: BiquadDspMath.EffectiveChannelComputation,
        state: StereoEqState,
        forceFullPush: Boolean
    ): Boolean {
        try {
            val inL = leftSpec.hardwareInputGainDb
            val inR = rightSpec.hardwareInputGainDb
            val extendedLowGrid = BiquadDspMath.needsExtendedLowGrid(
                state.subsonicEnabled,
                state.leftChannel,
                state.rightChannel
            )
            val cutoffGridChanged = holder.lastExtendedLowGridActive != extendedLowGrid ||
                abs(holder.preEqLeft.getBand(0).cutoffFrequency - leftSpec.preEqBands[0].cutoffFreqHz) > 0.05f
            val reducingHeadroom = (!holder.lastInputGainL.isNaN() && inL < holder.lastInputGainL) ||
                (!holder.lastInputGainR.isNaN() && inR < holder.lastInputGainR)

            if (reducingHeadroom) pushInputGainsIfChanged(holder, inL, inR, forceFullPush)

            if (cutoffGridChanged) {
                // Atomic whole-stage push when cutoff frequency grid shifts
                // so per-band cutoff updates never momentarily violate AOSP monotonic ordering.
                for (i in 0 until stageBandCount) {
                    holder.preEqLeft.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = leftSpec.preEqBands[i].cutoffFreqHz
                        gain = leftSpec.preEqBands[i].gainDb
                    }
                    holder.preEqRight.getBand(i).apply {
                        isEnabled = true
                        cutoffFrequency = rightSpec.preEqBands[i].cutoffFreqHz
                        gain = rightSpec.preEqBands[i].gainDb
                    }
                    holder.lastPreGainsL[i] = leftSpec.preEqBands[i].gainDb
                    holder.lastPreGainsR[i] = rightSpec.preEqBands[i].gainDb

                    if (holder.actualStageMode == StageResolutionMode.TRIPLE_94 &&
                        holder.linMbcLeft != null && holder.linMbcRight != null
                    ) {
                        configureLinearMbcBand(holder.linMbcLeft.getBand(i), leftSpec.linearMbcBands[i].cutoffFreqHz, leftSpec.linearMbcBands[i].gainDb)
                        configureLinearMbcBand(holder.linMbcRight.getBand(i), rightSpec.linearMbcBands[i].cutoffFreqHz, rightSpec.linearMbcBands[i].gainDb)
                        holder.lastMbcGainsL[i] = leftSpec.linearMbcBands[i].gainDb
                        holder.lastMbcGainsR[i] = rightSpec.linearMbcBands[i].gainDb
                    }

                    if (holder.postEqLeft != null && holder.postEqRight != null) {
                        holder.postEqLeft.getBand(i).apply {
                            isEnabled = true
                            cutoffFrequency = leftSpec.postEqBands[i].cutoffFreqHz
                            gain = leftSpec.postEqBands[i].gainDb
                        }
                        holder.postEqRight.getBand(i).apply {
                            isEnabled = true
                            cutoffFrequency = rightSpec.postEqBands[i].cutoffFreqHz
                            gain = rightSpec.postEqBands[i].gainDb
                        }
                        holder.lastPostGainsL[i] = leftSpec.postEqBands[i].gainDb
                        holder.lastPostGainsR[i] = rightSpec.postEqBands[i].gainDb
                    }
                }
                holder.dp.setPreEqByChannelIndex(0, holder.preEqLeft)
                holder.dp.setPreEqByChannelIndex(1, holder.preEqRight)
                if (holder.actualStageMode == StageResolutionMode.TRIPLE_94 &&
                    holder.linMbcLeft != null && holder.linMbcRight != null
                ) {
                    holder.dp.setMbcByChannelIndex(0, holder.linMbcLeft)
                    holder.dp.setMbcByChannelIndex(1, holder.linMbcRight)
                }
                if (holder.postEqLeft != null && holder.postEqRight != null) {
                    holder.dp.setPostEqByChannelIndex(0, holder.postEqLeft)
                    holder.dp.setPostEqByChannelIndex(1, holder.postEqRight)
                }
                holder.lastExtendedLowGridActive = extendedLowGrid
            } else {
                // 1. PreEQ diff-only update
                for (i in 0 until stageBandCount) {
                    val gL = leftSpec.preEqBands[i].gainDb
                    if (forceFullPush || abs(gL - holder.lastPreGainsL[i]) >= 0.04f) {
                        val b = holder.preEqLeft.getBand(i)
                        b.isEnabled = true
                        b.cutoffFrequency = leftSpec.preEqBands[i].cutoffFreqHz
                        b.gain = gL
                        holder.dp.setPreEqBandByChannelIndex(0, i, b)
                        holder.lastPreGainsL[i] = gL
                    }
                    val gR = rightSpec.preEqBands[i].gainDb
                    if (forceFullPush || abs(gR - holder.lastPreGainsR[i]) >= 0.04f) {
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
                        if (forceFullPush || abs(gL - holder.lastMbcGainsL[i]) >= 0.04f) {
                            val b = holder.linMbcLeft.getBand(i)
                            configureLinearMbcBand(b, leftSpec.linearMbcBands[i].cutoffFreqHz, gL)
                            holder.dp.setMbcBandByChannelIndex(0, i, b)
                            holder.lastMbcGainsL[i] = gL
                        }
                        val gR = rightSpec.linearMbcBands[i].gainDb
                        if (forceFullPush || abs(gR - holder.lastMbcGainsR[i]) >= 0.04f) {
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
                        if (forceFullPush || abs(gL - holder.lastPostGainsL[i]) >= 0.04f) {
                            val b = holder.postEqLeft.getBand(i)
                            b.isEnabled = true
                            b.cutoffFrequency = leftSpec.postEqBands[i].cutoffFreqHz
                            b.gain = gL
                            holder.dp.setPostEqBandByChannelIndex(0, i, b)
                            holder.lastPostGainsL[i] = gL
                        }
                        val gR = rightSpec.postEqBands[i].gainDb
                        if (forceFullPush || abs(gR - holder.lastPostGainsR[i]) >= 0.04f) {
                            val b = holder.postEqRight.getBand(i)
                            b.isEnabled = true
                            b.cutoffFrequency = rightSpec.postEqBands[i].cutoffFreqHz
                            b.gain = gR
                            holder.dp.setPostEqBandByChannelIndex(1, i, b)
                            holder.lastPostGainsR[i] = gR
                        }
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
            return true
        } catch (t: Throwable) {
            Log.w(tag, "Error pushing diff gains to session ${holder.sessionId}: ${t.message}")
            return false
        }
    }

    private fun pushInputGainsIfChanged(holder: SessionHolder, inL: Float, inR: Float, force: Boolean) {
        if (force || holder.lastInputGainL.isNaN() || abs(inL - holder.lastInputGainL) >= 0.03f) {
            holder.dp.setInputGainbyChannel(0, inL)
            holder.lastInputGainL = inL
        }
        if (force || holder.lastInputGainR.isNaN() || abs(inR - holder.lastInputGainR) >= 0.03f) {
            holder.dp.setInputGainbyChannel(1, inR)
            holder.lastInputGainR = inR
        }
    }

    /**
     * Calibrated true-ceiling safety limiter (OFF by default for pure uncompressed output).
     * Stays 100% transparent below -0.3 dBFS and catches hot peaks cleanly with 0.5 ms attack,
     * 60 ms release, and 20:1 limiting ratio when explicitly enabled by the user.
     */
    private fun buildSafetyLimiter(enabled: Boolean): DynamicsProcessing.Limiter {
        return DynamicsProcessing.Limiter(
            /* inUse = */ true,
            /* enabled = */ enabled,
            /* linkGroup = */ 0,
            /* attackTime = */ SAFETY_LIMITER_ATTACK_MS,
            /* releaseTime = */ SAFETY_LIMITER_RELEASE_MS,
            /* ratio = */ SAFETY_LIMITER_RATIO,
            /* threshold = */ SAFETY_LIMITER_THRESHOLD_DB,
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
        val newestAppSid = sessions.values
            .filter { it.sessionId > 0 }
            .maxByOrNull { it.openedAtMillis }
            ?.sessionId
        val primarySid = newestAppSid ?: if (sessions.containsKey(0)) 0 else 0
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
        val pureGlobal = isPureGlobalModeLocked()
        _telemetry.value = _telemetry.value.copy(
            attachedSessions = list,
            primarySessionId = primarySid,
            globalMixAttached = sessions.containsKey(0),
            isPureGlobalMode = pureGlobal,
            globalMixSuspendedForPerApp = !pureGlobal && hasDedicatedPerApp && latestState.globalMixFallback,
            globalMixSupported = !globalMixBlockedByOem
        )
    }

    private fun resolveAppLabel(sessionId: Int, packageName: String): String {
        if (sessionId == 0) return "Output Global"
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
        deviceRefreshFollowUpJob?.cancel()
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        for (sid in sessions.keys.toList()) {
            releaseSessionLocked(sid)
        }
        try {
            dspDispatcher.close()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val SAFETY_LIMITER_ATTACK_MS = 0.5f
        const val SAFETY_LIMITER_RELEASE_MS = 60.0f
        const val SAFETY_LIMITER_RATIO = 20.0f
        const val SAFETY_LIMITER_THRESHOLD_DB = -0.3f

        fun computeSafetyLimiterSteadyStateOutputDb(inputDb: Double): Double {
            val threshold = SAFETY_LIMITER_THRESHOLD_DB.toDouble()
            if (inputDb <= threshold) return inputDb
            return threshold + (inputDb - threshold) / SAFETY_LIMITER_RATIO.toDouble()
        }
    }
}
