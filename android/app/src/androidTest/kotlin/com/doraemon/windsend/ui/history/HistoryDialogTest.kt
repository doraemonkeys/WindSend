package com.doraemon.windsend.ui.history

import android.database.sqlite.SQLiteDatabase
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.CopyDeferral
import com.doraemon.windsend.feedback.CopyOffer
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.SqliteTransferHistoryStore
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.client.MockWindSendTlsServer
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.sync.SelectionDevice
import com.doraemon.windsend.sync.withSelectionDevice
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryDialogTest {
    @Test
    fun cancellingDeleteKeepsTheOriginalWindow() = withDetail {
        cancelFromDetail(R.string.history_action_delete, app.getString(R.string.history_delete_title))
    }

    @Test
    fun cancellingDeleteKeepsTheVisibleBlockOfASpilledDocument() {
        val body = (1..4_500).joinToString("\n") { "History document line $it" }
        val blocks = HistoryTextBlocks(body)
        withDetail(body = body) {
            val first = awaitText(blocks[0])
            val list = generateSequence(first) { it.parent }.first { it.isScrollable }
            withTimeout(SCROLL_TIMEOUT_MS) {
                while (first.refresh() && first.isVisibleToUser && first.text.toString() == blocks[0]) {
                    check(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                    delay(SCROLL_SETTLE_MS)
                }
            }
            awaitText(blocks[1])
            cancelFromDetail(R.string.history_action_delete, app.getString(R.string.history_delete_title))
            awaitText(blocks[1])
        }
    }

    @Test
    fun openingAnotherNotificationReplacesDeleteConfirmationAndDetail() = withDetail {
        replaceDuringConfirmation(R.string.history_action_delete, app.getString(R.string.history_delete_title))
    }

    @Test
    fun openingAnotherNotificationReplacesSingleDeviceConfirmationAndDetail() = withDetail(PEER) {
        replaceDuringConfirmation(R.string.history_action_resend, app.getString(R.string.history_resend_confirm_title, PEER))
    }

    @Test
    fun openingAnotherNotificationReplacesDevicePickerAndDetail() = withDetail(PEER, "Laptop") {
        replaceDuringConfirmation(R.string.history_action_resend, app.getString(R.string.history_resend_select_device))
    }

    private suspend fun SelectionDevice.replaceDuringConfirmation(action: Int, title: String) {
        val history = app.appGraph.transferHistory
        val opId = UUID.randomUUID().toString()
        val replacement = "Replacement $opId"
        history.recordTextAsync(HistoryDirection.INCOMING, "other", "Other", replacement, opId)
        val entry = checkNotNull(history.incomingResult(opId))
        try {
            awaitText(app.getString(action)).clickButton()
            awaitText(app.getString(R.string.common_cancel), title)
            app.startActivity(MainActivity.createHistoryIntent(app, opId))
            val content = app.getString(R.string.history_detail_content)
            awaitText(replacement, content)

            // Reopen the same action to check which sheet now owns its cancellation.
            cancelFromDetail(action, title)
            awaitText(replacement, content)
            assertNotNull(history.getEntryById(entry.id))
        } finally {
            history.deleteEntry(entry.id)
        }
    }

    @Test
    fun failedDeleteAndClearKeepThePendingCopyUntilRetry() = withSelectionDevice("historyDialogs") {
        val graph = app.appGraph
        val history = graph.transferHistory
        val opId = UUID.randomUUID().toString()
        val text = "Pending $opId"
        val receipt = checkNotNull(history.recordTextAsync(HistoryDirection.INCOMING, "sender", PEER, text, opId))
        val entry = checkNotNull(history.incomingResult(opId))
        val source = CopySource.ReceivedClip(RemoteClip.Text(text), receipt)
        val offer = CopyOffer.Reply(ClipboardOrigin.Copy(PEER), opId, source)
        try {
            assertTrue(graph.copyRecovery.defer(offer, CopyDeferral.BACKGROUND))
            withRejectedDelete(entry.id) {
                ActivityScenario.launch<MainActivity>(MainActivity.createHistoryIntent(app, opId)).use {
                    awaitText(app.getString(R.string.history_action_delete)).clickButton()
                    awaitText(app.getString(R.string.common_delete), app.getString(R.string.history_delete_title))
                        .clickButton()
                    awaitText(app.getString(R.string.history_delete_failed))
                    assertTrue(graph.copyRecovery.items.any { it.target.opId == opId })

                    val more = awaitDescription(app.getString(R.string.history_more_actions))
                    more.clickButton()
                    awaitLabel(app.getString(R.string.history_menu_clear)) { it != more.windowId }.clickButton()
                    awaitText(app.getString(R.string.common_clear), app.getString(R.string.history_clear_title))
                        .clickButton()
                    awaitText(app.getString(R.string.history_clear_failed))
                    assertNotNull(history.getEntryById(entry.id))
                    assertTrue(graph.copyRecovery.items.any { it.target.opId == opId })
                }
            }
        } finally {
            history.deleteEntry(entry.id)
        }
        assertNull(history.getEntryById(entry.id))
        assertTrue(graph.copyRecovery.items.none { it.target.opId == opId })
    }

    @Test
    fun cancellingSingleDeviceConfirmationKeepsTheOriginalWindow() = withDetail(PEER) {
        cancelFromDetail(R.string.history_action_resend, app.getString(R.string.history_resend_confirm_title, PEER))
    }

    @Test
    fun cancellingDevicePickerKeepsTheOriginalWindow() = withDetail(PEER, "Laptop") {
        cancelFromDetail(R.string.history_action_resend, app.getString(R.string.history_resend_select_device))
    }

    @Test
    fun missingDeviceFeedbackIsInsideTheOriginalWindow() = withDetail {
        val button = awaitText(app.getString(R.string.history_action_resend))
        button.clickButton()
        val message = awaitText(app.getString(R.string.history_resend_no_devices))
        assertEquals(button.windowId, message.windowId)
    }

    private suspend fun SelectionDevice.withRejectedDelete(id: Long, test: suspend () -> Unit) {
        val path = app.getDatabasePath(SqliteTransferHistoryStore.DATABASE_NAME)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { db ->
            // Both confirmation paths must see a real rollback, scoped to this test's row.
            val trigger = "reject_delete_$id"
            db.execSQL(
                "CREATE TRIGGER $trigger BEFORE DELETE ON transfer_history WHEN OLD.id = $id " +
                    "BEGIN SELECT RAISE(ABORT, 'test rollback'); END",
            )
            try {
                test()
            } finally {
                db.execSQL("DROP TRIGGER $trigger")
            }
        }
    }

    private fun AccessibilityNodeInfo.clickButton() {
        // A system clipboard overlay from a previous test can still intercept screen coordinates.
        val button = generateSequence(this) { it.parent }.first { it.isClickable }
        check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private suspend fun SelectionDevice.cancelFromDetail(action: Int, title: String) {
        val button = awaitText(app.getString(action))
        button.clickButton()
        awaitText(app.getString(R.string.common_cancel), title).clickButton()
        // Reopening the same entry would show identical text but discard its scroll and selection.
        val restored = awaitText(app.getString(action), app.getString(R.string.history_detail_content))
        assertEquals(button.windowId, restored.windowId)
    }

    private fun withDetail(
        vararg deviceNames: String,
        body: String = "History ${UUID.randomUUID()}",
        verify: suspend SelectionDevice.() -> Unit,
    ) = withSelectionDevice("historyDialogs") {
        val graph = app.appGraph
        val history = graph.transferHistory
        val opId = UUID.randomUUID().toString()
        history.recordTextAsync(HistoryDirection.INCOMING, "sender", "Sender", body, opId)
        val entry = checkNotNull(history.incomingResult(opId))
        val devices = mutableListOf<DeviceProfile>()
        try {
            for (name in deviceNames) {
                val profile = DeviceProfile(
                    id = UUID.randomUUID().toString(), name = name, ip = "127.0.0.1",
                    secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                    trustedCertificatePem = TestCertificateAuthority.generateWindSendPair().caPem,
                    autoSelect = false,
                )
                devices += graph.deviceOperations.saveDevice(profile)
            }
            ActivityScenario.launch<MainActivity>(MainActivity.createHistoryIntent(app, opId)).use {
                awaitText(HistoryTextBlocks(body)[0], app.getString(R.string.history_detail_content))
                verify()
                assertNotNull(history.getEntryById(entry.id))
            }
        } finally {
            history.deleteEntry(entry.id)
            devices.forEach { graph.deviceOperations.deleteDevice(it.id) }
        }
    }

    private companion object {
        const val PEER = "Desktop"
        const val SCROLL_TIMEOUT_MS = 10_000L
        const val SCROLL_SETTLE_MS = 400L
    }
}
