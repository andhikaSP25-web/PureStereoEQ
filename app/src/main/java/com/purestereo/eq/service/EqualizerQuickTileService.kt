package com.purestereo.eq.service

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.purestereo.eq.PureStereoApp
import com.purestereo.eq.R
import com.purestereo.eq.model.AppLanguage
import com.purestereo.eq.ui.i18n.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Android Quick Settings Tile for one-tap EqualizerSP ON/OFF control and live preset readout
 * directly from the system notification shade without opening the app.
 */
class EqualizerQuickTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var syncJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val app = PureStereoApp.from(applicationContext)
        val snap = app.repository.state.value
        updateTileUi(snap.masterEnabled, snap.activePresetName, snap.appLanguage)

        syncJob?.cancel()
        syncJob = tileScope.launch {
            app.repository.awaitInitialLoad()
            val latest = app.repository.state.value
            updateTileUi(latest.masterEnabled, latest.activePresetName, latest.appLanguage)
        }
    }

    override fun onStopListening() {
        syncJob?.cancel()
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = PureStereoApp.from(applicationContext)
        val current = app.repository.state.value
        val nextEnabled = !current.masterEnabled
        app.repository.setMasterEnabled(nextEnabled)
        if (nextEnabled) {
            EqualizerForegroundService.startOrSync(applicationContext)
        }
        updateTileUi(nextEnabled, current.activePresetName, current.appLanguage)
    }

    private fun updateTileUi(enabled: Boolean, activePresetName: String, language: AppLanguage) {
        val tile = qsTile ?: return
        val strings = AppStrings.forLanguage(language)
        val cleanPreset = activePresetName.removeSuffix(" *").ifBlank { "Flat" }
        tile.label = getString(R.string.app_name)
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_eq)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) cleanPreset else strings.inactive
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = if (enabled) "${strings.active} • $cleanPreset" else strings.inactive
        }
        tile.updateTile()
    }

    companion object {
        fun requestTileSync(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, EqualizerQuickTileService::class.java)
                )
            } catch (_: Throwable) {
            }
        }
    }
}
