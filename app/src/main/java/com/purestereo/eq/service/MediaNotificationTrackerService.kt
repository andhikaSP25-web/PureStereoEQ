package com.purestereo.eq.service

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.purestereo.eq.DetectedMediaPlayer
import com.purestereo.eq.PureStereoApp

/**
 * Optional Advanced Player Tracker (like Poweramp Equalizer's Notification Listener permission).
 * Detects active MediaSessions from players (YouTube, Chrome, Tidal, Apple Music, etc.)
 * and keeps the global equalizer engine synchronized whenever media playback starts.
 */
class MediaNotificationTrackerService : NotificationListenerService() {

    private var mediaSessionManager: MediaSessionManager? = null

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        publishControllers(controllers.orEmpty())
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        mediaSessionManager = msm
        val component = ComponentName(this, MediaNotificationTrackerService::class.java)
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, component)
            publishControllers(msm.getActiveSessions(component))
        } catch (_: SecurityException) {
        }
    }

    override fun onListenerDisconnected() {
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Throwable) {
        }
        super.onListenerDisconnected()
    }

    private fun publishControllers(controllers: List<MediaController>) {
        val app = PureStereoApp.from(this)
        val mapped = controllers.map { controller ->
            val pkg = controller.packageName.orEmpty()
            val title = controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() } ?: "Active Media Stream"
            val artist = controller.metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }
            val displayTrack = if (artist != null) "$artist — $title" else title
            val state = controller.playbackState?.state
            val playing = state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING

            DetectedMediaPlayer(
                packageName = pkg,
                appName = resolveLabel(pkg),
                trackTitle = displayTrack,
                isPlaying = playing
            )
        }
        app.updateDetectedMediaPlayers(mapped)

        if (mapped.any { it.isPlaying } && app.repository.state.value.masterEnabled) {
            app.engine.updateState(app.repository.state.value)
        }
    }

    private fun resolveLabel(pkg: String): String {
        if (pkg.isBlank()) return "Media Player"
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getApplicationInfo(pkg, 0)
            }
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        }
    }

    companion object {
        fun isPermissionGranted(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ).orEmpty()
            return enabled.contains(context.packageName)
        }
    }
}
