package com.doraemon.windsend.sync

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.ui.sync.SyncComposerBar
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncDraftSelectionTest {
    private enum class Edit(val menuLabel: Int, val keyCode: Int) {
        COPY(android.R.string.copy, KeyEvent.KEYCODE_C),
        CUT(android.R.string.cut, KeyEvent.KEYCODE_X),
    }

    private enum class Input { MENU, KEYBOARD }

    @Test
    fun copyFromToolbar() = verify(Edit.COPY, Input.MENU)

    @Test
    fun cutFromToolbar() = verify(Edit.CUT, Input.MENU)

    @Test
    fun copyWithKeyboard() = verify(Edit.COPY, Input.KEYBOARD)

    @Test
    fun cutWithKeyboard() = verify(Edit.CUT, Input.KEYBOARD)

    @Test
    fun returningKeepsDraftButWaitsForATapToResumeEditing() = withSelectionDevice("draftSelection") {
        val draft = mutableStateOf("Unsent draft")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showDraft(draft)
            val original = draft.value
            val field = awaitText(original)
            assertFalse(field.isFocused)
            tap(field)
            assertTrue(awaitText(original).isFocused)

            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.moveToState(Lifecycle.State.RESUMED)

            val restored = awaitText(original)
            assertFalse(restored.isFocused)
            scenario.onActivity {
                val insets = checkNotNull(ViewCompat.getRootWindowInsets(it.window.decorView))
                assertFalse(insets.isVisible(WindowInsetsCompat.Type.ime()))
            }
            tap(restored)
            assertTrue(awaitText(original).isFocused)
        }
    }

    private fun verify(edit: Edit, input: Input) = withSelectionDevice("draftSelection") {
        val word = "Wind" + UUID.randomUUID().toString().substringBefore('-')
        val remaining = " blue green"
        val original = word + remaining
        val draft = mutableStateOf(original)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.showDraft(draft)
            val field = awaitText(original)
            assertLocalCopy(word) {
                selectFirstWord(field)
                val action = awaitLabel(app.getString(edit.menuLabel)) { it != field.windowId }
                when (input) {
                    Input.MENU -> tap(action)
                    Input.KEYBOARD -> pressCtrl(edit.keyCode)
                }
            }
            assertEquals(if (edit == Edit.CUT) remaining else original, draft.value)
        }
    }

    private fun ActivityScenario<MainActivity>.showDraft(draft: MutableState<String>) {
        onActivity { activity ->
            activity.setContent {
                // Anchor below the status bar so opening the IME cannot move the long-press target.
                Box(Modifier.safeDrawingPadding()) {
                    SyncComposerBar(
                        draftText = draft.value,
                        isRunning = true,
                        onDraftChanged = { draft.value = it },
                        onSendCurrentClipboard = { error("Editing sent the clipboard") },
                        onSendManualText = { error("Editing sent the draft") },
                    )
                }
            }
        }
    }
}
