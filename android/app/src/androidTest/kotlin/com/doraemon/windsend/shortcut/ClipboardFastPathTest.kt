package com.doraemon.windsend.shortcut

import android.view.accessibility.AccessibilityNodeInfo
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.history.HistoryDirection.INCOMING
import com.doraemon.windsend.history.HistoryDirection.OUTGOING
import com.doraemon.windsend.history.HistoryQuery
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.sync.SelectionDevice
import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardFastPathTest {
    @Test
    fun homeAndShortcutsFinishBeforeAnyHistoryInsertCanRun() = withShortcutDevice {
        val app = context.applicationContext as WindSendApplication
        val graph = app.appGraph
        val device = (graph.deviceStoreState.value as DeviceStoreState.Ready).devices.single()
        val ui = SelectionDevice(app, instrumentation.uiAutomation)

        suspend fun homeAction(label: Int): String {
            fun starts() = graph.diagnostics.recentEvents().filter {
                it.event == "ui.device_action.start" && it.deviceId == device.id
            }
            val previous = starts().map { it.opId }
            ui.tap(ui.awaitText(context.getString(label)))
            val id = await("home action") { starts().firstOrNull { it.opId !in previous }?.opId }
            event(id, "ui.device_action.complete")
            return id
        }

        val remote = "private desktop text"
        val local = "private phone text"
        val expected = graph.withPausedHistoryWriter {
            peer.clipboardText.set(remote)
            val copy = homeAction(R.string.device_action_copy)
            assertEquals(remote, clipboardItem().text.toString())

            copyText(local)
            val push = homeAction(R.string.device_action_push)
            assertEquals(local, peer.clipboardText.get())

            peer.clipboardText.set(remote)
            val header = ui.awaitText(device.name)
            val menu = generateSequence(header) { it.parent }.first { it.isLongClickable }
            check(menu.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
            val swap = homeAction(R.string.device_menu_sync_clipboard)
            assertEquals(local, peer.clipboardText.get())
            assertEquals(remote, clipboardItem().text.toString())

            peer.clipboardText.set(local)
            val fetch = launch(DOWNLOAD)
            finished(fetch, "received", "WRITTEN")
            awaitHome()
            assertEquals(local, clipboardItem().text.toString())

            peer.clipboardText.set("")
            val send = launch(UPLOAD)
            finished(send, "pushed")
            awaitHome()
            assertEquals(local, peer.clipboardText.get())
            assertTrue(graph.transferHistory.queryPage(HistoryQuery(peerDeviceId = device.id)).items.isEmpty())
            listOf(copy to INCOMING, push to OUTGOING, swap to OUTGOING, swap to INCOMING, fetch to INCOMING, send to OUTGOING)
        }

        // A lookup ordered behind the inserts makes this independent of disk and emulator speed.
        val history = graph.transferHistory
        checkNotNull(history.incomingResult(expected.first().first))
        val rows = history.queryPage(HistoryQuery(peerDeviceId = device.id)).items
        assertEquals(expected, rows.sortedBy { it.id }.map { it.diagnosticOpId to it.direction })
        val operationIds = expected.map { it.first }.toSet()
        assertEquals(5, operationIds.size)
        assertEquals(2, peer.receivedActions.count { it == RouteAction.COPY })
        assertEquals(2, peer.receivedActions.count { it == RouteAction.PASTE_TEXT })
        assertEquals(1, peer.receivedActions.count { it == RouteAction.SYNC_TEXT })
        val events = graph.diagnostics.recentEvents().filter { it.opId in operationIds }
        assertTrue(events.none { remote in it.toString() || local in it.toString() })
    }

    private suspend fun <T> AppGraph.withPausedHistoryWriter(block: suspend () -> T): T = coroutineScope {
        // The deletion of a nonexistent row emits a synchronous diagnostic on the serial writer.
        // Mark just that coroutine so the gate can never block the UI or another diagnostic producer.
        val marker = ThreadLocal<Boolean>()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        diagnostics.addChangeListener {
            if (marker.get() == true && entered.complete(Unit)) {
                release.await(WRITER_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }
        }.use {
            val barrier = async(marker.asContextElement(true)) { transferHistory.deleteEntry(NONEXISTENT_ROW) }
            try {
                withTimeout(ShortcutDevice.TIMEOUT_MS) { entered.await() }
                block().also { check(!barrier.isCompleted) { "History writer was released early" } }
            } finally {
                release.countDown()
            }
        }
    }

    private companion object {
        const val NONEXISTENT_ROW = -1L
        const val WRITER_TIMEOUT_SECONDS = 60L
    }
}
