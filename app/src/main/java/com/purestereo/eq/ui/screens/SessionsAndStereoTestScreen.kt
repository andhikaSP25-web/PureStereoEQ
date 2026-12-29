package com.purestereo.eq.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.DetectedMediaPlayer
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.TestRoutingMode
import com.purestereo.eq.audio.TestSignalState
import com.purestereo.eq.audio.TestSignalType
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.service.EqualizerForegroundService
import com.purestereo.eq.service.MediaNotificationTrackerService
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.theme.PowerAmoledColors

@Composable
fun SessionsAndStereoTestScreen(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    testState: TestSignalState,
    detectedPlayers: List<DetectedMediaPlayer>,
    serviceRunning: Boolean,
    presets: List<StereoPreset>,
    deviceBindings: Map<String, String>,
    viewModel: EqViewModel,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val notifListenerGranted = remember(detectedPlayers) {
        MediaNotificationTrackerService.isPermissionGranted(context)
    }
    var showDevicePresetMenu by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Live DSP Purity & Stereo Headroom Card
        SectionCard(title = "Pure 64-Bit Dual-Channel DSP Status") {
            InfoRow(
                label = "Pipeline Architecture",
                value = "64-Bit Biquad → 2x64-Band PreEQ",
                valueColor = PowerAmoledColors.LeftCyan
            )
            InfoRow(
                label = "Dynamic Compression (MBC)",
                value = if (telemetry.isPureUncompressed) "0% (Bypassed / Pure Linear)" else "Safety Ceiling -0.2 dBFS",
                valueColor = if (telemetry.isPureUncompressed) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainMidYellow
            )
            InfoRow(
                label = "Effective Input Gain (L / R)",
                value = "L: ${formatDbOneDecimal(telemetry.effectivePreampLeftDb.toDouble())} dB  |  R: ${formatDbOneDecimal(telemetry.effectivePreampRightDb.toDouble())} dB"
            )
            InfoRow(
                label = "Auto-Preamp Anti-Clip Offset",
                value = "${formatDbOneDecimal(telemetry.autoHeadroomDb.toDouble())} dB"
            )
            InfoRow(
                label = "Output Hardware & Sample Rate",
                value = "${telemetry.outputDevice.displayName} (${telemetry.sampleRateHz} Hz)"
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Per-Device Auto-Preset Binding
            val boundPresetId = deviceBindings[telemetry.outputDevice.deviceKey]
            val boundPresetName = presets.firstOrNull { it.id == boundPresetId }?.name ?: "Manual (Tidak terikat otomatis)"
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
                    Column {
                        Text(
                            text = "Auto-Preset untuk ${telemetry.outputDevice.displayName}",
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
                    Text("Ubah", color = PowerAmoledColors.LeftCyan, fontSize = 12.sp)
                }

                DropdownMenu(
                    expanded = showDevicePresetMenu,
                    onDismissRequest = { showDevicePresetMenu = false },
                    modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                ) {
                    DropdownMenuItem(
                        text = { Text("Tidak terikat (Manual)", color = PowerAmoledColors.TextSecondary) },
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

        // 2. Built-in Stereo L/R Test Signal Generator
        SectionCard(title = "Stereo L & R Verification Signal Generator") {
            Text(
                text = "Uji langsung pemisahan frekuensi jalur Kiri (L) dan Kanan (R) serta kejernihan headroom tanpa membuka aplikasi pemutar luar.",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Signal Type Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TestSignalType.entries.forEach { type ->
                    val sel = testState.signalType == type
                    ChoicePill(
                        text = type.label,
                        selected = sel,
                        accent = PowerAmoledColors.GainLowLime,
                        onClick = { viewModel.setTestSignalType(type) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // L / R Routing Isolation Chips
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                TestRoutingMode.entries.forEach { mode ->
                    val sel = testState.routingMode == mode
                    val accent = when (mode) {
                        TestRoutingMode.LEFT_ONLY -> PowerAmoledColors.LeftCyan
                        TestRoutingMode.RIGHT_ONLY -> PowerAmoledColors.RightOrange
                        else -> PowerAmoledColors.PureEmerald
                    }
                    ChoicePill(
                        text = mode.label,
                        selected = sel,
                        accent = accent,
                        onClick = { viewModel.setTestRoutingMode(mode) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Button(
                onClick = { viewModel.toggleTestSignal() },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (testState.isPlaying) PowerAmoledColors.GainHighOrange else PowerAmoledColors.LeftCyan
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = if (testState.isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = PowerAmoledColors.BgPitchBlack
                )
                Spacer(modifier = Modifier.width(6.dp))
                val freqNote = if (testState.isPlaying && testState.currentFreqHz > 0) {
                    " (${testState.currentFreqHz} Hz)"
                } else ""
                Text(
                    text = if (testState.isPlaying) "Stop Test Signal$freqNote" else "Play Stereo Test Signal",
                    color = PowerAmoledColors.BgPitchBlack,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        // 3. Global Audio Session Engine & Active Apps
        SectionCard(title = "Global Audio Sessions (Spotify, YouTube, Players)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Background Foreground Engine",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (serviceRunning) "Aktif menjaga EQ global di latar belakang" else "Service belum berjalan",
                        color = if (serviceRunning) PowerAmoledColors.PureEmerald else PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Button(
                    onClick = { EqualizerForegroundService.startOrSync(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.SurfaceThumb)
                ) {
                    Text(if (serviceRunning) "Re-Sync" else "Start", color = PowerAmoledColors.TextPrimary, fontSize = 12.sp)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Global Output Mix (Session 0 Fallback)",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (telemetry.globalMixSupported)
                            "Menangkap pemutar yang tidak menyiarkan AudioSessionId"
                        else
                            "Dibatasi driver OEM pada perangkat ini (Per-App Session tetap aktif)",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = state.globalMixFallback,
                    onCheckedChange = { viewModel.setGlobalMixFallback(it) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Notification Listener Advanced Player Tracking Permission Card
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(PowerAmoledColors.SurfaceCard)
                    .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable {
                        try {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        } catch (_: Throwable) {
                        }
                    }
                    .padding(10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Advanced Media Player Tracking",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (notifListenerGranted)
                            "Izin aktif • Mendeteksi MediaSession YouTube, Spotify, dll."
                        else
                            "Ketuk untuk mengaktifkan izin Notification Listener (seperti Poweramp EQ)",
                        color = if (notifListenerGranted) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainMidYellow,
                        fontSize = 11.sp
                    )
                }
                Text(
                    text = if (notifListenerGranted) "ON" else "Setup",
                    color = PowerAmoledColors.LeftCyan,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "Attached DynamicsProcessing Sessions (${telemetry.attachedSessions.size}):",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )

            if (telemetry.attachedSessions.isEmpty()) {
                Text(
                    text = "Belum ada sesi terpasang. Putar musik di Spotify / YouTube Music atau tekan Play Stereo Test Signal di atas.",
                    color = PowerAmoledColors.TextMuted,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            } else {
                telemetry.attachedSessions.forEach { s ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 5.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(PowerAmoledColors.SurfaceCard)
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = s.appLabel,
                                color = PowerAmoledColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "Session #${s.sessionId} • Dual 64-Band L/R Active",
                                color = PowerAmoledColors.PureEmerald,
                                fontSize = 10.sp
                            )
                        }
                        Text(
                            text = "2-CH",
                            color = PowerAmoledColors.LeftCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (detectedPlayers.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Active Media Controllers:",
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                detectedPlayers.forEach { mp ->
                    Text(
                        text = "• ${mp.appName}: ${mp.trackTitle} ${if (mp.isPlaying) "(Playing)" else "(Paused)"}",
                        color = if (mp.isPlaying) PowerAmoledColors.GainLowLime else PowerAmoledColors.TextMuted,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun SectionCard(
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
private fun InfoRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color = PowerAmoledColors.TextPrimary
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
        Text(text = value, color = valueColor, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ChoicePill(
    text: String,
    selected: Boolean,
    accent: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) accent.copy(alpha = 0.18f) else PowerAmoledColors.SurfaceCard)
            .border(1.dp, if (selected) accent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = if (selected) accent else PowerAmoledColors.TextSecondary,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1
        )
    }
}
