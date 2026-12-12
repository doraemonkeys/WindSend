package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadClipboardTest {
    private val file = RouteTransferInfo("/remote/sample.txt", 25, PathType.FILE)
    private val folder = RouteTransferInfo("/remote/folder", 0, PathType.DIR)
    private val saved = SavedDownloadItem(
        "sample.txt", "sample.txt", file.size, DownloadTargetBucket.FILES, "content://saved/42", "text/plain",
    )
    private val result = DownloadResult(
        fileCount = 1,
        createdDirectoryCount = 0,
        totalBytes = file.size,
        elapsedMs = 1,
        averageBytesPerSecond = 1,
        peakConnections = 1,
        reusedSessions = 0,
        connectionMode = ConnectionMode.DIRECT,
        savedItems = listOf(saved),
    )
    private val diagnostics = DiagnosticRecorder()

    @Test
    fun standaloneFilePublishesOnceAndTracesWithoutContent() = runBlocking {
        val published = mutableListOf<SavedDownloadItem>()
        val clipboard = DownloadClipboard { item, requestedAt ->
            assertEquals(REQUESTED_AT, requestedAt)
            published.add(item)
            DownloadClipboardResult.TEXT
        }
        assertEquals(DownloadClipboardResult.TEXT, clipboard.submit(listOf(file)))
        assertEquals(listOf(saved), published)
        val event = diagnostics.recentEvents(query = OP_ID).single()
        assertEquals("TEXT", event.fields["outcome"])
        assertEquals("device", event.deviceId)
        assertTrue(saved.locationUri !in event.fields.values)
    }

    @Test
    fun directoriesAndBatchesDoNotPublishEvenWithOneRecordedItem() = runBlocking {
        val clipboard = DownloadClipboard { _, _ -> throw AssertionError("unexpected publication") }
        val nested = file.copy(savePath = "folder")
        val selections = listOf(
            listOf(file, file.copy(remotePath = "/remote/b.txt")),
            listOf(file, folder),
            listOf(folder, nested),
            listOf(nested),
            listOf(folder),
        )
        for (selection in selections) {
            assertEquals(DownloadClipboardResult.NOT_APPLICABLE, clipboard.submit(selection))
        }
    }

    @Test
    fun cancellationIsNotAClipboardFailure() {
        val clipboard = DownloadClipboard { _, _ -> throw CancellationException() }
        assertThrows(CancellationException::class.java) { runBlocking { clipboard.submit(listOf(file)) } }
    }

    private suspend fun DownloadClipboard.submit(items: List<RouteTransferInfo>) =
        publishIfStandalone(DownloadPlan.fromServerItems(items), result, REQUESTED_AT, diagnostics, OP_ID, "device")

    companion object {
        private const val REQUESTED_AT = 1234L
        private const val OP_ID = "op-download-test"
    }
}
