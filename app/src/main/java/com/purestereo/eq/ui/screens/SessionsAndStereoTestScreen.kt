package com.purestereo.eq.ui.screens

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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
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
import com.purestereo.eq.service.AdbAudioFlingerTracker
import com.purestereo.eq.service.EqualizerForegroundService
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
    val clipboard = LocalClipboardManager.current
    var showDevicePresetMenu by remember { mutableStateOf(false) }
    var copiedBanner by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        copiedBanner?.let { msg ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PowerAmoledColors.PureEmerald.copy(alpha = 0.16f))
                    .border(1.dp, PowerAmoledColors.PureEmerald, RoundedCornerShape(12.dp))
                    .padding(10.dp)
            ) {
                Text(text = msg, color = PowerAmoledColors.PureEmerald, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // 1. Live Studio DSP Purity & Resolution Card
        SectionCard(title = "Studio 64-Bit Dual-Channel DSP Status") {
            val binHz = telemetry.sampleRateHz.toDouble() / telemetry.activeFftBlockSize.coerceAtLeast(512)
            InfoRow(
                label = "EQ Synthesis Architecture",
                value = telemetry.activeStageMode.label,
                valueColor = PowerAmoledColors.LeftCyan
            )
            InfoRow(
                label = "Band Overlap Mode",
                value = state.eqTopology.label,
                valueColor = PowerAmoledColors.PureEmerald
            )
            InfoRow(
                label = "FFT Resolution (Bass Accuracy)",
                value = "${telemetry.activeFftBlockSize} pts (${String.format(java.util.Locale.US, "%.1f", binHz)} Hz/bin)",
                valueColor = PowerAmoledColors.GainLowLime
            )
            InfoRow(
                label = "Dynamic Compression (MBC)",
                value = if (telemetry.isPureUncompressed) "0% (Pure Uncompressed Linear)" else "Soft Ceiling -0.8 dBFS",
                valueColor = if (telemetry.isPureUncompressed) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainMidYellow
            )
            InfoRow(
                label = "Effective Input Gain (L / R)",
                value = "L: ${formatDbOneDecimal(telemetry.effectivePreampLeftDb.toDouble())} dB  |  R: ${formatDbOneDecimal(telemetry.effectivePreampRightDb.toDouble())} dB"
            )
            InfoRow(
                label = "True-Peak Anti-Clip Offset",
                value = "${formatDbOneDecimal(telemetry.autoHeadroomDb.toDouble())} dB"
            )
            InfoRow(
                label = "Session Routing (Anti Double-EQ)",
                value = when {
                    telemetry.globalMixSuspendedForPerApp -> "Per-App Exclusive (Session 0 Paused ✓)"
                    telemetry.globalMixAttached -> "Global Output Mix (Session 0)"
                    else -> "Standby (Menunggu Sesi)"
                },
                valueColor = if (telemetry.globalMixSuspendedForPerApp) PowerAmoledColors.PureEmerald else PowerAmoledColors.TextPrimary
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

        // 2. ADB Poweramp-Style Advanced Player Tracking & Bluetooth Headroom Setup
        SectionCard(title = "ADB Advanced Player Tracking (Ala Poweramp EQ)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (telemetry.adbDumpGranted) "ADB DUMP Permission: AKTIF ✓" else "ADB DUMP Permission: Belum Aktif",
                        color = if (telemetry.adbDumpGranted) PowerAmoledColors.PureEmerald else PowerAmoledColors.GainMidYellow,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (telemetry.adbDumpGranted)
                            "Mendeteksi AudioSessionId & Sample Rate asli (44.1/48/96kHz) dari Spotify, YouTube, TikTok, dll."
                        else
                            "Jalankan 1 perintah ADB di bawah (lewat PC atau LADB/Shizuku di HP) agar EQ menangkap semua aplikasi & sample rate presisi tanpa double-EQ.",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = state.adbDumpTrackingEnabled,
                    onCheckedChange = { viewModel.setAdbDumpTrackingEnabled(it) }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Command 1: Grant DUMP (Brevent / LADB ready — no 'adb shell' prefix!)
            AdbCommandBox(
                title = "1. Salin untuk Brevent / LADB di HP (tambah 'adb shell' di depan jika dari PC):",
                command = AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD,
                onCopy = {
                    clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD))
                    copiedBanner = "Perintah Brevent/LADB disalin! Langsung tempel di Exec command Brevent."
                }
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Command 2: Disable BT Absolute Volume (Poweramp DVC Headroom)
            AdbCommandBox(
                title = "2. (Opsional TWS/Bluetooth) Matikan Absolute Volume (Brevent / LADB):",
                command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                onCopy = {
                    clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                    copiedBanner = "Perintah Disable Bluetooth Absolute Volume disalin! Putuskan & sambungkan ulang TWS."
                }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        viewModel.refreshAdbDumpStatusAndScan()
                        copiedBanner = if (telemetry.adbDumpGranted) {
                            "Memindai AudioFlinger aktif..."
                        } else {
                            "Izin DUMP belum terdeteksi. Pastikan perintah ADB sudah dijalankan tanpa error."
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.LeftCyan),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = if (telemetry.adbDumpGranted) "Scan Sesi AudioFlinger" else "Cek Status ADB",
                        color = PowerAmoledColors.BgPitchBlack,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // 3. Built-in Stereo L/R Test Signal Generator
        SectionCard(title = "Stereo L & R Verification Signal Generator") {
            Text(
                text = "Uji langsung pemisahan frekuensi jalur Kiri (L) dan Kanan (R) serta kehalusan bass 20–100 Hz tanpa distorsi.",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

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

        // 4. Global Audio Session Engine & Active Apps
        SectionCard(title = "Active Audio Sessions (Spotify, YouTube, Players)") {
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
                            "Aktif otomatis HANYA saat tidak ada sesi per-aplikasi (Anti Double-EQ)"
                        else
                            "Dibatasi OEM pada perangkat ini (Gunakan ADB DUMP di atas untuk per-app tracking)",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = state.globalMixFallback,
                    onCheckedChange = { viewModel.setGlobalMixFallback(it) }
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
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = s.appLabel,
                                color = PowerAmoledColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            val srInfo = if (s.streamSampleRateHz > 0) " • ${s.streamSampleRateHz} Hz" else ""
                            Text(
                                text = "Session #${s.sessionId} • ${s.source}$srInfo • Dual L/R Active",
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
        }
    }
}

@Composable
private fun AdbCommandBox(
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
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = command,
            color = PowerAmoledColors.LeftCyan,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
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
