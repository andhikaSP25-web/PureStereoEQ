package com.purestereo.eq.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import com.purestereo.eq.PureStereoApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Intercepts global Android audio session open/close broadcasts, boot, app updates,
 * and self-heal keep-alive wakeup broadcasts — awaiting DataStore load on cold starts.
 */
class AudioSessionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = PureStereoApp.from(context)

        when (action) {
            AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME).orEmpty()
                if (sessionId >= 0) {
                    val pending = goAsync()
                    receiverScope.launch {
                        try {
                            app.repository.awaitInitialLoad()
                            val eqState = app.repository.state.value
                            if (eqState.globalMixFallback && app.engine.isPureGlobalOutputActive()) {
                                if (eqState.masterEnabled) {
                                    if (!app.serviceRunning.value) {
                                        EqualizerForegroundService.startOrSync(context.applicationContext)
                                    } else if (!app.engine.telemetry.value.globalMixAttached) {
                                        app.engine.updateState(eqState, immediate = true)
                                    }
                                }
                            } else {
                                app.engine.onAudioSessionOpened(sessionId, pkg)
                                if (eqState.masterEnabled) {
                                    EqualizerForegroundService.startOrSync(context.applicationContext, sessionId, pkg)
                                }
                            }
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }

            AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)
                if (sessionId > 0 && !app.engine.isPureGlobalOutputActive()) {
                    app.engine.onAudioSessionClosed(sessionId, pkg)
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                val pending = goAsync()
                receiverScope.launch {
                    try {
                        app.repository.awaitInitialLoad()
                        val eqState = app.repository.state.value
                        if (eqState.startOnBoot && eqState.masterEnabled) {
                            EngineKeepAliveJobService.schedulePeriodic(context.applicationContext)
                            app.engine.updateState(eqState, immediate = true)
                            EqualizerForegroundService.startOrSync(context.applicationContext)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }

            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_KEEPALIVE_RESTART -> {
                val pending = goAsync()
                receiverScope.launch {
                    try {
                        app.repository.awaitInitialLoad()
                        val eqState = app.repository.state.value
                        if (eqState.masterEnabled) {
                            EngineKeepAliveJobService.schedulePeriodic(context.applicationContext)
                            app.engine.updateState(eqState, immediate = true)
                            EqualizerForegroundService.startOrSync(context.applicationContext)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        const val ACTION_KEEPALIVE_RESTART = "com.purestereo.eq.ACTION_KEEPALIVE_RESTART"
    }
}
