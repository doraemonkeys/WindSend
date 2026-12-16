package com.doraemon.windsend.shortcut

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardStatus
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutFeedbackTest {
    private val diagnostics = DiagnosticRecorder()
    private val saved = SavedDownloadItem(
        "file.txt", "file.txt", 3, DownloadTargetBucket.FILES, "content://saved/42", "text/plain",
    )
    private val result = DownloadResult(
        fileCount = 1, createdDirectoryCount = 0, totalBytes = saved.sizeBytes, elapsedMs = 1,
        averageBytesPerSecond = 1, peakConnections = 1, reusedSessions = 0, connectionMode = ConnectionMode.DIRECT,
        savedItems = listOf(saved),
    )

    private fun files(clipboard: DownloadClipboardResult) = ClipboardOutcome.Files(
        TransferOutcome.Success("id", "Home", TransferDirection.DOWNLOAD, CompletedTransfer.Downloaded(result, clipboard)),
    )

    @Test
    fun onlyInteractiveResultsHoldTheLauncher() {
        val text = RemoteClip.Text("test")
        val copied = ClipboardOutcome.Received(ClipboardReceipt.Received(text, ClipboardWriteResult.WRITTEN))
        val deferred = ClipboardOutcome.Received(ClipboardReceipt.Received(text, ClipboardWriteResult.NEWER_CLIP))
        assertEquals(ShortcutPresentation.TOAST, ClipboardOutcome.Pushed.presentation(false, true))
        assertEquals(ShortcutPresentation.TOAST, ClipboardOutcome.EmptyLocal.presentation(false, true))
        assertEquals(ShortcutPresentation.SYSTEM_CLIPBOARD, copied.presentation(false, true))
        assertEquals(ShortcutPresentation.TOAST, copied.presentation(false, false))
        assertEquals(ShortcutPresentation.INTERACTIVE, deferred.presentation(false, true))
        assertEquals(ShortcutPresentation.FILE_ACTIONS, files(DownloadClipboardResult.FILE).presentation(true, true))
        assertEquals(ShortcutPresentation.INTERACTIVE, files(DownloadClipboardResult.FAILED).presentation(true, true))
    }

    @Test
    fun deniedFileWriteKeepsTheSavedFileAndAllowsLocalRecoveryOnlyForAStandaloneFile() = runTest {
        val clip = RemoteClipboard { _, _ -> error("unexpected text or image") }
        val denied = DownloadClipboard { _, _ -> throw SecurityException("permission revoked") }
        val blocked = files(DownloadClipboardResult.UNVERIFIED_CLIP).copySaved(clip, denied, 10L, diagnostics, "test")
        assertEquals(files(DownloadClipboardResult.FAILED), blocked)
        assertEquals(ClipboardStatus.NOTICE, blocked.status)
        assertTrue(blocked.canCopy)
        val recovered = blocked.copySaved(clip, DownloadClipboard { item, at ->
            assertEquals(saved, item)
            assertEquals(11L, at)
            DownloadClipboardResult.TEXT
        }, 11L, diagnostics, "test")
        assertEquals(files(DownloadClipboardResult.TEXT), recovered)
        assertFalse(recovered.canCopy)
        assertFalse(files(DownloadClipboardResult.NOT_APPLICABLE).canCopy)
    }

    @Test
    fun localCopyUsesTheSavedClipAndPreservesAnyNewerEditEvenOnRetry() = runTest {
        val text = RemoteClip.Text("received")
        val blocked = ClipboardOutcome.Received(ClipboardReceipt.Received(text, ClipboardWriteResult.FAILED))
        val clipboard = RemoteClipboard { clip, at ->
            assertEquals(text, clip)
            assertEquals(12L, at)
            ClipboardWriteResult.NEWER_CLIP
        }
        val files = DownloadClipboard { _, _ -> error("unexpected file write") }
        val stillBlocked = blocked.copySaved(clipboard, files, 12L, diagnostics, "test")
        assertEquals(ClipboardOutcome.Received(ClipboardReceipt.Received(text, ClipboardWriteResult.NEWER_CLIP)), stillBlocked)
        assertTrue(stillBlocked.canCopy)
    }
}
