package com.doraemon.windsend.sync

import android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
import android.app.UiAutomation
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_CATCH_UP
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES
import com.doraemon.windsend.protocol.sync.TextBundle
import com.doraemon.windsend.ui.history.HistoryTextBlocks
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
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

    private fun verify(document: Document, copy: Copy) = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("historySelection") == "true")
        check(Build.HARDWARE == "ranchu") { "Use a disposable Android emulator" }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as WindSendApplication
        val graph = app.appGraph
        graph.awaitUiHydrated()
        check((graph.deviceStoreState.value as DeviceStoreState.Ready).devices.isEmpty()) { "Use an unpaired emulator" }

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
        val history = graph.transferHistory
        history.recordTextAsync(HistoryDirection.INCOMING, "peer-b", "Peer B", text, opId)
        val entry = checkNotNull(history.incomingResult(opId))
        val ui = instrumentation.uiAutomation
        val originalFlags = ui.serviceInfo.flags
        try {
            ui.serviceInfo = ui.serviceInfo.apply { flags = flags or FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
            ActivityScenario.launch<MainActivity>(MainActivity.createHistoryIntent(app, opId)).use {
                val sync = AndroidClipboardSyncAdapter(graph.clipboardBridge)
                val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
                val body = ui.awaitBody(app.getString(R.string.history_detail_content), blocks[0])
                assertTrue(sync.primeBaseline(DEFAULT_MAX_BODY_BYTES))
                ui.copy(app, body, copy)
                val copied = await("clipboard update from $copy") {
                    clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.takeIf { it.startsWith(word) }
                }
                assertEquals(expected, copied)
                val automatic = sync.captureLocalChange(FOREGROUND_CATCH_UP, DEFAULT_MAX_BODY_BYTES)
                assertEquals(LocalClipboardCapture.AppWrite, automatic)
                val manual = sync.captureLocalChange(MANUAL_CLIPBOARD_PUSH, DEFAULT_MAX_BODY_BYTES)
                val payload = (manual as LocalClipboardCapture.Captured).snapshot.payload
                assertEquals(ClipboardPayload.Text(TextBundle(expected)), payload)
            }
        } finally {
            ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
            history.deleteEntry(entry.id)
        }
    }

    private suspend fun UiAutomation.copy(context: Context, body: AccessibilityNodeInfo, copy: Copy) {
        // The floating toolbar and the sheet both have a Copy button.
        if (copy == Copy.DETAIL_BUTTON) {
            tap(awaitLabel(context.getString(R.string.history_action_copy)) { it == body.windowId })
            return
        }
        selectFirstWord(body, context.resources.displayMetrics.density)
        val label = if (copy == Copy.FULL_TEXT) R.string.history_action_copy_all else android.R.string.copy
        val action = awaitLabel(context.getString(label)) { it != body.windowId }
        if (copy == Copy.CTRL_C) pressCtrlC() else tap(action)
    }

    private suspend fun UiAutomation.awaitBody(title: String, block: String): AccessibilityNodeInfo {
        fun body() = rootInActiveWindow?.takeIf { it.findText(title) != null }?.findText(block)
        await("loaded history sheet") { body() }
        // Accessibility exposes the text before the sheet finishes sliding into place.
        waitForIdle(IDLE_MS, TIMEOUT_MS)
        return checkNotNull(body())
    }

    private suspend fun UiAutomation.awaitLabel(
        label: String,
        matchesWindow: (Int) -> Boolean,
    ) = await("action $label") {
        windows.firstNotNullOfOrNull { window ->
            if (matchesWindow(window.id)) window.root?.findText(label) else null
        }
    }

    private fun AccessibilityNodeInfo.findText(label: String): AccessibilityNodeInfo? {
        if (isVisibleToUser && label.equals(text?.toString(), ignoreCase = true)) return this
        return (0 until childCount).firstNotNullOfOrNull { getChild(it)?.findText(label) }
    }

    private suspend fun <T : Any> await(description: String, probe: () -> T?): T =
        withTimeoutOrNull(TIMEOUT_MS) {
            var found = probe()
            while (found == null) {
                delay(POLL_MS)
                found = probe()
            }
            found
        } ?: error("Timed out waiting for $description")

    private suspend fun UiAutomation.selectFirstWord(node: AccessibilityNodeInfo, density: Float) {
        val bounds = Rect().also(node::getBoundsInScreen)
        val inset = FIRST_WORD_INSET_DP * density
        touch(bounds.left + inset, bounds.top + inset, ViewConfiguration.getLongPressTimeout() + PRESS_MARGIN_MS)
    }

    private suspend fun UiAutomation.tap(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        touch(bounds.exactCenterX(), bounds.exactCenterY(), 0L)
    }

    private suspend fun UiAutomation.touch(x: Float, y: Float, holdMs: Long) {
        val start = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                check(injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        inject(MotionEvent.ACTION_DOWN)
        try {
            delay(holdMs)
        } finally {
            inject(MotionEvent.ACTION_UP)
        }
    }

    private fun UiAutomation.pressCtrlC() {
        val start = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val key = KeyEvent(start, SystemClock.uptimeMillis(), action, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON)
            check(injectInputEvent(key, true))
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 50L
        const val IDLE_MS = 400L
        const val PRESS_MARGIN_MS = 200L
        const val FIRST_WORD_INSET_DP = 8
    }
}
