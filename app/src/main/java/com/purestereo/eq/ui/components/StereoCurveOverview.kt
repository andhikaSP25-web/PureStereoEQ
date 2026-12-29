package com.purestereo.eq.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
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
import com.purestereo.eq.ui.StereoCurveUiData
import com.purestereo.eq.ui.theme.PowerAmoledColors

/**
 * Interactive 20 Hz - 20 kHz Frequency Response Curve & Fader Viewport Scrubber Box
 * (modeled directly on the Poweramp Equalizer reference screenshot, enhanced with Dual L/R curves).
 */
@Composable
fun StereoCurveOverviewBox(
    curveData: StereoCurveUiData,
    maxRangeDb: Float,
    viewportStartFraction: Float,
    viewportWidthFraction: Float,
    onScrubFraction: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val latestOnScrub by rememberUpdatedState(onScrubFraction)
    val latestWidthFrac by rememberUpdatedState(viewportWidthFraction)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(68.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(PowerAmoledColors.SurfaceGraph)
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
            val padV = 7.dp.toPx()
            val usableH = (h - padV * 2f).coerceAtLeast(1f)
            val midY = padV + usableH * 0.5f

            // Highlight window representing visible horizontal fader scroll range (like Poweramp screenshot!)
            val clampedWidthFrac = viewportWidthFraction.coerceIn(0.12f, 1f)
            if (clampedWidthFrac < 0.99f) {
                val boxX = (viewportStartFraction.coerceIn(0f, 1f - clampedWidthFrac)) * w
                val boxW = clampedWidthFrac * w
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.08f),
                    topLeft = Offset(boxX, 2.dp.toPx()),
                    size = Size(boxW, h - 4.dp.toPx()),
                    cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx())
                )
            }

            // Subtle 0 dB center reference line
            drawLine(
                color = Color.White.copy(alpha = 0.08f),
                start = Offset(6.dp.toPx(), midY),
                end = Offset(w - 6.dp.toPx(), midY),
                strokeWidth = 1.dp.toPx()
            )

            fun dbToY(db: Float): Float {
                val norm = (db / maxRangeDb.coerceAtLeast(12f)).coerceIn(-1.1f, 1.1f)
                return (midY - norm * (usableH * 0.46f)).coerceIn(3.dp.toPx(), h - 3.dp.toPx())
            }

            fun buildSmoothPath(pointsDb: FloatArray): Path {
                val path = Path()
                if (pointsDb.isEmpty()) return path
                val n = pointsDb.size
                for (i in 0 until n) {
                    val x = (i.toFloat() / (n - 1).coerceAtLeast(1)) * w
                    val y = dbToY(pointsDb[i])
                    if (i == 0) {
                        path.moveTo(x, y)
                    } else {
                        val prevX = ((i - 1).toFloat() / (n - 1).coerceAtLeast(1)) * w
                        val prevY = dbToY(pointsDb[i - 1])
                        val cx = (prevX + x) * 0.5f
                        path.cubicTo(cx, prevY, cx, y, x, y)
                    }
                }
                return path
            }

            val leftPts = curveData.leftCurveDb
            val rightPts = curveData.rightCurveDb

            if (leftPts.isNotEmpty()) {
                if (curveData.isIdentical) {
                    // Poweramp thermal spectrum vertical gradient (Orange-Red top -> Yellow -> Lime -> Blue bottom)
                    val spectrumBrush = Brush.verticalGradient(
                        0.00f to PowerAmoledColors.GainHighOrange,
                        0.22f to PowerAmoledColors.GainMidYellow,
                        0.42f to PowerAmoledColors.GainLowLime,
                        0.54f to PowerAmoledColors.GainZeroBlue,
                        1.00f to PowerAmoledColors.GainCutBlue
                    )
                    val path = buildSmoothPath(leftPts)
                    drawPath(
                        path = path,
                        brush = spectrumBrush,
                        style = Stroke(
                            width = 5.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        ),
                        alpha = 0.24f
                    )
                    drawPath(
                        path = path,
                        brush = spectrumBrush,
                        style = Stroke(
                            width = 2.2.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                } else {
                    // Independent Dual L (Cyan) & R (Orange) curves rendered simultaneously!
                    val rightPath = buildSmoothPath(rightPts)
                    val leftPath = buildSmoothPath(leftPts)

                    // Right Channel Curve (Coral Orange)
                    drawPath(
                        path = rightPath,
                        color = PowerAmoledColors.RightOrange.copy(alpha = 0.25f),
                        style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                    drawPath(
                        path = rightPath,
                        color = PowerAmoledColors.RightOrange,
                        style = Stroke(width = 2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )

                    // Left Channel Curve (Electric Cyan)
                    drawPath(
                        path = leftPath,
                        color = PowerAmoledColors.LeftCyan.copy(alpha = 0.25f),
                        style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                    drawPath(
                        path = leftPath,
                        color = PowerAmoledColors.LeftCyan,
                        style = Stroke(width = 2.1.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }
        }

        // Top-right L/R dual curve legend when Left & Right differ
        if (!curveData.isIdentical) {
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "● L",
                    color = PowerAmoledColors.LeftCyan,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "● R",
                    color = PowerAmoledColors.RightOrange,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}
