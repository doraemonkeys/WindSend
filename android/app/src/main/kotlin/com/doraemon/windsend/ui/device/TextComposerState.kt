package com.doraemon.windsend.ui.device

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange

internal sealed interface ComposerSendState {
    data object Idle : ComposerSendState
    data object Sending : ComposerSendState
    data object Sent : ComposerSendState
    data class Failed(val message: String, val opId: String) : ComposerSendState
}

internal interface ComposerDraft {
    val content: CharSequence
    val selection: TextRange
    fun restore(snapshot: DraftSnapshot)
    fun replace(start: Int, endExclusive: Int, text: String)
}

internal class TextComposerState(
    private val deviceId: String,
    private val drafts: ComposerDrafts,
) {
    private val draft: ComposerDraft? get() = drafts[deviceId]

    var characterCount by mutableIntStateOf(0)
        private set
    var sendState by mutableStateOf<ComposerSendState>(ComposerSendState.Idle)
        private set

    val isSending: Boolean get() = sendState == ComposerSendState.Sending
    val canSend: Boolean get() = characterCount > 0 && !isSending
    val canClear: Boolean get() = characterCount > 0 && !isSending
    val failedOpId: String? get() = (sendState as? ComposerSendState.Failed)?.opId

    fun attach(editor: ComposerDraft) {
        drafts.attach(deviceId, editor)
        characterCount = editor.content.length
    }

    fun detach() {
        drafts.detach(deviceId)
        characterCount = 0
    }

    fun onTextChanged() {
        // Selection and IME spans never reach this callback. Equal-length edits still
        // invalidate feedback, but must not unlock an in-flight send.
        characterCount = draft?.content?.length ?: 0
        if (!isSending) sendState = ComposerSendState.Idle
    }

    fun paste(text: String) {
        val editor = draft ?: return
        if (text.isEmpty()) return
        val selection = editor.selection
        editor.replace(selection.min, selection.max, text)
    }

    fun clear() {
        if (canClear) draft?.replace(0, characterCount, "")
    }

    fun startSend(): String? {
        if (!canSend) return null
        val payload = draft?.content?.toString() ?: return null
        sendState = ComposerSendState.Sending
        return payload
    }

    fun onSendSucceeded(sentPayload: String) {
        // Only compare the full buffer at completion, when later edits could be mislabelled as sent.
        sendState = if (sentPayload.contentEquals(draft?.content)) ComposerSendState.Sent else ComposerSendState.Idle
    }

    fun onSendFailed(errorMessage: String, opId: String) {
        sendState = ComposerSendState.Failed(errorMessage, opId)
    }
}
