package com.purestereo.eq.ui.screens

import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.purestereo.eq.data.EqRepository
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.model.StageResolutionMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.ThemeColorTarget
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.service.AdbAudioFlingerTracker
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun PresetsAndSettingsScreen(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    presets: List<StereoPreset>,
    deviceBindings: Map<String, String>,
    batteryUnrestricted: Boolean,
    scrollState: ScrollState,
    viewModel: EqViewModel,
    onRequestBatteryUnrestricted: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()

    val uiAccent = PowerAmoledColors.paletteColor(state.uiAccentColorIndex)
    val curveColor = PowerAmoledColors.paletteColor(state.curveAndMainRtaColorIndex)
    val leftColor = PowerAmoledColors.paletteColor(state.leftChannelColorIndex)

    var activeRouteMenuCategory by remember { mutableStateOf<OutputRouteCategory?>(null) }
    var isScanning by remember { mutableStateOf(false) }
    var scanFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var copyFeedback by remember { mutableStateOf<String?>(null) }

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
            .verticalScroll(scrollState)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Background Anti-Kill Protection & Active Audio Sessions
        SectionCard(title = "Latar Belakang & Sesi Audio") {
            val okColor = curveColor
            val warnColor = PowerAmoledColors.HeadroomWarnYellow
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (batteryUnrestricted) okColor.copy(alpha = 0.12f)
                        else warnColor.copy(alpha = 0.12f)
                    )
                    .border(
                        1.dp,
                        if (batteryUnrestricted) okColor.copy(alpha = 0.55f)
                        else warnColor.copy(alpha = 0.65f),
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
                        color = if (batteryUnrestricted) okColor else warnColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (batteryUnrestricted)
                            "Berjalan stabil di latar belakang tanpa dihentikan sistem."
                        else
                            "Ketuk Izinkan agar equalizer tidak dimatikan saat layar mati.",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp
                    )
                }
                if (!batteryUnrestricted) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(warnColor)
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

            val pureGlobalActive = state.globalMixFallback && telemetry.globalMixSupported

            SettingToggleRow(
                title = "Output Global",
                subtitle = "Proses semua audio HP langsung tanpa sesi untuk menghindari kresek saat pause/percepat.",
                checked = state.globalMixFallback,
                accentColor = uiAccent,
                onToggle = { viewModel.setGlobalMixFallback(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Perangkat: ${telemetry.outputDevice.displayName} (${telemetry.sampleRateHz / 1000} kHz)",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )

            if (pureGlobalActive) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(PowerAmoledColors.SurfaceCard)
                        .border(
                            1.dp,
                            if (telemetry.globalMixAttached) curveColor.copy(alpha = 0.45f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(10.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Output Global (Semua Audio)",
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (telemetry.globalMixAttached) {
                                "Aktif langsung tanpa sesi • ${telemetry.sampleRateHz / 1000} kHz"
                            } else {
                                "Siaga saat equalizer diaktifkan"
                            },
                            color = if (telemetry.globalMixAttached) curveColor else PowerAmoledColors.TextMuted,
                            fontSize = 10.sp
                        )
                    }
                    Text(
                        text = "L & R",
                        color = leftColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                CommandCopyBox(
                    title = "Opsional Bluetooth (Matikan Absolute Volume):",
                    command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                        copyFeedback = "Perintah Bluetooth disalin."
                    }
                )

                copyFeedback?.let { msg ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = msg,
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                if (state.globalMixFallback && !telemetry.globalMixSupported) {
                    Text(
                        text = "Perangkat ini membatasi Output Global langsung; dialihkan otomatis ke deteksi sesi.",
                        color = PowerAmoledColors.HeadroomWarnYellow,
                        fontSize = 10.5.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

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
                                    color = curveColor,
                                    fontSize = 10.sp
                                )
                            }
                            Text(
                                text = "L & R",
                                color = leftColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                SettingToggleRow(
                    title = if (telemetry.adbDumpGranted) "Deteksi Sesi ADB: Aktif ✓" else "Deteksi Sesi ADB: Belum Aktif",
                    subtitle = "Tangkap semua aplikasi musik & sample rate asli tanpa bentrok.",
                    checked = state.adbDumpTrackingEnabled,
                    accentColor = uiAccent,
                    onToggle = { viewModel.setAdbDumpTrackingEnabled(it) }
                )

                Spacer(modifier = Modifier.height(8.dp))

                CommandCopyBox(
                    title = "Perintah Izin Sesi (Brevent / LADB):",
                    command = AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD))
                        copyFeedback = "Perintah izin DUMP disalin."
                    }
                )

                Spacer(modifier = Modifier.height(6.dp))

                CommandCopyBox(
                    title = "Opsional Bluetooth (Matikan Absolute Volume):",
                    command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                        copyFeedback = "Perintah Bluetooth disalin."
                    }
                )

                copyFeedback?.let { msg ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = msg,
                        color = uiAccent,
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
                    colors = ButtonDefaults.buttonColors(containerColor = uiAccent),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isScanning) "Memindai..." else "Scan Sesi Audio",
                        color = PowerAmoledColors.BgPitchBlack,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }

                scanFeedback?.let { (message, ok) ->
                    Spacer(modifier = Modifier.height(6.dp))
                    val col = if (ok) curveColor else PowerAmoledColors.HeadroomWarnYellow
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
        }

        // 2. Separate 36-Color Standard Theme Customization (Horizontally Swipeable)
        SectionCard(title = "Warna Tampilan (36 Pilihan)") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Geser warna ke kiri • 36 warna standar yang mudah dikenali.",
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { viewModel.resetThemeColors() }) {
                    Text("Reset", color = uiAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            ColorPaletteSelectorBlock(
                label = ThemeColorTarget.EQ_FADERS.label,
                selectedIndex = state.eqFaderColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.EQ_FADERS, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = ThemeColorTarget.LEFT_CHANNEL.label,
                selectedIndex = state.leftChannelColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.LEFT_CHANNEL, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = ThemeColorTarget.RIGHT_CHANNEL.label,
                selectedIndex = state.rightChannelColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.RIGHT_CHANNEL, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = ThemeColorTarget.CURVE_MAIN_RTA.label,
                selectedIndex = state.curveAndMainRtaColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.CURVE_MAIN_RTA, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = ThemeColorTarget.UI_ACCENT.label,
                selectedIndex = state.uiAccentColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.UI_ACCENT, it) }
            )
        }

        // 3. Sound Character, Frequency Strength & Dual/Combined RTA Controls
        SectionCard(title = "Suara & Grafik RTA") {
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
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (sel) uiAccent.copy(alpha = 0.18f) else PowerAmoledColors.SurfaceCard)
                            .border(1.dp, if (sel) uiAccent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
                            .clickable { viewModel.setEqTopology(topo) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = topo.label,
                            color = if (sel) uiAccent else PowerAmoledColors.TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // User-configurable Frequency Strength (50% - 200%, default 100% identical to v3.2.4)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Kekuatan Frekuensi: ${state.eqScalePercent}%",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (state.eqScalePercent != 100) {
                    Text(
                        text = "Reset 100%",
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { viewModel.setEqScalePercent(100) }
                    )
                }
            }
            Text(
                text = "Atur daya dorong frekuensi dari lembut (50%) sampai sangat kuat (200%).",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 10.5.sp,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
            )
            val strengthPresets = remember {
                listOf(
                    100 to "Standar",
                    130 to "Kuat",
                    160 to "Tinggi",
                    200 to "Maks"
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                strengthPresets.forEach { (pct, label) ->
                    val sel = state.eqScalePercent == pct
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (sel) uiAccent.copy(alpha = 0.20f) else PowerAmoledColors.SurfaceCard)
                            .border(1.dp, if (sel) uiAccent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                            .clickable { viewModel.setEqScalePercent(pct) }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (sel) uiAccent else PowerAmoledColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                }
            }
            Slider(
                value = state.eqScalePercent.toFloat().coerceIn(50f, 200f),
                onValueChange = { viewModel.setEqScalePercent((it / 5f).roundToInt() * 5) },
                valueRange = 50f..200f,
                colors = SliderDefaults.colors(
                    thumbColor = uiAccent,
                    activeTrackColor = uiAccent
                )
            )

            Spacer(modifier = Modifier.height(4.dp))

            val widthLabel = when {
                state.smoothnessQMultiplier < 0.85 -> "Lebar (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                state.smoothnessQMultiplier <= 1.08 -> "Standar (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                else -> "Sempit (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Lebar Filter (Q): $widthLabel",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (kotlin.math.abs(state.smoothnessQMultiplier - 1.0) >= 0.02) {
                    Text(
                        text = "Reset 1.00x",
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { viewModel.setSmoothness(1.0) }
                    )
                }
            }
            Slider(
                value = state.smoothnessQMultiplier.toFloat(),
                onValueChange = { viewModel.setSmoothness(it.toDouble()) },
                valueRange = 0.65f..1.50f,
                colors = SliderDefaults.colors(
                    thumbColor = uiAccent,
                    activeTrackColor = uiAccent
                )
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Feature #4: Optional Sub-Sonic / High-Pass Filter (20–35 Hz, 24 dB/oct Butterworth)
            SettingToggleRow(
                title = "Filter Sub-Sonic (20–35 Hz)",
                subtitle = "Potong getaran sub-bass liar agar speaker & headset tetap bersih saat bass tinggi.",
                checked = state.subsonicEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setSubsonicEnabled(it) }
            )

            if (state.subsonicEnabled) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Batas Potong: ${state.subsonicFreqHz} Hz",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "High-Pass 24 dB/okt",
                        color = curveColor,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                val subsonicChips = remember { listOf(20, 25, 30, 35) }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    subsonicChips.forEach { hz ->
                        val sel = state.subsonicFreqHz == hz
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (sel) curveColor.copy(alpha = 0.20f) else PowerAmoledColors.SurfaceCard)
                                .border(1.dp, if (sel) curveColor else PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                                .clickable { viewModel.setSubsonicFreqHz(hz) }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "$hz Hz",
                                color = if (sel) curveColor else PowerAmoledColors.TextSecondary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Slider(
                    value = state.subsonicFreqHz.toFloat().coerceIn(20f, 35f),
                    onValueChange = { viewModel.setSubsonicFreqHz(it.roundToInt()) },
                    valueRange = 20f..35f,
                    steps = 14,
                    colors = SliderDefaults.colors(
                        thumbColor = curveColor,
                        activeTrackColor = curveColor
                    )
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = "RTA Gabungan (Kotak Kurva Panjang)",
                subtitle = "Tampilkan grafik gabungan L+R di dalam kotak garis kurva utama.",
                checked = state.combinedRtaEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setCombinedRtaEnabled(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = "RTA Terpisah (RTA L & RTA R)",
                subtitle = "Tampilkan 2 kotak grafik sinyal Kiri & Kanan secara berdampingan.",
                checked = state.liveSpectrumEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setLiveSpectrumEnabled(it) }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Feature #5: Automatic Preset Per Output Device (Speaker HP, Headset Kabel, Bluetooth, USB DAC)
            SettingToggleRow(
                title = "Preset Otomatis Per Perangkat",
                subtitle = "Ingat & ganti preset otomatis saat berpindah Speaker HP, Headset Kabel, atau Bluetooth.",
                checked = state.autoDevicePresetEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setAutoDevicePresetEnabled(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutputRouteCategory.entries.forEach { category ->
                    val isCurrentRoute = telemetry.outputDevice.routeCategory == category
                    val boundId = deviceBindings[category.routeKey]
                    val boundLabel = when {
                        boundId == EqRepository.DEVICE_BINDING_MANUAL -> "Tidak Diubah (Manual)"
                        boundId != null -> presets.firstOrNull { it.id == boundId }?.name ?: "Ingat Otomatis"
                        state.autoDevicePresetEnabled -> "Ingat Otomatis"
                        else -> "Belum Diatur"
                    }
                    val labelColor = when {
                        !state.autoDevicePresetEnabled && boundId == null -> PowerAmoledColors.TextMuted
                        boundId == EqRepository.DEVICE_BINDING_MANUAL -> PowerAmoledColors.TextSecondary
                        boundId != null -> curveColor
                        else -> uiAccent
                    }

                    Box {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(PowerAmoledColors.SurfaceCard)
                                .border(
                                    width = 1.dp,
                                    color = if (isCurrentRoute) curveColor.copy(alpha = 0.55f) else PowerAmoledColors.BorderSubtle,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable { activeRouteMenuCategory = category }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = category.label,
                                        color = PowerAmoledColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (isCurrentRoute) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(curveColor.copy(alpha = 0.18f))
                                                .padding(horizontal = 6.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                text = "Aktif",
                                                color = curveColor,
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = boundLabel,
                                    color = labelColor,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                            Text(
                                text = "Pilih",
                                color = uiAccent,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        DropdownMenu(
                            expanded = activeRouteMenuCategory == category,
                            onDismissRequest = { activeRouteMenuCategory = null },
                            modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Ingat Otomatis (Terakhir Dipakai)",
                                        color = uiAccent,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                },
                                onClick = {
                                    if (!state.autoDevicePresetEnabled) {
                                        viewModel.setAutoDevicePresetEnabled(true)
                                    }
                                    viewModel.bindPresetToRoute(category.routeKey, null)
                                    activeRouteMenuCategory = null
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Tidak Diubah (Manual)",
                                        color = PowerAmoledColors.TextSecondary
                                    )
                                },
                                onClick = {
                                    viewModel.bindPresetToRoute(category.routeKey, EqRepository.DEVICE_BINDING_MANUAL)
                                    activeRouteMenuCategory = null
                                }
                            )
                            presets.forEach { preset ->
                                val isBound = boundId == preset.id
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = preset.name,
                                            color = if (isBound) curveColor else PowerAmoledColors.TextPrimary,
                                            fontWeight = if (isBound) FontWeight.Bold else FontWeight.Normal
                                        )
                                    },
                                    onClick = {
                                        viewModel.bindPresetToRoute(category.routeKey, preset.id)
                                        activeRouteMenuCategory = null
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // 4. Audio Smoothness & FFT Resolution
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
                        accentColor = curveColor,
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
                        accentColor = uiAccent,
                        onClick = { viewModel.setFftBlockSize(block) }
                    )
                }
            }
        }

        // 5. Output Limits & System Startup
        SectionCard(title = "Output & Sistem") {
            SettingToggleRow(
                title = "Auto 0 dB",
                subtitle = "Turunkan gain otomatis jika kurva melewati batas 0 dB.",
                checked = state.autoPreampHeadroom,
                accentColor = uiAccent,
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
                        thumbColor = curveColor,
                        activeTrackColor = curveColor
                    )
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Kunci Slider Equalizer",
                subtitle = "Cegah slider tergeser tidak sengaja (bisa juga lewat ikon gembok).",
                checked = state.slidersLocked,
                accentColor = uiAccent,
                onToggle = { viewModel.toggleSlidersLocked() }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Limiter Pengaman",
                subtitle = "Biarkan nonaktif untuk suara murni tanpa kompresi.",
                checked = state.safetyCeilingLimiter,
                accentColor = uiAccent,
                onToggle = { viewModel.toggleSafetyLimiter() }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Rentang Gain ±24 dB",
                subtitle = "Perluas batas slider frekuensi dari ±15 dB ke ±24 dB.",
                checked = state.maxGainRangeDb > 18.0,
                accentColor = uiAccent,
                onToggle = { enabled -> viewModel.setMaxGainRange(if (enabled) 24.0 else 15.0) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Mulai Otomatis saat HP Menyala",
                subtitle = "Jalankan equalizer otomatis setelah restart perangkat.",
                checked = state.startOnBoot,
                accentColor = uiAccent,
                onToggle = { viewModel.setStartOnBoot(it) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Kunci Layar Mati",
                subtitle = "Jaga layar tetap menyala (standby tidak mati) saat aplikasi dibuka.",
                checked = state.keepScreenOn,
                accentColor = uiAccent,
                onToggle = { viewModel.setKeepScreenOn(it) }
            )
        }
    }
}

@Composable
private fun ColorPaletteSelectorBlock(
    label: String,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val palette = PowerAmoledColors.Palette36
    val selectedOption = palette[selectedIndex.coerceIn(0, palette.lastIndex)]
    val rowScrollState = rememberScrollState()

    // Pair the 36 swatches into 18 vertical columns of 2 rows:
    // Col 0..5 = classic 12, Col 6..11 = warna umum, Col 12..17 = warna menarik AMOLED
    val columns = remember(palette) {
        val topRow = palette.filterIndexed { i, _ -> (i / 6) % 2 == 0 }
        val bottomRow = palette.filterIndexed { i, _ -> (i / 6) % 2 == 1 }
        topRow.indices.map { col ->
            topRow[col] to bottomRow.getOrNull(col)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(PowerAmoledColors.SurfaceCard)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = selectedOption.name,
                    color = selectedOption.color,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "→",
                    color = PowerAmoledColors.TextMuted,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Horizontally swipeable 2-row strip of all 36 distinct non-red AMOLED colors
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rowScrollState),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            columns.forEach { (topSwatch, bottomSwatch) ->
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ColorSwatchCircle(
                        color = topSwatch.color,
                        isSelected = topSwatch.index == selectedOption.index,
                        onClick = { onSelect(topSwatch.index) }
                    )
                    if (bottomSwatch != null) {
                        ColorSwatchCircle(
                            color = bottomSwatch.color,
                            isSelected = bottomSwatch.index == selectedOption.index,
                            onClick = { onSelect(bottomSwatch.index) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColorSwatchCircle(
    color: Color,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = if (isSelected) 1f else 0.86f))
            .border(
                width = if (isSelected) 2.5.dp else 1.dp,
                color = if (isSelected) Color.White else Color.Black.copy(alpha = 0.35f),
                shape = CircleShape
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        if (isSelected) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(PowerAmoledColors.BgPitchBlack)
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
            Text("Aktif", color = accentColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CommandCopyBox(
    title: String,
    command: String,
    accentColor: Color,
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
                color = accentColor,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = command,
            color = accentColor,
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
    accentColor: Color,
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
        Switch(
            checked = checked,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = PowerAmoledColors.BgPitchBlack,
                checkedTrackColor = accentColor
            )
        )
    }
}
