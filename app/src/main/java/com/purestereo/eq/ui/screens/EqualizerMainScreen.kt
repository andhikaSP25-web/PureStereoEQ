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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.audio.EngineTelemetry
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.data.TargetChannel
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.formatFrequencyCompact
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.components.LinearPrecisionBar
import com.purestereo.eq.ui.components.PowerampVerticalFader
import com.purestereo.eq.ui.components.SplitDualVerticalFader
import com.purestereo.eq.ui.components.StereoCurveOverviewBox
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EqualizerMainScreen(
    state: StereoEqState,
    telemetry: EngineTelemetry,
    curveData: StereoCurveUiData,
    rtaSnapshot: LiveRtaSnapshot,
    presets: List<StereoPreset>,
    viewModel: EqViewModel,
    onJumpToSettings: () -> Unit,
    onRequestRtaPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val faderScrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    var viewportPx by remember { mutableIntStateOf(1) }

    var showOverflowMenu by remember { mutableStateOf(false) }
    var showBandMenu by remember { mutableStateOf(false) }
    var showPresetSheet by remember { mutableStateOf(false) }
    var showSavePresetDialog by remember { mutableStateOf(false) }

    val viewportWidthFraction by remember(viewportPx) {
        derivedStateOf {
            val total = (viewportPx + faderScrollState.maxValue).coerceAtLeast(1)
            (viewportPx.toFloat() / total.toFloat()).coerceIn(0.12f, 1f)
        }
    }

    val viewportStartFraction by remember(viewportPx) {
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
        StereoChannelMode.LEFT_ONLY -> PowerAmoledColors.LeftCyan
        StereoChannelMode.RIGHT_ONLY -> PowerAmoledColors.RightOrange
        else -> null
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(PowerAmoledColors.BgPitchBlack)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        // 1. Top Stereo Channel Mode & Band Count Selector
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(PowerAmoledColors.SurfaceDark)
                    .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(20.dp))
                    .padding(2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                StereoChannelMode.entries.forEach { mode ->
                    val selected = state.channelMode == mode
                    val pillColor = when {
                        !selected -> Color.Transparent
                        mode == StereoChannelMode.LEFT_ONLY -> PowerAmoledColors.LeftCyan.copy(alpha = 0.22f)
                        mode == StereoChannelMode.RIGHT_ONLY -> PowerAmoledColors.RightOrange.copy(alpha = 0.22f)
                        else -> PowerAmoledColors.SurfaceThumb
                    }
                    val textColor = when {
                        !selected -> PowerAmoledColors.TextSecondary
                        mode == StereoChannelMode.LEFT_ONLY -> PowerAmoledColors.LeftCyan
                        mode == StereoChannelMode.RIGHT_ONLY -> PowerAmoledColors.RightOrange
                        else -> PowerAmoledColors.TextPrimary
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(pillColor)
                            .clickable { viewModel.setChannelMode(mode) }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = mode.badge,
                            color = textColor,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!state.isChannelsIdentical) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(PowerAmoledColors.LeftCyan.copy(alpha = 0.14f))
                            .border(1.dp, PowerAmoledColors.LeftCyan.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                            .padding(horizontal = 7.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = "L≠R",
                            color = PowerAmoledColors.LeftCyan,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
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
                            .padding(horizontal = 11.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = state.graphicBandCount.label,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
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
                                            PowerAmoledColors.GainLowLime else PowerAmoledColors.TextPrimary,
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

        // 2. Vertical Preamp & Frequency Faders (±1 dB click on rail, drag, double-tap reset)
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
                    oppositeChannelDb = oppositeChannelProfile?.preampDb,
                    oppositeAccentColor = if (state.channelMode == StereoChannelMode.LEFT_ONLY)
                        PowerAmoledColors.RightOrange else PowerAmoledColors.LeftCyan,
                    accentOverride = channelAccent,
                    isPreampContainer = true,
                    columnWidth = 54.dp,
                    onValueChange = { viewModel.updatePreamp(it) },
                    onResetZero = { viewModel.updatePreamp(0.0) }
                )
            }

            Spacer(modifier = Modifier.width(4.dp))

            val leftBands = state.leftChannel.graphicBands
            val rightBands = state.rightChannel.graphicBands
            val activeBands = activeChannelProfile.graphicBands
            val oppBands = oppositeChannelProfile?.graphicBands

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
                    val band = activeBands[index]
                    val freqText = formatFrequencyCompact(band.frequencyHz)
                    val maxRange = state.maxGainRangeDb

                    if (state.channelMode == StereoChannelMode.SPLIT_VIEW) {
                        val lDb = leftBands.getOrNull(index)?.gainDb ?: 0.0
                        val rDb = rightBands.getOrNull(index)?.gainDb ?: 0.0
                        SplitDualVerticalFader(
                            label = freqText,
                            leftDb = lDb,
                            rightDb = rDb,
                            minDb = -maxRange,
                            maxDb = maxRange,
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
                            oppositeChannelDb = oppBands?.getOrNull(index)?.gainDb,
                            oppositeAccentColor = if (state.channelMode == StereoChannelMode.LEFT_ONLY)
                                PowerAmoledColors.RightOrange else PowerAmoledColors.LeftCyan,
                            accentOverride = channelAccent,
                            columnWidth = 45.dp,
                            onValueChange = { viewModel.updateBandGain(index, it) },
                            onResetZero = { viewModel.updateBandGain(index, 0.0) }
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        // 3. EQ Frequency Curve + 0 dB Ceiling + Dual Side-by-Side RTA (RTA L & RTA R)
        StereoCurveOverviewBox(
            curveData = curveData,
            rtaSnapshot = rtaSnapshot,
            liveSpectrumEnabled = state.liveSpectrumEnabled,
            maxRangeDb = state.maxGainRangeDb.toFloat(),
            viewportStartFraction = viewportStartFraction,
            viewportWidthFraction = viewportWidthFraction,
            onScrubFraction = { targetProgress ->
                coroutineScope.launch {
                    val dest = (targetProgress * faderScrollState.maxValue).roundToInt()
                    faderScrollState.scrollTo(dest)
                }
            },
            onSnapPreampZeroDb = { viewModel.snapPreampToZeroDb() },
            onRequestRtaPermission = onRequestRtaPermission
        )

        Spacer(modifier = Modifier.height(8.dp))

        // 4. Action Bar Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (state.autoPreampHeadroom) PowerAmoledColors.PureEmerald.copy(alpha = 0.14f)
                            else PowerAmoledColors.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (state.autoPreampHeadroom) PowerAmoledColors.PureEmerald.copy(alpha = 0.6f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { viewModel.toggleAutoPreamp() }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (state.autoPreampHeadroom) "Auto 0dB" else "Manual",
                        color = if (state.autoPreampHeadroom) PowerAmoledColors.PureEmerald else PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (state.masterEnabled) PowerAmoledColors.LeftCyan.copy(alpha = 0.16f)
                            else PowerAmoledColors.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (state.masterEnabled) PowerAmoledColors.LeftCyan.copy(alpha = 0.7f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { viewModel.toggleMasterEnabled() }
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = "Aktifkan EQ",
                        tint = if (state.masterEnabled) PowerAmoledColors.LeftCyan else PowerAmoledColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(20.dp))
                        .clickable { onJumpToSettings() }
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = "Sesi Audio",
                            tint = PowerAmoledColors.TextSecondary,
                            modifier = Modifier.size(12.dp)
                        )
                        val srK = telemetry.sampleRateHz / 1000
                        Text(
                            text = "${telemetry.attachedSessions.size}/${srK}K",
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            // Active Preset Selector Pill
            Box(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(PowerAmoledColors.SurfaceDark)
                    .border(1.dp, PowerAmoledColors.BorderThumb, RoundedCornerShape(22.dp))
                    .clickable { showPresetSheet = true }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = state.activePresetName,
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Clean 3-Dots Stereo Menu (no Smooth / no Invert)
            Box {
                Box(
                    modifier = Modifier
                        .size(36.dp)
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

                DropdownMenu(
                    expanded = showOverflowMenu,
                    onDismissRequest = { showOverflowMenu = false },
                    modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                ) {
                    DropdownMenuItem(
                        text = { Text("Simpan Preset", color = PowerAmoledColors.GainLowLime, fontWeight = FontWeight.SemiBold) },
                        onClick = {
                            showOverflowMenu = false
                            showSavePresetDialog = true
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text("Salin L → R", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.copyLeftToRight()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Salin R → L", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.copyRightToLeft()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Tukar L ↔ R", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.swapLeftAndRight()
                            showOverflowMenu = false
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text("Reset Flat (0 dB)", color = PowerAmoledColors.GainHighOrange) },
                        onClick = {
                            viewModel.resetFlat(TargetChannel.BOTH)
                            showOverflowMenu = false
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(7.dp))

        // 5. Lower Tone & Stereo Balance Linear Bars (No rotary knobs!)
        val toneAccent = when (state.channelMode) {
            StereoChannelMode.LEFT_ONLY -> PowerAmoledColors.LeftCyan
            StereoChannelMode.RIGHT_ONLY -> PowerAmoledColors.RightOrange
            else -> PowerAmoledColors.GainLowLime
        }
        val chSuffix = when (state.channelMode) {
            StereoChannelMode.LEFT_ONLY -> " (L)"
            StereoChannelMode.RIGHT_ONLY -> " (R)"
            else -> ""
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LinearPrecisionBar(
                title = "Bass$chSuffix",
                valueDb = activeChannelProfile.bassToneDb.coerceIn(0.0, 12.0),
                minDb = 0.0,
                maxDb = 12.0,
                accentColor = toneAccent,
                onValueChange = { viewModel.updateBassTone(it) },
                onReset = { viewModel.updateBassTone(0.0) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = "Treble$chSuffix",
                valueDb = activeChannelProfile.trebleToneDb.coerceIn(0.0, 12.0),
                minDb = 0.0,
                maxDb = 12.0,
                accentColor = toneAccent,
                onValueChange = { viewModel.updateTrebleTone(it) },
                onReset = { viewModel.updateTrebleTone(0.0) },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(5.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LinearPrecisionBar(
                title = "Trim L",
                valueDb = state.leftChannel.trimDb.coerceIn(-12.0, 0.0),
                minDb = -12.0,
                maxDb = 0.0,
                accentColor = PowerAmoledColors.LeftCyan,
                onValueChange = { viewModel.updateChannelTrims(it, state.rightChannel.trimDb) },
                onReset = { viewModel.updateChannelTrims(0.0, state.rightChannel.trimDb) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = "Trim R",
                valueDb = state.rightChannel.trimDb.coerceIn(-12.0, 0.0),
                minDb = -12.0,
                maxDb = 0.0,
                accentColor = PowerAmoledColors.RightOrange,
                onValueChange = { viewModel.updateChannelTrims(state.leftChannel.trimDb, it) },
                onReset = { viewModel.updateChannelTrims(state.leftChannel.trimDb, 0.0) },
                modifier = Modifier.weight(1f)
            )
        }
    }

    // Preset Picker Bottom Sheet (All presets deletable)
    if (showPresetSheet) {
        val hasBuiltInPresets = presets.any { it.isBuiltIn }
        ModalBottomSheet(
            onDismissRequest = { showPresetSheet = false },
            containerColor = PowerAmoledColors.SurfaceCard
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Preset",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (hasBuiltInPresets) {
                            TextButton(onClick = { viewModel.deleteAllBuiltInPresets() }) {
                                Text("Hapus Bawaan", color = PowerAmoledColors.GainHighOrange, fontSize = 12.sp)
                            }
                        }
                        TextButton(
                            onClick = {
                                showPresetSheet = false
                                showSavePresetDialog = true
                            }
                        ) {
                            Text("+ Simpan", color = PowerAmoledColors.GainLowLime, fontSize = 12.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (presets.isEmpty()) {
                    Text(
                        text = "Belum ada preset. Ketuk + Simpan untuk menyimpan setelan Anda.",
                        color = PowerAmoledColors.TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 14.dp)
                    )
                }

                presets.forEach { preset ->
                    val isCurrent = state.activePresetName.removeSuffix(" *") == preset.name
                    val isDualAsymmetric = preset.leftChannel != preset.rightChannel
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isCurrent) PowerAmoledColors.LeftCyan.copy(alpha = 0.14f)
                                else PowerAmoledColors.SurfaceDark
                            )
                            .border(
                                1.dp,
                                if (isCurrent) PowerAmoledColors.LeftCyan.copy(alpha = 0.55f)
                                else PowerAmoledColors.BorderSubtle,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                viewModel.applyPreset(preset)
                                showPresetSheet = false
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = preset.name,
                                color = PowerAmoledColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${preset.category} • ${preset.graphicBandCount.label}" +
                                    if (isDualAsymmetric) " • L≠R" else "",
                                color = if (isDualAsymmetric) PowerAmoledColors.LeftCyan else PowerAmoledColors.TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { viewModel.deletePreset(preset.id) }
                                .padding(6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = "Hapus Preset",
                                tint = PowerAmoledColors.GainHighOrange.copy(alpha = 0.85f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }

    if (showSavePresetDialog) {
        var presetNameInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = { Text("Simpan Preset", color = PowerAmoledColors.TextPrimary) },
            text = {
                OutlinedTextField(
                    value = presetNameInput,
                    onValueChange = { presetNameInput = it },
                    label = { Text("Nama Preset") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.saveCustomPreset(presetNameInput)
                        showSavePresetDialog = false
                    }
                ) {
                    Text("Simpan", color = PowerAmoledColors.GainLowLime)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSavePresetDialog = false }) {
                    Text("Batal", color = PowerAmoledColors.TextSecondary)
                }
            }
        )
    }
}
