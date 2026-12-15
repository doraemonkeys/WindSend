package com.doraemon.windsend.ui.device

import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextComposerStateTest {
    private val drafts = ComposerDrafts(mutableMapOf())
    private val state = TextComposerState("desktop", drafts)

    @Test
    fun emptyAndClearedDraftsDisableActions() {
        val draft = attachDraft()
        assertNull(state.startSend())
        assertFalse(state.canClear)
        state.paste("hello")
        assertTrue(state.canClear)
        state.clear()
        assertEquals("", draft.content.toString())
        assertEquals(0, state.characterCount)
        assertFalse(state.canSend)
    }

    @Test
    fun pasteReplacesReversedSelectionAndPreservesWhitespace() {
        val draft = attachDraft("a12b", TextRange(3, 1))
        state.paste("")
        assertEquals(TextRange(3, 1), draft.selection)
        state.paste(" \uD83C\uDF88\n")
        assertEquals("a \uD83C\uDF88\nb", draft.content.toString())
        assertEquals(TextRange(5), draft.selection)
        assertEquals(6, state.characterCount)
    }

    @Test
    fun editingDuringSendCannotUnlockActionsOrMarkLaterEditsAsSent() {
        val draft = attachDraft("ac", TextRange(1))
        val payload = state.startSend()!!
        state.paste("b")
        assertEquals("ac", payload)
        assertEquals(TextRange(2), draft.selection)
        assertEquals(ComposerSendState.Sending, state.sendState)
        assertFalse(state.canSend)
        assertFalse(state.canClear)
        assertNull(state.startSend())
        state.clear()
        assertEquals("abc", draft.content.toString())
        state.onSendSucceeded(payload)
        assertEquals(ComposerSendState.Idle, state.sendState)
        assertTrue(state.canSend)

        state.onSendSucceeded(state.startSend()!!)
        assertEquals(ComposerSendState.Sent, state.sendState)
        state.clear()
        assertEquals(ComposerSendState.Idle, state.sendState)
    }

    @Test
    fun movingTheCursorPreservesFailureDetailsUntilAnEditEvenOfTheSameLength() {
        val draft = attachDraft("12345678")
        state.startSend()
        state.onSendFailed("failed", "op-1")
        draft.selection = TextRange(2, 6)
        assertEquals("op-1", state.failedOpId)
        draft.replace(2, 6, "abcd")
        assertNull(state.failedOpId)
        assertEquals("12abcd78", state.startSend())
    }

    @Test
    fun longDraftEditsDoNotMaterializeTheBufferBeforeDispatch() {
        val initial = "\u4E2D\u6587 abc\n".repeat(12_000)
        val draft = attachDraft(initial)
        repeat(100) {
            draft.selection = TextRange(it)
            state.paste("X")
            assertEquals(initial.length + it + 1, state.characterCount)
            assertTrue(state.canSend)
        }
        assertEquals(0, draft.snapshots)
        val payload = state.startSend()!!
        assertEquals(1, draft.snapshots)
        assertEquals("X".repeat(100) + initial, payload)
        state.onSendSucceeded(payload)
        assertEquals(ComposerSendState.Sent, state.sendState)
    }

    @Test
    fun draftSurvivesNavigationWithoutSharingTextOrSelectionBetweenDevices() {
        attachDraft("draft", TextRange(4, 1))
        state.detach()
        val other = TextComposerState("laptop", drafts)
        other.attach(TestDraft("", TextRange.Zero, other::onTextChanged))
        assertFalse(other.canSend)
        other.paste("other draft")
        other.detach()

        val restored = attachDraft()
        assertEquals(TextRange(4, 1), restored.selection)
        assertEquals("draft", state.startSend())
    }

    @Test
    fun activityCheckpointPrioritizesActiveDraftAndDoesNotIncludeUndoHistory() {
        val text = "a".repeat(71_350)
        attachDraft()
        repeat(5) {
            state.paste(text)
            state.clear()
        }
        state.paste(text)
        state.detach()
        val other = TextComposerState("laptop", drafts)
        other.attach(TestDraft(text, TextRange(12), other::onTextChanged))
        val skipped = mutableMapOf<String, Int>()
        val saved = drafts.checkpoint { id, length -> skipped[id] = length }
        assertEquals(mapOf("laptop" to DraftSnapshot(text, TextRange(12))), saved)
        assertEquals(mapOf("desktop" to text.length), skipped)
        attachDraft()
        assertEquals(text, state.startSend())
    }

    @Test
    fun oversizedDraftSurvivesRotationInMemoryWithoutEnteringSavedState() {
        val retained = mutableMapOf<String, DraftSnapshot>()
        val original = ComposerDrafts(retained)
        val text = "x".repeat(ComposerDrafts.SAVED_CHARACTER_BUDGET + 1)
        val editor = TestDraft(text, TextRange(4, 1)) {}
        original.attach("desktop", editor)
        assertTrue(original.checkpoint { _, _ -> }.isEmpty())
        assertEquals(0, editor.snapshots)
        original.detach("desktop")

        val recreated = ComposerDrafts(retained)
        assertTrue(recreated.checkpoint { _, _ -> }.isEmpty())
        val restored = TestDraft("", TextRange.Zero) {}
        recreated.attach("desktop", restored)
        assertEquals(TextRange(4, 1), restored.selection)
        assertEquals(text, restored.content.toString())
    }

    private fun attachDraft(text: String = "", selection: TextRange = TextRange(text.length)) =
        TestDraft(text, selection, state::onTextChanged).also(state::attach)

    private class TestDraft(
        initial: String,
        override var selection: TextRange,
        private val onChanged: () -> Unit,
    ) : ComposerDraft {
        private val buffer = StringBuilder(initial)
        var snapshots = 0
            private set
        override val content = object : CharSequence by buffer {
            override fun toString(): String {
                snapshots++
                return buffer.toString()
            }
        }

        override fun restore(snapshot: DraftSnapshot) {
            buffer.clear().append(snapshot.text)
            selection = snapshot.selection
        }

        override fun replace(start: Int, endExclusive: Int, text: String) {
            buffer.replace(start, endExclusive, text)
            selection = TextRange(start + text.length)
            onChanged()
        }
    }
}
