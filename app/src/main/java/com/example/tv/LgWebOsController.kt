package com.example.tv

import android.util.Log
import com.example.model.ConnectionState
import com.example.model.Key
import com.example.model.KeyboardSession
import com.example.model.TvBrand
import com.example.model.TvDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class LgWebOsController(
    private val device: TvDevice,
    private val onClientKeyUpdated: (String) -> Unit
) : TvController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _keyboardSession = MutableStateFlow(KeyboardSession())
    override val keyboardSession: StateFlow<KeyboardSession> = _keyboardSession.asStateFlow()

    private val requestId = AtomicInteger(1)
    private var commandSocket: WebSocket? = null
    private var pointerSocket: WebSocket? = null
    private var pointerSocketPath: String? = null
    private var currentClientKey: String? = device.clientKey
    private var isMuted = false

    private val httpClient: OkHttpClient by lazy {
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier { _, _ -> true }
            .pingInterval(5, TimeUnit.SECONDS)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    override suspend fun connect() {
        connect(force = false)
    }

    suspend fun connect(force: Boolean = false) {
        if (!force && (_connectionState.value is ConnectionState.Connecting ||
            _connectionState.value is ConnectionState.Connected ||
            _connectionState.value is ConnectionState.PairingRequired)) {
            return
        }
        _connectionState.value = ConnectionState.Connecting
        cleanupSockets()

        val isPort3000Preferred = device.port == 3000
        val primaryUrl = if (isPort3000Preferred) "ws://${device.ip}:3000/" else "wss://${device.ip}:3001/"
        val fallbackUrl = if (isPort3000Preferred) "wss://${device.ip}:3001/" else "ws://${device.ip}:3000/"

        val request = Request.Builder().url(primaryUrl).build()
        commandSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (currentClientKey.isNullOrEmpty()) {
                    _connectionState.value = ConnectionState.PairingRequired(
                        prompt = "Accept prompt on your TV screen",
                        brand = TvBrand.LG_WEBOS
                    )
                }
                sendRegistration(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleCommandMessage(webSocket, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Primary connection failed: ${t.message}. Trying fallback $fallbackUrl.")
                tryFallbackUrl(fallbackUrl)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (_connectionState.value !is ConnectionState.PairingRequired) {
                    _connectionState.value = ConnectionState.Disconnected
                    _keyboardSession.value = KeyboardSession(isActive = false)
                }
            }
        })
    }

    private fun tryFallbackUrl(fallbackUrl: String) {
        cleanupSockets()
        val fallbackRequest = Request.Builder().url(fallbackUrl).build()
        commandSocket = httpClient.newWebSocket(fallbackRequest, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (currentClientKey.isNullOrEmpty()) {
                    _connectionState.value = ConnectionState.PairingRequired(
                        prompt = "Accept prompt on your TV screen",
                        brand = TvBrand.LG_WEBOS
                    )
                }
                sendRegistration(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleCommandMessage(webSocket, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (_connectionState.value !is ConnectionState.PairingRequired) {
                    _connectionState.value = ConnectionState.Error("Could not connect to LG TV: ${t.message ?: "Unreachable"}")
                    _keyboardSession.value = KeyboardSession(isActive = false)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (_connectionState.value !is ConnectionState.PairingRequired) {
                    _connectionState.value = ConnectionState.Disconnected
                    _keyboardSession.value = KeyboardSession(isActive = false)
                }
            }
        })
    }

    private fun cleanupSockets() {
        try {
            commandSocket?.cancel()
            commandSocket?.close(1000, "Reset")
        } catch (_: Exception) {}
        commandSocket = null
        try {
            pointerSocket?.cancel()
            pointerSocket?.close(1000, "Reset")
        } catch (_: Exception) {}
        pointerSocket = null
    }

    private fun sendRegistration(webSocket: WebSocket) {
        val regMsg = JSONObject().apply {
            put("type", "register")
            put("id", "register_0")
            val payload = JSONObject().apply {
                put("forcePairing", false)
                put("pairingType", "PROMPT")
                if (!currentClientKey.isNullOrEmpty()) {
                    put("client-key", currentClientKey)
                }
                val permissions = org.json.JSONArray(listOf(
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
                ))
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

    private fun handle401Error(webSocket: WebSocket) {
        Log.w(TAG, "401 insufficient permissions - resetting client-key and reconnecting fresh")
        currentClientKey = null
        onClientKeyUpdated("")
        _connectionState.value = ConnectionState.PairingRequired(
            prompt = "Accept prompt on your TV screen",
            brand = TvBrand.LG_WEBOS
        )
        try {
            webSocket.close(1000, "Reset 401 key")
        } catch (_: Exception) {}
        scope.launch {
            delay(400)
            connect(force = true)
        }
    }

    private fun handleCommandMessage(webSocket: WebSocket, text: String) {
        try {
            val json = JSONObject(text)
            val type = json.optString("type")
            val id = json.optString("id")

            if (is401Error(json)) {
                handle401Error(webSocket)
                return
            }
            if (is409Error(json)) {
                Log.i(TAG, "409 register already in progress: TV pairing prompt is currently waiting on screen")
                _connectionState.value = ConnectionState.PairingRequired(
                    prompt = "Accept prompt on your TV screen",
                    brand = TvBrand.LG_WEBOS
                )
                return
            }

            when (type) {
                // In webOS SSAP protocol, push events from subscriptions arrive as type "event"!
                "event", "response" -> {
                    val payload = json.optJSONObject("payload")
                    val responseKey = payload?.optString("client-key")?.takeIf { it.isNotEmpty() }
                        ?: json.optString("client-key").takeIf { it.isNotEmpty() }
                    if (!responseKey.isNullOrEmpty()) {
                        currentClientKey = responseKey
                        onClientKeyUpdated(responseKey)
                        _connectionState.value = ConnectionState.Connected
                        requestPointerSocket(webSocket)
                        subscribeKeyboardIme(webSocket)
                        return
                    }

                    val pairingType = payload?.optString("pairingType")
                    if (pairingType == "PROMPT") {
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

                    // Handle IME keyboard subscription events & responses
                    if (id == "sub_keyboard" || id.startsWith("sub_ime")) {
                        handleImePayload(payload)
                    }
                }
                "registered" -> {
                    val payload = json.optJSONObject("payload")
                    val key = payload?.optString("client-key")?.takeIf { it.isNotEmpty() }
                        ?: json.optString("client-key").takeIf { it.isNotEmpty() }
                    if (!key.isNullOrEmpty()) {
                        currentClientKey = key
                        onClientKeyUpdated(key)
                    }
                    _connectionState.value = ConnectionState.Connected
                    requestPointerSocket(webSocket)
                    subscribeKeyboardIme(webSocket)
                }
                "error" -> {
                    val error = json.optString("error", "Unknown error")
                    if (is409Error(json) || error.contains("409") || error.contains("already in progress", ignoreCase = true)) {
                        _connectionState.value = ConnectionState.PairingRequired(
                            prompt = "Accept prompt on your TV screen",
                            brand = TvBrand.LG_WEBOS
                        )
                    } else if (error.contains("403") || error.contains("cancelled", ignoreCase = true)) {
                        currentClientKey = null
                        onClientKeyUpdated("")
                        _connectionState.value = ConnectionState.PairingRequired(
                            prompt = "Pairing was rejected or expired. Please accept on your TV.",
                            brand = TvBrand.LG_WEBOS
                        )
                    } else {
                        _connectionState.value = ConnectionState.Error("TV Error: $error")
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing webOS message", e)
        }
    }

    private fun subscribeKeyboardIme(webSocket: WebSocket) {
        val req = JSONObject().apply {
            put("type", "subscribe")
            put("id", "sub_keyboard")
            put("uri", "ssap://com.webos.service.ime/registerRemoteKeyboard")
        }
        webSocket.send(req.toString())
    }

    private fun handleImePayload(payload: JSONObject?) {
        if (payload == null) return
        val currentWidget = payload.optJSONObject("currentWidget")
        val isFocused = when {
            currentWidget != null -> currentWidget.optBoolean("focus", false)
            payload.has("focused") -> payload.optBoolean("focused", false)
            payload.has("focus") -> payload.optBoolean("focus", false)
            payload.optString("state", "") == "visible" -> true
            payload.optString("state", "") == "hidden" -> false
            else -> false
        }
        val initialText = currentWidget?.optString("value", "") ?: payload.optString("value", "")
        _keyboardSession.value = if (isFocused) {
            KeyboardSession(
                isActive = true,
                initialText = initialText,
                label = "LG TV Keyboard"
            )
        } else {
            KeyboardSession(isActive = false)
        }
    }

    private fun requestPointerSocket(webSocket: WebSocket) {
        val req = JSONObject().apply {
            put("type", "request")
            put("id", "req_pointer")
            put("uri", "ssap://com.webos.service.networkinput/getPointerInputSocket")
        }
        webSocket.send(req.toString())
    }

    private fun connectPointerSocket(socketPath: String) {
        try {
            pointerSocket?.close(1000, "Reconnect")
        } catch (_: Exception) {}
        val request = Request.Builder().url(socketPath).build()
        pointerSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "Pointer socket connected")
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Pointer socket failure: ${t.message}")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "Pointer socket closed: $reason")
            }
        })
    }

    override fun send(key: Key) {
        scope.launch {
            if (_connectionState.value !is ConnectionState.Connected) {
                Log.w(TAG, "Cannot send key before connection is registered")
                return@launch
            }
            when (key) {
                Key.UP, Key.DOWN, Key.LEFT, Key.RIGHT, Key.OK, Key.BACK -> {
                    val btnName = when (key) {
                        Key.UP -> "UP"
                        Key.DOWN -> "DOWN"
                        Key.LEFT -> "LEFT"
                        Key.RIGHT -> "RIGHT"
                        Key.OK -> "ENTER"
                        Key.BACK -> "BACK"
                        else -> "ENTER"
                    }
                    val frame = "type:button\nname:$btnName\n\n"
                    val sent = pointerSocket?.send(frame) ?: false
                    if (!sent) {
                        // Re-request pointer socket if needed
                        commandSocket?.let { requestPointerSocket(it) }
                    }
                }
                Key.VOLUME_UP -> {
                    sendSsapRequest("ssap://audio/volumeUp")
                }
                Key.VOLUME_DOWN -> {
                    sendSsapRequest("ssap://audio/volumeDown")
                }
                Key.MUTE -> {
                    isMuted = !isMuted
                    sendSsapRequest(
                        uri = "ssap://audio/setMute",
                        payload = JSONObject().put("mute", isMuted)
                    )
                }
            }
        }
    }

    // Pointer / Mouse Control for LG Magic Remote
    override fun sendPointerMove(dx: Float, dy: Float, down: Boolean) {
        if (_connectionState.value !is ConnectionState.Connected) return
        val d = if (down) 1 else 0
        val frame = "type:move\ndx:$dx\ndy:$dy\ndown:$d\n\n"
        val sent = pointerSocket?.send(frame) ?: false
        if (!sent && pointerSocketPath != null) {
            connectPointerSocket(pointerSocketPath!!)
        }
    }

    override fun sendPointerClick() {
        if (_connectionState.value !is ConnectionState.Connected) return
        val frame = "type:click\n\n"
        val sent = pointerSocket?.send(frame) ?: false
        if (!sent && pointerSocketPath != null) {
            connectPointerSocket(pointerSocketPath!!)
        }
    }

    override fun sendPointerScroll(dx: Float, dy: Float) {
        if (_connectionState.value !is ConnectionState.Connected) return
        val frame = "type:scroll\ndx:$dx\ndy:$dy\n\n"
        val sent = pointerSocket?.send(frame) ?: false
        if (!sent && pointerSocketPath != null) {
            connectPointerSocket(pointerSocketPath!!)
        }
    }

    override fun sendText(text: String) {
        if (text.isEmpty() || _connectionState.value !is ConnectionState.Connected) return
        scope.launch {
            sendSsapRequest(
                uri = "ssap://com.webos.service.ime/insertText",
                payload = JSONObject().apply {
                    put("text", text)
                    put("replace", 0)
                }
            )
        }
    }

    override fun sendBackspace(count: Int) {
        if (count <= 0 || _connectionState.value !is ConnectionState.Connected) return
        scope.launch {
            sendSsapRequest(
                uri = "ssap://com.webos.service.ime/deleteCharacters",
                payload = JSONObject().apply {
                    put("count", count)
                }
            )
        }
    }

    override fun sendEnter() {
        if (_connectionState.value !is ConnectionState.Connected) return
        scope.launch {
            sendSsapRequest(
                uri = "ssap://com.webos.service.ime/sendEnterKey",
                payload = JSONObject()
            )
        }
    }

    override fun setKeyboardActive(active: Boolean) {
        _keyboardSession.value = _keyboardSession.value.copy(isActive = active)
        if (!active && _connectionState.value is ConnectionState.Connected) {
            sendSsapRequest(
                uri = "ssap://com.webos.service.ime/setKeyboardActive",
                payload = JSONObject().apply {
                    put("active", false)
                }
            )
        }
    }

    private fun sendSsapRequest(uri: String, payload: JSONObject? = null) {
        if (_connectionState.value !is ConnectionState.Connected) {
            Log.w(TAG, "Cannot send SSAP request before connection is registered: $uri")
            return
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
        commandSocket?.send(req.toString())
    }

    override fun disconnect() {
        try {
            pointerSocket?.close(1000, "Disconnect")
            commandSocket?.close(1000, "Disconnect")
        } catch (_: Exception) {}
        _connectionState.value = ConnectionState.Disconnected
        _keyboardSession.value = KeyboardSession(isActive = false)
    }

    companion object {
        private const val TAG = "LgWebOsController"
    }
}
