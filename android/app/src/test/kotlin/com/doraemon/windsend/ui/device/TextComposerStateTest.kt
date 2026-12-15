package com.doraemon.windsend.ui.device

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TextComposerStateTest {
    @Test
    fun emptyAndClearedDraftsDisableActions() {
        val state = TextComposerState(TextFieldState())
        assertNull(state.startSend())
        assertFalse(state.canClear)
        state.paste("hello")
        assertTrue(state.canClear)
        state.clear()
        assertEquals("", state.draft.text.toString())
        assertFalse(state.canSend)
    }

    @Test
    fun pasteReplacesReversedSelectionAndPreservesWhitespace() {
        val state = TextComposerState(TextFieldState("a12b", TextRange(3, 1)))
        state.paste("")
        assertEquals(TextRange(3, 1), state.draft.selection)
        state.paste(" \uD83C\uDF88\n")
        assertEquals("a \uD83C\uDF88\nb", state.draft.text.toString())
        assertEquals(TextRange(5), state.draft.selection)
    }

    @Test
    fun editingDuringSendCannotUnlockActionsOrMarkLaterEditsAsSent() = runTest {
        val state = TextComposerState(TextFieldState("ac", TextRange(1)))
        backgroundScope.launch { state.observeDraft() }
        runCurrent()
        val payload = state.startSend()!!
        assertEquals("ac", payload)
        Snapshot.withMutableSnapshot { state.paste("b") }
        runCurrent()
        assertEquals(TextRange(2), state.draft.selection)
        assertEquals(ComposerSendState.Sending, state.sendState)
        assertFalse(state.canSend)
        assertFalse(state.canClear)
        assertNull(state.startSend())
        state.clear()
        assertEquals("abc", state.draft.text.toString())
        state.onSendSucceeded(payload)
        assertEquals(ComposerSendState.Idle, state.sendState)
        assertTrue(state.canSend)

        state.onSendSucceeded(state.startSend()!!)
        assertEquals(ComposerSendState.Sent, state.sendState)
        Snapshot.withMutableSnapshot { state.clear() }
        runCurrent()
        assertEquals(ComposerSendState.Idle, state.sendState)
    }

    @Test
    fun movingTheCursorPreservesFailureDetailsUntilTheUserActuallyEdits() = runTest {
        val state = TextComposerState(TextFieldState("12345678"))
        backgroundScope.launch { state.observeDraft() }
        runCurrent()
        state.startSend()
        state.onSendFailed("failed", "op-1")
        Snapshot.withMutableSnapshot { state.draft.edit { selection = TextRange(2, 6) } }
        runCurrent()
        assertEquals("op-1", state.failedOpId)
        assertEquals(TextRange(2, 6), state.draft.selection)
        Snapshot.withMutableSnapshot { state.draft.edit { replace(2, 6, "90") } }
        runCurrent()
        assertNull(state.failedOpId)
        assertEquals("129078", state.startSend())
    }
}
