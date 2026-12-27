package com.example.ui.components

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.model.KeyboardInputType
import com.example.model.KeyboardSession
import com.example.remote.RemoteManager
import com.example.ui.theme.AccentBlue
import com.example.ui.theme.DarkBorder
import com.example.ui.theme.DarkSurface
import com.example.ui.theme.DarkText
import com.example.ui.theme.LightBorder
import com.example.ui.theme.LightButtonIcon
import com.example.ui.theme.LightSurface
import com.example.ui.theme.LocalThemeIsDark
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val KEYBOARD_CARD_SHAPE = RoundedCornerShape(28.dp)
private val KEYBOARD_WELL_SHAPE = RoundedCornerShape(18.dp)

private class SyncedTextState(var text: String = "")

@Composable
fun TvKeyboardInput(
    session: KeyboardSession,
    visible: Boolean,
    remoteManager: RemoteManager,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isSendMode: Boolean = false
) {
    val isDark = LocalThemeIsDark.current
    val view = LocalView.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }

    var textValue by remember { mutableStateOf(TextFieldValue("")) }
    val syncedText = remember { SyncedTextState() }
    var lastInitializedSessionId by remember { mutableStateOf<Long?>(null) }
    var hasUserEdited by remember { mutableStateOf(false) }
    var passwordVisible by remember { mutableStateOf(false) }
    var isSubmitting by remember { mutableStateOf(false) }

    // Synchronize initialText only when a new TV input session starts; keep user's text if reopened or opened manually
    LaunchedEffect(visible, session.sessionId) {
        if (visible) {
            isSubmitting = false
            val isManualToActiveHandoff = lastInitializedSessionId == 0L &&
                hasUserEdited &&
                syncedText.text.isNotEmpty() &&
                (session.initialText.isEmpty() || syncedText.text.startsWith(session.initialText))
            if (lastInitializedSessionId != session.sessionId) {
                lastInitializedSessionId = session.sessionId
                if (!isManualToActiveHandoff) {
                    val initial = session.initialText
                    syncedText.text = initial
                    textValue = TextFieldValue(
                        text = initial,
                        selection = TextRange(initial.length)
                    )
                    hasUserEdited = false
                    passwordVisible = false
                }
            }
        } else {
            keyboardController?.hide()
        }
    }

    var prevSessionActive by remember { mutableStateOf(session.isActive) }
    LaunchedEffect(session.isActive) {
        if (prevSessionActive && !session.isActive && !visible) {
            lastInitializedSessionId = null
            syncedText.text = ""
            textValue = TextFieldValue("")
            hasUserEdited = false
            passwordVisible = false
            isSubmitting = false
        }
        prevSessionActive = session.isActive
    }

    // Only accept late initialText hydration before user has touched the field in this session
    LaunchedEffect(session.initialText) {
        if (visible && !hasUserEdited && syncedText.text.isEmpty() && session.initialText.isNotEmpty()) {
            syncedText.text = session.initialText
            textValue = TextFieldValue(
                text = session.initialText,
                selection = TextRange(session.initialText.length)
            )
        }
    }

    if (visible) {
        BackHandler {
            keyboardController?.hide()
            onDismiss()
        }
    }

    fun resetAndDismiss() {
        syncedText.text = ""
        textValue = TextFieldValue("")
        hasUserEdited = false
        lastInitializedSessionId = null
        passwordVisible = false
        keyboardController?.hide()
        onDismiss()
    }

    fun submitOnTv() {
        if (isSubmitting) return
        isSubmitting = true
        TactileHaptics.okClick(view)
        if (isSendMode) {
            val baseText = syncedText.text
            val typedText = textValue.text
            if (typedText.isNotEmpty() || baseText.isNotEmpty()) {
                if (typedText != baseText) {
                    remoteManager.commitText(baseText, typedText)
                } else {
                    remoteManager.sendEnter()
                }
            } else {
                remoteManager.sendEnter()
            }
        } else {
            remoteManager.sendEnter()
        }
        resetAndDismiss()
    }

    fun triggerBackspace(playHaptic: Boolean = true) {
        if (playHaptic) {
            TactileHaptics.dpadTick(view)
        }
        hasUserEdited = true
        if (isSendMode) {
            val current = textValue.text
            if (current.isNotEmpty()) {
                val selStart = textValue.selection.start.coerceIn(0, current.length)
                val selEnd = textValue.selection.end.coerceIn(0, current.length)
                val nextText = if (selStart != selEnd) {
                    current.removeRange(minOf(selStart, selEnd), maxOf(selStart, selEnd))
                } else if (selStart > 0) {
                    current.removeRange(selStart - 1, selStart)
                } else {
                    current.dropLast(1)
                }
                val newCursor = if (selStart != selEnd) minOf(selStart, selEnd) else (selStart - 1).coerceAtLeast(0)
                textValue = TextFieldValue(text = nextText, selection = TextRange(newCursor))
            } else {
                remoteManager.sendBackspace(1)
            }
            return
        }
        val current = syncedText.text
        if (current.isNotEmpty()) {
            val selStart = textValue.selection.start.coerceIn(0, current.length)
            val selEnd = textValue.selection.end.coerceIn(0, current.length)
            val nextText = if (selStart != selEnd) {
                current.removeRange(minOf(selStart, selEnd), maxOf(selStart, selEnd))
            } else if (selStart > 0) {
                current.removeRange(selStart - 1, selStart)
            } else {
                current.dropLast(1)
            }
            val newCursor = if (selStart != selEnd) minOf(selStart, selEnd) else (selStart - 1).coerceAtLeast(0)
            syncedText.text = nextText
            remoteManager.sendTextEdit(current, nextText)
            textValue = TextFieldValue(text = nextText, selection = TextRange(newCursor))
        } else {
            // Works even when TV field has pre-existing characters (e.g. LG webOS or Gboard)
            remoteManager.sendBackspace(1)
        }
    }

    val latestTriggerBackspace by rememberUpdatedState(::triggerBackspace)

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(150)),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.50f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {
                        keyboardController?.hide()
                        onDismiss()
                    }
                )
                .imePadding()
                .navigationBarsPadding(),
            contentAlignment = Alignment.BottomCenter
        ) {
            val cardShape = KEYBOARD_CARD_SHAPE
            val cardSurface = if (isDark) DarkSurface else LightSurface
            val cardText = if (isDark) DarkText else LightButtonIcon
            val cardBorder = if (isDark) DarkBorder else LightBorder

            // Crisp dark ink on pure white well in light mode; bright ink on dark well in dark mode
            val wellBg = if (isDark) Color(0xFF101013) else Color(0xFFFFFFFF)
            val wellText = if (isDark) DarkText else Color(0xFF18181B)
            val wellHintText = if (isDark) DarkText.copy(alpha = 0.42f) else Color(0xFF71717A)
            val wellIconTint = if (isDark) DarkText.copy(alpha = 0.72f) else Color(0xFF52525B)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .animateEnterExit(
                        enter = slideInVertically(
                            initialOffsetY = { it / 2 },
                            animationSpec = tween(220, easing = FastOutSlowInEasing)
                        ) + scaleIn(
                            initialScale = 0.96f,
                            animationSpec = tween(220, easing = FastOutSlowInEasing)
                        ),
                        exit = slideOutVertically(
                            targetOffsetY = { it / 2 },
                            animationSpec = tween(160, easing = FastOutSlowInEasing)
                        ) + scaleOut(
                            targetScale = 0.96f,
                            animationSpec = tween(160, easing = FastOutSlowInEasing)
                        )
                    )
                    .shadow(
                        elevation = if (!isDark) 16.dp else 8.dp,
                        shape = cardShape,
                        ambientColor = Color.Black.copy(alpha = 0.35f),
                        spotColor = Color.Black.copy(alpha = 0.45f)
                    )
                    .clip(cardShape)
                    .background(cardSurface)
                    .border(1.dp, cardBorder, cardShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {}
                    )
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("tv_keyboard_bar")
            ) {
                // Header: field label + Backspace + Close
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = session.label,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = cardText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 2.dp)
                    )

                    Spacer(modifier = Modifier.width(8.dp))

                    val actionBg = if (isDark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.10f)
                    val actionBorder = if (isDark) Color.White.copy(alpha = 0.12f) else Color.White.copy(alpha = 0.14f)

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        // Tactile hold-to-repeat Backspace button (48.dp touch target)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .testTag("tv_keyboard_backspace_button")
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Backspace on TV"
                                }
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        down.consume()
                                        latestTriggerBackspace(true)
                                        val repeatJob: Job = scope.launch {
                                            delay(360)
                                            while (isActive) {
                                                latestTriggerBackspace(false)
                                                delay(85)
                                            }
                                        }
                                        try {
                                            do {
                                                val event = awaitPointerEvent()
                                            } while (event.changes.any { it.pressed })
                                        } finally {
                                            repeatJob.cancel()
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(actionBg)
                                    .border(1.dp, actionBorder, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Backspace,
                                    contentDescription = null,
                                    tint = cardText.copy(alpha = 0.88f),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true),
                                    onClick = {
                                        keyboardController?.hide()
                                        onDismiss()
                                    }
                                )
                                .testTag("tv_keyboard_close_button")
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Dismiss keyboard popup"
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(actionBg)
                                    .border(1.dp, actionBorder, CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = null,
                                    tint = cardText.copy(alpha = 0.88f),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                // Sculpted recessed hardware input well
                val wellShape = KEYBOARD_WELL_SHAPE
                val leadingIcon = when {
                    session.isPassword -> Icons.Rounded.Lock
                    session.inputType == KeyboardInputType.SEARCH -> Icons.Rounded.Search
                    session.inputType == KeyboardInputType.URL -> Icons.Rounded.Link
                    else -> Icons.Rounded.Keyboard
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp)
                        .clip(wellShape)
                        .background(wellBg)
                        .border(1.5.dp, AccentBlue.copy(alpha = 0.85f), wellShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {
                                try {
                                    focusRequester.requestFocus()
                                } catch (_: Exception) {}
                                keyboardController?.show()
                                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                            }
                        )
                        .padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = leadingIcon,
                        contentDescription = null,
                        tint = AccentBlue,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))

                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (textValue.text.isEmpty()) {
                            Text(
                                text = when {
                                    session.isPassword && isSendMode -> "Enter password to send..."
                                    session.isPassword -> "Enter password on TV..."
                                    isSendMode -> "Type text to send to TV..."
                                    else -> "Type to mirror live on TV..."
                                },
                                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 16.sp),
                                color = wellHintText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        // Auto-focus & pop up soft keyboard whenever the popup becomes visible
                        LaunchedEffect(visible) {
                            if (visible) {
                                delay(50)
                                try {
                                    focusRequester.requestFocus()
                                } catch (_: Exception) {}
                                keyboardController?.show()
                                delay(80)
                                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                                imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                            }
                        }

                        BasicTextField(
                            value = textValue,
                            onValueChange = { newValue ->
                                val newText = newValue.text
                                if (isSendMode) {
                                    if (newText != textValue.text) {
                                        hasUserEdited = true
                                    }
                                } else {
                                    val oldText = syncedText.text
                                    if (oldText != newText) {
                                        hasUserEdited = true
                                        syncedText.text = newText
                                        remoteManager.sendTextEdit(oldText, newText)
                                    }
                                }
                                textValue = newValue
                            },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = wellText,
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            cursorBrush = SolidColor(AccentBlue),
                            visualTransformation = if (session.isPassword && !passwordVisible) {
                                PasswordVisualTransformation()
                            } else {
                                VisualTransformation.None
                            },
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                keyboardType = when {
                                    session.isPassword -> KeyboardType.Password
                                    session.inputType == KeyboardInputType.URL -> KeyboardType.Uri
                                    session.inputType == KeyboardInputType.NUMBER -> KeyboardType.Number
                                    session.inputType == KeyboardInputType.EMAIL -> KeyboardType.Email
                                    else -> KeyboardType.Text
                                },
                                imeAction = when {
                                    isSendMode -> ImeAction.Send
                                    session.inputType == KeyboardInputType.SEARCH -> ImeAction.Search
                                    else -> ImeAction.Done
                                },
                                autoCorrectEnabled = false
                            ),
                            keyboardActions = KeyboardActions(
                                onDone = { submitOnTv() },
                                onSearch = { submitOnTv() },
                                onGo = { submitOnTv() },
                                onSend = { submitOnTv() }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type == KeyEventType.KeyDown) {
                                        when (keyEvent.key) {
                                            Key.Enter, Key.NumPadEnter -> {
                                                submitOnTv()
                                                true
                                            }
                                            Key.Backspace -> {
                                                if (textValue.text.isEmpty()) {
                                                    TactileHaptics.dpadTick(view)
                                                    hasUserEdited = true
                                                    remoteManager.sendBackspace(1)
                                                    true
                                                } else {
                                                    false
                                                }
                                            }
                                            else -> false
                                        }
                                    } else {
                                        false
                                    }
                                }
                                .testTag("tv_native_text_field")
                        )
                    }

                    if (session.isPassword) {
                        IconButton(
                            onClick = { passwordVisible = !passwordVisible },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (passwordVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (passwordVisible) "Hide password" else "Show password",
                                tint = wellIconTint,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    if (textValue.text.isNotEmpty()) {
                        IconButton(
                            onClick = {
                                TactileHaptics.dpadTick(view)
                                hasUserEdited = true
                                if (isSendMode) {
                                    textValue = TextFieldValue("")
                                } else {
                                    val current = syncedText.text
                                    if (current.isNotEmpty()) {
                                        syncedText.text = ""
                                        remoteManager.sendTextEdit(current, "")
                                        textValue = TextFieldValue("")
                                    }
                                }
                            },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("tv_keyboard_clear_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Cancel,
                                contentDescription = "Clear text",
                                tint = wellIconTint,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    if (isSendMode) {
                        val canSend = textValue.text != syncedText.text || textValue.text.isNotEmpty()
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(
                                    enabled = canSend,
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true),
                                    onClick = { submitOnTv() }
                                )
                                .testTag("tv_keyboard_send_button")
                                .semantics {
                                    role = Role.Button
                                    contentDescription = "Send text to TV"
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(if (canSend) AccentBlue else AccentBlue.copy(alpha = 0.35f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Send,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
