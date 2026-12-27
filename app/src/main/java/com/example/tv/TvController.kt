package com.example.tv

import com.example.model.ConnectionState
import com.example.model.Key
import com.example.model.KeyboardSession
import kotlinx.coroutines.flow.StateFlow

interface TvController {
    val connectionState: StateFlow<ConnectionState>
    val keyboardSession: StateFlow<KeyboardSession>

    suspend fun connect()
    fun send(key: Key)
    fun sendKeyDown(key: Key) { send(key) }
    fun sendKeyUp(key: Key) {}
    fun sendText(text: String)
    fun sendBackspace(count: Int = 1)
    fun sendTextEdit(oldText: String, newText: String) {
        val prefix = commonPrefixLength(oldText, newText)
        val deleteCount = oldText.length - prefix
        if (deleteCount > 0) {
            sendBackspace(deleteCount)
        }
        val added = newText.substring(prefix)
        if (added.isNotEmpty()) {
            sendText(added)
        }
    }
    fun commitText(oldText: String, newText: String) {
        sendTextEdit(oldText, newText)
    }
    fun sendEnter()
    fun setKeyboardActive(active: Boolean)
    fun disconnect()
    fun submitPairingCode(code: String) {}
    fun triggerPairing() {}

    // Pointer / Mouse Control (LG Magic Remote style)
    fun sendPointerMove(dx: Float, dy: Float, down: Boolean = false) {}
    fun sendPointerDown(down: Boolean) {}
    fun sendPointerClick() {}
    fun sendPointerScroll(dx: Float, dy: Float) {}

    companion object {
        fun commonPrefixLength(a: String, b: String): Int {
            val minLen = minOf(a.length, b.length)
            var i = 0
            while (i < minLen && a[i] == b[i]) {
                i++
            }
            return i
        }

        fun commonSuffixLength(a: String, b: String, prefixLen: Int): Int {
            val maxSuffix = minOf(a.length - prefixLen, b.length - prefixLen)
            var i = 0
            while (i < maxSuffix && a[a.length - 1 - i] == b[b.length - 1 - i]) {
                i++
            }
            return i
        }
    }
}
