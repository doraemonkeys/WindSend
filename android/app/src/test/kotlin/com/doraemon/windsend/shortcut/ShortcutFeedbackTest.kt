package com.doraemon.windsend.shortcut

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.clipboard.localCopySource
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.feedback.FileOpenTarget
import com.doraemon.windsend.feedback.FileShareTarget
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.DownloadPublication
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFailureKind
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ShortcutFeedbackTest {
    private val diagnostics = DiagnosticRecorder()
    private val directories = SaveDirectoryConfig()
    private val saved = SavedDownloadItem(
        "file.txt", "file.txt", 3, DownloadTargetBucket.FILES, "content://saved/42", "text/plain",
    )
    private val result = DownloadResult(
        fileCount = 1, createdDirectoryCount = 0, totalBytes = saved.sizeBytes, elapsedMs = 1,
        averageBytesPerSecond = 1, peakConnections = 1, reusedSessions = 0, connectionMode = ConnectionMode.DIRECT,
        savedItems = listOf(saved),
    )

    private fun files(clipboard: DownloadPublication, download: DownloadResult = result) = ClipboardOutcome.Files(
        TransferOutcome.Success("id", "Home", TransferDirection.DOWNLOAD, CompletedTransfer.Downloaded(download, clipboard)),
    )

    private fun ClipboardOutcome.feedback() = ShortcutFeedback(this, directories)

    @Test
    fun overlayPresentationMatchesOutcomeCategory() {
        val text = RemoteClip.Text("test")
        val copied = ClipboardOutcome.Reply(ClipboardReceipt.Received(text, ClipboardWriteResult.WRITTEN))
        val deferred = ClipboardOutcome.Reply(ClipboardReceipt.Received(text, ClipboardWriteResult.NEWER_CLIP))
        assertNull(copied.feedback().fileActions)
        assertNull(deferred.feedback().fileActions)
        assertEquals(ShortcutStatus.SUCCESS, ClipboardOutcome.Pushed.feedback().status)
        assertEquals(ShortcutPresentation.BRIEF, ClipboardOutcome.Pushed.feedback().presentation)
        for (empty in listOf(ClipboardOutcome.EmptyLocal, ClipboardOutcome.Reply(ClipboardReceipt.Empty))) {
            assertEquals(ShortcutStatus.EMPTY, empty.feedback().status)
            assertEquals(ShortcutPresentation.EMPTY_NOTICE, empty.feedback().presentation)
        }
        assertEquals(ShortcutStatus.SUCCESS, copied.feedback().status)
        assertEquals(ShortcutStatus.NOTICE, deferred.feedback().status)
        assertEquals(ShortcutPresentation.BRIEF, copied.feedback().presentation)
        assertEquals(ShortcutPresentation.INTERACTIVE, deferred.feedback().presentation)
        assertEquals(ShortcutPresentation.FILE_ACTIONS, files(DownloadClipboardResult.FILE).feedback().presentation)
        assertEquals(ShortcutPresentation.INTERACTIVE, files(DownloadClipboardResult.WRITE_FAILED).feedback().presentation)
    }

    @Test
    fun savedFilesAndImagesKeepOpenAndShareDuringLocalCopyRecovery() {
        val image = RemoteClip.File("content://saved/image", "image/png", "photo.png", 10)
        val copied = ClipboardOutcome.Reply(ClipboardReceipt.Received(image, ClipboardWriteResult.WRITTEN))
        assertEquals(ShortcutPresentation.FILE_ACTIONS, copied.feedback().presentation)
        assertNull(copied.localCopySource)

        val deferred = ClipboardOutcome.Reply(ClipboardReceipt.Received(image, ClipboardWriteResult.NEWER_CLIP))
        val denied = files(DownloadClipboardResult.WRITE_FAILED)
        for ((outcome, expectedUri) in listOf(deferred to image.uri, denied to saved.locationUri)) {
            val feedback = outcome.feedback()
            val actions = checkNotNull(feedback.fileActions)
            val file = actions.open as FileOpenTarget.SingleFile
            assertEquals(expectedUri, file.uri)
            assertEquals(FileShareTarget(listOf(file.uri), file.mimeType), actions.share)
            assertNotNull(outcome.localCopySource)
            assertEquals(ShortcutPresentation.INTERACTIVE, feedback.presentation)
        }
    }

    @Test
    fun failedLocalWriteAllowsCopyButNeverAuthorizesANewDownload() {
        val peer = DeviceProfile("id", "Home", "127.0.0.1", secretKeyHex = "key", trustedCertificatePem = "cert")
        val incompleteWrites = listOf(
            DownloadClipboardResult.NEWER_CLIP, DownloadClipboardResult.UNVERIFIED_CLIP, DownloadClipboardResult.WRITE_FAILED,
        )
        for (write in incompleteWrites) {
            val received = files(write)
            val completed = ShortcutState.Finished(peer, received)
            assertFalse(completed.canRetry)
            assertNotNull(received.localCopySource)
            assertEquals(ShortcutStatus.NOTICE, received.feedback().status)
            assertEquals(ShortcutPresentation.INTERACTIVE, received.feedback().presentation)
        }
        val failed = ClipboardOutcome.TransferFailed(TransferOutcome.Failed(peer.id, peer.name, TransferDirection.DOWNLOAD))
        assertNull(failed.localCopySource)
        assertEquals(ShortcutStatus.FAILURE, failed.feedback().status)
        assertEquals(ShortcutPresentation.INTERACTIVE, failed.feedback().presentation)
    }

    @Test
    fun anOccupiedFileSlotIsAnInteractiveNoticeForBothDirections() {
        for (direction in TransferDirection.entries) {
            val rejected = TransferOutcome.Failed("id", "Home", direction, TransferFailureKind.DEVICE_BUSY_LOCAL)
            val feedback = ClipboardOutcome.TransferFailed(rejected).feedback()
            assertEquals(ShortcutStatus.BUSY, feedback.status)
            assertEquals(ShortcutPresentation.INTERACTIVE, feedback.presentation)
            assertNull(feedback.fileActions)
        }
    }

    @Test
    fun skippedEmptyFoldersKeepTheNoticeWithoutFileButtons() {
        val empty = result.copy(fileCount = 0, totalBytes = 0, skippedEmptyDirectoryCount = 1, savedItems = emptyList())
        val skipped = files(DownloadPublication.NotApplicable, empty)
        assertNull(skipped.feedback().fileActions)
        assertNull(skipped.localCopySource)
        assertEquals(ShortcutPresentation.INTERACTIVE, skipped.feedback().presentation)
    }

    @Test
    fun deniedFileWriteKeepsTheSavedFileAndAllowsLocalRecoveryOnlyForAStandaloneFile() = runTest {
        val clip = RemoteClipboard { _, _ -> error("unexpected text or image") }
        val denied = DownloadClipboard { _, _ -> DownloadClipboardResult.SOURCE_UNAVAILABLE }
        val source = files(DownloadClipboardResult.UNVERIFIED_CLIP).localCopySource as CopySource.SavedFile
        val blocked = LocalCopy(clip, denied, diagnostics).publish(source, 10L)
        assertEquals(ClipboardOutcome.SavedCopy(source, DownloadClipboardResult.SOURCE_UNAVAILABLE), blocked)
        assertEquals(ShortcutStatus.NOTICE, blocked.feedback().status)
        assertNotNull(blocked.localCopySource)
        val retry = LocalCopy(clip, DownloadClipboard { item, at ->
            assertEquals(saved, item)
            assertEquals(11L, at)
            DownloadClipboardResult.TEXT
        }, diagnostics)
        val recovered = retry.publish(checkNotNull(blocked.localCopySource), 11L)
        assertEquals(ClipboardOutcome.SavedCopy(source, DownloadClipboardResult.TEXT), recovered)
        assertNull(recovered.localCopySource)
        assertNull(files(DownloadPublication.NotApplicable).localCopySource)
    }

    @Test
    fun localCopyUsesTheSavedClipAndPreservesAnyNewerEditEvenOnRetry() = runTest {
        val text = RemoteClip.Text("received")
        val blocked = ClipboardOutcome.Reply(ClipboardReceipt.Received(text, ClipboardWriteResult.FAILED))
        val clipboard = RemoteClipboard { clip, at ->
            assertEquals(text, clip)
            assertEquals(12L, at)
            ClipboardWriteResult.NEWER_CLIP
        }
        val files = DownloadClipboard { _, _ -> error("unexpected file write") }
        val stillBlocked = LocalCopy(clipboard, files, diagnostics).publish(checkNotNull(blocked.localCopySource), 12L)
        assertEquals(ClipboardOutcome.Reply(ClipboardReceipt.Received(text, ClipboardWriteResult.NEWER_CLIP)), stillBlocked)
        assertNotNull(stillBlocked.localCopySource)
    }
}
