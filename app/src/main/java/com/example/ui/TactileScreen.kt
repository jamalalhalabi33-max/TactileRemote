package com.example.ui

import android.app.Activity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.NearMe
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkText
import com.example.ui.theme.LightBorder
import com.example.ui.theme.LightButtonBase
import com.example.ui.theme.LightButtonIcon
import com.example.ui.theme.LightGradientBottom
import com.example.ui.theme.LightGradientMiddle
import com.example.ui.theme.LightGradientTop
import com.example.ui.theme.LightSurface
import com.example.ui.theme.LocalThemeIsDark
import com.example.ui.theme.StatusConnected
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Composable
fun TactileScreen(
    remoteManager: RemoteManager,
    discoveryManager: TvDiscoveryManager,
    isDarkTheme: Boolean = true,
    onToggleTheme: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isDark = LocalThemeIsDark.current
    val context = LocalContext.current
    val view = LocalView.current
    val currentDevice by remoteManager.currentDevice.collectAsState()
    val connectionState by remoteManager.connectionState.collectAsState()
    val keyboardSession by remoteManager.keyboardSession.collectAsState()
    var showDevicesSheet by remember { mutableStateOf(false) }
    var dismissedSessionId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(keyboardSession.isActive) {
        if (!keyboardSession.isActive) {
            dismissedSessionId = null
        }
    }

    val showKeyboardPopup = keyboardSession.isActive &&
        !showDevicesSheet &&
        dismissedSessionId != keyboardSession.sessionId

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

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = statusBarPadding + 28.dp,
                    bottom = 20.dp,
                    start = 20.dp,
                    end = 20.dp
                ),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top Header: Minimal Theme Switch (left), Status Pill (center), Mouse Toggle (right when LG connected)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        alpha = pillAlpha.value
                        translationY = pillY.value.dp.toPx()
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Top-left theme switch button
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
                        )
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
                    Icon(
                        imageVector = if (isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                        contentDescription = null,
                        tint = if (!isDark) LightButtonIcon else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Center: Status Pill
                StatusPill(
                    device = currentDevice,
                    connectionState = connectionState,
                    onClick = {
                        showDevicesSheet = true
                    }
                )

                // Top-right: Replaces manual keyboard button with Mouse Toggle when connected to LG webOS
                if (isLgConnected) {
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
                            )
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
                } else {
                    // Manual keyboard button eliminated; spacer maintains layout balance
                    Spacer(modifier = Modifier.size(42.dp))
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

        // Devices Sheet (reworked in-app overlay)
        DevicesSheet(
            visible = showDevicesSheet,
            discoveryManager = discoveryManager,
            remoteManager = remoteManager,
            onDismiss = {
                showDevicesSheet = false
            }
        )

        // Reopen pill if user dismissed popup while TV input field is still active
        AnimatedVisibility(
            visible = keyboardSession.isActive && !showKeyboardPopup && !showDevicesSheet,
            enter = fadeIn(tween(180)) + slideInVertically(initialOffsetY = { it / 2 }),
            exit = fadeOut(tween(140)) + slideOutVertically(targetOffsetY = { it / 2 }),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 14.dp)
        ) {
            Row(
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .shadow(
                        elevation = if (!isDark) 8.dp else 4.dp,
                        shape = CircleShape,
                        ambientColor = Color.Black.copy(alpha = 0.25f),
                        spotColor = Color.Black.copy(alpha = 0.35f)
                    )
                    .clip(CircleShape)
                    .background(if (isDark) DarkSurface else LightSurface)
                    .border(1.dp, if (isDark) DarkBorder else LightBorder, CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = ripple(bounded = true),
                        onClick = {
                            TactileHaptics.dpadTick(view)
                            dismissedSessionId = null
                        }
                    )
                    .padding(horizontal = 18.dp, vertical = 12.dp)
                    .testTag("reopen_keyboard_pill")
                    .semantics {
                        role = Role.Button
                        contentDescription = "Open TV keyboard"
                    },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(StatusConnected)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Icon(
                    imageVector = Icons.Rounded.Keyboard,
                    contentDescription = null,
                    tint = AccentBlue,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Type on TV",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isDark) DarkText else LightButtonIcon
                )
            }
        }

        // Fully automatic TV Keyboard Popup (opens when TV input focuses, syncs in real time)
        TvKeyboardInput(
            session = keyboardSession,
            visible = showKeyboardPopup,
            remoteManager = remoteManager,
            onDismiss = {
                dismissedSessionId = keyboardSession.sessionId
                keepFullScreen()
            },
            modifier = Modifier.fillMaxSize()
        )
    }
}
