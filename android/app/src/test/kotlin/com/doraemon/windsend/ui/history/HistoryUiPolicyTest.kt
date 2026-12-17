package com.doraemon.windsend.ui.history

import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryDirectionFilter
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryFileOrigin
import com.doraemon.windsend.history.HistoryFilesPayload
import com.doraemon.windsend.history.HistoryPeerOption
import com.doraemon.windsend.history.HistoryQuery
import com.doraemon.windsend.history.HistoryTabFilter
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryUiPolicyTest {
    @Test
    fun reloadPlannerTriggersPullSpinnerStrictlyOnManualRefreshIncrement() {
        val defaultFilter = HistoryFilterState()
        val textFilter = defaultFilter.copy(tab = HistoryTabFilter.TEXT)

        val initial = HistoryReloadPlanner.classifyTrigger(
            isInitialLoad = true,
            previousFilter = defaultFilter,
            currentFilter = defaultFilter,
            previousManualRefreshTick = 0,
            currentManualRefreshTick = 0,
        )
        assertEquals(HistoryLoadTrigger.INITIAL, initial)
        assertFalse(HistoryReloadPlanner.shouldShowPullSpinner(initial))

        // First pull-to-refresh shows spinner and resets page fetch depth to default page size.
        val firstPull = HistoryReloadPlanner.classifyTrigger(
            isInitialLoad = false,
            previousFilter = defaultFilter,
            currentFilter = defaultFilter,
            previousManualRefreshTick = 0,
            currentManualRefreshTick = 1,
        )
        assertEquals(HistoryLoadTrigger.MANUAL_REFRESH, firstPull)
        assertTrue(HistoryReloadPlanner.shouldShowPullSpinner(firstPull))
        assertEquals(HistoryQuery.DEFAULT_PAGE_SIZE, HistoryReloadPlanner.computeFetchLimit(firstPull, loadedEntryCount = 90))

        // Subsequent pin/delete/background insert with unchanged manualRefreshTick (= 1) must NOT flash spinner.
        val repoUpdateAfterPull = HistoryReloadPlanner.classifyTrigger(
            isInitialLoad = false,
            previousFilter = defaultFilter,
            currentFilter = defaultFilter,
            previousManualRefreshTick = 1,
            currentManualRefreshTick = 1,
        )
        assertEquals(HistoryLoadTrigger.REPOSITORY_CHANGE, repoUpdateAfterPull)
        assertFalse(HistoryReloadPlanner.shouldShowPullSpinner(repoUpdateAfterPull))
        assertEquals(90, HistoryReloadPlanner.computeFetchLimit(repoUpdateAfterPull, loadedEntryCount = 90))

        // Filter change after a prior manual refresh resets fetch limit and must NOT flash spinner.
        val filterSwitch = HistoryReloadPlanner.classifyTrigger(
            isInitialLoad = false,
            previousFilter = defaultFilter,
            currentFilter = textFilter,
            previousManualRefreshTick = 1,
            currentManualRefreshTick = 1,
        )
        assertEquals(HistoryLoadTrigger.FILTER_CHANGE, filterSwitch)
        assertFalse(HistoryReloadPlanner.shouldShowPullSpinner(filterSwitch))
        assertEquals(HistoryQuery.DEFAULT_PAGE_SIZE, HistoryReloadPlanner.computeFetchLimit(filterSwitch, loadedEntryCount = 90))
    }

    @Test
    fun reconcilePeerFilterDropsDeletedPeersAndKeepsActiveOnes() {
        val peers = listOf(
            HistoryPeerOption(deviceId = "dev-a", snapshotName = "MacBook"),
            HistoryPeerOption(deviceId = "dev-b", snapshotName = "Windows"),
        )
        assertNull(HistoryReloadPlanner.reconcilePeerFilter(null, peers))
        assertEquals("dev-b", HistoryReloadPlanner.reconcilePeerFilter("dev-b", peers))
        assertNull(HistoryReloadPlanner.reconcilePeerFilter("dev-deleted", peers))
        assertNull(HistoryReloadPlanner.reconcilePeerFilter("dev-a", emptyList()))
    }

    @Test
    fun actionPolicyDifferentiatesIncomingAndOutgoingBatchesWithoutDuplicateResend() {
        val filePayload = HistoryFilesPayload(
            items = listOf(
                HistoryFileItem(name = "a.pdf", sizeBytes = 100L),
                HistoryFileItem(name = "b.pdf", sizeBytes = 200L),
            ),
            totalBytes = 300L,
        )
        val dirOnlyPayload = HistoryFilesPayload(
            items = listOf(HistoryFileItem(name = "EmptyDir", isDirectory = true)),
            totalBytes = 0L,
        )

        val incomingBatch = sampleEntry(
            contentType = HistoryContentType.BATCH,
            direction = HistoryDirection.INCOMING,
            payload = filePayload,
        )
        val incomingPlan = HistoryActionPolicy.detailActionPlan(incomingBatch)
        assertEquals(HistoryDetailPrimaryAction.OpenSavedFolder, incomingPlan.primaryAction)
        assertTrue(incomingPlan.showSeparateResendButton)
        assertTrue(incomingPlan.supportsShare)
        assertTrue(HistoryActionPolicy.supportsOpenSavedFolder(incomingBatch))

        val outgoingBatch = sampleEntry(
            contentType = HistoryContentType.BATCH,
            direction = HistoryDirection.OUTGOING,
            payload = filePayload,
        )
        val outgoingPlan = HistoryActionPolicy.detailActionPlan(outgoingBatch)
        assertEquals(HistoryDetailPrimaryAction.ResendToDevice, outgoingPlan.primaryAction)
        assertFalse("Outgoing batch must not duplicate resend button", outgoingPlan.showSeparateResendButton)
        assertTrue(outgoingPlan.supportsShare)
        assertFalse(HistoryActionPolicy.supportsOpenSavedFolder(outgoingBatch))

        val emptyDirBatch = sampleEntry(
            contentType = HistoryContentType.BATCH,
            direction = HistoryDirection.OUTGOING,
            payload = dirOnlyPayload,
        )
        assertFalse(HistoryActionPolicy.detailActionPlan(emptyDirBatch).supportsShare)
        assertFalse(HistoryActionPolicy.supportsSystemShare(emptyDirBatch))
    }

    private val download = HistoryFileItem(
        name = "report.txt",
        mimeType = "text/plain",
        locationUri = "content://downloads/42",
        uriAccess = HistoryUriAccess.PERSISTENT,
        origin = HistoryFileOrigin.StandaloneDownload(DownloadTargetBucket.FILES),
    )

    @Test
    fun downloadCopyIsSecondaryAndIndependentOfAnyPendingOffer() {
        for ((type, primary) in listOf(
            HistoryContentType.FILE to HistoryDetailPrimaryAction.OpenFile,
            HistoryContentType.IMAGE to HistoryDetailPrimaryAction.PreviewImage,
        )) {
            val file = if (type == HistoryContentType.IMAGE) download.copy(name = "a.png", mimeType = "image/png") else download
            val entry = sampleEntry(type, HistoryDirection.INCOMING, HistoryFilesPayload(listOf(file)))
            val plan = HistoryActionPolicy.detailActionPlan(entry.copy(diagnosticOpId = "download"))
            assertEquals(primary, plan.primaryAction)
            assertTrue(plan.supportsShare)
            assertTrue(plan.showSeparateResendButton)
            val copy = checkNotNull(plan.downloadCopy)
            assertEquals("download", copy.incomingOpId)
            assertEquals(file.locationUri, copy.item.locationUri)
            assertEquals(copy.item, HistoryActionPolicy.detailActionPlan(entry).downloadCopy?.item)
            assertNull(HistoryActionPolicy.detailActionPlan(entry.copy(direction = HistoryDirection.OUTGOING)).downloadCopy)
        }
    }

    @Test
    fun incompleteOrUncertifiedFileRowsKeepExistingActionsWithoutCopy() {
        val rows = listOf(
            download.copy(origin = HistoryFileOrigin.Unspecified),
            download.copy(uriAccess = HistoryUriAccess.TEMPORARY),
            download.copy(uriAccess = HistoryUriAccess.UNAVAILABLE),
            download.copy(isDirectory = true),
            download.copy(locationUri = null),
            download.copy(mimeType = ""),
        ).map { HistoryFilesPayload(listOf(it)) } + listOf(
            HistoryFilesPayload(listOf(download), totalFileCount = 2),
            HistoryFilesPayload(listOf(download), totalDirectoryCount = 1),
        )
        for (payload in rows) {
            val entry = sampleEntry(HistoryContentType.FILE, HistoryDirection.INCOMING, payload)
            val plan = HistoryActionPolicy.detailActionPlan(entry)
            assertEquals(HistoryDetailPrimaryAction.OpenFile, plan.primaryAction)
            assertNull(plan.downloadCopy)
        }
    }

    @Test
    fun downloadFeedbackUsesTheWrittenTypeAndOnlyProbesUnreadableFilesOnFailure() = runBlocking {
        val entry = sampleEntry(HistoryContentType.FILE, HistoryDirection.INCOMING, HistoryFilesPayload(listOf(download)))
        val target = checkNotNull(HistoryActionPolicy.detailActionPlan(entry).downloadCopy)
        val image = target.copy(item = target.item.copy(mimeType = "IMAGE/PNG"))
        suspend fun message(result: DownloadClipboardResult, copy: HistoryDownloadCopy = target) =
            copy.feedbackFor(result) { error("unexpected provider read") }

        assertEquals(R.string.history_copied_text, message(DownloadClipboardResult.TEXT))
        // Undecodable text is published as a file, regardless of its declared MIME type.
        assertEquals(R.string.history_copied_file, message(DownloadClipboardResult.FILE))
        assertEquals(R.string.history_copied_image, message(DownloadClipboardResult.FILE, image))
        assertEquals(R.string.history_kept_newer_clipboard, message(DownloadClipboardResult.NEWER_CLIP))
        assertEquals(R.string.sync_clipboard_write_failed, message(DownloadClipboardResult.UNVERIFIED_CLIP))
        assertEquals(R.string.sync_clipboard_write_failed, target.feedbackFor(DownloadClipboardResult.FAILED) { true })
        assertEquals(R.string.history_file_unavailable, target.feedbackFor(DownloadClipboardResult.FAILED) {
            assertEquals(download.locationUri, it)
            false
        })
    }

    @Test
    fun onlyCompleteTextAllowsSharingAndResendingFromDetails() {
        val entry = sampleEntry(contentType = HistoryContentType.TEXT, direction = HistoryDirection.OUTGOING)
        val complete = HistoryTextContent.Complete("hello")
        val full = HistoryActionPolicy.detailActionPlan(entry, complete)
        assertEquals(HistoryDetailPrimaryAction.CopyText(complete), full.primaryAction)
        assertTrue(full.showSeparateResendButton)
        assertTrue(full.supportsShare)

        val prefix = HistoryTextContent.Partial("hel")
        val partial = HistoryActionPolicy.detailActionPlan(entry, prefix)
        assertEquals(HistoryDetailPrimaryAction.CopyText(prefix), partial.primaryAction)
        assertFalse(partial.showSeparateResendButton)
        assertFalse(partial.supportsShare)

        for (content in listOf(null, HistoryTextContent.Unavailable)) {
            val plan = HistoryActionPolicy.detailActionPlan(entry, content)
            assertNull(plan.primaryAction)
            assertFalse(plan.showSeparateResendButton)
            assertFalse(plan.supportsShare)
        }
    }

    @Test
    fun ordinaryLongDocumentsStayInOneSelectableRange() {
        val line = "x".repeat(31) + "\n"
        val document = line.repeat(4_096).dropLast(1) + "!"
        for (text in listOf(document.take(32_769), document.take(88_000), document)) {
            val blocks = HistoryTextBlocks(text)
            assertEquals(1, blocks.count)
            assertEquals(text, blocks[0])
        }
    }

    @Test
    fun expensiveDocumentsUseBoundedLayoutsEvenBelowTheTotalSizeLimit() {
        val line = "x".repeat(63) + "\n"
        assertEquals(1, HistoryTextBlocks("x".repeat(32_768)).count)
        assertTrue(HistoryTextBlocks("x".repeat(32_769)).count > 1)
        assertTrue(HistoryTextBlocks("x\n".repeat(4_096)).count > 1)
        assertTrue(HistoryTextBlocks(line.repeat(2_048) + "!").count > 1)
    }

    @Test
    fun textBlocksPreserveAllCharactersAndKeepSurrogatePairsAndLineEndingsIntact() {
        val line = "x".repeat(2_047)
        val original = line + "\uD83D\uDC4B" + "y".repeat(2_046) + "\r\n" + (line + "\n").repeat(64)
        val blocks = HistoryTextBlocks(original)
        val slices = (0 until blocks.count).map { blocks[it] }
        assertTrue(slices.size > 1)
        assertEquals(original, slices.joinToString(""))
        assertTrue(slices.none { it.last().isHighSurrogate() || it.last() == '\r' })
        assertEquals(1, HistoryTextBlocks(line.repeat(8)).count)
    }

    @Test
    fun thumbnailCacheKeySeparatesListAndDetailResolutionBuckets() {
        val uri = "content://media/external/images/42"
        val listKey = HistoryThumbnailLoader.cacheKey(uri, HistoryThumbnailLoader.DEFAULT_THUMB_PX)
        val detailKey = HistoryThumbnailLoader.cacheKey(uri, HistoryThumbnailLoader.DETAIL_PREVIEW_PX)
        assertNotEquals(listKey, detailKey)
    }

    @Test
    fun filterStateReportsActiveStatusAndBuildsQuery() {
        val base = HistoryFilterState()
        assertFalse(base.hasActiveFilter)

        val filtered = base.copy(
            tab = HistoryTabFilter.FILES,
            direction = HistoryDirectionFilter.OUTGOING,
            peerDeviceId = "dev-1",
            searchQuery = "report",
        )
        assertTrue(filtered.hasActiveFilter)
        val query = filtered.toQuery(offset = 30, limit = 60)
        assertEquals(HistoryTabFilter.FILES, query.tab)
        assertEquals(HistoryDirectionFilter.OUTGOING, query.direction)
        assertEquals("dev-1", query.peerDeviceId)
        assertEquals("report", query.searchQuery)
        assertEquals(30, query.offset)
        assertEquals(60, query.limit)
    }

    private fun sampleEntry(
        contentType: HistoryContentType,
        direction: HistoryDirection,
        payload: HistoryFilesPayload = HistoryFilesPayload.EMPTY,
    ): TransferHistoryEntry {
        return TransferHistoryEntry(
            id = 1L,
            createdAtEpochMs = 1_700_000_000_000L,
            direction = direction,
            contentType = contentType,
            peerDeviceId = "dev-1",
            peerDeviceName = "Desktop",
            dataSizeBytes = payload.totalBytes,
            isPinned = false,
            textPreview = if (contentType == HistoryContentType.TEXT) "hello" else null,
            filesPayload = payload,
        )
    }
}
