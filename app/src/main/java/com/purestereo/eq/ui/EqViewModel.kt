package com.purestereo.eq.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.purestereo.eq.DetectedMediaPlayer
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.audio.TestRoutingMode
import com.purestereo.eq.audio.TestSignalState
import com.purestereo.eq.audio.TestSignalType
import com.purestereo.eq.data.BuiltInPresets
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.service.EqualizerForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn

data class StereoCurveUiData(
    /** Net Left curve in dB (EQ + Preamp + Trim + Auto-Headroom) relative to 0 dB ceiling */
    val leftCurveDb: FloatArray = FloatArray(0),
    /** Net Right curve in dB (EQ + Preamp + Trim + Auto-Headroom) relative to 0 dB ceiling */
    val rightCurveDb: FloatArray = FloatArray(0),
    val isIdentical: Boolean = true,
    val leftPeakIndex: Int = 0,
    val leftPeakFreqHz: Double = 1000.0,
    val leftPeakNetDb: Float = 0f,
    val rightPeakIndex: Int = 0,
    val rightPeakFreqHz: Double = 1000.0,
    val rightPeakNetDb: Float = 0f
)

class EqViewModel(application: Application) : AndroidViewModel(application) {

    private val app = PureStereoApp.from(application)
    val repository = app.repository
    val engine = app.engine
    val rtaAnalyzer = app.rtaAnalyzer
    private val testGenerator = app.testToneGenerator

    val eqState: StateFlow<StereoEqState> = repository.state
    val telemetry: StateFlow<EngineTelemetry> = engine.telemetry
    val rtaSnapshot: StateFlow<LiveRtaSnapshot> = rtaAnalyzer.snapshot
    val customPresets: StateFlow<List<StereoPreset>> = repository.customPresets
    val deviceBindings: StateFlow<Map<String, String>> = repository.deviceBindings
    val testSignalState: StateFlow<TestSignalState> = testGenerator.state
    val detectedPlayers: StateFlow<List<DetectedMediaPlayer>> = app.detectedMediaPlayers
    val serviceRunning: StateFlow<Boolean> = app.serviceRunning

    val allPresets: StateFlow<List<StereoPreset>> = combine(
        repository.customPresets,
        repository.deletedBuiltInIds
    ) { custom, deletedBuiltInIds ->
        BuiltInPresets.all.filterNot { it.id in deletedBuiltInIds } + custom
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BuiltInPresets.all)

    val curveData: StateFlow<StereoCurveUiData> = combine(
        eqState,
        telemetry
    ) { state, tel ->
        val sr = tel.sampleRateHz.toDouble()
        val points = 180
        val freqs = BiquadDspMath.generateLogFrequencies(points)

        // Compute raw EQ curves then shift by effective InputGain (Preamp + Trim + Auto-Headroom)
        // so the graph shows TRUE Net Level relative to the 0.0 dB reference ceiling!
        val rawLeft = BiquadDspMath.computeResponseCurveDb(
            channel = state.leftChannel,
            mode = state.eqMode,
            topology = state.eqTopology,
            smoothnessQMultiplier = state.smoothnessQMultiplier,
            sampleRateHz = sr,
            pointCount = points,
            includePreamp = false
        )
        val identical = state.isChannelsIdentical
        val rawRight = if (identical) {
            rawLeft
        } else {
            BiquadDspMath.computeResponseCurveDb(
                channel = state.rightChannel,
                mode = state.eqMode,
                topology = state.eqTopology,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                sampleRateHz = sr,
                pointCount = points,
                includePreamp = false
            )
        }

        // Apply effective input gain offset (uses autoHeadroom if enabled)
        val autoOffset = if (state.autoPreampHeadroom) tel.autoHeadroomDb else 0f
        val offsetL = (state.leftChannel.preampDb + state.leftChannel.trimDb).toFloat() + autoOffset
        val offsetR = (state.rightChannel.preampDb + state.rightChannel.trimDb).toFloat() + autoOffset

        var peakIdxL = 0
        var peakValL = Float.NEGATIVE_INFINITY
        val netLeft = FloatArray(points) { i ->
            val v = rawLeft[i] + offsetL
            if (v > peakValL) { peakValL = v; peakIdxL = i }
            v
        }

        var peakIdxR = peakIdxL
        var peakValR = peakValL
        val netRight = if (identical) {
            netLeft
        } else {
            peakIdxR = 0
            peakValR = Float.NEGATIVE_INFINITY
            FloatArray(points) { i ->
                val v = rawRight[i] + offsetR
                if (v > peakValR) { peakValR = v; peakIdxR = i }
                v
            }
        }

        StereoCurveUiData(
            leftCurveDb = netLeft,
            rightCurveDb = netRight,
            isIdentical = identical,
            leftPeakIndex = peakIdxL,
            leftPeakFreqHz = freqs[peakIdxL],
            leftPeakNetDb = if (peakValL.isFinite()) peakValL else 0f,
            rightPeakIndex = peakIdxR,
            rightPeakFreqHz = freqs[peakIdxR],
            rightPeakNetDb = if (peakValR.isFinite()) peakValR else 0f
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StereoCurveUiData())

    fun ensureEngineServiceStarted() {
        if (eqState.value.masterEnabled) {
            EqualizerForegroundService.startOrSync(app)
        }
    }

    fun startRtaIfEnabled() {
        if (eqState.value.liveSpectrumEnabled) {
            val sid = telemetry.value.primarySessionId
            rtaAnalyzer.start(sid)
        } else {
            rtaAnalyzer.stop()
        }
    }

    fun stopRta() {
        rtaAnalyzer.stop()
    }

    fun toggleMasterEnabled() {
        val next = !eqState.value.masterEnabled
        repository.setMasterEnabled(next)
        if (next) EqualizerForegroundService.startOrSync(app)
    }

    fun setChannelMode(mode: StereoChannelMode) = repository.setChannelMode(mode)
    fun setEqMode(mode: EqMode) = repository.setEqMode(mode)
    fun setEqTopology(topology: EqTopology) = repository.setEqTopology(topology)
    fun setGraphicBandCount(count: GraphicBandCount) = repository.setGraphicBandCount(count)

    fun updatePreamp(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updatePreamp(db, target)

    fun snapPreampToZeroDb() = repository.snapPreampToZeroDb(0.0)

    fun updateBandGain(index: Int, gainDb: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBandGain(index, gainDb, target)

    fun updateParametricBand(index: Int, band: EqBand, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateParametricBand(index, band, target)

    fun addParametricBand() = repository.addParametricBand()
    fun removeParametricBand(index: Int) = repository.removeParametricBand(index)

    fun updateBassTone(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBassTone(db, null, target)

    fun updateTrebleTone(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateTrebleTone(db, null, target)

    fun updateChannelTrims(leftDb: Double, rightDb: Double) =
        repository.updateChannelTrims(leftDb, rightDb)

    fun toggleAutoPreamp() = repository.setAutoPreampHeadroom(!eqState.value.autoPreampHeadroom)
    fun toggleSafetyLimiter() = repository.setSafetyCeilingLimiter(!eqState.value.safetyCeilingLimiter)
    fun setSmoothness(mult: Double) = repository.setSmoothnessQMultiplier(mult)
    fun setGlobalMixFallback(enabled: Boolean) = repository.setGlobalMixFallback(enabled)
    fun setMaxGainRange(rangeDb: Double) = repository.setMaxGainRangeDb(rangeDb)
    fun setStartOnBoot(enabled: Boolean) = repository.setStartOnBoot(enabled)
    fun setFftBlockSize(blockSize: FftBlockSize) = repository.setFftBlockSize(blockSize)
    fun setStageResolutionMode(mode: StageResolutionMode) = repository.setStageResolutionMode(mode)
    fun setAdbDumpTrackingEnabled(enabled: Boolean) = repository.setAdbDumpTrackingEnabled(enabled)
    fun setHeadroomMarginDb(marginDb: Double) = repository.setHeadroomMarginDb(marginDb)
    fun setLiveSpectrumEnabled(enabled: Boolean) {
        repository.setLiveSpectrumEnabled(enabled)
        if (enabled) startRtaIfEnabled() else stopRta()
    }

    fun refreshAdbDumpStatusAndScan() {
        val granted = app.adbTracker.isDumpPermissionGranted()
        engine.setAdbDumpGranted(granted)
        if (granted) EqualizerForegroundService.triggerAdbScan(app)
    }

    fun copyLeftToRight() = repository.copyLeftToRight()
    fun copyRightToLeft() = repository.copyRightToLeft()
    fun swapLeftAndRight() = repository.swapLeftAndRight()
    fun smoothCurve() = repository.smoothActiveChannelCurve()
    fun invertGains() = repository.invertActiveChannelGains()
    fun resetFlat(target: TargetChannel = TargetChannel.BOTH) = repository.resetFlat(target)

    fun applyPreset(preset: StereoPreset) = repository.applyPreset(preset)
    fun saveCustomPreset(name: String) = repository.saveCustomPreset(name)
    fun deletePreset(id: String) = repository.deletePreset(id)
    fun deleteAllBuiltInPresets() = repository.deleteAllBuiltInPresets()
    fun deleteCustomPreset(id: String) = repository.deletePreset(id)
    fun bindPresetToCurrentDevice(presetId: String?) {
        val key = telemetry.value.outputDevice.deviceKey
        repository.bindPresetToDevice(key, presetId)
    }

    fun importAutoEq(rawText: String, target: TargetChannel, label: String): String? =
        repository.importAutoEq(rawText, target, label)

    fun exportJson(): String = repository.exportCurrentPresetJson()
    fun importJson(raw: String): Boolean = repository.importStereoPresetJson(raw)

    fun toggleTestSignal() = testGenerator.togglePlayback()
    fun stopTestSignal() = testGenerator.stop()
    fun setTestSignalType(type: TestSignalType) = testGenerator.setSignalType(type)
    fun setTestRoutingMode(mode: TestRoutingMode) = testGenerator.setRoutingMode(mode)

    override fun onCleared() {
        rtaAnalyzer.stop()
        testGenerator.stop()
        super.onCleared()
    }
}
