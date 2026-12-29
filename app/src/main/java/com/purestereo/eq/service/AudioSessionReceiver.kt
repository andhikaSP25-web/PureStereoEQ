package com.purestereo.eq.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.audiofx.AudioEffect
import com.purestereo.eq.PureStereoApp

/**
 * Intercepts global Android audio session open/close broadcasts from Spotify, YouTube Music,
 * VLC, Apple Music, Tidal, Musicolet, and system boot events.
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

            Intent.ACTION_BOOT_COMPLETED -> {
                val eqState = app.repository.state.value
                if (eqState.startOnBoot && eqState.masterEnabled) {
                    EqualizerForegroundService.startOrSync(context)
                }
            }
        }
    }
}
