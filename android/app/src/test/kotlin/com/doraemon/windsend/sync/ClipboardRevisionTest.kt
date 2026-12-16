package com.doraemon.windsend.sync

import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_CATCH_UP
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_WATCHER
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.TextBundle
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardRevisionTest {
    private val clipboard = FakeClipboard()
    private val adapter = clipboard.adapter()
    private val limit = 1024

    @Test
    fun emptyClipboardIsAValidBaselineForTheFirstExternalCopy() = runBlocking {
        clipboard.currentText = null
        assertTrue(adapter.primeBaseline(limit))
        clipboard.currentText = "first copy"
        assertTrue(adapter.captureLocalChange(FOREGROUND_CATCH_UP, limit) is LocalClipboardCapture.Captured)
    }

    @Test
    fun shortcutOrHistoryCopyNeverForwardsToAnotherPeerButExternalRecopyDoes() = runBlocking {
        adapter.primeBaseline(limit)
        clipboard.writeText("WindSend", "from B")
        assertEquals(LocalClipboardCapture.AppWrite, adapter.captureLocalChange(FOREGROUND_CATCH_UP, limit))
        assertEquals(0, clipboard.reads)
        val manual = adapter.captureLocalChange(MANUAL_CLIPBOARD_PUSH, limit) as LocalClipboardCapture.Captured
        assertEquals(ClipboardPayload.Text(TextBundle("from B")), manual.snapshot.payload)

        repeat(2) {
            clipboard.currentText = "from B"
            val fresh = adapter.captureLocalChange(FOREGROUND_CATCH_UP, limit) as LocalClipboardCapture.Captured
            assertEquals(manual.snapshot.payload, fresh.snapshot.payload)
            assertEquals(LocalClipboardCapture.Unchanged, adapter.captureLocalChange(FOREGROUND_WATCHER, limit))
        }
    }

    @Test
    fun snapshotWinsIfAnotherWriteLandsBetweenDescriptionAndContent() = runBlocking {
        adapter.primeBaseline(limit)
        clipboard.currentText = "external"
        clipboard.beforeRead = { clipboard.writeText("WindSend", "from B") }
        assertEquals(LocalClipboardCapture.AppWrite, adapter.captureLocalChange(FOREGROUND_CATCH_UP, limit))
        clipboard.beforeRead = null
        clipboard.currentText = "from B"
        assertTrue(adapter.captureLocalChange(FOREGROUND_WATCHER, limit) is LocalClipboardCapture.Captured)
    }

    @Test
    fun noQuietPeriodAfterOwnWriteAndNoSuppressionAfterFailedWrite() = runBlocking {
        var callbacks = 0
        val detach = adapter.observeForegroundChanges { callbacks++ }
        adapter.primeBaseline(limit)
        assertTrue(adapter.mirrorManualTextSuppressed("same"))
        clipboard.notifyChanged()
        assertEquals(0, callbacks)
        clipboard.currentText = "same"
        clipboard.revision = null
        clipboard.notifyChanged()
        assertEquals(1, callbacks)
        assertTrue(adapter.captureLocalChange(FOREGROUND_WATCHER, limit) is LocalClipboardCapture.Captured)
        assertEquals(LocalClipboardCapture.Unchanged, adapter.captureLocalChange(FOREGROUND_CATCH_UP, limit))
        clipboard.acceptWrites = false
        assertEquals(false, adapter.mirrorManualTextSuppressed("new"))
        clipboard.currentText = "new"
        clipboard.revision = null
        assertTrue(adapter.captureLocalChange(FOREGROUND_WATCHER, limit) is LocalClipboardCapture.Captured)
        detach()
    }
}
