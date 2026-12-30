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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.audio.LiveRtaSnapshot
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.model.formatFrequencyCompact
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.theme.PowerAmoledColors
import kotlin.math.max

/**
 * Interactive 20 Hz – 20 kHz EQ Frequency Curve + Side-by-Side Dual RTA (RTA L & RTA R).
 */
@Composable
fun StereoCurveOverviewBox(
    curveData: StereoCurveUiData,
    rtaSnapshot: LiveRtaSnapshot,
    liveSpectrumEnabled: Boolean,
    maxRangeDb: Float,
    viewportStartFraction: Float,
    viewportWidthFraction: Float,
    onScrubFraction: (Float) -> Unit,
    onSnapPreampZeroDb: () -> Unit,
    onRequestRtaPermission: () -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnScrub by rememberUpdatedState(onScrubFraction)
    val latestWidthFrac by rememberUpdatedState(viewportWidthFraction)

    val worstEqNetPeak = max(curveData.leftPeakNetDb, curveData.rightPeakNetDb)
    val eqOverZeroDb = worstEqNetPeak > 0.15f

    Column(modifier = modifier.fillMaxWidth()) {
        // 1. EQ Peak & 1-Tap 0 dB Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val eqPeakText = if (curveData.isIdentical) {
                val sign = if (curveData.leftPeakNetDb > 0.04f) "+" else ""
                "Peak EQ: ${formatFrequencyCompact(curveData.leftPeakFreqHz)}Hz ($sign${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}dB)"
            } else {
                "Peak L: ${formatFrequencyCompact(curveData.leftPeakFreqHz)}Hz (${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}dB)  •  R: ${formatFrequencyCompact(curveData.rightPeakFreqHz)}Hz (${formatDbOneDecimal(curveData.rightPeakNetDb.toDouble())}dB)"
            }
            Text(
                text = eqPeakText,
                color = when {
                    eqOverZeroDb -> Color(0xFFFF3B30)
                    worstEqNetPeak >= -1.0f -> PowerAmoledColors.PureEmerald
                    else -> PowerAmoledColors.TextSecondary
                },
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(
                        if (eqOverZeroDb) Color(0xFFFF3B30).copy(alpha = 0.22f)
                        else PowerAmoledColors.SurfaceCard
                    )
                    .border(
                        1.dp,
                        if (eqOverZeroDb) Color(0xFFFF3B30) else PowerAmoledColors.BorderSubtle,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable { onSnapPreampZeroDb() }
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "→ 0dB",
                    color = if (eqOverZeroDb) Color(0xFFFF5252) else PowerAmoledColors.GainLowLime,
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.ExtraBold
                )
            }
        }

        // 2. Clean EQ Frequency Curve + 0 dB Ceiling + Fader Viewport Scrubber
        val curveHeight = if (liveSpectrumEnabled) 60.dp else 84.dp
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(curveHeight)
                .clip(RoundedCornerShape(14.dp))
                .background(PowerAmoledColors.SurfaceGraph)
                .border(
                    width = 1.dp,
                    color = if (eqOverZeroDb) Color(0xFFFF3B30).copy(alpha = 0.65f)
                    else PowerAmoledColors.BorderSubtle.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(14.dp)
                )
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val frac = ((offset.x / size.width.coerceAtLeast(1)) - latestWidthFrac * 0.5f)
                            .coerceIn(0f, (1f - latestWidthFrac).coerceAtLeast(0.001f))
                        latestOnScrub(frac / (1f - latestWidthFrac).coerceAtLeast(0.001f))
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val denom = (1f - latestWidthFrac).coerceAtLeast(0.001f)
                        val targetStart = (change.position.x / size.width.coerceAtLeast(1) - latestWidthFrac * 0.5f)
                            .coerceIn(0f, denom)
                        latestOnScrub(targetStart / denom)
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val padV = 6.dp.toPx()
                val usableH = (h - padV * 2f).coerceAtLeast(1f)
                val zeroY = padV + usableH * 0.44f
                val pxPerDb = (usableH * 0.42f) / maxRangeDb.coerceAtLeast(12f)

                fun dbToY(db: Float): Float {
                    return (zeroY - db * pxPerDb).coerceIn(3.dp.toPx(), h - 3.dp.toPx())
                }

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

                // 0 dB reference ceiling line
                drawLine(
                    color = if (eqOverZeroDb) Color(0xFFFF5252).copy(alpha = 0.85f)
                    else PowerAmoledColors.PureEmerald.copy(alpha = 0.65f),
                    start = Offset(4.dp.toPx(), zeroY),
                    end = Offset(w - 4.dp.toPx(), zeroY),
                    strokeWidth = 1.2.dp.toPx()
                )

                fun buildSmoothPath(pointsDb: FloatArray): Path {
                    val path = Path()
                    if (pointsDb.isEmpty()) return path
                    val n = pointsDb.size
                    for (i in 0 until n) {
                        val x = (i.toFloat() / (n - 1).coerceAtLeast(1)) * w
                        val y = dbToY(pointsDb[i])
                        if (i == 0) path.moveTo(x, y)
                        else {
                            val prevX = ((i - 1).toFloat() / (n - 1).coerceAtLeast(1)) * w
                            val prevY = dbToY(pointsDb[i - 1])
                            val cx = (prevX + x) * 0.5f
                            path.cubicTo(cx, prevY, cx, y, x, y)
                        }
                    }
                    return path
                }

                fun drawOverZeroWarningFill(pointsDb: FloatArray) {
                    if (pointsDb.isEmpty()) return
                    val n = pointsDb.size
                    val clipPath = Path()
                    var inClip = false
                    for (i in 0 until n) {
                        val x = (i.toFloat() / (n - 1).coerceAtLeast(1)) * w
                        val db = pointsDb[i]
                        if (db > 0.1f) {
                            val y = dbToY(db)
                            if (!inClip) {
                                clipPath.moveTo(x, zeroY)
                                clipPath.lineTo(x, y)
                                inClip = true
                            } else {
                                clipPath.lineTo(x, y)
                            }
                        } else if (inClip) {
                            clipPath.lineTo(x, zeroY)
                            clipPath.close()
                            inClip = false
                        }
                    }
                    if (inClip) {
                        clipPath.lineTo(w, zeroY)
                        clipPath.close()
                    }
                    drawPath(path = clipPath, color = Color(0xFFFF3B30).copy(alpha = 0.25f))
                }

                val leftPts = curveData.leftCurveDb
                val rightPts = curveData.rightCurveDb

                if (leftPts.isNotEmpty()) {
                    drawOverZeroWarningFill(leftPts)
                    if (!curveData.isIdentical) drawOverZeroWarningFill(rightPts)

                    if (curveData.isIdentical) {
                        val spectrumBrush = Brush.verticalGradient(
                            0.00f to PowerAmoledColors.GainHighOrange,
                            0.25f to PowerAmoledColors.GainMidYellow,
                            0.45f to PowerAmoledColors.GainLowLime,
                            0.60f to PowerAmoledColors.GainZeroBlue,
                            1.00f to PowerAmoledColors.GainCutBlue
                        )
                        val path = buildSmoothPath(leftPts)
                        drawPath(path, spectrumBrush, style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round), alpha = 0.25f)
                        drawPath(path, spectrumBrush, style = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        val px = (curveData.leftPeakIndex.toFloat() / (leftPts.size - 1).coerceAtLeast(1)) * w
                        val py = dbToY(curveData.leftPeakNetDb)
                        val dotCol = if (curveData.leftPeakNetDb > 0.15f) Color(0xFFFF3B30) else PowerAmoledColors.PureEmerald
                        drawCircle(dotCol.copy(alpha = 0.35f), radius = 6.dp.toPx(), center = Offset(px, py))
                        drawCircle(dotCol, radius = 3.dp.toPx(), center = Offset(px, py))
                    } else {
                        val rightPath = buildSmoothPath(rightPts)
                        val leftPath = buildSmoothPath(leftPts)

                        drawPath(rightPath, PowerAmoledColors.RightOrange.copy(alpha = 0.24f), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(rightPath, PowerAmoledColors.RightOrange, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        drawPath(leftPath, PowerAmoledColors.LeftCyan.copy(alpha = 0.24f), style = Stroke(4.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(leftPath, PowerAmoledColors.LeftCyan, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        val lx = (curveData.leftPeakIndex.toFloat() / (leftPts.size - 1).coerceAtLeast(1)) * w
                        val ly = dbToY(curveData.leftPeakNetDb)
                        drawCircle(PowerAmoledColors.LeftCyan, radius = 3.dp.toPx(), center = Offset(lx, ly))

                        val rx = (curveData.rightPeakIndex.toFloat() / (rightPts.size - 1).coerceAtLeast(1)) * w
                        val ry = dbToY(curveData.rightPeakNetDb)
                        drawCircle(PowerAmoledColors.RightOrange, radius = 3.dp.toPx(), center = Offset(rx, ry))
                    }
                }
            }

            Text(
                text = "0dB",
                color = if (eqOverZeroDb) Color(0xFFFF5252) else PowerAmoledColors.PureEmerald,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 5.dp, bottom = 8.dp)
            )

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 1.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                listOf("20", "100", "500", "2K", "8K", "20K").forEach { lbl ->
                    Text(
                        text = lbl,
                        color = Color.White.copy(alpha = 0.35f),
                        fontSize = 7.5.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            if (!curveData.isIdentical) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(text = "● L", color = PowerAmoledColors.LeftCyan, fontSize = 8.5.sp, fontWeight = FontWeight.Bold)
                    Text(text = "● R", color = PowerAmoledColors.RightOrange, fontSize = 8.5.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // 3. Side-by-Side Dual RTA: [ RTA L ]  |  [ RTA R ]
        if (liveSpectrumEnabled) {
            Spacer(modifier = Modifier.height(5.dp))
            if (!rtaSnapshot.permissionGranted) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(PowerAmoledColors.SurfaceDark)
                        .border(1.dp, PowerAmoledColors.LeftCyan.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .clickable { onRequestRtaPermission() }
                        .padding(vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Ketuk untuk Mengaktifkan RTA L & RTA R",
                        color = PowerAmoledColors.LeftCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SingleChannelRtaCard(
                        title = "RTA L",
                        accentColor = PowerAmoledColors.LeftCyan,
                        bars = rtaSnapshot.leftSpectrumNorm,
                        holds = rtaSnapshot.leftPeakHoldNorm,
                        peakFreqHz = rtaSnapshot.leftPeakFreqHz,
                        peakDbfs = rtaSnapshot.leftPeakDbfs,
                        isClipping = rtaSnapshot.isLeftClipping,
                        modifier = Modifier.weight(1f)
                    )
                    SingleChannelRtaCard(
                        title = "RTA R",
                        accentColor = PowerAmoledColors.RightOrange,
                        bars = rtaSnapshot.rightSpectrumNorm,
                        holds = rtaSnapshot.rightPeakHoldNorm,
                        peakFreqHz = rtaSnapshot.rightPeakFreqHz,
                        peakDbfs = rtaSnapshot.rightPeakDbfs,
                        isClipping = rtaSnapshot.isRightClipping,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun SingleChannelRtaCard(
    title: String,
    accentColor: Color,
    bars: FloatArray,
    holds: FloatArray,
    peakFreqHz: Double,
    peakDbfs: Float,
    isClipping: Boolean,
    modifier: Modifier = Modifier
) {
    val hasSignal = peakFreqHz > 0.0
    val statusColor = when {
        isClipping -> Color(0xFFFF3B30)
        hasSignal && peakDbfs >= -3.0f -> PowerAmoledColors.GainMidYellow
        hasSignal -> accentColor
        else -> PowerAmoledColors.TextMuted
    }
    val readoutText = when {
        isClipping -> "${formatFrequencyCompact(peakFreqHz)}Hz CLIP!"
        hasSignal -> "${formatFrequencyCompact(peakFreqHz)}Hz ${formatDbOneDecimal(peakDbfs.toDouble())}dB"
        else -> "Siaga"
    }

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PowerAmoledColors.SurfaceGraph)
            .border(
                width = 1.dp,
                color = if (isClipping) Color(0xFFFF3B30).copy(alpha = 0.75f)
                else PowerAmoledColors.BorderSubtle.copy(alpha = 0.45f),
                shape = RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 7.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = accentColor,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.ExtraBold
            )
            Text(
                text = readoutText,
                color = statusColor,
                fontSize = 9.sp,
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

                // Top 0 dB ceiling reference line inside each RTA
                drawLine(
                    color = if (isClipping) Color(0xFFFF5252).copy(alpha = 0.85f)
                    else PowerAmoledColors.PureEmerald.copy(alpha = 0.35f),
                    start = Offset(0f, ceilingY),
                    end = Offset(w, ceilingY),
                    strokeWidth = 1.dp.toPx()
                )

                val count = bars.size.coerceAtLeast(1)
                val step = w / count.toFloat()
                val barW = (step * 0.68f).coerceAtLeast(1.4f)

                for (i in 0 until bars.size) {
                    val mag = bars[i].coerceIn(0f, 1f)
                    val hold = holds.getOrElse(i) { 0f }.coerceIn(0f, 1f)
                    val x = i * step + (step - barW) * 0.5f

                    if (mag > 0.01f) {
                        val topY = bottomY - mag * spanH
                        val barCol = when {
                            mag >= 0.94f -> Color(0xFFFF3B30).copy(alpha = 0.78f)
                            mag >= 0.82f -> PowerAmoledColors.GainMidYellow.copy(alpha = 0.68f)
                            else -> accentColor.copy(alpha = 0.45f)
                        }
                        drawRect(
                            color = barCol,
                            topLeft = Offset(x, topY),
                            size = Size(barW, bottomY - topY)
                        )
                    }

                    if (hold > 0.03f) {
                        val holdY = bottomY - hold * spanH
                        val capCol = when {
                            hold >= 0.94f -> Color(0xFFFF3B30)
                            hold >= 0.82f -> PowerAmoledColors.GainMidYellow
                            else -> accentColor
                        }
                        drawLine(
                            color = capCol,
                            start = Offset(x, holdY),
                            end = Offset(x + barW, holdY),
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}
