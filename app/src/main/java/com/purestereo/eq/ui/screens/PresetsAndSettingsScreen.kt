package com.purestereo.eq.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.service.AdbAudioFlingerTracker
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun PresetsAndSettingsScreen(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    presets: List<StereoPreset>,
    deviceBindings: Map<String, String>,
    batteryUnrestricted: Boolean,
    viewModel: EqViewModel,
    onRequestBatteryUnrestricted: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    var showDevicePresetMenu by remember { mutableStateOf(false) }
    var isScanning by remember { mutableStateOf(false) }
    var scanFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var copyFeedback by remember { mutableStateOf<String?>(null) }

    // Auto-clear scan notification cleanly after 3.5 seconds (never gets stuck)
    LaunchedEffect(scanFeedback) {
        if (scanFeedback != null) {
            delay(3500L)
            scanFeedback = null
        }
    }

    LaunchedEffect(copyFeedback) {
        if (copyFeedback != null) {
            delay(2500L)
            copyFeedback = null
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Background Protection & Active Audio Sessions
        SectionCard(title = "Latar Belakang & Sesi Audio") {
            // Crucial Anti-Kill Battery Unrestricted Status
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (batteryUnrestricted) PowerAmoledColors.PureEmerald.copy(alpha = 0.12f)
                        else PowerAmoledColors.GainHighOrange.copy(alpha = 0.14f)
                    )
                    .border(
                        1.dp,
                        if (batteryUnrestricted) PowerAmoledColors.PureEmerald.copy(alpha = 0.55f)
                        else PowerAmoledColors.GainHighOrange.copy(alpha = 0.7f),
                        RoundedCornerShape(12.dp)
                    )
                    .clickable(enabled = !batteryUnrestricted) { onRequestBatteryUnrestricted() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = if (batteryUnrestricted) "Proteksi Background: Aktif ✓" else "Cegah Aplikasi Mati di Background",
                        color = if (batteryUnrestricted) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainHighOrange,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (batteryUnrestricted)
                            "Berjalan bebas di latar belakang tanpa dihentikan sistem."
                        else
                            "Ketuk Izinkan agar equalizer tidak dimatikan sistem saat layar mati.",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                if (!batteryUnrestricted) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.GainHighOrange)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "Izinkan",
                            color = PowerAmoledColors.BgPitchBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            SettingToggleRow(
                title = "Output Global",
                subtitle = "Proses suara otomatis saat pemutar musik tidak mengirim sesi khusus.",
                checked = state.globalMixFallback,
                onToggle = { viewModel.setGlobalMixFallback(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Active Audio Sessions List
            Text(
                text = "Perangkat: ${telemetry.outputDevice.displayName} (${telemetry.sampleRateHz / 1000} kHz)",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )

            if (telemetry.attachedSessions.isEmpty()) {
                Text(
                    text = "Belum ada pemutar musik aktif.",
                    color = PowerAmoledColors.TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            } else {
                telemetry.attachedSessions.forEach { s ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.SurfaceCard)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = s.appLabel,
                                color = PowerAmoledColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val srInfo = if (s.streamSampleRateHz > 0) "${s.streamSampleRateHz / 1000} kHz" else "Aktif"
                            Text(
                                text = "Sesi #${s.sessionId} • $srInfo",
                                color = PowerAmoledColors.PureEmerald,
                                fontSize = 10.sp
                            )
                        }
                        Text(
                            text = "L & R",
                            color = PowerAmoledColors.LeftCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // ADB DUMP Advanced Session Tracking + Fixed Scan Notification
            SettingToggleRow(
                title = if (telemetry.adbDumpGranted) "Deteksi Sesi ADB: Aktif ✓" else "Deteksi Sesi ADB: Belum Aktif",
                subtitle = "Tangkap semua aplikasi musik & sample rate asli tanpa bentrok.",
                checked = state.adbDumpTrackingEnabled,
                onToggle = { viewModel.setAdbDumpTrackingEnabled(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            CommandCopyBox(
                title = "Perintah Izin Sesi (Brevent / LADB):",
                command = AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD,
                onCopy = {
                    clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD))
                    copyFeedback = "Perintah izin DUMP disalin."
                }
            )

            Spacer(modifier = Modifier.height(6.dp))

            CommandCopyBox(
                title = "Opsional Bluetooth (Matikan Absolute Volume):",
                command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                onCopy = {
                    clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                    copyFeedback = "Perintah Bluetooth disalin."
                }
            )

            copyFeedback?.let { msg ->
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = msg,
                    color = PowerAmoledColors.GainLowLime,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = {
                    if (isScanning) return@Button
                    isScanning = true
                    scope.launch {
                        val res = viewModel.scanAudioSessions()
                        isScanning = false
                        scanFeedback = when {
                            !res.dumpPermissionGranted ->
                                "Izin DUMP belum aktif. Jalankan perintah di atas terlebih dahulu." to false
                            res.appSessions.isNotEmpty() -> {
                                val names = res.appSessions.joinToString(", ") { it.appLabel }
                                "Terdeteksi ${res.appSessions.size} sesi aktif: $names" to true
                            }
                            res.globalMixActive ->
                                "Izin aktif • Belum ada musik diputar (Output Global siap)." to true
                            else ->
                                "Izin aktif • Putar lagu untuk mendeteksi sesi." to true
                        }
                    }
                },
                enabled = !isScanning,
                colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.LeftCyan),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = if (isScanning) "Memindai..." else "Scan Sesi Audio",
                    color = PowerAmoledColors.BgPitchBlack,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp
                )
            }

            // Inline, auto-clearing scan feedback right below the button
            scanFeedback?.let { (message, ok) ->
                Spacer(modifier = Modifier.height(6.dp))
                val col = if (ok) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainMidYellow
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(col.copy(alpha = 0.14f))
                        .border(1.dp, col.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = message,
                        color = col,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        // 2. Sound Character, Dual RTA & Device Preset
        SectionCard(title = "Suara & Tampilan") {
            Text(
                text = "Mode Band",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                EqTopology.entries.forEach { topo ->
                    val sel = state.eqTopology == topo
                    val accent = if (topo == EqTopology.CASCADE) PowerAmoledColors.PureEmerald else PowerAmoledColors.LeftCyan
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (sel) accent.copy(alpha = 0.18f) else PowerAmoledColors.SurfaceCard)
                            .border(1.dp, if (sel) accent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
                            .clickable { viewModel.setEqTopology(topo) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = topo.label,
                            color = if (sel) accent else PowerAmoledColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val widthLabel = when {
                state.smoothnessQMultiplier < 0.85 -> "Lebar (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                state.smoothnessQMultiplier <= 1.08 -> "Standar (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                else -> "Sempit (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
            }
            Text(
                text = "Lebar Filter (Q): $widthLabel",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = state.smoothnessQMultiplier.toFloat(),
                onValueChange = { viewModel.setSmoothness(it.toDouble()) },
                valueRange = 0.65f..1.50f,
                colors = SliderDefaults.colors(
                    thumbColor = PowerAmoledColors.LeftCyan,
                    activeTrackColor = PowerAmoledColors.LeftCyan
                )
            )

            Spacer(modifier = Modifier.height(4.dp))

            SettingToggleRow(
                title = "Grafik RTA L & R",
                subtitle = "Tampilkan spektrum frekuensi kiri & kanan secara langsung.",
                checked = state.liveSpectrumEnabled,
                onToggle = { viewModel.setLiveSpectrumEnabled(it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            val boundPresetId = deviceBindings[telemetry.outputDevice.deviceKey]
            val boundPresetName = presets.firstOrNull { it.id == boundPresetId }?.name ?: "Manual"
            Box {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(PowerAmoledColors.SurfaceCard)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                        .clickable { showDevicePresetMenu = true }
                        .padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Preset Otomatis (${telemetry.outputDevice.routeType})",
                            color = PowerAmoledColors.TextSecondary,
                            fontSize = 11.sp
                        )
                        Text(
                            text = boundPresetName,
                            color = PowerAmoledColors.GainLowLime,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text("Pilih", color = PowerAmoledColors.LeftCyan, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }

                DropdownMenu(
                    expanded = showDevicePresetMenu,
                    onDismissRequest = { showDevicePresetMenu = false },
                    modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                ) {
                    DropdownMenuItem(
                        text = { Text("Manual (Tidak otomatis)", color = PowerAmoledColors.TextSecondary) },
                        onClick = {
                            viewModel.bindPresetToCurrentDevice(null)
                            showDevicePresetMenu = false
                        }
                    )
                    presets.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name, color = PowerAmoledColors.TextPrimary) },
                            onClick = {
                                viewModel.bindPresetToCurrentDevice(preset.id)
                                showDevicePresetMenu = false
                            }
                        )
                    }
                }
            }
        }

        // 3. Audio Smoothness & FFT Resolution
        SectionCard(title = "Kualitas Audio") {
            Text(
                text = "Kehalusan Frekuensi",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StageResolutionMode.entries.forEach { mode ->
                    val selected = state.stageResolutionMode == mode
                    ChoiceOptionRow(
                        title = mode.label,
                        subtitle = mode.detail,
                        selected = selected,
                        accentColor = PowerAmoledColors.PureEmerald,
                        onClick = { viewModel.setStageResolutionMode(mode) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "Resolusi Bass (FFT)",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FftBlockSize.entries.forEach { block ->
                    val selected = state.fftBlockSize == block
                    ChoiceOptionRow(
                        title = block.label,
                        subtitle = block.detail,
                        selected = selected,
                        accentColor = PowerAmoledColors.LeftCyan,
                        onClick = { viewModel.setFftBlockSize(block) }
                    )
                }
            }
        }

        // 4. Output Limits & System Startup
        SectionCard(title = "Output & Sistem") {
            SettingToggleRow(
                title = "Auto 0 dB",
                subtitle = "Turunkan gain otomatis jika kurva melewati batas 0 dB.",
                checked = state.autoPreampHeadroom,
                onToggle = { viewModel.toggleAutoPreamp() }
            )

            if (state.autoPreampHeadroom) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Batas Puncak: ${formatDbOneDecimal(state.headroomMarginDb)} dB",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = (-state.headroomMarginDb).toFloat().coerceIn(0.0f, 6.0f),
                    onValueChange = { viewModel.setHeadroomMarginDb(-it.toDouble()) },
                    valueRange = 0.0f..6.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = PowerAmoledColors.PureEmerald,
                        activeTrackColor = PowerAmoledColors.PureEmerald
                    )
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Limiter Pengaman",
                subtitle = "Biarkan nonaktif untuk suara murni tanpa kompresi.",
                checked = state.safetyCeilingLimiter,
                onToggle = { viewModel.toggleSafetyLimiter() }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Rentang Gain ±24 dB",
                subtitle = "Perluas batas slider frekuensi dari ±15 dB ke ±24 dB.",
                checked = state.maxGainRangeDb > 18.0,
                onToggle = { enabled -> viewModel.setMaxGainRange(if (enabled) 24.0 else 15.0) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Mulai Otomatis saat HP Menyala",
                subtitle = "Jalankan equalizer otomatis setelah restart perangkat.",
                checked = state.startOnBoot,
                onToggle = { viewModel.setStartOnBoot(it) }
            )
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(16.dp))
            .padding(14.dp)
    ) {
        Text(
            text = title,
            color = PowerAmoledColors.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(8.dp))
        content()
    }
}

@Composable
private fun ChoiceOptionRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) accentColor.copy(alpha = 0.14f) else PowerAmoledColors.SurfaceCard)
            .border(1.dp, if (selected) accentColor else PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = if (selected) accentColor else PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
            Text(text = subtitle, color = PowerAmoledColors.TextSecondary, fontSize = 10.sp)
        }
        if (selected) {
            Text("Aktif", color = PowerAmoledColors.GainLowLime, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CommandCopyBox(
    title: String,
    command: String,
    onCopy: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PowerAmoledColors.SurfaceCard)
            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
            .clickable { onCopy() }
            .padding(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = PowerAmoledColors.TextSecondary,
                fontSize = 10.sp,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "SALIN",
                color = PowerAmoledColors.GainLowLime,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = command,
            color = PowerAmoledColors.LeftCyan,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
            Text(text = title, color = PowerAmoledColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(text = subtitle, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onToggle)
    }
}
