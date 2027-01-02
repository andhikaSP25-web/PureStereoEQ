package com.purestereo.eq

import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.PowerManager
import com.purestereo.eq.audio.DualChannelDynamicsEngine
import com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer
import com.purestereo.eq.data.EqRepository
import com.purestereo.eq.model.ActiveAudioSessionInfo
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.service.AdbAudioFlingerTracker
import com.purestereo.eq.service.AudioPipelineDiagnostics
import com.purestereo.eq.service.EngineKeepAliveJobService
import com.purestereo.eq.service.SystemHardwareMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AudioScanResult(
    val dumpPermissionGranted: Boolean,
    val appSessions: List<ActiveAudioSessionInfo>,
    val globalMixActive: Boolean
)

class PureStereoApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    lateinit var engine: DualChannelDynamicsEngine
        private set

    lateinit var repository: EqRepository
        private set

    lateinit var adbTracker: AdbAudioFlingerTracker
        private set

    lateinit var rtaAnalyzer: LiveAudioSpectrumAnalyzer
        private set

    lateinit var hardwareMonitor: SystemHardwareMonitor
        private set

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _batteryUnrestricted = MutableStateFlow(false)
    val batteryUnrestricted: StateFlow<Boolean> = _batteryUnrestricted.asStateFlow()

    private val _pipelineDiagnostics = MutableStateFlow(AudioPipelineDiagnostics())
    val pipelineDiagnostics: StateFlow<AudioPipelineDiagnostics> = _pipelineDiagnostics.asStateFlow()

    private val appPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val eqState = repository.state.value
            if (eqState.globalMixFallback && engine.isPureGlobalOutputActive()) {
                // In Pure Global Output mode, Session 0 processes all audio continuously without
                // per-app session switching or AudioFlinger dump lock stalls on pause/seek.
                if (eqState.masterEnabled && !engine.telemetry.value.globalMixAttached) {
                    engine.updateState(eqState)
                }
                return
            }
            engine.refreshHardwareAudioInfo()
            if (eqState.masterEnabled) {
                if (adbTracker.isDumpPermissionGranted() && eqState.adbDumpTrackingEnabled) {
                    appScope.launch {
                        val active = adbTracker.pollActivePlaybackSessions()
                        engine.syncAdbDumpedSessions(active)
                    }
                }
                if (!configs.isNullOrEmpty()) {
                    engine.updateState(eqState)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = DualChannelDynamicsEngine(applicationContext)
        repository = EqRepository(applicationContext, engine)
        adbTracker = AdbAudioFlingerTracker(applicationContext)
        rtaAnalyzer = LiveAudioSpectrumAnalyzer(applicationContext)
        hardwareMonitor = SystemHardwareMonitor(applicationContext, adbTracker)
        engine.setAdbDumpGranted(adbTracker.isDumpPermissionGranted())
        refreshBatteryOptimizationStatus()

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioPlaybackCallback(appPlaybackCallback, null)
        EngineKeepAliveJobService.schedulePeriodic(applicationContext)

        // Await persisted preferences first so Pure Global mode never attaches stray per-app sessions at startup
        appScope.launch {
            repository.awaitInitialLoad()
            val granted = adbTracker.isDumpPermissionGranted()
            engine.setAdbDumpGranted(granted)
            val eqState = repository.state.value
            if (!engine.isPureGlobalOutputActive() && granted && eqState.adbDumpTrackingEnabled) {
                val active = adbTracker.pollActivePlaybackSessions()
                engine.syncAdbDumpedSessions(active)
            }
            if (eqState.masterEnabled && !serviceRunning.value) {
                com.purestereo.eq.service.EqualizerForegroundService.startOrSync(applicationContext)
            }
        }
    }

    fun refreshBatteryOptimizationStatus(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val unrestricted = try {
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
        _batteryUnrestricted.value = unrestricted
        return unrestricted
    }

    suspend fun refreshPipelineDiagnostics(): AudioPipelineDiagnostics = withContext(Dispatchers.IO) {
        engine.refreshHardwareAudioInfo()
        val isBt = engine.telemetry.value.outputDevice.routeCategory == OutputRouteCategory.BLUETOOTH
        val diag = adbTracker.pollAudioPipelineDiagnostics(isBluetoothRouteActive = isBt)
        engine.setAdbDumpGranted(diag.dumpPermissionGranted)
        _pipelineDiagnostics.value = diag
        diag
    }

    suspend fun scanAudioFlingerSessionsNow(): AudioScanResult = withContext(Dispatchers.IO) {
        engine.refreshHardwareAudioInfo()
        val granted = adbTracker.isDumpPermissionGranted()
        engine.setAdbDumpGranted(granted)
        if (granted) {
            val isBt = engine.telemetry.value.outputDevice.routeCategory == OutputRouteCategory.BLUETOOTH
            _pipelineDiagnostics.value = adbTracker.pollAudioPipelineDiagnostics(isBluetoothRouteActive = isBt)
        }
        val eqState = repository.state.value
        if (eqState.globalMixFallback && engine.isPureGlobalOutputActive()) {
            if (eqState.masterEnabled && !engine.telemetry.value.globalMixAttached) {
                engine.updateState(eqState, immediate = true)
            }
            val currentSessions = engine.telemetry.value.attachedSessions
            return@withContext AudioScanResult(
                dumpPermissionGranted = granted,
                appSessions = emptyList(),
                globalMixActive = currentSessions.any { it.sessionId == 0 }
            )
        }
        val sessions = if (granted) {
            val dumped = adbTracker.pollActivePlaybackSessions()
            engine.syncAdbDumpedSessionsAndAwait(dumped)
        } else {
            engine.telemetry.value.attachedSessions
        }
        AudioScanResult(
            dumpPermissionGranted = granted,
            appSessions = sessions.filter { it.sessionId > 0 },
            globalMixActive = sessions.any { it.sessionId == 0 }
        )
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    companion object {
        fun from(context: Context): PureStereoApp {
            return context.applicationContext as PureStereoApp
        }
    }
}
