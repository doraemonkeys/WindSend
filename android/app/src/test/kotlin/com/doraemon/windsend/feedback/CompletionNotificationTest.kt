package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.DownloadPublication
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.redactsOnLockScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                assertEquals(NotificationTarget.History(id), target(ClipboardOutcome.Reply(reply), id))
            }
        }
    }

    @Test
    fun actionsWithoutNewContentDoNotOpenANonexistentHistoryEntry() {
        val results = listOf(
            ClipboardOutcome.Pushed,
            ClipboardOutcome.EmptyLocal,
            ClipboardOutcome.Reply(ClipboardReceipt.Empty),
            ClipboardOutcome.Reply(ClipboardReceipt.Echo("unchanged")),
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

    @Test
    fun standaloneDownloadsRedactFileNameOnLockScreenWhileBatchSummariesDoNot() {
        val item = SavedDownloadItem("secret.pdf", "secret.pdf", 128L, DownloadTargetBucket.FILES, "content://saved/1", "application/pdf")
        val result = DownloadResult(
            fileCount = 1, createdDirectoryCount = 0, totalBytes = item.sizeBytes, elapsedMs = 1L,
            averageBytesPerSecond = 128L, peakConnections = 1, reusedSessions = 0,
            connectionMode = ConnectionMode.DIRECT, savedItems = listOf(item),
        )
        assertFalse(CompletedTransfer.Downloaded(result, DownloadPublication.NotApplicable).redactsOnLockScreen)
        for (write in DownloadClipboardResult.entries) {
            assertTrue(CompletedTransfer.Downloaded(result, write).redactsOnLockScreen)
        }
    }
}
