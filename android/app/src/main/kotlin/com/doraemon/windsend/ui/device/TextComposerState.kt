package com.doraemon.windsend.ui.device

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.drop

internal sealed interface ComposerSendState {
    data object Idle : ComposerSendState
    data object Sending : ComposerSendState
    data object Sent : ComposerSendState
    data class Failed(val message: String, val opId: String) : ComposerSendState
}

internal class TextComposerState(val draft: TextFieldState) {
    var sendState by mutableStateOf<ComposerSendState>(ComposerSendState.Idle)
        private set
    val isSending: Boolean get() = sendState == ComposerSendState.Sending
    val canSend: Boolean get() = draft.text.isNotEmpty() && !isSending
    val canClear: Boolean get() = draft.text.isNotEmpty() && !isSending
    val failedOpId: String? get() = (sendState as? ComposerSendState.Failed)?.opId

    suspend fun observeDraft() {
        // Selection and composing span changes must leave feedback intact, and editing
        // during a send must never release the in-flight lock.
        snapshotFlow { draft.text.toString() }.drop(1).collect {
            if (!isSending) sendState = ComposerSendState.Idle
        }
    }

    fun paste(text: String) {
        if (text.isEmpty()) return
        draft.edit {
            val start = selection.min
            replace(start, selection.max, text)
            selection = TextRange(start + text.length)
        }
    }

    fun clear() {
        if (canClear) draft.clearText()
    }

    fun startSend(): String? {
        if (!canSend) return null
        sendState = ComposerSendState.Sending
        return draft.text.toString()
    }

    fun onSendSucceeded(sentPayload: String) {
        // Never mark edits made after dispatch as sent.
        sendState = if (draft.text.contentEquals(sentPayload)) ComposerSendState.Sent else ComposerSendState.Idle
    }

    fun onSendFailed(errorMessage: String, opId: String) {
        sendState = ComposerSendState.Failed(errorMessage, opId)
    }
}
