package com.purestereo.eq.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import com.purestereo.eq.PureStereoApp

/**
 * Intercepts global Android audio session open/close broadcasts, boot, app updates,
 * and self-heal keep-alive wakeup broadcasts.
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
                    app.engine.onAudioSessionOpened(sessionId, pkg)
                    if (app.repository.state.value.masterEnabled) {
                        EqualizerForegroundService.startOrSync(context, sessionId, pkg)
                    }
                }
            }

            AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
                val pkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)
                if (sessionId > 0) {
                    app.engine.onAudioSessionClosed(sessionId, pkg)
                }
            }

            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                val eqState = app.repository.state.value
                if (eqState.startOnBoot && eqState.masterEnabled) {
                    EngineKeepAliveJobService.schedulePeriodic(context)
                    app.engine.updateState(eqState, immediate = true)
                    EqualizerForegroundService.startOrSync(context)
                }
            }

            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_KEEPALIVE_RESTART -> {
                val eqState = app.repository.state.value
                if (eqState.masterEnabled) {
                    EngineKeepAliveJobService.schedulePeriodic(context)
                    app.engine.updateState(eqState, immediate = true)
                    EqualizerForegroundService.startOrSync(context)
                }
            }
        }
    }

    companion object {
        const val ACTION_KEEPALIVE_RESTART = "com.purestereo.eq.ACTION_KEEPALIVE_RESTART"
    }
}
