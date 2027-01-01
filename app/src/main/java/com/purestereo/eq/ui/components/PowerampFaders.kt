package com.purestereo.eq.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
 * Vertical capsule fader with ±1 dB clickable rail, double-tap 0 dB reset,
 * smooth spring glide animation on value changes (instant 1:1 tracking during finger drag),
 * customizable non-red track color, slider lock protection, and tappable dB precision readout.
 */
@Composable
fun PowerampVerticalFader(
    label: String,
    valueDb: Double,
    minDb: Double,
    maxDb: Double,
    trackColor: Color = PowerAmoledColors.GainLowLime,
    oppositeChannelDb: Double? = null,
    oppositeAccentColor: Color = PowerAmoledColors.RightOrange,
    accentOverride: Color? = null,
    locked: Boolean = false,
    isPreampContainer: Boolean = false,
    columnWidth: Dp = 46.dp,
    onValueChange: (Double) -> Unit,
    onResetZero: () -> Unit,
    onValueLabelClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentLocked by rememberUpdatedState(locked)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onResetZero)

    var isDragging by remember { mutableStateOf(false) }
    val animatedValState = animateFloatAsState(
        targetValue = valueDb.toFloat(),
        animationSpec = if (isDragging) snap() else spring(dampingRatio = 0.84f, stiffness = 440f),
        label = "vertical_fader_val"
    )
    val animatedOppState = oppositeChannelDb?.let { opp ->
        animateFloatAsState(
            targetValue = opp.toFloat(),
            animationSpec = spring(dampingRatio = 0.86f, stiffness = 440f),
            label = "vertical_fader_opp"
        )
    }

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
        val gestureModifier = if (locked) {
            Modifier
                .weight(1f)
                .fillMaxWidth()
        } else {
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(minDb, maxDb) {
                    var lastThumbTapMs = 0L
                    detectTapGestures(
                        onTap = { offset ->
                            if (currentLocked) return@detectTapGestures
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
                            isDragging = true
                            dragValue = currentVal
                        },
                        onDragEnd = {
                            isDragging = false
                        },
                        onDragCancel = {
                            isDragging = false
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (currentLocked) return@detectDragGestures
                            val thumbHalfPx = 27.dp.toPx()
                            val usableHeight = (size.height - thumbHalfPx * 2f).coerceAtLeast(1f)
                            val dbSpan = maxDb - minDb
                            val deltaDb = (-dragAmount.y / usableHeight) * dbSpan
                            dragValue = (dragValue + deltaDb).coerceIn(minDb, maxDb)
                            currentOnChange(dragValue)
                        }
                    )
                }
        }

        Box(modifier = gestureModifier) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val drawValDb = animatedValState.value.toDouble()
                val drawOppDb = animatedOppState?.value?.toDouble()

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
                val thumbCenterY = dbToY(drawValDb)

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

                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(centerX, topY),
                    end = Offset(centerX, bottomY),
                    strokeWidth = 2.2.dp.toPx(),
                    cap = StrokeCap.Round
                )

                val activeColor = accentOverride ?: trackColor

                drawLine(
                    color = activeColor.copy(alpha = if (locked) 0.16f else 0.28f),
                    start = Offset(centerX, bottomY),
                    end = Offset(centerX, thumbCenterY),
                    strokeWidth = 7.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = if (locked) activeColor.copy(alpha = 0.72f) else activeColor,
                    start = Offset(centerX, bottomY),
                    end = Offset(centerX, thumbCenterY),
                    strokeWidth = 2.8.dp.toPx(),
                    cap = StrokeCap.Round
                )

                if (drawOppDb != null && kotlin.math.abs(drawOppDb - drawValDb) >= 0.15) {
                    val oppY = dbToY(drawOppDb)
                    drawLine(
                        color = oppositeAccentColor.copy(alpha = 0.85f),
                        start = Offset(centerX - thumbW * 0.45f, oppY),
                        end = Offset(centerX + thumbW * 0.45f, oppY),
                        strokeWidth = 2.2.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                val thumbTopLeft = Offset(centerX - thumbW * 0.5f, thumbCenterY - thumbH * 0.5f)
                val corner = CornerRadius(thumbW * 0.5f, thumbW * 0.5f)
                drawRoundRect(
                    color = PowerAmoledColors.SurfaceThumb,
                    topLeft = thumbTopLeft,
                    size = Size(thumbW, thumbH),
                    cornerRadius = corner
                )
                drawRoundRect(
                    color = if (kotlin.math.abs(drawValDb) > 0.1) activeColor.copy(alpha = 0.68f) else PowerAmoledColors.BorderThumb,
                    topLeft = thumbTopLeft,
                    size = Size(thumbW, thumbH),
                    cornerRadius = corner,
                    style = Stroke(width = 1.3.dp.toPx())
                )

                val dashHalf = thumbW * 0.22f
                drawLine(
                    color = if (locked) PowerAmoledColors.TextSecondary else Color.White,
                    start = Offset(centerX - dashHalf, thumbCenterY),
                    end = Offset(centerX + dashHalf, thumbCenterY),
                    strokeWidth = 2.4.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        val labelMod = if (!locked && onValueLabelClick != null) {
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .clickable { onValueLabelClick() }
                .padding(horizontal = 3.dp, vertical = 1.dp)
        } else {
            Modifier.padding(horizontal = 3.dp, vertical = 1.dp)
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
            Text(
                text = formatDbOneDecimal(valueDb),
                color = if (kotlin.math.abs(valueDb) > 0.05) (accentOverride ?: trackColor) else PowerAmoledColors.TextSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Paired Left + Right side-by-side vertical faders per frequency band for Split L | R Mode.
 */
@Composable
fun SplitDualVerticalFader(
    label: String,
    leftDb: Double,
    rightDb: Double,
    minDb: Double,
    maxDb: Double,
    leftColor: Color = PowerAmoledColors.LeftCyan,
    rightColor: Color = PowerAmoledColors.RightOrange,
    locked: Boolean = false,
    onLeftChange: (Double) -> Unit,
    onRightChange: (Double) -> Unit,
    onResetBoth: () -> Unit,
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
                accentColor = leftColor,
                locked = locked,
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
                accentColor = rightColor,
                locked = locked,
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
                .clickable(enabled = !locked) { onResetBoth() }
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
    locked: Boolean,
    onValueChange: (Double) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentLocked by rememberUpdatedState(locked)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onReset)

    var isDragging by remember { mutableStateOf(false) }
    val animatedValState = animateFloatAsState(
        targetValue = valueDb.toFloat(),
        animationSpec = if (isDragging) snap() else spring(dampingRatio = 0.84f, stiffness = 440f),
        label = "mini_fader_val"
    )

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
        val railMod = if (locked) {
            Modifier
                .weight(1f)
                .fillMaxWidth()
        } else {
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(minDb, maxDb) {
                    var lastThumbTapMs = 0L
                    detectTapGestures(
                        onTap = { offset ->
                            if (currentLocked) return@detectTapGestures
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
                        onDragStart = {
                            isDragging = true
                            dragVal = currentVal
                        },
                        onDragEnd = { isDragging = false },
                        onDragCancel = { isDragging = false },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            if (currentLocked) return@detectDragGestures
                            val pad = 18.dp.toPx()
                            val usable = (size.height - pad * 2f).coerceAtLeast(1f)
                            val delta = (-dragAmount.y / usable) * (maxDb - minDb)
                            dragVal = (dragVal + delta).coerceIn(minDb, maxDb)
                            currentOnChange(dragVal)
                        }
                    )
                }
        }

        Box(modifier = railMod) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val drawValDb = animatedValState.value.toDouble()
                val cx = size.width * 0.5f
                val thumbW = 18.dp.toPx().coerceAtMost(size.width * 0.86f)
                val thumbH = 34.dp.toPx()
                val topY = thumbH * 0.5f + 2.dp.toPx()
                val botY = (size.height - thumbH * 0.5f - 2.dp.toPx()).coerceAtLeast(topY + 8f)
                val norm = ((drawValDb - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                val ty = botY - norm * (botY - topY)

                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(cx, topY),
                    end = Offset(cx, botY),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = accentColor.copy(alpha = if (locked) 0.16f else 0.25f),
                    start = Offset(cx, botY),
                    end = Offset(cx, ty),
                    strokeWidth = 5.dp.toPx(),
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = if (locked) accentColor.copy(alpha = 0.72f) else accentColor,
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
                    color = if (locked) PowerAmoledColors.TextSecondary else Color.White,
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
 * Horizontal Linear Precision Bar (zero circular rotary knobs) with silky spring glide animation
 * on programmatic / hardware volume button updates and instant 1:1 finger tracking while dragging.
 */
@Composable
fun LinearPrecisionBar(
    title: String,
    valueDb: Double,
    minDb: Double,
    maxDb: Double,
    accentColor: Color,
    locked: Boolean = false,
    unitSuffix: String = "dB",
    valueTextOverride: String? = null,
    valueColorOverride: Color? = null,
    enableDoubleTapReset: Boolean = true,
    enableTapStep: Boolean = false,
    tapStepAmount: Double = 1.0,
    onValueLabelClick: (() -> Unit)? = null,
    onValueChange: (Double) -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val currentVal by rememberUpdatedState(valueDb)
    val currentLocked by rememberUpdatedState(locked)
    val currentOnChange by rememberUpdatedState(onValueChange)
    val currentOnReset by rememberUpdatedState(onReset)

    var isDragging by remember { mutableStateOf(false) }
    val animatedValState = animateFloatAsState(
        targetValue = valueDb.toFloat(),
        animationSpec = if (isDragging) snap() else spring(dampingRatio = 0.82f, stiffness = 360f),
        label = "linear_bar_slide"
    )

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
            val displayText = valueTextOverride ?: "${if (valueDb > 0.04) "+" else ""}${formatDbOneDecimal(valueDb)} $unitSuffix"
            val displayColor = valueColorOverride
                ?: if (kotlin.math.abs(valueDb) > 0.05) accentColor else PowerAmoledColors.TextPrimary
            if (onValueLabelClick != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(PowerAmoledColors.SurfaceCard)
                        .border(
                            width = 1.dp,
                            color = if (!locked && kotlin.math.abs(valueDb) > 0.05) accentColor.copy(alpha = 0.45f)
                            else PowerAmoledColors.BorderSubtle.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(6.dp)
                        )
                        .clickable(enabled = !locked) { onValueLabelClick() }
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                ) {
                    Text(
                        text = displayText,
                        color = displayColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Text(
                    text = displayText,
                    color = displayColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        val barMod = if (locked) {
            Modifier
                .fillMaxWidth()
                .height(22.dp)
        } else {
            val baseMod = Modifier
                .fillMaxWidth()
                .height(22.dp)
            val tapMod = when {
                enableTapStep -> baseMod.pointerInput(minDb, maxDb, tapStepAmount, enableDoubleTapReset) {
                    var lastThumbTapMs = 0L
                    detectTapGestures(
                        onTap = { offset ->
                            if (currentLocked) return@detectTapGestures
                            val padX = 12.dp.toPx()
                            val leftX = padX
                            val rightX = (size.width - padX).coerceAtLeast(leftX + 10f)
                            val norm = ((currentVal - minDb) / (maxDb - minDb)).toFloat().coerceIn(0f, 1f)
                            val thumbX = leftX + norm * (rightX - leftX)
                            val resetZonePx = 14.dp.toPx()
                            val now = System.currentTimeMillis()
                            when {
                                kotlin.math.abs(offset.x - thumbX) <= resetZonePx -> {
                                    if (enableDoubleTapReset && now - lastThumbTapMs <= 320L) {
                                        lastThumbTapMs = 0L
                                        currentOnReset()
                                    } else {
                                        lastThumbTapMs = now
                                    }
                                }
                                offset.x > thumbX -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal + tapStepAmount) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                                else -> {
                                    lastThumbTapMs = 0L
                                    val next = (kotlin.math.round((currentVal - tapStepAmount) * 10.0) / 10.0)
                                        .coerceIn(minDb, maxDb)
                                    currentOnChange(next)
                                }
                            }
                        }
                    )
                }
                enableDoubleTapReset -> baseMod.pointerInput(minDb, maxDb) {
                    detectTapGestures(onDoubleTap = { if (!currentLocked) currentOnReset() })
                }
                else -> baseMod
            }
            tapMod.pointerInput(minDb, maxDb) {
                var dragVal = currentVal
                detectDragGestures(
                    onDragStart = {
                        isDragging = true
                        dragVal = currentVal
                    },
                    onDragEnd = { isDragging = false },
                    onDragCancel = { isDragging = false },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        if (currentLocked) return@detectDragGestures
                        val usableW = (size.width - 24.dp.toPx()).coerceAtLeast(1f)
                        val delta = (dragAmount.x / usableW) * (maxDb - minDb)
                        dragVal = (dragVal + delta).coerceIn(minDb, maxDb)
                        currentOnChange(dragVal)
                    }
                )
            }
        }

        Box(modifier = barMod) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val drawValDb = animatedValState.value.toDouble()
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
                val valX = dbToX(drawValDb)

                drawLine(
                    color = PowerAmoledColors.TrackInactive,
                    start = Offset(leftX, cy),
                    end = Offset(rightX, cy),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )

                val isBipolar = minDb < 0.0 && maxDb > 0.0
                val drawAccent = if (locked) accentColor.copy(alpha = 0.72f) else accentColor
                if (isBipolar) {
                    drawLine(
                        color = PowerAmoledColors.BorderThumb,
                        start = Offset(zeroX, cy - 5.dp.toPx()),
                        end = Offset(zeroX, cy + 5.dp.toPx()),
                        strokeWidth = 1.5.dp.toPx()
                    )
                    drawLine(
                        color = drawAccent,
                        start = Offset(zeroX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                } else if (valX > leftX + 0.5f) {
                    drawLine(
                        color = drawAccent,
                        start = Offset(leftX, cy),
                        end = Offset(valX, cy),
                        strokeWidth = 3.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }

                val tw = 22.dp.toPx()
                val th = 13.dp.toPx()
                val tl = Offset(valX - tw * 0.5f, cy - th * 0.5f)
                val cr = CornerRadius(th * 0.5f, th * 0.5f)
                drawRoundRect(PowerAmoledColors.SurfaceThumb, tl, Size(tw, th), cr)
                drawRoundRect(drawAccent, tl, Size(tw, th), cr, style = Stroke(1.3.dp.toPx()))
                drawLine(
                    color = if (locked) PowerAmoledColors.TextSecondary else Color.White,
                    start = Offset(valX, cy - 3.dp.toPx()),
                    end = Offset(valX, cy + 3.dp.toPx()),
                    strokeWidth = 1.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
    }
}

