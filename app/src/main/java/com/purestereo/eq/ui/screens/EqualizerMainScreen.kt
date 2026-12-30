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
import androidx.compose.material.icons.filled.Add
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
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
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
import com.purestereo.eq.model.EqBand
import com.purestereo.eq.model.EqMode
import com.purestereo.eq.model.EqTopology
import com.purestereo.eq.model.FilterType
import com.purestereo.eq.model.GraphicBandCount
import com.purestereo.eq.model.StereoChannelMode
import com.purestereo.eq.model.StereoEqState
import com.purestereo.eq.model.StereoPreset
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.model.formatFrequencyCompact
import com.purestereo.eq.ui.EqViewModel
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.components.LinearPrecisionBar
import com.purestereo.eq.ui.components.PowerampVerticalFader
import com.purestereo.eq.ui.components.SplitDualVerticalFader
import com.purestereo.eq.ui.components.StereoCurveOverviewBox
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.launch
import kotlin.math.exp
import kotlin.math.ln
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
    onJumpToSessions: () -> Unit,
    onRequestRtaPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val faderScrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    var viewportPx by remember { mutableIntStateOf(1) }

    var showOverflowMenu by remember { mutableStateOf(false) }
    var showModeMenu by remember { mutableStateOf(false) }
    var showPresetSheet by remember { mutableStateOf(false) }
    var showSavePresetDialog by remember { mutableStateOf(false) }
    var editingParametricIndex by remember { mutableStateOf<Int?>(null) }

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
        // 1. Top Stereo Channel Mode & Band Architecture Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 4-Mode Stereo Selector: [L+R] [LEFT] [RIGHT] [L|R]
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

                if (state.eqMode == EqMode.PARAMETRIC) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(PowerAmoledColors.SurfaceCard)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(14.dp))
                            .clickable { viewModel.addParametricBand() }
                            .padding(horizontal = 8.dp, vertical = 5.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add PEQ Band",
                                tint = PowerAmoledColors.GainLowLime,
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = "Band",
                                color = PowerAmoledColors.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Mode Pill: 31 Band / 15 Band / 10 Band / PEQ
                Box {
                    val modeText = if (state.eqMode == EqMode.PARAMETRIC) {
                        "PEQ (${activeChannelProfile.parametricBands.size})"
                    } else {
                        state.graphicBandCount.label
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(PowerAmoledColors.SurfaceDark)
                            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(16.dp))
                            .clickable { showModeMenu = true }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = modeText,
                            color = PowerAmoledColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    DropdownMenu(
                        expanded = showModeMenu,
                        onDismissRequest = { showModeMenu = false },
                        modifier = Modifier.background(PowerAmoledColors.SurfaceCard)
                    ) {
                        GraphicBandCount.entries.forEach { count ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Graphic ${count.label} ISO",
                                        color = if (state.eqMode == EqMode.GRAPHIC && state.graphicBandCount == count)
                                            PowerAmoledColors.GainLowLime else PowerAmoledColors.TextPrimary
                                    )
                                },
                                onClick = {
                                    viewModel.setEqMode(EqMode.GRAPHIC)
                                    viewModel.setGraphicBandCount(count)
                                    showModeMenu = false
                                }
                            )
                        }
                        HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Parametric PEQ (Custom Hz / Q)",
                                    color = if (state.eqMode == EqMode.PARAMETRIC)
                                        PowerAmoledColors.LeftCyan else PowerAmoledColors.TextPrimary
                                )
                            },
                            onClick = {
                                viewModel.setEqMode(EqMode.PARAMETRIC)
                                showModeMenu = false
                            }
                        )
                        HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                        EqTopology.entries.forEach { topo ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Band Overlap: ${topo.label}",
                                        color = if (state.eqTopology == topo)
                                            PowerAmoledColors.PureEmerald else PowerAmoledColors.TextSecondary
                                    )
                                },
                                onClick = {
                                    viewModel.setEqTopology(topo)
                                    showModeMenu = false
                                }
                            )
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // 2. Main Poweramp Vertical Fader Section (Fixed Preamp Column + Scrollable Multi-Band Faders)
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Leftmost Fixed Preamp Capsule Column (matches reference screenshot!)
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

            // Horizontally Scrollable Frequency Faders
            val leftBands = state.leftChannel.activeBands(state.eqMode)
            val rightBands = state.rightChannel.activeBands(state.eqMode)
            val activeBands = activeChannelProfile.activeBands(state.eqMode)
            val oppBands = oppositeChannelProfile?.activeBands(state.eqMode)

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
                            },
                            onLabelClick = if (state.eqMode == EqMode.PARAMETRIC) {
                                { editingParametricIndex = index }
                            } else null
                        )
                    } else {
                        val subBadge = if (state.eqMode == EqMode.PARAMETRIC) {
                            if (band.enabled) band.filterType.shortLabel else "OFF"
                        } else null

                        PowerampVerticalFader(
                            label = freqText,
                            subBadge = subBadge,
                            valueDb = band.gainDb,
                            minDb = -maxRange,
                            maxDb = maxRange,
                            oppositeChannelDb = oppBands?.getOrNull(index)?.gainDb,
                            oppositeAccentColor = if (state.channelMode == StereoChannelMode.LEFT_ONLY)
                                PowerAmoledColors.RightOrange else PowerAmoledColors.LeftCyan,
                            accentOverride = channelAccent,
                            columnWidth = 45.dp,
                            onValueChange = { viewModel.updateBandGain(index, it) },
                            onResetZero = { viewModel.updateBandGain(index, 0.0) },
                            onLabelClick = if (state.eqMode == EqMode.PARAMETRIC) {
                                { editingParametricIndex = index }
                            } else null
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        // 3. Real-Time Audio RTA Spectrum + 0 dB Peak Reference + Draggable Viewport Scrubber Box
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

        Spacer(modifier = Modifier.height(10.dp))

        // 4. Poweramp Action Pills Row (Pure Headroom/Limit | Preset Selector | Overflow Menu)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // Left stack / group matching screenshot pills
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Zero-Compression Auto-Preamp Headroom Pill
                val pureActive = state.autoPreampHeadroom && !state.safetyCeilingLimiter
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(
                            if (pureActive) PowerAmoledColors.PureEmerald.copy(alpha = 0.14f)
                            else PowerAmoledColors.SurfaceDark
                        )
                        .border(
                            1.dp,
                            if (pureActive) PowerAmoledColors.PureEmerald.copy(alpha = 0.6f)
                            else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(20.dp)
                        )
                        .clickable { viewModel.toggleAutoPreamp() }
                        .padding(horizontal = 11.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = if (state.autoPreampHeadroom) "0-Comp" else "Manual",
                        color = if (pureActive) PowerAmoledColors.PureEmerald else PowerAmoledColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                // Master EQ Enable / Bypass Wave Icon Pill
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
                        contentDescription = "Master Enable",
                        tint = if (state.masterEnabled) PowerAmoledColors.LeftCyan else PowerAmoledColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }

                // Live Session Count / Sample Rate Badge (matches "0/48K" in Poweramp screenshot!)
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(20.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(20.dp))
                        .clickable { onJumpToSessions() }
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = "Audio Output",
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

            // Center Wide Preset Pill (matches "Bass -15db 67%" pill in screenshot!)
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

            // Right Circular 3-Dots Overflow Button (Stereo Copy/Swap/Smooth tools)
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
                        contentDescription = "Stereo Actions",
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
                        text = { Text("Save Current L/R Preset...", color = PowerAmoledColors.GainLowLime) },
                        onClick = {
                            showOverflowMenu = false
                            showSavePresetDialog = true
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text("Copy Left → Right (L → R)", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.copyLeftToRight()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Copy Right → Left (R → L)", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.copyRightToLeft()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Swap Left ↔ Right (L ↔ R)", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.swapLeftAndRight()
                            showOverflowMenu = false
                        }
                    )
                    HorizontalDivider(color = PowerAmoledColors.BorderSubtle)
                    DropdownMenuItem(
                        text = { Text("Smooth Active Frequency Curve", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.smoothCurve()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Invert Active Gains", color = PowerAmoledColors.TextPrimary) },
                        onClick = {
                            viewModel.invertGains()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = {
                            val limLabel = if (state.safetyCeilingLimiter)
                                "Safety Ceiling Limiter: ON (Tap for Pure)"
                            else
                                "Safety Ceiling Limiter: OFF (Pure 0-Comp)"
                            Text(limLabel, color = PowerAmoledColors.TextSecondary)
                        },
                        onClick = {
                            viewModel.toggleSafetyLimiter()
                            showOverflowMenu = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("Reset Both Channels Flat (0 dB)", color = PowerAmoledColors.GainHighOrange) },
                        onClick = {
                            viewModel.resetFlat(TargetChannel.BOTH)
                            showOverflowMenu = false
                        }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // 5. Lower Linear Tone & L/R Balance Deck (ZERO ROTARY KNOBS as requested by user!)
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
                title = "Bass Shelf$chSuffix",
                valueDb = activeChannelProfile.bassToneDb.coerceIn(0.0, 12.0),
                minDb = 0.0,
                maxDb = 12.0,
                accentColor = toneAccent,
                onValueChange = { viewModel.updateBassTone(it) },
                onReset = { viewModel.updateBassTone(0.0) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = "Treble Shelf$chSuffix",
                valueDb = activeChannelProfile.trebleToneDb.coerceIn(0.0, 12.0),
                minDb = 0.0,
                maxDb = 12.0,
                accentColor = toneAccent,
                onValueChange = { viewModel.updateTrebleTone(it) },
                onReset = { viewModel.updateTrebleTone(0.0) },
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            LinearPrecisionBar(
                title = "Left Trim (L)",
                valueDb = state.leftChannel.trimDb.coerceIn(-12.0, 0.0),
                minDb = -12.0,
                maxDb = 0.0,
                accentColor = PowerAmoledColors.LeftCyan,
                onValueChange = { viewModel.updateChannelTrims(it, state.rightChannel.trimDb) },
                onReset = { viewModel.updateChannelTrims(0.0, state.rightChannel.trimDb) },
                modifier = Modifier.weight(1f)
            )
            LinearPrecisionBar(
                title = "Right Trim (R)",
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

    // Preset Picker Bottom Sheet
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
                        text = "Stereo Presets",
                        color = PowerAmoledColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (hasBuiltInPresets) {
                            TextButton(
                                onClick = { viewModel.deleteAllBuiltInPresets() }
                            ) {
                                Text("Hapus Bawaan", color = PowerAmoledColors.GainHighOrange, fontSize = 12.sp)
                            }
                        }
                        TextButton(
                            onClick = {
                                showPresetSheet = false
                                showSavePresetDialog = true
                            }
                        ) {
                            Text("+ Save", color = PowerAmoledColors.GainLowLime, fontSize = 12.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))

                if (presets.isEmpty()) {
                    Text(
                        text = "Semua preset kosong. Ketuk + Save untuk menyimpan settingan EQ Anda saat ini.",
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
                                text = "${preset.category} • ${preset.eqMode.label}" +
                                    if (isDualAsymmetric) " • Independent L≠R" else " • Symmetric L=R",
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
                                contentDescription = "Delete Preset",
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

    // Save Custom Preset Dialog
    if (showSavePresetDialog) {
        var presetNameInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showSavePresetDialog = false },
            containerColor = PowerAmoledColors.SurfaceCard,
            title = { Text("Simpan Preset Stereo L/R", color = PowerAmoledColors.TextPrimary) },
            text = {
                OutlinedTextField(
                    value = presetNameInput,
                    onValueChange = { presetNameInput = it },
                    label = { Text("Nama Preset (mis. IEM Harman L/R)") },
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

    // Parametric PEQ Precision Band Editor Bottom Sheet
    editingParametricIndex?.let { idx ->
        val band = activeChannelProfile.parametricBands.getOrNull(idx)
        if (band != null) {
            ParametricBandEditorSheet(
                bandIndex = idx,
                band = band,
                channelMode = state.channelMode,
                maxGainRangeDb = state.maxGainRangeDb,
                canDelete = activeChannelProfile.parametricBands.size > 2,
                onUpdate = { updated -> viewModel.updateParametricBand(idx, updated) },
                onDelete = {
                    viewModel.removeParametricBand(idx)
                    editingParametricIndex = null
                },
                onDismiss = { editingParametricIndex = null }
            )
        } else {
            editingParametricIndex = null
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ParametricBandEditorSheet(
    bandIndex: Int,
    band: EqBand,
    channelMode: StereoChannelMode,
    maxGainRangeDb: Double,
    canDelete: Boolean,
    onUpdate: (EqBand) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit
) {
    val logMin = ln(20.0)
    val logMax = ln(20000.0)
    val freqSliderPos = ((ln(band.frequencyHz.coerceIn(20.0, 20000.0)) - logMin) / (logMax - logMin)).toFloat()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = PowerAmoledColors.SurfaceCard
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Parametric Band #${bandIndex + 1} (${channelMode.badge})",
                    color = PowerAmoledColors.TextPrimary,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(
                        checked = band.enabled,
                        onCheckedChange = { onUpdate(band.copy(enabled = it)) }
                    )
                    if (canDelete) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Remove Band",
                            tint = PowerAmoledColors.GainHighOrange,
                            modifier = Modifier
                                .size(22.dp)
                                .clickable { onDelete() }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Filter Type Selector Chips
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterType.entries.forEach { ft ->
                    val active = band.filterType == ft
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(14.dp))
                            .background(
                                if (active) PowerAmoledColors.LeftCyan.copy(alpha = 0.22f)
                                else PowerAmoledColors.SurfaceDark
                            )
                            .border(
                                1.dp,
                                if (active) PowerAmoledColors.LeftCyan else PowerAmoledColors.BorderSubtle,
                                RoundedCornerShape(14.dp)
                            )
                            .clickable { onUpdate(band.copy(filterType = ft)) }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "${ft.shortLabel} • ${ft.fullName}",
                            color = if (active) PowerAmoledColors.LeftCyan else PowerAmoledColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Frequency Slider (Logarithmic 20 Hz - 20,000 Hz)
            Text(
                text = "Frequency: ${band.frequencyHz.roundToInt()} Hz",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = freqSliderPos,
                onValueChange = { pos ->
                    val hz = exp(logMin + pos.toDouble() * (logMax - logMin)).roundToInt().toDouble()
                    onUpdate(band.copy(frequencyHz = hz))
                },
                colors = SliderDefaults.colors(thumbColor = PowerAmoledColors.LeftCyan, activeTrackColor = PowerAmoledColors.LeftCyan)
            )

            // Gain Slider
            Text(
                text = "Gain: ${if (band.gainDb > 0) "+" else ""}${formatDbOneDecimal(band.gainDb)} dB",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = band.gainDb.toFloat(),
                onValueChange = { onUpdate(band.copy(gainDb = it.toDouble())) },
                valueRange = (-maxGainRangeDb.toFloat())..(maxGainRangeDb.toFloat()),
                colors = SliderDefaults.colors(thumbColor = PowerAmoledColors.GainLowLime, activeTrackColor = PowerAmoledColors.GainLowLime)
            )

            // Q-Factor (Bandwidth Smoothness) Slider
            Text(
                text = "Q-Factor (Bandwidth): ${String.format(java.util.Locale.US, "%.2f", band.q)}" +
                    if (band.q < 1.0) " (Wide & Silky)" else if (band.q > 3.5) " (Surgical Narrow)" else " (Balanced)",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Slider(
                value = band.q.toFloat(),
                onValueChange = { onUpdate(band.copy(q = it.toDouble())) },
                valueRange = 0.15f..10.0f,
                colors = SliderDefaults.colors(thumbColor = PowerAmoledColors.RightOrange, activeTrackColor = PowerAmoledColors.RightOrange)
            )

            Spacer(modifier = Modifier.height(18.dp))
        }
    }
}
