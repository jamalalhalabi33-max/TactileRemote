package com.example.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.example.model.TvBrand
import com.example.model.TvDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class TvDiscoveryManager(private val context: Context) {
    private val _discoveredDevices = MutableStateFlow<List<TvDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<TvDevice>> = _discoveredDevices.asStateFlow()

    private val seenDevices = ConcurrentHashMap<String, TvDevice>()
    private var scanJob: Job? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var nsdDiscoveryListener: NsdManager.DiscoveryListener? = null
    private val nsdLock = Any()
    private val resolveMutex = Mutex()
    private val resolveQueue = Channel<NsdServiceInfo>(capacity = 64)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val lifecycleDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val lifecycleScope = CoroutineScope(SupervisorJob() + lifecycleDispatcher)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .build()

    fun clearDiscovered() {
        seenDevices.clear()
        _discoveredDevices.value = emptyList()
    }

    fun startScanning(scope: CoroutineScope, clearPrevious: Boolean = false) {
        if (clearPrevious) {
            clearDiscovered()
        }
        scanJob?.cancel()
        scanJob = scope.launch(Dispatchers.IO) {
            stopScanningInternal()

            // Acquire Wi-Fi Multicast Lock off the main thread
            try {
                val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("tactile_discovery_multicast")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {}

            launch { processResolveQueue() }
            launch { runSsdpScan() }
            launch { runNsdDiscovery() }
            launch { runDirectMdnsQuery() }
        }
    }

    fun stopScanning() {
        scanJob?.cancel()
        scanJob = null
        lifecycleScope.launch {
            stopScanningInternal()
        }
    }

    private fun stopScanningInternal() {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        synchronized(nsdLock) {
            nsdDiscoveryListener?.let {
                try {
                    nsdManager?.stopServiceDiscovery(it)
                } catch (_: Exception) {}
            }
            nsdDiscoveryListener = null
        }

        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {}
        multicastLock = null
    }

    private suspend fun processResolveQueue() {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        for (serviceInfo in resolveQueue) {
            resolveMutex.withLock {
                try {
                    resolveServiceWithTimeout(nsdManager, serviceInfo)
                } catch (e: Exception) {
                    Log.w(TAG, "Resolve error: ${e.message}")
                }
            }
            delay(50) // Small yield between resolves to prevent Android NsdManager internal collision
        }
    }

    private suspend fun resolveServiceWithTimeout(nsdManager: NsdManager, serviceInfo: NsdServiceInfo) {
        withContext(Dispatchers.IO) {
            val resolved = withTimeoutOrNull(2500L) {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    resolveServiceApi34(nsdManager, serviceInfo)
                } else {
                    resolveServiceLegacy(nsdManager, serviceInfo)
                }
            } ?: return@withContext

            val rawHost = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val addrs = resolved.hostAddresses
                (addrs.firstOrNull { it is java.net.Inet4Address }
                    ?: addrs.firstOrNull { !it.isLinkLocalAddress }
                    ?: addrs.firstOrNull())?.hostAddress
            } else {
                legacyHostAddress(resolved)
            }

            if (!rawHost.isNullOrEmpty()) {
                val host = rawHost.substringBefore("%")
                if (host.startsWith("fe80", ignoreCase = true) || NetworkUtils.isSelfIp(host)) {
                    return@withContext
                }
                val attrs = try {
                    resolved.attributes
                } catch (_: Exception) {
                    null
                }
                val txtBt = attrs?.get("bt")?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
                val txtId = attrs?.get("id")?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
                val txtFn = attrs?.get("fn")?.let { String(it, Charsets.UTF_8).trim() }?.takeIf { it.isNotEmpty() }
                val stableUuid = txtBt ?: txtId

                val rawName = txtFn ?: resolved.serviceName.ifEmpty { "Android TV" }
                val cleanName = rawName
                    .replace("_androidtvremote2", "", ignoreCase = true)
                    .replace("._tcp", "", ignoreCase = true)
                    .replace(".local", "", ignoreCase = true)
                    .trim()
                    .ifEmpty { "Android TV" }

                emitDevice(
                    TvDevice(
                        id = "atv_$host",
                        name = cleanName,
                        ip = host,
                        brand = TvBrand.ANDROID_TV,
                        port = 6466,
                        uuid = stableUuid
                    )
                )
            }
        }
    }

    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private suspend fun resolveServiceApi34(
        nsdManager: NsdManager,
        serviceInfo: NsdServiceInfo
    ): NsdServiceInfo? = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(TAG, "ServiceInfoCallback registration failed for ${serviceInfo.serviceName}: $errorCode")
                if (finished.compareAndSet(false, true) && cont.isActive) {
                    cont.resumeWith(Result.success(null))
                }
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                if (updatedInfo.hostAddresses.isEmpty()) return
                if (finished.compareAndSet(false, true)) {
                    try {
                        nsdManager.unregisterServiceInfoCallback(this)
                    } catch (_: Exception) {}
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(updatedInfo))
                    }
                }
            }

            override fun onServiceLost() {}

            override fun onServiceInfoCallbackUnregistered() {}
        }

        cont.invokeOnCancellation {
            if (finished.compareAndSet(false, true)) {
                try {
                    nsdManager.unregisterServiceInfoCallback(callback)
                } catch (_: Exception) {}
            }
        }

        try {
            nsdManager.registerServiceInfoCallback(
                serviceInfo,
                java.util.concurrent.Executor { it.run() },
                callback
            )
        } catch (e: Exception) {
            if (finished.compareAndSet(false, true) && cont.isActive) {
                cont.resumeWith(Result.success(null))
            }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolveServiceLegacy(
        nsdManager: NsdManager,
        serviceInfo: NsdServiceInfo
    ): NsdServiceInfo? = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        try {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(service: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "Resolve failed for ${service.serviceName}: $errorCode")
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    if (cont.isActive) cont.resumeWith(Result.success(resolved))
                }
            })
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWith(Result.success(null))
        }
    }

    @Suppress("DEPRECATION")
    private fun legacyHostAddress(resolved: NsdServiceInfo): String? = resolved.host?.hostAddress

    private suspend fun runSsdpScan() = withContext(Dispatchers.IO) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 2500
                broadcast = true
                bind(InetSocketAddress(0))
            }

            val targets = listOf(
                "urn:lge-com:service:webos-second-screen:1",
                "urn:schemas-upnp-org:device:MediaRenderer:1",
                "ssdp:all"
            )

            launch {
                val broadcastAddresses = getBroadcastAddresses()
                for (attempt in 0 until 4) {
                    if (!isActive) break
                    for (st in targets) {
                        val ssdpMessage = "M-SEARCH * HTTP/1.1\r\n" +
                                "HOST: 239.255.255.250:1900\r\n" +
                                "MAN: \"ssdp:discover\"\r\n" +
                                "MX: 2\r\n" +
                                "ST: $st\r\n\r\n"
                        val ssdpBytes = ssdpMessage.toByteArray(Charsets.UTF_8)

                        try {
                            val packet = DatagramPacket(
                                ssdpBytes,
                                ssdpBytes.size,
                                InetAddress.getByName("239.255.255.250"),
                                1900
                            )
                            socket.send(packet)
                        } catch (_: Exception) {}

                        try {
                            val packet = DatagramPacket(
                                ssdpBytes,
                                ssdpBytes.size,
                                InetAddress.getByName("255.255.255.255"),
                                1900
                            )
                            socket.send(packet)
                        } catch (_: Exception) {}

                        for (bcast in broadcastAddresses) {
                            try {
                                val packet = DatagramPacket(ssdpBytes, ssdpBytes.size, bcast, 1900)
                                socket.send(packet)
                            } catch (_: Exception) {}
                        }
                    }
                    delay(600)
                }
            }

            val buffer = ByteArray(8192)
            val receivePacket = DatagramPacket(buffer, buffer.size)
            val startTime = System.currentTimeMillis()
            while (isActive && (System.currentTimeMillis() - startTime) < 14000) {
                try {
                    receivePacket.length = buffer.size
                    socket.receive(receivePacket)
                    val response = String(receivePacket.data, 0, receivePacket.length, Charsets.UTF_8)
                    val rawIp = receivePacket.address.hostAddress ?: continue
                    val ip = rawIp.substringBefore("%")
                    if (ip.startsWith("fe80", ignoreCase = true) || NetworkUtils.isSelfIp(ip)) continue

                    val isLg = response.contains("lge.com", ignoreCase = true) ||
                            response.contains("webOS", ignoreCase = true) ||
                            response.contains("LG Electronics", ignoreCase = true) ||
                            response.contains("LG Smart TV", ignoreCase = true) ||
                            response.contains("LG", ignoreCase = true)

                    if (isLg) {
                        var tvName = "LG webOS TV"
                        var locationUrl: String? = null
                        var ssdpUuid: String? = null
                        val lines = response.lines()
                        for (line in lines) {
                            val trimmed = line.trim()
                            if (trimmed.startsWith("DLNADeviceName.lge.com:", ignoreCase = true)) {
                                val name = trimmed.substringAfter(":").trim()
                                if (name.isNotEmpty()) tvName = decodeDeviceName(name)
                            } else if (trimmed.startsWith("LOCATION:", ignoreCase = true)) {
                                locationUrl = trimmed.substringAfter(":").trim()
                            } else if (trimmed.startsWith("USN:", ignoreCase = true)) {
                                val usnValue = trimmed.substringAfter(":").trim()
                                if (usnValue.startsWith("uuid:", ignoreCase = true)) {
                                    ssdpUuid = usnValue.substringAfter("uuid:", "")
                                        .substringBefore("::")
                                        .trim()
                                        .takeIf { it.isNotEmpty() }
                                }
                            }
                        }

                        emitDevice(
                            TvDevice(
                                id = "lg_$ip",
                                name = decodeDeviceName(tvName),
                                ip = ip,
                                brand = TvBrand.LG_WEBOS,
                                port = 3001,
                                uuid = ssdpUuid
                            )
                        )

                        if (locationUrl != null && tvName == "LG webOS TV") {
                            launch {
                                val resolvedName = fetchFriendlyNameFromXml(locationUrl)
                                if (resolvedName != null && resolvedName.isNotEmpty()) {
                                    emitDevice(
                                        TvDevice(
                                            id = "lg_$ip",
                                            name = decodeDeviceName(resolvedName),
                                            ip = ip,
                                            brand = TvBrand.LG_WEBOS,
                                            port = 3001,
                                            uuid = ssdpUuid
                                        )
                                    )
                                }
                            }
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                } catch (e: Exception) {
                    if (isActive) Log.w(TAG, "SSDP receive loop: ${e.message}")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "SSDP scan exception", e)
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {}
        }
    }

    private suspend fun fetchFriendlyNameFromXml(url: String): String? = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url(url).build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string() ?: return@withContext null
                if (body.contains("<friendlyName>", ignoreCase = true)) {
                    val raw = body.substringAfter("<friendlyName>").substringBefore("</friendlyName>").trim()
                    return@withContext decodeDeviceName(raw)
                }
            }
        } catch (_: Exception) {}
        null
    }

    private fun runNsdDiscovery() {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        synchronized(nsdLock) {
            nsdDiscoveryListener?.let { old ->
                try {
                    nsdManager.stopServiceDiscovery(old)
                } catch (_: Exception) {}
            }
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {
                    Log.d(TAG, "mDNS Discovery started for $regType")
                }

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    Log.d(TAG, "mDNS Service found: ${serviceInfo.serviceName}")
                    resolveQueue.trySend(serviceInfo)
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "Nsd startDiscovery failed: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
            nsdDiscoveryListener = listener
            try {
                nsdManager.discoverServices(
                    "_androidtvremote2._tcp",
                    NsdManager.PROTOCOL_DNS_SD,
                    listener
                )
            } catch (e: Exception) {
                Log.e(TAG, "Nsd discoverServices failed", e)
            }
        }
    }

    private suspend fun runDirectMdnsQuery() = withContext(Dispatchers.IO) {
        var mSocket: MulticastSocket? = null
        try {
            mSocket = try {
                MulticastSocket(5353).apply {
                    reuseAddress = true
                }
            } catch (_: Exception) {
                MulticastSocket().apply {
                    reuseAddress = true
                }
            }
            mSocket.soTimeout = 2500
            try {
                mSocket.joinGroup(InetAddress.getByName("224.0.0.251"))
            } catch (_: Exception) {}
            try {
                mSocket.loopbackMode = true
            } catch (_: Exception) {}

            val queryPacket = buildMdnsPtrQuery("_androidtvremote2._tcp.local")

            launch {
                val group = InetAddress.getByName("224.0.0.251")
                for (i in 0 until 3) {
                    if (!isActive) break
                    try {
                        val packet = DatagramPacket(queryPacket, queryPacket.size, group, 5353)
                        mSocket.send(packet)
                    } catch (_: Exception) {}
                    delay(800)
                }
            }

            val buf = ByteArray(4096)
            val packet = DatagramPacket(buf, buf.size)
            val start = System.currentTimeMillis()
            while (isActive && (System.currentTimeMillis() - start) < 10000) {
                try {
                    packet.length = buf.size
                    mSocket.receive(packet)
                    val rawIp = packet.address.hostAddress ?: continue
                    val ip = rawIp.substringBefore("%")
                    if (ip.startsWith("fe80", ignoreCase = true) || NetworkUtils.isSelfIp(ip)) continue

                    if (packet.length < 12 || (buf[2].toInt() and 0x80) == 0) continue
                    val data = buf.copyOf(packet.length)
                    val content = String(data, 0, packet.length, Charsets.ISO_8859_1)
                    if (content.contains("androidtvremote2", ignoreCase = true)) {
                        val tvName = extractMdnsInstanceName(data) ?: "Android TV"
                        emitDevice(
                            TvDevice(
                                id = "atv_$ip",
                                name = tvName,
                                ip = ip,
                                brand = TvBrand.ANDROID_TV,
                                port = 6466
                            )
                        )
                    }
                } catch (_: java.net.SocketTimeoutException) {
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {
        } finally {
            try {
                mSocket?.close()
            } catch (_: Exception) {}
        }
    }

    private fun buildMdnsPtrQuery(service: String): ByteArray {
        val bos = ByteArrayOutputStream()
        bos.write(byteArrayOf(0, 0, 0, 0))
        bos.write(byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0))
        for (part in service.split(".")) {
            if (part.isEmpty()) continue
            val b = part.toByteArray(Charsets.UTF_8)
            bos.write(b.size)
            bos.write(b)
        }
        bos.write(0)
        bos.write(byteArrayOf(0, 12, 0, 1))
        return bos.toByteArray()
    }

    private fun extractMdnsInstanceName(data: ByteArray): String? {
        val str = String(data, Charsets.UTF_8)
        val match = REGEX_MDNS_INSTANCE.find(str)
        return match?.groupValues?.get(1)?.trim()
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val list = mutableListOf<InetAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast != null) list.add(bcast)
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun normalizeName(name: String): String {
        return name
            .lowercase()
            .replace("_androidtvremote2", "")
            .replace("._tcp", "")
            .replace(".local", "")
            .replace(Regex("[^a-z0-9]"), "")
            .trim()
    }

    private fun emitDevice(device: TvDevice) {
        val cleanName = decodeDeviceName(device.name)
        val cleanDevice = device.copy(name = cleanName)

        if (cleanDevice.ip.startsWith("fe80", ignoreCase = true) || cleanDevice.ip.contains("%") || NetworkUtils.isSelfIp(cleanDevice.ip)) {
            return
        }

        val isNewIpv4 = !cleanDevice.ip.contains(":")
        val newNormName = normalizeName(cleanDevice.name)

        synchronized(seenDevices) {
            val existingByIp = seenDevices.values.firstOrNull { it.ip.equals(cleanDevice.ip, ignoreCase = true) }
            if (existingByIp != null) {
                val betterName = if ((existingByIp.name == "Android TV" || existingByIp.name == "LG webOS TV") &&
                    cleanDevice.name != "Android TV" && cleanDevice.name != "LG webOS TV") {
                    cleanDevice.name
                } else {
                    existingByIp.name
                }
                val mergedUuid = cleanDevice.uuid ?: existingByIp.uuid
                seenDevices[existingByIp.id] = cleanDevice.copy(
                    id = existingByIp.id,
                    name = betterName,
                    uuid = mergedUuid
                )
                _discoveredDevices.value = seenDevices.values.toList()
                return
            }

            val existingByName = seenDevices.values.firstOrNull { existing ->
                if (existing.brand != cleanDevice.brand) return@firstOrNull false
                val existNorm = normalizeName(existing.name)
                if (existNorm.isEmpty() || newNormName.isEmpty()) return@firstOrNull false
                existNorm == newNormName ||
                        (existNorm != "androidtv" && existNorm != "lgwebostv" &&
                                (existNorm.contains(newNormName) || newNormName.contains(existNorm)))
            }

            if (existingByName != null) {
                val existingIsIpv4 = !existingByName.ip.contains(":")
                if (isNewIpv4 && !existingIsIpv4) {
                    seenDevices.remove(existingByName.id)
                    seenDevices[cleanDevice.id] = cleanDevice
                } else if (!isNewIpv4 && existingIsIpv4) {
                    return
                } else {
                    if ((existingByName.name == "Android TV" || existingByName.name == "LG webOS TV") &&
                        cleanDevice.name != "Android TV" && cleanDevice.name != "LG webOS TV") {
                        seenDevices[existingByName.id] = existingByName.copy(name = cleanDevice.name)
                    }
                    return
                }
            } else {
                seenDevices[cleanDevice.id] = cleanDevice
            }

            _discoveredDevices.value = seenDevices.values.toList()
        }
    }

    suspend fun probeManualIp(rawInput: String): TvDevice? = withContext(Dispatchers.IO) {
        var clean = rawInput.trim()
        if (clean.startsWith("http://", ignoreCase = true)) clean = clean.substring(7)
        if (clean.startsWith("https://", ignoreCase = true)) clean = clean.substring(8)
        if (clean.startsWith("ws://", ignoreCase = true)) clean = clean.substring(5)
        if (clean.startsWith("wss://", ignoreCase = true)) clean = clean.substring(6)
        clean = clean.substringBefore(":").substringBefore("/").trim()
        if (clean.isEmpty()) return@withContext null

        coroutineScope {
            val atvCmdDeferred = async { probePort(clean, 6466, 2500) }
            val atvPairDeferred = async { probePort(clean, 6467, 2500) }
            val lgTlsDeferred = async { probePort(clean, 3001, 2500) }
            val lgWsDeferred = async { probePort(clean, 3000, 2500) }

            val atvCmd = atvCmdDeferred.await()
            val atvPair = atvPairDeferred.await()
            val lgTls = lgTlsDeferred.await()
            val lgWs = lgWsDeferred.await()

            val dev = when {
                atvCmd || atvPair -> TvDevice(
                    id = "atv_$clean",
                    name = "Android TV",
                    ip = clean,
                    brand = TvBrand.ANDROID_TV,
                    port = 6466
                )
                lgTls -> TvDevice(
                    id = "lg_$clean",
                    name = "LG webOS TV",
                    ip = clean,
                    brand = TvBrand.LG_WEBOS,
                    port = 3001
                )
                lgWs -> TvDevice(
                    id = "lg_$clean",
                    name = "LG webOS TV",
                    ip = clean,
                    brand = TvBrand.LG_WEBOS,
                    port = 3000
                )
                else -> null
            }
            if (dev != null) {
                emitDevice(dev)
            }
            dev
        }
    }

    private fun probePort(ip: String, port: Int, timeoutMs: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val TAG = "TvDiscoveryManager"

        private val REGEX_MDNS_INSTANCE = Regex("([a-zA-Z0-9 _-]{3,32})\\._androidtvremote2")
        private val REGEX_IP_BRACKETS = Regex("[\\(\\[]?\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b[\\)\\]]?")
        private val REGEX_TECH_PARENS = Regex("(?i)\\([\\w./ -]*(?:Linux|UPnP|webOS|HPND|DLNA)[\\w./ -]*\\)")
        private val REGEX_ANDROID_TV = Regex("(?i)\\b(?:Android-TV|Android_TV)(?:-[0-9a-fA-F]+)?\\b")
        private val REGEX_GOOGLE_TV = Regex("(?i)\\b(?:Google-TV|Google_TV)(?:-[0-9a-fA-F]+)?\\b")
        private val REGEX_CHROMECAST = Regex("(?i)\\bChromecast-[0-9a-fA-F]{4,}\\b")
        private val REGEX_BRAND_PAREN_HEX = Regex("(?i)\\b(Android TV|Google TV|LG webOS TV|LG TV|Chromecast)\\s*\\([0-9a-fA-F]+\\)")
        private val REGEX_BRAND_DASH_HEX = Regex("(?i)\\b(Android TV|Google TV|LG webOS TV|LG TV|Chromecast)\\s*-[0-9a-fA-F]+")
        private val REGEX_WHITESPACE = Regex("\\s+")

        fun decodeDeviceName(rawName: String): String {
            if (rawName.isEmpty()) return rawName
            var name = rawName
            if (name.contains('%')) {
                name = name
                    .replace("%5b", "[", ignoreCase = true)
                    .replace("%5d", "]", ignoreCase = true)
                    .replace("%20", " ")
                try {
                    if (name.contains('%')) {
                        name = java.net.URLDecoder.decode(name.replace("+", "%2B"), "UTF-8")
                    }
                } catch (_: Exception) {
                    name = name
                        .replace("%5b", "[", ignoreCase = true)
                        .replace("%5d", "]", ignoreCase = true)
                        .replace("%20", " ")
                }
            }

            name = name.replace(REGEX_IP_BRACKETS, "")
            name = name.replace(REGEX_TECH_PARENS, "")

            while (hasEnclosingBrackets(name)) {
                name = name.substring(1, name.length - 1).trim()
            }
            if (name.startsWith("[") && !name.contains("]")) {
                name = name.removePrefix("[").trim()
            }
            if (name.endsWith("]") && !name.contains("[")) {
                name = name.removeSuffix("]").trim()
            }

            name = name
                .replace(REGEX_ANDROID_TV, "Android TV")
                .replace(REGEX_GOOGLE_TV, "Google TV")
                .replace(REGEX_CHROMECAST, "Chromecast")
                .replace(REGEX_BRAND_PAREN_HEX, "$1")
                .replace(REGEX_BRAND_DASH_HEX, "$1")

            name = name.replace(REGEX_WHITESPACE, " ").trim()
            return name.ifEmpty { "LG webOS TV" }
        }

        private fun hasEnclosingBrackets(str: String): Boolean {
            if (!str.startsWith("[") || !str.endsWith("]") || str.length < 2) return false
            var depth = 0
            for (i in 0 until str.length) {
                when (str[i]) {
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0 && i < str.length - 1) {
                            return false
                        }
                    }
                }
            }
            return depth == 0
        }
    }
}
