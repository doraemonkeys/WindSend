package com.doraemon.windsend.sync

import android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
import android.app.UiAutomation
import android.content.ClipboardManager
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_CATCH_UP
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_WATCHER
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES
import com.doraemon.windsend.protocol.sync.TextBundle
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

internal fun withSelectionDevice(optIn: String, test: suspend SelectionDevice.() -> Unit) = runBlocking {
    assumeTrue(InstrumentationRegistry.getArguments().getString(optIn) == "true")
    check(Build.HARDWARE == "ranchu") { "Use a disposable Android emulator" }
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val app = instrumentation.targetContext.applicationContext as WindSendApplication
    val graph = app.appGraph
    graph.awaitUiHydrated()
    check((graph.deviceStoreState.value as DeviceStoreState.Ready).devices.isEmpty()) { "Use an unpaired emulator" }

    // Android puts the floating selection toolbar in a window of its own.
    val ui = instrumentation.uiAutomation
    val originalFlags = ui.serviceInfo.flags
    try {
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        SelectionDevice(app, ui).test()
    } finally {
        ui.serviceInfo = ui.serviceInfo.apply { flags = originalFlags }
    }
}

internal class SelectionDevice(val app: WindSendApplication, private val ui: UiAutomation) {
    suspend fun assertLocalCopy(expected: String, gesture: suspend () -> Unit) {
        val sync = AndroidClipboardSyncAdapter(app.appGraph.clipboardBridge)
        val clipboard = checkNotNull(app.getSystemService(ClipboardManager::class.java))
        assertTrue(sync.primeBaseline(DEFAULT_MAX_BODY_BYTES))
        gesture()
        await("selected text on clipboard") {
            clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.takeIf { it == expected }
        }
        for (source in listOf(FOREGROUND_WATCHER, FOREGROUND_CATCH_UP)) {
            assertEquals(source.name, LocalClipboardCapture.AppWrite, sync.captureLocalChange(source, DEFAULT_MAX_BODY_BYTES))
        }
        val manual = sync.captureLocalChange(MANUAL_CLIPBOARD_PUSH, DEFAULT_MAX_BODY_BYTES)
        val payload = (manual as LocalClipboardCapture.Captured).snapshot.payload
        assertEquals(ClipboardPayload.Text(TextBundle(expected)), payload)
    }

    suspend fun awaitText(text: String, title: String? = null): AccessibilityNodeInfo {
        fun find() = ui.rootInActiveWindow?.takeIf { title == null || it.findText(title) != null }?.findText(text)
        await("selectable text") { find() }
        // Accessibility can expose text before the sheet or keyboard finishes sliding into place.
        ui.waitForIdle(IDLE_MS, TIMEOUT_MS)
        return checkNotNull(find())
    }

    suspend fun awaitLabel(label: String, matchesWindow: (Int) -> Boolean) = await("action $label") {
        ui.windows.firstNotNullOfOrNull { window ->
            if (matchesWindow(window.id)) window.root?.findText(label) else null
        }
    }

    suspend fun awaitDescription(description: String): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (node.isVisibleToUser && node.contentDescription?.toString() == description) return node
            return (0 until node.childCount).firstNotNullOfOrNull { node.getChild(it)?.let(::find) }
        }
        return await(description) { ui.rootInActiveWindow?.let(::find) }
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

    suspend fun selectFirstWord(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        // Editable nodes include the text field's padding. History blocks can span many lines.
        val inset = (if (node.isEditable) FIELD_INSET_DP else BLOCK_INSET_DP) * app.resources.displayMetrics.density
        val y = if (node.isEditable) bounds.exactCenterY() else bounds.top + inset
        touch(bounds.left + inset, y, ViewConfiguration.getLongPressTimeout() + PRESS_MARGIN_MS)
    }

    suspend fun tap(node: AccessibilityNodeInfo) {
        val bounds = Rect().also(node::getBoundsInScreen)
        touch(bounds.exactCenterX(), bounds.exactCenterY(), 0L)
    }

    private suspend fun touch(x: Float, y: Float, holdMs: Long) {
        val start = SystemClock.uptimeMillis()
        fun inject(action: Int) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                check(ui.injectInputEvent(event, true))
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

    fun pressCtrl(keyCode: Int) {
        val start = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val key = KeyEvent(start, SystemClock.uptimeMillis(), action, keyCode, 0, KeyEvent.META_CTRL_ON)
            check(ui.injectInputEvent(key, true))
        }
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
        const val POLL_MS = 50L
        const val IDLE_MS = 400L
        const val PRESS_MARGIN_MS = 200L
        const val BLOCK_INSET_DP = 8
        const val FIELD_INSET_DP = 32
    }
}
