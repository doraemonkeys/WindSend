package com.doraemon.windsend.sync

import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.ui.history.HistoryTextBlocks
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Test

class HistorySelectionTest {
    private enum class Document(val suffix: String) {
        SHORT(" blue green"),
        // Enough lines for lazy layout and enough bytes to exercise history spill storage.
        CHUNKED(" blue green" + "\nlight and shade".repeat(4_500)),
    }

    private enum class Copy { DETAIL_BUTTON, SELECTION_MENU, CTRL_C, FULL_TEXT }

    @Test
    fun shortTextMenu() = verify(Document.SHORT, Copy.SELECTION_MENU)

    @Test
    fun shortTextKeyboard() = verify(Document.SHORT, Copy.CTRL_C)

    @Test
    fun chunkedTextMenu() = verify(Document.CHUNKED, Copy.SELECTION_MENU)

    @Test
    fun chunkedTextKeyboard() = verify(Document.CHUNKED, Copy.CTRL_C)

    @Test
    fun detailButton() = verify(Document.SHORT, Copy.DETAIL_BUTTON)

    @Test
    fun copyFullTextIncludesOffscreenBlocks() = verify(Document.CHUNKED, Copy.FULL_TEXT)

    private fun verify(document: Document, copy: Copy) = withSelectionDevice("historySelection") {
        // A different first word per gesture rules out an old clipboard value satisfying the test.
        val opId = UUID.randomUUID().toString()
        val word = "Wind" + opId.substringBefore('-')
        val text = word + document.suffix
        val expected = when (copy) {
            Copy.SELECTION_MENU, Copy.CTRL_C -> word
            Copy.DETAIL_BUTTON, Copy.FULL_TEXT -> text
        }
        val blocks = HistoryTextBlocks(text)
        assertEquals(document == Document.CHUNKED, blocks.count > 1)
        val history = app.appGraph.transferHistory
        history.recordTextAsync(HistoryDirection.INCOMING, "peer-b", "Peer B", text, opId)
        val entry = checkNotNull(history.incomingResult(opId))
        try {
            ActivityScenario.launch<MainActivity>(MainActivity.createHistoryIntent(app, opId)).use {
                val body = awaitText(blocks[0], app.getString(R.string.history_detail_content))
                assertLocalCopy(expected) { copyText(body, copy) }
            }
        } finally {
            history.deleteEntry(entry.id)
        }
    }

    private suspend fun SelectionDevice.copyText(body: AccessibilityNodeInfo, copy: Copy) {
        // The floating toolbar and the sheet both have a Copy button.
        if (copy == Copy.DETAIL_BUTTON) {
            tap(awaitLabel(app.getString(R.string.history_action_copy)) { it == body.windowId })
            return
        }
        selectFirstWord(body)
        val label = if (copy == Copy.FULL_TEXT) R.string.history_action_copy_all else android.R.string.copy
        val action = awaitLabel(app.getString(label)) { it != body.windowId }
        if (copy == Copy.CTRL_C) pressCtrl(KeyEvent.KEYCODE_C) else tap(action)
    }
}
