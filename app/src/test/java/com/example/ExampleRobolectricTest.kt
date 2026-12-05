package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Tactile", appName)
    }

    @Test
    fun `lg registration manifest payload includes client-key`() {
        val testClientKey = "test_lg_token_98234"
        val payload = org.json.JSONObject().apply {
            put("forcePairing", false)
            put("pairingType", "PROMPT")
            put("client-key", testClientKey)
            val manifest = org.json.JSONObject().apply {
                put("manifestVersion", 1)
                put("appVersion", "1.0")
                put("client-key", testClientKey)
            }
            put("manifest", manifest)
        }
        assertEquals(testClientKey, payload.getString("client-key"))
        assertEquals(testClientKey, payload.getJSONObject("manifest").getString("client-key"))
    }

    @Test
    fun `lg 401 error detection`() {
        fun is401(jsonStr: String): Boolean {
            val json = org.json.JSONObject(jsonStr)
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

        org.junit.Assert.assertTrue(is401("""{"type":"error","error":"401 insufficient permissions"}"""))
        org.junit.Assert.assertTrue(is401("""{"type":"error","errorCode":401,"errorText":"Unauthorized"}"""))
        org.junit.Assert.assertTrue(is401("""{"type":"response","error":"401 insufficient permissions"}"""))
        org.junit.Assert.assertTrue(is401("""{"type":"response","payload":{"error":"401 insufficient permissions"}}"""))
        org.junit.Assert.assertFalse(is401("""{"type":"response","payload":{"pairingType":"PROMPT"}}"""))
    }

    @Test
    fun `lg webOS clientKey and port persist across switching to Android TV and back`() = kotlinx.coroutines.runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = com.example.storage.TvStorage(context)

        val lgTv = com.example.model.TvDevice(
            id = "lg_192.168.1.50",
            name = "Living Room LG",
            ip = "192.168.1.50",
            brand = com.example.model.TvBrand.LG_WEBOS,
            port = 3001,
            uuid = "11111111-2222-3333-4444-555555555555"
        )
        storage.saveDevice(lgTv)
        storage.saveClientKey(lgTv, "permanent_lg_key_abc123")
        storage.saveResolvedPort(lgTv, 3000)

        // Switch to Android TV
        val atv = com.example.model.TvDevice(
            id = "atv_192.168.1.60",
            name = "Google TV",
            ip = "192.168.1.60",
            brand = com.example.model.TvBrand.ANDROID_TV,
            port = 6466
        )
        storage.saveDevice(atv)

        // Switch back to LG webOS from a fresh SSDP discovery (clientKey = null, default port = 3001)
        val rediscoveredLgSameIp = com.example.model.TvDevice(
            id = "lg_192.168.1.50",
            name = "[LG] webOS TV",
            ip = "192.168.1.50",
            brand = com.example.model.TvBrand.LG_WEBOS,
            port = 3001,
            clientKey = null,
            uuid = "11111111-2222-3333-4444-555555555555"
        )
        val resolvedSameIp = storage.resolveDevice(rediscoveredLgSameIp)
        assertEquals("permanent_lg_key_abc123", resolvedSameIp.clientKey)
        assertEquals(3000, resolvedSameIp.port)

        // Even if DHCP changed the LG TV's IP, uuid keeps clientKey and port intact
        val rediscoveredLgNewIp = com.example.model.TvDevice(
            id = "lg_192.168.1.99",
            name = "[LG] webOS TV",
            ip = "192.168.1.99",
            brand = com.example.model.TvBrand.LG_WEBOS,
            port = 3001,
            clientKey = null,
            uuid = "11111111-2222-3333-4444-555555555555"
        )
        val resolvedNewIp = storage.resolveDevice(rediscoveredLgNewIp)
        assertEquals("permanent_lg_key_abc123", resolvedNewIp.clientKey)
        assertEquals(3000, resolvedNewIp.port)

        // Clean up
        storage.removeDevice("lg_192.168.1.50")
        storage.removeDevice("atv_192.168.1.60")
    }

    @Test
    fun `lg webOS handleImePayload opens immediately on empty field, ignores partial ack, and closes cleanly`() {
        val device = com.example.model.TvDevice(
            id = "lg_192.168.1.50",
            name = "LG OLED",
            ip = "192.168.1.50",
            brand = com.example.model.TvBrand.LG_WEBOS
        )
        val controller = com.example.tv.LgWebOsController(device, onClientKeyUpdated = {})

        // 1. Opening an empty search box immediately activates popup before user types anything
        controller.handleImePayload(
            org.json.JSONObject(
                """{"currentWidget":{"focus":true,"value":"","contentType":"search","hiddenText":false,"surroundingTextLength":4}}"""
            )
        )
        val openSession = controller.keyboardSession.value
        assertEquals(true, openSession.isActive)
        assertEquals(com.example.model.KeyboardInputType.SEARCH, openSession.inputType)
        assertEquals(4, openSession.existingTextLength)
        assertEquals(false, openSession.isPassword)

        // 2. Partial subscribe/ack payload without focus signal must NOT close active keyboard session
        controller.handleImePayload(org.json.JSONObject("""{"subscribed":true}"""))
        assertEquals(true, controller.keyboardSession.value.isActive)
        assertEquals(openSession.sessionId, controller.keyboardSession.value.sessionId)

        // 3. Password field detected properly
        controller.handleImePayload(
            org.json.JSONObject(
                """{"focusChanged":true,"currentWidget":{"focus":true,"value":"","hiddenText":true}}"""
            )
        )
        val pwdSession = controller.keyboardSession.value
        assertEquals(true, pwdSession.isActive)
        assertEquals(true, pwdSession.isPassword)
        assertEquals(true, pwdSession.sessionId > openSession.sessionId)

        // 4. Losing focus closes the popup
        controller.handleImePayload(org.json.JSONObject("""{"currentWidget":{"focus":false}}"""))
        assertEquals(false, controller.keyboardSession.value.isActive)
        controller.disconnect()
    }

    @Test
    fun `lg webOS ignores negative cursorPosition and opens only when cursor is active`() {
        val device = com.example.model.TvDevice(
            id = "lg_192.168.1.51",
            name = "LG OLED",
            ip = "192.168.1.51",
            brand = com.example.model.TvBrand.LG_WEBOS
        )
        val controller = com.example.tv.LgWebOsController(device, onClientKeyUpdated = {})

        // D-pad hover / no insertion point (-1 cursorPosition) must not activate keyboard
        controller.handleImePayload(
            org.json.JSONObject(
                """{"currentWidget":{"focus":true,"value":"","cursorPosition":-1}}"""
            )
        )
        assertEquals(false, controller.keyboardSession.value.isActive)

        // Clicking OK activates cursor (cursorPosition >= 0)
        controller.handleImePayload(
            org.json.JSONObject(
                """{"currentWidget":{"focus":true,"value":"","cursorPosition":0,"contentType":"search"}}"""
            )
        )
        assertEquals(true, controller.keyboardSession.value.isActive)
        controller.disconnect()
    }

    @Test
    fun `android TV syncs session on RemoteImeKeyInject and RemoteImeShowRequest, syncs imeCounter to 0, and guards frame lengths`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = com.example.storage.TvStorage(context)
        val device = com.example.model.TvDevice(
            id = "atv_192.168.1.60",
            name = "Google TV",
            ip = "192.168.1.60",
            brand = com.example.model.TvBrand.ANDROID_TV
        )
        val controller = com.example.tv.AndroidTvController(device, storage)

        // Build RemoteTextFieldStatus (counter=2, value="", start=0, end=0, inputType=1|0x80 password, label="Wi-Fi Password")
        val statusBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeInt32Field(statusBos, 1, 2)
        com.example.tv.ProtobufWire.writeStringField(statusBos, 2, "")
        com.example.tv.ProtobufWire.writeInt32Field(statusBos, 3, 0)
        com.example.tv.ProtobufWire.writeInt32Field(statusBos, 4, 0)
        com.example.tv.ProtobufWire.writeInt32Field(statusBos, 5, 0x81)
        com.example.tv.ProtobufWire.writeStringField(statusBos, 6, "Wi-Fi Password")

        // 1. RemoteImeKeyInject (field 20) syncs keyboard metadata & fieldCounter cleanly
        val keyInjectBos = java.io.ByteArrayOutputStream()
        val appInfoBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeStringField(appInfoBos, 10, "Settings")
        com.example.tv.ProtobufWire.writeMessageField(keyInjectBos, 1, appInfoBos.toByteArray())
        com.example.tv.ProtobufWire.writeMessageField(keyInjectBos, 2, statusBos.toByteArray())

        val frame20Bos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(frame20Bos, 20, keyInjectBos.toByteArray())

        controller.handleCommandFrame(frame20Bos.toByteArray(), java.io.ByteArrayOutputStream())
        val injectedSession = controller.keyboardSession.value
        assertEquals(true, injectedSession.isActive)
        assertEquals("Wi-Fi Password", injectedSession.label)
        assertEquals(true, injectedSession.isPassword)

        // 2. RemoteImeShowRequest (field 22) keeps session active & synced
        val showOpenBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(showOpenBos, 2, statusBos.toByteArray())
        val frame22OpenBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(frame22OpenBos, 22, showOpenBos.toByteArray())

        controller.handleCommandFrame(frame22OpenBos.toByteArray(), java.io.ByteArrayOutputStream())
        val session = controller.keyboardSession.value
        assertEquals(true, session.isActive)
        assertEquals("Wi-Fi Password", session.label)
        assertEquals(true, session.isPassword)

        // 3. Initial RemoteImeBatchEdit with ime_counter=0 syncs imeCounter to 0 when not actively typing
        val zeroBatchFrame = com.example.tv.ProtobufWire.encodeRemoteImeBatchEdit(0, 0, "", imeCounter = 0, fieldCounter = 2)
        controller.handleCommandFrame(zeroBatchFrame, java.io.ByteArrayOutputStream())
        val imeField = com.example.tv.AndroidTvController::class.java.getDeclaredField("imeCounter")
        imeField.isAccessible = true
        assertEquals(0, (imeField.get(controller) as java.util.concurrent.atomic.AtomicInteger).get())

        // 4. Empty RemoteImeShowRequest (field 22 with empty payload) closes session
        val closeBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(closeBos, 22, ByteArray(0))
        controller.handleCommandFrame(closeBos.toByteArray(), java.io.ByteArrayOutputStream())
        assertEquals(false, controller.keyboardSession.value.isActive)

        // 5. Re-open then close with negative selection (-1, -1)
        controller.handleCommandFrame(frame22OpenBos.toByteArray(), java.io.ByteArrayOutputStream())
        assertEquals(true, controller.keyboardSession.value.isActive)
        val negStatusBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeInt32Field(negStatusBos, 1, 3)
        com.example.tv.ProtobufWire.writeInt32Field(negStatusBos, 3, -1)
        com.example.tv.ProtobufWire.writeInt32Field(negStatusBos, 4, -1)
        val showBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(showBos, 1, negStatusBos.toByteArray())
        val frame22Bos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(frame22Bos, 22, showBos.toByteArray())
        controller.handleCommandFrame(frame22Bos.toByteArray(), java.io.ByteArrayOutputStream())
        assertEquals(false, controller.keyboardSession.value.isActive)

        // 6. Truncated length-delimited frame does not crash handleCommandFrame
        val malformed = byteArrayOf((20 shl 3 or 2).toByte(), 50, 1, 2)
        controller.handleCommandFrame(malformed, java.io.ByteArrayOutputStream())

        // 7. Oversized protobuf frame length throws IOException instead of OOM
        val hugeLenBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeVarint(hugeLenBos, 20_000_000L)
        var threwIo = false
        try {
            com.example.tv.ProtobufWire.readFramedMessage(java.io.ByteArrayInputStream(hugeLenBos.toByteArray()))
        } catch (_: java.io.IOException) {
            threwIo = true
        }
        assertEquals(true, threwIo)

        controller.disconnect()
    }

    @Test
    fun `android TV preserves sessionId during active typing when field counter increments`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = com.example.storage.TvStorage(context)
        val device = com.example.model.TvDevice(
            id = "atv_192.168.1.61",
            name = "Google TV",
            ip = "192.168.1.61",
            brand = com.example.model.TvBrand.ANDROID_TV
        )
        val controller = com.example.tv.AndroidTvController(device, storage)

        fun statusFrame(counter: Int, value: String): ByteArray {
            val statusBos = java.io.ByteArrayOutputStream()
            com.example.tv.ProtobufWire.writeInt32Field(statusBos, 1, counter)
            com.example.tv.ProtobufWire.writeStringField(statusBos, 2, value)
            com.example.tv.ProtobufWire.writeInt32Field(statusBos, 3, value.length)
            com.example.tv.ProtobufWire.writeInt32Field(statusBos, 4, value.length)
            com.example.tv.ProtobufWire.writeStringField(statusBos, 6, "Search")
            val showBos = java.io.ByteArrayOutputStream()
            com.example.tv.ProtobufWire.writeMessageField(showBos, 2, statusBos.toByteArray())
            val outer = java.io.ByteArrayOutputStream()
            com.example.tv.ProtobufWire.writeMessageField(outer, 22, showBos.toByteArray())
            return outer.toByteArray()
        }

        // Open field with counter=1, empty text
        controller.handleCommandFrame(statusFrame(1, ""), java.io.ByteArrayOutputStream())
        val initialSession = controller.keyboardSession.value
        assertEquals(true, initialSession.isActive)

        // Simulate local edit via reflection or sendTextEdit after setting dummy output stream
        val field = com.example.tv.AndroidTvController::class.java.getDeclaredField("commandOut")
        field.isAccessible = true
        field.set(controller, java.io.ByteArrayOutputStream())
        controller.sendTextEdit("", "abc")

        // TV echoes stale text with incremented counter_field = 2 and ime_counter = 1
        controller.handleCommandFrame(statusFrame(2, "a"), java.io.ByteArrayOutputStream())
        assertEquals(initialSession.sessionId, controller.keyboardSession.value.sessionId)
        assertEquals("", controller.keyboardSession.value.initialText)

        // Authoritative RemoteImeBatchEdit from TV syncs imeCounter & fieldCounter cleanly
        val tvBatch = com.example.tv.ProtobufWire.encodeRemoteImeBatchEdit(0, 0, "a", imeCounter = 3, fieldCounter = 2)
        controller.handleCommandFrame(tvBatch, java.io.ByteArrayOutputStream())
        val imeField = com.example.tv.AndroidTvController::class.java.getDeclaredField("imeCounter")
        imeField.isAccessible = true
        assertEquals(3, (imeField.get(controller) as java.util.concurrent.atomic.AtomicInteger).get())

        // RemoteImeKeyInject without text_field_status must NOT close an active session
        val emptyKeyInjectBos = java.io.ByteArrayOutputStream()
        val appInfoBos = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeStringField(appInfoBos, 10, "Search")
        com.example.tv.ProtobufWire.writeMessageField(emptyKeyInjectBos, 1, appInfoBos.toByteArray())
        val frame20Empty = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(frame20Empty, 20, emptyKeyInjectBos.toByteArray())
        controller.handleCommandFrame(frame20Empty.toByteArray(), java.io.ByteArrayOutputStream())
        assertEquals(true, controller.keyboardSession.value.isActive)

        controller.disconnect()
    }

    @Test
    fun `android TV replies to RemoteConfigure and uses RemoteKeyInject fallback when IME session is inactive`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = com.example.storage.TvStorage(context)
        val device = com.example.model.TvDevice(
            id = "atv_192.168.1.62",
            name = "Google TV",
            ip = "192.168.1.62",
            brand = com.example.model.TvBrand.ANDROID_TV
        )
        val controller = com.example.tv.AndroidTvController(device, storage)

        // 1. Receiving TV remote_configure (field 1) sends RemoteConfigure + RemoteSetActive reply
        val tvConfigInner = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeInt32Field(tvConfigInner, 1, 622)
        val tvConfigFrame = java.io.ByteArrayOutputStream()
        com.example.tv.ProtobufWire.writeMessageField(tvConfigFrame, 1, tvConfigInner.toByteArray())
        val handshakeOut = java.io.ByteArrayOutputStream()
        controller.handleCommandFrame(tvConfigFrame.toByteArray(), handshakeOut)
        org.junit.Assert.assertTrue(handshakeOut.size() > 0)

        // 2. When keyboardSession is inactive (e.g. YouTube/custom keyboard), typing injects RemoteKeyInject frames
        val cmdOutField = com.example.tv.AndroidTvController::class.java.getDeclaredField("commandOut")
        cmdOutField.isAccessible = true
        val typingOut = java.io.ByteArrayOutputStream()
        cmdOutField.set(controller, typingOut)

        assertEquals(false, controller.keyboardSession.value.isActive)
        controller.sendTextEdit("", "Ab 1!")
        val bytes = typingOut.toByteArray()
        org.junit.Assert.assertTrue(bytes.isNotEmpty())
        // First framed payload should be RemoteKeyInject (outer field 10 -> tag 0x52) for SHIFT_LEFT before 'A'
        val readBack = com.example.tv.ProtobufWire.readFramedMessage(java.io.ByteArrayInputStream(bytes))
        assertEquals(0x52, readBack[0].toInt() and 0xFF)

        controller.disconnect()
    }

    @Test
    fun `lg webOS preserves sessionId when stale focusChanged echoes arrive after local edits`() {
        val device = com.example.model.TvDevice(
            id = "lg_192.168.1.55",
            name = "LG OLED",
            ip = "192.168.1.55",
            brand = com.example.model.TvBrand.LG_WEBOS
        )
        val controller = com.example.tv.LgWebOsController(device, onClientKeyUpdated = {})

        controller.handleImePayload(
            org.json.JSONObject("""{"currentWidget":{"focus":true,"value":"","contentType":"search"}}""")
        )
        val openSession = controller.keyboardSession.value
        assertEquals(true, openSession.isActive)

        // Mark session as locally edited
        val editedField = com.example.tv.LgWebOsController::class.java.getDeclaredField("hasLocalEditsInSession")
        editedField.isAccessible = true
        editedField.setBoolean(controller, true)
        val lastEditField = com.example.tv.LgWebOsController::class.java.getDeclaredField("lastLocalEditAtMs")
        lastEditField.isAccessible = true
        lastEditField.setLong(controller, System.currentTimeMillis())

        // Delayed webOS echo with focusChanged=true and empty value must NOT reset sessionId
        controller.handleImePayload(
            org.json.JSONObject("""{"focusChanged":true,"currentWidget":{"focus":true,"value":"","contentType":"search"}}""")
        )
        assertEquals(openSession.sessionId, controller.keyboardSession.value.sessionId)

        controller.disconnect()
    }
}
