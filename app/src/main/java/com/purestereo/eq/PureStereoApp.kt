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
import com.purestereo.eq.service.AdbAudioFlingerTracker
import com.purestereo.eq.service.EngineKeepAliveJobService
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

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _batteryUnrestricted = MutableStateFlow(false)
    val batteryUnrestricted: StateFlow<Boolean> = _batteryUnrestricted.asStateFlow()

    private val appPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            engine.refreshHardwareAudioInfo()
            val eqState = repository.state.value
            if (eqState.masterEnabled) {
                // Immediately verify/reinforce Global Session 0 so app switches & notifications never blast loud
                engine.reinforceActiveSessions(minIntervalMs = 120L)
                if (adbTracker.isDumpPermissionGranted() && eqState.adbDumpTrackingEnabled) {
                    appScope.launch {
                        val active = adbTracker.pollActivePlaybackSessions(
                            includeNonCallSystemApps = eqState.globalMixFallback
                        )
                        engine.syncAdbDumpedSessions(active)
                    }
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
        engine.setAdbDumpGranted(adbTracker.isDumpPermissionGranted())
        refreshBatteryOptimizationStatus()

        val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioPlaybackCallback(appPlaybackCallback, null)
        EngineKeepAliveJobService.schedulePeriodic(applicationContext)

        // Immediately sync any active audio sessions at process startup
        appScope.launch {
            val granted = adbTracker.isDumpPermissionGranted()
            engine.setAdbDumpGranted(granted)
            val eqState = repository.state.value
            if (eqState.masterEnabled) {
                engine.reinforceActiveSessions(minIntervalMs = 0L)
            }
            if (granted && eqState.adbDumpTrackingEnabled) {
                val active = adbTracker.pollActivePlaybackSessions(
                    includeNonCallSystemApps = eqState.globalMixFallback
                )
                engine.syncAdbDumpedSessions(active)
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

    suspend fun scanAudioFlingerSessionsNow(): AudioScanResult = withContext(Dispatchers.IO) {
        engine.refreshHardwareAudioInfo()
        val eqState = repository.state.value
        if (eqState.masterEnabled) {
            engine.reinforceActiveSessionsAndAwait()
        }
        val granted = adbTracker.isDumpPermissionGranted()
        engine.setAdbDumpGranted(granted)
        val sessions = if (granted) {
            val dumped = adbTracker.pollActivePlaybackSessions(
                includeNonCallSystemApps = eqState.globalMixFallback
            )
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
