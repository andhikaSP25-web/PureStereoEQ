package com.purestereo.eq

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.audiofx.AudioEffect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.i18n.AppStrings
import com.purestereo.eq.ui.i18n.LocalAppStrings
import com.purestereo.eq.ui.screens.EqualizerMainScreen
import com.purestereo.eq.ui.screens.PresetsAndSettingsScreen
import com.purestereo.eq.ui.theme.PowerAmoledColors
import com.purestereo.eq.ui.theme.PureStereoTheme
import kotlinx.coroutines.launch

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

        lifecycleScope.launch {
            viewModel.eqState.collect { st ->
                applyKeepScreenOnFlag(st.keepScreenOn)
            }
        }

        setContent {
            PureStereoRootApp(
                viewModel = viewModel,
                onRequestRtaPermission = {
                    rtaPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                },
                onRequestBatteryUnrestricted = {
                    requestIgnoreBatteryOptimizations()
                },
                onOpenBackgroundPrioritySettings = {
                    openOemBackgroundPrioritySettings()
                }
            )
        }
    }

    private fun applyKeepScreenOnFlag(keepOn: Boolean) {
        if (keepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.ensureEngineServiceStarted()
        viewModel.startRtaIfEnabled()
        viewModel.startHardwareMonitorIfEnabled()
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOnFlag(viewModel.eqState.value.keepScreenOn)
        viewModel.refreshBatteryStatus()
        viewModel.refreshMasterVolume()
        lifecycleScope.launch {
            viewModel.scanAudioSessions()
        }
        viewModel.startRtaIfEnabled()
        viewModel.startHardwareMonitorIfEnabled()
    }

    override fun onStop() {
        viewModel.stopRta()
        viewModel.stopHardwareMonitor()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureControlPanelAudioSession(intent)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            window?.decorView?.post { viewModel.refreshMasterVolume() }
            window?.decorView?.postDelayed({ viewModel.refreshMasterVolume() }, 65L)
        }
        return handled
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val handled = super.onKeyUp(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            window?.decorView?.post { viewModel.refreshMasterVolume() }
        }
        return handled
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (viewModel.refreshBatteryStatus()) return
        try {
            val directIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(directIntent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Opens vendor-specific AutoStart / Background Priority settings (Xiaomi/HyperOS, Oppo/Realme,
     * Vivo, Samsung, Huawei/Honor, OnePlus, ASUS) when present, falling back to Android App Details
     * so users can set Battery = Unrestricted & AutoStart in one tap.
     */
    private fun openOemBackgroundPrioritySettings() {
        val oemTargets = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
            ComponentName("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity")
        )
        for (cn in oemTargets) {
            try {
                val intent = Intent().setComponent(cn)
                if (packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null) {
                    startActivity(intent)
                    return
                }
            } catch (_: Throwable) {
            }
        }
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Throwable) {
        }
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
    onRequestRtaPermission: () -> Unit,
    onRequestBatteryUnrestricted: () -> Unit,
    onOpenBackgroundPrioritySettings: () -> Unit
) {
    val eqState by viewModel.eqState.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val allPresets by viewModel.allPresets.collectAsState()
    val deviceBindings by viewModel.deviceBindings.collectAsState()
    val batteryUnrestricted by viewModel.batteryUnrestricted.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    // Hoisted scroll states survive tab switches so Pengaturan & Equalizer faders never jump back to start!
    val eqFaderScrollState = rememberScrollState()
    val settingsScrollState = rememberScrollState()

    val uiAccent = PowerAmoledColors.paletteColor(eqState.uiAccentColorIndex)
    val curveAccent = PowerAmoledColors.paletteColor(eqState.curveAndMainRtaColorIndex)
    val rightAccent = PowerAmoledColors.paletteColor(eqState.rightChannelColorIndex)

    LaunchedEffect(
        selectedTab,
        telemetry.primarySessionId,
        eqState.liveSpectrumEnabled,
        eqState.combinedRtaEnabled,
        eqState.outputPeakMeterEnabled,
        eqState.hardwareMonitorEnabled
    ) {
        viewModel.setEqualizerTabVisible(selectedTab == 0)
    }

    val localizedStrings = remember(eqState.appLanguage) { AppStrings.forLanguage(eqState.appLanguage) }

    CompositionLocalProvider(LocalAppStrings provides localizedStrings) {
        PureStereoTheme(
            primaryAccent = uiAccent,
            secondaryAccent = curveAccent,
            tertiaryAccent = rightAccent
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(PowerAmoledColors.BgPitchBlack)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        0 -> {
                            val masterVolumePercent by viewModel.masterVolumePercent.collectAsState()
                            EqualizerMainScreen(
                                state = eqState,
                                telemetry = telemetry,
                                curveDataFlow = viewModel.curveData,
                                rtaSnapshotFlow = viewModel.rtaSnapshot,
                                presets = allPresets,
                                masterVolumePercent = masterVolumePercent,
                                faderScrollState = eqFaderScrollState,
                                viewModel = viewModel,
                                onJumpToSettings = { selectedTab = 1 },
                                onRequestRtaPermission = onRequestRtaPermission
                            )
                        }
                        else -> PresetsAndSettingsScreen(
                            state = eqState,
                            telemetry = telemetry,
                            presets = allPresets,
                            deviceBindings = deviceBindings,
                            batteryUnrestricted = batteryUnrestricted,
                            scrollState = settingsScrollState,
                            viewModel = viewModel,
                            onRequestBatteryUnrestricted = onRequestBatteryUnrestricted,
                            onOpenBackgroundPrioritySettings = onOpenBackgroundPrioritySettings
                        )
                    }
                }

                PowerampBottomNavDock(
                    selectedTab = selectedTab.coerceIn(0, 1),
                    accentColor = uiAccent,
                    onSelectTab = { selectedTab = it }
                )
            }
        }
    }
}

@Composable
private fun PowerampBottomNavDock(
    selectedTab: Int,
    accentColor: Color,
    onSelectTab: (Int) -> Unit
) {
    val strings = LocalAppStrings.current
    val items: List<Pair<ImageVector, String>> = listOf(
        Icons.Default.Equalizer to strings.tabEqualizer,
        Icons.Default.Tune to strings.tabSettings
    )

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .height(46.dp)
            .clip(RoundedCornerShape(23.dp))
            .background(PowerAmoledColors.SurfaceCard)
            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.5f), RoundedCornerShape(23.dp))
            .padding(4.dp)
    ) {
        val pillWidth = maxWidth / items.size
        val pillOffsetState = animateDpAsState(
            targetValue = pillWidth * selectedTab.coerceIn(0, items.lastIndex),
            animationSpec = spring(dampingRatio = 0.80f, stiffness = 420f),
            label = "bottom_nav_sliding_pill"
        )

        // Smooth Sliding Pill Indicator (layout/placement phase only — zero recompositions!)
        Box(
            modifier = Modifier
                .offset { IntOffset(pillOffsetState.value.roundToPx(), 0) }
                .width(pillWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(19.dp))
                .background(accentColor.copy(alpha = 0.18f))
                .border(1.dp, accentColor.copy(alpha = 0.45f), RoundedCornerShape(19.dp))
        )

        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEachIndexed { index, (icon, label) ->
                val active = selectedTab == index
                val iconTint by animateColorAsState(
                    targetValue = if (active) accentColor else PowerAmoledColors.TextMuted,
                    animationSpec = tween(durationMillis = 180),
                    label = "nav_icon_tint_$index"
                )
                val labelColor by animateColorAsState(
                    targetValue = if (active) PowerAmoledColors.TextPrimary else PowerAmoledColors.TextMuted,
                    animationSpec = tween(durationMillis = 180),
                    label = "nav_label_color_$index"
                )
                val interactionSource = remember { MutableInteractionSource() }
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(19.dp))
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null
                        ) { onSelectTab(index) },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = iconTint,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = label,
                        color = labelColor,
                        fontSize = 12.sp,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium
                    )
                }
            }
        }
    }
}

