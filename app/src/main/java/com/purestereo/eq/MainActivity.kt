package com.purestereo.eq

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.audiofx.AudioEffect
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.screens.EqualizerMainScreen
import com.purestereo.eq.ui.screens.PresetsAndSettingsScreen
import com.purestereo.eq.ui.screens.SessionsAndStereoTestScreen
import com.purestereo.eq.ui.theme.PowerAmoledColors
import com.purestereo.eq.ui.theme.PureStereoTheme

class MainActivity : ComponentActivity() {

    private val viewModel: EqViewModel by viewModels()

    private val runtimePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.engine.refreshHardwareAudioInfo()
        viewModel.ensureEngineServiceStarted()
        viewModel.startRtaIfEnabled()
    }

    private val rtaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.setLiveSpectrumEnabled(true)
            viewModel.startRtaIfEnabled()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        super.onCreate(savedInstanceState)

        requestOptionalPermissionsAndStartEngine()
        captureControlPanelAudioSession(intent)

        setContent {
            PureStereoTheme {
                PureStereoRootApp(
                    viewModel = viewModel,
                    onRequestRtaPermission = {
                        rtaPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.startRtaIfEnabled()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAdbDumpStatusAndScan()
        viewModel.startRtaIfEnabled()
    }

    override fun onStop() {
        viewModel.stopRta()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureControlPanelAudioSession(intent)
    }

    private fun captureControlPanelAudioSession(intent: Intent?) {
        if (intent?.action == AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL) {
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            val callerPkg = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)
                ?: callingPackage.orEmpty()
            if (sessionId >= 0) {
                viewModel.engine.onAudioSessionOpened(sessionId, callerPkg, source = "Control Panel")
            }
        }
    }

    private fun requestOptionalPermissionsAndStartEngine() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            runtimePermissionLauncher.launch(needed.toTypedArray())
        } else {
            viewModel.ensureEngineServiceStarted()
            viewModel.startRtaIfEnabled()
        }
    }
}

@Composable
private fun PureStereoRootApp(
    viewModel: EqViewModel,
    onRequestRtaPermission: () -> Unit
) {
    val eqState by viewModel.eqState.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val curveData by viewModel.curveData.collectAsState()
    val rtaSnapshot by viewModel.rtaSnapshot.collectAsState()
    val allPresets by viewModel.allPresets.collectAsState()
    val deviceBindings by viewModel.deviceBindings.collectAsState()
    val testSignalState by viewModel.testSignalState.collectAsState()
    val detectedPlayers by viewModel.detectedPlayers.collectAsState()
    val serviceRunning by viewModel.serviceRunning.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }

    // Re-attach Live RTA Visualizer cleanly whenever primary active session changes
    LaunchedEffect(telemetry.primarySessionId, eqState.liveSpectrumEnabled) {
        viewModel.startRtaIfEnabled()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        Box(modifier = Modifier.weight(1f)) {
            when (selectedTab) {
                0 -> EqualizerMainScreen(
                    state = eqState,
                    telemetry = telemetry,
                    curveData = curveData,
                    rtaSnapshot = rtaSnapshot,
                    presets = allPresets,
                    viewModel = viewModel,
                    onJumpToSessions = { selectedTab = 1 },
                    onRequestRtaPermission = onRequestRtaPermission
                )
                1 -> SessionsAndStereoTestScreen(
                    state = eqState,
                    telemetry = telemetry,
                    testState = testSignalState,
                    detectedPlayers = detectedPlayers,
                    serviceRunning = serviceRunning,
                    presets = allPresets,
                    deviceBindings = deviceBindings,
                    viewModel = viewModel
                )
                else -> PresetsAndSettingsScreen(
                    state = eqState,
                    viewModel = viewModel
                )
            }
        }

        PowerampBottomNavDock(
            selectedTab = selectedTab,
            onSelectTab = { selectedTab = it }
        )
    }
}

@Composable
private fun PowerampBottomNavDock(
    selectedTab: Int,
    onSelectTab: (Int) -> Unit
) {
    val items: List<Pair<ImageVector, String>> = listOf(
        Icons.Default.Equalizer to "Equalizer",
        Icons.Default.Tune to "Stereo & Sessions",
        Icons.Default.Menu to "Presets & DSP"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(PowerAmoledColors.SurfaceCard)
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { index, (icon, desc) ->
                val active = selectedTab == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(40.dp)
                        .padding(horizontal = 8.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(if (active) Color.White.copy(alpha = 0.08f) else Color.Transparent)
                        .clickable { onSelectTab(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = desc,
                        tint = if (active) Color.White else PowerAmoledColors.TextMuted,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    }
}
