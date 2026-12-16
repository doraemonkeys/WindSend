package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.transfer.TransferDirection
import org.junit.Assert.assertEquals
import org.junit.Test

class CompletionNotificationTest {
    private fun target(result: ClipboardOutcome.Immediate, opId: String = "operation") =
        AppCompletion.Clipboard(opId, "Laptop", result).notificationTarget()

    @Test
    fun realDeliveriesOpenTheirOwnHistoryEvenWhenTheClipboardWriteFailsOrOnlyAPreviewRemains() {
        for (write in ClipboardWriteResult.entries) {
            val replies = listOf(
                ClipboardReceipt.Received(RemoteClip.Text("private"), write),
                ClipboardReceipt.Received(RemoteClip.File("content://saved/1", "image/png", "private.png", 8), write),
                ClipboardReceipt.TextReference(write, "private…"),
            )
            for ((index, reply) in replies.withIndex()) {
                val id = "received-$index"
                assertEquals(NotificationTarget.History(id), target(ClipboardOutcome.Received(reply), id))
            }
        }
    }

    @Test
    fun actionsWithoutNewContentDoNotOpenANonexistentHistoryEntry() {
        val results = listOf(
            ClipboardOutcome.Pushed,
            ClipboardOutcome.EmptyLocal,
            ClipboardOutcome.Received(ClipboardReceipt.Empty),
            ClipboardOutcome.Received(ClipboardReceipt.Echo("unchanged")),
        )
        results.forEach { assertEquals(NotificationTarget.MainApp, target(it)) }
    }

    @Test
    fun clipboardAndFileFailuresOpenDiagnosticsOnlyWithAnOperationId() {
        val error = ClipboardOutcome.Error(TransferDirection.DOWNLOAD, OperationFailure.NoLocalNetwork)
        assertEquals(NotificationTarget.Diagnostics("op-42"), target(error, "  op-42  "))
        assertEquals(NotificationTarget.MainApp, target(error, "   "))
        assertEquals(NotificationTarget.Diagnostics("op-42"), diagnosticsOrMain("  op-42  "))
        assertEquals(NotificationTarget.MainApp, diagnosticsOrMain(null))
        assertEquals(NotificationTarget.MainApp, diagnosticsOrMain("   "))
    }
}
