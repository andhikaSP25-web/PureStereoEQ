package com.purestereo.eq.ui.screens

import android.content.Intent
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.ChannelPassFilterMode
import com.purestereo.eq.model.ChannelProfile
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.OutputRouteCategory
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.model.formatFrequencyCompact
import com.purestereo.eq.service.AudioPipelineDiagnostics
import com.purestereo.eq.service.HardwareTelemetrySnapshot
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.components.LinearPrecisionBar
import com.purestereo.eq.ui.components.PowerampVerticalFader
import com.purestereo.eq.ui.components.SplitDualVerticalFader
import com.purestereo.eq.ui.components.StereoCurveOverviewBox
import com.purestereo.eq.ui.i18n.LocalAppStrings
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class PrecisionTargetKind {
    PREAMP,
    BAND,
    BASS
}

private data class PrecisionDbTarget(
    val title: String,
    val kind: PrecisionTargetKind,
    val bandIndex: Int? = null,
    val minDb: Double,
    val maxDb: Double
)

@Composable
fun EqualizerMainScreen(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    curveDataFlow: StateFlow<StereoCurveUiData>,
    rtaSnapshotFlow: StateFlow<LiveRtaSnapshot>,
    presets: List<StereoPreset>,
    masterVolumePercent: Int,
    faderScrollState: ScrollState,
    viewModel: EqViewModel,
    onJumpToSettings: () -> Unit,
    onRequestRtaPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()
    var viewportPx by remember { mutableIntStateOf(1) }

    var showOverflowMenu by remember { mutableStateOf(false) }
    var showBandMenu by remember { mutableStateOf(false) }
    var showChannelFilterMenu by remember { mutableStateOf(false) }
    var showPresetSheet by remember { mutableStateOf(false) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var showImportPresetDialog by remember { mutableStateOf(false) }
    var shareTargetPreset by remember { mutableStateOf<StereoPreset?>(null) }
    var pendingExportJson by remember { mutableStateOf<String?>(null) }
    var pendingReplacePresetName by remember { mutableStateOf<String?>(null) }
    var showMasterToggleConfirmDialog by remember { mutableStateOf(false) }
    var showAudioInfoDialog by remember { mutableStateOf(false) }
    var showHardwareMonitorDialog by remember { mutableStateOf(false) }
    var precisionTarget by remember { mutableStateOf<PrecisionDbTarget?>(null) }

    val importPresetFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            if (raw == null) {
                Toast.makeText(context, "File preset kosong atau tidak terbaca", Toast.LENGTH_SHORT).show()
                return@rememberLauncherForActivityResult
            }
            val displayName = try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (_: Throwable) {
                null
            }
            val bulkPreview = viewModel.previewPresetBackupImport(raw)
            if (bulkPreview != null && bulkPreview.isBulkBundle) {
                val res = viewModel.importPresetBackupJson(raw, replaceConflicts = false)
                if (res != null) {
                    showImportPresetDialog = false
                    Toast.makeText(context, formatBulkRestoreMessage(res), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "File backup preset tidak valid atau rusak", Toast.LENGTH_SHORT).show()
                }
                return@rememberLauncherForActivityResult
            }
            val imported = viewModel.importPresetOrAutoEq(raw, suggestedFileName = displayName)
            if (imported != null) {
                showImportPresetDialog = false
                showPresetSheet = false
                val msg = if (imported.category == "AutoEQ") {
                    "AutoEQ \"${imported.name}\" berhasil diimpor (31 Band)"
                } else {
                    "Preset \"${imported.name}\" berhasil diimpor"
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "File preset (.json / AutoEQ .txt) tidak valid", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {
            Toast.makeText(context, "Gagal membaca file preset", Toast.LENGTH_SHORT).show()
        }
    }

    val exportPresetFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val payload = pendingExportJson
        pendingExportJson = null
        if (uri == null || payload == null) return@rememberLauncherForActivityResult
        try {
            context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(payload) }
            Toast.makeText(context, "File preset berhasil disimpan", Toast.LENGTH_SHORT).show()
        } catch (_: Throwable) {
            Toast.makeText(context, "Gagal menyimpan file preset", Toast.LENGTH_SHORT).show()
        }
    }

    // User's 5 independent 12-color non-red palette selections
    val faderColor = PowerAmoledColors.paletteColor(state.eqFaderColorIndex)
    val leftColor = PowerAmoledColors.paletteColor(state.leftChannelColorIndex)
    val rightColor = PowerAmoledColors.paletteColor(state.rightChannelColorIndex)
    val curveMainColor = PowerAmoledColors.paletteColor(state.curveAndMainRtaColorIndex)
    val uiAccentColor = PowerAmoledColors.paletteColor(state.uiAccentColorIndex)

    val viewportWidthFraction by remember(viewportPx, faderScrollState) {
        derivedStateOf {
            val total = (viewportPx + faderScrollState.maxValue).coerceAtLeast(1)
            (viewportPx.toFloat() / total.toFloat()).coerceIn(0.12f, 1f)
        }
    }

    val viewportStartFraction by remember(viewportPx, faderScrollState) {
        derivedStateOf {
            val total = (viewportPx + faderScrollState.maxValue).coerceAtLeast(1)
            (faderScrollState.value.toFloat() / total.toFloat()).coerceIn(0f, 1f)
        }
    }

    val activeChannelProfile = when (state.channelMode) {
        StereoChannelMode.RIGHT_ONLY -> state.rightChannel
        else -> state.leftChannel
    }
    val oppositeChannelProfile = when (state.channelMode) {
        StereoChannelMode.LEFT_ONLY -> state.rightChannel
        StereoChannelMode.RIGHT_ONLY -> state.leftChannel
        else -> null
    }
    val channelAccent = when (state.channelMode) {
        StereoChannelMode.LEFT_ONLY -> leftColor
        StereoChannelMode.RIGHT_ONLY -> rightColor
        else -> null
    }
    val isSingleChannelMode =
        state.channelMode == StereoChannelMode.LEFT_ONLY || state.channelMode == StereoChannelMode.RIGHT_ONLY

    LaunchedEffect(isSingleChannelMode) {
        if (!isSingleChannelMode) showChannelFilterMenu = false
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        // 1. Top Stereo Channel Mode, LEFT/RIGHT Filter & Band Count Selector
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ChannelModeSlidingPillBar(
                selectedMode = state.channelMode,
                uiAccentColor = uiAccentColor,
                leftColor = leftColor,
                rightColor = rightColor,
                onSelectMode = { viewModel.setChannelMode(it) }
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state.eqScalePercent != 100) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(uiAccentColor.copy(alpha = 0.15f))
                            .border(1.dp, uiAccentColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .clickable { onJumpToSettings() }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "${state.eqScalePercent}%",
                            color = uiAccentColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                if (!isSingleChannelMode && !state.isChannelsIdentical) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(leftColor.copy(alpha = 0.14f))
                            .border(1.dp, leftColor.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "L≠R",
                            color = leftColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                // Separate LEFT / RIGHT Low Pass & High Pass Filter (hidden on L+R and L | R)
                if (isSingleChannelMode) {
                    val activeFilter = activeChannelProfile.passFilterMode
                    val filterAccent = channelAccent ?: uiAccentColor
                    val isFilterActive = activeFilter != ChannelPassFilterMode.NONE
                    Box {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(
                                    if (isFilterActive) filterAccent.copy(alpha = 0.20f)
                                    else PowerAmoledColors.SurfaceDark
                                )
                                .border(
                                    1.dp,
                                    if (isFilterActive) filterAccent.copy(alpha = 0.72f)
                                    else PowerAmoledColors.BorderSubtle,
                                    RoundedCornerShape(16.dp)
                                )
                                .clickable { showChannelFilterMenu = true }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = activeFilter.badge,
                                color = if (isFilterActive) filterAccent else PowerAmoledColors.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = if (isFilterActive) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1,
                                softWrap = false
                            )
                        }

                        DropdownMenu(
                            expanded = showChannelFilterMenu,
                            onDismissRequest = { showChannelFilterMenu = false },
                            modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                        ) {
                            val filterTextColor = if (state.slidersLocked) PowerAmoledColors.TextMuted else PowerAmoledColors.TextPrimary
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = strings.lowPassFilter,
                                            color = if (activeFilter == ChannelPassFilterMode.LOW_PASS) filterAccent else filterTextColor,
                                            fontWeight = if (activeFilter == ChannelPassFilterMode.LOW_PASS) FontWeight.Bold else FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            text = "250Hz – 20kHz ↓",
                                            color = PowerAmoledColors.TextSecondary,
                                            fontSize = 10.5.sp
                                        )
                                    }
                                },
                                enabled = !state.slidersLocked,
                                onClick = {
                                    viewModel.applyChannelPassFilter(ChannelPassFilterMode.LOW_PASS)
                                    showChannelFilterMenu = false
                                }
                            )
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(
                                            text = strings.highPassFilter,
                                            color = if (activeFilter == ChannelPassFilterMode.HIGH_PASS) filterAccent else filterTextColor,
                                            fontWeight = if (activeFilter == ChannelPassFilterMode.HIGH_PASS) FontWeight.Bold else FontWeight.SemiBold,
                                            fontSize = 13.sp
                                        )
                                        Text(
                                            text = "20Hz – 200Hz ↓",
                                            color = PowerAmoledColors.TextSecondary,
                                            fontSize = 10.5.sp
                                        )
                                    }
                                },
                                enabled = !state.slidersLocked,
                                onClick = {
                                    viewModel.applyChannelPassFilter(ChannelPassFilterMode.HIGH_PASS)
                                    showChannelFilterMenu = false
                                }
                            )
                            HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = strings.filterOff,
                                        color = if (activeFilter == ChannelPassFilterMode.NONE) filterAccent else PowerAmoledColors.TextSecondary,
                                        fontWeight = if (activeFilter == ChannelPassFilterMode.NONE) FontWeight.Bold else FontWeight.Normal,
                                        fontSize = 12.5.sp
                                    )
                                },
                                enabled = !state.slidersLocked,
                                onClick = {
                                    viewModel.applyChannelPassFilter(ChannelPassFilterMode.NONE)
                                    showChannelFilterMenu = false
                                }
                            )
                        }
                    }
                }

                // Clean Band Count Selector ONLY: 10 Band / 15 Band / 31 Band
                Box {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(16.dp))
                            .clickable { showBandMenu = true }
                            .padding(horizontal = 9.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = state.graphicBandCount.label,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false
                        )
                    }

                    DropdownMenu(
                        expanded = showBandMenu,
                        onDismissRequest = { showBandMenu = false },
                        modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                    ) {
                        GraphicBandCount.entries.forEach { count ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = count.label,
                                        color = if (state.graphicBandCount == count)
                                            uiAccentColor else PowerAmoledColors.TextPrimary,
                                        fontWeight = if (state.graphicBandCount == count)
                                            FontWeight.Bold else FontWeight.Normal
                                    )
                                },
                                onClick = {
                                    viewModel.setGraphicBandCount(count)
                                    showBandMenu = false
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // 2. Vertical Preamp & Frequency Faders (±1 dB click on rail, drag, double-tap reset, tap dB for ±0.1 dB)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (state.channelMode == StereoChannelMode.SPLIT_VIEW) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(20.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                ) {
                    SplitDualVerticalFader(
                        label = "Preamp",
                        leftDb = state.leftChannel.preampDb,
                        rightDb = state.rightChannel.preampDb,
                        minDb = -24.0,
                        maxDb = 12.0,
                        leftColor = leftColor,
                        rightColor = rightColor,
                        locked = state.slidersLocked,
                        onLeftChange = { viewModel.updatePreamp(it, TargetChannel.LEFT) },
                        onRightChange = { viewModel.updatePreamp(it, TargetChannel.RIGHT) },
                        onResetBoth = {
                            viewModel.updatePreamp(0.0, TargetChannel.LEFT)
                            viewModel.updatePreamp(0.0, TargetChannel.RIGHT)
                        }
                    )
                }
            } else {
                PowerampVerticalFader(
                    label = "Preamp",
                    valueDb = activeChannelProfile.preampDb,
                    minDb = -24.0,
                    maxDb = 12.0,
                    trackColor = faderColor,
                    oppositeChannelDb = oppositeChannelProfile?.preampDb,
                    oppositeAccentColor = if (state.channelMode == StereoChannelMode.LEFT_ONLY)
                        rightColor else leftColor,
                    accentOverride = channelAccent,
                    locked = state.slidersLocked,
                    isPreampContainer = true,
                    columnWidth = 54.dp,
                    onValueChange = { viewModel.updatePreamp(it) },
                    onResetZero = { viewModel.updatePreamp(0.0) },
                    onValueLabelClick = {
                        precisionTarget = PrecisionDbTarget("Preamp", PrecisionTargetKind.PREAMP, null, -24.0, 12.0)
                    }
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            val leftBands = state.leftChannel.graphicBands
            val rightBands = state.rightChannel.graphicBands
            val activeBands = activeChannelProfile.graphicBands
            val oppBands = oppositeChannelProfile?.graphicBands
            val maxRange = state.maxGainRangeDb

            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .onSizeChanged { viewportPx = it.width.coerceAtLeast(1) }
                    .horizontalScroll(faderScrollState),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val count = activeBands.size
                for (index in 0 until count) {
                    key(index) {
                        val band = activeBands[index]
                        val freqText = formatFrequencyCompact(band.frequencyHz, useIso32Label = true)

                        if (state.channelMode == StereoChannelMode.SPLIT_VIEW) {
                            val lDb = leftBands.getOrNull(index)?.gainDb ?: 0.0
                            val rDb = rightBands.getOrNull(index)?.gainDb ?: 0.0
                            SplitDualVerticalFader(
                                label = freqText,
                                leftDb = lDb,
                                rightDb = rDb,
                                minDb = -maxRange,
                                maxDb = maxRange,
                                leftColor = leftColor,
                                rightColor = rightColor,
                                locked = state.slidersLocked,
                                onLeftChange = { viewModel.updateBandGain(index, it, TargetChannel.LEFT) },
                                onRightChange = { viewModel.updateBandGain(index, it, TargetChannel.RIGHT) },
                                onResetBoth = {
                                    viewModel.updateBandGain(index, 0.0, TargetChannel.LEFT)
                                    viewModel.updateBandGain(index, 0.0, TargetChannel.RIGHT)
                                }
                            )
                        } else {
                            PowerampVerticalFader(
                                label = freqText,
                                valueDb = band.gainDb,
                                minDb = -maxRange,
                                maxDb = maxRange,
                                trackColor = faderColor,
                                oppositeChannelDb = oppBands?.getOrNull(index)?.gainDb,
                                oppositeAccentColor = if (state.channelMode == StereoChannelMode.LEFT_ONLY)
                                    rightColor else leftColor,
                                accentOverride = channelAccent,
                                locked = state.slidersLocked,
                                columnWidth = 45.dp,
                                onValueChange = { viewModel.updateBandGain(index, it) },
                                onResetZero = { viewModel.updateBandGain(index, 0.0) },
                                onValueLabelClick = {
                                    precisionTarget = PrecisionDbTarget("${freqText} Hz", PrecisionTargetKind.BAND, index, -maxRange, maxRange)
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        // 3. EQ Curve + Isolated 60 FPS Total Output Peak Meter + Combined/Split RTA + Compact Hardware Telemetry
        StereoCurveOverviewBox(
            curveDataFlow = curveDataFlow,
            rtaSnapshotFlow = rtaSnapshotFlow,
            hardwareSnapshotFlow = viewModel.hardwareSnapshot,
            hardwareMonitorEnabled = state.hardwareMonitorEnabled,
            combinedRtaEnabled = state.combinedRtaEnabled,
            splitRtaEnabled = state.liveSpectrumEnabled,
            outputPeakMeterEnabled = state.outputPeakMeterEnabled,
            curveMainColor = curveMainColor,
            leftColor = leftColor,
            rightColor = rightColor,
            accentColor = uiAccentColor,
            maxRangeDb = state.maxGainRangeDb.toFloat(),
            viewportStartFraction = viewportStartFraction,
            viewportWidthFraction = viewportWidthFraction,
            onScrubFraction = { targetProgress ->
                coroutineScope.launch {
                    val dest = (targetProgress * faderScrollState.maxValue).roundToInt()
                    faderScrollState.scrollTo(dest)
                }
            },
            onSnapPreampZeroDb = { if (!state.slidersLocked) viewModel.snapPreampToZeroDb() },
            onHardwareMonitorClick = { showHardwareMonitorDialog = true },
            onResetRtaPeaks = { viewModel.resetRtaPeaks() },
            onRequestRtaPermission = onRequestRtaPermission
        )

        Spacer(modifier = Modifier.height(8.dp))

        // 4. Action Bar Row (Auto 0dB | Power | Lock | Sesi/kHz -> Audio Info | Preset | 3-Dots)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (state.autoPreampHeadroom) uiAccentColor.copy(alpha = 0.16f)
                            else PowerAmoledColors.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (state.autoPreampHeadroom) uiAccentColor.copy(alpha = 0.65f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { viewModel.toggleAutoPreamp() }
                        .padding(horizontal = 8.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (state.autoPreampHeadroom) "Auto 0dB" else "Manual",
                        color = if (state.autoPreampHeadroom) uiAccentColor else PowerAmoledColors.TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                PowerAnimatedToggleSwitch(
                    enabled = state.masterEnabled,
                    accentColor = uiAccentColor,
                    onClick = { showMasterToggleConfirmDialog = true }
                )

                // Slider Lock Toggle (prevents accidental EQ slider touches)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (state.slidersLocked) uiAccentColor.copy(alpha = 0.18f)
                            else PowerAmoledColors.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (state.slidersLocked) uiAccentColor.copy(alpha = 0.75f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { viewModel.toggleSlidersLocked() }
                        .padding(horizontal = 7.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (state.slidersLocked) Icons.Default.Lock else Icons.Default.LockOpen,
                        contentDescription = strings.lockSlidersTitle,
                        tint = if (state.slidersLocked) uiAccentColor else PowerAmoledColors.TextSecondary,
                        modifier = Modifier.size(15.dp)
                    )
                }

                // Audio Info Pill (opens EqualizerSP Audio Info studio modal)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(20.dp))
                        .clickable { showAudioInfoDialog = true }
                        .padding(horizontal = 7.dp, vertical = 5.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = strings.audioInfoTitle,
                            tint = PowerAmoledColors.TextSecondary,
                            modifier = Modifier.size(11.dp)
                        )
                        val srK = formatSampleRateCompact(telemetry.sampleRateHz)
                        Text(
                            text = "${telemetry.attachedSessions.size}/${srK}",
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Active Preset Selector Pill
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 5.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(PowerAmoledColors.SurfaceDark)
                    .border(1.dp, PowerAmoledColors.BorderThumb, RoundedCornerShape(22.dp))
                    .clickable { showPresetSheet = true }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = state.activePresetName,
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Clean 3-Dots Stereo Menu
            Box {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, CircleShape)
                        .clickable { showOverflowMenu = true },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "Menu",
                        tint = PowerAmoledColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }

                val editColor = if (state.slidersLocked) PowerAmoledColors.TextMuted else PowerAmoledColors.TextPrimary
                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                    modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                ) {
                    DropdownMenuItem(
                        text = { Text(strings.savePreset, color = uiAccentColor, fontWeight = FontWeight.SemiBold) },
                        onClick = {
                            showOverflowMenu = false
                            showSavePresetDialog = true
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(strings.save, color = PowerAmoledColors.TextPrimary, fontWeight = FontWeight.SemiBold) },
                        onClick = {
                            showOverflowMenu = false
                            val saved = viewModel.quickSaveCurrentPreset()
                            if (saved == null) {
                                showSavePresetDialog = true
                            } else {
                                Toast.makeText(
                                    context,
                                    "${strings.preset} \"${saved.name}\" ✓",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text(strings.copyLtoR, color = editColor) },
                        enabled = !state.slidersLocked,
                        onClick = {
                            viewModel.copyLeftToRight()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(strings.copyRtoL, color = editColor) },
                        enabled = !state.slidersLocked,
                        onClick = {
                            viewModel.copyRightToLeft()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(strings.swapLR, color = editColor) },
                        enabled = !state.slidersLocked,
                        onClick = {
                            viewModel.swapLeftAndRight()
                            showOverflowMenu = false
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text("${strings.resetFlat} (0 dB)", color = if (state.slidersLocked) PowerAmoledColors.TextMuted else PowerAmoledColors.TextSecondary) },
                        enabled = !state.slidersLocked,
                        onClick = {
                            viewModel.resetFlat(TargetChannel.BOTH)
                            showOverflowMenu = false
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(7.dp))

        // 5. Lower Controls: Row 1 = Bass + Vol Master (HP %), Row 2 = Vol L + Vol R (0 dB .. MUTE)
        val toneAccent = when (state.channelMode) {
            StereoChannelMode.LEFT_ONLY -> leftColor
            StereoChannelMode.RIGHT_ONLY -> rightColor
            else -> faderColor
        }
        val chSuffix = when (state.channelMode) {
            StereoChannelMode.LEFT_ONLY -> " (L)"
            StereoChannelMode.RIGHT_ONLY -> " (R)"
            else -> ""
        }

        val activeBassHz = activeChannelProfile.bassFreqHz.roundToInt()
        val bassBarTitle = if (activeBassHz != 90) "${strings.bass}$chSuffix • ${activeBassHz}Hz" else "${strings.bass}$chSuffix"

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LinearPrecisionBar(
                title = bassBarTitle,
                valueDb = activeChannelProfile.bassToneDb.coerceIn(0.0, 12.0),
                minDb = 0.0,
                maxDb = 12.0,
                accentColor = toneAccent,
                locked = state.slidersLocked,
                enableTapStep = true,
                tapStepAmount = 1.0,
                onValueLabelClick = {
                    precisionTarget = PrecisionDbTarget(
                        title = "${strings.bass}$chSuffix",
                        kind = PrecisionTargetKind.BASS,
                        bandIndex = null,
                        minDb = 0.0,
                        maxDb = 12.0
                    )
                },
                onValueChange = { viewModel.updateBassTone(it) },
                onReset = { viewModel.updateBassTone(0.0) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = strings.volMaster,
                valueDb = masterVolumePercent.toDouble(),
                minDb = 0.0,
                maxDb = 100.0,
                accentColor = uiAccentColor,
                locked = false,
                valueTextOverride = "$masterVolumePercent%",
                valueColorOverride = if (masterVolumePercent == 0) PowerAmoledColors.TextMuted else uiAccentColor,
                enableDoubleTapReset = false,
                onValueChange = { viewModel.setMasterVolumePercent(it.roundToInt()) },
                onReset = {},
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(5.dp))

        val leftVolDb = state.leftChannel.trimDb.coerceIn(ChannelProfile.VOL_MIN_DB, 0.0)
        val rightVolDb = state.rightChannel.trimDb.coerceIn(ChannelProfile.VOL_MIN_DB, 0.0)
        val leftMuted = state.leftChannel.isChannelMuted
        val rightMuted = state.rightChannel.isChannelMuted

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LinearPrecisionBar(
                title = strings.volLeft,
                valueDb = leftVolDb,
                minDb = ChannelProfile.VOL_MIN_DB,
                maxDb = 0.0,
                accentColor = leftColor,
                locked = state.slidersLocked,
                valueTextOverride = if (leftMuted) "MUTE" else "${formatDbOneDecimal(leftVolDb)} dB",
                valueColorOverride = when {
                    leftMuted -> PowerAmoledColors.TextMuted
                    abs(leftVolDb) > 0.05 -> leftColor
                    else -> PowerAmoledColors.TextPrimary
                },
                onValueChange = { viewModel.updateChannelTrims(it, state.rightChannel.trimDb) },
                onReset = { viewModel.updateChannelTrims(0.0, state.rightChannel.trimDb) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = strings.volRight,
                valueDb = rightVolDb,
                minDb = ChannelProfile.VOL_MIN_DB,
                maxDb = 0.0,
                accentColor = rightColor,
                locked = state.slidersLocked,
                valueTextOverride = if (rightMuted) "MUTE" else "${formatDbOneDecimal(rightVolDb)} dB",
                valueColorOverride = when {
                    rightMuted -> PowerAmoledColors.TextMuted
                    abs(rightVolDb) > 0.05 -> rightColor
                    else -> PowerAmoledColors.TextPrimary
                },
                onValueChange = { viewModel.updateChannelTrims(state.leftChannel.trimDb, it) },
                onReset = { viewModel.updateChannelTrims(state.leftChannel.trimDb, 0.0) },
                modifier = Modifier.weight(1f)
            )
        }
    }

    // Confirmation dialog when toggling Equalizer On / Off (prevents accidental taps)
    if (showMasterToggleConfirmDialog) {
        val turningOff = state.masterEnabled
        AlertDialog(
            onDismissRequest = { showMasterToggleConfirmDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = if (turningOff) strings.powerOffTitle else strings.powerOnTitle,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = if (turningOff) strings.powerOffConfirm else strings.powerOnConfirm,
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 14.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.toggleMasterEnabled()
                        showMasterToggleConfirmDialog = false
                    }
                ) {
                    Text(
                        text = if (turningOff) strings.disable else strings.enable,
                        color = if (turningOff) PowerAmoledColors.HeadroomWarnYellow else uiAccentColor,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showMasterToggleConfirmDialog = false }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    // Detailed Hardware Monitor Modal (opened by tapping the compact CPU/GPU/Temp/RAM chip beside → 0dB)
    if (showHardwareMonitorDialog) {
        val hwSnapshot by viewModel.hardwareSnapshot.collectAsState()
        HardwareMonitorDialog(
            snapshot = hwSnapshot,
            thermalStatusHint = viewModel.getThermalStatusHint(),
            adbDumpGranted = telemetry.adbDumpGranted,
            uiAccentColor = uiAccentColor,
            onDismiss = { showHardwareMonitorDialog = false }
        )
    }

    // Original EqualizerSP Audio Info Studio Dashboard Modal (opened by clicking 1/48K pill)
    if (showAudioInfoDialog) {
        val pipelineDiagnostics by viewModel.pipelineDiagnostics.collectAsState()
        LaunchedEffect(telemetry.outputDevice.deviceKey) {
            viewModel.refreshPipelineDiagnostics()
        }
        AudioInfoDialog(
            state = state,
            telemetry = telemetry,
            pipelineDiagnostics = pipelineDiagnostics,
            masterVolumePercent = masterVolumePercent,
            uiAccentColor = uiAccentColor,
            curveMainColor = curveMainColor,
            leftColor = leftColor,
            rightColor = rightColor,
            onDismiss = { showAudioInfoDialog = false },
            onOpenSettings = {
                showAudioInfoDialog = false
                onJumpToSettings()
            },
            onOpenSystemSoundSettings = {
                try {
                    context.startActivity(Intent(Settings.ACTION_SOUND_SETTINGS))
                } catch (_: Throwable) {
                    Toast.makeText(context, "Tidak bisa membuka setelan suara HP", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    // Floating Preset Dialog (styled like AudioInfoDialog: drag-to-reorder, share/import, all deletable)
    if (showPresetSheet) {
        FloatingPresetDialog(
            presets = presets,
            activePresetName = state.activePresetName,
            slidersLocked = state.slidersLocked,
            uiAccentColor = uiAccentColor,
            leftColor = leftColor,
            onDismiss = { showPresetSheet = false },
            onSelectPreset = { preset ->
                viewModel.applyPreset(preset)
                showPresetSheet = false
            },
            onSaveOrder = { orderedIds -> viewModel.savePresetOrder(orderedIds) },
            onSharePreset = { preset -> shareTargetPreset = preset },
            onDeletePreset = { presetId -> viewModel.deletePreset(presetId) },
            onDeleteAllBuiltIns = { viewModel.deleteAllBuiltInPresets() },
            onImportClick = {
                showPresetSheet = false
                showImportPresetDialog = true
            },
            onSaveNewClick = {
                showPresetSheet = false
                showSavePresetDialog = true
            }
        )
    }

    // Share Preset Dialog (Copy Text / Share to Apps / Save .json File)
    shareTargetPreset?.let { presetToShare ->
        AlertDialog(
            onDismissRequest = { shareTargetPreset = null },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = strings.sharePresetTitle,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "\"${presetToShare.name}\"",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 12.5.sp
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, uiAccentColor.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                            .clickable {
                                val jsonText = viewModel.exportPresetJson(presetToShare)
                                clipboard.setText(AnnotatedString(jsonText))
                                shareTargetPreset = null
                                Toast.makeText(
                                    context,
                                    "\"${presetToShare.name}\" ${strings.copied}",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column {
                            Text(strings.copyPresetTextTitle, color = uiAccentColor, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(strings.copyPresetTextSub, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                            .clickable {
                                val jsonText = viewModel.exportPresetJson(presetToShare)
                                shareTargetPreset = null
                                try {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "EqualizerSP Preset: ${presetToShare.name}")
                                        putExtra(Intent.EXTRA_TEXT, jsonText)
                                    }
                                    context.startActivity(Intent.createChooser(sendIntent, strings.sharePresetTitle))
                                } catch (_: Throwable) {
                                    Toast.makeText(context, "Error", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column {
                            Text(strings.shareOtherAppsTitle, color = PowerAmoledColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(strings.shareOtherAppsSub, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                            .clickable {
                                val jsonText = viewModel.exportPresetJson(presetToShare)
                                val safeFile = presetToShare.name
                                    .replace(Regex("[^a-zA-Z0-9._-]+"), "_")
                                    .trim('_')
                                    .ifBlank { "EqualizerSP_Preset" }
                                pendingExportJson = jsonText
                                shareTargetPreset = null
                                exportPresetFileLauncher.launch("$safeFile.json")
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Column {
                            Text(strings.saveJsonFileTitle, color = PowerAmoledColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(strings.saveJsonFileSub, color = PowerAmoledColors.TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { shareTargetPreset = null }) {
                    Text(strings.close, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    // Import Preset Dialog (Paste Text/Clipboard or Pick .json File)
    if (showImportPresetDialog) {
        var importText by remember { mutableStateOf("") }
        var importError by remember { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { showImportPresetDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = strings.importPreset,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = strings.importPresetDesc,
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 12.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(PowerAmoledColors.SurfaceDark)
                                .border(1.dp, uiAccentColor.copy(alpha = 0.6f), RoundedCornerShape(10.dp))
                                .clickable {
                                    val clipText = clipboard.getText()?.text.orEmpty()
                                    if (clipText.isNotBlank()) {
                                        importText = clipText
                                        importError = null
                                    } else {
                                        importError = "Clipboard kosong."
                                    }
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(strings.pasteClipboardBtn, color = uiAccentColor, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(PowerAmoledColors.SurfaceDark)
                                .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(10.dp))
                                .clickable {
                                    importPresetFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                                }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(strings.pickPresetFileBtn, color = PowerAmoledColors.TextPrimary, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    OutlinedTextField(
                        value = importText,
                        onValueChange = {
                            importText = it
                            importError = null
                        },
                        label = { Text(strings.presetTextFieldLabel) },
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )

                    importError?.let { err ->
                        Text(
                            text = err,
                            color = PowerAmoledColors.ClipRed,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val bulkPreview = viewModel.previewPresetBackupImport(importText)
                        if (bulkPreview != null && bulkPreview.isBulkBundle) {
                            val res = viewModel.importPresetBackupJson(importText, replaceConflicts = false)
                            if (res != null) {
                                showImportPresetDialog = false
                                Toast.makeText(context, formatBulkRestoreMessage(res), Toast.LENGTH_SHORT).show()
                            } else {
                                importError = "Invalid preset backup format."
                            }
                            return@TextButton
                        }
                        val imported = viewModel.importPresetOrAutoEq(importText)
                        if (imported != null) {
                            showImportPresetDialog = false
                            val msg = if (imported.category == "AutoEQ") {
                                "AutoEQ \"${imported.name}\" (31 Band) ✓"
                            } else {
                                "${strings.preset} \"${imported.name}\" ✓"
                            }
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        } else {
                            importError = "Invalid preset format (.json / AutoEQ .txt)."
                        }
                    }
                ) {
                    Text(strings.importBtn, color = uiAccentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showImportPresetDialog = false }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    // Save Preset Dialog with Duplicate Name Detection
    if (showSavePresetDialog) {
        var presetNameInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = { Text(strings.savePreset, color = PowerAmoledColors.TextPrimary) },
            text = {
                OutlinedTextField(
                    value = presetNameInput,
                    onValueChange = { presetNameInput = it },
                    label = { Text(strings.presetNameLabel) },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val cleanName = presetNameInput.trim().ifBlank { "Custom Stereo EQ" }
                        if (viewModel.findPresetByName(cleanName) != null) {
                            showSavePresetDialog = false
                            pendingReplacePresetName = cleanName
                        } else {
                            viewModel.saveCustomPreset(cleanName, replaceExisting = false)
                            showSavePresetDialog = false
                        }
                    }
                ) {
                    Text(strings.save, color = uiAccentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSavePresetDialog = false }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    // Duplicate Preset Replace Confirmation Dialog
    pendingReplacePresetName?.let { duplicateName ->
        AlertDialog(
            onDismissRequest = { pendingReplacePresetName = null },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = strings.presetExistsTitle,
                    color = PowerAmoledColors.TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Text(
                    text = "\"$duplicateName\" — ${strings.overwriteBtn}?",
                    color = PowerAmoledColors.TextSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.saveCustomPreset(duplicateName, replaceExisting = true)
                        pendingReplacePresetName = null
                    }
                ) {
                    Text(strings.overwriteBtn, color = uiAccentColor, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingReplacePresetName = null }) {
                    Text(strings.cancel, color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }

    // Precision ±0.1 dB Fine Step Dialog (opened by tapping dB number on Preamp, Band, or Bass)
    precisionTarget?.let { target ->
        val liveValue = when (target.kind) {
            PrecisionTargetKind.PREAMP -> activeChannelProfile.preampDb
            PrecisionTargetKind.BASS -> activeChannelProfile.bassToneDb
            PrecisionTargetKind.BAND -> target.bandIndex?.let { idx ->
                activeChannelProfile.graphicBands.getOrNull(idx)?.gainDb
            } ?: 0.0
        }
        // Key ONLY on `target` so freeform typing (e.g. "-5.5" or "12.3") is never overwritten mid-keystroke
        var textVal by remember(target) { mutableStateOf(formatDbOneDecimal(liveValue)) }

        fun commitTargetDb(clamped: Double) {
            when (target.kind) {
                PrecisionTargetKind.PREAMP -> viewModel.updatePreamp(clamped)
                PrecisionTargetKind.BASS -> viewModel.updateBassTone(clamped)
                PrecisionTargetKind.BAND -> target.bandIndex?.let { idx ->
                    viewModel.updateBandGain(idx, clamped)
                }
            }
        }

        fun applyDb(next: Double) {
            val clamped = (kotlin.math.round(next * 10.0) / 10.0).coerceIn(target.minDb, target.maxDb)
            commitTargetDb(clamped)
            textVal = formatDbOneDecimal(clamped)
        }

        AlertDialog(
            onDismissRequest = { precisionTarget = null },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = {
                Text(
                    text = "${target.title} (${state.channelMode.badge})",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        listOf(-1.0 to "-1.0", -0.1 to "-0.1", 0.0 to "0 dB", 0.1 to "+0.1", 1.0 to "+1.0").forEach { (step, lbl) ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(PowerAmoledColors.SurfaceDark)
                                    .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(8.dp))
                                    .clickable {
                                        if (step == 0.0) applyDb(0.0) else applyDb(liveValue + step)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = lbl,
                                    color = if (step == 0.0) uiAccentColor else PowerAmoledColors.TextPrimary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = textVal,
                        onValueChange = { raw ->
                            val filtered = raw.filter { it.isDigit() || it == '-' || it == '+' || it == '.' || it == ',' }
                            textVal = filtered
                            val normalized = filtered.replace(',', '.')
                            if (normalized != "-" && normalized != "+" && normalized != "." && normalized != "-.") {
                                normalized.toDoubleOrNull()?.let { parsed ->
                                    val clamped = (kotlin.math.round(parsed * 10.0) / 10.0).coerceIn(target.minDb, target.maxDb)
                                    commitTargetDb(clamped)
                                }
                            }
                        },
                        label = { Text("dB (${target.minDb.toInt()} .. +${target.maxDb.toInt()})") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (target.kind == PrecisionTargetKind.BASS) {
                        val currentBassHz = activeChannelProfile.bassFreqHz.roundToInt()
                        val bassFreqOptions = remember { listOf(50, 60, 80, 90, 120) }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = strings.bassFrequency,
                                    color = PowerAmoledColors.TextSecondary,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "$currentBassHz Hz",
                                    color = uiAccentColor,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                bassFreqOptions.forEach { hz ->
                                    val selected = currentBassHz == hz
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(
                                                if (selected) uiAccentColor.copy(alpha = 0.20f)
                                                else PowerAmoledColors.SurfaceDark
                                            )
                                            .border(
                                                1.dp,
                                                if (selected) uiAccentColor else PowerAmoledColors.BorderSubtle,
                                                RoundedCornerShape(8.dp)
                                            )
                                            .clickable { viewModel.updateBassFreqHz(hz.toDouble()) }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "${hz}Hz",
                                            color = if (selected) uiAccentColor else PowerAmoledColors.TextPrimary,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { precisionTarget = null }) {
                    Text(strings.done, color = uiAccentColor, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

private fun formatSampleRateCompact(sampleRateHz: Int): String {
    return if (sampleRateHz % 1000 == 0) {
        "${sampleRateHz / 1000}K"
    } else {
        String.format(Locale.US, "%.1fK", sampleRateHz / 1000.0)
    }
}

/**
 * Original EqualizerSP Studio Audio Info Dashboard Modal.
 * Displays live Output Device, Sample Rate / FFT Block, Dual-Channel DSP specs,
 * Tone & Volume readouts, Compressor / Limiter / Balance protection status, and active sessions.
 */
@Composable
private fun AudioInfoDialog(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    pipelineDiagnostics: AudioPipelineDiagnostics,
    masterVolumePercent: Int,
    uiAccentColor: Color,
    curveMainColor: Color,
    leftColor: Color,
    rightColor: Color,
    onDismiss: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenSystemSoundSettings: () -> Unit
) {
    val strings = LocalAppStrings.current
    val srKhzText = String.format(Locale.US, "%.1f kHz", telemetry.sampleRateHz / 1000.0)
    val effectiveQ = String.format(
        Locale.US,
        "%.2f",
        state.graphicBandCount.baseQ * state.smoothnessQMultiplier
    )
    val bassDbL = state.leftChannel.bassToneDb
    val bassDbR = state.rightChannel.bassToneDb
    val bassAsym = abs(bassDbL - bassDbR) >= 0.05
    val bassPrimaryText = if (bassAsym) {
        "L ${formatDbOneDecimal(bassDbL)} / R ${formatDbOneDecimal(bassDbR)}"
    } else {
        "${if (bassDbL > 0.04) "+" else ""}${formatDbOneDecimal(bassDbL)} dB"
    }
    val bassPct = ((maxOf(bassDbL, bassDbR) / 12.0) * 100.0).roundToInt().coerceIn(0, 100)
    val volLShort = if (state.leftChannel.isChannelMuted) "MUTE" else "${formatDbOneDecimal(state.leftChannel.trimDb)}dB"
    val volRShort = if (state.rightChannel.isChannelMuted) "MUTE" else "${formatDbOneDecimal(state.rightChannel.trimDb)}dB"
    val isBalanceOffset = abs(state.leftChannel.trimDb - state.rightChannel.trimDb) >= 0.05 ||
        state.leftChannel.isChannelMuted || state.rightChannel.isChannelMuted
    val balanceLabel = when {
        state.leftChannel.isChannelMuted && state.rightChannel.isChannelMuted -> "Mute"
        isBalanceOffset -> "$volLShort / $volRShort"
        else -> strings.balancedValue
    }
    val manualPreampSame = abs(state.leftChannel.preampDb - state.rightChannel.preampDb) < 0.05
    val manualPreampText = if (manualPreampSame) {
        "${formatDbOneDecimal(state.leftChannel.preampDb)} dB"
    } else {
        "L ${formatDbOneDecimal(state.leftChannel.preampDb)} / R ${formatDbOneDecimal(state.rightChannel.preampDb)}"
    }
    val preampFullText = if (state.autoPreampHeadroom && abs(telemetry.autoHeadroomDb) >= 0.05f) {
        "$manualPreampText → ${formatDbOneDecimal((state.leftChannel.preampDb + telemetry.autoHeadroomDb))} dB (Auto 0dB)"
    } else {
        "$manualPreampText (${if (state.autoPreampHeadroom) "Auto 0dB" else "Manual"})"
    }
    val peakInfoText = when {
        state.leftChannel.isChannelMuted && state.rightChannel.isChannelMuted -> "MUTE"
        state.isChannelsIdentical && !state.leftChannel.isChannelMuted -> {
            val netDb = telemetry.eqNetPeakLeftDb.toDouble()
            val sign = if (netDb > 0.04) "+" else ""
            "${formatFrequencyCompact(telemetry.eqPeakFreqLeftHz)}Hz ($sign${formatDbOneDecimal(netDb)} dB)"
        }
        else -> {
            val lPart = if (state.leftChannel.isChannelMuted) "MUTE"
            else "${formatFrequencyCompact(telemetry.eqPeakFreqLeftHz)}Hz (${formatDbOneDecimal(telemetry.eqNetPeakLeftDb.toDouble())}dB)"
            val rPart = if (state.rightChannel.isChannelMuted) "MUTE"
            else "${formatFrequencyCompact(telemetry.eqPeakFreqRightHz)}Hz (${formatDbOneDecimal(telemetry.eqNetPeakRightDb.toDouble())}dB)"
            "L $lPart • R $rPart"
        }
    }
    val deviceIcon: ImageVector = when (telemetry.outputDevice.routeCategory) {
        OutputRouteCategory.BLUETOOTH -> Icons.Default.BluetoothAudio
        OutputRouteCategory.USB -> Icons.Default.Usb
        OutputRouteCategory.WIRED -> Icons.Default.Headphones
        OutputRouteCategory.SPEAKER -> Icons.Default.Speaker
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 600.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PowerAmoledColors.SurfaceCard)
                .border(1.dp, uiAccentColor.copy(alpha = 0.35f), RoundedCornerShape(24.dp))
                .padding(16.dp)
        ) {
            // 1. Original EqualizerSP Header Bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(uiAccentColor.copy(alpha = 0.16f))
                            .border(1.dp, uiAccentColor.copy(alpha = 0.5f), RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.GraphicEq,
                            contentDescription = null,
                            tint = uiAccentColor,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Column {
                        Text(
                            text = strings.audioInfoTitle,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(
                                        if (state.masterEnabled) uiAccentColor.copy(alpha = 0.18f)
                                        else PowerAmoledColors.SurfaceDark
                                    )
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = if (state.masterEnabled) strings.eqActiveBadge else strings.eqInactiveBadge,
                                    color = if (state.masterEnabled) uiAccentColor else PowerAmoledColors.TextMuted,
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Text(
                                text = "EqualizerSP Global",
                                color = PowerAmoledColors.TextMuted,
                                fontSize = 10.5.sp
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, CircleShape)
                        .clickable { onOpenSettings() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Settings,
                        contentDescription = strings.tabSettings,
                        tint = PowerAmoledColors.TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 2. Scrollable Modular Telemetry Cards
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Row A: Output Device + Engine Clock Hero Tiles
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1.15f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(14.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                            .padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = deviceIcon,
                                contentDescription = null,
                                tint = uiAccentColor,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = strings.outputDeviceHeader,
                                color = PowerAmoledColors.TextMuted,
                                fontSize = 9.5.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Text(
                            text = telemetry.outputDevice.displayName,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val routeLocalized = strings.routeLabel(telemetry.outputDevice.routeCategory)
                        Text(
                            text = if (state.autoDevicePresetEnabled)
                                "$routeLocalized • ${strings.autoPresetTag}"
                            else
                                routeLocalized,
                            color = PowerAmoledColors.TextSecondary,
                            fontSize = 10.5.sp
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(0.85f)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(14.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                            .padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = strings.dspClockHeader,
                            color = PowerAmoledColors.TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = srKhzText,
                            color = uiAccentColor,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        val fftClampedByOs = telemetry.isFftClampedByOs
                        Text(
                            text = if (fftClampedByOs) {
                                "FFT ${telemetry.activeFftBlockSize} (${strings.osLimitBadge})"
                            } else {
                                "FFT ${telemetry.activeFftBlockSize} • ${telemetry.framesPerBuffer}f"
                            },
                            color = if (fftClampedByOs) PowerAmoledColors.HeadroomWarnYellow else PowerAmoledColors.TextSecondary,
                            fontSize = 10.5.sp,
                            fontWeight = if (fftClampedByOs) FontWeight.SemiBold else FontWeight.Normal
                        )
                        if (fftClampedByOs) {
                            Text(
                                text = "${strings.targetLabel} ${telemetry.requestedFftBlockSize} • ${telemetry.framesPerBuffer}f",
                                color = PowerAmoledColors.TextMuted,
                                fontSize = 9.5.sp
                            )
                        }
                    }
                }

                // A2: Active OEM Conflicting Audio Effect Warning Banner (via ADB DUMP)
                if (pipelineDiagnostics.conflictingOemEffects.isNotEmpty()) {
                    val warnAmber = PowerAmoledColors.HeadroomWarnYellow
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(warnAmber.copy(alpha = 0.12f))
                            .border(1.dp, warnAmber.copy(alpha = 0.65f), RoundedCornerShape(14.dp))
                            .padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = strings.oemEffectWarnTitle,
                            color = warnAmber,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            text = "${strings.oemEffectWarnBodyPrefix} ${pipelineDiagnostics.conflictingOemEffects.joinToString(", ")} ${strings.oemEffectWarnBodySuffix}",
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 11.sp
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(warnAmber.copy(alpha = 0.22f))
                                .border(1.dp, warnAmber.copy(alpha = 0.75f), RoundedCornerShape(8.dp))
                                .clickable { onOpenSystemSoundSettings() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = strings.openSystemSoundSettings,
                                color = warnAmber,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Row B: Core Equalizer & Preamp Spec Card
                val leftFilterMode = state.leftChannel.passFilterMode
                val rightFilterMode = state.rightChannel.passFilterMode
                val hasChannelFilter = leftFilterMode != ChannelPassFilterMode.NONE ||
                    rightFilterMode != ChannelPassFilterMode.NONE
                val channelFilterText = when {
                    !hasChannelFilter -> strings.inactive
                    leftFilterMode == rightFilterMode -> "L & R • ${strings.passFilterLabel(leftFilterMode)}"
                    else -> {
                        val lTag = if (leftFilterMode == ChannelPassFilterMode.NONE) strings.normal else leftFilterMode.badge
                        val rTag = if (rightFilterMode == ChannelPassFilterMode.NONE) strings.normal else rightFilterMode.badge
                        "L: $lTag • R: $rTag"
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    Text(
                        text = strings.eqEngineHeader,
                        color = PowerAmoledColors.TextMuted,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    AudioInfoMetricRow(
                        label = strings.activePresetLabel,
                        value = state.activePresetName,
                        valueColor = uiAccentColor
                    )
                    AudioInfoMetricRow(
                        label = strings.architectureLabel,
                        value = "${telemetry.activeStageMode.steps}-Step Dual L/R"
                    )
                    AudioInfoMetricRow(
                        label = strings.configLabel,
                        value = "${state.graphicBandCount.count} Band • ${state.eqTopology.label} • Q $effectiveQ"
                    )
                    AudioInfoMetricRow(
                        label = strings.channelStrengthLabel,
                        value = "${state.channelMode.badge} (${if (state.isChannelsIdentical) "L=R" else "L≠R"}) • ${state.eqScalePercent}%"
                    )
                    AudioInfoMetricRow(
                        label = strings.channelFilterLabel,
                        value = channelFilterText,
                        valueColor = if (hasChannelFilter) uiAccentColor else PowerAmoledColors.TextSecondary
                    )
                    AudioInfoMetricRow(
                        label = strings.subsonicLabel,
                        value = if (state.subsonicEnabled) "${state.subsonicFreqHz} Hz • 36 dB/oct" else strings.inactive,
                        valueColor = if (state.subsonicEnabled) uiAccentColor else PowerAmoledColors.TextSecondary
                    )
                    AudioInfoMetricRow(
                        label = strings.eqPeakLabel,
                        value = peakInfoText,
                        valueColor = if (maxOf(telemetry.eqNetPeakLeftDb, telemetry.eqNetPeakRightDb) > 0.15f)
                            PowerAmoledColors.ClipRed else curveMainColor
                    )
                    AudioInfoMetricRow(
                        label = strings.preampLabel,
                        value = preampFullText
                    )
                    // A2 & A3: Live AudioFlinger Pipeline, Bluetooth Codec & OEM Effect Status (ADB DUMP)
                    if (pipelineDiagnostics.dumpPermissionGranted) {
                        val pipelineLabel = listOfNotNull(
                            pipelineDiagnostics.outputFormat,
                            pipelineDiagnostics.mixerType
                        ).joinToString(" • ")
                        if (pipelineLabel.isNotBlank()) {
                            AudioInfoMetricRow(
                                label = strings.formatMixerLabel,
                                value = pipelineLabel,
                                valueColor = uiAccentColor
                            )
                        }
                        if (telemetry.outputDevice.routeCategory == OutputRouteCategory.BLUETOOTH &&
                            !pipelineDiagnostics.bluetoothCodec.isNullOrBlank()
                        ) {
                            AudioInfoMetricRow(
                                label = strings.btCodecLabel,
                                value = pipelineDiagnostics.bluetoothCodec,
                                valueColor = uiAccentColor
                            )
                        }
                        AudioInfoMetricRow(
                            label = strings.oemEffectLabel,
                            value = if (pipelineDiagnostics.conflictingOemEffects.isEmpty()) {
                                strings.cleanStatus
                            } else {
                                "${strings.active} (${pipelineDiagnostics.conflictingOemEffects.joinToString(", ")})"
                            },
                            valueColor = if (pipelineDiagnostics.conflictingOemEffects.isEmpty()) {
                                uiAccentColor
                            } else {
                                PowerAmoledColors.HeadroomWarnYellow
                            }
                        )
                    }
                }

                // Row C: Tone & Volume 3-Column Strip
                val bassFreqL = state.leftChannel.bassFreqHz.roundToInt()
                val bassFreqR = state.rightChannel.bassFreqHz.roundToInt()
                val bassSecondaryText = if (bassFreqL != bassFreqR) {
                    "L ${bassFreqL}Hz / R ${bassFreqR}Hz"
                } else {
                    "${bassFreqL}Hz • $bassPct%"
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    AudioInfoMiniCard(
                        title = strings.bass.uppercase(),
                        primary = bassPrimaryText,
                        secondary = bassSecondaryText,
                        accent = uiAccentColor,
                        modifier = Modifier.weight(1f)
                    )
                    AudioInfoMiniCard(
                        title = strings.volMaster.uppercase(),
                        primary = "$masterVolumePercent%",
                        secondary = strings.phoneMediaSub,
                        accent = uiAccentColor,
                        modifier = Modifier.weight(1f)
                    )
                    AudioInfoMiniCard(
                        title = "VOL L / R",
                        primary = volLShort,
                        secondary = "R: $volRShort",
                        accent = if (isBalanceOffset) leftColor else rightColor,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Row D: Dynamics & Protection Status Strip (Compressor / Limiter / Balance)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    AudioInfoStatusChip(
                        label = strings.compressorLabel,
                        status = strings.inactive,
                        statusColor = uiAccentColor,
                        modifier = Modifier.weight(1f)
                    )
                    AudioInfoStatusChip(
                        label = strings.limiterLabel,
                        status = if (state.safetyCeilingLimiter) strings.active else strings.inactive,
                        statusColor = if (state.safetyCeilingLimiter) PowerAmoledColors.HeadroomWarnYellow else uiAccentColor,
                        modifier = Modifier.weight(1f)
                    )
                    AudioInfoStatusChip(
                        label = strings.balanceLabel,
                        status = balanceLabel,
                        statusColor = if (isBalanceOffset) leftColor else PowerAmoledColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                }

                // Row E: Output Global / Active Audio Sessions Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    val pureGlobalActive = state.globalMixFallback && telemetry.isPureGlobalMode
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (pureGlobalActive) strings.globalOutputHeader else "${strings.activeSessionsHeader} (${telemetry.attachedSessions.size})",
                            color = PowerAmoledColors.TextMuted,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when {
                                pureGlobalActive && telemetry.globalMixAttached -> strings.directActiveStatus
                                pureGlobalActive -> strings.standbyStatus
                                telemetry.adbDumpGranted -> "ADB ✓"
                                else -> "Global"
                            },
                            color = if ((pureGlobalActive && telemetry.globalMixAttached) || (!pureGlobalActive && telemetry.adbDumpGranted)) {
                                uiAccentColor
                            } else PowerAmoledColors.TextSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (pureGlobalActive) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (telemetry.globalMixAttached) strings.allAudioNoSession else strings.waitingGlobalMix,
                                color = if (telemetry.globalMixAttached) PowerAmoledColors.TextPrimary else PowerAmoledColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = if (telemetry.globalMixAttached) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (telemetry.globalMixAttached) {
                                Text(
                                    text = "Global • $srKhzText",
                                    color = uiAccentColor,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    } else if (telemetry.attachedSessions.isEmpty()) {
                        Text(
                            text = strings.noActiveMusicPlayer,
                            color = PowerAmoledColors.TextSecondary,
                            fontSize = 11.5.sp
                        )
                    } else {
                        telemetry.attachedSessions.forEach { s ->
                            val sSr = if (s.streamSampleRateHz > 0) {
                                String.format(Locale.US, "%.1f kHz", s.streamSampleRateHz / 1000.0)
                            } else {
                                srKhzText
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = s.appLabel,
                                    color = PowerAmoledColors.TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "#${s.sessionId} • $sSr",
                                    color = uiAccentColor,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }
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
                    Text(strings.close, color = uiAccentColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun AudioInfoMetricRow(
    label: String,
    value: String,
    valueColor: Color = PowerAmoledColors.TextPrimary
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = PowerAmoledColors.TextSecondary,
            fontSize = 11.5.sp
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            color = valueColor,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AudioInfoMiniCard(
    title: String,
    primary: String,
    secondary: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
            .padding(horizontal = 9.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = title,
            color = PowerAmoledColors.TextMuted,
            fontSize = 8.8.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(
            text = primary,
            color = accent,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1
        )
        Text(
            text = secondary,
            color = PowerAmoledColors.TextSecondary,
            fontSize = 9.5.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun AudioInfoStatusChip(
    label: String,
    status: String,
    statusColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.6f), RoundedCornerShape(11.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            color = PowerAmoledColors.TextMuted,
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = status,
            color = statusColor,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/**
 * Top-left stereo channel selector (`L+R`, `LEFT`, `RIGHT`, `L | R`) with spring-animated
 * variable-width sliding pill indicator and smooth per-channel accent transitions (60–120 FPS).
 */
@Composable
private fun ChannelModeSlidingPillBar(
    selectedMode: StereoChannelMode,
    uiAccentColor: Color,
    leftColor: Color,
    rightColor: Color,
    onSelectMode: (StereoChannelMode) -> Unit
) {
    val entries = StereoChannelMode.entries
    val selectedIndex = entries.indexOf(selectedMode).coerceIn(0, entries.lastIndex)
    val density = LocalDensity.current

    val slotX = remember { FloatArray(entries.size) }
    val slotW = remember { FloatArray(entries.size) }
    var layoutVersion by remember { mutableIntStateOf(0) }
    var pillHeightPx by remember { mutableIntStateOf(0) }

    val pillXAnim = remember { Animatable(0f) }
    val pillWAnim = remember { Animatable(0f) }
    var hasSnapped by remember { mutableStateOf(false) }

    val targetAccent = when (selectedMode) {
        StereoChannelMode.LEFT_ONLY -> leftColor
        StereoChannelMode.RIGHT_ONLY -> rightColor
        else -> uiAccentColor
    }
    val animatedAccent by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(durationMillis = 180),
        label = "channel_mode_pill_accent"
    )

    LaunchedEffect(selectedIndex, layoutVersion) {
        val targetX = slotX[selectedIndex]
        val targetW = slotW[selectedIndex]
        if (targetW > 0f) {
            if (!hasSnapped) {
                pillXAnim.snapTo(targetX)
                pillWAnim.snapTo(targetW)
                hasSnapped = true
            } else {
                val spec = spring<Float>(dampingRatio = 0.78f, stiffness = 460f)
                launch { pillXAnim.animateTo(targetX, spec) }
                launch { pillWAnim.animateTo(targetW, spec) }
            }
        }
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(20.dp))
            .padding(2.dp)
    ) {
        if (hasSnapped && pillHeightPx > 0 && pillWAnim.value > 0f) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(pillXAnim.value.roundToInt(), 0) }
                    .size(
                        width = with(density) { pillWAnim.value.toDp() },
                        height = with(density) { pillHeightPx.toDp() }
                    )
                    .clip(RoundedCornerShape(16.dp))
                    .background(animatedAccent.copy(alpha = 0.21f))
                    .border(1.dp, animatedAccent.copy(alpha = 0.50f), RoundedCornerShape(16.dp))
            )
        }

        Row(
            modifier = Modifier.onSizeChanged { sz ->
                if (sz.height > 0 && sz.height != pillHeightPx) {
                    pillHeightPx = sz.height
                }
            },
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            entries.forEachIndexed { index, mode ->
                val selected = index == selectedIndex
                val targetTextColor = when {
                    !selected -> PowerAmoledColors.TextSecondary
                    mode == StereoChannelMode.LEFT_ONLY -> leftColor
                    mode == StereoChannelMode.RIGHT_ONLY -> rightColor
                    else -> uiAccentColor
                }
                val textColor by animateColorAsState(
                    targetValue = targetTextColor,
                    animationSpec = tween(durationMillis = 160),
                    label = "channel_mode_text_$index"
                )
                val interactionSource = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .onGloballyPositioned { coords ->
                            val x = coords.positionInParent().x
                            val w = coords.size.width.toFloat()
                            if (w > 0f && (abs(slotX[index] - x) > 0.5f || abs(slotW[index] - w) > 0.5f)) {
                                slotX[index] = x
                                slotW[index] = w
                                layoutVersion++
                            }
                        }
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null
                        ) { onSelectMode(mode) }
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = mode.badge,
                        color = textColor,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

/**
 * Compact spring-animated EQ Power toggle switch placed beside the Slider Lock button.
 * Tap invokes the existing confirmation dialog; once confirmed, track color and sliding thumb
 * transition smoothly with spring physics.
 */
@Composable
private fun PowerAnimatedToggleSwitch(
    enabled: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    val trackBg by animateColorAsState(
        targetValue = if (enabled) accentColor.copy(alpha = 0.24f) else PowerAmoledColors.SurfaceDark,
        animationSpec = tween(durationMillis = 200),
        label = "eq_power_track_bg"
    )
    val trackBorder by animateColorAsState(
        targetValue = if (enabled) accentColor.copy(alpha = 0.82f) else PowerAmoledColors.BorderSubtle,
        animationSpec = tween(durationMillis = 200),
        label = "eq_power_track_border"
    )
    val thumbColor by animateColorAsState(
        targetValue = if (enabled) accentColor else PowerAmoledColors.TextMuted,
        animationSpec = tween(durationMillis = 200),
        label = "eq_power_thumb_color"
    )
    val thumbIconTint by animateColorAsState(
        targetValue = if (enabled) PowerAmoledColors.BgPitchBlack else PowerAmoledColors.SurfaceCard,
        animationSpec = tween(durationMillis = 200),
        label = "eq_power_thumb_icon"
    )
    val thumbOffsetX by animateDpAsState(
        targetValue = if (enabled) 21.dp else 3.dp,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 480f),
        label = "eq_power_thumb_offset"
    )
    val interactionSource = remember { MutableInteractionSource() }

    Box(
        modifier = Modifier
            .size(width = 42.dp, height = 24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(trackBg)
            .border(1.dp, trackBorder, RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .offset { IntOffset(thumbOffsetX.roundToPx(), 0) }
                .size(18.dp)
                .clip(CircleShape)
                .background(thumbColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Default.GraphicEq,
                contentDescription = if (enabled) "Matikan EQ" else "Aktifkan EQ",
                tint = thumbIconTint,
                modifier = Modifier.size(11.dp)
            )
        }
    }
}

/**
 * Floating Preset Picker Dialog styled to match [AudioInfoDialog]:
 * rounded floating AMOLED card with drag-to-reorder handles, share/import actions, and quick delete.
 */
@Composable
private fun FloatingPresetDialog(
    presets: List<StereoPreset>,
    activePresetName: String,
    slidersLocked: Boolean,
    uiAccentColor: Color,
    leftColor: Color,
    onDismiss: () -> Unit,
    onSelectPreset: (StereoPreset) -> Unit,
    onSaveOrder: (List<String>) -> Unit,
    onSharePreset: (StereoPreset) -> Unit,
    onDeletePreset: (String) -> Unit,
    onDeleteAllBuiltIns: () -> Unit,
    onImportClick: () -> Unit,
    onSaveNewClick: () -> Unit
) {
    val strings = LocalAppStrings.current
    val listScrollState = rememberScrollState()
    val hasBuiltInPresets = presets.any { it.isBuiltIn }

    var orderedPresets by remember { mutableStateOf(presets) }
    var draggedPresetId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var pendingSavedOrderIds by remember { mutableStateOf<List<String>?>(null) }
    val itemHeightsPx = remember { mutableStateMapOf<String, Int>() }
    var showOrderSavedBadge by remember { mutableStateOf(false) }

    LaunchedEffect(presets, draggedPresetId) {
        if (draggedPresetId == null) {
            val incomingIds = presets.map { it.id }
            val pending = pendingSavedOrderIds
            if (pending != null) {
                if (incomingIds == pending || presets.size != orderedPresets.size) {
                    orderedPresets = presets
                    pendingSavedOrderIds = null
                }
            } else {
                orderedPresets = presets
            }
        }
    }

    LaunchedEffect(showOrderSavedBadge) {
        if (showOrderSavedBadge) {
            delay(1800L)
            showOrderSavedBadge = false
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 580.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PowerAmoledColors.SurfaceCard)
                .border(1.dp, uiAccentColor.copy(alpha = 0.35f), RoundedCornerShape(24.dp))
                .padding(16.dp)
        ) {
            // 1. Floating Header (matching AudioInfoDialog design language)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(uiAccentColor.copy(alpha = 0.16f))
                            .border(1.dp, uiAccentColor.copy(alpha = 0.5f), RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = null,
                            tint = uiAccentColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    Column {
                        Text(
                            text = if (slidersLocked) strings.presetsLockedTitle else strings.presetsTitle,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = when {
                                showOrderSavedBadge -> strings.orderSavedBadge
                                orderedPresets.size > 1 -> strings.dragOrderHint
                                else -> "${orderedPresets.size} ${strings.preset}"
                            },
                            color = if (showOrderSavedBadge) uiAccentColor else PowerAmoledColors.TextMuted,
                            fontSize = 10.5.sp,
                            fontWeight = if (showOrderSavedBadge) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(12.dp))
                            .clickable { onImportClick() }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = strings.importBtn,
                            color = uiAccentColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(uiAccentColor.copy(alpha = 0.16f))
                            .border(1.dp, uiAccentColor.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                            .clickable { onSaveNewClick() }
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = strings.addSaveBtn,
                            color = uiAccentColor,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (slidersLocked) {
                Text(
                    text = strings.unlockSlidersHint,
                    color = PowerAmoledColors.HeadroomWarnYellow,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            // 2. Scrollable Reorderable Preset List
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(listScrollState, enabled = draggedPresetId == null),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (orderedPresets.isEmpty()) {
                    Text(
                        text = strings.noPresetsHint,
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 14.dp)
                    )
                }

                orderedPresets.forEach { preset ->
                    key(preset.id) {
                        val isCurrent = activePresetName.removeSuffix(" *") == preset.name
                        val isDualAsymmetric = preset.leftChannel != preset.rightChannel
                        val hasLpfOrHpf = preset.leftChannel.passFilterMode != ChannelPassFilterMode.NONE ||
                            preset.rightChannel.passFilterMode != ChannelPassFilterMode.NONE
                        val filterSuffix = if (hasLpfOrHpf) {
                            val lTag = if (preset.leftChannel.passFilterMode == ChannelPassFilterMode.NONE) "" else "L:${preset.leftChannel.passFilterMode.badge}"
                            val rTag = if (preset.rightChannel.passFilterMode == ChannelPassFilterMode.NONE) "" else "R:${preset.rightChannel.passFilterMode.badge}"
                            val joined = listOf(lTag, rTag).filter { it.isNotEmpty() }.joinToString("/")
                            if (joined.isNotEmpty()) " • $joined" else ""
                        } else ""
                        val isDragging = draggedPresetId == preset.id

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .zIndex(if (isDragging) 10f else 0f)
                                .graphicsLayer {
                                    translationY = if (isDragging) dragOffsetY else 0f
                                    scaleX = if (isDragging) 1.02f else 1f
                                    scaleY = if (isDragging) 1.02f else 1f
                                    shadowElevation = if (isDragging) 14f else 0f
                                }
                                .onSizeChanged { sz ->
                                    if (sz.height > 0) itemHeightsPx[preset.id] = sz.height
                                }
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    when {
                                        isDragging -> uiAccentColor.copy(alpha = 0.24f)
                                        isCurrent -> uiAccentColor.copy(alpha = 0.15f)
                                        else -> PowerAmoledColors.SurfaceDark
                                    }
                                )
                                .border(
                                    width = if (isDragging) 1.5.dp else 1.dp,
                                    color = when {
                                        isDragging -> uiAccentColor
                                        isCurrent -> uiAccentColor.copy(alpha = 0.6f)
                                        else -> PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f)
                                    },
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .clickable(enabled = !slidersLocked && draggedPresetId == null) {
                                    onSelectPreset(preset)
                                }
                                .padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(width = 34.dp, height = 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .pointerInput(preset.id) {
                                        detectVerticalDragGestures(
                                            onDragStart = {
                                                draggedPresetId = preset.id
                                                dragOffsetY = 0f
                                            },
                                            onVerticalDrag = { change, dragAmount ->
                                                change.consume()
                                                dragOffsetY += dragAmount
                                                val rowHeight = (itemHeightsPx[preset.id] ?: 140).toFloat().coerceAtLeast(60f)
                                                val swapThreshold = rowHeight * 0.65f

                                                while (dragOffsetY > swapThreshold) {
                                                    val currentList = orderedPresets
                                                    val currentIndex = currentList.indexOfFirst { it.id == preset.id }
                                                    if (currentIndex !in 0 until currentList.lastIndex) break
                                                    val mutable = currentList.toMutableList()
                                                    val moved = mutable.removeAt(currentIndex)
                                                    mutable.add(currentIndex + 1, moved)
                                                    orderedPresets = mutable
                                                    dragOffsetY -= rowHeight
                                                }
                                                while (dragOffsetY < -swapThreshold) {
                                                    val currentList = orderedPresets
                                                    val currentIndex = currentList.indexOfFirst { it.id == preset.id }
                                                    if (currentIndex <= 0) break
                                                    val mutable = currentList.toMutableList()
                                                    val moved = mutable.removeAt(currentIndex)
                                                    mutable.add(currentIndex - 1, moved)
                                                    orderedPresets = mutable
                                                    dragOffsetY += rowHeight
                                                }
                                            },
                                            onDragEnd = {
                                                val finalIds = orderedPresets.map { it.id }
                                                pendingSavedOrderIds = finalIds
                                                onSaveOrder(finalIds)
                                                draggedPresetId = null
                                                dragOffsetY = 0f
                                                showOrderSavedBadge = true
                                            },
                                            onDragCancel = {
                                                val finalIds = orderedPresets.map { it.id }
                                                pendingSavedOrderIds = finalIds
                                                onSaveOrder(finalIds)
                                                draggedPresetId = null
                                                dragOffsetY = 0f
                                            }
                                        )
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DragHandle,
                                    contentDescription = strings.dragOrderHint,
                                    tint = if (isDragging) uiAccentColor else PowerAmoledColors.TextMuted,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 4.dp)
                            ) {
                                Text(
                                    text = preset.name,
                                    color = if (slidersLocked) PowerAmoledColors.TextSecondary else PowerAmoledColors.TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${preset.category} • ${preset.graphicBandCount.label}" +
                                        (if (isDualAsymmetric) " • L≠R" else "") +
                                        filterSuffix,
                                    color = if (isDualAsymmetric) leftColor else PowerAmoledColors.TextSecondary,
                                    fontSize = 10.5.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onSharePreset(preset) }
                                        .padding(6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Share,
                                        contentDescription = strings.sharePresetTitle,
                                        tint = uiAccentColor.copy(alpha = 0.85f),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            pendingSavedOrderIds = null
                                            onDeletePreset(preset.id)
                                        }
                                        .padding(6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Delete",
                                        tint = PowerAmoledColors.TextMuted,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // 3. Footer Row (matching AudioInfoDialog)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = if (hasBuiltInPresets) Arrangement.SpaceBetween else Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasBuiltInPresets) {
                    TextButton(onClick = onDeleteAllBuiltIns) {
                        Text(
                            text = strings.deleteBuiltInsBtn,
                            color = PowerAmoledColors.TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(
                        text = strings.close,
                        color = uiAccentColor,
                        fontWeight = FontWeight.Bold,
                        fontSize = 13.sp
                    )
                }
            }
        }
    }
}

/**
 * Detailed Hardware Telemetry Modal opened by tapping the compact CPU/GPU/Temp/RAM chip beside `→ 0dB`.
 * Displays real sensor values, active hardware sensor source, clock/cores, thermal status, and RAM footprint.
 */
@Composable
private fun HardwareMonitorDialog(
    snapshot: HardwareTelemetrySnapshot,
    thermalStatusHint: String,
    adbDumpGranted: Boolean,
    uiAccentColor: Color,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val cpuColor = when {
        snapshot.cpuPercent != null && snapshot.cpuPercent >= 95 -> PowerAmoledColors.ClipRed
        snapshot.cpuPercent != null && snapshot.cpuPercent >= 85 -> PowerAmoledColors.HeadroomWarnYellow
        else -> uiAccentColor
    }
    val tempColor = when {
        snapshot.tempCelsius != null && snapshot.tempCelsius >= 46f -> PowerAmoledColors.ClipRed
        snapshot.tempCelsius != null && snapshot.tempCelsius >= 42f -> PowerAmoledColors.HeadroomWarnYellow
        else -> uiAccentColor
    }
    val ramColor = when {
        snapshot.ramPercent != null && snapshot.ramPercent >= 92 -> PowerAmoledColors.ClipRed
        snapshot.ramPercent != null && snapshot.ramPercent >= 85 -> PowerAmoledColors.HeadroomWarnYellow
        else -> uiAccentColor
    }

    val cpuPrimary = snapshot.cpuPercent?.let { "$it%" } ?: "--"
    val cpuDetail = buildString {
        if (snapshot.cpuClockMhz != null && snapshot.cpuClockMhz > 0) {
            append("${snapshot.cpuClockMhz} MHz • ")
        }
        append("${snapshot.cpuCoreCount} ${strings.hwCores}")
    }
    val gpuPrimary = when {
        snapshot.gpuPercent != null -> "${snapshot.gpuPercent}%"
        snapshot.liveFps != null -> "${snapshot.liveFps} FPS"
        else -> "--"
    }
    val gpuDetail = when {
        snapshot.gpuPercent != null && snapshot.liveFps != null -> "${snapshot.liveFps} FPS"
        snapshot.gpuPercent == null -> strings.hwOsBlockedFallbackFps
        else -> ""
    }
    val tempPrimary = snapshot.tempCelsius?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--"
    val ramPrimary = snapshot.ramPercent?.let { "$it%" } ?: "--"
    val ramDetail = if (snapshot.ramTotalMb > 0L) {
        String.format(Locale.US, "%.2f / %.2f GB", snapshot.ramUsedMb / 1024.0, snapshot.ramTotalMb / 1024.0)
    } else {
        "--"
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .heightIn(max = 560.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(PowerAmoledColors.SurfaceCard)
                .border(1.dp, uiAccentColor.copy(alpha = 0.35f), RoundedCornerShape(24.dp))
                .padding(16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(11.dp))
                            .background(uiAccentColor.copy(alpha = 0.16f))
                            .border(1.dp, uiAccentColor.copy(alpha = 0.5f), RoundedCornerShape(11.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Memory,
                            contentDescription = null,
                            tint = uiAccentColor,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    Column {
                        Text(
                            text = strings.hardwareMonitorTitle,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (adbDumpGranted || snapshot.adbEnhanced) "ADB DUMP ✓" else "Sensor Real-Time",
                            color = if (adbDumpGranted || snapshot.adbEnhanced) uiAccentColor else PowerAmoledColors.TextMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HardwareMetricTile(
                        title = strings.hwCpu.uppercase(),
                        primary = cpuPrimary,
                        detail = cpuDetail,
                        sourceLabel = "${strings.hwSource}: ${snapshot.cpuSource.ifBlank { "--" }}",
                        accent = cpuColor,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    HardwareMetricTile(
                        title = strings.hwGpu.uppercase(),
                        primary = gpuPrimary,
                        detail = gpuDetail,
                        sourceLabel = "${strings.hwSource}: ${snapshot.gpuSource.ifBlank { "Choreographer FPS" }}",
                        accent = uiAccentColor,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HardwareMetricTile(
                        title = strings.hwTemp.uppercase(),
                        primary = tempPrimary,
                        detail = thermalStatusHint,
                        sourceLabel = "${strings.hwSource}: ${snapshot.tempSource.ifBlank { "--" }}",
                        accent = tempColor,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    HardwareMetricTile(
                        title = strings.hwRam.uppercase(),
                        primary = ramPrimary,
                        detail = ramDetail,
                        sourceLabel = "${strings.hwSource}: ActivityManager",
                        accent = ramColor,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }

                if (!adbDumpGranted) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 11.dp, vertical = 9.dp)
                    ) {
                        Text(
                            text = strings.hwAdbTip,
                            color = PowerAmoledColors.TextSecondary,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(onClick = onDismiss) {
                    Text(strings.close, color = uiAccentColor, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun HardwareMetricTile(
    title: String,
    primary: String,
    detail: String,
    sourceLabel: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f), RoundedCornerShape(14.dp))
            .padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = title,
            color = PowerAmoledColors.TextMuted,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(
            text = primary,
            color = accent,
            fontSize = 18.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1
        )
        if (detail.isNotBlank()) {
            Text(
                text = detail,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 10.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = sourceLabel,
            color = PowerAmoledColors.TextMuted,
            fontSize = 9.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}




