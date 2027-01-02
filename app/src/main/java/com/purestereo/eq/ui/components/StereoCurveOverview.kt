package com.purestereo.eq.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.model.formatFrequencyCompact
import com.purestereo.eq.service.HardwareTelemetrySnapshot
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.i18n.LocalAppStrings
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

private val LOG_AXIS_MARKERS: List<Pair<String, Float>> = listOf(
    20.0 to "20",
    100.0 to "100",
    500.0 to "500",
    2000.0 to "2K",
    8000.0 to "8K",
    20000.0 to "20K"
).map { (hz, label) ->
    label to (ln(hz / 20.0) / ln(20000.0 / 20.0)).toFloat().coerceIn(0f, 1f)
}

/**
 * Interactive 20 Hz – 20 kHz EQ Frequency Curve (with optional Combined L+R RTA inside the wide box)
 * plus optional Side-by-Side Dual RTA (RTA L & RTA R) cards below.
 *
 * Performance & Accuracy architecture (60–120 FPS smooth across all Android phones):
 * - [rtaSnapshotFlow] & [hardwareSnapshotFlow] are collected ONLY inside dedicated leaf composables so
 *   periodic updates never trigger recomposition of the EQ curve paths, Peak header, or 31 vertical faders.
 * - Canvas [Path] instances are cached via [remember] and reset in-place to eliminate per-frame GC.
 * - Frequency axis markers (`20`, `100`, `500`, `2K`, `8K`, `20K`) and vertical grid ticks sit at
 *   their exact logarithmic X coordinates `ln(f / 20) / ln(1000)`, matching the EQ curve & RTA 1:1.
 */
@Composable
fun StereoCurveOverviewBox(
    curveDataFlow: StateFlow<StereoCurveUiData>,
    rtaSnapshotFlow: StateFlow<LiveRtaSnapshot>,
    hardwareSnapshotFlow: StateFlow<HardwareTelemetrySnapshot>,
    hardwareMonitorEnabled: Boolean,
    combinedRtaEnabled: Boolean,
    splitRtaEnabled: Boolean,
    outputPeakMeterEnabled: Boolean,
    curveMainColor: Color,
    leftColor: Color,
    rightColor: Color,
    accentColor: Color,
    maxRangeDb: Float,
    viewportStartFraction: Float,
    viewportWidthFraction: Float,
    onScrubFraction: (Float) -> Unit,
    onSnapPreampZeroDb: () -> Unit,
    onHardwareMonitorClick: () -> Unit,
    onResetRtaPeaks: () -> Unit,
    onRequestRtaPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val curveData by curveDataFlow.collectAsState()
    val latestOnScrub by rememberUpdatedState(onScrubFraction)
    val latestWidthFrac by rememberUpdatedState(viewportWidthFraction)

    val leftEffectivePeak = if (curveData.leftMuted) Float.NEGATIVE_INFINITY else curveData.leftPeakNetDb
    val rightEffectivePeak = if (curveData.rightMuted) Float.NEGATIVE_INFINITY else curveData.rightPeakNetDb
    val worstEqNetPeak = max(leftEffectivePeak, rightEffectivePeak)
    val bothMuted = curveData.leftMuted && curveData.rightMuted
    val eqOverZeroDb = !bothMuted && worstEqNetPeak > 0.15f

    // Pre-allocated Path objects reused across redraws (zero GC churn during 120 FPS drags)
    val leftPath = remember { Path() }
    val rightPath = remember { Path() }
    val clipPathL = remember { Path() }
    val clipPathR = remember { Path() }

    Column(modifier = modifier.fillMaxWidth()) {
        // 1. Exact EQ Peak + Compact CPU/GPU/Temp/RAM Pill + 1-Tap 0 dB Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val eqPeakText = when {
                bothMuted -> "${strings.peak} EQ: MUTE"
                curveData.isIdentical && !curveData.leftMuted -> {
                    val sign = if (curveData.leftPeakNetDb > 0.04f) "+" else ""
                    "${strings.peak}: ${formatFrequencyCompact(curveData.leftPeakFreqHz)}Hz ($sign${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}dB)"
                }
                else -> {
                    val lStr = if (curveData.leftMuted) "MUTE"
                    else "${formatFrequencyCompact(curveData.leftPeakFreqHz)}Hz (${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}dB)"
                    val rStr = if (curveData.rightMuted) "MUTE"
                    else "${formatFrequencyCompact(curveData.rightPeakFreqHz)}Hz (${formatDbOneDecimal(curveData.rightPeakNetDb.toDouble())}dB)"
                    "${strings.peak} L:$lStr R:$rStr"
                }
            }
            Text(
                text = eqPeakText,
                color = when {
                    bothMuted -> PowerAmoledColors.TextMuted
                    eqOverZeroDb -> PowerAmoledColors.ClipRed
                    worstEqNetPeak >= -1.0f -> curveMainColor
                    else -> PowerAmoledColors.TextSecondary
                },
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp)
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hardwareMonitorEnabled) {
                    CompactHardwareMonitorChip(
                        hardwareSnapshotFlow = hardwareSnapshotFlow,
                        accentColor = accentColor,
                        onClick = onHardwareMonitorClick
                    )
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (eqOverZeroDb) PowerAmoledColors.ClipRed.copy(alpha = 0.22f)
                            else PowerAmoledColors.SurfaceCard
                        )
                        .border(
                            1.dp,
                            if (eqOverZeroDb) PowerAmoledColors.ClipRed else PowerAmoledColors.BorderSubtle,
                            RoundedCornerShape(8.dp)
                        )
                        .clickable(enabled = !bothMuted) { onSnapPreampZeroDb() }
                        .padding(horizontal = 7.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "→ 0dB",
                        color = when {
                            bothMuted -> PowerAmoledColors.TextMuted
                            eqOverZeroDb -> PowerAmoledColors.ClipRed
                            else -> accentColor
                        },
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        // 2. Wide EQ Frequency Curve + Isolated Combined L+R RTA Layer + 0 dB Ceiling + Scrubber
        val curveHeight = if (splitRtaEnabled) 66.dp else 88.dp
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(curveHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(PowerAmoledColors.SurfaceGraph)
                .border(
                    width = 1.dp,
                    color = if (eqOverZeroDb) PowerAmoledColors.ClipRed.copy(alpha = 0.72f)
                    else PowerAmoledColors.BorderSubtle.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(14.dp)
                )
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (latestWidthFrac >= 0.999f) return@detectTapGestures
                        val denom = (1f - latestWidthFrac).coerceAtLeast(0.001f)
                        val frac = ((offset.x / size.width.coerceAtLeast(1)) - latestWidthFrac * 0.5f)
                            .coerceIn(0f, denom)
                        latestOnScrub(frac / denom)
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        if (latestWidthFrac >= 0.999f) return@detectDragGestures
                        val denom = (1f - latestWidthFrac).coerceAtLeast(0.001f)
                        val targetStart = (change.position.x / size.width.coerceAtLeast(1) - latestWidthFrac * 0.5f)
                            .coerceIn(0f, denom)
                        latestOnScrub(targetStart / denom)
                    }
                }
        ) {
            // Isolated 60 FPS Combined L+R RTA canvas (never invalidates curve paths or parent UI)
            if (combinedRtaEnabled) {
                CombinedRtaOverlayCanvas(
                    rtaSnapshotFlow = rtaSnapshotFlow,
                    curveMainColor = curveMainColor,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Static/on-drag EQ Response Curve Canvas
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val padV = 6.dp.toPx()
                val usableH = (h - padV * 2f).coerceAtLeast(1f)
                val zeroY = padV + usableH * 0.44f
                val pxPerDb = (usableH * 0.42f) / maxRangeDb.coerceAtLeast(12f)
                val minY = 3.dp.toPx()
                val maxY = h - 3.dp.toPx()

                fun dbToY(db: Float): Float = (zeroY - db * pxPerDb).coerceIn(minY, maxY)

                // Draggable fader viewport highlight
                val clampedWidthFrac = viewportWidthFraction.coerceIn(0.12f, 1f)
                if (clampedWidthFrac < 0.99f) {
                    val boxX = (viewportStartFraction.coerceIn(0f, 1f - clampedWidthFrac)) * w
                    val boxW = clampedWidthFrac * w
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.06f),
                        topLeft = Offset(boxX, 2.dp.toPx()),
                        size = Size(boxW, h - 4.dp.toPx()),
                        cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx())
                    )
                }

                // Exact logarithmic vertical grid ticks at 100 Hz, 500 Hz, 2 kHz, and 8 kHz
                val gridCol = Color.White.copy(alpha = 0.07f)
                val gridStroke = 0.8.dp.toPx()
                for (mIdx in 1 until LOG_AXIS_MARKERS.lastIndex) {
                    val gx = LOG_AXIS_MARKERS[mIdx].second * w
                    drawLine(
                        color = gridCol,
                        start = Offset(gx, 4.dp.toPx()),
                        end = Offset(gx, h - 12.dp.toPx()),
                        strokeWidth = gridStroke
                    )
                }

                // 0 dB reference ceiling line
                drawLine(
                    color = if (eqOverZeroDb) PowerAmoledColors.ClipRed.copy(alpha = 0.9f)
                    else curveMainColor.copy(alpha = 0.62f),
                    start = Offset(4.dp.toPx(), zeroY),
                    end = Offset(w - 4.dp.toPx(), zeroY),
                    strokeWidth = 1.2.dp.toPx()
                )

                fun fillSmoothPath(target: Path, pointsDb: FloatArray) {
                    target.reset()
                    val n = pointsDb.size
                    if (n == 0) return
                    if (n == 1) {
                        target.moveTo(0f, dbToY(pointsDb[0]))
                        return
                    }
                    val stepX = w / (n - 1).coerceAtLeast(1)
                    var yPrev = dbToY(pointsDb[0])
                    target.moveTo(0f, yPrev)
                    if (n == 2) {
                        target.lineTo(w, dbToY(pointsDb[1]))
                        return
                    }

                    // Zero-allocation Fritsch-Carlson monotone cubic Hermite Bezier:
                    // C1-smooth diagonal tangents on steep Sub-Sonic / 31-band slopes with ZERO overshoot past peaks!
                    var yCurr = dbToY(pointsDb[1])
                    var dPrev = (yCurr - yPrev) / stepX
                    var mPrev = dPrev

                    for (i in 1 until n - 1) {
                        val yNext = dbToY(pointsDb[i + 1])
                        val dNext = (yNext - yCurr) / stepX
                        val mCurr = if (dPrev * dNext <= 0f) {
                            0f
                        } else {
                            // Equal stepX simplifies harmonic mean to 2 / (1/dPrev + 1/dNext)
                            val hm = (2f * dPrev * dNext) / (dPrev + dNext)
                            val cap = 3f * kotlin.math.min(kotlin.math.abs(dPrev), kotlin.math.abs(dNext))
                            hm.coerceIn(-cap, cap)
                        }

                        val x0 = (i - 1) * stepX
                        val x1 = i * stepX
                        val thirdStep = stepX / 3f
                        target.cubicTo(
                            x0 + thirdStep,
                            (yPrev + mPrev * thirdStep).coerceIn(minY, maxY),
                            x1 - thirdStep,
                            (yCurr - mCurr * thirdStep).coerceIn(minY, maxY),
                            x1,
                            yCurr
                        )

                        yPrev = yCurr
                        yCurr = yNext
                        dPrev = dNext
                        mPrev = mCurr
                    }

                    val xSecondLast = (n - 2) * stepX
                    val thirdStep = stepX / 3f
                    target.cubicTo(
                        xSecondLast + thirdStep,
                        (yPrev + mPrev * thirdStep).coerceIn(minY, maxY),
                        w - thirdStep,
                        (yCurr - dPrev * thirdStep).coerceIn(minY, maxY),
                        w,
                        yCurr
                    )
                }

                fun drawOverZeroWarningFill(target: Path, pointsDb: FloatArray) {
                    target.reset()
                    val n = pointsDb.size
                    if (n == 0) return
                    val invDenom = 1f / (n - 1).coerceAtLeast(1)
                    var inClip = false
                    var prevX = 0f
                    var prevDb = pointsDb[0]

                    for (i in 0 until n) {
                        val x = (i * invDenom) * w
                        val db = pointsDb[i]
                        if (db > 0.05f) {
                            val y = dbToY(db)
                            if (!inClip) {
                                val crossX = if (i > 0 && prevDb <= 0.05f && db > prevDb) {
                                    (prevX + ((0f - prevDb) / (db - prevDb)).coerceIn(0f, 1f) * (x - prevX))
                                } else {
                                    x
                                }
                                target.moveTo(crossX, zeroY)
                                target.lineTo(x, y)
                                inClip = true
                            } else {
                                target.lineTo(x, y)
                            }
                        } else if (inClip) {
                            val crossX = if (prevDb > db) {
                                (prevX + ((prevDb - 0f) / (prevDb - db)).coerceIn(0f, 1f) * (x - prevX))
                            } else {
                                x
                            }
                            target.lineTo(crossX, zeroY)
                            target.close()
                            inClip = false
                        }
                        prevX = x
                        prevDb = db
                    }
                    if (inClip) {
                        target.lineTo(w, zeroY)
                        target.close()
                    }
                    drawPath(path = target, color = PowerAmoledColors.ClipRed.copy(alpha = 0.28f))
                }

                val leftPts = curveData.leftCurveDb
                val rightPts = curveData.rightCurveDb

                if (leftPts.isNotEmpty()) {
                    if (!curveData.leftMuted) drawOverZeroWarningFill(clipPathL, leftPts)
                    if (!curveData.isIdentical && !curveData.rightMuted) {
                        drawOverZeroWarningFill(clipPathR, rightPts)
                    }

                    if (curveData.isIdentical) {
                        val drawCol = if (curveData.leftMuted) PowerAmoledColors.TextMuted.copy(alpha = 0.45f) else curveMainColor
                        fillSmoothPath(leftPath, leftPts)
                        drawPath(leftPath, drawCol.copy(alpha = 0.26f), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(leftPath, drawCol, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        if (!curveData.leftMuted) {
                            val px = (curveData.leftPeakLogNorm * w).coerceIn(2.dp.toPx(), w - 2.dp.toPx())
                            val py = dbToY(curveData.leftPeakNetDb)
                            val dotCol = if (curveData.leftPeakNetDb > 0.15f) PowerAmoledColors.ClipRed else curveMainColor
                            drawCircle(dotCol.copy(alpha = 0.35f), radius = 6.dp.toPx(), center = Offset(px, py))
                            drawCircle(dotCol, radius = 3.dp.toPx(), center = Offset(px, py))
                        }
                    } else {
                        val rCol = if (curveData.rightMuted) PowerAmoledColors.TextMuted.copy(alpha = 0.4f) else rightColor
                        val lCol = if (curveData.leftMuted) PowerAmoledColors.TextMuted.copy(alpha = 0.4f) else leftColor

                        fillSmoothPath(rightPath, rightPts)
                        fillSmoothPath(leftPath, leftPts)

                        drawPath(rightPath, rCol.copy(alpha = 0.24f), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(rightPath, rCol, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        drawPath(leftPath, lCol.copy(alpha = 0.24f), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(leftPath, lCol, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        if (!curveData.leftMuted) {
                            val lx = (curveData.leftPeakLogNorm * w).coerceIn(2.dp.toPx(), w - 2.dp.toPx())
                            val ly = dbToY(curveData.leftPeakNetDb)
                            val lDot = if (curveData.leftPeakNetDb > 0.15f) PowerAmoledColors.ClipRed else leftColor
                            drawCircle(lDot, radius = 3.dp.toPx(), center = Offset(lx, ly))
                        }

                        if (!curveData.rightMuted) {
                            val rx = (curveData.rightPeakLogNorm * w).coerceIn(2.dp.toPx(), w - 2.dp.toPx())
                            val ry = dbToY(curveData.rightPeakNetDb)
                            val rDot = if (curveData.rightPeakNetDb > 0.15f) PowerAmoledColors.ClipRed else rightColor
                            drawCircle(rDot, radius = 3.dp.toPx(), center = Offset(rx, ry))
                        }
                    }
                }
            }

            // Pixel-exact Layout anchoring "0dB" to zeroY and frequency labels to true logarithmic X positions
            Layout(
                modifier = Modifier.fillMaxSize(),
                content = {
                    Text(
                        text = "0dB",
                        color = if (eqOverZeroDb) PowerAmoledColors.ClipRed else curveMainColor,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold
                    )
                    LOG_AXIS_MARKERS.forEach { (lbl, _) ->
                        Text(
                            text = lbl,
                            color = Color.White.copy(alpha = 0.38f),
                            fontSize = 7.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            ) { measurables, constraints ->
                val boxW = constraints.maxWidth
                val boxH = constraints.maxHeight
                val loose = Constraints(0, boxW, 0, boxH)
                val placeables = measurables.map { it.measure(loose) }

                val padVPx = 6.dp.toPx()
                val usableHPx = (boxH - padVPx * 2f).coerceAtLeast(1f)
                val zeroYPx = padVPx + usableHPx * 0.44f
                val edgePadPx = 5.dp.roundToPx()

                layout(boxW, boxH) {
                    val zeroPlaceable = placeables[0]
                    val zeroLabelY = (zeroYPx.roundToInt() - zeroPlaceable.height - 1.dp.roundToPx())
                        .coerceAtLeast(2)
                    zeroPlaceable.placeRelative(edgePadPx, zeroLabelY)

                    for (idx in LOG_AXIS_MARKERS.indices) {
                        val p = placeables[idx + 1]
                        val frac = LOG_AXIS_MARKERS[idx].second
                        val y = (boxH - p.height - 1.dp.roundToPx()).coerceAtLeast(0)
                        val x = when (idx) {
                            0 -> edgePadPx
                            LOG_AXIS_MARKERS.lastIndex -> (boxW - p.width - edgePadPx).coerceAtLeast(0)
                            else -> (frac * boxW - p.width * 0.5f).roundToInt()
                                .coerceIn(edgePadPx, (boxW - p.width - edgePadPx).coerceAtLeast(edgePadPx))
                        }
                        p.placeRelative(x, y)
                    }
                }
            }

            if (!curveData.isIdentical) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = if (curveData.leftMuted) "○ L" else "● L",
                        color = if (curveData.leftMuted) PowerAmoledColors.TextMuted else leftColor,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (curveData.rightMuted) "○ R" else "● R",
                        color = if (curveData.rightMuted) PowerAmoledColors.TextMuted else rightColor,
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // 3. Isolated Slim Broadband Output Peak Meter (-60 .. 0 dBFS, all frequencies summed)
        if (outputPeakMeterEnabled) {
            Spacer(modifier = Modifier.height(5.dp))
            TotalOutputPeakMeterStrip(
                rtaSnapshotFlow = rtaSnapshotFlow,
                leftColor = leftColor,
                rightColor = rightColor,
                accentColor = accentColor,
                onResetPeaks = onResetRtaPeaks,
                onRequestPermission = onRequestRtaPermission
            )
        }

        // 4. Isolated Split RTA & Permission Section (only subscribes to 60 FPS flow when needed)
        if (combinedRtaEnabled || splitRtaEnabled) {
            SplitRtaSection(
                rtaSnapshotFlow = rtaSnapshotFlow,
                splitRtaEnabled = splitRtaEnabled,
                suppressPermissionPrompt = outputPeakMeterEnabled,
                leftColor = leftColor,
                rightColor = rightColor,
                accentColor = accentColor,
                onResetRtaPeaks = onResetRtaPeaks,
                onRequestRtaPermission = onRequestRtaPermission
            )
        }
    }
}

@Composable
private fun TotalOutputPeakMeterStrip(
    rtaSnapshotFlow: StateFlow<LiveRtaSnapshot>,
    leftColor: Color,
    rightColor: Color,
    accentColor: Color,
    onResetPeaks: () -> Unit,
    onRequestPermission: () -> Unit
) {
    val rta by rtaSnapshotFlow.collectAsState()
    val clipAny = rta.isOutputTotalClippingLeft || rta.isOutputTotalClippingRight
    val bothMuted = rta.isLeftMuted && rta.isRightMuted
    val peakMaxDb = when {
        bothMuted -> -96.0f
        rta.isLeftMuted -> rta.outputTotalDbfsRight
        rta.isRightMuted -> rta.outputTotalDbfsLeft
        else -> max(rta.outputTotalDbfsLeft, rta.outputTotalDbfsRight)
    }
    val hasLiveLevel = peakMaxDb > -70.0f

    if (!rta.permissionGranted) {
        val strings = LocalAppStrings.current
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(PowerAmoledColors.SurfaceDark)
                .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                .clickable { onRequestPermission() }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = strings.outputTotalMeter,
                color = PowerAmoledColors.TextSecondary,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = strings.allow,
                color = accentColor,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.Bold
            )
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(
                width = 1.dp,
                color = if (clipAny) PowerAmoledColors.ClipRed.copy(alpha = 0.85f)
                else PowerAmoledColors.BorderSubtle.copy(alpha = 0.5f),
                shape = RoundedCornerShape(10.dp)
            )
            .clickable { onResetPeaks() }
            .padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = "OUT",
            color = if (clipAny) PowerAmoledColors.ClipRed else PowerAmoledColors.TextSecondary,
            fontSize = 9.sp,
            fontWeight = FontWeight.ExtraBold
        )

        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(14.dp)
        ) {
            val w = size.width
            val barH = 5.dp.toPx()
            val gap = 4.dp.toPx()
            val yL = (size.height - (barH * 2f + gap)) * 0.5f
            val yR = yL + barH + gap
            val r = CornerRadius(barH * 0.5f, barH * 0.5f)

            // Reference dB ticks (-24, -12, -6, -3 dB on -60..0 dB scale)
            val tickFracs = floatArrayOf(0.60f, 0.80f, 0.90f, 0.95f)
            for (tf in tickFracs) {
                val tx = w * tf
                drawLine(
                    color = Color.White.copy(alpha = if (tf >= 0.94f) 0.25f else 0.12f),
                    start = Offset(tx, 0f),
                    end = Offset(tx, size.height),
                    strokeWidth = 1.dp.toPx()
                )
            }

            fun drawChannelMeter(
                yTop: Float,
                norm: Float,
                holdNorm: Float,
                isClipping: Boolean,
                isMuted: Boolean,
                baseColor: Color
            ) {
                drawRoundRect(
                    color = PowerAmoledColors.SurfaceGraph,
                    topLeft = Offset(0f, yTop),
                    size = Size(w, barH),
                    cornerRadius = r
                )
                if (isMuted) return
                val fillW = (w * norm.coerceIn(0f, 1f))
                if (fillW > 0.5f) {
                    val activeCol = when {
                        isClipping -> PowerAmoledColors.ClipRed
                        norm >= 0.95f -> PowerAmoledColors.HeadroomWarnYellow
                        else -> baseColor
                    }
                    drawRoundRect(
                        color = activeCol,
                        topLeft = Offset(0f, yTop),
                        size = Size(fillW, barH),
                        cornerRadius = r
                    )
                }
                if (holdNorm > 0.01f) {
                    val hx = (w * holdNorm.coerceIn(0f, 1f)).coerceIn(1.dp.toPx(), w - 1.dp.toPx())
                    drawLine(
                        color = if (isClipping) PowerAmoledColors.ClipRed else Color.White.copy(alpha = 0.92f),
                        start = Offset(hx, yTop),
                        end = Offset(hx, yTop + barH),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            drawChannelMeter(
                yTop = yL,
                norm = rta.outputTotalNormLeft,
                holdNorm = rta.outputTotalPeakHoldNormLeft,
                isClipping = rta.isOutputTotalClippingLeft,
                isMuted = rta.isLeftMuted,
                baseColor = leftColor
            )
            drawChannelMeter(
                yTop = yR,
                norm = rta.outputTotalNormRight,
                holdNorm = rta.outputTotalPeakHoldNormRight,
                isClipping = rta.isOutputTotalClippingRight,
                isMuted = rta.isRightMuted,
                baseColor = rightColor
            )
        }

        val readoutText = when {
            bothMuted -> "MUTE"
            clipAny -> "CLIP!"
            hasLiveLevel -> "${if (peakMaxDb > 0.04f) "+" else ""}${formatDbOneDecimal(peakMaxDb.toDouble())} dB"
            else -> "Siaga"
        }
        val readoutColor = when {
            bothMuted -> PowerAmoledColors.TextMuted
            clipAny -> PowerAmoledColors.ClipRed
            hasLiveLevel && peakMaxDb >= -3.0f -> PowerAmoledColors.HeadroomWarnYellow
            hasLiveLevel -> accentColor
            else -> PowerAmoledColors.TextMuted
        }
        Text(
            text = readoutText,
            color = readoutColor,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun CombinedRtaOverlayCanvas(
    rtaSnapshotFlow: StateFlow<LiveRtaSnapshot>,
    curveMainColor: Color,
    modifier: Modifier = Modifier
) {
    val rtaSnapshot by rtaSnapshotFlow.collectAsState()
    Canvas(modifier = modifier) {
        if (!rtaSnapshot.isCapturing || rtaSnapshot.combinedSpectrumNorm.isEmpty()) return@Canvas
        val w = size.width
        val h = size.height
        val padV = 6.dp.toPx()
        val usableH = (h - padV * 2f).coerceAtLeast(1f)
        val zeroY = padV + usableH * 0.44f
        val bottomEdge = h - 2.dp.toPx()
        // 0 dBFS touches zeroY (the 0 dB line!)
        val rtaSpanH = (bottomEdge - zeroY).coerceAtLeast(8f)

        val bars = rtaSnapshot.combinedSpectrumNorm
        val holds = rtaSnapshot.combinedPeakHoldNorm
        val clips = rtaSnapshot.combinedClipMask
        val count = bars.size.coerceAtLeast(1)
        val step = w / count.toFloat()
        val barW = (step * 0.70f).coerceAtLeast(1.4f)
        val usableSpanX = (w - barW).coerceAtLeast(0f)
        val invLast = if (count > 1) 1f / (count - 1).toFloat() else 0f
        val barColorNormal = curveMainColor.copy(alpha = 0.28f)
        val barColorClip = PowerAmoledColors.ClipRed.copy(alpha = 0.65f)
        val capColorNormal = curveMainColor.copy(alpha = 0.82f)
        val capStrokePx = 1.4.dp.toPx()

        for (i in bars.indices) {
            val mag = bars[i].coerceIn(0f, 1f)
            val hold = holds.getOrElse(i) { 0f }.coerceIn(0f, 1f)
            val isBinClip = clips.getOrElse(i) { false }
            val x = (i * invLast) * usableSpanX

            if (mag > 0.01f) {
                val topY = bottomEdge - mag * rtaSpanH
                drawRect(
                    color = if (isBinClip) barColorClip else barColorNormal,
                    topLeft = Offset(x, topY),
                    size = Size(barW, bottomEdge - topY)
                )
            }

            if (hold > 0.03f) {
                val holdY = bottomEdge - hold * rtaSpanH
                drawLine(
                    color = if (isBinClip) PowerAmoledColors.ClipRed else capColorNormal,
                    start = Offset(x, holdY),
                    end = Offset(x + barW, holdY),
                    strokeWidth = capStrokePx,
                    cap = StrokeCap.Round
                )
            }
        }

        if (rtaSnapshot.isCombinedClipping) {
            val r = 14.dp.toPx()
            drawRoundRect(
                color = PowerAmoledColors.ClipRed.copy(alpha = 0.72f),
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = CornerRadius(r, r),
                style = Stroke(width = 1.2.dp.toPx())
            )
        }
    }
}

@Composable
private fun SplitRtaSection(
    rtaSnapshotFlow: StateFlow<LiveRtaSnapshot>,
    splitRtaEnabled: Boolean,
    suppressPermissionPrompt: Boolean,
    leftColor: Color,
    rightColor: Color,
    accentColor: Color,
    onResetRtaPeaks: () -> Unit,
    onRequestRtaPermission: () -> Unit
) {
    val rtaSnapshot by rtaSnapshotFlow.collectAsState()

    if (!rtaSnapshot.permissionGranted) {
        if (suppressPermissionPrompt) return
        val strings = LocalAppStrings.current
        Spacer(modifier = Modifier.height(5.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(PowerAmoledColors.SurfaceDark)
                .border(1.dp, accentColor.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                .clickable { onRequestRtaPermission() }
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = strings.allowAudioForRta,
                color = accentColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
    } else if (splitRtaEnabled) {
        Spacer(modifier = Modifier.height(5.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SingleChannelRtaCard(
                title = "RTA L",
                channelColor = leftColor,
                bars = rtaSnapshot.leftSpectrumNorm,
                holds = rtaSnapshot.leftPeakHoldNorm,
                clipMask = rtaSnapshot.leftClipMask,
                peakFreqHz = rtaSnapshot.leftPeakFreqHz,
                peakDbfs = rtaSnapshot.leftPeakDbfs,
                isClipping = rtaSnapshot.isLeftClipping,
                isMuted = rtaSnapshot.isLeftMuted,
                onTapResetPeaks = onResetRtaPeaks,
                modifier = Modifier.weight(1f)
            )
            SingleChannelRtaCard(
                title = "RTA R",
                channelColor = rightColor,
                bars = rtaSnapshot.rightSpectrumNorm,
                holds = rtaSnapshot.rightPeakHoldNorm,
                clipMask = rtaSnapshot.rightClipMask,
                peakFreqHz = rtaSnapshot.rightPeakFreqHz,
                peakDbfs = rtaSnapshot.rightPeakDbfs,
                isClipping = rtaSnapshot.isRightClipping,
                isMuted = rtaSnapshot.isRightMuted,
                onTapResetPeaks = onResetRtaPeaks,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun SingleChannelRtaCard(
    title: String,
    channelColor: Color,
    bars: FloatArray,
    holds: FloatArray,
    clipMask: BooleanArray,
    peakFreqHz: Double,
    peakDbfs: Float,
    isClipping: Boolean,
    isMuted: Boolean,
    onTapResetPeaks: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasSignal = !isMuted && peakFreqHz > 0.0
    val statusColor = when {
        isMuted -> PowerAmoledColors.TextMuted
        isClipping -> PowerAmoledColors.ClipRed
        hasSignal -> channelColor
        else -> PowerAmoledColors.TextMuted
    }
    val readoutText = when {
        isMuted -> "MUTE"
        isClipping -> {
            val sign = if (peakDbfs > 0.04f) "+" else ""
            "${formatFrequencyCompact(peakFreqHz)}Hz $sign${formatDbOneDecimal(peakDbfs.toDouble())}dB CLIP!"
        }
        hasSignal -> "${formatFrequencyCompact(peakFreqHz)}Hz ${formatDbOneDecimal(peakDbfs.toDouble())}dB"
        else -> "Siaga"
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PowerAmoledColors.SurfaceGraph)
            .border(
                width = 1.dp,
                color = if (!isMuted && isClipping) PowerAmoledColors.ClipRed.copy(alpha = 0.85f)
                else PowerAmoledColors.BorderSubtle.copy(alpha = 0.45f),
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onTapResetPeaks() }
            .padding(horizontal = 7.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = if (isMuted) PowerAmoledColors.TextMuted else channelColor,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.ExtraBold
            )
            Text(
                text = readoutText,
                color = statusColor,
                fontSize = 8.8.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }

        Spacer(modifier = Modifier.height(2.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val ceilingY = 2.dp.toPx()
                val bottomY = h - 1.dp.toPx()
                val spanH = (bottomY - ceilingY).coerceAtLeast(6f)

                // Top 0 dB ceiling reference line
                drawLine(
                    color = when {
                        isMuted -> PowerAmoledColors.BorderSubtle.copy(alpha = 0.4f)
                        isClipping -> PowerAmoledColors.ClipRed.copy(alpha = 0.9f)
                        else -> channelColor.copy(alpha = 0.35f)
                    },
                    start = Offset(0f, ceilingY),
                    end = Offset(w, ceilingY),
                    strokeWidth = 1.dp.toPx()
                )

                if (isMuted) return@Canvas

                val count = bars.size.coerceAtLeast(1)
                val step = w / count.toFloat()
                val barW = (step * 0.68f).coerceAtLeast(1.4f)
                val barColNormal = channelColor.copy(alpha = 0.46f)
                val barColClip = PowerAmoledColors.ClipRed.copy(alpha = 0.85f)
                val capStrokePx = 1.5.dp.toPx()

                for (i in bars.indices) {
                    val mag = bars[i].coerceIn(0f, 1f)
                    val hold = holds.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                    val binClip = clipMask.getOrElse(i) { false }
                    val x = i * step + (step - barW) * 0.5f

                    if (mag > 0.01f) {
                        val topY = bottomY - mag * spanH
                        drawRect(
                            color = if (binClip) barColClip else barColNormal,
                            topLeft = Offset(x, topY),
                            size = Size(barW, bottomY - topY)
                        )
                    }

                    if (hold > 0.03f) {
                        val holdY = bottomY - hold * spanH
                        drawLine(
                            color = if (binClip) PowerAmoledColors.ClipRed else channelColor,
                            start = Offset(x, holdY),
                            end = Offset(x + barW, holdY),
                            strokeWidth = capStrokePx,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}

/**
 * Isolated leaf composable collecting [hardwareSnapshotFlow] without recomposing the EQ curve
 * or 60–120 FPS RTA layers. Sits compactly beside the `→ 0dB` button and opens full details on tap.
 */
@Composable
private fun CompactHardwareMonitorChip(
    hardwareSnapshotFlow: StateFlow<HardwareTelemetrySnapshot>,
    accentColor: Color,
    onClick: () -> Unit
) {
    val hw by hardwareSnapshotFlow.collectAsState()
    val cpuVal = hw.cpuPercent
    val tempVal = hw.tempCelsius
    val gpuVal = hw.gpuPercent
    val fpsVal = hw.liveFps
    val ramVal = hw.ramPercent

    val cpuColor = when {
        cpuVal != null && cpuVal >= 85 -> PowerAmoledColors.HeadroomWarnYellow
        else -> PowerAmoledColors.TextPrimary
    }
    val tempColor = when {
        tempVal != null && tempVal >= 46f -> PowerAmoledColors.ClipRed
        tempVal != null && tempVal >= 42f -> PowerAmoledColors.HeadroomWarnYellow
        else -> accentColor
    }
    val dotColor = PowerAmoledColors.TextMuted.copy(alpha = 0.65f)

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(PowerAmoledColors.SurfaceCard)
            .border(1.dp, PowerAmoledColors.BorderSubtle, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 5.dp, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "C:${cpuVal?.toString() ?: "--"}%",
            color = cpuColor,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        if (gpuVal != null) {
            Text(text = "·", color = dotColor, fontSize = 8.5.sp, maxLines = 1)
            Text(
                text = "G:$gpuVal%",
                color = PowerAmoledColors.TextPrimary,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        } else if (fpsVal != null) {
            Text(text = "·", color = dotColor, fontSize = 8.5.sp, maxLines = 1)
            Text(
                text = "${fpsVal}f",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
        }
        Text(text = "·", color = dotColor, fontSize = 8.5.sp, maxLines = 1)
        Text(
            text = "${tempVal?.roundToInt()?.toString() ?: "--"}°",
            color = tempColor,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(text = "·", color = dotColor, fontSize = 8.5.sp, maxLines = 1)
        Text(
            text = "R:${ramVal?.toString() ?: "--"}%",
            color = PowerAmoledColors.TextSecondary,
            fontSize = 8.5.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
    }
}

