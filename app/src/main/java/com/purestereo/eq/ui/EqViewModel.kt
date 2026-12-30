package com.purestereo.eq.ui

import android.app.Application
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
    val leftCurveDb: FloatArray = FloatArray(0),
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

    val eqState: StateFlow<StereoEqState> = repository.state
    val telemetry: StateFlow<EngineTelemetry> = engine.telemetry
    val rtaSnapshot: StateFlow<LiveRtaSnapshot> = rtaAnalyzer.snapshot
    val deviceBindings: StateFlow<Map<String, String>> = repository.deviceBindings
    val serviceRunning: StateFlow<Boolean> = app.serviceRunning
    val batteryUnrestricted: StateFlow<Boolean> = app.batteryUnrestricted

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

        val autoOffset = if (state.autoPreampHeadroom) tel.autoHeadroomDb else 0f
        val offsetL = (state.leftChannel.preampDb + state.leftChannel.trimDb).toFloat() + autoOffset
        val offsetR = (state.rightChannel.preampDb + state.rightChannel.trimDb).toFloat() + autoOffset

        var peakIdxL = 0
        var peakValL = Float.NEGATIVE_INFINITY
        val netLeft = FloatArray(points) { i ->
            val v = rawLeft[i] + offsetL
            if (v > peakValL) {
                peakValL = v
                peakIdxL = i
            }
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
                if (v > peakValR) {
                    peakValR = v
                    peakIdxR = i
                }
                v
            }
        }

        // Feed exact 32-band Left & Right transfer curves to Dual RTA (RTA L & RTA R)
        val rtaCount = LiveAudioSpectrumAnalyzer.BAR_COUNT
        if (identical) {
            val zeros = FloatArray(rtaCount)
            rtaAnalyzer.updateStereoTransferCurve(zeros, zeros, state.masterEnabled)
        } else {
            val rtaLeft = BiquadDspMath.computeResponseCurveDb(
                channel = state.leftChannel,
                mode = state.eqMode,
                topology = state.eqTopology,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                sampleRateHz = sr,
                pointCount = rtaCount,
                includePreamp = false
            ).also { arr -> for (i in arr.indices) arr[i] += offsetL }
            val rtaRight = BiquadDspMath.computeResponseCurveDb(
                channel = state.rightChannel,
                mode = state.eqMode,
                topology = state.eqTopology,
                smoothnessQMultiplier = state.smoothnessQMultiplier,
                sampleRateHz = sr,
                pointCount = rtaCount,
                includePreamp = false
            ).also { arr -> for (i in arr.indices) arr[i] += offsetR }
            rtaAnalyzer.updateStereoTransferCurve(rtaLeft, rtaRight, state.masterEnabled)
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

    fun refreshBatteryStatus(): Boolean = app.refreshBatteryOptimizationStatus()

    suspend fun scanAudioSessions(): AudioScanResult = app.scanAudioFlingerSessionsNow()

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
    fun setEqTopology(topology: EqTopology) = repository.setEqTopology(topology)
    fun setGraphicBandCount(count: GraphicBandCount) = repository.setGraphicBandCount(count)

    fun updatePreamp(db: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updatePreamp(db, target)

    fun snapPreampToZeroDb() = repository.snapPreampToZeroDb(0.0)

    fun updateBandGain(index: Int, gainDb: Double, target: TargetChannel = TargetChannel.FOLLOW_MODE) =
        repository.updateBandGain(index, gainDb, target)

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

    fun copyLeftToRight() = repository.copyLeftToRight()
    fun copyRightToLeft() = repository.copyRightToLeft()
    fun swapLeftAndRight() = repository.swapLeftAndRight()
    fun resetFlat(target: TargetChannel = TargetChannel.BOTH) = repository.resetFlat(target)

    fun applyPreset(preset: StereoPreset) = repository.applyPreset(preset)
    fun saveCustomPreset(name: String) = repository.saveCustomPreset(name)
    fun deletePreset(id: String) = repository.deletePreset(id)
    fun deleteAllBuiltInPresets() = repository.deleteAllBuiltInPresets()

    fun bindPresetToCurrentDevice(presetId: String?) {
        val key = telemetry.value.outputDevice.deviceKey
        repository.bindPresetToDevice(key, presetId)
    }

    override fun onCleared() {
        rtaAnalyzer.stop()
        super.onCleared()
    }
}
