package com.example.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.example.model.ConnectionState
import com.example.model.Key
import com.example.model.KeyboardSession
import com.example.model.TvBrand
import com.example.model.TvDevice
import com.example.storage.TvStorage
import com.example.tv.AndroidTvController
import com.example.tv.LgWebOsController
import com.example.tv.TvController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.ArrayDeque

class RemoteManager(
    private val context: Context,
    val storage: TvStorage
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _currentDevice = MutableStateFlow<TvDevice?>(null)
    val currentDevice: StateFlow<TvDevice?> = _currentDevice.asStateFlow()

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _keyboardSession = MutableStateFlow(KeyboardSession())
    val keyboardSession: StateFlow<KeyboardSession> = _keyboardSession.asStateFlow()

    @Volatile
    private var activeController: TvController? = null
    private var selectJob: Job? = null
    private var controllerStateJob: Job? = null
    private var keyboardJob: Job? = null
    private var autoReconnectJob: Job? = null

    @Volatile
    private var isManuallyDisconnected = false

    // Dedicated strict-FIFO queue for taps, keyDown, and keyUp events
    private sealed interface KeyAction {
        data class Tap(val key: Key) : KeyAction
        data class Down(val key: Key) : KeyAction
        data class Up(val key: Key) : KeyAction
    }

    private val keyChannel = Channel<KeyAction>(
        capacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile
    private var pendingOfflineOkDown = false

    // Strict FIFO queue for real-time IME text edits, backspaces, and enter
    private val imeChannel = Channel<() -> Unit>(capacity = Channel.UNLIMITED)

    // Offline buffer: max 5 events, TTL 2.0 seconds (2000 ms)
    private data class OfflineKey(val key: Key, val timestamp: Long)
    private val offlineQueue = ArrayDeque<OfflineKey>(5)
    private val offlineLock = Any()

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    init {
        registerNetworkCallback()

        scope.launch(Dispatchers.IO) {
            for (action in keyChannel) {
                try {
                    when (action) {
                        is KeyAction.Tap -> processKey(action.key)
                        is KeyAction.Down -> processKeyDown(action.key)
                        is KeyAction.Up -> processKeyUp(action.key)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing key event: ${e.message}", e)
                }
            }
        }

        scope.launch(Dispatchers.IO) {
            for (imeOp in imeChannel) {
                try {
                    imeOp()
                } catch (e: Exception) {
                    Log.e(TAG, "Error executing IME operation: ${e.message}", e)
                }
            }
        }

        scope.launch(Dispatchers.IO) {
            val lastDevice = storage.getLastUsedDevice()
            if (lastDevice != null) {
                selectDevice(lastDevice)
            }
        }
    }

    private fun registerNetworkCallback() {
        try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            connectivityManager = cm
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.d(TAG, "Wi-Fi available, triggering immediate reconnect check")
                    reconnectImmediatelyIfNeeded()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    if (networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                        networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    ) {
                        reconnectImmediatelyIfNeeded()
                    }
                }
            }
            networkCallback = callback
            cm.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network callback: ${e.message}")
        }
    }

    private fun reconnectImmediatelyIfNeeded() {
        if (isManuallyDisconnected || _currentDevice.value == null) return
        val state = _connectionState.value
        if (state is ConnectionState.Disconnected || state is ConnectionState.Error) {
            autoReconnectJob?.cancel()
            scope.launch {
                activeController?.connect()
            }
        }
    }

    suspend fun renameDevice(device: TvDevice, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        val updated = device.copy(name = trimmed, customName = trimmed)
        storage.renameDevice(device.id, trimmed)
        storage.saveDevice(updated)
        if (_currentDevice.value?.id == device.id || _currentDevice.value?.ip == device.ip) {
            _currentDevice.value = _currentDevice.value?.copy(name = trimmed, customName = trimmed)
        }
    }

    fun sendKey(key: Key): Boolean {
        return keyChannel.trySend(KeyAction.Tap(key)).isSuccess
    }

    fun sendKeyDown(key: Key) {
        if (key == Key.OK) {
            keyChannel.trySend(KeyAction.Down(key))
        } else {
            sendKey(key)
        }
    }

    fun sendKeyUp(key: Key) {
        if (key == Key.OK) {
            keyChannel.trySend(KeyAction.Up(key))
        }
    }

    fun sendPointerMove(dx: Float, dy: Float, down: Boolean = false) {
        activeController?.sendPointerMove(dx, dy, down)
    }

    fun sendPointerDown(down: Boolean) {
        activeController?.sendPointerDown(down)
    }

    fun sendPointerClick() {
        activeController?.sendPointerClick()
    }

    fun sendPointerScroll(dx: Float, dy: Float) {
        activeController?.sendPointerScroll(dx, dy)
    }

    fun sendText(text: String) {
        imeChannel.trySend {
            activeController?.sendText(text)
        }
    }

    fun sendTextEdit(oldText: String, newText: String) {
        imeChannel.trySend {
            activeController?.sendTextEdit(oldText, newText)
        }
    }

    fun commitText(oldText: String, newText: String) {
        imeChannel.trySend {
            activeController?.commitText(oldText, newText)
        }
    }

    fun sendBackspace(count: Int = 1) {
        imeChannel.trySend {
            activeController?.sendBackspace(count)
        }
    }

    fun sendEnter() {
        imeChannel.trySend {
            activeController?.sendEnter()
        }
    }

    fun setKeyboardActive(active: Boolean) {
        _keyboardSession.value = _keyboardSession.value.copy(isActive = active)
        activeController?.setKeyboardActive(active)
    }

    private fun processKeyDown(key: Key) {
        val controller = activeController
        val state = _connectionState.value
        if (controller != null && state is ConnectionState.Connected) {
            pendingOfflineOkDown = false
            controller.sendKeyDown(key)
        } else {
            pendingOfflineOkDown = (key == Key.OK)
            if (controller != null && (state is ConnectionState.Disconnected || state is ConnectionState.Error)) {
                reconnectImmediatelyIfNeeded()
            }
        }
    }

    private fun processKeyUp(key: Key) {
        val controller = activeController
        val state = _connectionState.value
        if (controller != null && state is ConnectionState.Connected) {
            pendingOfflineOkDown = false
            controller.sendKeyUp(key)
        } else if (pendingOfflineOkDown && key == Key.OK) {
            pendingOfflineOkDown = false
            processKey(Key.OK)
        }
    }

    private fun processKey(key: Key) {
        val controller = activeController
        val state = _connectionState.value
        if (controller != null && state is ConnectionState.Connected) {
            controller.send(key)
        } else {
            synchronized(offlineLock) {
                val now = System.currentTimeMillis()
                if (offlineQueue.size >= 5) {
                    offlineQueue.pollFirst()
                }
                offlineQueue.offerLast(OfflineKey(key, now))
            }
            if (controller != null && (state is ConnectionState.Disconnected || state is ConnectionState.Error)) {
                reconnectImmediatelyIfNeeded()
            }
        }
    }

    fun selectDevice(device: TvDevice) {
        val current = _currentDevice.value
        if (current != null &&
            (current.id == device.id || (current.brand == device.brand && current.ip == device.ip)) &&
            activeController != null &&
            !isManuallyDisconnected
        ) {
            val state = _connectionState.value
            if (state is ConnectionState.Disconnected || state is ConnectionState.Error) {
                autoReconnectJob?.cancel()
                scope.launch { activeController?.connect() }
            }
            return
        }

        val hadPreviousController = activeController != null
        isManuallyDisconnected = false
        selectJob?.cancel()
        autoReconnectJob?.cancel()
        controllerStateJob?.cancel()
        keyboardJob?.cancel()
        activeController?.disconnect()
        activeController = null
        _keyboardSession.value = KeyboardSession(isActive = false)
        _connectionState.value = ConnectionState.Connecting
        _currentDevice.value = device

        selectJob = scope.launch {
            if (hadPreviousController) {
                delay(60L)
            }
            val effectiveDevice = storage.resolveDevice(device)
            _currentDevice.value = effectiveDevice
            storage.saveDevice(effectiveDevice)

            val controller: TvController = when (effectiveDevice.brand) {
                TvBrand.LG_WEBOS -> LgWebOsController(
                    device = effectiveDevice,
                    onClientKeyUpdated = { newKey ->
                        if (newKey.isNotBlank()) {
                            scope.launch {
                                val updatedTarget = effectiveDevice.copy(clientKey = newKey)
                                storage.saveClientKey(updatedTarget, newKey)
                                val currentDev = _currentDevice.value
                                if (currentDev != null && currentDev.id == effectiveDevice.id) {
                                    _currentDevice.value = currentDev.copy(clientKey = newKey)
                                }
                            }
                        }
                    },
                    onPortResolved = { port ->
                        scope.launch {
                            storage.saveResolvedPort(effectiveDevice, port)
                            val currentDev = _currentDevice.value
                            if (currentDev != null && currentDev.id == effectiveDevice.id && currentDev.port != port) {
                                _currentDevice.value = currentDev.copy(port = port)
                            }
                        }
                    }
                )
                TvBrand.ANDROID_TV -> AndroidTvController(
                    device = effectiveDevice,
                    storage = storage,
                    onClientKeyUpdated = { newKey ->
                        if (newKey.isNotBlank()) {
                            scope.launch {
                                val updatedTarget = effectiveDevice.copy(clientKey = newKey)
                                storage.saveClientKey(updatedTarget, newKey)
                                val currentDev = _currentDevice.value
                                if (currentDev != null && currentDev.id == effectiveDevice.id) {
                                    _currentDevice.value = currentDev.copy(clientKey = newKey)
                                }
                            }
                        }
                    }
                )
            }
            activeController = controller

            controllerStateJob = scope.launch {
                controller.connectionState.collect { state ->
                    val prev = _connectionState.value
                    _connectionState.value = state
                    when (state) {
                        is ConnectionState.Connected -> {
                            autoReconnectJob?.cancel()
                            if (prev !is ConnectionState.Connected) {
                                flushOfflineQueue()
                            }
                        }
                        is ConnectionState.Disconnected, is ConnectionState.Error -> {
                            _keyboardSession.value = KeyboardSession(isActive = false)
                            if (!isManuallyDisconnected) {
                                startAutoReconnect()
                            }
                        }
                        is ConnectionState.PairingRequired -> {
                            autoReconnectJob?.cancel()
                        }
                        is ConnectionState.Connecting -> {}
                    }
                }
            }

            keyboardJob = scope.launch {
                controller.keyboardSession.collect { session ->
                    _keyboardSession.value = session
                }
            }

            controller.connect()
        }
    }

    private fun flushOfflineQueue() {
        val toSend = mutableListOf<Key>()
        synchronized(offlineLock) {
            val now = System.currentTimeMillis()
            while (offlineQueue.isNotEmpty()) {
                val item = offlineQueue.pollFirst() ?: break
                if (now - item.timestamp <= 2000L) {
                    toSend.add(item.key)
                }
            }
        }
        for (k in toSend) {
            activeController?.send(k)
        }
    }

    private fun startAutoReconnect() {
        if (isManuallyDisconnected || _currentDevice.value == null) return
        if (autoReconnectJob?.isActive == true) return
        autoReconnectJob = scope.launch {
            var backoffMs = 150L
            val maxBackoff = 4000L
            while (isActive && !isManuallyDisconnected) {
                val state = _connectionState.value
                if (state is ConnectionState.Connected || state is ConnectionState.PairingRequired) {
                    break
                }
                delay(backoffMs)
                if (!isActive || isManuallyDisconnected) break
                val currentState = _connectionState.value
                if (currentState is ConnectionState.Disconnected || currentState is ConnectionState.Error) {
                    Log.d(TAG, "Attempting auto-reconnect with backoff $backoffMs ms")
                    activeController?.connect()
                }
                backoffMs = (backoffMs * 2).coerceAtMost(maxBackoff)
            }
        }
    }

    fun submitPairingCode(code: String) {
        activeController?.submitPairingCode(code)
    }

    fun triggerPairing() {
        val controller = activeController
        if (controller != null) {
            controller.triggerPairing()
        } else {
            _currentDevice.value?.let { selectDevice(it) }
        }
    }

    fun onResume() {
        if (isManuallyDisconnected) return
        val state = _connectionState.value
        if (state is ConnectionState.Disconnected || state is ConnectionState.Error) {
            autoReconnectJob?.cancel()
            activeController?.let {
                scope.launch { it.connect() }
            }
        }
    }

    suspend fun forgetDevice(device: TvDevice) {
        storage.removeDevice(device.id)
        val current = _currentDevice.value
        if (current != null && (current.id == device.id || current.ip == device.ip)) {
            disconnect()
            _currentDevice.value = null
        }
    }

    fun disconnect() {
        isManuallyDisconnected = true
        selectJob?.cancel()
        autoReconnectJob?.cancel()
        controllerStateJob?.cancel()
        keyboardJob?.cancel()
        activeController?.disconnect()
        activeController = null
        _connectionState.value = ConnectionState.Disconnected
        _keyboardSession.value = KeyboardSession(isActive = false)
    }

    fun shutdown() {
        disconnect()
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {}
        networkCallback = null
    }

    companion object {
        private const val TAG = "RemoteManager"
    }
}
