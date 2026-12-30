package com.purestereo.eq.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.purestereo.eq.MainActivity
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EqualizerForegroundService : Service() {

    private val tag = "EqForegroundService"
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var app: PureStereoApp
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private var adbPollJob: Job? = null

    private val dynamicSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME).orEmpty()
            when (action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    if (sessionId >= 0) app.engine.onAudioSessionOpened(sessionId, pkg, source = "Broadcast")
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    if (sessionId > 0) app.engine.onAudioSessionClosed(sessionId, pkg)
                }
            }
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            app.engine.refreshHardwareAudioInfo()
            triggerSingleAdbScan()
            if (!configs.isNullOrEmpty() && app.repository.state.value.masterEnabled) {
                app.engine.updateState(app.repository.state.value)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = PureStereoApp.from(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        promoteToForeground()
        app.setServiceRunning(true)

        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        ContextCompat.registerReceiver(
            this,
            dynamicSessionReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        audioManager.registerAudioPlaybackCallback(playbackCallback, null)
        startAdbAudioFlingerPollingLoop()

        serviceScope.launch {
            combine(app.repository.state, app.engine.telemetry) { eqState, telemetry ->
                buildStatusNotification(
                    enabled = eqState.masterEnabled,
                    presetName = eqState.activePresetName,
                    channelsLinked = eqState.isChannelsIdentical,
                    sampleRateHz = telemetry.sampleRateHz,
                    fftBlock = telemetry.activeFftBlockSize,
                    sessionCount = telemetry.attachedSessions.size,
                    pureUncompressed = !eqState.safetyCeilingLimiter
                )
            }.collect { notification ->
                notificationManager.notify(NOTIFICATION_ID, notification)
            }
        }
    }

    private fun startAdbAudioFlingerPollingLoop() {
        adbPollJob?.cancel()
        adbPollJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val granted = app.adbTracker.isDumpPermissionGranted()
                app.engine.setAdbDumpGranted(granted)
                val eqState = app.repository.state.value
                if (granted && eqState.masterEnabled && eqState.adbDumpTrackingEnabled) {
                    if (audioManager.isMusicActive || app.engine.telemetry.value.attachedSessions.any { it.source == "ADB DUMP" }) {
                        val active = app.adbTracker.pollActivePlaybackSessions()
                        app.engine.syncAdbDumpedSessions(active)
                    }
                }
                delay(if (audioManager.isMusicActive) 2200L else 4500L)
            }
        }
    }

    private fun triggerSingleAdbScan() {
        serviceScope.launch(Dispatchers.IO) {
            val granted = app.adbTracker.isDumpPermissionGranted()
            app.engine.setAdbDumpGranted(granted)
            val eqState = app.repository.state.value
            if (granted && eqState.masterEnabled && eqState.adbDumpTrackingEnabled) {
                val active = app.adbTracker.pollActivePlaybackSessions()
                app.engine.syncAdbDumpedSessions(active)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_MASTER -> {
                val curr = app.repository.state.value.masterEnabled
                app.repository.setMasterEnabled(!curr)
            }
            ACTION_FORCE_ADB_SCAN -> {
                triggerSingleAdbScan()
            }
            ACTION_STOP_ENGINE -> {
                app.repository.setMasterEnabled(false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val sid = intent?.getIntExtra(EXTRA_SESSION_ID, -1) ?: -1
                val pkg = intent?.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
                if (sid >= 0) {
                    app.engine.onAudioSessionOpened(sid, pkg, source = "Broadcast")
                }
                triggerSingleAdbScan()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        app.setServiceRunning(false)
        adbPollJob?.cancel()
        serviceScope.cancel()
        try {
            unregisterReceiver(dynamicSessionReceiver)
        } catch (_: Throwable) {
        }
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun promoteToForeground() {
        val eq = app.repository.state.value
        val tel = app.engine.telemetry.value
        val notif = buildStatusNotification(
            enabled = eq.masterEnabled,
            presetName = eq.activePresetName,
            channelsLinked = eq.isChannelsIdentical,
            sampleRateHz = tel.sampleRateHz,
            fftBlock = tel.activeFftBlockSize,
            sessionCount = tel.attachedSessions.size,
            pureUncompressed = !eq.safetyCeilingLimiter
        )
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, fgsType)
        } catch (t: Throwable) {
            Log.w(tag, "Could not promote to foreground immediately", t)
        }
    }

    private fun buildStatusNotification(
        enabled: Boolean,
        presetName: String,
        channelsLinked: Boolean,
        sampleRateHz: Int,
        fftBlock: Int,
        sessionCount: Int,
        pureUncompressed: Boolean
    ): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val toggleIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, EqualizerForegroundService::class.java).apply {
                action = ACTION_TOGGLE_MASTER
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, EqualizerForegroundService::class.java).apply {
                action = ACTION_STOP_ENGINE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stereoTag = if (channelsLinked) "L+R" else "Dual L≠R"
        val modeTag = if (pureUncompressed) "0-Comp" else "Soft Ceiling"
        val srKhz = sampleRateHz / 1000
        val title = if (enabled) "PureStereo EQ • $presetName" else "PureStereo EQ • Bypassed"
        val subtitle = "$stereoTag • $modeTag • ${fftBlock}pt FFT • ${srKhz}kHz • $sessionCount sesi"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setOngoing(enabled)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, if (enabled) "Bypass" else "Enable", toggleIntent)
            .addAction(0, "Stop", stopIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "pure_stereo_global_engine"
        private const val NOTIFICATION_ID = 4801

        const val ACTION_TOGGLE_MASTER = "com.purestereo.eq.ACTION_TOGGLE_MASTER"
        const val ACTION_FORCE_ADB_SCAN = "com.purestereo.eq.ACTION_FORCE_ADB_SCAN"
        const val ACTION_STOP_ENGINE = "com.purestereo.eq.ACTION_STOP_ENGINE"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_PACKAGE_NAME = "extra_package_name"

        fun startOrSync(context: Context, sessionId: Int = -1, packageName: String = "") {
            val intent = Intent(context, EqualizerForegroundService::class.java).apply {
                if (sessionId >= 0) {
                    putExtra(EXTRA_SESSION_ID, sessionId)
                    putExtra(EXTRA_PACKAGE_NAME, packageName)
                }
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.w("EqForegroundService", "Background FGS start restricted: ${t.message}")
            }
        }

        fun triggerAdbScan(context: Context) {
            val intent = Intent(context, EqualizerForegroundService::class.java).apply {
                action = ACTION_FORCE_ADB_SCAN
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Throwable) {
            }
        }
    }
}
