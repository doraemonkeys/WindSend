package com.doraemon.windsend.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.platform.AndroidClipboardBridge
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_CATCH_UP
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.FOREGROUND_WATCHER
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.ClipboardRevision
import com.doraemon.windsend.protocol.sync.SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES
import com.doraemon.windsend.protocol.sync.TextBundle
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardCatchUpTest {
    @Test
    fun catchUpSkipsRemoteAndHistoryWritesButAcceptsAnIdenticalExternalCopy() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // On Android 10+ a resumed activity may still lack permission to read the clipboard.
            withTimeout(FOCUS_TIMEOUT_MS) {
                var focused = false
                while (!focused) {
                    scenario.onActivity { focused = it.hasWindowFocus() }
                    if (!focused) awaitFrame()
                }
            }
            withSystemClipboard { bridge, clipboard, text ->
                val sync = AndroidClipboardSyncAdapter(bridge)
                val expected = ClipboardPayload.Text(TextBundle(text))
                suspend fun capture(source: ClipboardObservationSource) =
                    sync.captureLocalChange(source, DEFAULT_MAX_BODY_BYTES)

                assertTrue(sync.primeBaseline(DEFAULT_MAX_BODY_BYTES))
                val result = bridge.publish(RemoteClip.Text(text), System.currentTimeMillis())
                assertEquals(ClipboardWriteResult.WRITTEN, result)
                assertEquals(ClipboardRevision.AppWrite, bridge.primaryClipRevision())
                assertEquals(ClipboardRevision.AppWrite, bridge.readForSync()?.revision)
                assertEquals(LocalClipboardCapture.AppWrite, capture(FOREGROUND_CATCH_UP))

                // Bypass WindSend like another app, keeping even the label identical.
                val label = checkNotNull(clipboard.primaryClipDescription).label.toString()
                clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
                assertTrue(bridge.primaryClipRevision() is ClipboardRevision.External)
                val fresh = capture(FOREGROUND_CATCH_UP) as LocalClipboardCapture.Captured
                assertEquals(expected, fresh.snapshot.payload)
                assertEquals(LocalClipboardCapture.Unchanged, capture(FOREGROUND_WATCHER))

                // A history copy is local intent. The user can still explicitly forward it.
                assertTrue(bridge.writeText(label, text))
                assertEquals(LocalClipboardCapture.AppWrite, capture(FOREGROUND_CATCH_UP))
                val manual = capture(MANUAL_CLIPBOARD_PUSH) as LocalClipboardCapture.Captured
                assertEquals(expected, manual.snapshot.payload)
            }
        }
    }

    private suspend fun withSystemClipboard(
        test: suspend (AndroidClipboardBridge, ClipboardManager, String) -> Unit,
    ) = withContext(Dispatchers.Main) {
        val context = ApplicationProvider.getApplicationContext<WindSendApplication>()
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        val text = "from B ${UUID.randomUUID()}"
        val previous = clipboard.primaryClip
        try {
            test(context.appGraph.clipboardBridge, clipboard, text)
        } finally {
            // Never overwrite an unrelated copy made while the test was running.
            if (clipboard.primaryClip?.getItemAt(0)?.text?.toString() == text) {
                when {
                    previous != null -> clipboard.setPrimaryClip(previous)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> clipboard.clearPrimaryClip()
                    else -> clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
                }
            }
        }
    }

    private companion object {
        const val FOCUS_TIMEOUT_MS = 5_000L
    }
}
