package com.example.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.AccentBlue
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.LightDpadRingBottom
import com.example.ui.theme.LightDpadRingTop
import com.example.ui.theme.LocalThemeIsDark
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

@Composable
fun TouchpadDisc(
    diameter: Dp,
    onPointerMove: (dx: Float, dy: Float, down: Boolean) -> Unit,
    onPointerClick: () -> Unit,
    onPointerScroll: (dx: Float, dy: Float) -> Unit,
    onPointerDown: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isDark = LocalThemeIsDark.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    val scaleAnim = remember { Animatable(1f) }
    var touchPos by remember { mutableStateOf<Offset?>(null) }
    val glowAlpha = remember { Animatable(0f) }

    val surfaceColor = MaterialTheme.colorScheme.surface
    val outerRingBrush = remember(isDark, surfaceColor) {
        if (!isDark) {
            Brush.verticalGradient(listOf(LightDpadRingTop, LightDpadRingBottom))
        } else {
            SolidColor(surfaceColor)
        }
    }
    val borderBrush = remember(isDark) {
        if (isDark) {
            Brush.sweepGradient(
                listOf(
                    AccentBlue.copy(alpha = 0.5f),
                    DarkBorder,
                    AccentBlue.copy(alpha = 0.3f),
                    DarkBorder,
                    AccentBlue.copy(alpha = 0.5f)
                )
            )
        } else {
            SolidColor(Color.White.copy(alpha = 0.15f))
        }
    }

    Box(
        modifier = modifier
            .size(diameter)
            .shadow(
                elevation = if (!isDark) 10.dp else 0.dp,
                shape = CircleShape,
                ambientColor = Color.Black.copy(alpha = 0.25f),
                spotColor = Color.Black.copy(alpha = 0.35f)
            )
            .graphicsLayer {
                scaleX = scaleAnim.value
                scaleY = scaleAnim.value
            }
            .clip(CircleShape)
            .background(outerRingBrush)
            .border(
                width = 1.5.dp,
                brush = borderBrush,
                shape = CircleShape
            )
            .testTag("touchpad_disc")
            .semantics {
                role = Role.Button
                contentDescription = "LG Magic Remote circular touchpad. Drag to move pointer, tap to click, hold to long-click."
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startTime = down.uptimeMillis
                    var lastEventTime = down.uptimeMillis
                    var lastX = down.position.x
                    var lastY = down.position.y
                    var lastScrollX = down.position.x
                    var lastScrollY = down.position.y
                    var wasTwoFinger = false
                    var hadMultiTouch = false
                    var totalMovedPx = 0f
                    var isPointerHeld = false
                    var exitedCleanly = false

                    val tapSlopPx = maxOf(viewConfiguration.touchSlop, 12.dp.toPx())
                    val invDensity = 1f / density

                    touchPos = down.position
                    scope.launch {
                        launch { glowAlpha.animateTo(0.35f, tween(100)) }
                        launch { scaleAnim.animateTo(0.985f, spring(stiffness = 800f)) }
                    }

                    var holdJob: Job? = scope.launch {
                        delay(360L)
                        if (!hadMultiTouch && totalMovedPx < tapSlopPx) {
                            isPointerHeld = true
                            TactileHaptics.longPress(view)
                            onPointerDown(true)
                            launch { glowAlpha.animateTo(0.55f, tween(120)) }
                            launch { scaleAnim.animateTo(0.965f, spring(stiffness = 700f)) }
                        }
                    }

                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val currentPointers = event.changes.filter { it.pressed }
                            if (currentPointers.isEmpty()) break

                            if (currentPointers.size == 1) {
                                val change = currentPointers[0]
                                val curX = change.position.x
                                val curY = change.position.y
                                if (wasTwoFinger) {
                                    // Reset single-finger anchor seamlessly when second finger lifts
                                    wasTwoFinger = false
                                    lastX = curX
                                    lastY = curY
                                    lastEventTime = change.uptimeMillis
                                    touchPos = change.position
                                    change.consume()
                                    continue
                                }

                                val rawDxPx = curX - lastX
                                val rawDyPx = curY - lastY
                                val stepPx = hypot(rawDxPx, rawDyPx)
                                totalMovedPx += stepPx

                                if (!isPointerHeld && totalMovedPx >= tapSlopPx) {
                                    holdJob?.cancel()
                                    holdJob = null
                                }

                                if (stepPx > 0.1f) {
                                    val dtMs = (change.uptimeMillis - lastEventTime).coerceIn(1L, 50L)
                                    val dxDp = rawDxPx * invDensity
                                    val dyDp = rawDyPx * invDensity
                                    val stepDp = stepPx * invDensity
                                    val dpPerMs = stepDp / dtMs.toFloat()

                                    // Ballistic acceleration: slow micro-aiming (~2.4x/dp) -> fast flick (~6.2x/dp)
                                    val speedNorm = ((dpPerMs - 0.12f) / 1.08f).coerceIn(0f, 1f)
                                    val gain = 2.4f + 3.8f * speedNorm * (0.6f + 0.4f * speedNorm)
                                    onPointerMove(dxDp * gain, dyDp * gain, isPointerHeld)
                                    touchPos = change.position
                                }
                                lastX = curX
                                lastY = curY
                                lastEventTime = change.uptimeMillis
                                change.consume()
                            } else {
                                hadMultiTouch = true
                                holdJob?.cancel()
                                holdJob = null
                                if (isPointerHeld) {
                                    isPointerHeld = false
                                    onPointerDown(false)
                                }
                                val p1 = currentPointers[0].position
                                val p2 = currentPointers[1].position
                                val avgX = (p1.x + p2.x) * 0.5f
                                val avgY = (p1.y + p2.y) * 0.5f
                                if (!wasTwoFinger) {
                                    wasTwoFinger = true
                                    lastScrollX = avgX
                                    lastScrollY = avgY
                                } else {
                                    val dxDp = (avgX - lastScrollX) * invDensity
                                    val dyDp = (avgY - lastScrollY) * invDensity
                                    if (abs(dxDp) > 0.25f || abs(dyDp) > 0.25f) {
                                        onPointerScroll(dxDp * 1.4f, dyDp * 1.4f)
                                    }
                                    lastScrollX = avgX
                                    lastScrollY = avgY
                                }
                                lastEventTime = currentPointers[0].uptimeMillis
                                currentPointers.forEach { it.consume() }
                            }
                        }

                        exitedCleanly = true
                        holdJob?.cancel()
                        holdJob = null
                        if (isPointerHeld) {
                            isPointerHeld = false
                            onPointerDown(false)
                        } else {
                            val elapsed = android.os.SystemClock.uptimeMillis() - startTime
                            // Quick tap inside calibrated slop -> TAP TO CLICK
                            if (!hadMultiTouch && totalMovedPx < tapSlopPx && elapsed < 360L) {
                                TactileHaptics.dpadTick(view)
                                onPointerClick()
                            }
                        }
                    } finally {
                        holdJob?.cancel()
                        holdJob = null
                        if (!exitedCleanly && isPointerHeld) {
                            isPointerHeld = false
                            onPointerDown(false)
                        }
                        scope.launch {
                            launch { glowAlpha.animateTo(0f, tween(200)) }
                            launch {
                                scaleAnim.animateTo(
                                    1f,
                                    spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)
                                )
                            }
                        }
                        touchPos = null
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        // Visual finger tracking glow inside circular surface (Draw phase only - zero recompositions)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val pos = touchPos ?: return@Canvas
            val alpha = glowAlpha.value
            if (alpha <= 0f) return@Canvas
            val glowRadius = 48.dp.toPx()
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        AccentBlue.copy(alpha = alpha),
                        AccentBlue.copy(alpha = 0f)
                    ),
                    center = pos,
                    radius = glowRadius
                ),
                radius = glowRadius,
                center = pos
            )
        }

        // Center ambient pointer icon and label
        Column(
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(AccentBlue.copy(alpha = if (isDark) 0.12f else 0.18f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.NearMe,
                    contentDescription = null,
                    tint = AccentBlue.copy(alpha = if (isDark) 0.85f else 0.95f),
                    modifier = Modifier
                        .size(22.dp)
                        .graphicsLayer { rotationZ = -45f }
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "TOUCHPAD",
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp
                ),
                color = (if (isDark) Color.White else Color(0xFFEAEAEA)).copy(alpha = 0.55f)
            )
            Text(
                text = "Tap to click · Hold to long-click",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                color = (if (isDark) Color.White else Color(0xFFEAEAEA)).copy(alpha = 0.35f)
            )
        }
    }
}
