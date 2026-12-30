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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.FftBlockSize
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.theme.PowerAmoledColors

@Composable
fun PresetsAndSettingsScreen(
    state: StereoEqState,
    viewModel: EqViewModel,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    var autoEqInput by remember { mutableStateOf("") }
    var importTarget by remember { mutableStateOf(TargetChannel.BOTH) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var jsonTransferBox by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        statusBanner?.let { msg ->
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

        // 1. Studio FFT Resolution & Anti-Distortion Architecture (THE CORE OF SMOOTH BASS!)
        SectionCard(title = "Resolusi FFT & Kehalusan Frekuensi (Anti Pecah)") {
            Text(
                text = "Ukuran blok FFT menentukan ketajaman pemisahan sub-bass (20–100 Hz). Gunakan 8192 atau 16384 agar transisi frekuensi sehalus Poweramp tanpa aliasing.",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FftBlockSize.entries.forEach { block ->
                    val selected = state.fftBlockSize == block
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (selected) PowerAmoledColors.LeftCyan.copy(alpha = 0.16f)
                                else PowerAmoledColors.SurfaceCard
                            )
                            .border(
                                1.dp,
                                if (selected) PowerAmoledColors.LeftCyan else PowerAmoledColors.BorderSubtle,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable { viewModel.setFftBlockSize(block) }
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = block.label,
                                color = if (selected) PowerAmoledColors.LeftCyan else PowerAmoledColors.TextPrimary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = block.detail,
                                color = PowerAmoledColors.TextSecondary,
                                fontSize = 10.sp
                            )
                        }
                        if (selected) {
                            Text(
                                text = "AKTIF",
                                color = PowerAmoledColors.GainLowLime,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            SettingToggleRow(
                title = "Dual-Stage Staggered EQ (Pre 32 + Post 32 = 63 Langkah)",
                subtitle = "Memecah kurva ke 2 tahap tergeser 1/2 band: 100% aman di Android 14/15/16 AIDL (batas 32 band) dan memotong separuh lonjakan tiap band.",
                checked = state.dualStageStaggeredEq,
                onToggle = { viewModel.setDualStageStaggeredEq(it) }
            )
        }

        // 2. Audio Purity & Zero-Compression Headroom Tuning
        SectionCard(title = "Audio Purity & True-Peak Headroom (0% Kompresi)") {
            SettingToggleRow(
                title = "Auto-Preamp True-Peak Headroom Guard (0-Comp)",
                subtitle = "Menurunkan input gain secara linear sebelum EQ agar musik modern (-0.1 dBFS) tidak pernah clipping di AudioFlinger tanpa kompresi.",
                checked = state.autoPreampHeadroom,
                onToggle = { viewModel.toggleAutoPreamp() }
            )

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = "True-Peak Anti-Clip Reserve: ${formatDbOneDecimal(state.headroomMarginDb)} dB" +
                    if (state.headroomMarginDb <= -2.5) " (Sangat Bersih / Anti Pecah)" else " (Lebih Lantang)",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = (-state.headroomMarginDb).toFloat().coerceIn(0.5f, 6.0f),
                onValueChange = { viewModel.setHeadroomMarginDb(-it.toDouble()) },
                valueRange = 0.5f..6.0f,
                colors = SliderDefaults.colors(
                    thumbColor = PowerAmoledColors.PureEmerald,
                    activeTrackColor = PowerAmoledColors.PureEmerald
                )
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Soft Mastering Safety Limiter (-0.8 dBFS)",
                subtitle = "Biarkan OFF untuk suara murni 100% tanpa kompresi; aktifkan hanya jika Auto-Preamp dimatikan dan ingin volume maksimal bebas pecah.",
                checked = state.safetyCeilingLimiter,
                onToggle = { viewModel.toggleSafetyLimiter() }
            )

            Spacer(modifier = Modifier.height(10.dp))

            val smoothLabel = when {
                state.smoothnessQMultiplier < 0.75 -> "Ultra-Silky Analog (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                state.smoothnessQMultiplier <= 0.95 -> "Poweramp Smooth Balanced (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                state.smoothnessQMultiplier <= 1.15 -> "Standard ISO (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                else -> "Crisp Surgical (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
            }
            Text(
                text = "Spectral Curve Smoothness: $smoothLabel",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = state.smoothnessQMultiplier.toFloat(),
                onValueChange = { viewModel.setSmoothness(it.toDouble()) },
                valueRange = 0.55f..1.45f,
                colors = SliderDefaults.colors(
                    thumbColor = PowerAmoledColors.LeftCyan,
                    activeTrackColor = PowerAmoledColors.LeftCyan
                )
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = "Extended ±24 dB Fader Gain Range",
                subtitle = "Default ±15 dB untuk presisi halus; aktifkan untuk rentang ekstrem ±24 dB.",
                checked = state.maxGainRangeDb > 18.0,
                onToggle = { enabled -> viewModel.setMaxGainRange(if (enabled) 24.0 else 15.0) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = "Auto-Start Global EQ saat Booting",
                subtitle = "Menjalankan engine stereo otomatis ketika HP dinyalakan ulang.",
                checked = state.startOnBoot,
                onToggle = { viewModel.setStartOnBoot(it) }
            )
        }

        // 3. AutoEQ / Squig.link Per-Channel Importer
        SectionCard(title = "Import AutoEQ / Squig.link (Per-Channel L / R)") {
            Text(
                text = "Tempel teks AutoEQ Parametric (Filter 1: ON PK/LSC/HSC...) atau GraphicEQ, lalu pilih apakah diterapkan ke Kedua Jalur (L+R), Kiri Saja (L), atau Kanan Saja (R).",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(
                    TargetChannel.BOTH to "Both (L+R)",
                    TargetChannel.LEFT to "Left Only (L)",
                    TargetChannel.RIGHT to "Right Only (R)"
                ).forEach { (target, label) ->
                    val sel = importTarget == target
                    val accent = when (target) {
                        TargetChannel.LEFT -> PowerAmoledColors.LeftCyan
                        TargetChannel.RIGHT -> PowerAmoledColors.RightOrange
                        else -> PowerAmoledColors.GainLowLime
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (sel) accent.copy(alpha = 0.18f) else PowerAmoledColors.SurfaceCard)
                            .border(1.dp, if (sel) accent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
                            .clickable { importTarget = target }
                            .padding(vertical = 7.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            color = if (sel) accent else PowerAmoledColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = autoEqInput,
                onValueChange = { autoEqInput = it },
                placeholder = {
                    Text(
                        "Preamp: -5.8 dB\nFilter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.70\nFilter 2: ON PK Fc 3200 Hz Gain 2.4 dB Q 1.50",
                        fontSize = 11.sp
                    )
                },
                minLines = 4,
                maxLines = 7,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        autoEqInput = """
                            Preamp: -6.2 dB
                            Filter 1: ON LSC Fc 105 Hz Gain 6.0 dB Q 0.70
                            Filter 2: ON PK Fc 215 Hz Gain -2.3 dB Q 1.40
                            Filter 3: ON PK Fc 1650 Hz Gain 1.5 dB Q 1.25
                            Filter 4: ON PK Fc 3150 Hz Gain 2.8 dB Q 1.60
                            Filter 5: ON PK Fc 6800 Hz Gain -1.9 dB Q 2.50
                            Filter 6: ON HSC Fc 12000 Hz Gain 3.2 dB Q 0.71
                        """.trimIndent()
                    }
                ) {
                    Text("Isi Contoh AutoEQ", color = PowerAmoledColors.LeftCyan, fontSize = 12.sp)
                }

                Button(
                    onClick = {
                        val summary = viewModel.importAutoEq(
                            rawText = autoEqInput,
                            target = importTarget,
                            label = "AutoEQ (${importTarget.name})"
                        )
                        statusBanner = if (summary != null) {
                            "Berhasil impor ke ${importTarget.name}: $summary"
                        } else {
                            "Format AutoEQ tidak dikenali. Pastikan berisi baris Filter atau GraphicEQ."
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.GainLowLime)
                ) {
                    Text("Terapkan AutoEQ", color = PowerAmoledColors.BgPitchBlack, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }

        // 4. Full Dual-Channel JSON Backup / Share
        SectionCard(title = "Backup & Share Dual-Channel Stereo JSON") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        val exported = viewModel.exportJson()
                        jsonTransferBox = exported
                        clipboard.setText(AnnotatedString(exported))
                        statusBanner = "Konfigurasi stereo L & R disalin ke Clipboard (JSON)."
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.SurfaceThumb),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Export & Copy JSON", color = PowerAmoledColors.TextPrimary, fontSize = 12.sp)
                }

                Button(
                    onClick = {
                        val raw = jsonTransferBox.ifBlank { clipboard.getText()?.text.orEmpty() }
                        val ok = viewModel.importJson(raw)
                        statusBanner = if (ok) "Preset Stereo JSON berhasil diimpor!" else "JSON tidak valid."
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = PowerAmoledColors.LeftCyan),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Import JSON", color = PowerAmoledColors.BgPitchBlack, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }

            if (jsonTransferBox.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = jsonTransferBox,
                    onValueChange = { jsonTransferBox = it },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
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
