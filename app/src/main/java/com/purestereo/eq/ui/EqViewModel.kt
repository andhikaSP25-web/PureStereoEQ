package com.purestereo.eq.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.purestereo.eq.DetectedMediaPlayer
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.audio.BiquadDspMath
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.TestRoutingMode
import com.purestereo.eq.audio.TestSignalState
import com.purestereo.eq.audio.TestSignalType
import com.purestereo.eq.data.BuiltInPresets
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.GraphicBandCount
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
    val leftCurveDb: FloatArray = FloatArray(0),
    val rightCurveDb: FloatArray = FloatArray(0),
    val isIdentical: Boolean = true
)

class EqViewModel(application: Application) : AndroidViewModel(application) {

    private val app = PureStereoApp.from(application)
    val repository = app.repository
    val engine = app.engine
    private val testGenerator = app.testToneGenerator

    val eqState: StateFlow<StereoEqState> = repository.state
    val telemetry: StateFlow<EngineTelemetry> = engine.telemetry
    val customPresets: StateFlow<List<StereoPreset>> = repository.customPresets
    val deviceBindings: StateFlow<Map<String, String>> = repository.deviceBindings
    val testSignalState: StateFlow<TestSignalState> = testGenerator.state
    val detectedPlayers: StateFlow<List<DetectedMediaPlayer>> = app.detectedMediaPlayers
    val serviceRunning: StateFlow<Boolean> = app.serviceRunning

    val allPresets: StateFlow<List<StereoPreset>> = combine(
        repository.customPresets
    ) { arr ->
        BuiltInPresets.all + arr[0]
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), BuiltInPresets.all)

    val curveData: StateFlow<StereoCurveUiData> = combine(
        eqState,
        telemetry
    ) { state, tel ->
        val sr = tel.sampleRateHz.toDouble()
        val leftPts = BiquadDspMath.computeResponseCurveDb(
            channel = state.leftChannel,
            mode = state.eqMode,
            smoothnessQMultiplier = state.smoothnessQMultiplier,
            sampleRateHz = sr,
            pointCount = 180
        )
        val identical = state.isChannelsIdentical
        val rightPts = if (identical) {
            leftPts
        } else {
            BiquadDspMath.computeResponseCurveDb(
                channel = state.rightChannel,
                mode = state.eqMode,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                sampleRateHz = sr,
                pointCount = 180
            )
        }
        StereoCurveUiData(
            leftCurveDb = leftPts,
            rightCurveDb = rightPts,
            isIdentical = identical
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), StereoCurveUiData())

    fun ensureEngineServiceStarted() {
        if (eqState.value.masterEnabled) {
            EqualizerForegroundService.startOrSync(app)
        }
    }

    fun toggleMasterEnabled() {
        val next = !eqState.value.masterEnabled
        repository.setMasterEnabled(next)
        if (next) {
            EqualizerForegroundService.startOrSync(app)
        }
    }

    fun setChannelMode(mode: StereoChannelMode) = repository.setChannelMode(mode)
    fun setEqMode(mode: EqMode) = repository.setEqMode(mode)
    fun setGraphicBandCount(count: GraphicBandCount) = repository.setGraphicBandCount(count)

    fun updatePreamp(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updatePreamp(db, target)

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
    fun setDualStageStaggeredEq(enabled: Boolean) = repository.setDualStageStaggeredEq(enabled)
    fun setAdbDumpTrackingEnabled(enabled: Boolean) = repository.setAdbDumpTrackingEnabled(enabled)
    fun setHeadroomMarginDb(marginDb: Double) = repository.setHeadroomMarginDb(marginDb)

    fun refreshAdbDumpStatusAndScan() {
        val granted = app.adbTracker.isDumpPermissionGranted()
        engine.setAdbDumpGranted(granted)
        if (granted) {
            EqualizerForegroundService.triggerAdbScan(app)
        }
    }

    fun copyLeftToRight() = repository.copyLeftToRight()
    fun copyRightToLeft() = repository.copyRightToLeft()
    fun swapLeftAndRight() = repository.swapLeftAndRight()
    fun smoothCurve() = repository.smoothActiveChannelCurve()
    fun invertGains() = repository.invertActiveChannelGains()
    fun resetFlat(target: TargetChannel = TargetChannel.BOTH) = repository.resetFlat(target)

    fun applyPreset(preset: StereoPreset) = repository.applyPreset(preset)
    fun saveCustomPreset(name: String) = repository.saveCustomPreset(name)
    fun deleteCustomPreset(id: String) = repository.deleteCustomPreset(id)
    fun bindPresetToCurrentDevice(presetId: String?) {
        val key = telemetry.value.outputDevice.deviceKey
        repository.bindPresetToDevice(key, presetId)
    }

    fun importAutoEq(rawText: String, target: TargetChannel, label: String): String? =
        repository.importAutoEq(rawText, target, label)

    fun exportJson(): String = repository.exportCurrentPresetJson()
    fun importJson(raw: String): Boolean = repository.importStereoPresetJson(raw)

    // Test signal controls
    fun toggleTestSignal() = testGenerator.togglePlayback()
    fun stopTestSignal() = testGenerator.stop()
    fun setTestSignalType(type: TestSignalType) = testGenerator.setSignalType(type)
    fun setTestRoutingMode(mode: TestRoutingMode) = testGenerator.setRoutingMode(mode)

    override fun onCleared() {
        testGenerator.stop()
        super.onCleared()
    }
}
