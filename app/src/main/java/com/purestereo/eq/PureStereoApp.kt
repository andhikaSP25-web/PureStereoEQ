package com.purestereo.eq

import android.app.Application
import android.content.Context
import com.purestereo.eq.audio.DualChannelDynamicsEngine
import com.purestereo.eq.audio.LiveAudioSpectrumAnalyzer
import com.purestereo.eq.audio.StereoTestToneGenerator
import com.purestereo.eq.data.EqRepository
import com.purestereo.eq.service.AdbAudioFlingerTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DetectedMediaPlayer(
    val packageName: String,
    val appName: String,
    val trackTitle: String,
    val isPlaying: Boolean
)

class PureStereoApp : Application() {

    lateinit var engine: DualChannelDynamicsEngine
        private set

    lateinit var repository: EqRepository
        private set

    lateinit var adbTracker: AdbAudioFlingerTracker
        private set

    lateinit var rtaAnalyzer: LiveAudioSpectrumAnalyzer
        private set

    lateinit var testToneGenerator: StereoTestToneGenerator
        private set

    private val _detectedMediaPlayers = MutableStateFlow<List<DetectedMediaPlayer>>(emptyList())
    val detectedMediaPlayers: StateFlow<List<DetectedMediaPlayer>> = _detectedMediaPlayers.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        engine = DualChannelDynamicsEngine(applicationContext)
        repository = EqRepository(applicationContext, engine)
        adbTracker = AdbAudioFlingerTracker(applicationContext)
        rtaAnalyzer = LiveAudioSpectrumAnalyzer(applicationContext)
        engine.setAdbDumpGranted(adbTracker.isDumpPermissionGranted())
        testToneGenerator = StereoTestToneGenerator(
            packageName = packageName,
            onSessionOpened = { sid, pkg -> engine.onAudioSessionOpened(sid, pkg, source = "Built-in Test", streamSampleRateHz = 48000) },
            onSessionClosed = { sid, pkg -> engine.onAudioSessionClosed(sid, pkg) }
        )
    }

    fun updateDetectedMediaPlayers(players: List<DetectedMediaPlayer>) {
        _detectedMediaPlayers.value = players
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
