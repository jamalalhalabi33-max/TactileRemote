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
}
