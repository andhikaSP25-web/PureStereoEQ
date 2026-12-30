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
import androidx.compose.ui.graphics.PathEffect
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
 * Interactive 20 Hz – 20 kHz Studio Frequency Response, Real-Time Audio RTA Peak Analyzer,
 * and 0 dB Headroom Reference Monitor (with draggable fader viewport scrubber).
 *
 * Displays:
 * - Real-time 64-bar audio RTA spectrum & decaying Peak-Hold caps (`Visualizer`)
 * - Glowing 0 dB reference ceiling line (any EQ curve rising above 0 dB highlights RED!)
 * - Exact EQ Peak Frequency (Hz) & Net Level (dB) marker dots for Left (Cyan) and Right (Orange)
 * - Live Peak Frequency (Hz) & dBFS audio meter + 1-tap `→ 0dB` Preamp alignment button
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
        // 1. Real-Time Peak Frequency & 0 dB Telemetry Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left: Exact Composite Cascade EQ Peak (Hz & Net dB vs 0 dB)
            val eqPeakText = if (curveData.isIdentical) {
                val sign = if (curveData.leftPeakNetDb > 0.04f) "+" else ""
                "EQ Peak: ${formatFrequencyCompact(curveData.leftPeakFreqHz)}Hz ($sign${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}dB)"
            } else {
                "L:${formatFrequencyCompact(curveData.leftPeakFreqHz)}(${formatDbOneDecimal(curveData.leftPeakNetDb.toDouble())}) R:${formatFrequencyCompact(curveData.rightPeakFreqHz)}(${formatDbOneDecimal(curveData.rightPeakNetDb.toDouble())})"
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

            // Center/Right: Live Audio RTA Peak Frequency + 0 dBFS Meter & 1-Tap Snap to 0 dB
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (liveSpectrumEnabled && rtaSnapshot.permissionGranted) {
                    val hasSignal = rtaSnapshot.livePeakFreqHz > 0.0
                    val rtaColor = when {
                        rtaSnapshot.isClippingZeroDb -> Color(0xFFFF3B30)
                        rtaSnapshot.livePeakDbfs >= -3.0f -> PowerAmoledColors.GainMidYellow
                        hasSignal -> PowerAmoledColors.LeftCyan
                        else -> PowerAmoledColors.TextMuted
                    }
                    val rtaLabel = if (hasSignal) {
                        val clipTag = if (rtaSnapshot.isClippingZeroDb) " CLIP!" else ""
                        "RTA: ${formatFrequencyCompact(rtaSnapshot.livePeakFreqHz)}Hz ${formatDbOneDecimal(rtaSnapshot.livePeakDbfs.toDouble())}dB$clipTag"
                    } else {
                        "RTA: Standby"
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(rtaColor.copy(alpha = 0.12f))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = rtaLabel,
                            color = rtaColor,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                    }
                } else if (liveSpectrumEnabled && !rtaSnapshot.permissionGranted) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .background(PowerAmoledColors.LeftCyan.copy(alpha = 0.16f))
                            .border(1.dp, PowerAmoledColors.LeftCyan.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                            .clickable { onRequestRtaPermission() }
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "● Aktifkan RTA",
                            color = PowerAmoledColors.LeftCyan,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // 1-Tap Preamp Alignment to exact 0.0 dB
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
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "→ 0dB",
                        color = if (eqOverZeroDb) Color(0xFFFF5252) else PowerAmoledColors.GainLowLime,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        // 2. Main Real-Time RTA + 0 dB Reference + Dual-Channel EQ Curve Canvas
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(PowerAmoledColors.SurfaceGraph)
                .border(
                    width = 1.dp,
                    color = if (eqOverZeroDb || rtaSnapshot.isClippingZeroDb)
                        Color(0xFFFF3B30).copy(alpha = 0.65f)
                    else
                        PowerAmoledColors.BorderSubtle.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(16.dp)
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
                val padV = 8.dp.toPx()
                val usableH = (h - padV * 2f).coerceAtLeast(1f)
                // Place 0 dB reference clearly at 42% from top (shows +15 dB above & -20 dB below)
                val zeroY = padV + usableH * 0.44f
                val pxPerDb = (usableH * 0.42f) / maxRangeDb.coerceAtLeast(12f)

                fun dbToY(db: Float): Float {
                    return (zeroY - db * pxPerDb).coerceIn(3.dp.toPx(), h - 3.dp.toPx())
                }

                // Visible horizontal fader scroll viewport highlight
                val clampedWidthFrac = viewportWidthFraction.coerceIn(0.12f, 1f)
                if (clampedWidthFrac < 0.99f) {
                    val boxX = (viewportStartFraction.coerceIn(0f, 1f - clampedWidthFrac)) * w
                    val boxW = clampedWidthFrac * w
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.06f),
                        topLeft = Offset(boxX, 2.dp.toPx()),
                        size = Size(boxW, h - 4.dp.toPx()),
                        cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                    )
                }

                // Subtle +12 dB and -12 dB horizontal gridlines
                val dashGrid = PathEffect.dashPathEffect(floatArrayOf(6f, 6f), 0f)
                for (refDb in listOf(12f, -12f)) {
                    val gy = dbToY(refDb)
                    drawLine(
                        color = Color.White.copy(alpha = 0.07f),
                        start = Offset(4.dp.toPx(), gy),
                        end = Offset(w - 4.dp.toPx(), gy),
                        strokeWidth = 0.8.dp.toPx(),
                        pathEffect = dashGrid
                    )
                }

                // REAL-TIME AUDIO RTA SPECTRUM BARS + PEAK-HOLD CAPS (20 Hz - 20 kHz)
                if (liveSpectrumEnabled && rtaSnapshot.isCapturing && rtaSnapshot.spectrumNorm.isNotEmpty()) {
                    val bars = rtaSnapshot.spectrumNorm
                    val holds = rtaSnapshot.peakHoldNorm
                    val count = bars.size
                    val barStep = w / count.toFloat()
                    val barW = (barStep * 0.68f).coerceAtLeast(1.5f)
                    val bottomEdge = h - 2.dp.toPx()
                    val rtaCeilingY = zeroY // Peak 0 dBFS touches the 0 dB line!
                    val rtaSpanH = (bottomEdge - rtaCeilingY).coerceAtLeast(10f)

                    for (i in 0 until count) {
                        val mag = bars[i].coerceIn(0f, 1f)
                        val hold = holds[i].coerceIn(0f, 1f)
                        val x = i * barStep + (barStep - barW) * 0.5f

                        if (mag > 0.01f) {
                            val topY = bottomEdge - mag * rtaSpanH
                            val barColor = when {
                                mag >= 0.94f -> Color(0xFFFF3B30).copy(alpha = 0.55f)
                                mag >= 0.82f -> PowerAmoledColors.GainMidYellow.copy(alpha = 0.42f)
                                else -> PowerAmoledColors.LeftCyan.copy(alpha = 0.24f)
                            }
                            drawRect(
                                color = barColor,
                                topLeft = Offset(x, topY),
                                size = Size(barW, bottomEdge - topY)
                            )
                        }

                        if (hold > 0.03f) {
                            val holdY = bottomEdge - hold * rtaSpanH
                            val capColor = when {
                                hold >= 0.94f -> Color(0xFFFF3B30)
                                hold >= 0.82f -> PowerAmoledColors.GainMidYellow
                                else -> PowerAmoledColors.PureEmerald.copy(alpha = 0.85f)
                            }
                            drawLine(
                                color = capColor,
                                start = Offset(x, holdY),
                                end = Offset(x + barW, holdY),
                                strokeWidth = 1.6.dp.toPx(),
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }

                // BRIGHT 0 dB REFERENCE CEILING LINE (always clearly visible!)
                drawLine(
                    color = if (eqOverZeroDb || rtaSnapshot.isClippingZeroDb)
                        Color(0xFFFF5252).copy(alpha = 0.85f)
                    else
                        PowerAmoledColors.PureEmerald.copy(alpha = 0.65f),
                    start = Offset(4.dp.toPx(), zeroY),
                    end = Offset(w - 4.dp.toPx(), zeroY),
                    strokeWidth = 1.25.dp.toPx()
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

                // Highlight any segment exceeding 0.0 dB in translucent red warning zone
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
                        drawPath(path, spectrumBrush, style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round), alpha = 0.26f)
                        drawPath(path, spectrumBrush, style = Stroke(2.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        // Glowing Peak Marker Dot on curve
                        val px = (curveData.leftPeakIndex.toFloat() / (leftPts.size - 1).coerceAtLeast(1)) * w
                        val py = dbToY(curveData.leftPeakNetDb)
                        val dotCol = if (curveData.leftPeakNetDb > 0.15f) Color(0xFFFF3B30) else PowerAmoledColors.PureEmerald
                        drawCircle(dotCol.copy(alpha = 0.35f), radius = 6.5.dp.toPx(), center = Offset(px, py))
                        drawCircle(dotCol, radius = 3.2.dp.toPx(), center = Offset(px, py))
                    } else {
                        val rightPath = buildSmoothPath(rightPts)
                        val leftPath = buildSmoothPath(leftPts)

                        drawPath(rightPath, PowerAmoledColors.RightOrange.copy(alpha = 0.25f), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(rightPath, PowerAmoledColors.RightOrange, style = Stroke(2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        drawPath(leftPath, PowerAmoledColors.LeftCyan.copy(alpha = 0.25f), style = Stroke(5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        drawPath(leftPath, PowerAmoledColors.LeftCyan, style = Stroke(2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

                        // Dual Peak Marker Dots (L = Cyan, R = Orange)
                        val lx = (curveData.leftPeakIndex.toFloat() / (leftPts.size - 1).coerceAtLeast(1)) * w
                        val ly = dbToY(curveData.leftPeakNetDb)
                        drawCircle(PowerAmoledColors.LeftCyan, radius = 3.2.dp.toPx(), center = Offset(lx, ly))

                        val rx = (curveData.rightPeakIndex.toFloat() / (rightPts.size - 1).coerceAtLeast(1)) * w
                        val ry = dbToY(curveData.rightPeakNetDb)
                        drawCircle(PowerAmoledColors.RightOrange, radius = 3.2.dp.toPx(), center = Offset(rx, ry))
                    }
                }
            }

            // Left-side crisp 0 dB label badge inside graph
            Text(
                text = "0dB",
                color = if (eqOverZeroDb) Color(0xFFFF5252) else PowerAmoledColors.PureEmerald,
                fontSize = 8.5.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 5.dp, bottom = 10.dp)
            )

            // Bottom log frequency scale ticks inside graph
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                listOf("20", "100", "500", "2K", "8K", "20K").forEach { lbl ->
                    Text(
                        text = lbl,
                        color = Color.White.copy(alpha = 0.38f),
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Top-right L/R dual legend when L != R
            if (!curveData.isIdentical) {
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(text = "● L", color = PowerAmoledColors.LeftCyan, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                    Text(text = "● R", color = PowerAmoledColors.RightOrange, fontSize = 9.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
