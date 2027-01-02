package com.purestereo.eq.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.purestereo.eq.AudioScanResult
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.data.BuiltInPresets
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.AppLanguage
import com.purestereo.eq.model.ChannelPassFilterMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.ThemeColorTarget
import com.purestereo.eq.service.AudioPipelineDiagnostics
import com.purestereo.eq.service.EqualizerForegroundService
import com.purestereo.eq.service.HardwareTelemetrySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlin.math.ln
import kotlin.math.roundToInt

@Immutable
data class StereoCurveUiData(
    val leftCurveDb: FloatArray = FloatArray(0),
    val rightCurveDb: FloatArray = FloatArray(0),
    val isIdentical: Boolean = true,
    val leftMuted: Boolean = false,
    val rightMuted: Boolean = false,
    val leftPeakIndex: Int = 0,
    val leftPeakLogNorm: Float = 0.5f,
    val leftPeakFreqHz: Double = 1000.0,
    val leftPeakNetDb: Float = 0f,
    val rightPeakIndex: Int = 0,
    val rightPeakLogNorm: Float = 0.5f,
    val rightPeakFreqHz: Double = 1000.0,
    val rightPeakNetDb: Float = 0f
)

class EqViewModel(application: Application) : AndroidViewModel(application) {

    private val app = PureStereoApp.from(application)
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val repository = app.repository
    val engine = app.engine
    val rtaAnalyzer = app.rtaAnalyzer

    val eqState: StateFlow<StereoEqState> = repository.state
    val telemetry: StateFlow<EngineTelemetry> = engine.telemetry
    val rtaSnapshot: StateFlow<LiveRtaSnapshot> = rtaAnalyzer.snapshot
    val hardwareSnapshot: StateFlow<HardwareTelemetrySnapshot> = app.hardwareMonitor.snapshot
    val deviceBindings: StateFlow<Map<String, String>> = repository.deviceBindings
    val knownBluetoothDevices: StateFlow<Map<String, String>> = repository.knownBluetoothDevices
    val serviceRunning: StateFlow<Boolean> = app.serviceRunning
    val batteryUnrestricted: StateFlow<Boolean> = app.batteryUnrestricted
    val pipelineDiagnostics: StateFlow<AudioPipelineDiagnostics> = app.pipelineDiagnostics

    private var lastSliderVolumeSetAtMs: Long = 0L
    private val _masterVolumePercent = MutableStateFlow(readSystemMediaVolumePercent())
    val masterVolumePercent: StateFlow<Int> = _masterVolumePercent.asStateFlow()

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VOLUME_CHANGED_ACTION) return
            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, AudioManager.STREAM_MUSIC)
            if (streamType != AudioManager.STREAM_MUSIC) return
            if (SystemClock.elapsedRealtime() - lastSliderVolumeSetAtMs > 320L) {
                _masterVolumePercent.value = readSystemMediaVolumePercent()
            }
        }
    }

    private val volumeContentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (SystemClock.elapsedRealtime() - lastSliderVolumeSetAtMs > 320L) {
                val latest = readSystemMediaVolumePercent()
                if (latest != _masterVolumePercent.value) {
                    _masterVolumePercent.value = latest
                }
            }
        }
    }

    init {
        try {
            ContextCompat.registerReceiver(
                app,
                volumeReceiver,
                IntentFilter(VOLUME_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Throwable) {
        }
        try {
            app.contentResolver.registerContentObserver(
                Settings.System.CONTENT_URI,
                true,
                volumeContentObserver
            )
        } catch (_: Throwable) {
        }
    }

    private fun readSystemMediaVolumePercent(): Int {
        return try {
            val minVol = audioManager.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val span = (maxVol - minVol).coerceAtLeast(1)
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            (((cur - minVol).toFloat() / span.toFloat()) * 100f).roundToInt().coerceIn(0, 100)
        } catch (_: Throwable) {
            100
        }
    }

    fun refreshMasterVolume() {
        _masterVolumePercent.value = readSystemMediaVolumePercent()
    }

    fun setMasterVolumePercent(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        lastSliderVolumeSetAtMs = SystemClock.elapsedRealtime()
        _masterVolumePercent.value = clamped
        try {
            val minVol = audioManager.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val span = (maxVol - minVol).coerceAtLeast(1)
            val targetIdx = minVol + ((clamped / 100f) * span).roundToInt().coerceIn(0, span)
            if (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) != targetIdx) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
            }
        } catch (_: Throwable) {
        }
    }

    val allPresets: StateFlow<List<StereoPreset>> = combine(
        repository.customPresets,
        repository.deletedBuiltInIds,
        repository.presetOrderIds
    ) { custom, deletedBuiltInIds, orderIds ->
        val visibleBuiltIns = BuiltInPresets.all.filterNot { it.id in deletedBuiltInIds }
        val availableById = (custom + visibleBuiltIns).associateBy { it.id }
        val ordered = ArrayList<StereoPreset>(availableById.size)
        val seen = HashSet<String>(availableById.size * 2)
        for (id in orderIds) {
            val p = availableById[id]
            if (p != null && seen.add(id)) {
                ordered.add(p)
            }
        }
        for (p in custom) {
            if (seen.add(p.id)) ordered.add(p)
        }
        for (p in visibleBuiltIns) {
            if (seen.add(p.id)) ordered.add(p)
        }
        ordered
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BuiltInPresets.all)

    val curveData: StateFlow<StereoCurveUiData> = combine(
        eqState,
        telemetry
    ) { state, tel ->
        val sr = tel.sampleRateHz.toDouble()
        val freqs = BiquadDspMath.CURVE_240_FREQS
        val points = freqs.size
        val logSpan = ln(20000.0 / 20.0)

        val scaledLeft = state.leftChannel.scaledForDsp(state.eqScalePercent)
        val scaledRight = state.rightChannel.scaledForDsp(state.eqScalePercent)
        val identical = state.isChannelsIdentical
        val leftMuted = state.leftChannel.isChannelMuted
        val rightMuted = state.rightChannel.isChannelMuted
        val subOn = state.subsonicEnabled
        val subHz = state.subsonicFreqHz.toDouble()

        // Build each channel's biquad evaluator ONCE and reuse for curve + peak + Split RTA + Combined RTA
        val evalL = BiquadDspMath.createChannelEvaluator(
            channel = scaledLeft,
            mode = state.eqMode,
            topology = state.eqTopology,
            sampleRateHz = sr,
            smoothnessQMultiplier = state.smoothnessQMultiplier,
            subsonicEnabled = subOn,
            subsonicFreqHz = subHz
        )
        val evalR = if (identical) {
            evalL
        } else {
            BiquadDspMath.createChannelEvaluator(
                channel = scaledRight,
                mode = state.eqMode,
                topology = state.eqTopology,
                sampleRateHz = sr,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                subsonicEnabled = subOn,
                subsonicFreqHz = subHz
            )
        }

        // Exact Golden-Section sub-Hz peak detection first so Auto-0dB is computed synchronously (0 ms lag!)
        val (exactPeakGainL, exactPeakFreqL) = BiquadDspMath.findExactPeak(evalL, scaledLeft.activeBands(state.eqMode))
        val (exactPeakGainR, exactPeakFreqR) = if (identical) {
            exactPeakGainL to exactPeakFreqL
        } else {
            BiquadDspMath.findExactPeak(evalR, scaledRight.activeBands(state.eqMode))
        }

        val autoOffset = BiquadDspMath.computeAutoHeadroomAttenuationDb(
            rawPeakLeftDb = exactPeakGainL,
            rawPeakRightDb = exactPeakGainR,
            left = scaledLeft,
            right = scaledRight,
            autoPreampHeadroom = state.autoPreampHeadroom,
            headroomMarginDb = state.headroomMarginDb
        ).toFloat()

        val offsetL = (state.leftChannel.preampDb + state.leftChannel.trimDb).toFloat() + autoOffset
        val offsetR = (state.rightChannel.preampDb + state.rightChannel.trimDb).toFloat() + autoOffset

        val peakNetL = if (leftMuted) -60f else (exactPeakGainL.toFloat() + offsetL)
        val peakNetR = if (rightMuted) -60f else (exactPeakGainR.toFloat() + offsetR)
        val peakNormL = (ln(exactPeakFreqL.coerceIn(20.0, 20000.0) / 20.0) / logSpan).toFloat().coerceIn(0f, 1f)
        val peakNormR = (ln(exactPeakFreqR.coerceIn(20.0, 20000.0) / 20.0) / logSpan).toFloat().coerceIn(0f, 1f)
        val peakIdxL = (peakNormL * (points - 1)).roundToInt().coerceIn(0, points - 1)
        val peakIdxR = (peakNormR * (points - 1)).roundToInt().coerceIn(0, points - 1)

        val netLeft = FloatArray(points) { i ->
            if (leftMuted) -60f else (evalL(freqs[i]).toFloat() + offsetL)
        }
        if (!leftMuted && peakNetL.isFinite() && peakNetL > netLeft[peakIdxL]) {
            netLeft[peakIdxL] = peakNetL
        }

        val netRight = if (identical) {
            netLeft
        } else {
            FloatArray(points) { i ->
                if (rightMuted) -60f else (evalR(freqs[i]).toFloat() + offsetR)
            }.also { arr ->
                if (!rightMuted && peakNetR.isFinite() && peakNetR > arr[peakIdxR]) {
                    arr[peakIdxR] = peakNetR
                }
            }
        }

        // Feed exact post-EQ net transfer curves (including 240-pt high-res curves for per-FFT-bin sub-Hz RTA)
        val splitCenters = LiveAudioSpectrumAnalyzer.SPLIT_CENTERS_HZ
        val combCenters = LiveAudioSpectrumAnalyzer.COMBINED_CENTERS_HZ

        val rtaLeft32 = FloatArray(splitCenters.size) { i ->
            if (leftMuted) -120f else (evalL(splitCenters[i]).toFloat() + offsetL)
        }
        val rtaRight32 = if (identical) {
            rtaLeft32
        } else {
            FloatArray(splitCenters.size) { i ->
                if (rightMuted) -120f else (evalR(splitCenters[i]).toFloat() + offsetR)
            }
        }

        val rtaLeft64 = FloatArray(combCenters.size) { i ->
            if (leftMuted) -120f else (evalL(combCenters[i]).toFloat() + offsetL)
        }
        val rtaRight64 = if (identical) {
            rtaLeft64
        } else {
            FloatArray(combCenters.size) { i ->
                if (rightMuted) -120f else (evalR(combCenters[i]).toFloat() + offsetR)
            }
        }

        val sub20LeftDb = if (leftMuted) -120f else (evalL(11.71875).toFloat() + offsetL)
        val sub20RightDb = if (identical) {
            sub20LeftDb
        } else {
            if (rightMuted) -120f else (evalR(11.71875).toFloat() + offsetR)
        }

        rtaAnalyzer.updatePostEqTransferCurves(
            leftNet32Db = rtaLeft32,
            rightNet32Db = rtaRight32,
            leftNet64Db = rtaLeft64,
            rightNet64Db = rtaRight64,
            masterEnabled = state.masterEnabled,
            leftMuted = leftMuted,
            rightMuted = rightMuted,
            leftNet240Db = netLeft,
            rightNet240Db = netRight,
            leftSub20Db = sub20LeftDb,
            rightSub20Db = sub20RightDb
        )

        StereoCurveUiData(
            leftCurveDb = netLeft,
            rightCurveDb = netRight,
            isIdentical = identical,
            leftMuted = leftMuted,
            rightMuted = rightMuted,
            leftPeakIndex = peakIdxL,
            leftPeakLogNorm = peakNormL,
            leftPeakFreqHz = exactPeakFreqL,
            leftPeakNetDb = if (peakNetL.isFinite()) peakNetL else 0f,
            rightPeakIndex = peakIdxR,
            rightPeakLogNorm = peakNormR,
            rightPeakFreqHz = exactPeakFreqR,
            rightPeakNetDb = if (peakNetR.isFinite()) peakNetR else 0f
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StereoCurveUiData())

    fun ensureEngineServiceStarted() {
        if (eqState.value.masterEnabled) {
            EqualizerForegroundService.startOrSync(app)
        }
    }

    fun refreshBatteryStatus(): Boolean = app.refreshBatteryOptimizationStatus()

    suspend fun scanAudioSessions(): AudioScanResult = app.scanAudioFlingerSessionsNow()

    suspend fun refreshPipelineDiagnostics(): AudioPipelineDiagnostics = app.refreshPipelineDiagnostics()

    @Volatile
    private var equalizerTabVisible: Boolean = true

    fun setEqualizerTabVisible(visible: Boolean) {
        equalizerTabVisible = visible
        if (visible) {
            startRtaIfEnabled()
            startHardwareMonitorIfEnabled()
        } else {
            rtaAnalyzer.stop()
            app.hardwareMonitor.stop()
        }
    }

    fun startRtaIfEnabled() {
        val s = eqState.value
        if (equalizerTabVisible && (s.liveSpectrumEnabled || s.combinedRtaEnabled || s.outputPeakMeterEnabled)) {
            val sid = telemetry.value.primarySessionId
            rtaAnalyzer.start(sid)
        } else {
            rtaAnalyzer.stop()
        }
    }

    fun startHardwareMonitorIfEnabled() {
        if (equalizerTabVisible && eqState.value.hardwareMonitorEnabled) {
            app.hardwareMonitor.start()
        } else {
            app.hardwareMonitor.stop()
        }
    }

    fun stopRta() {
        rtaAnalyzer.stop()
    }

    fun stopHardwareMonitor() {
        app.hardwareMonitor.stop()
    }

    fun getThermalStatusHint(): String = app.hardwareMonitor.getThermalStatusHint()

    fun resetRtaPeaks() {
        rtaAnalyzer.resetPeakHolds()
    }

    fun toggleMasterEnabled() {
        val next = !eqState.value.masterEnabled
        repository.setMasterEnabled(next)
        if (next) EqualizerForegroundService.startOrSync(app)
    }

    fun setChannelMode(mode: StereoChannelMode) = repository.setChannelMode(mode)
    fun setEqTopology(topology: EqTopology) = repository.setEqTopology(topology)
    fun setGraphicBandCount(count: GraphicBandCount) = repository.setGraphicBandCount(count)

    fun updatePreamp(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updatePreamp(db, target)

    fun snapPreampToZeroDb() = repository.snapPreampToZeroDb(0.0)

    fun updateBandGain(index: Int, gainDb: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBandGain(index, gainDb, target)

    fun applyChannelPassFilter(
        filterMode: ChannelPassFilterMode,
        target: TargetChannel = TargetChannel.FOLLOW_MODE
    ) = repository.applyChannelPassFilter(filterMode, target)

    fun updateBassTone(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBassTone(db, null, target)

    fun updateBassFreqHz(freqHz: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBassFreqHz(freqHz, target)

    fun updateTrebleTone(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateTrebleTone(db, null, target)

    fun updateChannelTrims(leftDb: Double, rightDb: Double) =
        repository.updateChannelTrims(leftDb, rightDb)

    fun toggleAutoPreamp() = repository.setAutoPreampHeadroom(!eqState.value.autoPreampHeadroom)
    fun toggleSafetyLimiter() = repository.setSafetyCeilingLimiter(!eqState.value.safetyCeilingLimiter)
    fun toggleSlidersLocked() = repository.setSlidersLocked(!eqState.value.slidersLocked)
    fun setEqScalePercent(percent: Int) = repository.setEqScalePercent(percent)
    fun setSubsonicEnabled(enabled: Boolean) = repository.setSubsonicEnabled(enabled)
    fun setSubsonicFreqHz(freqHz: Int) = repository.setSubsonicFreqHz(freqHz)
    fun setAutoDevicePresetEnabled(enabled: Boolean) = repository.setAutoDevicePresetEnabled(enabled)
    fun setThemeColorIndex(target: ThemeColorTarget, colorIndex: Int) =
        repository.setThemeColorIndex(target, colorIndex)
    fun resetThemeColors() = repository.resetThemeColors()

    fun resetAppSettingsToDefaults() {
        repository.resetAppSettingsToDefaults()
        startRtaIfEnabled()
        startHardwareMonitorIfEnabled()
    }

    fun setSmoothness(mult: Double) = repository.setSmoothnessQMultiplier(mult)
    fun setGlobalMixFallback(enabled: Boolean) = repository.setGlobalMixFallback(enabled)
    fun setMaxGainRange(rangeDb: Double) = repository.setMaxGainRangeDb(rangeDb)
    fun setStartOnBoot(enabled: Boolean) = repository.setStartOnBoot(enabled)
    fun setKeepScreenOn(enabled: Boolean) = repository.setKeepScreenOn(enabled)
    fun setFftBlockSize(blockSize: FftBlockSize) = repository.setFftBlockSize(blockSize)
    fun setStageResolutionMode(mode: StageResolutionMode) = repository.setStageResolutionMode(mode)
    fun setAdbDumpTrackingEnabled(enabled: Boolean) = repository.setAdbDumpTrackingEnabled(enabled)
    fun setHardwareMonitorEnabled(enabled: Boolean) {
        repository.setHardwareMonitorEnabled(enabled)
        startHardwareMonitorIfEnabled()
    }
    fun setAppLanguage(language: AppLanguage) = repository.setAppLanguage(language)
    fun setHeadroomMarginDb(marginDb: Double) = repository.setHeadroomMarginDb(marginDb)

    fun setCombinedRtaEnabled(enabled: Boolean) {
        repository.setCombinedRtaEnabled(enabled)
        startRtaIfEnabled()
    }

    fun setLiveSpectrumEnabled(enabled: Boolean) {
        repository.setLiveSpectrumEnabled(enabled)
        startRtaIfEnabled()
    }

    fun setOutputPeakMeterEnabled(enabled: Boolean) {
        repository.setOutputPeakMeterEnabled(enabled)
        startRtaIfEnabled()
    }

    fun copyLeftToRight() = repository.copyLeftToRight()
    fun copyRightToLeft() = repository.copyRightToLeft()
    fun swapLeftAndRight() = repository.swapLeftAndRight()
    fun resetFlat(target: TargetChannel = TargetChannel.BOTH) = repository.resetFlat(target)

    fun applyPreset(preset: StereoPreset) = repository.applyPreset(preset)
    fun findPresetByName(name: String): StereoPreset? = repository.findPresetByNameIgnoreCase(name)
    fun saveCustomPreset(name: String, replaceExisting: Boolean = false) =
        repository.saveCustomPreset(name, replaceExisting)
    fun quickSaveCurrentPreset(): StereoPreset? = repository.quickSaveCurrentPreset()
    fun exportPresetJson(preset: StereoPreset): String = repository.exportPresetJson(preset)
    fun importPresetJson(rawInput: String): StereoPreset? = repository.importPresetJson(rawInput)
    fun importPresetOrAutoEq(rawInput: String, suggestedFileName: String? = null): StereoPreset? =
        repository.importPresetOrAutoEq(rawInput, suggestedFileName)
    fun exportAllCustomPresetsBackupJson(): String? = repository.exportAllCustomPresetsBackupJson()
    fun previewPresetBackupImport(rawInput: String) = repository.previewPresetBackupImport(rawInput)
    fun importPresetBackupJson(rawInput: String, replaceConflicts: Boolean = false) =
        repository.importPresetBackupJson(rawInput, replaceConflicts)
    fun savePresetOrder(orderedIds: List<String>) = repository.savePresetOrder(orderedIds)
    fun deletePreset(id: String) = repository.deletePreset(id)
    fun deleteAllBuiltInPresets() = repository.deleteAllBuiltInPresets()

    fun bindPresetToRoute(routeKey: String, presetId: String?) {
        repository.bindPresetToRoute(routeKey, presetId)
    }

    fun bindPresetToDevice(deviceKey: String, presetId: String?) {
        repository.bindPresetToDevice(deviceKey, presetId)
    }

    fun removeKnownBluetoothDevice(deviceKey: String) {
        repository.removeKnownBluetoothDevice(deviceKey)
    }

    fun bindPresetToCurrentDevice(presetId: String?) {
        val key = telemetry.value.outputDevice.routeCategory.routeKey
        repository.bindPresetToRoute(key, presetId)
    }

    override fun onCleared() {
        try {
            app.unregisterReceiver(volumeReceiver)
        } catch (_: Throwable) {
        }
        try {
            app.contentResolver.unregisterContentObserver(volumeContentObserver)
        } catch (_: Throwable) {
        }
        rtaAnalyzer.stop()
        app.hardwareMonitor.stop()
        super.onCleared()
    }

    companion object {
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
    }
}

