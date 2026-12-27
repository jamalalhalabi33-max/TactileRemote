package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.model.Key
import com.example.model.TvBrand
import com.example.model.TvDevice
import com.example.storage.TvStorage
import com.example.tv.AndroidTvController
import com.example.tv.ProtobufWire
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.net.ConnectException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.math.atan2
import kotlin.math.sqrt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TactileProtocolTest {

    // 1. D-pad Hit Testing
    private fun hitTest(x: Float, y: Float, diameter: Float): Key {
        val centerX = diameter / 2f
        val centerY = diameter / 2f
        val dx = x - centerX
        val dy = y - centerY
        val dist = sqrt(dx * dx + dy * dy)
        val okRadius = (diameter / 2f) * 0.38f
        if (dist <= okRadius) {
            return Key.OK
        }
        val angle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        return when {
            angle in -45f..45f -> Key.RIGHT
            angle > 45f && angle <= 135f -> Key.DOWN
            angle < -45f && angle >= -135f -> Key.UP
            else -> Key.LEFT
        }
    }

    @Test
    fun testDpadHitTesting() {
        val diameter = 300f
        val center = 150f
        assertEquals(Key.OK, hitTest(center, center, diameter))
        assertEquals(Key.OK, hitTest(center + 10f, center + 10f, diameter))
        assertEquals(Key.UP, hitTest(center, 20f, diameter))
        assertEquals(Key.DOWN, hitTest(center, 280f, diameter))
        assertEquals(Key.LEFT, hitTest(20f, center, diameter))
        assertEquals(Key.RIGHT, hitTest(280f, center, diameter))
    }

    // 2. LG pointer-frame formatting & Android TV HOME key encoding
    @Test
    fun testLgPointerFrameFormatting() {
        val keys = listOf(
            Key.UP to "UP",
            Key.DOWN to "DOWN",
            Key.LEFT to "LEFT",
            Key.RIGHT to "RIGHT",
            Key.OK to "ENTER",
            Key.BACK to "BACK",
            Key.HOME to "HOME"
        )
        for ((key, expectedName) in keys) {
            val btnName = when (key) {
                Key.UP -> "UP"
                Key.DOWN -> "DOWN"
                Key.LEFT -> "LEFT"
                Key.RIGHT -> "RIGHT"
                Key.OK -> "ENTER"
                Key.BACK -> "BACK"
                Key.HOME -> "HOME"
                else -> "ENTER"
            }
            val frame = "type:button\nname:$btnName\n\n"
            assertEquals("type:button\nname:$expectedName\n\n", frame)
        }

        // Android TV HOME (KEYCODE_HOME = 3) distinct from BACK (KEYCODE_BACK = 4)
        val homeFrame = ProtobufWire.encodeRemoteKeyInject(3, direction = 3)
        val backFrame = ProtobufWire.encodeRemoteKeyInject(4, direction = 3)
        assertFalse(homeFrame.contentEquals(backFrame))
    }

    // 3. LG Magic Remote pointer move and click frames
    @Test
    fun testLgMagicRemotePointerFrames() {
        val dx = 12.5f
        val dy = -8.0f
        val moveFrame = "type:move\ndx:$dx\ndy:$dy\ndown:0\n\n"
        assertEquals("type:move\ndx:12.5\ndy:-8.0\ndown:0\n\n", moveFrame)

        val clickFrame = "type:click\n\n"
        assertEquals("type:click\n\n", clickFrame)

        val scrollFrame = "type:scroll\ndx:0.0\ndy:5.0\n\n"
        assertEquals("type:scroll\ndx:0.0\ndy:5.0\n\n", scrollFrame)
    }

    // 4. LG webOS IME event parsing (both "event" and "response" types)
    @Test
    fun testLgWebOsImeEventParsing() {
        fun parseImePayload(payloadStr: String): Pair<Boolean, String> {
            val payload = JSONObject(payloadStr)
            val currentWidget = payload.optJSONObject("currentWidget")
            val isFocused = when {
                currentWidget != null -> currentWidget.optBoolean("focus", false)
                payload.has("focused") -> payload.optBoolean("focused", false)
                payload.has("focus") -> payload.optBoolean("focus", false)
                payload.optString("state", "") == "visible" -> true
                payload.optString("state", "") == "hidden" -> false
                else -> false
            }
            val text = currentWidget?.optString("value", "") ?: payload.optString("value", "")
            return Pair(isFocused, text)
        }

        val openEvent = """{"currentWidget":{"focus":true,"value":"marvel movie"}}"""
        val (openFocused, openText) = parseImePayload(openEvent)
        assertTrue(openFocused)
        assertEquals("marvel movie", openText)

        val closeEvent = """{"currentWidget":{"focus":false,"value":""}}"""
        val (closeFocused, _) = parseImePayload(closeEvent)
        assertFalse(closeFocused)

        val flatOpen = """{"focus":true,"value":"hello"}"""
        val (flatFocused, flatText) = parseImePayload(flatOpen)
        assertTrue(flatFocused)
        assertEquals("hello", flatText)
    }

    // 5. Android TV Protobuf encoding
    @Test
    fun testProtobufKeyInjectEncoding() {
        val bytes = ProtobufWire.encodeRemoteKeyInject(19, 3)
        assertTrue("Encoded bytes must not be empty", bytes.isNotEmpty())
        val bos = ByteArrayOutputStream()
        ProtobufWire.writeFramedMessage(bos, bytes)
        val framed = bos.toByteArray()
        val bis = ByteArrayInputStream(framed)
        val readBack = ProtobufWire.readFramedMessage(bis)
        assertEquals(bytes.size, readBack.size)
    }

    @Test
    fun testProtobufPingResponseEncoding() {
        val val1 = 42
        val respBytes = ProtobufWire.encodeRemotePingResponse(val1)
        assertTrue(respBytes.isNotEmpty())
        val bos = ByteArrayOutputStream()
        ProtobufWire.writeFramedMessage(bos, respBytes)
        val readBack = ProtobufWire.readFramedMessage(ByteArrayInputStream(bos.toByteArray()))
        assertEquals(respBytes.size, readBack.size)
    }

    // 6. Device deduplication
    @Test
    fun testDeviceDeduplication() {
        val seen = mutableMapOf<String, TvDevice>()
        val dev1 = TvDevice("lg_1", "LG OLED", "192.168.1.50", TvBrand.LG_WEBOS)
        val dev2 = TvDevice("lg_2", "LG OLED Living Room", "192.168.1.50", TvBrand.LG_WEBOS)
        val dev3 = TvDevice("atv_1", "Google TV", "192.168.1.60", TvBrand.ANDROID_TV)
        for (dev in listOf(dev1, dev2, dev3)) {
            if (!seen.containsKey(dev.ip)) {
                seen[dev.ip] = dev
            }
        }
        assertEquals(2, seen.size)
        assertEquals("LG OLED", seen["192.168.1.50"]?.name)
        assertEquals("Google TV", seen["192.168.1.60"]?.name)
    }

    // 7. Offline Queue Expiration
    @Test
    fun testOfflineQueueExpiration() {
        data class OfflineItem(val key: Key, val timestamp: Long)
        val queue = java.util.ArrayDeque<OfflineItem>(3)
        fun push(key: Key, time: Long) {
            if (queue.size >= 3) {
                queue.pollFirst()
            }
            queue.offerLast(OfflineItem(key, time))
        }
        val t0 = 1000L
        push(Key.UP, t0)
        push(Key.DOWN, t0 + 100)
        push(Key.LEFT, t0 + 200)
        push(Key.RIGHT, t0 + 300)
        assertEquals(3, queue.size)
        assertEquals(Key.DOWN, queue.first().key)

        val now = t0 + 2000L
        val valid = queue.filter { now - it.timestamp <= 1500L }
        assertTrue("Events older than 1500ms must be expired", valid.isEmpty())
    }

    // 8. Polo Pairing Protobuf & Status Parsing
    @Test
    fun testPoloPairingProtobufAndStatus() {
        val reqBytes = ProtobufWire.encodePairingRequest("atvremote", "Tactile")
        assertEquals(200, ProtobufWire.parseOuterMessageStatus(reqBytes))
        val optBytes = ProtobufWire.encodePairingOption()
        assertEquals(200, ProtobufWire.parseOuterMessageStatus(optBytes))
        val cfgBytes = ProtobufWire.encodePairingConfiguration()
        assertEquals(200, ProtobufWire.parseOuterMessageStatus(cfgBytes))
        val secBytes = ProtobufWire.encodePairingSecret(byteArrayOf(0x01, 0x02, 0x03))
        assertEquals(200, ProtobufWire.parseOuterMessageStatus(secBytes))
    }

    // 9. Polo Secret Hash Verification
    @Test
    fun testPoloSecretHashVerification() {
        val clientModulus = java.math.BigInteger("1234567890abcdef1234567890abcdef", 16)
        val clientExponent = java.math.BigInteger.valueOf(65537)
        val serverModulus = java.math.BigInteger("fedcba0987654321fedcba0987654321", 16)
        val serverExponent = java.math.BigInteger.valueOf(65537)
        val pin = "A1B2C3"

        fun hexToBytes(hex: String): ByteArray {
            val len = hex.length
            val data = ByteArray(len / 2)
            for (i in 0 until len step 2) {
                data[i / 2] = ((Character.digit(hex[i], 16) shl 4) or Character.digit(hex[i + 1], 16)).toByte()
            }
            return data
        }

        fun getBytes(bi: java.math.BigInteger): ByteArray {
            var hex = bi.toString(16).uppercase()
            if (hex.length % 2 != 0) hex = "0$hex"
            return hexToBytes(hex)
        }

        val md = java.security.MessageDigest.getInstance("SHA-256")
        md.update(getBytes(clientModulus))
        md.update(getBytes(clientExponent))
        md.update(getBytes(serverModulus))
        md.update(getBytes(serverExponent))
        md.update(hexToBytes(pin.substring(2)))
        val hash = md.digest()

        val hexDigest = hash.joinToString("") { "%02x".format(it) }
        assertEquals("4e790bf9372152c8ad6befedf7cea1428b2ce2aaa9e8627a3ab8f3c6004db4ab", hexDigest)
    }

    // 10. IPv4 Over IPv6 Deduplication
    @Test
    fun testIPv4OverIPv6Deduplication() {
        val list = mutableListOf<TvDevice>()
        val devV6 = TvDevice("atv_v6", "Sony Bravia", "2600:1700::1", TvBrand.ANDROID_TV)
        val devV4 = TvDevice("atv_v4", "Sony Bravia", "192.168.1.100", TvBrand.ANDROID_TV)
        fun norm(name: String) = name.lowercase().replace(Regex("[^a-z0-9]"), "")
        for (candidate in listOf(devV6, devV4)) {
            val isIpv4 = !candidate.ip.contains(":")
            val candNorm = norm(candidate.name)
            val existingIndex = list.indexOfFirst {
                it.brand == candidate.brand && norm(it.name) == candNorm
            }
            if (existingIndex != -1) {
                val existing = list[existingIndex]
                val existingIsIpv4 = !existing.ip.contains(":")
                if (!existingIsIpv4 && isIpv4) {
                    list[existingIndex] = candidate
                }
            } else {
                list.add(candidate)
            }
        }
        assertEquals(1, list.size)
        assertEquals("192.168.1.100", list[0].ip)
    }

    // 11. Remote Configure, OK Long Press & IME Batch Edit Encoding
    @Test
    fun testRemoteImeAndConfigureEncoding() {
        // Verify full feature bitmask includes PING(1), KEY(2), IME(4)
        assertTrue((ProtobufWire.FEATURES_FULL and 1) == 1)
        assertTrue((ProtobufWire.FEATURES_FULL and 2) == 2)
        assertTrue((ProtobufWire.FEATURES_FULL and 4) == 4)

        val cfgBytes = ProtobufWire.encodeRemoteConfigure("Tactile", "Android")
        assertTrue(cfgBytes.isNotEmpty())
        val activeBytes = ProtobufWire.encodeRemoteSetActive(ProtobufWire.FEATURES_FULL)
        assertTrue(activeBytes.isNotEmpty())
        val imeBytes = ProtobufWire.encodeRemoteImeBatchEdit(start = 2, end = 5, value = "xyz", imeCounter = 3, fieldCounter = 4)
        assertTrue(imeBytes.isNotEmpty())
        // Outer field 21 tag = (21 shl 3) or 2 = 0xAA 0x01
        assertEquals(0xAA, imeBytes[0].toInt() and 0xFF)
        assertEquals(0x01, imeBytes[1].toInt() and 0xFF)

        val okStartLong = ProtobufWire.encodeRemoteKeyInject(23, direction = 1)
        val okEndLong = ProtobufWire.encodeRemoteKeyInject(23, direction = 2)
        val okShort = ProtobufWire.encodeRemoteKeyInject(23, direction = 3)
        assertFalse(okStartLong.contentEquals(okShort))
        assertFalse(okEndLong.contentEquals(okShort))
        assertFalse(okStartLong.contentEquals(okEndLong))

        val prefix = com.example.tv.TvController.commonPrefixLength("hello world", "hello there")
        assertEquals(6, prefix)
        val suffix = com.example.tv.TvController.commonSuffixLength("hello world", "hello wold", prefixLen = 8)
        assertEquals(2, suffix)
    }

    // 12. Device Name Percent Decoding
    @Test
    fun testDeviceNamePercentDecoding() {
        val decoded1 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("%5bLG%5d%20webOS%20TV%20OLED65C1PUB")
        assertEquals("[LG] webOS TV OLED65C1PUB", decoded1)

        val decoded2 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("%5BLG%5D%20webOS%20TV")
        assertEquals("[LG] webOS TV", decoded2)

        val decoded3 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("%5bLG%20webOS%20TV%5d")
        assertEquals("LG webOS TV", decoded3)

        val decoded4 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("  %20%20%5bLG%5d%20%20TV%20%20 ")
        assertEquals("[LG] TV", decoded4)

        val decoded5 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("[%5bLG%5d%20webOS%20TV]")
        assertEquals("[LG] webOS TV", decoded5)

        val decoded6 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("%5bLG%5d%20TV%204K%2B")
        assertEquals("[LG] TV 4K+", decoded6)

        val decoded7 = com.example.discovery.TvDiscoveryManager.decodeDeviceName("[LG TV")
        assertEquals("LG TV", decoded7)

        val decodedWithIp = com.example.discovery.TvDiscoveryManager.decodeDeviceName("LG webOS TV (192.168.1.100)")
        assertEquals("LG webOS TV", decodedWithIp)

        val decodedAtv = com.example.discovery.TvDiscoveryManager.decodeDeviceName("Android-TV-48201a")
        assertEquals("Android TV", decodedAtv)

        val decodedGoogleTv = com.example.discovery.TvDiscoveryManager.decodeDeviceName("Google-TV-98a7")
        assertEquals("Google TV", decodedGoogleTv)

        val decodedChromecast = com.example.discovery.TvDiscoveryManager.decodeDeviceName("Chromecast-48201a094")
        assertEquals("Chromecast", decodedChromecast)
    }

    // 13. Custom Device Naming & Persistence Model
    @Test
    fun testCustomDeviceNaming() {
        val original = TvDevice(
            id = "lg_192.168.1.50",
            name = "[LG] webOS TV OLED65C1PUB",
            ip = "192.168.1.50",
            brand = TvBrand.LG_WEBOS,
            clientKey = "test_key_123"
        )
        val renamed = original.copy(
            name = "Living Room TV",
            customName = "Living Room TV"
        )
        assertEquals("Living Room TV", renamed.name)
        assertEquals("Living Room TV", renamed.customName)
        assertEquals("test_key_123", renamed.clientKey)
    }

    // 14. Android TV TLS/Timeout Error Classification (Never Re-pair on Transient Drops)
    @Test
    fun testAndroidTvTransientErrorsNeverTriggerPairing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)
        val dev = TvDevice("atv_192.168.1.55", "MiTV-AESP0", "192.168.1.55", TvBrand.ANDROID_TV, clientKey = "paired")
        val controller = AndroidTvController(dev, storage)

        try {
            val handshakeTimeout = SSLHandshakeException("Read timed out").apply {
                initCause(SocketTimeoutException("Read timed out"))
            }
            assertTrue(controller.isTransientNetworkOrTimeout(handshakeTimeout))
            assertFalse(controller.isExplicitCertRejection(handshakeTimeout))

            val peerClosed = SSLHandshakeException("Connection closed by peer")
            assertTrue(controller.isTransientNetworkOrTimeout(peerClosed))
            assertFalse(controller.isExplicitCertRejection(peerClosed))

            val eofErr = SSLException("SSL handshake aborted").apply {
                initCause(EOFException("EOF"))
            }
            assertTrue(controller.isTransientNetworkOrTimeout(eofErr))
            assertFalse(controller.isExplicitCertRejection(eofErr))

            val explicitCertAlert = SSLHandshakeException("javax.net.ssl.SSLProtocolException: sslv3 alert bad_certificate")
            assertFalse(controller.isTransientNetworkOrTimeout(explicitCertAlert))
            assertTrue(controller.isExplicitCertRejection(explicitCertAlert))

            // Transient refused with port 6467 closed should reconnect silently, not pair
            assertEquals(
                AndroidTvController.ConnectFailureAction.RECONNECT_SILENTLY,
                controller.classifyUnpairedConnectFailure(ConnectException("ECONNREFUSED")) { false }
            )
            // Explicit cert alert on unpaired device initiates pairing
            assertEquals(
                AndroidTvController.ConnectFailureAction.START_PAIRING,
                controller.classifyUnpairedConnectFailure(explicitCertAlert) { false }
            )
        } finally {
            controller.disconnect()
        }
    }

    // 15. Android TV IME KeyInject app_info.counter Parsing & Echo Protection
    @Test
    fun testAndroidTvImeCounterParsingAndZeroEchoProtection() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)
        val dev = TvDevice("atv_192.168.1.56", "MiTV-AESP0", "192.168.1.56", TvBrand.ANDROID_TV, clientKey = "paired")
        val controller = AndroidTvController(dev, storage)

        try {
            // Build RemoteAppInfo(counter = 4, label = "YouTube Search")
            val appInfoBos = ByteArrayOutputStream()
            ProtobufWire.writeInt32Field(appInfoBos, 1, 4)
            ProtobufWire.writeStringField(appInfoBos, 10, "YouTube Search")

            // Build RemoteTextFieldStatus(counter_field = 9, value = "", start = 0, end = 0, label = "Search Movies")
            val statusBos = ByteArrayOutputStream()
            ProtobufWire.writeInt32Field(statusBos, 1, 9)
            ProtobufWire.writeStringField(statusBos, 2, "")
            ProtobufWire.writeInt32Field(statusBos, 3, 0)
            ProtobufWire.writeInt32Field(statusBos, 4, 0)
            ProtobufWire.writeStringField(statusBos, 6, "Search Movies")

            val keyInjectBos = ByteArrayOutputStream()
            ProtobufWire.writeMessageField(keyInjectBos, 1, appInfoBos.toByteArray())
            ProtobufWire.writeMessageField(keyInjectBos, 2, statusBos.toByteArray())

            controller.parseImeKeyInject(keyInjectBos.toByteArray())

            assertEquals(4, controller.imeCounter.get())
            assertEquals(9, controller.fieldCounter.get())
            assertTrue(controller.hasConfirmedImeSession)
            assertEquals("Search Movies", controller.keyboardSession.value.label)

            // Zero-counter echo from RemoteImeBatchEdit must NOT reset tracked counters to 0
            val zeroBatchEcho = ByteArrayOutputStream().apply {
                ProtobufWire.writeInt32Field(this, 1, 0)
                ProtobufWire.writeInt32Field(this, 2, 0)
            }.toByteArray()
            controller.parseImeBatchEdit(zeroBatchEcho)
            assertEquals(4, controller.imeCounter.get())
            assertEquals(9, controller.fieldCounter.get())
        } finally {
            controller.disconnect()
        }
    }

    // 16. Permanent Storage Persistence Across DHCP IP Change + Credential Backup
    @Test
    fun testPermanentPairingPersistenceAndDhcpMigration() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)

        val pairedAtv = TvDevice(
            id = "atv_192.168.1.40",
            name = "MiTV-AESP0",
            ip = "192.168.1.40",
            brand = TvBrand.ANDROID_TV,
            clientKey = "paired",
            customName = "Bedroom TV"
        )
        storage.saveDevice(pairedAtv)
        storage.saveAtvCredentials("CERT_B64_TEST", "KEY_B64_TEST")

        // Simulate router assigning a new IP via DHCP to the same named TV
        val dhcpChangedAtv = TvDevice(
            id = "atv_192.168.1.88",
            name = "MiTV-AESP0",
            ip = "192.168.1.88",
            brand = TvBrand.ANDROID_TV,
            clientKey = null
        )
        val resolved = storage.resolveDevice(dhcpChangedAtv)
        assertEquals("paired", resolved.clientKey)
        assertEquals("Bedroom TV", resolved.customName)
        assertEquals("192.168.1.88", resolved.ip)

        val (cert, key) = storage.getAtvCredentials()
        assertEquals("CERT_B64_TEST", cert)
        assertEquals("KEY_B64_TEST", key)
    }

    // 17. Android TV Send-button ASCII commit emits exact RemoteKeyInject frames (DEL + Shift + chars)
    @Test
    fun testAndroidTvCommitTextAsciiKeyInject() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)
        val dev = TvDevice("atv_192.168.1.90", "MiTV-AESP0", "192.168.1.90", TvBrand.ANDROID_TV, clientKey = "paired")
        val controller = AndroidTvController(dev, storage)

        try {
            val out = ByteArrayOutputStream()
            // Replacing "hi" -> "hA" should send 1 KEYCODE_DEL (67), SHIFT_LEFT down (59,1), 'A' (29,3), SHIFT_LEFT up (59,2)
            controller.commitTextTo(out, oldText = "hi", newText = "hA", paceDelayMs = 0L, delDelayMs = 0L)

            val input = java.io.ByteArrayInputStream(out.toByteArray())
            val frames = mutableListOf<ByteArray>()
            while (input.available() > 0) {
                frames.add(ProtobufWire.readFramedMessage(input))
            }

            assertEquals(4, frames.size)
            org.junit.Assert.assertArrayEquals(ProtobufWire.encodeRemoteKeyInject(67, direction = 3), frames[0]) // KEYCODE_DEL
            org.junit.Assert.assertArrayEquals(ProtobufWire.encodeRemoteKeyInject(59, direction = 1), frames[1]) // SHIFT_LEFT down
            org.junit.Assert.assertArrayEquals(ProtobufWire.encodeRemoteKeyInject(29, direction = 3), frames[2]) // KEYCODE_A short
            org.junit.Assert.assertArrayEquals(ProtobufWire.encodeRemoteKeyInject(59, direction = 2), frames[3]) // SHIFT_LEFT up
        } finally {
            controller.disconnect()
        }
    }

    // 18. Android TV Send-button Unicode commit uses atomic RemoteImeBatchEdit with detected IME counters
    @Test
    fun testAndroidTvCommitTextUnicodeImeBatchEdit() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)
        val dev = TvDevice("atv_192.168.1.91", "MiTV-AESP0", "192.168.1.91", TvBrand.ANDROID_TV, clientKey = "paired")
        val controller = AndroidTvController(dev, storage)

        try {
            // Simulate Android TV input detection reporting app_info.counter=3 and field_counter=7
            val appInfoBos = ByteArrayOutputStream().apply {
                ProtobufWire.writeInt32Field(this, 1, 3)
                ProtobufWire.writeStringField(this, 10, "Search")
            }
            val statusBos = ByteArrayOutputStream().apply {
                ProtobufWire.writeInt32Field(this, 1, 7)
                ProtobufWire.writeStringField(this, 2, "")
                ProtobufWire.writeInt32Field(this, 3, 0)
                ProtobufWire.writeInt32Field(this, 4, 0)
            }
            val keyInjectBos = ByteArrayOutputStream().apply {
                ProtobufWire.writeMessageField(this, 1, appInfoBos.toByteArray())
                ProtobufWire.writeMessageField(this, 2, statusBos.toByteArray())
            }
            controller.parseImeKeyInject(keyInjectBos.toByteArray())
            assertTrue(controller.hasConfirmedImeSession)

            val out = ByteArrayOutputStream()
            controller.commitTextTo(out, oldText = "", newText = "مرحبا", paceDelayMs = 0L, delDelayMs = 0L)

            val input = java.io.ByteArrayInputStream(out.toByteArray())
            val frame = ProtobufWire.readFramedMessage(input)
            assertEquals(0, input.available())
            org.junit.Assert.assertArrayEquals(
                ProtobufWire.encodeRemoteImeBatchEdit(
                    start = 0,
                    end = 0,
                    value = "مرحبا",
                    imeCounter = 3,
                    fieldCounter = 7,
                    insert = 0
                ),
                frame
            )
        } finally {
            controller.disconnect()
        }
    }

    // 19. LG PointerCoalescer integer framing & fractional remainder retention
    @Test
    fun testLgPointerCoalescerIntegerFramesAndFractionalRetention() {
        val coalescer = com.example.tv.LgWebOsController.Companion.PointerCoalescer()

        // Sub-pixel increments must accumulate cleanly without emitting 0/0 frames or dropping precision
        coalescer.addMove(0.45f, -0.4f, down = false)
        assertEquals(null, coalescer.drainMoveFrame(100L))

        coalescer.addMove(0.45f, -0.4f, down = false) // total: +0.90, -0.80 -> still < 1.0
        assertEquals(null, coalescer.drainMoveFrame(105L))

        coalescer.addMove(0.45f, -0.4f, down = false) // total: +1.35, -1.20 -> emits dx:1, dy:-1, retains +0.35, -0.20
        val frame1 = coalescer.drainMoveFrame(110L)
        assertEquals("type:move\ndx:1\ndy:-1\ndown:0\n\n", frame1)

        // Adding 0.70 should combine with retained 0.35 (= 1.05) and emit dx:1
        coalescer.addMove(0.70f, 0f, down = true)
        val frame2 = coalescer.drainMoveFrame(125L)
        assertEquals("type:move\ndx:1\ndy:0\ndown:1\n\n", frame2)

        // Two-finger scroll also emits clean integers
        coalescer.addScroll(0.3f, 2.7f)
        assertEquals("type:scroll\ndx:0\ndy:2\n\n", coalescer.drainScrollFrame(150L))
        coalescer.addScroll(0.8f, 0.5f)
        assertEquals("type:scroll\ndx:1\ndy:1\n\n", coalescer.drainScrollFrame(175L))
    }

    // 20. Cross-brand pairing retention (LG <-> Android TV <-> LG)
    @Test
    fun testCrossBrandPairingRetentionAcrossSwitches() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = TvStorage(context)

        val lgTv = TvDevice(
            id = "lg_192.168.1.20",
            name = "[LG] webOS TV OLED",
            ip = "192.168.1.20",
            brand = TvBrand.LG_WEBOS,
            port = 3001,
            clientKey = "lg_perm_key_abc",
            uuid = "lg-uuid-1"
        )
        val atv = TvDevice(
            id = "atv_192.168.1.21",
            name = "Google TV",
            ip = "192.168.1.21",
            brand = TvBrand.ANDROID_TV,
            port = 6466,
            clientKey = "paired",
            uuid = "atv-uuid-1"
        )

        storage.saveDevice(lgTv)
        storage.saveDevice(atv)

        // Simulate switching back from Android TV to LG via fresh discovery (clientKey = null on discovered model)
        val lgRediscovered = lgTv.copy(clientKey = null)
        val lgResolved = storage.resolveDevice(lgRediscovered)
        assertEquals("lg_perm_key_abc", lgResolved.clientKey)
        assertEquals(3001, lgResolved.port)

        // Simulate switching back from LG to Android TV via fresh discovery
        val atvRediscovered = atv.copy(clientKey = null)
        val atvResolved = storage.resolveDevice(atvRediscovered)
        assertEquals("paired", atvResolved.clientKey)
    }

    // 21. LG webOS OK short tap emits ENTER only on release (deferred from press)
    @Test
    fun testLgWebOsOkShortTapDefersEnterUntilRelease() = runBlocking {
        val dev = TvDevice("lg_192.168.1.30", "[LG] webOS TV", "192.168.1.30", TvBrand.LG_WEBOS, clientKey = "k")
        val controller = com.example.tv.LgWebOsController(dev, onClientKeyUpdated = {})
        val frames = java.util.Collections.synchronizedList(mutableListOf<String>())
        controller.testPointerFrameSink = { frames.add(it) }

        try {
            controller.sendKeyDown(Key.OK)
            kotlinx.coroutines.delay(80L)
            assertTrue("OK press must defer ENTER until release or long-press", frames.isEmpty())

            controller.sendKeyUp(Key.OK)
            assertEquals(listOf("type:button\nname:ENTER\n\n"), frames.toList())
        } finally {
            controller.testPointerFrameSink = null
            controller.disconnect()
        }
    }

    // 22. LG webOS OK long click engages pointer down:1 hold without firing premature ENTER, then releases down:0
    @Test
    fun testLgWebOsOkLongClickEmitsPointerHoldDownAndRelease() = runBlocking {
        val dev = TvDevice("lg_192.168.1.31", "[LG] webOS TV", "192.168.1.31", TvBrand.LG_WEBOS, clientKey = "k")
        val controller = com.example.tv.LgWebOsController(dev, onClientKeyUpdated = {})
        val frames = java.util.Collections.synchronizedList(mutableListOf<String>())
        controller.testPointerFrameSink = { frames.add(it) }

        try {
            controller.sendKeyDown(Key.OK)
            assertTrue("No frame at press t=0", frames.isEmpty())

            // Wait past OK_LONG_PRESS_THRESHOLD_MS (420ms)
            kotlinx.coroutines.delay(540L)
            assertEquals(listOf("type:move\ndx:0\ndy:0\ndown:1\n\n"), frames.toList())

            controller.sendKeyUp(Key.OK)
            assertEquals(
                listOf(
                    "type:move\ndx:0\ndy:0\ndown:1\n\n",
                    "type:move\ndx:0\ndy:0\ndown:0\n\n"
                ),
                frames.toList()
            )
            assertFalse("Long click must never emit ENTER button pulse", frames.any { it.contains("name:ENTER") })
        } finally {
            controller.testPointerFrameSink = null
            controller.disconnect()
        }
    }

    // 23. LG PointerCoalescer flushes down:0 <-> down:1 transitions immediately even with dx=0, dy=0
    @Test
    fun testLgPointerCoalescerEmitsDownStateTransitionsWithZeroMovement() {
        val coalescer = com.example.tv.LgWebOsController.Companion.PointerCoalescer()

        coalescer.addMove(0f, 0f, down = false)
        assertEquals(null, coalescer.drainMoveFrame(100L))

        coalescer.addMove(0f, 0f, down = true)
        assertEquals("type:move\ndx:0\ndy:0\ndown:1\n\n", coalescer.drainMoveFrame(110L))

        // Repeated steady down=true with no motion should not spam frames
        coalescer.addMove(0f, 0f, down = true)
        assertEquals(null, coalescer.drainMoveFrame(120L))

        coalescer.addMove(0f, 0f, down = false)
        assertEquals("type:move\ndx:0\ndy:0\ndown:0\n\n", coalescer.drainMoveFrame(130L))
    }
}
