package com.example.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.discovery.TvDiscoveryManager
import com.example.model.ConnectionState
import com.example.model.TvBrand
import com.example.model.TvDevice
import com.example.remote.RemoteManager
import com.example.ui.theme.AccentBlue
import com.example.ui.theme.DarkBackground
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkText
import com.example.ui.theme.LightButtonBase
import com.example.ui.theme.LightButtonIcon
import com.example.ui.theme.LightSurface
import com.example.ui.theme.LocalThemeIsDark
import com.example.ui.theme.StatusConnected
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val NON_ALNUM_REGEX = Regex("[^a-z0-9]")
private val SHEET_CORNER_SHAPE = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp)
private val ROW_CORNER_SHAPE = RoundedCornerShape(18.dp)
private val ICON_CORNER_SHAPE = RoundedCornerShape(12.dp)
private val SKELETON_BAR_SHAPE = RoundedCornerShape(4.dp)

@Composable
fun DevicesSheet(
    visible: Boolean,
    discoveryManager: TvDiscoveryManager,
    remoteManager: RemoteManager,
    onDismiss: () -> Unit
) {
    if (visible) {
        BackHandler {
            onDismiss()
        }
    }

    val isDark = LocalThemeIsDark.current
    val scope = rememberCoroutineScope()

    val savedDevices by remoteManager.storage.savedDevicesFlow.collectAsState(initial = emptyList())
    val lastUsedId by remoteManager.storage.lastUsedDeviceIdFlow.collectAsState(initial = null)
    val currentDevice by remoteManager.currentDevice.collectAsState()
    val connectionState by remoteManager.connectionState.collectAsState()
    val discoveredDevices by discoveryManager.discoveredDevices.collectAsState()

    var isScanning by remember { mutableStateOf(true) }
    var scanTimeExpired by remember { mutableStateOf(false) }
    var showManualIpInput by remember { mutableStateOf(false) }
    var manualIpText by remember { mutableStateOf("") }
    var manualIpProbing by remember { mutableStateOf(false) }
    var manualIpError by remember { mutableStateOf<String?>(null) }
    var deviceToRename by remember { mutableStateOf<TvDevice?>(null) }
    var renameText by remember { mutableStateOf("") }

    var userSelectedDeviceId by remember { mutableStateOf<String?>(null) }
    val sheetProgress = remember { Animatable(0f) }

    LaunchedEffect(visible) {
        if (visible) {
            isScanning = true
            scanTimeExpired = false
            // Complete 1 composition/layout frame offscreen (progress == 0f) so the opening spring never skips Frame 0
            withFrameNanos { }
            val animJob = launch {
                sheetProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = 460f,
                        visibilityThreshold = 0.001f
                    )
                )
            }
            // Start network discovery right as the slide finishes so discovery updates don't contend with slide frames
            delay(220)
            discoveryManager.startScanning(scope)
            animJob.join()
            delay(7800)
            scanTimeExpired = true
            isScanning = false
        } else {
            discoveryManager.stopScanning()
            if (sheetProgress.value > 0f) {
                sheetProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing)
                )
            }
        }
    }

    LaunchedEffect(connectionState, userSelectedDeviceId) {
        if (userSelectedDeviceId != null && connectionState is ConnectionState.Connected) {
            delay(900)
            onDismiss()
            userSelectedDeviceId = null
        }
    }

    val allDevices = remember(savedDevices, discoveredDevices, lastUsedId) {
        val result = mutableListOf<TvDevice>()
        val cleanSaved = savedDevices.filter { !it.ip.startsWith("fe80", ignoreCase = true) }
        val cleanDiscovered = discoveredDevices.filter { !it.ip.startsWith("fe80", ignoreCase = true) }

        val lastDevice = cleanSaved.firstOrNull { it.id == lastUsedId }
            ?: cleanDiscovered.firstOrNull { it.id == lastUsedId }
        if (lastDevice != null) {
            result.add(lastDevice)
        }

        fun norm(name: String) = name.lowercase()
            .replace("_androidtvremote2", "")
            .replace("._tcp", "")
            .replace(".local", "")
            .replace(NON_ALNUM_REGEX, "")
            .trim()

        for (candidate in cleanSaved + cleanDiscovered) {
            val isIpv4 = !candidate.ip.contains(":")
            val candNorm = norm(candidate.name)

            val existingByUuidOrIpIndex = result.indexOfFirst { existing ->
                (!existing.uuid.isNullOrBlank() && !candidate.uuid.isNullOrBlank() &&
                        existing.uuid.equals(candidate.uuid, ignoreCase = true)) ||
                    existing.ip.equals(candidate.ip, ignoreCase = true)
            }
            if (existingByUuidOrIpIndex != -1) {
                val existing = result[existingByUuidOrIpIndex]
                val mergedName = when {
                    existing.customName != null -> existing.customName
                    candidate.customName != null -> candidate.customName
                    (existing.name == "Android TV" || existing.name == "LG webOS TV") &&
                        candidate.name != "Android TV" && candidate.name != "LG webOS TV" -> candidate.name
                    else -> existing.name
                }
                result[existingByUuidOrIpIndex] = existing.copy(
                    ip = if (isIpv4) candidate.ip else existing.ip,
                    name = mergedName,
                    clientKey = existing.clientKey ?: candidate.clientKey,
                    customName = existing.customName ?: candidate.customName,
                    uuid = existing.uuid ?: candidate.uuid,
                    port = if (existing.port == 3000 || existing.port == 3001) existing.port else candidate.port
                )
                continue
            }

            val existingByNameIndex = result.indexOfFirst { existing ->
                if (existing.brand != candidate.brand) return@indexOfFirst false
                val existNorm = norm(existing.name)
                if (existNorm.isEmpty() || candNorm.isEmpty()) return@indexOfFirst false
                existNorm == candNorm ||
                        (existNorm !in setOf("androidtv", "googletv", "chromecast", "lgwebostv", "lgtv", "lgsmarttv") &&
                                (existNorm.contains(candNorm) || candNorm.contains(existNorm)))
            }

            if (existingByNameIndex != -1) {
                val existing = result[existingByNameIndex]
                val existingIsIpv4 = !existing.ip.contains(":")
                if (!existingIsIpv4 && isIpv4) {
                    result[existingByNameIndex] = candidate.copy(
                        clientKey = existing.clientKey ?: candidate.clientKey,
                        customName = existing.customName ?: candidate.customName,
                        uuid = existing.uuid ?: candidate.uuid,
                        port = if (existing.port == 3000 || existing.port == 3001) existing.port else candidate.port
                    )
                }
            } else {
                result.add(candidate)
            }
        }
        result
    }

    val savedIds = remember(savedDevices) {
        savedDevices.mapTo(HashSet(savedDevices.size)) { it.id }
    }
    val isSheetMounted by remember {
        derivedStateOf { sheetProgress.value > 0.001f }
    }

    if (visible || isSheetMounted) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter
        ) {
            // 1. Dedicated GPU-alpha backdrop scrim (zero full-screen offscreen layer on the sheet)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = 0.65f * sheetProgress.value }
                    .background(Color.Black)
                    .clickable(
                        enabled = visible,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss
                    )
            )

            // 2. Opaque GPU-translated sheet card (zero recomposition/layout work per frame)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.80f)
                    .graphicsLayer {
                        translationY = (1f - sheetProgress.value) * size.height
                    }
                    .clip(SHEET_CORNER_SHAPE)
                    .background(if (isDark) DarkSurface else LightSurface)
                    .then(
                        if (isDark) Modifier.border(1.dp, DarkBorder, SHEET_CORNER_SHAPE)
                        else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), SHEET_CORNER_SHAPE)
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp, vertical = 12.dp)
                        .testTag("devices_sheet")
                ) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(bottom = 12.dp)
                            .size(width = 40.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.25f))
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Devices",
                            style = MaterialTheme.typography.headlineLarge.copy(fontSize = 24.sp),
                            color = if (isDark) DarkText else LightButtonIcon
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isScanning) {
                                ScanningPulseIndicator()
                                Spacer(modifier = Modifier.width(8.dp))
                            }
                            TextButton(
                                onClick = {
                                    isScanning = true
                                    scanTimeExpired = false
                                    discoveryManager.startScanning(scope, clearPrevious = true)
                                    scope.launch {
                                        delay(8000)
                                        scanTimeExpired = true
                                        isScanning = false
                                    }
                                },
                                modifier = Modifier.testTag("rescan_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Scan again",
                                    tint = AccentBlue,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (isScanning) "Scanning..." else "Scan",
                                    color = AccentBlue,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            Spacer(modifier = Modifier.width(6.dp))
                            IconButton(
                                onClick = onDismiss,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(CircleShape)
                                        .background(Color.White.copy(alpha = 0.08f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Close",
                                        tint = if (isDark) DarkText.copy(alpha = 0.8f) else LightButtonIcon.copy(alpha = 0.8f),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    if (allDevices.isEmpty() && isScanning) {
                        val skeletonTransition = rememberInfiniteTransition(label = "skeleton")
                        val skeletonAlpha by skeletonTransition.animateFloat(
                            initialValue = 0.2f,
                            targetValue = 0.5f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(800, easing = FastOutSlowInEasing),
                                repeatMode = RepeatMode.Reverse
                            ),
                            label = "skeletonAlpha"
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            repeat(3) {
                                SkeletonRow(
                                    isDark = isDark,
                                    alphaProvider = { skeletonAlpha }
                                )
                            }
                        }
                    } else if (allDevices.isEmpty() && scanTimeExpired) {
                        EmptyDevicesState(
                            onRescan = {
                                isScanning = true
                                scanTimeExpired = false
                                discoveryManager.startScanning(scope, clearPrevious = true)
                                scope.launch {
                                    delay(8000)
                                    scanTimeExpired = true
                                    isScanning = false
                                }
                            },
                            onEnterIp = { showManualIpInput = true }
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(
                                items = allDevices,
                                key = { it.id },
                                contentType = { "device_row" }
                            ) { device ->
                                val isSelected = currentDevice?.id == device.id
                                val isSaved = device.id in savedIds
                                DeviceRow(
                                    device = device,
                                    isPinned = device.id == lastUsedId,
                                    isSaved = isSaved,
                                    isSelected = isSelected,
                                    connectionState = if (isSelected) connectionState else ConnectionState.Disconnected,
                                    onSelect = {
                                        userSelectedDeviceId = device.id
                                        remoteManager.selectDevice(device)
                                    },
                                    onForget = {
                                        scope.launch {
                                            remoteManager.forgetDevice(device)
                                        }
                                    },
                                    onRename = {
                                        deviceToRename = device
                                        renameText = device.name
                                    },
                                    onSubmitPairing = { code -> remoteManager.submitPairingCode(code) },
                                    onTriggerPairing = { remoteManager.triggerPairing() }
                                )
                            }
                            item(key = "manual_ip_toggle", contentType = "manual_ip_toggle") {
                                Spacer(modifier = Modifier.height(8.dp))
                                TextButton(
                                    onClick = { showManualIpInput = !showManualIpInput },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("toggle_manual_ip")
                                ) {
                                    Text(
                                        text = if (showManualIpInput) "Hide manual IP" else "Enter IP manually",
                                        color = AccentBlue,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = showManualIpInput) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp, bottom = 12.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (isDark) DarkBackground else LightButtonBase)
                                .then(
                                    if (isDark) Modifier.border(1.dp, DarkBorder, RoundedCornerShape(16.dp))
                                    else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), RoundedCornerShape(16.dp))
                                )
                                .padding(16.dp)
                        ) {
                            Text(
                                text = "Connect by IP Address",
                                style = MaterialTheme.typography.titleMedium,
                                color = if (isDark) DarkText else LightButtonIcon
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Enter TV IP (e.g., 192.168.1.50). Tactile auto-detects LG or Android TV.",
                                style = MaterialTheme.typography.bodySmall,
                                color = (if (isDark) DarkText else LightButtonIcon).copy(alpha = 0.65f)
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = manualIpText,
                                onValueChange = { manualIpText = it; manualIpError = null },
                                placeholder = {
                                    Text(
                                        "192.168.1.xxx",
                                        color = (if (isDark) DarkText else LightButtonIcon).copy(alpha = 0.4f)
                                    )
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = AccentBlue,
                                    unfocusedBorderColor = if (isDark) DarkBorder else Color.White.copy(alpha = 0.15f),
                                    focusedTextColor = if (isDark) DarkText else LightButtonIcon,
                                    unfocusedTextColor = if (isDark) DarkText else LightButtonIcon
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("manual_ip_input")
                            )
                            if (manualIpError != null) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = manualIpError ?: "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    if (manualIpText.isNotBlank()) {
                                        manualIpProbing = true
                                        manualIpError = null
                                        scope.launch {
                                            val probed = discoveryManager.probeManualIp(manualIpText)
                                            manualIpProbing = false
                                            if (probed != null) {
                                                userSelectedDeviceId = probed.id
                                                remoteManager.selectDevice(probed)
                                            } else {
                                                manualIpError = "No supported TV responded at $manualIpText on ports 6466/6467 (Android TV) or 3001/3000 (LG webOS)."
                                            }
                                        }
                                    }
                                },
                                enabled = !manualIpProbing && manualIpText.isNotBlank(),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("manual_ip_connect_button")
                            ) {
                                Text(
                                    text = if (manualIpProbing) "Probing ports..." else "Connect",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (deviceToRename != null) {
        val dev = deviceToRename!!
        AlertDialog(
            onDismissRequest = { deviceToRename = null },
            title = {
                Text(
                    text = "Rename TV",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (isDark) DarkText else LightButtonIcon
                )
            },
            text = {
                Column {
                    Text(
                        text = "Enter a name for this TV. It will remain saved permanently.",
                        style = MaterialTheme.typography.bodySmall,
                        color = (if (isDark) DarkText else LightButtonIcon).copy(alpha = 0.7f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = renameText,
                        onValueChange = { renameText = it },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = AccentBlue,
                            focusedTextColor = if (isDark) DarkText else LightButtonIcon,
                            unfocusedTextColor = if (isDark) DarkText else LightButtonIcon
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("rename_input_field")
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = renameText.trim()
                        if (trimmed.isNotEmpty()) {
                            scope.launch {
                                remoteManager.renameDevice(dev, trimmed)
                            }
                        }
                        deviceToRename = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.testTag("save_rename_button")
                ) {
                    Text("Save", color = Color.White)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { deviceToRename = null }
                ) {
                    Text("Cancel", color = if (isDark) DarkText.copy(alpha = 0.7f) else LightButtonIcon.copy(alpha = 0.7f))
                }
            },
            containerColor = if (isDark) DarkSurface else LightSurface,
            shape = RoundedCornerShape(20.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DeviceRow(
    device: TvDevice,
    isPinned: Boolean,
    isSaved: Boolean,
    isSelected: Boolean,
    connectionState: ConnectionState,
    onSelect: () -> Unit,
    onForget: () -> Unit,
    onRename: () -> Unit,
    onSubmitPairing: (String) -> Unit,
    onTriggerPairing: () -> Unit
) {
    val isDark = LocalThemeIsDark.current
    val isSuccess = isSelected && connectionState is ConnectionState.Connected
    val pairingState = if (isSelected && connectionState is ConnectionState.PairingRequired) connectionState else null
    val errorState = if (isSelected && connectionState is ConnectionState.Error) connectionState else null
    val isPairing = pairingState != null
    val isError = errorState != null

    val shakeOffset = remember { Animatable(0f) }
    LaunchedEffect(isError) {
        if (isError) {
            shakeOffset.animateTo(10f, tween(50))
            shakeOffset.animateTo(-10f, tween(50))
            shakeOffset.animateTo(10f, tween(50))
            shakeOffset.animateTo(0f, tween(50))
        }
    }

    val rowBg = if (isSelected) AccentBlue.copy(alpha = 0.12f)
    else if (isDark) DarkSurface.copy(alpha = 0.85f)
    else LightButtonBase
    val textColor = if (isDark) DarkText else LightButtonIcon

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .graphicsLayer { translationX = shakeOffset.value }
            .clip(ROW_CORNER_SHAPE)
            .background(rowBg)
            .then(
                if (isDark) Modifier.border(1.dp, DarkBorder, ROW_CORNER_SHAPE)
                else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), ROW_CORNER_SHAPE)
            )
            .combinedClickable(
                onClick = onSelect,
                onLongClick = onForget
            )
            .padding(14.dp)
            .testTag("device_row_${device.ip}")
            .semantics {
                role = Role.Button
                contentDescription = "${device.name}, ${if (isSelected) "Selected" else ""}. Long press to forget."
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(ICON_CORNER_SHAPE)
                    .background(
                        if (device.brand == TvBrand.LG_WEBOS) Color(0xFFA50034)
                        else AccentBlue
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (device.brand == TvBrand.LG_WEBOS) "LG" else "TV",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = textColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    IconButton(
                        onClick = onRename,
                        modifier = Modifier.testTag("rename_button_${device.ip}")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Rename ${device.name}",
                            tint = textColor.copy(alpha = 0.55f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    if (isPinned) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Last used",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = AccentBlue
                        )
                    } else if (isSaved) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Saved",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = textColor.copy(alpha = 0.55f)
                        )
                    } else {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Discovered",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                            color = Color(0xFF34C759)
                        )
                    }
                }
                Text(
                    text = if (device.brand == TvBrand.LG_WEBOS) "LG webOS" else "Google TV",
                    style = MaterialTheme.typography.bodySmall,
                    color = textColor.copy(alpha = 0.65f)
                )
            }

            if (isSuccess) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(StatusConnected),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Connected",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            } else if (isSelected && connectionState is ConnectionState.Connecting) {
                ScanningPulseIndicator()
            }
        }

        if (pairingState != null) {
            Spacer(modifier = Modifier.height(14.dp))
            if (pairingState.brand == TvBrand.LG_WEBOS) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AccentBlue.copy(alpha = 0.15f))
                        .padding(12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Accept prompt on your TV screen",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = AccentBlue
                    )
                }
            } else {
                AndroidTvCodeBoxes(onSubmit = onSubmitPairing)
            }
        }

        if (errorState != null) {
            val errorMsg = errorState.message
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = errorMsg,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                TextButton(
                    onClick = onTriggerPairing,
                    modifier = Modifier.testTag("pair_retry_button_${device.ip}")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = AccentBlue
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (device.brand == TvBrand.ANDROID_TV) "Pair TV" else "Reconnect",
                        style = MaterialTheme.typography.labelMedium,
                        color = AccentBlue
                    )
                }
            }
        }
    }
}

@Composable
private fun AndroidTvCodeBoxes(onSubmit: (String) -> Unit) {
    var codeText by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    var hasSubmitted by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
    }

    val isDark = LocalThemeIsDark.current
    val boxBg = if (isDark) DarkBackground else Color(0xFF1E1E22)
    val charColor = if (isDark) DarkText else LightButtonIcon

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Enter 6-character code on your TV screen",
            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
            color = charColor.copy(alpha = 0.8f)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null
                ) {
                    focusRequester.requestFocus()
                },
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            for (i in 0 until 6) {
                val char = codeText.getOrNull(i)?.toString() ?: ""
                val isFocused = codeText.length == i || (codeText.length == 6 && i == 5)
                Box(
                    modifier = Modifier
                        .size(width = 46.dp, height = 54.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(boxBg)
                        .border(
                            width = if (isFocused) 2.dp else 1.dp,
                            color = if (isFocused) AccentBlue else Color.White.copy(alpha = 0.15f),
                            shape = RoundedCornerShape(12.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = char,
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 22.sp, fontWeight = FontWeight.Bold),
                        color = charColor
                    )
                }
            }
        }
        BasicTextField(
            value = codeText,
            onValueChange = { newText ->
                val clean = newText.filter { it.isLetterOrDigit() }.take(6).uppercase()
                codeText = clean
                if (clean.length < 6) {
                    hasSubmitted = false
                }
                if (clean.length == 6 && !hasSubmitted) {
                    hasSubmitted = true
                    onSubmit(clean)
                }
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Characters,
                imeAction = ImeAction.Done
            ),
            keyboardActions = KeyboardActions(onDone = {
                if (codeText.length == 6 && !hasSubmitted) {
                    hasSubmitted = true
                    onSubmit(codeText)
                }
            }),
            modifier = Modifier
                .size(1.dp)
                .focusRequester(focusRequester)
                .testTag("atv_pin_hidden_input")
        )
    }
}

@Composable
private fun EmptyDevicesState(
    onRescan: () -> Unit,
    onEnterIp: () -> Unit
) {
    val isDark = LocalThemeIsDark.current
    val textColor = if (isDark) DarkText else LightButtonIcon

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Rounded.Tv,
            contentDescription = null,
            tint = textColor.copy(alpha = 0.4f),
            modifier = Modifier.size(48.dp)
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "No TVs found",
            style = MaterialTheme.typography.titleMedium,
            color = textColor
        )
        Spacer(modifier = Modifier.height(8.dp))
        Column(
            modifier = Modifier.fillMaxWidth(0.9f),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CheckItem(text = "Both devices are on the same Wi-Fi", textColor = textColor)
            CheckItem(text = "TV is powered on", textColor = textColor)
            CheckItem(text = "LG TV: Enable 'LG Connect Apps' in settings", textColor = textColor)
        }
        Spacer(modifier = Modifier.height(18.dp))
        Button(
            onClick = onRescan,
            colors = ButtonDefaults.buttonColors(containerColor = AccentBlue),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("Scan again", color = Color.White)
        }
        Spacer(modifier = Modifier.height(8.dp))
        TextButton(onClick = onEnterIp) {
            Text("Enter IP", color = AccentBlue)
        }
    }
}

@Composable
private fun CheckItem(text: String, textColor: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(AccentBlue)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = textColor.copy(alpha = 0.7f)
        )
    }
}

@Composable
private fun SkeletonRow(
    isDark: Boolean,
    alphaProvider: () -> Float
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp)
            .clip(ROW_CORNER_SHAPE)
            .background(
                if (isDark) DarkSurface else LightButtonBase
            )
            .then(
                if (isDark) Modifier.border(1.dp, DarkBorder, ROW_CORNER_SHAPE)
                else Modifier.border(1.dp, Color.White.copy(alpha = 0.12f), ROW_CORNER_SHAPE)
            )
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .graphicsLayer { alpha = alphaProvider() }
                .clip(ICON_CORNER_SHAPE)
                .background(Color.Gray)
        )
        Spacer(modifier = Modifier.width(14.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .size(width = 140.dp, height = 14.dp)
                    .graphicsLayer { alpha = alphaProvider() }
                    .clip(SKELETON_BAR_SHAPE)
                    .background(Color.Gray)
            )
            Box(
                modifier = Modifier
                    .size(width = 80.dp, height = 10.dp)
                    .graphicsLayer { alpha = alphaProvider() }
                    .clip(SKELETON_BAR_SHAPE)
                    .background(Color.Gray)
            )
        }
    }
}

@Composable
private fun ScanningPulseIndicator() {
    val transition = rememberInfiniteTransition(label = "pulseRing")
    val scale by transition.animateFloat(
        initialValue = 0.8f,
        targetValue = 1.3f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ringScale"
    )
    val alpha by transition.animateFloat(
        initialValue = 0.8f,
        targetValue = 0.2f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "ringAlpha"
    )
    Box(
        modifier = Modifier
            .size(16.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
            .border(2.dp, AccentBlue, CircleShape)
    )
}
