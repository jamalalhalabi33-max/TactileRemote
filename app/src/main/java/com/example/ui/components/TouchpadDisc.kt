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
import kotlinx.coroutines.launch
import kotlin.math.hypot

@Composable
fun TouchpadDisc(
    diameter: Dp,
    onPointerMove: (dx: Float, dy: Float, down: Boolean) -> Unit,
    onPointerClick: () -> Unit,
    onPointerScroll: (dx: Float, dy: Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalThemeIsDark.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val scaleAnim = remember { Animatable(1f) }
    var touchPos by remember { mutableStateOf<Offset?>(null) }
    val glowAlpha = remember { Animatable(0f) }

    val outerRingBrush = if (!isDark) {
        Brush.verticalGradient(listOf(LightDpadRingTop, LightDpadRingBottom))
    } else {
        SolidColor(MaterialTheme.colorScheme.surface)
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
                brush = if (isDark) {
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
                },
                shape = CircleShape
            )
            .testTag("touchpad_disc")
            .semantics {
                role = Role.Button
                contentDescription = "LG Magic Remote circular touchpad. Drag to move pointer, tap to click."
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val startTime = System.currentTimeMillis()
                    var lastX = down.position.x
                    var lastY = down.position.y
                    var totalMoved = 0f

                    touchPos = down.position
                    scope.launch {
                        launch { glowAlpha.animateTo(0.35f, tween(100)) }
                        launch { scaleAnim.animateTo(0.985f, spring(stiffness = 800f)) }
                    }

                    // Pointer sensitivity multiplier (empirically calibrated for responsive 4K TV navigation)
                    val sensitivity = 1.35f
                    var accumulatedHaptic = 0f

                    while (true) {
                        val event = awaitPointerEvent()
                        val currentPointers = event.changes.filter { it.pressed }
                        if (currentPointers.isEmpty()) break

                        if (currentPointers.size == 1) {
                            val change = currentPointers[0]
                            val curX = change.position.x
                            val curY = change.position.y
                            val dx = (curX - lastX) * sensitivity
                            val dy = (curY - lastY) * sensitivity
                            val stepDist = hypot(curX - lastX, curY - lastY)
                            totalMoved += stepDist
                            accumulatedHaptic += stepDist

                            if (stepDist > 0.5f) {
                                onPointerMove(dx, dy, false)
                                touchPos = change.position

                                if (accumulatedHaptic >= 45f) {
                                    TactileHaptics.volumeTick(view)
                                    accumulatedHaptic = 0f
                                }
                            }
                            lastX = curX
                            lastY = curY
                            change.consume()
                        } else if (currentPointers.size >= 2) {
                            // Two-finger vertical scroll
                            val change1 = currentPointers[0]
                            val dy = (change1.position.y - lastY) * sensitivity
                            if (kotlin.math.abs(dy) > 1f) {
                                onPointerScroll(0f, dy * 0.5f)
                            }
                            lastY = change1.position.y
                            currentPointers.forEach { it.consume() }
                        }
                    }

                    val elapsed = System.currentTimeMillis() - startTime
                    // If finger barely moved and released quickly -> TAP TO CLICK
                    if (totalMoved < 15f && elapsed < 280) {
                        TactileHaptics.okClick(view)
                        onPointerClick()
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
            },
        contentAlignment = Alignment.Center
    ) {
        // Visual finger tracking glow inside circular surface
        val pos = touchPos
        if (pos != null && glowAlpha.value > 0f) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            AccentBlue.copy(alpha = glowAlpha.value),
                            AccentBlue.copy(alpha = 0f)
                        ),
                        center = pos,
                        radius = 48.dp.toPx()
                    ),
                    radius = 48.dp.toPx(),
                    center = pos
                )
            }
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
                text = "Tap to click",
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                color = (if (isDark) Color.White else Color(0xFFEAEAEA)).copy(alpha = 0.35f)
            )
        }
    }
}
