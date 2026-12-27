package com.example.tv

import android.util.Log
import com.example.model.ConnectionState
import com.example.model.Key
import com.example.model.KeyboardInputType
import com.example.model.KeyboardSession
import com.example.model.TvBrand
import com.example.model.TvDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class LgWebOsController(
    private val device: TvDevice,
    private val onClientKeyUpdated: (String) -> Unit,
    private val onPortResolved: (Int) -> Unit = {}
) : TvController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _keyboardSession = MutableStateFlow(KeyboardSession())
    override val keyboardSession: StateFlow<KeyboardSession> = _keyboardSession.asStateFlow()

    private val requestId = AtomicInteger(1)
    private val keyboardSessionId = AtomicInteger(1)

    @Volatile
    private var isDisposed = false

    @Volatile
    private var isRegistered = false

    @Volatile
    private var activeCommandSocket: WebSocket? = null

    @Volatile
    private var activePointerSocket: WebSocket? = null

    @Volatile
    private var isConnectingPointerSocket = false

    @Volatile
    private var pointerSocketPath: String? = null

    @Volatile
    private var currentClientKey: String? = device.clientKey?.takeIf { it.isNotBlank() }

    @Volatile
    private var omitClientKeyOnAttempt = false

    @Volatile
    private var preferredPort: Int = if (device.port == 3000) 3000 else 3001

    @Volatile
    private var isMuted = false

    @Volatile
    private var lastPointerRequestAtMs = 0L

    private var reconnectJob: Job? = null

    private data class PendingPointerFrame(val frame: String, val timestamp: Long)
    private val pendingPointerFrames = ArrayDeque<PendingPointerFrame>(8)
    private val pointerLock = Any()

    // Smooth ~70Hz integer pointer & scroll coalescing with fractional remainder retention
    private val pointerCoalesceLock = Any()
    private val pointerAccumulator = PointerCoalescer()
    private var pointerMoveFlushJob: Job? = null
    private var pointerScrollFlushJob: Job? = null

    // Deferred OK press/long-press handling for LG webOS
    private val okHoldLock = Any()
    private var isOkPressed = false
    private var okLongPressTriggered = false
    private var okLongPressJob: Job? = null

    // Optional test sink for deterministic unit testing without a live WebSocket
    internal var testPointerFrameSink: ((String) -> Unit)? = null

    private sealed interface PendingImeOp {
        data class InsertText(val text: String) : PendingImeOp
        data class DeleteCharacters(val count: Int) : PendingImeOp
        data object SendEnter : PendingImeOp
    }

    private val imeLock = Any()
    private val imeQueue = ArrayDeque<PendingImeOp>()
    private var imeInFlightReqId: String? = null
    private var imeInFlightOp: PendingImeOp? = null
    private var imeTimeoutJob: Job? = null

    @Volatile
    private var lastLocalEditAtMs: Long = 0L

    @Volatile
    private var hasLocalEditsInSession: Boolean = false

    override suspend fun connect() {
        connect(force = false)
    }

    override fun triggerPairing() {
        scope.launch { connect(force = true) }
    }

    suspend fun connect(force: Boolean = false) {
        if (isDisposed) return
        val currentState = _connectionState.value
        if (!force && (currentState is ConnectionState.Connecting ||
                    currentState is ConnectionState.Connected ||
                    currentState is ConnectionState.PairingRequired)
        ) {
            return
        }

        reconnectJob?.cancel()
        isRegistered = false
        _connectionState.value = ConnectionState.Connecting
        cleanupSockets()

        val primaryPort = preferredPort
        val fallbackPort = if (primaryPort == 3000) 3001 else 3000
        openCommandSocket(port = primaryPort, fallbackPort = fallbackPort)
    }

    private fun urlForPort(port: Int): String =
        if (port == 3000) "ws://${device.ip}:3000/" else "wss://${device.ip}:3001/"

    private fun openCommandSocket(port: Int, fallbackPort: Int?) {
        if (isDisposed) return
        val url = urlForPort(port)
        val request = Request.Builder().url(url).build()
        lateinit var createdSocket: WebSocket
        createdSocket = sharedHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isDisposed || webSocket !== activeCommandSocket) {
                    webSocket.close(1000, "Stale")
                    return
                }
                preferredPort = port
                if (currentClientKey.isNullOrEmpty() || omitClientKeyOnAttempt) {
                    _connectionState.value = ConnectionState.PairingRequired(
                        prompt = "Accept prompt on your TV screen",
                        brand = TvBrand.LG_WEBOS
                    )
                }
                sendRegistration(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (isDisposed || webSocket !== activeCommandSocket) return
                handleCommandMessage(webSocket, text, port)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (isDisposed || webSocket !== activeCommandSocket) return
                Log.w(TAG, "Command socket failure on port $port (registered=$isRegistered): ${t.message}")

                if (!isRegistered && fallbackPort != null) {
                    cleanupSockets()
                    openCommandSocket(port = fallbackPort, fallbackPort = null)
                    return
                }

                cleanupSockets()
                _keyboardSession.value = KeyboardSession(isActive = false)
                val wasPaired = !currentClientKey.isNullOrBlank()
                _connectionState.value = if (isRegistered || wasPaired) {
                    // Paired TV dropped or transiently unreachable -> Disconnected for silent auto-reconnect
                    ConnectionState.Disconnected
                } else {
                    ConnectionState.Error("Could not connect to LG TV: ${t.message ?: "Unreachable"}")
                }
                isRegistered = false
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (isDisposed || webSocket !== activeCommandSocket) return
                Log.d(TAG, "Command socket closed on port $port: $code $reason")
                cleanupSockets()
                isRegistered = false
                _keyboardSession.value = KeyboardSession(isActive = false)
                _connectionState.value = ConnectionState.Disconnected
            }
        })
        activeCommandSocket = createdSocket
    }

    private fun cleanupSockets() {
        val cmd = activeCommandSocket
        activeCommandSocket = null
        try {
            cmd?.cancel()
            cmd?.close(1000, "Reset")
        } catch (_: Exception) {}

        val ptr = activePointerSocket
        activePointerSocket = null
        isConnectingPointerSocket = false
        try {
            ptr?.cancel()
            ptr?.close(1000, "Reset")
        } catch (_: Exception) {}

        pointerSocketPath = null
        synchronized(pointerLock) {
            pendingPointerFrames.clear()
        }
        synchronized(pointerCoalesceLock) {
            pointerMoveFlushJob?.cancel()
            pointerMoveFlushJob = null
            pointerScrollFlushJob?.cancel()
            pointerScrollFlushJob = null
            pointerAccumulator.reset()
        }
        synchronized(okHoldLock) {
            okLongPressJob?.cancel()
            okLongPressJob = null
            isOkPressed = false
            okLongPressTriggered = false
        }
        clearImeQueue()
    }

    private fun sendRegistration(webSocket: WebSocket) {
        val key = if (omitClientKeyOnAttempt) null else currentClientKey?.takeIf { it.isNotBlank() }
        val regMsg = JSONObject().apply {
            put("type", "register")
            put("id", "register_0")
            val payload = JSONObject().apply {
                put("forcePairing", false)
                put("pairingType", "PROMPT")
                if (key != null) {
                    put("client-key", key)
                }
                val permissions = org.json.JSONArray(
                    listOf(
                        "APP_TO_APP",
                        "CLOSE",
                        "CONTROL_AUDIO",
                        "CONTROL_DISPLAY",
                        "CONTROL_INPUT_JOYSTICK",
                        "CONTROL_INPUT_MEDIA_PLAYBACK",
                        "CONTROL_INPUT_MEDIA_RECORDING",
                        "CONTROL_INPUT_TEXT",
                        "CONTROL_INPUT_TV",
                        "CONTROL_MOUSE_AND_KEYBOARD",
                        "CONTROL_POWER",
                        "CONTROL_TV_SCREEN",
                        "LAUNCH",
                        "LAUNCH_WEBAPP",
                        "READ_APP_STATUS",
                        "READ_COUNTRY_INFO",
                        "READ_CURRENT_CHANNEL",
                        "READ_INPUT_DEVICE_LIST",
                        "READ_INSTALLED_APPS",
                        "READ_LGE_SDX",
                        "READ_LGE_TV_INPUT_EVENTS",
                        "READ_NETWORK_STATE",
                        "READ_NOTIFICATIONS",
                        "READ_POWER_STATE",
                        "READ_RUNNING_APPS",
                        "READ_SETTINGS",
                        "READ_TV_CHANNEL_LIST",
                        "READ_TV_CURRENT_TIME",
                        "READ_UPDATE_INFO",
                        "SEARCH",
                        "TEST_OPEN",
                        "TEST_PROTECTED",
                        "TEST_SECURE",
                        "UPDATE_FROM_REMOTE_APP",
                        "WRITE_NOTIFICATION_ALERT",
                        "WRITE_NOTIFICATION_TOAST",
                        "WRITE_SETTINGS"
                    )
                )
                val manifest = JSONObject().apply {
                    put("manifestVersion", 1)
                    put("appVersion", "1.1")
                    put("permissions", permissions)
                }
                put("manifest", manifest)
            }
            put("payload", payload)
        }
        webSocket.send(regMsg.toString())
    }

    private fun is401Error(json: JSONObject): Boolean {
        val errorStr = json.optString("error", "")
        val errorText = json.optString("errorText", "")
        val errorCode = json.optInt("errorCode", 0)
        val payload = json.optJSONObject("payload")
        val payloadError = payload?.optString("error", "") ?: ""
        val payloadErrorText = payload?.optString("errorText", "") ?: ""
        val payloadErrorCode = payload?.optInt("errorCode", 0) ?: 0
        fun matches401(text: String): Boolean =
            text.contains("401") || text.contains("insufficient permissions", ignoreCase = true)
        return matches401(errorStr) || matches401(errorText) || matches401(payloadError) ||
                matches401(payloadErrorText) || errorCode == 401 || payloadErrorCode == 401
    }

    private fun is409Error(json: JSONObject): Boolean {
        val errorStr = json.optString("error", "")
        val errorText = json.optString("errorText", "")
        val errorCode = json.optInt("errorCode", 0)
        val payload = json.optJSONObject("payload")
        val payloadError = payload?.optString("error", "") ?: ""
        val payloadErrorText = payload?.optString("errorText", "") ?: ""
        val payloadErrorCode = payload?.optInt("errorCode", 0) ?: 0
        fun matches409(text: String): Boolean =
            text.contains("409") || text.contains("already in progress", ignoreCase = true)
        return matches409(errorStr) || matches409(errorText) || matches409(payloadError) ||
                matches409(payloadErrorText) || errorCode == 409 || payloadErrorCode == 409
    }

    private fun handleRegistrationRejected(webSocket: WebSocket, reason: String) {
        if (isDisposed || webSocket !== activeCommandSocket) return
        // Never wipe persisted pairing key in storage on transient wakeup/401 responses;
        // only omit client-key on the immediate re-prompt attempt and update storage if a new key is issued.
        Log.w(TAG, "Registration key rejected ($reason) - requesting fresh TV prompt while preserving stored key")
        omitClientKeyOnAttempt = true
        isRegistered = false
        _connectionState.value = ConnectionState.PairingRequired(
            prompt = "Accept prompt on your TV screen",
            brand = TvBrand.LG_WEBOS
        )
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(350)
            if (!isDisposed) {
                connect(force = true)
            }
        }
    }

    private fun handleCommandMessage(webSocket: WebSocket, text: String, port: Int) {
        try {
            val json = JSONObject(text)
            val type = json.optString("type")
            val id = json.optString("id")
            val isRegistrationMsg = id == "register_0" || (!isRegistered && id.isEmpty())

            if (is409Error(json)) {
                Log.i(TAG, "409 register already in progress: TV pairing prompt is waiting on screen")
                _connectionState.value = ConnectionState.PairingRequired(
                    prompt = "Accept prompt on your TV screen",
                    brand = TvBrand.LG_WEBOS
                )
                return
            }

            if (is401Error(json)) {
                if (isRegistrationMsg) {
                    handleRegistrationRejected(webSocket, "401 on $id")
                } else {
                    // Non-registration SSAP error (e.g. IME or restricted service) must NEVER wipe pairing key!
                    Log.w(TAG, "Non-fatal 401 on request '$id'; preserving saved client-key")
                }
                return
            }

            when (type) {
                "event", "response" -> {
                    if (type == "response" && id.isNotEmpty()) {
                        onImeResponseReceived(id)
                    }
                    val payload = json.optJSONObject("payload")
                    val responseKey = payload?.optString("client-key")?.takeIf { it.isNotEmpty() }
                        ?: json.optString("client-key").takeIf { it.isNotEmpty() }
                    if (!responseKey.isNullOrEmpty()) {
                        onRegistrationSucceeded(webSocket, responseKey, port)
                        return
                    }

                    val pairingType = payload?.optString("pairingType")
                    if (pairingType == "PROMPT" && !isRegistered) {
                        _connectionState.value = ConnectionState.PairingRequired(
                            prompt = "Accept prompt on your TV screen",
                            brand = TvBrand.LG_WEBOS
                        )
                    }

                    if (id == "req_pointer" && payload != null) {
                        val socketPath = payload.optString("socketPath")
                        if (socketPath.isNotEmpty()) {
                            pointerSocketPath = socketPath
                            connectPointerSocket(socketPath)
                        }
                    }

                    if (id == "sub_keyboard" || id.startsWith("sub_ime")) {
                        handleImePayload(payload)
                    }
                }
                "registered" -> {
                    val payload = json.optJSONObject("payload")
                    val key = payload?.optString("client-key")?.takeIf { it.isNotEmpty() }
                        ?: json.optString("client-key").takeIf { it.isNotEmpty() }
                        ?: currentClientKey
                    onRegistrationSucceeded(webSocket, key, port)
                }
                "error" -> {
                    if (id.isNotEmpty()) {
                        onImeResponseReceived(id, isError = true)
                    }
                    val error = json.optString("error", "Unknown error")
                    if (is409Error(json)) {
                        _connectionState.value = ConnectionState.PairingRequired(
                            prompt = "Accept prompt on your TV screen",
                            brand = TvBrand.LG_WEBOS
                        )
                    } else if (isRegistrationMsg && (error.contains("403") || error.contains("cancelled", ignoreCase = true))) {
                        // Do not wipe a previously stored key on 403 prompt cancel/timeout; wait for explicit 401 or new accepted key
                        _connectionState.value = ConnectionState.PairingRequired(
                            prompt = "Pairing was rejected or expired. Please accept on your TV.",
                            brand = TvBrand.LG_WEBOS
                        )
                    } else if (isRegistrationMsg) {
                        _connectionState.value = ConnectionState.Error("TV Error: $error")
                    } else {
                        // Keep connection alive & preserve pairing key on non-registration command errors
                        Log.w(TAG, "Non-fatal SSAP error for '$id': $error")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing webOS message", e)
        }
    }

    private fun onRegistrationSucceeded(webSocket: WebSocket, key: String?, port: Int) {
        isRegistered = true
        omitClientKeyOnAttempt = false
        if (!key.isNullOrEmpty()) {
            currentClientKey = key
            onClientKeyUpdated(key)
        }
        onPortResolved(port)
        _connectionState.value = ConnectionState.Connected
        requestPointerSocket(webSocket, force = true)
        subscribeKeyboardIme(webSocket)
    }

    private fun subscribeKeyboardIme(webSocket: WebSocket) {
        val req = JSONObject().apply {
            put("type", "subscribe")
            put("id", "sub_keyboard")
            put("uri", "ssap://com.webos.service.ime/registerRemoteKeyboard")
            put("payload", JSONObject().put("subscribe", true))
        }
        webSocket.send(req.toString())
    }

    internal fun handleImePayload(payload: JSONObject?) {
        if (payload == null) return
        val currentWidget = payload.optJSONObject("currentWidget")
        val hasFocusSignal = (currentWidget != null && currentWidget.has("focus")) ||
            payload.has("focused") ||
            payload.has("focus") ||
            payload.has("state")

        if (!hasFocusSignal) {
            return
        }

        val isFocused = when {
            currentWidget != null && currentWidget.has("focus") -> currentWidget.optBoolean("focus", false)
            payload.has("focused") -> payload.optBoolean("focused", false)
            payload.has("focus") -> payload.optBoolean("focus", false)
            payload.optString("state", "") == "visible" -> true
            payload.optString("state", "") == "hidden" -> false
            else -> false
        }

        val cursorPos = when {
            currentWidget != null && currentWidget.has("cursorPosition") -> currentWidget.optInt("cursorPosition", 0)
            payload.has("cursorPosition") -> payload.optInt("cursorPosition", 0)
            else -> 0
        }

        if (!isFocused || cursorPos < 0) {
            lastLocalEditAtMs = 0L
            hasLocalEditsInSession = false
            clearImeQueue()
            _keyboardSession.value = KeyboardSession(isActive = false)
            return
        }

        val initialText = currentWidget?.optString("value", "")?.takeIf { it.isNotEmpty() }
            ?: payload.optString("value", "")
        val isPassword = currentWidget?.optBoolean("hiddenText", false)
            ?: payload.optBoolean("hiddenText", false)
        val contentTypeRaw = currentWidget?.optString("contentType", "default")
            ?: payload.optString("contentType", "default")
        val surroundingLen = currentWidget?.optInt("surroundingTextLength", 0) ?: 0
        val focusChanged = payload.optBoolean("focusChanged", false)

        val mappedType = when (contentTypeRaw.lowercase()) {
            "url" -> KeyboardInputType.URL
            "number", "phonenumber", "phone" -> KeyboardInputType.NUMBER
            "email" -> KeyboardInputType.EMAIL
            "search" -> KeyboardInputType.SEARCH
            else -> KeyboardInputType.TEXT
        }

        val label = when {
            isPassword -> "LG TV Password"
            mappedType == KeyboardInputType.URL -> "LG TV URL"
            mappedType == KeyboardInputType.SEARCH -> "LG TV Search"
            else -> "LG TV Keyboard"
        }

        val prev = _keyboardSession.value
        val recentlyTypedLocally = (System.currentTimeMillis() - lastLocalEditAtMs) < 1500L
        val fieldSwitched = !recentlyTypedLocally &&
            (focusChanged || isPassword != prev.isPassword || mappedType != prev.inputType)

        if (prev.isActive && !fieldSwitched && (recentlyTypedLocally || hasLocalEditsInSession)) {
            // Never overwrite active local composition or bump sessionId from delayed webOS IME echoes
            return
        }

        val isNewSession = !prev.isActive || fieldSwitched
        val sessionId = if (isNewSession) {
            hasLocalEditsInSession = false
            keyboardSessionId.getAndIncrement().toLong()
        } else {
            prev.sessionId
        }

        _keyboardSession.value = KeyboardSession(
            isActive = true,
            initialText = initialText,
            label = label,
            isPassword = isPassword,
            inputType = mappedType,
            existingTextLength = maxOf(initialText.length, surroundingLen),
            sessionId = sessionId
        )
    }

    private fun requestPointerSocket(webSocket: WebSocket, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPointerRequestAtMs < 250L) return
        lastPointerRequestAtMs = now
        val req = JSONObject().apply {
            put("type", "request")
            put("id", "req_pointer")
            put("uri", "ssap://com.webos.service.networkinput/getPointerInputSocket")
        }
        webSocket.send(req.toString())
    }

    private fun connectPointerSocket(socketPath: String) {
        if (isDisposed || isConnectingPointerSocket) return
        isConnectingPointerSocket = true
        val old = activePointerSocket
        activePointerSocket = null
        try {
            old?.close(1000, "Reconnect")
        } catch (_: Exception) {}

        val request = Request.Builder().url(socketPath).build()
        lateinit var createdPtr: WebSocket
        createdPtr = pointerHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (isDisposed || webSocket !== activePointerSocket) {
                    webSocket.close(1000, "Stale")
                    return
                }
                isConnectingPointerSocket = false
                Log.d(TAG, "Pointer socket connected")
                flushPendingPointerFrames(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (isDisposed || webSocket !== activePointerSocket) return
                Log.w(TAG, "Pointer socket failure: ${t.message}")
                isConnectingPointerSocket = false
                activePointerSocket = null
                if (isRegistered && _connectionState.value is ConnectionState.Connected) {
                    scope.launch {
                        delay(150)
                        if (!isDisposed && isRegistered) {
                            activeCommandSocket?.let { requestPointerSocket(it) }
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (isDisposed || webSocket !== activePointerSocket) return
                Log.d(TAG, "Pointer socket closed: $reason")
                isConnectingPointerSocket = false
                activePointerSocket = null
                if (isRegistered && _connectionState.value is ConnectionState.Connected) {
                    scope.launch {
                        delay(150)
                        if (!isDisposed && isRegistered) {
                            activeCommandSocket?.let { requestPointerSocket(it) }
                        }
                    }
                }
            }
        })
        activePointerSocket = createdPtr
    }

    private fun flushPendingPointerFrames(webSocket: WebSocket) {
        val toSend = mutableListOf<String>()
        val now = System.currentTimeMillis()
        synchronized(pointerLock) {
            while (pendingPointerFrames.isNotEmpty()) {
                val item = pendingPointerFrames.pollFirst() ?: break
                if (now - item.timestamp <= 1500L) {
                    toSend.add(item.frame)
                }
            }
        }
        for (frame in toSend) {
            webSocket.send(frame)
        }
    }

    private fun dispatchPointerFrame(frame: String, queueIfUnavailable: Boolean) {
        if (isDisposed) return
        val sink = testPointerFrameSink
        if (sink != null) {
            sink(frame)
            return
        }
        if (_connectionState.value !is ConnectionState.Connected) return
        val ptr = activePointerSocket
        if (ptr != null && ptr.send(frame)) {
            return
        }
        if (queueIfUnavailable) {
            synchronized(pointerLock) {
                if (pendingPointerFrames.size >= 8) {
                    pendingPointerFrames.pollFirst()
                }
                pendingPointerFrames.offerLast(PendingPointerFrame(frame, System.currentTimeMillis()))
            }
        }
        val path = pointerSocketPath
        if (path != null) {
            connectPointerSocket(path)
        } else {
            activeCommandSocket?.let { requestPointerSocket(it) }
        }
    }

    override fun send(key: Key) {
        if (isDisposed || (testPointerFrameSink == null && _connectionState.value !is ConnectionState.Connected)) {
            Log.w(TAG, "Cannot send key before connection is registered")
            return
        }
        when (key) {
            Key.UP, Key.DOWN, Key.LEFT, Key.RIGHT, Key.OK, Key.BACK, Key.HOME -> {
                val btnName = when (key) {
                    Key.UP -> "UP"
                    Key.DOWN -> "DOWN"
                    Key.LEFT -> "LEFT"
                    Key.RIGHT -> "RIGHT"
                    Key.OK -> "ENTER"
                    Key.BACK -> "BACK"
                    Key.HOME -> "HOME"
                }
                val frame = "type:button\nname:$btnName\n\n"
                dispatchPointerFrame(frame, queueIfUnavailable = true)
            }
            Key.VOLUME_UP -> sendSsapRequest("ssap://audio/volumeUp")
            Key.VOLUME_DOWN -> sendSsapRequest("ssap://audio/volumeDown")
            Key.MUTE -> {
                isMuted = !isMuted
                sendSsapRequest(
                    uri = "ssap://audio/setMute",
                    payload = JSONObject().put("mute", isMuted)
                )
            }
        }
    }

    override fun sendKeyDown(key: Key) {
        if (key != Key.OK) {
            send(key)
            return
        }
        if (isDisposed || (testPointerFrameSink == null && _connectionState.value !is ConnectionState.Connected)) {
            return
        }
        // Defer ENTER until release so holding OK doesn't fire a premature click;
        // once held past the long-press threshold, engage pointer button-down hold.
        synchronized(okHoldLock) {
            okLongPressJob?.cancel()
            isOkPressed = true
            okLongPressTriggered = false
            okLongPressJob = scope.launch {
                delay(OK_LONG_PRESS_THRESHOLD_MS)
                val shouldEngageHold = synchronized(okHoldLock) {
                    if (isOkPressed && !isDisposed) {
                        okLongPressTriggered = true
                        true
                    } else {
                        false
                    }
                }
                if (shouldEngageHold) {
                    sendPointerDown(down = true)
                }
            }
        }
    }

    override fun sendKeyUp(key: Key) {
        if (key != Key.OK) return
        val wasPressed: Boolean
        val wasLongPress: Boolean
        synchronized(okHoldLock) {
            okLongPressJob?.cancel()
            okLongPressJob = null
            wasPressed = isOkPressed
            wasLongPress = okLongPressTriggered
            isOkPressed = false
            okLongPressTriggered = false
        }
        if (!wasPressed || isDisposed) return
        if (wasLongPress) {
            sendPointerDown(down = false)
        } else {
            send(Key.OK)
        }
    }

    // Pointer / Mouse Control for LG Magic Remote (coalesced ~70Hz integer frames)
    override fun sendPointerMove(dx: Float, dy: Float, down: Boolean) {
        if (isDisposed || (testPointerFrameSink == null && _connectionState.value !is ConnectionState.Connected)) return
        val now = System.currentTimeMillis()
        var immediateFrame: String? = null
        synchronized(pointerCoalesceLock) {
            val downChanged = down != pointerAccumulator.lastSentDown
            pointerAccumulator.addMove(dx, dy, down)
            val elapsed = now - pointerAccumulator.lastMoveSentAtMs
            if (downChanged || elapsed >= POINTER_MOVE_INTERVAL_MS) {
                pointerMoveFlushJob?.cancel()
                pointerMoveFlushJob = null
                immediateFrame = pointerAccumulator.drainMoveFrame(now)
            } else if (pointerMoveFlushJob?.isActive != true) {
                val waitMs = (POINTER_MOVE_INTERVAL_MS - elapsed).coerceAtLeast(1L)
                pointerMoveFlushJob = scope.launch {
                    delay(waitMs)
                    val deferredFrame = synchronized(pointerCoalesceLock) {
                        pointerMoveFlushJob = null
                        pointerAccumulator.drainMoveFrame(System.currentTimeMillis())
                    }
                    if (deferredFrame != null) {
                        dispatchPointerFrame(deferredFrame, queueIfUnavailable = false)
                    }
                }
            }
        }
        immediateFrame?.let { dispatchPointerFrame(it, queueIfUnavailable = false) }
    }

    override fun sendPointerDown(down: Boolean) {
        if (isDisposed || (testPointerFrameSink == null && _connectionState.value !is ConnectionState.Connected)) return
        val frame = synchronized(pointerCoalesceLock) {
            pointerMoveFlushJob?.cancel()
            pointerMoveFlushJob = null
            pointerAccumulator.addMove(0f, 0f, down)
            pointerAccumulator.drainMoveFrame(System.currentTimeMillis(), forceDownEmit = true)
        }
        if (frame != null) {
            dispatchPointerFrame(frame, queueIfUnavailable = true)
        }
    }

    override fun sendPointerClick() {
        if (isDisposed || (testPointerFrameSink == null && _connectionState.value !is ConnectionState.Connected)) return
        dispatchPointerFrame("type:click\n\n", queueIfUnavailable = true)
    }

    override fun sendPointerScroll(dx: Float, dy: Float) {
        if (isDisposed || _connectionState.value !is ConnectionState.Connected) return
        val now = System.currentTimeMillis()
        var immediateFrame: String? = null
        synchronized(pointerCoalesceLock) {
            pointerAccumulator.addScroll(dx, dy)
            val elapsed = now - pointerAccumulator.lastScrollSentAtMs
            if (elapsed >= POINTER_SCROLL_INTERVAL_MS) {
                immediateFrame = pointerAccumulator.drainScrollFrame(now)
            } else if (pointerScrollFlushJob?.isActive != true) {
                val waitMs = (POINTER_SCROLL_INTERVAL_MS - elapsed).coerceAtLeast(1L)
                pointerScrollFlushJob = scope.launch {
                    delay(waitMs)
                    val deferredFrame = synchronized(pointerCoalesceLock) {
                        pointerScrollFlushJob = null
                        pointerAccumulator.drainScrollFrame(System.currentTimeMillis())
                    }
                    if (deferredFrame != null) {
                        dispatchPointerFrame(deferredFrame, queueIfUnavailable = false)
                    }
                }
            }
        }
        immediateFrame?.let { dispatchPointerFrame(it, queueIfUnavailable = false) }
    }

    override fun sendText(text: String) {
        if (isDisposed || text.isEmpty() || _connectionState.value !is ConnectionState.Connected) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true
        enqueueImeOps(listOf(PendingImeOp.InsertText(text)))
    }

    override fun sendBackspace(count: Int) {
        if (isDisposed || count <= 0 || _connectionState.value !is ConnectionState.Connected) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true
        enqueueImeOps(listOf(PendingImeOp.DeleteCharacters(count)))
    }

    override fun sendTextEdit(oldText: String, newText: String) {
        if (isDisposed || oldText == newText || _connectionState.value !is ConnectionState.Connected) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true
        val prefix = TvController.commonPrefixLength(oldText, newText)
        val deleteCount = oldText.length - prefix
        val added = newText.substring(prefix)
        val ops = buildList {
            if (deleteCount > 0) add(PendingImeOp.DeleteCharacters(deleteCount))
            if (added.isNotEmpty()) add(PendingImeOp.InsertText(added))
        }
        if (ops.isNotEmpty()) {
            enqueueImeOps(ops)
        }
    }

    override fun sendEnter() {
        if (isDisposed || _connectionState.value !is ConnectionState.Connected) return
        hasLocalEditsInSession = false
        enqueueImeOps(listOf(PendingImeOp.SendEnter))
    }

    override fun setKeyboardActive(active: Boolean) {
        _keyboardSession.value = _keyboardSession.value.copy(isActive = active)
    }

    private fun clearImeQueue() {
        synchronized(imeLock) {
            imeQueue.clear()
            imeInFlightReqId = null
            imeInFlightOp = null
            imeTimeoutJob?.cancel()
            imeTimeoutJob = null
        }
    }

    private fun enqueueImeOps(ops: List<PendingImeOp>) {
        var dispatchNow: PendingImeOp? = null
        synchronized(imeLock) {
            for (op in ops) {
                val tail = imeQueue.peekLast()
                when {
                    op is PendingImeOp.InsertText && tail is PendingImeOp.InsertText -> {
                        imeQueue.pollLast()
                        imeQueue.offerLast(PendingImeOp.InsertText(tail.text + op.text))
                    }
                    op is PendingImeOp.DeleteCharacters && tail is PendingImeOp.DeleteCharacters -> {
                        imeQueue.pollLast()
                        imeQueue.offerLast(PendingImeOp.DeleteCharacters(tail.count + op.count))
                    }
                    else -> imeQueue.offerLast(op)
                }
            }
            if (imeInFlightReqId == null) {
                dispatchNow = imeQueue.pollFirst()
            }
        }
        dispatchNow?.let { dispatchImeOp(it) }
    }

    private fun onImeResponseReceived(id: String, isError: Boolean = false) {
        var nextOp: PendingImeOp? = null
        var failedEnter = false
        synchronized(imeLock) {
            if (imeInFlightReqId != id) return
            if (isError && imeInFlightOp is PendingImeOp.SendEnter) {
                failedEnter = true
            }
            imeInFlightReqId = null
            imeInFlightOp = null
            imeTimeoutJob?.cancel()
            imeTimeoutJob = null
            nextOp = imeQueue.pollFirst()
        }
        if (failedEnter) {
            send(Key.OK)
        }
        nextOp?.let { dispatchImeOp(it) }
    }

    private fun dispatchImeOp(op: PendingImeOp) {
        if (isDisposed || _connectionState.value !is ConnectionState.Connected) {
            clearImeQueue()
            return
        }
        val uri: String
        val payload: JSONObject
        when (op) {
            is PendingImeOp.InsertText -> {
                uri = "ssap://com.webos.service.ime/insertText"
                payload = JSONObject().apply {
                    put("text", op.text)
                    put("replace", false)
                }
            }
            is PendingImeOp.DeleteCharacters -> {
                uri = "ssap://com.webos.service.ime/deleteCharacters"
                payload = JSONObject().apply {
                    put("count", op.count)
                }
            }
            is PendingImeOp.SendEnter -> {
                uri = "ssap://com.webos.service.ime/sendEnterKey"
                payload = JSONObject()
            }
        }

        val reqId = sendSsapRequest(uri = uri, payload = payload)
        if (reqId == null) {
            clearImeQueue()
            return
        }

        synchronized(imeLock) {
            imeInFlightReqId = reqId
            imeInFlightOp = op
            imeTimeoutJob?.cancel()
            imeTimeoutJob = scope.launch {
                delay(300L)
                onImeResponseReceived(reqId)
            }
        }
    }

    private fun sendSsapRequest(uri: String, payload: JSONObject? = null): String? {
        if (isDisposed || _connectionState.value !is ConnectionState.Connected) {
            Log.w(TAG, "Cannot send SSAP request before connection is registered: $uri")
            return null
        }
        val id = "req_${requestId.getAndIncrement()}"
        val req = JSONObject().apply {
            put("type", "request")
            put("id", id)
            put("uri", uri)
            if (payload != null) {
                put("payload", payload)
            }
        }
        val sent = activeCommandSocket?.send(req.toString()) == true
        return if (sent) id else null
    }

    override fun disconnect() {
        isDisposed = true
        isRegistered = false
        reconnectJob?.cancel()
        cleanupSockets()
        scope.cancel()
        _connectionState.value = ConnectionState.Disconnected
        _keyboardSession.value = KeyboardSession(isActive = false)
    }

    companion object {
        private const val TAG = "LgWebOsController"
        private const val POINTER_MOVE_INTERVAL_MS = 14L
        private const val POINTER_SCROLL_INTERVAL_MS = 22L
        internal const val OK_LONG_PRESS_THRESHOLD_MS = 420L

        /**
         * Accumulates sub-pixel pointer and scroll deltas and emits integer webOS frames
         * while retaining fractional remainders so slow cursor movement stays smooth and accurate.
         */
        internal class PointerCoalescer {
            var accumMoveDx: Float = 0f
                private set
            var accumMoveDy: Float = 0f
                private set
            var lastDown: Boolean = false
                private set
            var lastSentDown: Boolean = false
                private set
            var lastMoveSentAtMs: Long = 0L
                private set

            var accumScrollDx: Float = 0f
                private set
            var accumScrollDy: Float = 0f
                private set
            var lastScrollSentAtMs: Long = 0L
                private set

            fun addMove(dx: Float, dy: Float, down: Boolean) {
                accumMoveDx += dx
                accumMoveDy += dy
                lastDown = down
            }

            fun drainMoveFrame(nowMs: Long, forceDownEmit: Boolean = false): String? {
                val intDx = accumMoveDx.toInt()
                val intDy = accumMoveDy.toInt()
                val downChanged = lastDown != lastSentDown
                if (intDx == 0 && intDy == 0 && !downChanged && !forceDownEmit) return null
                accumMoveDx -= intDx
                accumMoveDy -= intDy
                lastMoveSentAtMs = nowMs
                lastSentDown = lastDown
                val d = if (lastDown) 1 else 0
                return "type:move\ndx:$intDx\ndy:$intDy\ndown:$d\n\n"
            }

            fun addScroll(dx: Float, dy: Float) {
                accumScrollDx += dx
                accumScrollDy += dy
            }

            fun drainScrollFrame(nowMs: Long): String? {
                val intDx = accumScrollDx.toInt()
                val intDy = accumScrollDy.toInt()
                if (intDx == 0 && intDy == 0) return null
                accumScrollDx -= intDx
                accumScrollDy -= intDy
                lastScrollSentAtMs = nowMs
                return "type:scroll\ndx:$intDx\ndy:$intDy\n\n"
            }

            fun reset() {
                accumMoveDx = 0f
                accumMoveDy = 0f
                lastDown = false
                lastSentDown = false
                accumScrollDx = 0f
                accumScrollDy = 0f
            }
        }

        private class TcpNoDelaySocketFactory(
            private val delegate: SocketFactory = getDefault()
        ) : SocketFactory() {
            private fun configure(s: Socket): Socket = s.apply {
                try {
                    tcpNoDelay = true
                    keepAlive = true
                } catch (_: Exception) {}
            }

            override fun createSocket(): Socket = configure(delegate.createSocket())
            override fun createSocket(host: String?, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                configure(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress?, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                configure(delegate.createSocket(address, port, localAddress, localPort))
        }

        private class TcpNoDelaySSLSocketFactory(
            private val delegate: SSLSocketFactory
        ) : SSLSocketFactory() {
            private fun configure(s: Socket): Socket = s.apply {
                try {
                    tcpNoDelay = true
                    keepAlive = true
                } catch (_: Exception) {}
            }

            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
            override fun createSocket(): Socket = configure(delegate.createSocket())
            override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
                configure(delegate.createSocket(s, host, port, autoClose))
            override fun createSocket(host: String?, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
                configure(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress?, port: Int): Socket = configure(delegate.createSocket(host, port))
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
                configure(delegate.createSocket(address, port, localAddress, localPort))
        }

        private val trustAllManager: X509TrustManager by lazy {
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            }
        }

        private val sharedSslSocketFactory: SSLSocketFactory by lazy {
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(trustAllManager), SecureRandom())
            }
            TcpNoDelaySSLSocketFactory(sslContext.socketFactory)
        }

        private val sharedConnectionPool: ConnectionPool by lazy {
            ConnectionPool(8, 2, TimeUnit.MINUTES)
        }

        private val sharedHttpClient: OkHttpClient by lazy {
            val dispatcher = Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }
            OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectionPool(sharedConnectionPool)
                .socketFactory(TcpNoDelaySocketFactory())
                .sslSocketFactory(sharedSslSocketFactory, trustAllManager)
                .hostnameVerifier { _, _ -> true }
                .pingInterval(15, TimeUnit.SECONDS)
                .connectTimeout(3000, TimeUnit.MILLISECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        private val pointerHttpClient: OkHttpClient by lazy {
            sharedHttpClient.newBuilder()
                .pingInterval(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
