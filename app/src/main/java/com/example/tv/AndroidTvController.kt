package com.example.tv

import android.util.Log
import com.example.model.ConnectionState
import com.example.model.Key
import com.example.model.KeyboardInputType
import com.example.model.KeyboardSession
import com.example.model.TvBrand
import com.example.model.TvDevice
import com.example.storage.TvStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

class AndroidTvController(
    private val device: TvDevice,
    private val storage: TvStorage,
    private val onClientKeyUpdated: (String) -> Unit = {}
) : TvController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _keyboardSession = MutableStateFlow(KeyboardSession())
    override val keyboardSession: StateFlow<KeyboardSession> = _keyboardSession.asStateFlow()

    internal val imeCounter = AtomicInteger(0)
    internal val fieldCounter = AtomicInteger(0)
    private val keyboardSessionId = AtomicInteger(1)

    @Volatile
    private var trackedTvText: String = ""

    @Volatile
    private var tvConfirmedText: String = ""

    @Volatile
    internal var hasConfirmedImeSession: Boolean = false

    @Volatile
    private var negotiatedFeatures: Int = ProtobufWire.FEATURES_FULL

    @Volatile
    private var hasSentConfigure: Boolean = false

    @Volatile
    private var hasSentSetActive: Boolean = false

    @Volatile
    private var isPreviouslyPaired: Boolean = !device.clientKey.isNullOrBlank()

    @Volatile
    private var consecutiveCertAlertCount: Int = 0

    @Volatile
    private var lastLocalEditAtMs: Long = 0L

    @Volatile
    private var lastFieldCounter: Int = -1

    @Volatile
    private var hasLocalEditsInSession: Boolean = false

    @Volatile
    private var pendingCommandSocket: SSLSocket? = null
    @Volatile
    private var commandSocket: SSLSocket? = null
    private var commandOut: OutputStream? = null
    private var commandIn: InputStream? = null
    private var readJob: Job? = null
    private var pairingJob: Job? = null

    // For pairing channel
    private var pairingSocket: SSLSocket? = null
    private var pairingOut: OutputStream? = null
    private var pairingIn: InputStream? = null
    private var clientCert: X509Certificate? = null
    private var serverCert: X509Certificate? = null
    private var sslContext: SSLContext? = null

    @Volatile
    private var isDisposed = false

    internal enum class ConnectFailureAction {
        START_PAIRING,
        RECONNECT_SILENTLY
    }

    override suspend fun connect() {
        if (isDisposed) return
        if (_connectionState.value is ConnectionState.Connecting ||
            _connectionState.value is ConnectionState.Connected ||
            _connectionState.value is ConnectionState.PairingRequired
        ) {
            return
        }
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) {
            _connectionState.value = ConnectionState.Error(
                "Cannot connect to local device IP (${device.ip}). Please select your TV from the device list."
            )
            return
        }
        _connectionState.value = ConnectionState.Connecting
        try {
            val (sslCtx, cert) = AndroidTvCertificateHelper.getOrCreateSslContext(storage)
            if (isDisposed) return
            this.sslContext = sslCtx
            this.clientCert = cert

            try {
                tryConnectCommandChannel(sslCtx)
            } catch (firstErr: Exception) {
                if (isDisposed) return
                // When rapidly switching between TVs, Android TV's single-slot TLS listener
                // may take ~200ms to release the prior socket; do 1 quick retry for paired TVs.
                if (isPreviouslyPaired && !isExplicitCertRejection(firstErr)) {
                    Log.w(TAG, "Paired TV quick retry after transient failure: ${firstErr.message}")
                    delay(250L)
                    if (isDisposed) return
                    tryConnectCommandChannel(sslCtx)
                } else {
                    throw firstErr
                }
            }
            consecutiveCertAlertCount = 0
        } catch (e: Exception) {
            if (isDisposed) return
            Log.w(TAG, "Command port 6466 connect failed (${e.javaClass.simpleName}: ${e.message})")

            val certAlert = isExplicitCertRejection(e)
            if (certAlert) {
                consecutiveCertAlertCount++
            } else {
                consecutiveCertAlertCount = 0
            }

            if (isPreviouslyPaired) {
                // Paired TVs stay paired permanently: never enter pairing on timeouts, EOF, resets, or port 6467 probes.
                // Only re-pair if the TV itself sends two consecutive explicit TLS certificate rejection alerts.
                if (certAlert && consecutiveCertAlertCount >= 2) {
                    Log.w(TAG, "Previously paired TV explicitly rejected client certificate twice; starting re-pairing.")
                    consecutiveCertAlertCount = 0
                    startPairing()
                } else {
                    _connectionState.value = ConnectionState.Disconnected
                }
                return
            }

            val action = classifyUnpairedConnectFailure(e) {
                probePortQuick(device.ip, 6467, 1500)
            }
            if (action == ConnectFailureAction.START_PAIRING) {
                Log.i(TAG, "Unpaired TV requires pairing on port 6467.")
                startPairing()
            } else {
                Log.i(TAG, "Android TV unreachable (${e.message}). Waiting for reconnect.")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    internal fun classifyUnpairedConnectFailure(
        e: Exception,
        isPairingPortOpen: () -> Boolean
    ): ConnectFailureAction {
        if (isExplicitCertRejection(e)) {
            return ConnectFailureAction.START_PAIRING
        }
        if (isTransientNetworkOrTimeout(e)) {
            val hasConnectRefused = generateSequence<Throwable>(e) { it.cause }.any { cause ->
                cause is ConnectException ||
                    cause.message?.contains("ECONNREFUSED", ignoreCase = true) == true ||
                    cause.message?.contains("Connection refused", ignoreCase = true) == true
            }
            return if (hasConnectRefused && isPairingPortOpen()) {
                ConnectFailureAction.START_PAIRING
            } else {
                ConnectFailureAction.RECONNECT_SILENTLY
            }
        }
        return if (e is SSLHandshakeException || e is SSLException) {
            ConnectFailureAction.START_PAIRING
        } else {
            ConnectFailureAction.RECONNECT_SILENTLY
        }
    }

    internal fun isExplicitCertRejection(e: Throwable): Boolean {
        if (isTransientNetworkOrTimeout(e)) return false
        val chain = generateSequence(e) { it.cause }.toList()
        return chain.any { t ->
            val msg = t.message.orEmpty()
            msg.contains("bad_certificate", ignoreCase = true) ||
                msg.contains("certificate_unknown", ignoreCase = true) ||
                msg.contains("unknown_ca", ignoreCase = true) ||
                msg.contains("certificate_revoked", ignoreCase = true) ||
                msg.contains("certificate_expired", ignoreCase = true) ||
                msg.contains("unsupported_certificate", ignoreCase = true) ||
                msg.contains("access_denied", ignoreCase = true) ||
                msg.contains("peer not authenticated", ignoreCase = true)
        }
    }

    internal fun isTransientNetworkOrTimeout(e: Throwable): Boolean {
        val chain = generateSequence(e) { it.cause }.toList()
        return chain.any { t ->
            if (t is SocketTimeoutException ||
                t is EOFException ||
                t is ConnectException ||
                t is NoRouteToHostException ||
                t is UnknownHostException
            ) {
                return@any true
            }
            val msg = t.message.orEmpty()
            msg.contains("timed out", ignoreCase = true) ||
                msg.contains("Connection reset", ignoreCase = true) ||
                msg.contains("Connection closed", ignoreCase = true) ||
                msg.contains("closed by peer", ignoreCase = true) ||
                msg.contains("Connection refused", ignoreCase = true) ||
                msg.contains("ECONNREFUSED", ignoreCase = true) ||
                msg.contains("ECONNRESET", ignoreCase = true) ||
                msg.contains("ECONNABORTED", ignoreCase = true) ||
                msg.contains("ENETUNREACH", ignoreCase = true) ||
                msg.contains("Software caused connection abort", ignoreCase = true) ||
                msg.contains("Broken pipe", ignoreCase = true) ||
                msg.contains("EPIPE", ignoreCase = true) ||
                msg.contains("Socket closed", ignoreCase = true) ||
                msg.contains("handshake aborted", ignoreCase = true)
        }
    }

    private fun probePortQuick(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            java.net.Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun tryConnectCommandChannel(sslCtx: SSLContext) {
        readJob?.cancel()
        readJob = null
        try {
            pendingCommandSocket?.close()
        } catch (_: Exception) {}
        pendingCommandSocket = null
        try {
            commandSocket?.close()
        } catch (_: Exception) {}
        commandSocket = null
        commandOut = null
        commandIn = null

        val socket = sslCtx.socketFactory.createSocket() as SSLSocket
        pendingCommandSocket = socket
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.connect(InetSocketAddress(device.ip, 6466), 3000)
            if (isDisposed) {
                try { socket.close() } catch (_: Exception) {}
                return
            }
            socket.soTimeout = 8000
            socket.startHandshake()
            if (isDisposed) {
                try { socket.close() } catch (_: Exception) {}
                return
            }
            // FEATURE_PING(1) triggers ~5s TV keepalive pings; 45s timeout avoids transient Wi-Fi stalls
            socket.soTimeout = 45000
        } catch (e: Exception) {
            if (e is SSLException) {
                try { socket.session?.invalidate() } catch (_: Exception) {}
            }
            try { socket.close() } catch (_: Exception) {}
            if (pendingCommandSocket === socket) {
                pendingCommandSocket = null
            }
            throw e
        }

        if (isDisposed) {
            try { socket.close() } catch (_: Exception) {}
            pendingCommandSocket = null
            return
        }
        pendingCommandSocket = null
        commandSocket = socket
        commandOut = socket.outputStream
        commandIn = socket.inputStream

        imeCounter.set(0)
        fieldCounter.set(0)
        negotiatedFeatures = ProtobufWire.FEATURES_FULL
        hasSentConfigure = true
        hasSentSetActive = false
        closeKeyboardSession()

        // Mark paired on successful TLS mutual-auth handshake to port 6466
        if (!isPreviouslyPaired) {
            isPreviouslyPaired = true
            onClientKeyUpdated("paired")
        }

        // Send initial RemoteConfigure (TV replies with its RemoteConfigure, then we send RemoteSetActive)
        val configMsg = ProtobufWire.encodeRemoteConfigure(features = ProtobufWire.FEATURES_FULL)
        synchronized(commandOut!!) {
            ProtobufWire.writeFramedMessage(commandOut!!, configMsg)
        }

        _connectionState.value = ConnectionState.Connected
        startReadLoop()
    }

    private fun startReadLoop() {
        readJob?.cancel()
        readJob = scope.launch {
            val input = commandIn ?: return@launch
            val out = commandOut ?: return@launch
            val socketRef = commandSocket
            try {
                while (isActive && !isDisposed) {
                    val frame = ProtobufWire.readFramedMessage(input)
                    handleCommandFrame(frame, out)
                }
            } catch (e: Exception) {
                if (isActive && !isDisposed && socketRef === commandSocket) {
                    Log.w(TAG, "Command stream closed: ${e.message}")
                    commandSocket = null
                    commandOut = null
                    commandIn = null
                    _connectionState.value = ConnectionState.Disconnected
                    closeKeyboardSession()
                }
            } finally {
                try {
                    socketRef?.close()
                } catch (_: Exception) {}
            }
        }
    }

    internal fun handleCommandFrame(frame: ByteArray, out: OutputStream) {
        var i = 0
        while (i < frame.size) {
            var tag = 0L
            var tagShift = 0
            while (i < frame.size && tagShift < 64) {
                val b = frame[i++].toInt() and 0xFF
                tag = tag or ((b and 0x7F).toLong() shl tagShift)
                if (b and 0x80 == 0) break
                tagShift += 7
            }
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()

            if (wireType == 0) { // Varint
                var shift = 0
                while (i < frame.size && shift < 64) {
                    val b = frame[i++].toInt() and 0xFF
                    if (b and 0x80 == 0) break
                    shift += 7
                }
            } else if (wireType == 2) { // Length-delimited
                var len = 0
                var shift = 0
                while (i < frame.size && shift < 32) {
                    val b = frame[i++].toInt() and 0xFF
                    len = len or ((b and 0x7F) shl shift)
                    if (b and 0x80 == 0) break
                    shift += 7
                }

                if (len < 0 || i + len > frame.size) {
                    break
                }

                if (fieldNum == 1) { // remote_configure
                    val cfgBytes = frame.copyOfRange(i, i + len)
                    val tvCode1 = parseRemoteConfigureFeatures(cfgBytes)
                    val negotiated = if (tvCode1 > 0) (tvCode1 and ProtobufWire.FEATURES_FULL) else ProtobufWire.FEATURES_FULL
                    negotiatedFeatures = if (negotiated > 0) negotiated else ProtobufWire.FEATURES_FULL
                    Log.d(TAG, "TV remote_configure received (tvFeatures=$tvCode1, negotiated=$negotiatedFeatures)")

                    synchronized(out) {
                        if (!hasSentConfigure) {
                            hasSentConfigure = true
                            ProtobufWire.writeFramedMessage(
                                out,
                                ProtobufWire.encodeRemoteConfigure(features = negotiatedFeatures)
                            )
                        }
                        if (!hasSentSetActive) {
                            hasSentSetActive = true
                            ProtobufWire.writeFramedMessage(
                                out,
                                ProtobufWire.encodeRemoteSetActive(negotiatedFeatures)
                            )
                        }
                    }
                } else if (fieldNum == 2) { // remote_set_active
                    synchronized(out) {
                        if (!hasSentSetActive) {
                            hasSentSetActive = true
                            ProtobufWire.writeFramedMessage(
                                out,
                                ProtobufWire.encodeRemoteSetActive(negotiatedFeatures)
                            )
                        }
                    }
                } else if (fieldNum == 8) { // remote_ping_request
                    val pingData = frame.copyOfRange(i, i + len)
                    val val1 = parsePingRequestVal(pingData)
                    val resp = ProtobufWire.encodeRemotePingResponse(val1)
                    synchronized(out) {
                        ProtobufWire.writeFramedMessage(out, resp)
                    }
                } else if (fieldNum == 20) { // remote_ime_key_inject
                    val data = frame.copyOfRange(i, i + len)
                    parseImeKeyInject(data)
                } else if (fieldNum == 21) { // remote_ime_batch_edit
                    val data = frame.copyOfRange(i, i + len)
                    parseImeBatchEdit(data)
                } else if (fieldNum == 22) { // remote_ime_show_request
                    val imeData = frame.copyOfRange(i, i + len)
                    parseImeShowRequest(imeData)
                } else if (fieldNum == 40) { // remote_start
                    Log.d(TAG, "TV remote_start received")
                }
                i += len
            } else if (wireType == 1) {
                i += 8
            } else if (wireType == 5) {
                i += 4
            } else {
                break
            }
        }
    }

    private fun parseRemoteConfigureFeatures(data: ByteArray): Int {
        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val (v, afterVal) = readVarintFromArray(data, idx)
                    idx = afterVal
                    if (fieldNum == 1) return v.toInt()
                }
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len < 0 || idx + len > data.size) break
                    idx += len
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }
        return ProtobufWire.FEATURES_FULL
    }

    private fun parsePingRequestVal(data: ByteArray): Int {
        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val (v, afterVal) = readVarintFromArray(data, idx)
                    idx = afterVal
                    if (fieldNum == 1) return v.toInt()
                }
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len < 0 || idx + len > data.size) break
                    idx += len
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }
        return 1
    }

    private fun readVarintFromArray(data: ByteArray, startIdx: Int): Pair<Long, Int> {
        var idx = startIdx
        var v = 0L
        var shift = 0
        while (idx < data.size && shift < 64) {
            val b = data[idx++].toInt() and 0xFF
            v = v or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        return Pair(v, idx)
    }

    private data class ParsedAppInfo(
        val counter: Int?,
        val label: String?
    )

    internal fun parseImeKeyInject(data: ByteArray) {
        var appInfo: ParsedAppInfo? = null
        var statusBytes: ByteArray? = null

        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> idx = readVarintFromArray(data, idx).second
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len >= 0 && idx + len <= data.size) {
                        if (fieldNum == 1) { // app_info (RemoteAppInfo)
                            appInfo = parseAppInfo(data.copyOfRange(idx, idx + len))
                        } else if (fieldNum == 2) { // text_field_status (RemoteTextFieldStatus)
                            statusBytes = data.copyOfRange(idx, idx + len)
                        }
                        idx += len
                    } else {
                        break
                    }
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }

        // CRITICAL: RemoteAppInfo.counter (field 1) is the TV's current ime_counter.
        appInfo?.counter?.let { parsedCounter ->
            imeCounter.set(parsedCounter)
        }

        if (statusBytes != null) {
            parseTextFieldStatus(
                data = statusBytes,
                isOpen = true,
                fallbackLabel = appInfo?.label,
                allowOpenNewSession = true
            )
        }
    }

    private fun parseAppInfo(data: ByteArray): ParsedAppInfo {
        var counter: Int? = null
        var label: String? = null
        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val (v, afterVal) = readVarintFromArray(data, idx)
                    idx = afterVal
                    if (fieldNum == 1) {
                        counter = v.toInt()
                    }
                }
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len >= 0 && idx + len <= data.size) {
                        if (fieldNum == 10) {
                            label = String(data, idx, len, Charsets.UTF_8).takeIf { it.isNotBlank() }
                        }
                        idx += len
                    } else {
                        break
                    }
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }
        return ParsedAppInfo(counter = counter, label = label)
    }

    internal fun parseImeBatchEdit(data: ByteArray) {
        var parsedIme: Int? = null
        var parsedField: Int? = null
        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val (v, afterVal) = readVarintFromArray(data, idx)
                    idx = afterVal
                    if (fieldNum == 1) parsedIme = v.toInt()
                    if (fieldNum == 2) parsedField = v.toInt()
                }
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val l = lenLong.toInt()
                    idx = afterLen
                    if (l >= 0 && idx + l <= data.size) {
                        idx += l
                    } else {
                        break
                    }
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }
        // Only advance counters if non-zero so stale/empty batch echoes never overwrite valid IME counters
        if (parsedIme != null && parsedIme > 0) {
            imeCounter.set(parsedIme)
        }
        if (parsedField != null && parsedField > 0) {
            fieldCounter.set(parsedField)
            hasConfirmedImeSession = true
        }
    }

    internal fun parseImeShowRequest(data: ByteArray) {
        var statusBytes: ByteArray? = null

        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> idx = readVarintFromArray(data, idx).second
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len >= 0 && idx + len <= data.size) {
                        if (fieldNum == 2 || fieldNum == 1) {
                            statusBytes = data.copyOfRange(idx, idx + len)
                        }
                        idx += len
                    } else {
                        break
                    }
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }

        if (statusBytes != null) {
            parseTextFieldStatus(statusBytes, isOpen = true, allowOpenNewSession = true)
        } else {
            closeKeyboardSession()
        }
    }

    private fun closeKeyboardSession() {
        trackedTvText = ""
        tvConfirmedText = ""
        hasConfirmedImeSession = false
        lastFieldCounter = -1
        lastLocalEditAtMs = 0L
        hasLocalEditsInSession = false
        _keyboardSession.value = KeyboardSession(isActive = false)
    }

    private fun parseTextFieldStatus(
        data: ByteArray,
        isOpen: Boolean,
        fallbackLabel: String? = null,
        allowOpenNewSession: Boolean = true
    ) {
        if (!isOpen) {
            closeKeyboardSession()
            return
        }
        var text = ""
        var label = fallbackLabel ?: "Google TV Keyboard"
        var counterVal = 0
        var startPos = 0
        var endPos = 0
        var hasStart = false
        var hasEnd = false
        var inputTypeFlags = 0

        var idx = 0
        while (idx < data.size) {
            val (tag, nextIdx) = readVarintFromArray(data, idx)
            idx = nextIdx
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            when (wireType) {
                0 -> {
                    val (v, afterVal) = readVarintFromArray(data, idx)
                    idx = afterVal
                    when (fieldNum) {
                        1 -> counterVal = v.toInt()
                        3 -> { startPos = v.toInt(); hasStart = true }
                        4 -> { endPos = v.toInt(); hasEnd = true }
                        5 -> inputTypeFlags = v.toInt()
                    }
                }
                2 -> {
                    val (lenLong, afterLen) = readVarintFromArray(data, idx)
                    val len = lenLong.toInt()
                    idx = afterLen
                    if (len >= 0 && idx + len <= data.size) {
                        if (fieldNum == 2) { // value
                            text = String(data, idx, len, Charsets.UTF_8)
                        } else if (fieldNum == 6) { // label
                            val parsedLabel = String(data, idx, len, Charsets.UTF_8).trim()
                            if (parsedLabel.isNotEmpty()) {
                                label = parsedLabel
                            }
                        }
                        idx += len
                    } else {
                        break
                    }
                }
                1 -> idx += 8
                5 -> idx += 4
                else -> break
            }
        }

        // Negative selection (-1) means no active text cursor / IME closed
        if ((hasStart && startPos < 0) || (hasEnd && endPos < 0)) {
            closeKeyboardSession()
            return
        }

        fieldCounter.set(counterVal)
        hasConfirmedImeSession = true
        tvConfirmedText = text

        val prev = _keyboardSession.value
        val wasActive = prev.isActive
        if (!wasActive && !allowOpenNewSession) {
            return
        }

        val isPassword = computeIsPassword(inputTypeFlags)
        val mappedInputType = computeInputType(inputTypeFlags, label)
        val recentlyTypedLocally = (System.currentTimeMillis() - lastLocalEditAtMs) < 1500L
        val isEchoOfLocalText = text == trackedTvText ||
            (recentlyTypedLocally && (text.isEmpty() || trackedTvText.startsWith(text)))

        val isNewField = when {
            !wasActive -> true
            isPassword != prev.isPassword -> true
            mappedInputType != prev.inputType -> true
            label != prev.label && !recentlyTypedLocally -> true
            isPassword && prev.isPassword -> false
            isEchoOfLocalText -> false
            recentlyTypedLocally -> false
            counterVal != lastFieldCounter && text != trackedTvText -> true
            else -> false
        }

        lastFieldCounter = counterVal

        if (!isNewField && (recentlyTypedLocally || hasLocalEditsInSession)) {
            return
        }

        trackedTvText = text
        val sessionId = if (isNewField) {
            hasLocalEditsInSession = false
            keyboardSessionId.getAndIncrement().toLong()
        } else {
            prev.sessionId
        }

        _keyboardSession.value = KeyboardSession(
            isActive = true,
            initialText = text,
            label = label,
            isPassword = isPassword,
            inputType = mappedInputType,
            existingTextLength = text.length,
            sessionId = sessionId
        )
    }

    private fun computeIsPassword(inputType: Int): Boolean {
        val typeClass = inputType and 0x0F
        val variation = inputType and 0xFF0
        return (typeClass == 1 && (variation == 0x80 || variation == 0x90 || variation == 0xE0)) ||
            (typeClass == 2 && variation == 0x10)
    }

    private fun computeInputType(inputType: Int, label: String): KeyboardInputType {
        val typeClass = inputType and 0x0F
        val variation = inputType and 0xFF0
        return when {
            typeClass == 2 || typeClass == 3 -> KeyboardInputType.NUMBER
            typeClass == 1 && variation == 0x10 -> KeyboardInputType.URL
            typeClass == 1 && (variation == 0x20 || variation == 0xD0) -> KeyboardInputType.EMAIL
            label.contains("search", ignoreCase = true) -> KeyboardInputType.SEARCH
            else -> KeyboardInputType.TEXT
        }
    }

    override fun triggerPairing() {
        startPairing()
    }

    fun startPairing() {
        pairingJob?.cancel()
        try {
            pairingSocket?.close()
        } catch (_: Exception) {}
        pairingSocket = null
        pairingOut = null
        pairingIn = null

        pairingJob = scope.launch {
            try {
                _connectionState.value = ConnectionState.Connecting
                val sslCtx = sslContext ?: AndroidTvCertificateHelper.getOrCreateSslContext(storage).first.also {
                    sslContext = it
                }
                val socket = sslCtx.socketFactory.createSocket() as SSLSocket
                socket.tcpNoDelay = true
                socket.soTimeout = 12000
                socket.connect(InetSocketAddress(device.ip, 6467), 5000)
                socket.startHandshake()

                val peerCerts = socket.session.peerCertificates
                if (peerCerts.isNotEmpty() && peerCerts[0] is X509Certificate) {
                    serverCert = peerCerts[0] as X509Certificate
                } else {
                    throw IllegalStateException("No TV certificate received during TLS handshake")
                }

                pairingSocket = socket
                pairingOut = socket.outputStream
                pairingIn = socket.inputStream

                // 1. Send PairingRequest
                ProtobufWire.writeFramedMessage(pairingOut!!, ProtobufWire.encodePairingRequest(serviceName = "atvremote", clientName = "Tactile"))
                val ack1 = ProtobufWire.readFramedMessage(pairingIn!!)
                val status1 = ProtobufWire.parseOuterMessageStatus(ack1)
                if (status1 != 200) {
                    throw IllegalStateException("TV rejected pairing request with status $status1")
                }

                // 2. Send PairingOption
                ProtobufWire.writeFramedMessage(pairingOut!!, ProtobufWire.encodePairingOption())
                val ack2 = ProtobufWire.readFramedMessage(pairingIn!!)
                val status2 = ProtobufWire.parseOuterMessageStatus(ack2)
                if (status2 != 200) {
                    throw IllegalStateException("TV rejected pairing options with status $status2")
                }

                // 3. Send PairingConfiguration
                ProtobufWire.writeFramedMessage(pairingOut!!, ProtobufWire.encodePairingConfiguration())
                val ack3 = ProtobufWire.readFramedMessage(pairingIn!!)
                val status3 = ProtobufWire.parseOuterMessageStatus(ack3)
                if (status3 != 200) {
                    throw IllegalStateException("TV rejected pairing configuration with status $status3")
                }

                Log.d(TAG, "Pairing handshake successful. TV is now displaying 6-character code.")
                _connectionState.value = ConnectionState.PairingRequired(
                    prompt = "Enter 6-character code shown on TV",
                    brand = TvBrand.ANDROID_TV
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start pairing", e)
                try {
                    pairingSocket?.close()
                } catch (_: Exception) {}
                pairingSocket = null
                pairingOut = null
                pairingIn = null
                val userMsg = if (e is ConnectException || e.message?.contains("ECONNREFUSED", ignoreCase = true) == true) {
                    "Unable to connect to TV at ${device.ip} for pairing. Ensure the TV is on, connected to the same Wi-Fi, and Google TV remote is active."
                } else if (e is SocketTimeoutException) {
                    "Connection timed out reaching TV at ${device.ip}. Please verify the TV's IP address and Wi-Fi connection."
                } else {
                    "Pairing failed: ${e.message}"
                }
                _connectionState.value = ConnectionState.Error(userMsg)
            }
        }
    }

    override fun submitPairingCode(code: String) {
        scope.launch {
            val out = pairingOut
            val input = pairingIn
            if (out == null || input == null) {
                _connectionState.value = ConnectionState.Error("Pairing socket is not ready. Try scanning again.")
                return@launch
            }
            try {
                val cleanCode = code.replace(" ", "").replace("-", "").trim().uppercase()
                if (cleanCode.length != 6 || !cleanCode.matches(Regex("[0-9A-F]{6}"))) {
                    _connectionState.value = ConnectionState.Error("Code must be 6 hex characters (0-9, A-F)")
                    return@launch
                }

                val clientRsa = clientCert?.publicKey as? RSAPublicKey
                    ?: throw IllegalStateException("Client certificate does not contain an RSA public key")
                val serverRsa = serverCert?.publicKey as? RSAPublicKey
                    ?: throw IllegalStateException("Server certificate does not contain an RSA public key")

                // Android TV Remote v2 Polo protocol pairing secret computation
                val md = MessageDigest.getInstance("SHA-256")
                md.update(getModulusBytes(clientRsa.modulus))
                md.update(getExponentBytes(clientRsa.publicExponent))
                md.update(getModulusBytes(serverRsa.modulus))
                md.update(getExponentBytes(serverRsa.publicExponent))
                md.update(hexToByteArray(cleanCode.substring(2)))
                val hashResult = md.digest()

                val expectedFirstByte = cleanCode.substring(0, 2).toInt(16)
                val actualFirstByte = hashResult[0].toInt() and 0xFF
                if (actualFirstByte != expectedFirstByte) {
                    Log.w(TAG, "Pairing PIN verification mismatch: expected 0x${cleanCode.substring(0, 2)}, got 0x${Integer.toHexString(actualFirstByte)}")
                    _connectionState.value = ConnectionState.Error("Incorrect pairing code entered. Check your TV screen.")
                    return@launch
                }

                val secretMsg = ProtobufWire.encodePairingSecret(hashResult)
                ProtobufWire.writeFramedMessage(out, secretMsg)

                val secretAck = ProtobufWire.readFramedMessage(input)
                val status = ProtobufWire.parseOuterMessageStatus(secretAck)
                if (status != 200) {
                    throw IllegalStateException("Pairing secret rejected by TV with status $status")
                }

                Log.d(TAG, "Pairing secret accepted! Connecting to command channel on port 6466.")
                try {
                    pairingSocket?.close()
                } catch (_: Exception) {}
                pairingSocket = null
                pairingOut = null
                pairingIn = null

                // Permanently persist pairing status on this device & update RemoteManager immediately
                isPreviouslyPaired = true
                consecutiveCertAlertCount = 0
                storage.saveClientKey(device, "paired")
                onClientKeyUpdated("paired")

                _connectionState.value = ConnectionState.Connecting
                val sslCtx = sslContext ?: AndroidTvCertificateHelper.getOrCreateSslContext(storage).first
                val retryDelays = longArrayOf(450L, 450L, 750L, 1000L)
                var lastConnectError: Exception? = null
                var connected = false
                for (waitMs in retryDelays) {
                    if (isDisposed) return@launch
                    delay(waitMs)
                    try {
                        tryConnectCommandChannel(sslCtx)
                        connected = true
                        break
                    } catch (ce: Exception) {
                        lastConnectError = ce
                        Log.w(TAG, "Post-pairing 6466 connect retry: ${ce.message}")
                    }
                }
                if (!connected && !isDisposed) {
                    Log.w(TAG, "Post-pairing 6466 delayed readiness (${lastConnectError?.message}); auto-reconnect will finish connecting.")
                    _connectionState.value = ConnectionState.Disconnected
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error submitting pairing code", e)
                _connectionState.value = ConnectionState.Error("Wrong pairing code or timeout: ${e.message}")
            }
        }
    }

    private fun getModulusBytes(modulus: BigInteger): ByteArray {
        var hex = modulus.toString(16).uppercase()
        if (hex.length % 2 != 0) {
            hex = "0$hex"
        }
        return hexToByteArray(hex)
    }

    private fun getExponentBytes(exponent: BigInteger): ByteArray {
        var hex = exponent.toString(16).uppercase()
        if (hex.length % 2 != 0) {
            hex = "0$hex"
        }
        return hexToByteArray(hex)
    }

    private fun hexToByteArray(hex: String): ByteArray {
        val clean = hex.trim()
        val len = clean.length
        val data = ByteArray(len / 2)
        for (i in 0 until len step 2) {
            val h = Character.digit(clean[i], 16)
            val l = Character.digit(clean[i + 1], 16)
            data[i / 2] = ((h shl 4) or l).toByte()
        }
        return data
    }

    private fun keyCodeFor(key: Key): Int = when (key) {
        Key.UP -> 19       // KEYCODE_DPAD_UP
        Key.DOWN -> 20     // KEYCODE_DPAD_DOWN
        Key.LEFT -> 21     // KEYCODE_DPAD_LEFT
        Key.RIGHT -> 22    // KEYCODE_DPAD_RIGHT
        Key.OK -> 23       // KEYCODE_DPAD_CENTER
        Key.BACK -> 4      // KEYCODE_BACK
        Key.HOME -> 3      // KEYCODE_HOME
        Key.VOLUME_UP -> 24 // KEYCODE_VOLUME_UP
        Key.VOLUME_DOWN -> 25 // KEYCODE_VOLUME_DOWN
        Key.MUTE -> 164    // KEYCODE_VOLUME_MUTE
    }

    private fun sendKeyInject(keyCode: Int, direction: Int) {
        val out = commandOut ?: return
        val msg = ProtobufWire.encodeRemoteKeyInject(keyCode, direction = direction)
        synchronized(out) {
            try {
                ProtobufWire.writeFramedMessage(out, msg)
            } catch (e: Exception) {
                Log.w(TAG, "Error sending key to Android TV: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    override fun send(key: Key) {
        sendKeyInject(keyCodeFor(key), direction = 3) // SHORT
    }

    override fun sendKeyDown(key: Key) {
        if (key == Key.OK) {
            sendKeyInject(keyCodeFor(key), direction = 1) // START_LONG
        } else {
            send(key)
        }
    }

    override fun sendKeyUp(key: Key) {
        if (key == Key.OK) {
            sendKeyInject(keyCodeFor(key), direction = 2) // END_LONG
        }
    }

    override fun sendText(text: String) {
        val out = commandOut ?: return
        if (text.isEmpty()) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true
        val prevText = trackedTvText
        trackedTvText = prevText + text

        if (!hasConfirmedImeSession) {
            sendStringViaKeyCodes(out, text)
            return
        }

        val cursorPos = prevText.length
        val currentIme = imeCounter.get()
        val currentField = fieldCounter.get().coerceAtLeast(0)
        val batchEdit = ProtobufWire.encodeRemoteImeBatchEdit(
            start = cursorPos,
            end = cursorPos,
            value = text,
            imeCounter = currentIme,
            fieldCounter = currentField,
            insert = 0
        )
        synchronized(out) {
            try {
                ProtobufWire.writeFramedMessage(out, batchEdit)
            } catch (e: Exception) {
                Log.w(TAG, "Error sending IME text: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    override fun sendTextEdit(oldText: String, newText: String) {
        val out = commandOut ?: return
        if (oldText == newText) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true

        val prefix = TvController.commonPrefixLength(oldText, newText)
        val suffix = TvController.commonSuffixLength(oldText, newText, prefix)
        val replaceStart = prefix
        val replaceEnd = oldText.length - suffix
        val replacement = newText.substring(prefix, newText.length - suffix)
        trackedTvText = newText

        if (!hasConfirmedImeSession) {
            // Non-IME apps (e.g., YouTube / Netflix / manual keyboard without RemoteImeService)
            val deleteCount = oldText.length - prefix
            val addedTail = newText.substring(prefix)
            if (deleteCount > 0) {
                sendDelKeys(out, deleteCount)
            }
            if (addedTail.isNotEmpty()) {
                sendStringViaKeyCodes(out, addedTail)
            }
            return
        }

        // Single-char or short trailing backspace works uniformly across TV keyboards;
        // batch delete via IME for clearing larger ranges, and RemoteImeBatchEdit for insertions/replacements.
        if (suffix == 0 && replacement.isEmpty() && (replaceEnd - replaceStart) == 1) {
            sendDelKeys(out, 1)
            return
        }

        val currentIme = imeCounter.get()
        val currentField = fieldCounter.get().coerceAtLeast(0)
        val batchEdit = ProtobufWire.encodeRemoteImeBatchEdit(
            start = replaceStart,
            end = replaceEnd,
            value = replacement,
            imeCounter = currentIme,
            fieldCounter = currentField,
            insert = 0
        )
        synchronized(out) {
            try {
                ProtobufWire.writeFramedMessage(out, batchEdit)
            } catch (e: Exception) {
                Log.w(TAG, "Error sending IME batch edit: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    override fun commitText(oldText: String, newText: String) {
        val out = commandOut ?: return
        commitTextTo(out, oldText, newText, paceDelayMs = 20L, delDelayMs = 14L)
    }

    internal fun commitTextTo(
        out: OutputStream,
        oldText: String,
        newText: String,
        paceDelayMs: Long = 20L,
        delDelayMs: Long = 14L
    ) {
        if (oldText == newText) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true

        val prefix = TvController.commonPrefixLength(oldText, newText)
        val deleteCount = oldText.length - prefix
        val added = newText.substring(prefix)
        trackedTvText = newText

        val hasUnmappableChars = added.any { mapCharToKeyCode(it) == null }
        if (hasUnmappableChars && hasConfirmedImeSession) {
            val currentIme = imeCounter.get()
            val currentField = fieldCounter.get().coerceAtLeast(0)
            val batchEdit = ProtobufWire.encodeRemoteImeBatchEdit(
                start = prefix,
                end = oldText.length,
                value = added,
                imeCounter = currentIme,
                fieldCounter = currentField,
                insert = 0
            )
            synchronized(out) {
                try {
                    ProtobufWire.writeFramedMessage(out, batchEdit)
                } catch (e: Exception) {
                    Log.w(TAG, "Error committing Unicode IME text: ${e.message}")
                    _connectionState.value = ConnectionState.Disconnected
                }
            }
            return
        }

        // Standard ASCII text: RemoteKeyInject works reliably across all Android TV apps & keyboards
        if (deleteCount > 0) {
            sendDelKeys(out, deleteCount, delayMs = delDelayMs)
        }
        if (added.isNotEmpty()) {
            sendStringViaKeyCodes(out, added, charDelayMs = paceDelayMs, shiftDelayMs = (paceDelayMs / 2L).coerceAtMost(10L))
        }
    }

    private fun sendDelKeys(out: OutputStream, count: Int, delayMs: Long = 12L) {
        if (count <= 0) return
        synchronized(out) {
            try {
                repeat(count) { idx ->
                    val msg = ProtobufWire.encodeRemoteKeyInject(keyCode = 67, direction = 3)
                    ProtobufWire.writeFramedMessage(out, msg)
                    if (idx + 1 < count && delayMs > 0L) {
                        Thread.sleep(delayMs)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error sending backspace: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    private fun sendStringViaKeyCodes(
        out: OutputStream,
        text: String,
        charDelayMs: Long = 16L,
        shiftDelayMs: Long = 6L
    ) {
        if (text.isEmpty()) return
        synchronized(out) {
            try {
                for ((idx, ch) in text.withIndex()) {
                    val mapping = mapCharToKeyCode(ch) ?: continue
                    val (keyCode, needsShift) = mapping
                    if (needsShift) {
                        ProtobufWire.writeFramedMessage(out, ProtobufWire.encodeRemoteKeyInject(KEYCODE_SHIFT_LEFT, direction = 1))
                        if (shiftDelayMs > 0L) Thread.sleep(shiftDelayMs)
                    }
                    ProtobufWire.writeFramedMessage(out, ProtobufWire.encodeRemoteKeyInject(keyCode, direction = 3))
                    if (needsShift) {
                        if (shiftDelayMs > 0L) Thread.sleep(shiftDelayMs)
                        ProtobufWire.writeFramedMessage(out, ProtobufWire.encodeRemoteKeyInject(KEYCODE_SHIFT_LEFT, direction = 2))
                    }
                    if (idx + 1 < text.length && charDelayMs > 0L) {
                        Thread.sleep(charDelayMs)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error sending keycode text: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    internal fun mapCharToKeyCode(ch: Char): Pair<Int, Boolean>? = when (ch) {
        in 'a'..'z' -> (29 + (ch - 'a')) to false
        in 'A'..'Z' -> (29 + (ch - 'A')) to true
        in '0'..'9' -> (7 + (ch - '0')) to false
        ' ' -> 62 to false          // KEYCODE_SPACE
        '\n' -> 66 to false         // KEYCODE_ENTER
        ',' -> 55 to false          // KEYCODE_COMMA
        '.' -> 56 to false          // KEYCODE_PERIOD
        '-' -> 69 to false          // KEYCODE_MINUS
        '_' -> 69 to true
        '=' -> 70 to false          // KEYCODE_EQUALS
        '+' -> 81 to false          // KEYCODE_PLUS
        '/' -> 76 to false          // KEYCODE_SLASH
        '?' -> 76 to true
        '@' -> 77 to false          // KEYCODE_AT
        '\'' -> 75 to false         // KEYCODE_APOSTROPHE
        '"' -> 75 to true
        ';' -> 74 to false          // KEYCODE_SEMICOLON
        ':' -> 74 to true
        '\\' -> 73 to false         // KEYCODE_BACKSLASH
        '|' -> 73 to true
        '[' -> 71 to false          // KEYCODE_LEFT_BRACKET
        '{' -> 71 to true
        ']' -> 72 to false          // KEYCODE_RIGHT_BRACKET
        '}' -> 72 to true
        '`' -> 68 to false          // KEYCODE_GRAVE
        '~' -> 68 to true
        '!' -> 8 to true            // Shift + KEYCODE_1
        '#' -> 18 to false          // KEYCODE_POUND
        '$' -> 11 to true           // Shift + KEYCODE_4
        '%' -> 12 to true           // Shift + KEYCODE_5
        '^' -> 13 to true           // Shift + KEYCODE_6
        '&' -> 14 to true           // Shift + KEYCODE_7
        '*' -> 17 to false          // KEYCODE_STAR
        '(' -> 16 to true           // Shift + KEYCODE_9
        ')' -> 7 to true            // Shift + KEYCODE_0
        '<' -> 55 to true
        '>' -> 56 to true
        else -> null
    }

    override fun sendBackspace(count: Int) {
        val out = commandOut ?: return
        if (count <= 0) return
        lastLocalEditAtMs = System.currentTimeMillis()
        hasLocalEditsInSession = true
        if (trackedTvText.isNotEmpty()) {
            val keep = (trackedTvText.length - count).coerceAtLeast(0)
            trackedTvText = trackedTvText.substring(0, keep)
        }
        sendDelKeys(out, count)
    }

    override fun sendEnter() {
        val out = commandOut ?: return
        hasLocalEditsInSession = false
        // KEYCODE_ENTER = 66
        val msg = ProtobufWire.encodeRemoteKeyInject(keyCode = 66, direction = 3)
        synchronized(out) {
            try {
                ProtobufWire.writeFramedMessage(out, msg)
            } catch (e: Exception) {
                Log.w(TAG, "Error sending enter: ${e.message}")
                _connectionState.value = ConnectionState.Disconnected
            }
        }
    }

    override fun setKeyboardActive(active: Boolean) {
        _keyboardSession.value = _keyboardSession.value.copy(isActive = active)
    }

    override fun disconnect() {
        isDisposed = true
        pairingJob?.cancel()
        readJob?.cancel()
        try {
            pendingCommandSocket?.close()
            commandSocket?.close()
            pairingSocket?.close()
        } catch (_: Exception) {}
        pendingCommandSocket = null
        commandSocket = null
        commandOut = null
        commandIn = null
        pairingSocket = null
        pairingOut = null
        pairingIn = null
        hasConfirmedImeSession = false
        hasSentConfigure = false
        hasSentSetActive = false
        trackedTvText = ""
        tvConfirmedText = ""
        scope.cancel()
        _connectionState.value = ConnectionState.Disconnected
        _keyboardSession.value = KeyboardSession(isActive = false)
    }

    companion object {
        private const val TAG = "AndroidTvController"
        private const val KEYCODE_SHIFT_LEFT = 59
    }
}
