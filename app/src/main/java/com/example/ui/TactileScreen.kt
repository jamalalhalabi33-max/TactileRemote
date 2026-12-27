package com.example.ui

import android.app.Activity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.discovery.TvDiscoveryManager
import com.example.model.ConnectionState
import com.example.model.TvBrand
import com.example.remote.RemoteManager
import com.example.ui.components.DevicesSheet
import com.example.ui.components.DpadDisc
import com.example.ui.components.StatusPill
import com.example.ui.components.TactileHaptics
import com.example.ui.components.TouchpadDisc
import com.example.ui.components.TvKeyboardInput
import com.example.ui.components.UpperBlock
import com.example.ui.theme.AccentBlue
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.LightButtonBase
import com.example.ui.theme.LightButtonIcon
import com.example.ui.theme.LightGradientBottom
import com.example.ui.theme.LightGradientMiddle
import com.example.ui.theme.LightGradientTop
import com.example.ui.theme.LocalThemeIsDark
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun TactileScreen(
    remoteManager: RemoteManager,
    discoveryManager: TvDiscoveryManager,
    modifier: Modifier = Modifier,
    isDarkTheme: Boolean = true,
    onToggleTheme: () -> Unit = {}
) {
    val isDark = LocalThemeIsDark.current
    val context = LocalContext.current
    val view = LocalView.current
    val currentDevice by remoteManager.currentDevice.collectAsState()
    val connectionState by remoteManager.connectionState.collectAsState()
    val keyboardSession by remoteManager.keyboardSession.collectAsState()
    var showDevicesSheet by remember { mutableStateOf(false) }
    var showKeyboardPopup by remember { mutableStateOf(false) }

    LaunchedEffect(showDevicesSheet) {
        if (showDevicesSheet) {
            showKeyboardPopup = false
        }
    }

    var prevSessionActive by remember { mutableStateOf(keyboardSession.isActive) }
    LaunchedEffect(keyboardSession.isActive) {
        if (prevSessionActive && !keyboardSession.isActive) {
            showKeyboardPopup = false
        }
        prevSessionActive = keyboardSession.isActive
    }

    // LG Magic Remote mouse/touchpad mode toggle
    var isMouseMode by remember { mutableStateOf(false) }

    val isLgConnected = currentDevice?.brand == TvBrand.LG_WEBOS && connectionState is ConnectionState.Connected

    // If device disconnects or switches away from LG webOS, reset mouse mode to D-pad
    LaunchedEffect(isLgConnected) {
        if (!isLgConnected) {
            isMouseMode = false
        }
    }

    fun keepFullScreen() {
        (context as? Activity)?.window?.let { window ->
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    var wasKeyboardShown by remember { mutableStateOf(false) }
    LaunchedEffect(showKeyboardPopup) {
        if (showKeyboardPopup) {
            wasKeyboardShown = true
        } else if (wasKeyboardShown) {
            wasKeyboardShown = false
            keepFullScreen()
        }
    }

    LaunchedEffect(Unit) {
        val saved = remoteManager.storage.savedDevicesFlow.first()
        if (saved.isEmpty() && remoteManager.currentDevice.value == null) {
            delay(400)
            showDevicesSheet = true
        }
    }

    // Launch cosmetic intro animations
    val pillAlpha = remember { Animatable(0f) }
    val pillY = remember { Animatable(12f) }
    val centerAlpha = remember { Animatable(0f) }
    val centerY = remember { Animatable(12f) }
    val lowerAlpha = remember { Animatable(0f) }
    val lowerY = remember { Animatable(12f) }

    LaunchedEffect(Unit) {
        launch {
            pillAlpha.animateTo(1f, tween(200))
        }
        launch {
            pillY.animateTo(0f, tween(200))
        }
        delay(30)
        launch {
            centerAlpha.animateTo(1f, tween(200))
        }
        launch {
            centerY.animateTo(0f, tween(200))
        }
        delay(30)
        launch {
            lowerAlpha.animateTo(1f, tween(200))
        }
        launch {
            lowerY.animateTo(0f, tween(200))
        }
    }

    val statusBarPadding = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val darkBackground = MaterialTheme.colorScheme.background
    val backgroundBrush = remember(isDark, darkBackground) {
        if (!isDark) {
            Brush.verticalGradient(
                listOf(LightGradientTop, LightGradientMiddle, LightGradientBottom)
            )
        } else {
            Brush.linearGradient(
                listOf(darkBackground, darkBackground)
            )
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundBrush)
            .testTag("tactile_root_screen")
    ) {
        val screenHeight = maxHeight
        val screenWidth = maxWidth

        val availableHeight = screenHeight - statusBarPadding - 24.dp
        val lowerBlockHeight = (availableHeight * 0.28f).coerceIn(150.dp, 230.dp)
        val dpadDiameter = (screenWidth - 32.dp).coerceAtMost(availableHeight * 0.54f).coerceAtLeast(240.dp)

        val showKeyboardButton = !showKeyboardPopup && !showDevicesSheet

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = statusBarPadding + 25.dp,
                    bottom = 20.dp,
                    start = 17.dp,
                    end = 17.dp
                ),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Header: Theme Switch (left), Status Pill (center), Mouse Toggle or Keyboard Button (right)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        alpha = pillAlpha.value
                        translationY = pillY.value.dp.toPx()
                    }
            ) {
                // Top-left theme switch button (48.dp touch target, 42.dp visual circle)
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = remember { ripple(bounded = true) },
                            onClick = onToggleTheme
                        )
                        .testTag("theme_toggle_button")
                        .semantics {
                            role = Role.Button
                            contentDescription = if (isDark) "Switch to light theme" else "Switch to dark theme"
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .shadow(
                                elevation = if (!isDark) 4.dp else 0.dp,
                                shape = CircleShape,
                                ambientColor = Color.Black.copy(alpha = 0.05f),
                                spotColor = Color.Black.copy(alpha = 0.08f)
                            )
                            .clip(CircleShape)
                            .background(if (!isDark) LightButtonBase else MaterialTheme.colorScheme.surface)
                            .then(
                                if (isDark) Modifier.border(1.dp, DarkBorder, CircleShape)
                                else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                            contentDescription = null,
                            tint = if (!isDark) LightButtonIcon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Center: Status Pill (always centered; padded cleanly away from corner circles)
                StatusPill(
                    device = currentDevice,
                    connectionState = connectionState,
                    onClick = {
                        showDevicesSheet = true
                    },
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 52.dp)
                )

                // Top-right slot: Mouse Toggle on LG webOS, or Keyboard Button on Android TV
                if (isLgConnected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = remember { ripple(bounded = true) },
                                onClick = {
                                    isMouseMode = !isMouseMode
                                    TactileHaptics.dpadTick(view)
                                }
                            )
                            .testTag("mouse_mode_toggle_button")
                            .semantics {
                                role = Role.Button
                                contentDescription = if (isMouseMode) "Switch to D-pad" else "Switch to Magic Remote mouse pointer"
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .shadow(
                                    elevation = if (!isDark) 4.dp else 0.dp,
                                    shape = CircleShape,
                                    ambientColor = Color.Black.copy(alpha = 0.05f),
                                    spotColor = Color.Black.copy(alpha = 0.08f)
                                )
                                .clip(CircleShape)
                                .background(
                                    if (isMouseMode) AccentBlue
                                    else if (!isDark) LightButtonBase
                                    else MaterialTheme.colorScheme.surface
                                )
                                .then(
                                    if (isDark && !isMouseMode) Modifier.border(1.dp, DarkBorder, CircleShape)
                                    else if (!isDark && !isMouseMode) Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
                                    else Modifier
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.NearMe,
                                contentDescription = null,
                                tint = if (isMouseMode) Color.White
                                else if (!isDark) LightButtonIcon
                                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                modifier = Modifier
                                    .size(20.dp)
                                    .graphicsLayer { rotationZ = -45f }
                            )
                        }
                    }
                } else {
                    Box(modifier = Modifier.align(Alignment.CenterEnd)) {
                        androidx.compose.animation.AnimatedVisibility(
                            visible = showKeyboardButton,
                            enter = fadeIn(tween(160)) + scaleIn(initialScale = 0.85f, animationSpec = tween(160)),
                            exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f, animationSpec = tween(120))
                        ) {
                            KeyboardCircleButton(
                                isDark = isDark,
                                onClick = {
                                    TactileHaptics.dpadTick(view)
                                    showKeyboardPopup = true
                                }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(0.10f))

            // Center Control: Transforms between D-pad Disc and Circular Touchpad in Mouse Mode
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        alpha = centerAlpha.value
                        translationY = centerY.value.dp.toPx()
                    },
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = isMouseMode && isLgConnected,
                    transitionSpec = {
                        fadeIn(tween(220, easing = FastOutSlowInEasing)) togetherWith
                                fadeOut(tween(180, easing = FastOutSlowInEasing))
                    },
                    label = "center_control_transition"
                ) { mouseActive ->
                    if (mouseActive) {
                        TouchpadDisc(
                            diameter = dpadDiameter,
                            onPointerMove = { dx, dy, down ->
                                remoteManager.sendPointerMove(dx, dy, down)
                            },
                            onPointerClick = {
                                remoteManager.sendPointerClick()
                            },
                            onPointerScroll = { dx, dy ->
                                remoteManager.sendPointerScroll(dx, dy)
                            },
                            onPointerDown = { down ->
                                remoteManager.sendPointerDown(down)
                            }
                        )
                    } else {
                        DpadDisc(
                            diameter = dpadDiameter,
                            onSendKey = { key -> remoteManager.sendKey(key) },
                            onSendKeyDown = { key -> remoteManager.sendKeyDown(key) },
                            onSendKeyUp = { key -> remoteManager.sendKeyUp(key) }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.weight(0.14f))

            // Back Key & Volume Pill in DOWN position
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(lowerBlockHeight)
                    .graphicsLayer {
                        alpha = lowerAlpha.value
                        translationY = lowerY.value.dp.toPx()
                    }
            ) {
                UpperBlock(
                    onSendKey = { key -> remoteManager.sendKey(key) },
                    modifier = Modifier.fillMaxSize()
                )
            }

            Spacer(modifier = Modifier.weight(0.08f))
        }

        // On LG webOS, place circular keyboard button cleanly below the top-right mouse button
        if (isLgConnected) {
            AnimatedVisibility(
                visible = showKeyboardButton,
                enter = fadeIn(tween(160)) + scaleIn(initialScale = 0.85f, animationSpec = tween(160)),
                exit = fadeOut(tween(120)) + scaleOut(targetScale = 0.85f, animationSpec = tween(120)),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(
                        top = statusBarPadding + 25.dp + 48.dp + 4.dp,
                        end = 17.dp
                    )
                    .graphicsLayer {
                        alpha = pillAlpha.value
                        translationY = pillY.value.dp.toPx()
                    }
            ) {
                KeyboardCircleButton(
                    isDark = isDark,
                    onClick = {
                        TactileHaptics.dpadTick(view)
                        showKeyboardPopup = true
                    }
                )
            }
        }

        // Devices Sheet (reworked in-app overlay)
        DevicesSheet(
            visible = showDevicesSheet,
            discoveryManager = discoveryManager,
            remoteManager = remoteManager,
            onDismiss = {
                showDevicesSheet = false
            }
        )

        // TV Keyboard Popup (Send mode for Android TV, live sync for LG webOS)
        TvKeyboardInput(
            session = keyboardSession,
            visible = showKeyboardPopup,
            remoteManager = remoteManager,
            isSendMode = currentDevice?.brand == TvBrand.ANDROID_TV,
            onDismiss = {
                showKeyboardPopup = false
                keepFullScreen()
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun KeyboardCircleButton(
    isDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = remember { ripple(bounded = true) },
                onClick = onClick
            )
            .testTag("reopen_keyboard_button")
            .semantics {
                role = Role.Button
                contentDescription = "Open TV keyboard"
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(42.dp)
                .shadow(
                    elevation = if (!isDark) 4.dp else 0.dp,
                    shape = CircleShape,
                    ambientColor = Color.Black.copy(alpha = 0.05f),
                    spotColor = Color.Black.copy(alpha = 0.08f)
                )
                .clip(CircleShape)
                .background(if (!isDark) LightButtonBase else MaterialTheme.colorScheme.surface)
                .then(
                    if (isDark) Modifier.border(1.dp, DarkBorder, CircleShape)
                    else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape)
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Keyboard,
                contentDescription = null,
                tint = if (!isDark) LightButtonIcon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
