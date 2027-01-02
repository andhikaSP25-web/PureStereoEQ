package com.purestereo.eq.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.data.BulkPresetImportPreview
import com.purestereo.eq.data.BulkPresetImportResult
import com.purestereo.eq.data.EqRepository
import com.purestereo.eq.model.AppLanguage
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
import com.purestereo.eq.ui.i18n.LocalAppStrings
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
    onOpenBackgroundPrioritySettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val strings = LocalAppStrings.current

    val uiAccent = PowerAmoledColors.paletteColor(state.uiAccentColorIndex)
    val leftColor = PowerAmoledColors.paletteColor(state.leftChannelColorIndex)
    val customPresetCount = remember(presets) { presets.count { !it.isBuiltIn } }
    val knownBluetoothDevices by viewModel.knownBluetoothDevices.collectAsState()

    var activeRouteMenuCategory by remember { mutableStateOf<OutputRouteCategory?>(null) }
    var activeBtDeviceMenuKey by remember { mutableStateOf<String?>(null) }
    var isScanning by remember { mutableStateOf(false) }
    var scanFeedback by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var copyFeedback by remember { mutableStateOf<String?>(null) }
    var showResetSettingsDialog by remember { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var pendingBackupPayload by remember { mutableStateOf<Pair<String, Int>?>(null) }
    var pendingRestoreConflict by remember { mutableStateOf<Pair<String, BulkPresetImportPreview>?>(null) }

    val bulkBackupFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val pending = pendingBackupPayload
        pendingBackupPayload = null
        if (uri == null || pending == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(pending.first) }
            Toast.makeText(
                context,
                "Backup ${pending.second} preset custom berhasil disimpan",
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
            Toast.makeText(context, "Gagal menyimpan file backup preset", Toast.LENGTH_SHORT).show()
        }
    }

    val bulkRestoreFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            val preview = raw?.let { viewModel.previewPresetBackupImport(it) }
            if (raw == null || preview == null) {
                Toast.makeText(context, "File backup preset tidak valid atau kosong", Toast.LENGTH_SHORT).show()
                return@rememberLauncherForActivityResult
            }
            if (preview.conflictNames.isNotEmpty()) {
                pendingRestoreConflict = raw to preview
            } else {
                val res = viewModel.importPresetBackupJson(raw, replaceConflicts = false)
                if (res != null) {
                    Toast.makeText(context, formatBulkRestoreMessage(res), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "File backup preset tidak valid atau rusak", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Throwable) {
            Toast.makeText(context, "Gagal membaca file backup preset", Toast.LENGTH_SHORT).show()
        }
    }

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
        // 1. Background Protection & Audio Sessions
        SectionCard(title = strings.secBackgroundSessions) {
            val warnColor = PowerAmoledColors.HeadroomWarnYellow
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (batteryUnrestricted) uiAccent.copy(alpha = 0.12f)
                        else warnColor.copy(alpha = 0.12f)
                    )
                    .border(
                        1.dp,
                        if (batteryUnrestricted) uiAccent.copy(alpha = 0.55f)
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
                        text = if (batteryUnrestricted) strings.bgPriorityActiveTitle else strings.bgPriorityRequestTitle,
                        color = if (batteryUnrestricted) uiAccent else warnColor,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (batteryUnrestricted) strings.bgPriorityActiveSub else strings.bgPriorityRequestSub,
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
                            text = strings.allow,
                            color = PowerAmoledColors.BgPitchBlack,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(7.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(PowerAmoledColors.SurfaceCard)
                    .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable { onOpenBackgroundPrioritySettings() }
                    .padding(horizontal = 11.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = strings.oemAutoStartTitle,
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = strings.oemAutoStartSub,
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 10.5.sp
                    )
                }
                Text(
                    text = strings.configure,
                    color = uiAccent,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(modifier = Modifier.height(7.dp))

            CommandCopyBox(
                title = strings.adbAntiKillTitle,
                command = AdbAudioFlingerTracker.BREVENT_ANTI_KILL_CMD,
                accentColor = uiAccent,
                onCopy = {
                    clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_ANTI_KILL_CMD))
                    Toast.makeText(context, "${strings.copied} ✓", Toast.LENGTH_SHORT).show()
                }
            )

            Spacer(modifier = Modifier.height(10.dp))

            val pureGlobalActive = state.globalMixFallback && telemetry.globalMixSupported

            SettingToggleRow(
                title = strings.globalOutputTitle,
                subtitle = strings.globalOutputSub,
                checked = state.globalMixFallback,
                accentColor = uiAccent,
                onToggle = { viewModel.setGlobalMixFallback(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "${strings.deviceLabel}: ${telemetry.outputDevice.displayName} (${telemetry.sampleRateHz / 1000} kHz)",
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
                            if (telemetry.globalMixAttached) uiAccent.copy(alpha = 0.45f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(10.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.globalOutputAllAudio,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (telemetry.globalMixAttached) {
                                "${strings.globalOutputActiveSub} • ${telemetry.sampleRateHz / 1000} kHz"
                            } else {
                                strings.globalOutputReadySub
                            },
                            color = if (telemetry.globalMixAttached) uiAccent else PowerAmoledColors.TextMuted,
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

                if (!telemetry.adbDumpGranted) {
                    CommandCopyBox(
                        title = strings.adbDiagOptTitle,
                        command = AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD,
                        accentColor = uiAccent,
                        onCopy = {
                            clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD))
                            copyFeedback = "${strings.copied} (DUMP) ✓"
                        }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                } else {
                    Text(
                        text = strings.adbDiagActiveLabel,
                        color = uiAccent,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(bottom = 6.dp)
                    )
                }

                CommandCopyBox(
                    title = strings.btAbsVolOptTitle,
                    command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                        copyFeedback = "${strings.copied} (Bluetooth) ✓"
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
                        text = "Global Output fallback -> session mode.",
                        color = PowerAmoledColors.HeadroomWarnYellow,
                        fontSize = 10.5.sp,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                if (telemetry.attachedSessions.isEmpty()) {
                    Text(
                        text = strings.noActiveMusicPlayer,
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
                                val srInfo = if (s.streamSampleRateHz > 0) "${s.streamSampleRateHz / 1000} kHz" else strings.active
                                Text(
                                    text = "#${s.sessionId} • $srInfo",
                                    color = uiAccent,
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
                    title = if (telemetry.adbDumpGranted) strings.adbSessionDetectActive else strings.adbSessionDetectInactive,
                    subtitle = strings.adbSessionDetectSub,
                    checked = state.adbDumpTrackingEnabled,
                    accentColor = uiAccent,
                    onToggle = { viewModel.setAdbDumpTrackingEnabled(it) }
                )

                Spacer(modifier = Modifier.height(8.dp))

                CommandCopyBox(
                    title = strings.adbDumpPermCmdTitle,
                    command = AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_GRANT_DUMP_CMD))
                        copyFeedback = "${strings.copied} (DUMP) ✓"
                    }
                )

                Spacer(modifier = Modifier.height(6.dp))

                CommandCopyBox(
                    title = strings.btAbsVolOptTitle,
                    command = AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD,
                    accentColor = uiAccent,
                    onCopy = {
                        clipboard.setText(AnnotatedString(AdbAudioFlingerTracker.BREVENT_DISABLE_BT_ABS_VOL_CMD))
                        copyFeedback = "${strings.copied} (Bluetooth) ✓"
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
                                    "ADB DUMP not granted." to false
                                res.appSessions.isNotEmpty() -> {
                                    val names = res.appSessions.joinToString(", ") { it.appLabel }
                                    "${res.appSessions.size}: $names" to true
                                }
                                res.globalMixActive ->
                                    "ADB ✓ • Global Output" to true
                                else ->
                                    "ADB ✓ • ${strings.noActiveMusicPlayer}" to true
                            }
                        }
                    },
                    enabled = !isScanning,
                    colors = ButtonDefaults.buttonColors(containerColor = uiAccent),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (isScanning) strings.scanningBtn else strings.scanAudioSessionsBtn,
                        color = if (uiAccent.luminance() > 0.62f) PowerAmoledColors.BgPitchBlack else Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp
                    )
                }

                scanFeedback?.let { (message, ok) ->
                    Spacer(modifier = Modifier.height(6.dp))
                    val col = if (ok) uiAccent else PowerAmoledColors.HeadroomWarnYellow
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
        SectionCard(title = strings.secColors) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = strings.colorsSwipeHint,
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { viewModel.resetThemeColors() }) {
                    Text(strings.reset, color = uiAccent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            ColorPaletteSelectorBlock(
                label = strings.colorTargetLabel(ThemeColorTarget.EQ_FADERS),
                selectedIndex = state.eqFaderColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.EQ_FADERS, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = strings.colorTargetLabel(ThemeColorTarget.LEFT_CHANNEL),
                selectedIndex = state.leftChannelColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.LEFT_CHANNEL, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = strings.colorTargetLabel(ThemeColorTarget.RIGHT_CHANNEL),
                selectedIndex = state.rightChannelColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.RIGHT_CHANNEL, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = strings.colorTargetLabel(ThemeColorTarget.CURVE_MAIN_RTA),
                selectedIndex = state.curveAndMainRtaColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.CURVE_MAIN_RTA, it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            ColorPaletteSelectorBlock(
                label = strings.colorTargetLabel(ThemeColorTarget.UI_ACCENT),
                selectedIndex = state.uiAccentColorIndex,
                onSelect = { viewModel.setThemeColorIndex(ThemeColorTarget.UI_ACCENT, it) }
            )
        }

        // 3. Sound Character, Frequency Strength & Meter/RTA Controls
        SectionCard(title = strings.secSoundRta) {
            Text(
                text = strings.bandModeTitle,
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

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${strings.freqStrengthLabel}: ${state.eqScalePercent}%",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (state.eqScalePercent != 100) {
                    Text(
                        text = "${strings.reset} 100%",
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { viewModel.setEqScalePercent(100) }
                    )
                }
            }
            Text(
                text = strings.freqStrengthSub,
                color = PowerAmoledColors.TextSecondary,
                fontSize = 10.5.sp,
                modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
            )
            val strengthPresets = remember(strings) {
                listOf(
                    100 to strings.strengthStandard,
                    130 to strings.strengthStrong,
                    160 to strings.strengthHigh,
                    200 to strings.strengthMax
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
                state.smoothnessQMultiplier < 0.85 -> "${strings.widthWide} (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                state.smoothnessQMultiplier <= 1.08 -> "${strings.widthStandard} (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
                else -> "${strings.widthNarrow} (${String.format(java.util.Locale.US, "%.2fx", state.smoothnessQMultiplier)})"
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${strings.filterWidthLabel}: $widthLabel",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (kotlin.math.abs(state.smoothnessQMultiplier - 1.0) >= 0.02) {
                    Text(
                        text = "${strings.reset} 1.00x",
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { viewModel.setSmoothness(1.0) }
                    )
                }
            }
            Slider(
                value = state.smoothnessQMultiplier.toFloat().coerceIn(0.55f, 1.50f),
                onValueChange = { viewModel.setSmoothness((it * 20f).roundToInt() / 20.0) },
                valueRange = 0.55f..1.50f,
                colors = SliderDefaults.colors(
                    thumbColor = uiAccent,
                    activeTrackColor = uiAccent
                )
            )

            Spacer(modifier = Modifier.height(8.dp))

            // Sub-Sonic / High-Pass Filter (20–35 Hz, 36 dB/oct 6th-order Butterworth)
            SettingToggleRow(
                title = strings.subsonicTitle,
                subtitle = strings.subsonicSub,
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
                        text = "${strings.subsonicCutoffLabel}: ${state.subsonicFreqHz} Hz",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "High-Pass 36 dB/oct",
                        color = uiAccent,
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
                                .background(if (sel) uiAccent.copy(alpha = 0.20f) else PowerAmoledColors.SurfaceCard)
                                .border(1.dp, if (sel) uiAccent else PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                                .clickable { viewModel.setSubsonicFreqHz(hz) }
                                .padding(vertical = 7.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "$hz Hz",
                                color = if (sel) uiAccent else PowerAmoledColors.TextSecondary,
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
                        thumbColor = uiAccent,
                        activeTrackColor = uiAccent
                    )
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = strings.totalOutputMeterTitle,
                subtitle = strings.totalOutputMeterSub,
                checked = state.outputPeakMeterEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setOutputPeakMeterEnabled(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = strings.combinedRtaTitle,
                subtitle = strings.combinedRtaSub,
                checked = state.combinedRtaEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setCombinedRtaEnabled(it) }
            )

            Spacer(modifier = Modifier.height(8.dp))

            SettingToggleRow(
                title = strings.splitRtaTitle,
                subtitle = strings.splitRtaSub,
                checked = state.liveSpectrumEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setLiveSpectrumEnabled(it) }
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Automatic Preset Per Output Device (Speaker HP, Headset Kabel, Bluetooth, USB DAC)
            SettingToggleRow(
                title = strings.autoDevicePresetTitle,
                subtitle = strings.autoDevicePresetSub,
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
                        boundId == EqRepository.DEVICE_BINDING_MANUAL -> strings.manualUnchanged
                        boundId != null -> presets.firstOrNull { it.id == boundId }?.name ?: strings.rememberAutoShort
                        state.autoDevicePresetEnabled -> strings.rememberAutoShort
                        else -> strings.notSetYet
                    }
                    val labelColor = when {
                        !state.autoDevicePresetEnabled && boundId == null -> PowerAmoledColors.TextMuted
                        boundId == EqRepository.DEVICE_BINDING_MANUAL -> PowerAmoledColors.TextSecondary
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
                                    color = if (isCurrentRoute) uiAccent.copy(alpha = 0.55f) else PowerAmoledColors.BorderSubtle,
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
                                        text = strings.routeLabel(category),
                                        color = PowerAmoledColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (isCurrentRoute) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(uiAccent.copy(alpha = 0.18f))
                                                .padding(horizontal = 6.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                text = strings.active,
                                                color = uiAccent,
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
                                text = strings.choose,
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
                                        text = strings.rememberAutoLastUsed,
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
                                        text = strings.manualUnchanged,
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
                                            color = if (isBound) uiAccent else PowerAmoledColors.TextPrimary,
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

                // B6: Specific named Bluetooth device preset bindings (e.g. XFW-BT, TWS, Bluetooth Mobil)
                val activeDev = telemetry.outputDevice
                val displayedBtDevices = remember(knownBluetoothDevices, activeDev) {
                    val map = LinkedHashMap<String, String>()
                    if (activeDev.routeCategory == OutputRouteCategory.BLUETOOTH &&
                        activeDev.deviceKey != OutputRouteCategory.BLUETOOTH.routeKey &&
                        activeDev.deviceKey.isNotBlank()
                    ) {
                        val activeName = activeDev.displayName
                            .removePrefix("${activeDev.routeType} • ")
                            .removePrefix("Bluetooth • ")
                            .trim()
                            .ifBlank { activeDev.displayName }
                        map[activeDev.deviceKey] = activeName
                    }
                    for ((k, v) in knownBluetoothDevices) {
                        if (!map.containsKey(k)) {
                            map[k] = v
                        }
                    }
                    map.entries.toList()
                }

                if (displayedBtDevices.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = strings.specificBtDevicesHeader,
                        color = PowerAmoledColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    displayedBtDevices.forEach { (btKey, btName) ->
                        val isCurrentBt = activeDev.routeCategory == OutputRouteCategory.BLUETOOTH &&
                            activeDev.deviceKey == btKey
                        val boundId = deviceBindings[btKey]
                        val boundLabel = when {
                            boundId == EqRepository.DEVICE_BINDING_MANUAL -> strings.manualUnchanged
                            boundId != null -> presets.firstOrNull { it.id == boundId }?.name ?: strings.followGenericBt
                            else -> strings.followGenericBt
                        }
                        val labelColor = when {
                            boundId == null -> PowerAmoledColors.TextSecondary
                            boundId == EqRepository.DEVICE_BINDING_MANUAL -> PowerAmoledColors.TextSecondary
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
                                        color = if (isCurrentBt) uiAccent.copy(alpha = 0.65f) else PowerAmoledColors.BorderSubtle,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable { activeBtDeviceMenuKey = btKey }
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
                                            text = btName,
                                            color = PowerAmoledColors.TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        if (isCurrentBt) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(6.dp))
                                                    .background(uiAccent.copy(alpha = 0.18f))
                                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                                            ) {
                                                Text(
                                                    text = strings.active,
                                                    color = uiAccent,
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
                                    text = strings.choose,
                                    color = uiAccent,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }

                            DropdownMenu(
                                expanded = activeBtDeviceMenuKey == btKey,
                                onDismissRequest = { activeBtDeviceMenuKey = null },
                                modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = strings.followGenericBt,
                                            color = uiAccent,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    },
                                    onClick = {
                                        viewModel.bindPresetToDevice(btKey, null)
                                        activeBtDeviceMenuKey = null
                                    }
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = strings.manualUnchanged,
                                            color = PowerAmoledColors.TextSecondary
                                        )
                                    },
                                    onClick = {
                                        viewModel.bindPresetToDevice(btKey, EqRepository.DEVICE_BINDING_MANUAL)
                                        activeBtDeviceMenuKey = null
                                    }
                                )
                                presets.forEach { preset ->
                                    val isBound = boundId == preset.id
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = preset.name,
                                                color = if (isBound) uiAccent else PowerAmoledColors.TextPrimary,
                                                fontWeight = if (isBound) FontWeight.Bold else FontWeight.Normal
                                            )
                                        },
                                        onClick = {
                                            viewModel.bindPresetToDevice(btKey, preset.id)
                                            activeBtDeviceMenuKey = null
                                        }
                                    )
                                }
                                if (!isCurrentBt) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = strings.removeFromList,
                                                color = PowerAmoledColors.ClipRed,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        },
                                        onClick = {
                                            viewModel.removeKnownBluetoothDevice(btKey)
                                            activeBtDeviceMenuKey = null
                                        }
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = strings.connectBtHint,
                        color = PowerAmoledColors.TextMuted,
                        fontSize = 10.5.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }

        // 4. Audio Smoothness & FFT Resolution (100% Unified Global Accent Color)
        SectionCard(title = strings.secAudioQuality) {
            Text(
                text = strings.freqSmoothnessTitle,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                StageResolutionMode.entries.forEach { mode ->
                    val selected = state.stageResolutionMode == mode
                    ChoiceOptionRow(
                        title = strings.stageLabel(mode),
                        subtitle = strings.stageDetail(mode),
                        selected = selected,
                        accentColor = uiAccent,
                        onClick = { viewModel.setStageResolutionMode(mode) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Text(
                text = strings.bassResolutionTitle,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )

            Spacer(modifier = Modifier.height(6.dp))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FftBlockSize.entries.forEach { block ->
                    val selected = state.fftBlockSize == block
                    ChoiceOptionRow(
                        title = strings.fftLabel(block),
                        subtitle = strings.fftDetail(block),
                        selected = selected,
                        accentColor = uiAccent,
                        onClick = { viewModel.setFftBlockSize(block) }
                    )
                }
            }
        }

        // 5. Output Limits, Hardware Monitor, Language, System Startup & Safe Settings Reset
        SectionCard(title = strings.secOutputSystem) {
            SettingToggleRow(
                title = strings.auto0dBTitle,
                subtitle = strings.auto0dBSub,
                checked = state.autoPreampHeadroom,
                accentColor = uiAccent,
                onToggle = { viewModel.toggleAutoPreamp() }
            )

            if (state.autoPreampHeadroom) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "${strings.peakLimitLabel}: ${formatDbOneDecimal(state.headroomMarginDb)} dB",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Slider(
                    value = (-state.headroomMarginDb).toFloat().coerceIn(0.0f, 6.0f),
                    onValueChange = { viewModel.setHeadroomMarginDb(-it.toDouble()) },
                    valueRange = 0.0f..6.0f,
                    colors = SliderDefaults.colors(
                        thumbColor = uiAccent,
                        activeTrackColor = uiAccent
                    )
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.lockSlidersTitle,
                subtitle = strings.lockSlidersSub,
                checked = state.slidersLocked,
                accentColor = uiAccent,
                onToggle = { viewModel.toggleSlidersLocked() }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.safetyLimiterTitle,
                subtitle = strings.safetyLimiterSub,
                checked = state.safetyCeilingLimiter,
                accentColor = uiAccent,
                onToggle = { viewModel.toggleSafetyLimiter() }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.gainRange24Title,
                subtitle = strings.gainRange24Sub,
                checked = state.maxGainRangeDb > 18.0,
                accentColor = uiAccent,
                onToggle = { enabled -> viewModel.setMaxGainRange(if (enabled) 24.0 else 15.0) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.hardwareMonitorSettingTitle,
                subtitle = strings.hardwareMonitorSettingSub,
                checked = state.hardwareMonitorEnabled,
                accentColor = uiAccent,
                onToggle = { viewModel.setHardwareMonitorEnabled(it) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.startOnBootTitle,
                subtitle = strings.startOnBootSub,
                checked = state.startOnBoot,
                accentColor = uiAccent,
                onToggle = { viewModel.setStartOnBoot(it) }
            )

            Spacer(modifier = Modifier.height(6.dp))

            SettingToggleRow(
                title = strings.keepScreenOnTitle,
                subtitle = strings.keepScreenOnSub,
                checked = state.keepScreenOn,
                accentColor = uiAccent,
                onToggle = { viewModel.setKeepScreenOn(it) }
            )

            Spacer(modifier = Modifier.height(10.dp))

            // App Language Selector (16 global languages, instant live switch)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PowerAmoledColors.SurfaceCard)
                    .border(1.dp, uiAccent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .clickable { showLanguageDialog = true }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                    Text(
                        text = strings.languageTitle,
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = strings.languageSub,
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 10.5.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(uiAccent.copy(alpha = 0.16f))
                        .border(1.dp, uiAccent.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = state.appLanguage.nativeName,
                        color = uiAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Bulk Custom Preset Backup & Restore (.json)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PowerAmoledColors.SurfaceCard)
                    .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(11.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = strings.customBackupTitle,
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "$customPresetCount ${strings.preset}",
                        color = if (customPresetCount > 0) uiAccent else PowerAmoledColors.TextMuted,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = strings.customBackupSub,
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 10.5.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (customPresetCount > 0) uiAccent.copy(alpha = 0.16f)
                                else PowerAmoledColors.SurfaceDark
                            )
                            .border(
                                1.dp,
                                if (customPresetCount > 0) uiAccent.copy(alpha = 0.65f)
                                else PowerAmoledColors.BorderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                val payload = viewModel.exportAllCustomPresetsBackupJson()
                                if (payload == null) {
                                    Toast.makeText(
                                        context,
                                        strings.noPresetsHint,
                                        Toast.LENGTH_SHORT
                                    ).show()
                                } else {
                                    val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
                                    pendingBackupPayload = payload to customPresetCount
                                    bulkBackupFileLauncher.launch("EqualizerSP_Backup_Presets_$dateStamp.json")
                                }
                            }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = strings.backupJsonBtn,
                            color = if (customPresetCount > 0) uiAccent else PowerAmoledColors.TextMuted,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, uiAccent.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .clickable {
                                bulkRestoreFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = strings.restoreJsonBtn,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(PowerAmoledColors.SurfaceCard)
                    .border(1.dp, uiAccent.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .clickable { showResetSettingsDialog = true }
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = strings.resetSettingsBtn,
                    color = uiAccent,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }

    if (showLanguageDialog) {
        LanguagePickerDialog(
            currentLanguage = state.appLanguage,
            uiAccent = uiAccent,
            onSelect = { lang ->
                viewModel.setAppLanguage(lang)
                showLanguageDialog = false
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    pendingRestoreConflict?.let { (rawBackup, preview) ->
        val listedNames = preview.conflictNames.take(4).joinToString(", ")
        val moreSuffix = if (preview.conflictNames.size > 4) " (+${preview.conflictNames.size - 4})" else ""
        AlertDialog(
            onDismissRequest = { pendingRestoreConflict = null },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = strings.restorePresetsTitle,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${preview.conflictNames.size} ($listedNames$moreSuffix)",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 12.5.sp
                    )
                    if (preview.newCount > 0) {
                        Text(
                            text = "+${preview.newCount} ${strings.preset}",
                            color = uiAccent,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(uiAccent.copy(alpha = 0.18f))
                                .border(1.dp, uiAccent, RoundedCornerShape(10.dp))
                                .clickable {
                                    val res = viewModel.importPresetBackupJson(rawBackup, replaceConflicts = true)
                                    pendingRestoreConflict = null
                                    if (res != null) {
                                        Toast.makeText(context, formatBulkRestoreMessage(res), Toast.LENGTH_SHORT).show()
                                    }
                                }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(strings.overwriteAllBtn, color = uiAccent, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(PowerAmoledColors.SurfaceDark)
                                .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                                .clickable {
                                    val res = viewModel.importPresetBackupJson(rawBackup, replaceConflicts = false)
                                    pendingRestoreConflict = null
                                    if (res != null) {
                                        Toast.makeText(context, formatBulkRestoreMessage(res), Toast.LENGTH_SHORT).show()
                                    }
                                }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(strings.skipExistingBtn, color = PowerAmoledColors.TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pendingRestoreConflict = null }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    if (showResetSettingsDialog) {
        AlertDialog(
            onDismissRequest = { showResetSettingsDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = strings.resetSettingsBtn,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = strings.resetSettingsConfirm,
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.resetAppSettingsToDefaults()
                        showResetSettingsDialog = false
                        Toast.makeText(context, "${strings.reset} ✓", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(strings.reset, color = uiAccent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetSettingsDialog = false }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }
}

internal fun formatBulkRestoreMessage(result: BulkPresetImportResult): String {
    return when {
        result.addedCount > 0 && result.replacedCount > 0 ->
            "Pulihkan selesai: ${result.addedCount} ditambah, ${result.replacedCount} ditimpa"
        result.addedCount > 0 && result.skippedCount > 0 ->
            "Berhasil memulihkan ${result.addedCount} preset (${result.skippedCount} sudah ada)"
        result.addedCount > 0 ->
            "Berhasil memulihkan ${result.addedCount} preset custom"
        result.replacedCount > 0 ->
            "Berhasil memperbarui ${result.replacedCount} preset custom"
        else ->
            "Semua preset dari backup sudah ada (${result.skippedCount} dilewati)"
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
    val strings = LocalAppStrings.current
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
            Text(strings.active, color = accentColor, fontSize = 10.sp, fontWeight = FontWeight.Bold)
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
    val strings = LocalAppStrings.current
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
                text = strings.copy.uppercase(),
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
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                role = Role.Switch,
                interactionSource = interactionSource,
                indication = null,
                onValueChange = onToggle
            )
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, color = PowerAmoledColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Text(text = subtitle, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
        }
        SettingsAnimatedToggle(
            checked = checked,
            accentColor = accentColor
        )
    }
}

/**
 * High-contrast AMOLED toggle switch with spring-animated sliding thumb.
 * OFF state uses a lifted slate track, crisp visible outline border, bright silver left thumb,
 * and subtle right-side `○` ring so OFF is unmistakably visible against pure black surfaces.
 * ON state uses the global accent color track with a luminance-aware contrasting right thumb.
 */
@Composable
private fun SettingsAnimatedToggle(
    checked: Boolean,
    accentColor: Color
) {
    val offTrackBg = Color(0xFF242A34)
    val offTrackBorder = Color(0xFF5A6577)
    val offThumbColor = Color(0xFFD0D8E4)
    val onThumbColor = if (accentColor.luminance() > 0.62f) Color(0xFF0A0D12) else Color.White
    val onBarColor = if (accentColor.luminance() > 0.62f) Color(0xFF0A0D12).copy(alpha = 0.65f) else Color.White.copy(alpha = 0.78f)

    val trackBg by animateColorAsState(
        targetValue = if (checked) accentColor else offTrackBg,
        animationSpec = tween(durationMillis = 190),
        label = "settings_toggle_track_bg"
    )
    val trackBorder by animateColorAsState(
        targetValue = if (checked) accentColor else offTrackBorder,
        animationSpec = tween(durationMillis = 190),
        label = "settings_toggle_track_border"
    )
    val thumbColor by animateColorAsState(
        targetValue = if (checked) onThumbColor else offThumbColor,
        animationSpec = tween(durationMillis = 190),
        label = "settings_toggle_thumb"
    )
    val thumbOffsetX by animateDpAsState(
        targetValue = if (checked) 25.dp else 3.dp,
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 520f),
        label = "settings_toggle_offset"
    )

    Box(
        modifier = Modifier
            .size(width = 48.dp, height = 26.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(trackBg)
            .border(1.3.dp, trackBorder, RoundedCornerShape(13.dp)),
        contentAlignment = Alignment.CenterStart
    ) {
        // Subtle I / O inner state cues (always unmistakable even at dim AMOLED brightness)
        if (checked) {
            Box(
                modifier = Modifier
                    .padding(start = 10.dp)
                    .size(width = 2.dp, height = 8.dp)
                    .clip(RoundedCornerShape(1.dp))
                    .background(onBarColor)
            )
        } else {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 8.dp)
                    .size(7.dp)
                    .border(1.3.dp, Color(0xFF7B879B), CircleShape)
            )
        }

        // Sliding circular thumb
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffsetX.roundToPx(), 0) }
                .size(20.dp)
                .clip(CircleShape)
                .background(thumbColor)
        )
    }
}

@Composable
private fun LanguagePickerDialog(
    currentLanguage: AppLanguage,
    uiAccent: Color,
    onSelect: (AppLanguage) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.90f)
                .heightIn(max = 560.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PowerAmoledColors.SurfaceCard)
                .border(1.dp, uiAccent.copy(alpha = 0.35f), RoundedCornerShape(24.dp))
                .padding(16.dp)
        ) {
            Text(
                text = strings.selectLanguageTitle,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = strings.languageSub,
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 2.dp)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AppLanguage.entries.forEach { lang ->
                    val selected = lang == currentLanguage
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) uiAccent.copy(alpha = 0.16f) else PowerAmoledColors.SurfaceDark)
                            .border(
                                width = if (selected) 1.2.dp else 1.dp,
                                color = if (selected) uiAccent else PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable { onSelect(lang) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lang.nativeName,
                                color = if (selected) uiAccent else PowerAmoledColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold
                            )
                            if (!lang.nativeName.equals(lang.englishName, ignoreCase = true)) {
                                Text(
                                    text = lang.englishName,
                                    color = PowerAmoledColors.TextMuted,
                                    fontSize = 10.5.sp
                                )
                            }
                        }
                        if (selected) {
                            Text(
                                text = "✓",
                                color = uiAccent,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text(strings.close, color = uiAccent, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }
    }
}

