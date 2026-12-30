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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.purestereo.eq.model.formatDbOneDecimal
import com.purestereo.eq.ui.theme.PowerAmoledColors

/**
 * Poweramp-style vertical capsule fader with glowing gain-mapped spectrum track,
 * tick marks, double-tap 0 dB reset, and optional opposite-channel ghost marker.
 */
@Composable
fun PowerampVerticalFader(
    label: String,
    subBadge: String? = null,
    valueDb: Double,
    minDb: Double,
    maxDb: Double,
    oppositeChannelDb: Double? = null,
    oppositeAccentColor: Color = PowerAmoledColors.RightOrange,
    accentOverride: Color? = null,
    isPreampContainer: Boolean = false,
    columnWidth: Dp = 46.dp,
    onValueChange: (Double) -> Unit,
    onResetZero: () -> Unit,
    onLabelClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onResetZero)

    val containerModifier = if (isPreampContainer) {
        modifier
            .width(columnWidth)
            .fillMaxHeight()
            .clip(RoundedCornerShape(20.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .padding(vertical = 6.dp)
    } else {
        modifier
            .width(columnWidth)
            .fillMaxHeight()
            .padding(vertical = 6.dp)
    }

    Column(
        modifier = containerModifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(minDb, maxDb) {
                    var lastThumbTapMs = 0L
                    detectTapGestures(
                        onTap = { offset ->
                            val thumbH = 52.dp.toPx()
                            val topY = thumbH * 0.5f + 4.dp.toPx()
                            val bottomY = (size.height - thumbH * 0.5f - 4.dp.toPx()).coerceAtLeast(topY + 10f)
                            val norm = ((currentVal - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                            val thumbCenterY = bottomY - norm * (bottomY - topY)
                            val resetZonePx = 14.dp.toPx()

                            val now = System.currentTimeMillis()
                            when {
                                kotlin.math.abs(offset.y - thumbCenterY) <= resetZonePx -> {
                                    if (now - lastThumbTapMs <= 320L) {
                                        lastThumbTapMs = 0L
                                        currentOnReset()
                                    } else {
                                        lastThumbTapMs = now
                                    }
                                }
                                offset.y < thumbCenterY -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal + 1.0) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                                else -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal - 1.0) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                            }
                        }
                    )
                }
                .pointerInput(minDb, maxDb) {
                    var dragValue = currentVal
                    detectDragGestures(
                        onDragStart = {
                            dragValue = currentVal
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val thumbHalfPx = 27.dp.toPx()
                            val usableHeight = (size.height - thumbHalfPx * 2f).coerceAtLeast(1f)
                            val dbSpan = maxDb - minDb
                            val deltaDb = (-dragAmount.y / usableHeight) * dbSpan
                            dragValue = (dragValue + deltaDb).coerceIn(minDb, maxDb)
                            currentOnChange(dragValue)
                        }
                    )
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val centerX = size.width * 0.5f
                val thumbW = 28.dp.toPx().coerceAtMost(size.width * 0.78f)
                val thumbH = 52.dp.toPx()
                val topY = thumbH * 0.5f + 4.dp.toPx()
                val bottomY = (size.height - thumbH * 0.5f - 4.dp.toPx()).coerceAtLeast(topY + 10f)
                val trackSpan = bottomY - topY

                fun dbToY(db: Double): Float {
                    val norm = ((db - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                    return bottomY - norm * trackSpan
                }

                val zeroY = dbToY(0.0)
                val thumbCenterY = dbToY(valueDb)

                // Subtle horizontal reference ticks at max, 0 dB, and min (like Poweramp screenshot)
                val tickOffset = thumbW * 0.42f
                val tickLen = 3.dp.toPx()
                for (tickY in listOf(topY, zeroY, bottomY)) {
                    drawLine(
                        color = PowerAmoledColors.BorderSubtle,
                        start = Offset(centerX - tickOffset - tickLen, tickY),
                        end = Offset(centerX - tickOffset, tickY),
                        strokeWidth = 1.2.dp.toPx()
                    )
                    drawLine(
                        color = PowerAmoledColors.BorderSubtle,
                        start = Offset(centerX + tickOffset, tickY),
                        end = Offset(centerX + tickOffset + tickLen, tickY),
                        strokeWidth = 1.2.dp.toPx()
                    )
                }

                // Inactive full vertical rail
                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(centerX, topY),
                    end = Offset(centerX, bottomY),
                    strokeWidth = 2.2.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // Glowing active bar from bottom rail up to thumb center (exact Poweramp look!)
                val activeColor = accentOverride
                    ?: PowerAmoledColors.colorForGainDb(valueDb.toFloat(), maxDb.toFloat().coerceAtLeast(12f))

                // Soft neon halo
                drawLine(
                    color = activeColor.copy(alpha = 0.28f),
                    start = Offset(centerX, bottomY),
                    end = Offset(centerX, thumbCenterY),
                    strokeWidth = 7.dp.toPx(),
                    cap = StrokeCap.Round
                )
                // Crisp glowing core
                drawLine(
                    color = activeColor,
                    start = Offset(centerX, bottomY),
                    end = Offset(centerX, thumbCenterY),
                    strokeWidth = 2.8.dp.toPx(),
                    cap = StrokeCap.Round
                )

                // Ghost marker for opposite channel when L != R
                if (oppositeChannelDb != null && kotlin.math.abs(oppositeChannelDb - valueDb) >= 0.15) {
                    val oppY = dbToY(oppositeChannelDb)
                    drawLine(
                        color = oppositeAccentColor.copy(alpha = 0.85f),
                        start = Offset(centerX - thumbW * 0.45f, oppY),
                        end = Offset(centerX + thumbW * 0.45f, oppY),
                        strokeWidth = 2.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                // Poweramp Stadium Vertical Capsule Thumb
                val thumbTopLeft = Offset(centerX - thumbW * 0.5f, thumbCenterY - thumbH * 0.5f)
                val corner = CornerRadius(thumbW * 0.5f, thumbW * 0.5f)
                drawRoundRect(
                    color = PowerAmoledColors.SurfaceThumb,
                    topLeft = thumbTopLeft,
                    size = Size(thumbW, thumbH),
                    cornerRadius = corner
                )
                drawRoundRect(
                    color = if (kotlin.math.abs(valueDb) > 0.1) activeColor.copy(alpha = 0.65f) else PowerAmoledColors.BorderThumb,
                    topLeft = thumbTopLeft,
                    size = Size(thumbW, thumbH),
                    cornerRadius = corner,
                    style = Stroke(width = 1.3.dp.toPx())
                )

                // Crisp horizontal white center dash inside capsule thumb
                val dashHalf = thumbW * 0.22f
                drawLine(
                    color = Color.White,
                    start = Offset(centerX - dashHalf, thumbCenterY),
                    end = Offset(centerX + dashHalf, thumbCenterY),
                    strokeWidth = 2.4.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        val labelMod = if (onLabelClick != null) {
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onLabelClick() }
                .padding(horizontal = 3.dp, vertical = 1.dp)
        } else {
            Modifier
        }

        Column(
            modifier = labelMod,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                color = PowerAmoledColors.TextPrimary,
                fontSize = if (isPreampContainer) 11.sp else 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                textAlign = TextAlign.Center
            )
            if (subBadge != null) {
                Text(
                    text = subBadge,
                    color = PowerAmoledColors.LeftCyan,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
            Text(
                text = formatDbOneDecimal(valueDb),
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Paired Left (Cyan) + Right (Orange) side-by-side vertical faders per frequency band
 * for Split Dual-Channel Mode.
 */
@Composable
fun SplitDualVerticalFader(
    label: String,
    leftDb: Double,
    rightDb: Double,
    minDb: Double,
    maxDb: Double,
    onLeftChange: (Double) -> Unit,
    onRightChange: (Double) -> Unit,
    onResetBoth: () -> Unit,
    onLabelClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .width(66.dp)
            .fillMaxHeight()
            .padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            MiniChannelRail(
                channelTag = "L",
                valueDb = leftDb,
                minDb = minDb,
                maxDb = maxDb,
                accentColor = PowerAmoledColors.LeftCyan,
                onValueChange = onLeftChange,
                onReset = { onLeftChange(0.0) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
            MiniChannelRail(
                channelTag = "R",
                valueDb = rightDb,
                minDb = minDb,
                maxDb = maxDb,
                accentColor = PowerAmoledColors.RightOrange,
                onValueChange = onRightChange,
                onReset = { onRightChange(0.0) },
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onLabelClick?.invoke() ?: onResetBoth() }
                .padding(horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                color = PowerAmoledColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1
            )
            Text(
                text = "${formatDbOneDecimal(leftDb)}|${formatDbOneDecimal(rightDb)}",
                color = PowerAmoledColors.TextSecondary,
                fontSize = 9.sp,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun MiniChannelRail(
    channelTag: String,
    valueDb: Double,
    minDb: Double,
    maxDb: Double,
    accentColor: Color,
    onValueChange: (Double) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onReset)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = channelTag,
            color = accentColor,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(minDb, maxDb) {
                    var lastThumbTapMs = 0L
                    detectTapGestures(
                        onTap = { offset ->
                            val thumbH = 34.dp.toPx()
                            val topY = thumbH * 0.5f + 2.dp.toPx()
                            val botY = (size.height - thumbH * 0.5f - 2.dp.toPx()).coerceAtLeast(topY + 8f)
                            val norm = ((currentVal - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                            val ty = botY - norm * (botY - topY)
                            val resetZonePx = 10.dp.toPx()

                            val now = System.currentTimeMillis()
                            when {
                                kotlin.math.abs(offset.y - ty) <= resetZonePx -> {
                                    if (now - lastThumbTapMs <= 320L) {
                                        lastThumbTapMs = 0L
                                        currentOnReset()
                                    } else {
                                        lastThumbTapMs = now
                                    }
                                }
                                offset.y < ty -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal + 1.0) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                                else -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal - 1.0) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                            }
                        }
                    )
                }
                .pointerInput(minDb, maxDb) {
                    var dragVal = currentVal
                    detectDragGestures(
                        onDragStart = { dragVal = currentVal },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val pad = 18.dp.toPx()
                            val usable = (size.height - pad * 2f).coerceAtLeast(1f)
                            val delta = (-dragAmount.y / usable) * (maxDb - minDb)
                            dragVal = (dragVal + delta).coerceIn(minDb, maxDb)
                            currentOnChange(dragVal)
                        }
                    )
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cx = size.width * 0.5f
                val thumbW = 18.dp.toPx().coerceAtMost(size.width * 0.86f)
                val thumbH = 34.dp.toPx()
                val topY = thumbH * 0.5f + 2.dp.toPx()
                val botY = (size.height - thumbH * 0.5f - 2.dp.toPx()).coerceAtLeast(topY + 8f)
                val norm = ((valueDb - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                val ty = botY - norm * (botY - topY)

                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(cx, topY),
                    end = Offset(cx, botY),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = accentColor.copy(alpha = 0.25f),
                    start = Offset(cx, botY),
                    end = Offset(cx, ty),
                    strokeWidth = 5.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = accentColor,
                    start = Offset(cx, botY),
                    end = Offset(cx, ty),
                    strokeWidth = 2.4.dp.toPx(),
                    cap = StrokeCap.Round
                )
                val tl = Offset(cx - thumbW * 0.5f, ty - thumbH * 0.5f)
                val cr = CornerRadius(thumbW * 0.5f, thumbW * 0.5f)
                drawRoundRect(PowerAmoledColors.SurfaceThumb, tl, Size(thumbW, thumbH), cr)
                drawRoundRect(accentColor.copy(alpha = 0.8f), tl, Size(thumbW, thumbH), cr, style = Stroke(1.2.dp.toPx()))
                drawLine(
                    color = Color.White,
                    start = Offset(cx - thumbW * 0.22f, ty),
                    end = Offset(cx + thumbW * 0.22f, ty),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

/**
 * Clean Horizontal Linear Precision Bar (replaces rotary knobs for Bass Shelf, Treble Shelf, and L/R Trim).
 * Double-tap resets to 0.0 dB.
 */
@Composable
fun LinearPrecisionBar(
    title: String,
    valueDb: Double,
    minDb: Double,
    maxDb: Double,
    accentColor: Color,
    unitSuffix: String = "dB",
    onValueChange: (Double) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onReset)

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(PowerAmoledColors.SurfaceDark)
            .border(1.dp, PowerAmoledColors.BorderSubtle.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "${if (valueDb > 0.04) "+" else ""}${formatDbOneDecimal(valueDb)} $unitSuffix",
                color = if (kotlin.math.abs(valueDb) > 0.05) accentColor else PowerAmoledColors.TextPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(modifier = Modifier.height(5.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp)
                .pointerInput(minDb, maxDb) {
                    detectTapGestures(onDoubleTap = { currentOnReset() })
                }
                .pointerInput(minDb, maxDb) {
                    var dragVal = currentVal
                    detectDragGestures(
                        onDragStart = { dragVal = currentVal },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val usableW = (size.width - 24.dp.toPx()).coerceAtLeast(1f)
                            val delta = (dragAmount.x / usableW) * (maxDb - minDb)
                            dragVal = (dragVal + delta).coerceIn(minDb, maxDb)
                            currentOnChange(dragVal)
                        }
                    )
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cy = size.height * 0.5f
                val padX = 12.dp.toPx()
                val leftX = padX
                val rightX = (size.width - padX).coerceAtLeast(leftX + 10f)
                val span = rightX - leftX

                fun dbToX(db: Double): Float {
                    val norm = ((db - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                    return leftX + norm * span
                }

                val zeroX = dbToX(0.0)
                val valX = dbToX(valueDb)

                // Rail
                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(leftX, cy),
                    end = Offset(rightX, cy),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )

                val isBipolar = minDb < 0.0 && maxDb > 0.0
                if (isBipolar) {
                    // Center 0 dB tick only for bipolar sliders
                    drawLine(
                        color = PowerAmoledColors.BorderThumb,
                        start = Offset(zeroX, cy - 5.dp.toPx()),
                        end = Offset(zeroX, cy + 5.dp.toPx()),
                        strokeWidth = 1.5.dp.toPx()
                    )
                    drawLine(
                        color = accentColor,
                        start = Offset(zeroX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                } else if (valX > leftX + 0.5f) {
                    // Unipolar level fill from left edge to thumb (0 dB left for Bass/Treble, 0 dB full right for L/R Trim)
                    drawLine(
                        color = accentColor,
                        start = Offset(leftX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                // Horizontal capsule thumb (no circular knob!)
                val tw = 22.dp.toPx()
                val th = 13.dp.toPx()
                val tl = Offset(valX - tw * 0.5f, cy - th * 0.5f)
                val cr = CornerRadius(th * 0.5f, th * 0.5f)
                drawRoundRect(PowerAmoledColors.SurfaceThumb, tl, Size(tw, th), cr)
                drawRoundRect(accentColor, tl, Size(tw, th), cr, style = Stroke(1.3.dp.toPx()))
                drawLine(
                    color = Color.White,
                    start = Offset(valX, cy - 3.dp.toPx()),
                    end = Offset(valX, cy + 3.dp.toPx()),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}
