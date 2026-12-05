package com.example.model

enum class KeyboardInputType {
    TEXT,
    SEARCH,
    URL,
    EMAIL,
    NUMBER
}

data class KeyboardSession(
    val isActive: Boolean = false,
    val initialText: String = "",
    val label: String = "TV Keyboard",
    val isPassword: Boolean = false,
    val inputType: KeyboardInputType = KeyboardInputType.TEXT,
    val existingTextLength: Int = 0,
    val sessionId: Long = 0L
)
