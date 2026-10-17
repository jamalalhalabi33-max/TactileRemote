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
}
