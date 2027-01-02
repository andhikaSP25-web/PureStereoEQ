package com.purestereo.eq.service

import android.app.AlarmManager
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
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.purestereo.eq.MainActivity
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.R
import com.purestereo.eq.model.AppLanguage
import com.purestereo.eq.ui.i18n.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class EqualizerForegroundService : Service() {

    private data class NotifSnapshot(
        val enabled: Boolean,
        val presetName: String,
        val channelsLinked: Boolean,
        val sampleRateHz: Int,
        val sessionLabel: String,
        val appLanguage: AppLanguage
    )

    private val tag = "EqForegroundService"
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var app: PureStereoApp
    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var powerManager: PowerManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var adbPollJob: Job? = null
    private var postCallRecoveryJob: Job? = null
    private var audioModeListenerApi31: Any? = null
    private var explicitStopRequested = false
    @Volatile
    private var wasInVoiceCall = false
    @Volatile
    private var lastAudioActiveElapsedMs: Long = 0L

    private fun handleAudioModeTransition(currentMode: Int) {
        val nowInCall = isVoiceCallAudioMode(currentMode)
        val endedCall = wasInVoiceCall && !nowInCall
        wasInVoiceCall = nowInCall
        if (endedCall) {
            postCallRecoveryJob?.cancel()
            postCallRecoveryJob = serviceScope.launch {
                // Stage 1: Allow AudioFlinger to finish switching from voice SCO/call route to media
                delay(650L)
                if (!isVoiceCallAudioMode(audioManager.mode) && app.repository.state.value.masterEnabled) {
                    app.engine.recoverAfterVoiceCall()
                    triggerSingleAdbScan()
                    syncWakeLockState()
                }
                // Stage 2: Catch delayed Bluetooth HFP -> A2DP media route restoration
                delay(1400L)
                if (!isVoiceCallAudioMode(audioManager.mode) && app.repository.state.value.masterEnabled) {
                    app.engine.refreshHardwareAudioInfo()
                    app.engine.verifyAttachedSessionsHealthy()
                    triggerSingleAdbScan()
                }
            }
        }
    }

    private val dynamicSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_USER_PRESENT,
                AudioManager.ACTION_AUDIO_BECOMING_NOISY,
                "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED" -> {
                    app.engine.refreshHardwareAudioInfo()
                    handleAudioModeTransition(audioManager.mode)
                    if (app.repository.state.value.masterEnabled && !isVoiceCallAudioMode(audioManager.mode)) {
                        promoteToForeground()
                        app.engine.verifyAttachedSessionsHealthy()
                        triggerSingleAdbScan()
                    }
                    syncWakeLockState()
                    return
                }
            }
            if (app.engine.isPureGlobalOutputActive()) return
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
            handleAudioModeTransition(audioManager.mode)
            if (isVoiceCallAudioMode(audioManager.mode)) return
            if (!configs.isNullOrEmpty()) {
                lastAudioActiveElapsedMs = SystemClock.elapsedRealtime()
            }
            syncWakeLockState()
            val eqState = app.repository.state.value
            if (eqState.globalMixFallback && app.engine.isPureGlobalOutputActive()) {
                if (eqState.masterEnabled) {
                    if (!app.engine.telemetry.value.globalMixAttached) {
                        app.engine.updateState(eqState, immediate = true)
                    } else {
                        app.engine.verifyAttachedSessionsHealthy()
                    }
                }
                return
            }
            app.engine.refreshHardwareAudioInfo()
            triggerSingleAdbScan()
            if (!configs.isNullOrEmpty() && eqState.masterEnabled) {
                app.engine.updateState(eqState)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        explicitStopRequested = false
        app = PureStereoApp.from(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wasInVoiceCall = isVoiceCallAudioMode(audioManager.mode)

        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PureStereoEQ:AudioEngineLock").apply {
            setReferenceCounted(false)
        }

        createNotificationChannel()
        promoteToForeground()
        app.setServiceRunning(true)
        EngineKeepAliveJobService.schedulePeriodic(this)
        syncWakeLockState()

        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED")
        }
        ContextCompat.registerReceiver(
            this,
            dynamicSessionReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED
        )
        audioManager.registerAudioPlaybackCallback(playbackCallback, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val modeListener = AudioManager.OnModeChangedListener { mode ->
                    handleAudioModeTransition(mode)
                }
                audioManager.addOnModeChangedListener(ContextCompat.getMainExecutor(this), modeListener)
                audioModeListenerApi31 = modeListener
            } catch (_: Throwable) {
            }
        }
        startAdbAudioFlingerPollingLoop()

        serviceScope.launch {
            combine(app.repository.state, app.engine.telemetry) { eqState, telemetry ->
                val strings = AppStrings.forLanguage(eqState.appLanguage)
                val appSessions = telemetry.attachedSessions.filter { it.sessionId > 0 }
                val sessionLabel = when {
                    telemetry.isPureGlobalMode && telemetry.globalMixAttached -> strings.globalOutputTitle
                    appSessions.size == 1 -> appSessions[0].appLabel
                    appSessions.size > 1 -> "${appSessions.size} ${strings.active}"
                    telemetry.globalMixAttached -> strings.globalOutputTitle
                    else -> strings.standbyStatus
                }
                NotifSnapshot(
                    enabled = eqState.masterEnabled,
                    presetName = eqState.activePresetName.removeSuffix(" *"),
                    channelsLinked = eqState.isChannelsIdentical,
                    sampleRateHz = telemetry.sampleRateHz,
                    sessionLabel = sessionLabel,
                    appLanguage = eqState.appLanguage
                )
            }
                .distinctUntilChanged()
                .collect { snap ->
                    syncWakeLockState()
                    val notification = buildStatusNotification(snap)
                    notificationManager.notify(NOTIFICATION_ID, notification)
                    EqualizerQuickTileService.requestTileSync(applicationContext)
                }
        }
    }

    private fun syncWakeLockState() {
        try {
            val eqEnabled = app.repository.state.value.masterEnabled
            val tel = app.engine.telemetry.value
            val hasAppSessions = tel.attachedSessions.any { it.sessionId > 0 }
            val nowMs = SystemClock.elapsedRealtime()
            val musicActive = audioManager.isMusicActive
            if (musicActive || hasAppSessions) {
                lastAudioActiveElapsedMs = nowMs
            }
            // Hold a 90-second grace window after pause/track change so Doze never stalls DSP mid-playlist
            val withinGraceWindow = lastAudioActiveElapsedMs > 0L && (nowMs - lastAudioActiveElapsedMs) < 90_000L
            val shouldHold = eqEnabled && (musicActive || hasAppSessions || withinGraceWindow)
            val wl = wakeLock ?: return
            if (shouldHold) {
                // Renew bounded 20-minute partial wakelock during active audio so Doze never stalls DSP
                wl.acquire(20L * 60L * 1000L)
            } else if (wl.isHeld) {
                wl.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun startAdbAudioFlingerPollingLoop() {
        adbPollJob?.cancel()
        adbPollJob = serviceScope.launch(Dispatchers.IO) {
            var tickCount = 0
            while (isActive) {
                tickCount++
                val currentAudioMode = audioManager.mode
                handleAudioModeTransition(currentAudioMode)
                val inCall = isVoiceCallAudioMode(currentAudioMode)
                syncWakeLockState()
                val eqState = app.repository.state.value
                val musicActive = !inCall && audioManager.isMusicActive
                val pureGlobal = eqState.globalMixFallback && app.engine.isPureGlobalOutputActive()
                if (!inCall) {
                    if (pureGlobal) {
                        if (eqState.masterEnabled) {
                            if (!app.engine.telemetry.value.globalMixAttached) {
                                app.engine.updateState(eqState, immediate = true)
                            } else if (musicActive || tickCount % 3 == 0) {
                                app.engine.verifyAttachedSessionsHealthy()
                            }
                        }
                    } else {
                        val granted = app.adbTracker.isDumpPermissionGranted()
                        app.engine.setAdbDumpGranted(granted)
                        if (granted && eqState.masterEnabled && eqState.adbDumpTrackingEnabled) {
                            val hasAdbSession = app.engine.telemetry.value.attachedSessions.any { it.source == "ADB DUMP" }
                            if (musicActive || hasAdbSession) {
                                val active = app.adbTracker.pollActivePlaybackSessions()
                                app.engine.syncAdbDumpedSessions(active)
                            }
                        }
                        if (eqState.masterEnabled && (musicActive || tickCount % 3 == 0)) {
                            app.engine.verifyAttachedSessionsHealthy()
                        }
                    }
                }
                delay(if (musicActive) 2500L else 5000L)
            }
        }
    }

    private fun triggerSingleAdbScan() {
        if (app.engine.isPureGlobalOutputActive()) return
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
            ACTION_STOP_ENGINE -> {
                explicitStopRequested = true
                app.repository.setMasterEnabled(false)
                EngineKeepAliveJobService.cancelAll(this)
                releaseWakeLockSafely()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MASTER -> {
                promoteToForeground()
                val next = !app.repository.state.value.masterEnabled
                app.repository.setMasterEnabled(next)
                if (next) {
                    EngineKeepAliveJobService.schedulePeriodic(this)
                }
            }
            ACTION_FORCE_ADB_SCAN -> {
                promoteToForeground()
                triggerSingleAdbScan()
            }
            ACTION_REPOST_NOTIFICATION -> {
                if (!explicitStopRequested && app.repository.state.value.masterEnabled) {
                    promoteToForeground()
                    app.engine.verifyAttachedSessionsHealthy()
                }
            }
            else -> {
                explicitStopRequested = false
                promoteToForeground()
                EngineKeepAliveJobService.schedulePeriodic(this)
                val pureGlobal = app.engine.isPureGlobalOutputActive()
                if (!pureGlobal) {
                    val sid = intent?.getIntExtra(EXTRA_SESSION_ID, -1) ?: -1
                    val pkg = intent?.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
                    if (sid >= 0) {
                        app.engine.onAudioSessionOpened(sid, pkg, source = "Broadcast")
                    }
                    triggerSingleAdbScan()
                } else {
                    val eqState = app.repository.state.value
                    if (eqState.masterEnabled && !app.engine.telemetry.value.globalMixAttached) {
                        app.engine.updateState(eqState, immediate = true)
                    }
                }
                if (app.repository.state.value.masterEnabled) {
                    app.engine.verifyAttachedSessionsHealthy()
                }
            }
        }
        syncWakeLockState()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep equalizer alive at top foreground priority when user swipes app from Recent Apps!
        if (!explicitStopRequested && app.repository.state.value.masterEnabled) {
            promoteToForeground()
            scheduleSelfHealAlarm(1500L)
            EngineKeepAliveJobService.scheduleQuickRevive(this, 1800L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        val shouldRevive = !explicitStopRequested && app.repository.state.value.masterEnabled
        app.setServiceRunning(false)
        adbPollJob?.cancel()
        postCallRecoveryJob?.cancel()
        serviceScope.cancel()
        releaseWakeLockSafely()
        try {
            unregisterReceiver(dynamicSessionReceiver)
        } catch (_: Throwable) {
        }
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Throwable) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                (audioModeListenerApi31 as? AudioManager.OnModeChangedListener)?.let {
                    audioManager.removeOnModeChangedListener(it)
                }
                audioModeListenerApi31 = null
            } catch (_: Throwable) {
            }
        }
        if (shouldRevive) {
            scheduleSelfHealAlarm(1500L)
            EngineKeepAliveJobService.scheduleQuickRevive(this, 1800L)
        }
        super.onDestroy()
    }

    private fun releaseWakeLockSafely() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun scheduleSelfHealAlarm(delayMs: Long) {
        try {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val reviveIntent = Intent(this, AudioSessionReceiver::class.java).apply {
                action = AudioSessionReceiver.ACTION_KEEPALIVE_RESTART
            }
            val pi = PendingIntent.getBroadcast(
                this,
                4899,
                reviveIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                alarmManager.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        } catch (t: Throwable) {
            Log.w(tag, "Self-heal alarm skipped: ${t.message}")
        }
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
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun currentNotifSnapshot(): NotifSnapshot {
        val eq = app.repository.state.value
        val tel = app.engine.telemetry.value
        val strings = AppStrings.forLanguage(eq.appLanguage)
        val appSessions = tel.attachedSessions.filter { it.sessionId > 0 }
        val sessionLabel = when {
            tel.isPureGlobalMode && tel.globalMixAttached -> strings.globalOutputTitle
            appSessions.size == 1 -> appSessions[0].appLabel
            appSessions.size > 1 -> "${appSessions.size} ${strings.active}"
            tel.globalMixAttached -> strings.globalOutputTitle
            else -> strings.standbyStatus
        }
        return NotifSnapshot(
            enabled = eq.masterEnabled,
            presetName = eq.activePresetName.removeSuffix(" *"),
            channelsLinked = eq.isChannelsIdentical,
            sampleRateHz = tel.sampleRateHz,
            sessionLabel = sessionLabel,
            appLanguage = eq.appLanguage
        )
    }

    private fun promoteToForeground() {
        val notif = buildStatusNotification(currentNotifSnapshot())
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

    private fun buildStatusNotification(snap: NotifSnapshot): Notification {
        val strings = AppStrings.forLanguage(snap.appLanguage)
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

        val repostIntent = PendingIntent.getService(
            this,
            103,
            Intent(this, EqualizerForegroundService::class.java).apply {
                action = ACTION_REPOST_NOTIFICATION
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stereoTag = if (snap.channelsLinked) "Stereo L+R" else "Stereo L≠R"
        val srKhz = if (snap.sampleRateHz % 1000 == 0) {
            "${snap.sampleRateHz / 1000} kHz"
        } else {
            String.format(java.util.Locale.US, "%.1f kHz", snap.sampleRateHz / 1000.0)
        }
        val title = if (snap.enabled) "EqualizerSP • ${snap.presetName}" else "EqualizerSP • ${strings.inactive}"
        val subtitle = "$stereoTag • $srKhz • ${snap.sessionLabel}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_eq)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openAppIntent)
            .setDeleteIntent(repostIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, if (snap.enabled) strings.disable else strings.enable, toggleIntent)
            .addAction(0, strings.close, stopIntent)
            .build()
            .apply {
                flags = flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT
            }
    }

    companion object {
        private const val CHANNEL_ID = "pure_stereo_global_engine"
        private const val NOTIFICATION_ID = 4801

        const val ACTION_TOGGLE_MASTER = "com.purestereo.eq.ACTION_TOGGLE_MASTER"
        const val ACTION_FORCE_ADB_SCAN = "com.purestereo.eq.ACTION_FORCE_ADB_SCAN"
        const val ACTION_REPOST_NOTIFICATION = "com.purestereo.eq.ACTION_REPOST_NOTIFICATION"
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
                EngineKeepAliveJobService.scheduleQuickRevive(context, 1500L)
            }
        }

        fun triggerAdbScan(context: Context) {
            val app = PureStereoApp.from(context)
            if (app.serviceRunning.value) {
                val intent = Intent(context, EqualizerForegroundService::class.java).apply {
                    action = ACTION_FORCE_ADB_SCAN
                }
                try {
                    context.startService(intent)
                } catch (_: Throwable) {
                }
            } else if (app.repository.state.value.masterEnabled) {
                startOrSync(context)
            }
        }

        fun isVoiceCallAudioMode(mode: Int): Boolean {
            return mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_RINGTONE ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    (mode == AudioManager.MODE_CALL_SCREENING ||
                        mode == AudioManager.MODE_CALL_REDIRECT ||
                        mode == AudioManager.MODE_COMMUNICATION_REDIRECT))
        }
    }
}
