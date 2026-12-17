package com.doraemon.windsend.history

import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardReceiver
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class TransferHistoryRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun onlyCommittedUserDeletesRevokeTheExactIncomingRows() = runBlocking {
        val rows = InMemoryHistoryStore()
        val store = object : TransferHistoryStore by rows {
            var fail = true
            override fun deleteById(id: Long): HistoryDeletionBatch {
                if (fail) throw IOException("rollback")
                return rows.deleteById(id)
            }
        }
        val repo = TransferHistoryRepository(
            store, HistoryTextSpillStore(tempFolder.newFolder("links")), this, { HistoryRetentionPolicy(0, 0) },
        )
        fun receive(id: String) = checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", id, id))
        val first = receive("swap")
        repo.recordTextAsync(HistoryDirection.OUTGOING, "dev", "PC", "sent", "swap")
        val pinned = receive("pinned")
        val file = checkNotNull(repo.recordFileTransferAsync(
            HistoryDirection.INCOMING, "dev", "PC", listOf(HistoryFileItem("a")), 1L, diagnosticOpId = "file",
        ))
        val image = checkNotNull(repo.recordClipboardImageAsync(
            HistoryDirection.INCOMING, "dev", "PC", "a.png", 4L, "image/png", "content://a",
            HistoryUriAccess.PERSISTENT, "image",
        ))
        val firstId = checkNotNull(repo.incomingResult("swap")).id
        repo.setPinned(checkNotNull(repo.incomingResult("pinned")).id, true)
        assertTrue(runCatching { repo.deleteEntry(firstId) }.exceptionOrNull() is IOException)
        assertFalse(first.revokedByUser)
        store.fail = false
        val sent = repo.queryPage(HistoryQuery(direction = HistoryDirectionFilter.OUTGOING)).items.single()
        assertTrue(repo.deleteEntry(sent.id))
        assertFalse(first.revokedByUser)
        assertTrue(repo.deleteEntry(firstId))
        assertTrue(first.revokedByUser)
        assertFalse(file.revokedByUser)
        assertEquals(2, repo.clearHistory(includePinned = false))
        assertTrue(file.revokedByUser)
        assertTrue(image.revokedByUser)
        assertFalse(pinned.revokedByUser)
        assertEquals(1, repo.clearHistory(includePinned = true))
        assertTrue(pinned.revokedByUser)
        val retained = receive("retention")
        receive("newer")
        assertEquals(1, repo.runCleanup(HistoryRetentionPolicy(0, 1)).deletedByCount)
        assertFalse(retained.revokedByUser)
    }

    @Test
    fun failedClearAndMissingDeleteLeaveRowsCopiesAndSpilledTextAlone() = runBlocking {
        val rows = InMemoryHistoryStore()
        val store = object : TransferHistoryStore by rows {
            override fun deleteAll(includePinned: Boolean): HistoryDeletionBatch = throw IOException("rollback")
            override fun listReferencedPayloadFiles(): Set<String> = error("A rollback must not sweep files")
        }
        val discarded = mutableListOf<IncomingRecord>()
        val diagnostics = DiagnosticRecorder()
        val repo = TransferHistoryRepository(
            store, HistoryTextSpillStore(tempFolder.newFolder("rollback"), inlineMaxBytes = 4),
            this, { HistoryRetentionPolicy(0, 0) }, diagnostics, onIncomingDeleted = { discarded.add(it) },
        )
        val short = checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "ok", "short"))
        val long = checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "spilled body", "long"))
        val row = checkNotNull(repo.incomingResult("long"))
        assertNotNull(row.payloadFileName)
        assertTrue(repo.setPinned(row.id, true))
        val version = repo.changeVersion.value

        assertFalse(repo.deleteEntry(Long.MAX_VALUE))
        for (includePinned in listOf(false, true)) {
            assertTrue(runCatching { repo.clearHistory(includePinned) }.exceptionOrNull() is IOException)
            assertFalse(short.revokedByUser)
            assertFalse(long.revokedByUser)
            assertTrue(discarded.isEmpty())
            assertEquals(version, repo.changeVersion.value)
            assertNotNull(repo.incomingResult("short"))
            assertEquals(HistoryTextContent.Complete("spilled body"), repo.loadIncomingText("long"))
        }
        val failures = diagnostics.recentEvents(query = "history.delete.failed")
        assertEquals(setOf("false", "true"), failures.map { it.fields["includePinned"] }.toSet())
        assertEquals(2, failures.mapNotNull { it.opId }.distinct().size)
    }

    @Test
    fun failedOrphanLookupCannotUndoCommittedClearOrHideItsRefresh() = runBlocking {
        val rows = InMemoryHistoryStore()
        val discarded = mutableListOf<IncomingRecord>()
        val diagnostics = DiagnosticRecorder()
        val spill = HistoryTextSpillStore(tempFolder.newFolder("orphan-sweep"), inlineMaxBytes = 4)
        lateinit var repo: TransferHistoryRepository
        var versionAtSweep = -1L
        val store = object : TransferHistoryStore by rows {
            override fun listReferencedPayloadFiles(): Set<String> {
                versionAtSweep = repo.changeVersion.value
                throw IOException("private contents")
            }
        }
        repo = TransferHistoryRepository(
            store, spill, this, { HistoryRetentionPolicy(0, 0) }, diagnostics, onIncomingDeleted = { discarded.add(it) },
        )
        val removed = checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "delete me", "a"))
        val pinned = checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "keep me", "b"))
        val deletedFile = checkNotNull(repo.incomingResult("a")?.payloadFileName)
        assertTrue(repo.setPinned(checkNotNull(repo.incomingResult("b")).id, true))
        val version = repo.changeVersion.value

        assertEquals(1, repo.clearHistory(includePinned = false))
        assertEquals(version + 1, versionAtSweep)
        assertEquals(versionAtSweep, repo.changeVersion.value)
        assertNull(repo.incomingResult("a"))
        assertNull(spill.readSpilledText(deletedFile))
        assertEquals(HistoryTextContent.Complete("keep me"), repo.loadIncomingText("b"))
        assertTrue(removed.revokedByUser)
        assertFalse(pinned.revokedByUser)
        assertEquals(listOf(removed), discarded)
        val warning = diagnostics.recentEvents(query = "history.orphan_sweep.failed").single()
        assertEquals(DiagnosticLevel.WARN, warning.level)
        assertNotNull(warning.opId)
        assertEquals(diagnostics.recentEvents(query = "history.cleared").single().opId, warning.opId)
        assertTrue(diagnostics.recentEvents(query = "history.delete.failed").isEmpty())
        assertFalse(diagnostics.recentEvents().toString().contains("private contents"))
    }

    @Test
    fun failedObserverCannotInterruptOtherRevocationsOrRefresh() = runBlocking {
        val diagnostics = DiagnosticRecorder()
        val notified = mutableListOf<IncomingRecord>()
        val repo = TransferHistoryRepository(
            InMemoryHistoryStore(), HistoryTextSpillStore(tempFolder.newFolder("observer")),
            this, { HistoryRetentionPolicy(0, 0) }, diagnostics,
            onIncomingDeleted = {
                notified.add(it)
                if (notified.size == 1) error("observer failed")
            },
        )
        val receipts = listOf("one", "two").map { id ->
            checkNotNull(repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", id, id))
        }
        assertNotNull(repo.incomingResult("two"))
        val version = repo.changeVersion.value
        assertEquals(2, repo.clearHistory(includePinned = true))
        assertTrue(receipts.all { it.revokedByUser })
        assertEquals(receipts.toSet(), notified.toSet())
        assertEquals(version + 1, repo.changeVersion.value)
        assertEquals(1, diagnostics.recentEvents(query = "history.incoming.discard_failed").size)
    }

    @Test
    fun incomingTextDistinguishesCompleteTruncatedAndClearedRecords() = runBlocking {
        val repo = TransferHistoryRepository(
            store = InMemoryHistoryStore(),
            spillStore = HistoryTextSpillStore(
                tempFolder.newFolder("bounded-history"), inlineMaxBytes = 3, maxStoredBytes = 12, previewMaxChars = 4,
            ),
            scope = this,
            retentionPolicyProvider = { HistoryRetentionPolicy(maxDays = 30, maxCount = 100) },
        )
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "Laptop", "short", "whole")
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "Laptop", "way too long to store here", "partial")
        assertEquals(HistoryTextContent.Complete("short"), repo.loadIncomingText("whole"))
        assertEquals(HistoryTextContent.Partial("way too long"), repo.loadIncomingText("partial"))
        repo.clearHistory(includePinned = true)
        assertEquals(HistoryTextContent.Unavailable, repo.loadIncomingText("whole"))
    }

    @Test
    fun incomingLookupAndDetailsAgreeOnTheLongestReadableFragment() = runBlocking {
        val spill = HistoryTextSpillStore(
            tempFolder.newFolder("capped"), inlineMaxBytes = 4, maxStoredBytes = 12, previewMaxChars = 3,
        )
        val diagnostics = DiagnosticRecorder()
        val repo = TransferHistoryRepository(
            store = InMemoryHistoryStore(),
            spillStore = spill,
            scope = this,
            retentionPolicyProvider = { HistoryRetentionPolicy() },
            diagnostics = diagnostics,
        )
        val atLimit = "secret-\uD83D\uDC4B!"
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", atLimit, "limit")
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", atLimit + "\u5C3E", "over")
        val detail = checkNotNull(repo.incomingResult("over"))
        val listed = repo.queryPage(HistoryQuery()).items.single { it.id == detail.id }
        assertEquals(HistoryTextContent.Complete(atLimit), repo.loadIncomingText("limit"))
        assertEquals("sec", listed.textPreview)
        assertEquals(HistoryTextContent.Partial(atLimit), repo.loadTextContent(listed))
        assertEquals(HistoryTextContent.Partial(atLimit), repo.loadIncomingText("over"))

        assertTrue(spill.deleteSpilledFile(detail.payloadFileName))
        assertEquals(HistoryTextContent.Partial("sec"), repo.loadTextContent(listed))
        assertEquals(HistoryTextContent.Partial("sec"), repo.loadIncomingText("over"))
        val events = diagnostics.recentEvents(query = "history.text.incomplete")
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it.opId == "over" && !it.toString().contains("secret") })
    }

    @Test
    fun listProjectionLoadsOnlyMissingInlineBodiesAndSurvivesAnExpiredRow() = runBlocking {
        val store = InMemoryHistoryStore()
        val repo = TransferHistoryRepository(
            store = store,
            spillStore = HistoryTextSpillStore(tempFolder.newFolder("inline"), previewMaxChars = 5),
            scope = this,
            retentionPolicyProvider = { HistoryRetentionPolicy() },
        )
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "short", "short")
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "shorter", "long")
        val detail = checkNotNull(repo.incomingResult("long"))
        val rows = repo.queryPage(HistoryQuery()).items
        val listed = rows.single { it.id == detail.id }
        assertEquals(null, listed.inlineText)
        assertEquals(HistoryTextContent.Complete("short"), repo.loadTextContent(rows.single { it.id != detail.id }))
        assertEquals(HistoryTextContent.Complete("shorter"), repo.loadTextContent(detail))
        assertEquals(0, store.detailReadCount)
        assertEquals(HistoryTextContent.Complete("shorter"), repo.loadTextContent(listed))
        assertEquals(1, store.detailReadCount)
        assertTrue(repo.deleteEntry(listed.id))
        assertEquals(HistoryTextContent.Partial("short"), repo.loadTextContent(listed))
        assertEquals(HistoryTextContent.Unavailable, repo.loadIncomingText("long"))
        assertEquals(HistoryTextContent.Unavailable, repo.loadTextContent(listed.copy(textPreview = null)))
    }

    @Test
    fun failedSpillWriteAndUnverifiedLengthsNeverAuthorizeFullText() = runBlocking {
        // An ordinary file in place of the spill directory forces a real write failure.
        val repo = TransferHistoryRepository(
            store = InMemoryHistoryStore(),
            spillStore = HistoryTextSpillStore(tempFolder.newFile("not-a-dir"), inlineMaxBytes = 4, previewMaxChars = 3),
            scope = this,
            retentionPolicyProvider = { HistoryRetentionPolicy() },
        )
        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "history", "failed")
        val entry = checkNotNull(repo.incomingResult("failed"))
        assertEquals(null, entry.payloadFileName)
        assertEquals(HistoryTextContent.Partial("his"), repo.loadTextContent(entry))
        assertEquals(HistoryTextContent.Partial("his"), repo.loadIncomingText("failed"))
        assertEquals(HistoryTextContent.Partial("histo"), repo.loadTextContent(entry.copy(inlineText = "histo")))
        val unverified = entry.copy(inlineText = "history", textCharCount = null)
        assertEquals(HistoryTextContent.Partial("history"), repo.loadTextContent(unverified))
        assertEquals(HistoryTextContent.Unavailable, repo.loadTextContent(entry.copy(contentType = HistoryContentType.FILE)))
    }

    @Test
    fun failedAsyncInsertCleansUpSpilledTextWithoutBlockingCopyOrLaterWrites() = runTest {
        val failedOpId = "first-copy"
        val spillDir = tempFolder.newFolder("failed-insert")
        val spill = HistoryTextSpillStore(spillDir, inlineMaxBytes = 0)
        val rows = InMemoryHistoryStore()
        var spilledTextAtInsert: String? = null
        val store = object : TransferHistoryStore by rows {
            override fun insert(record: NewHistoryRecord): Long {
                if (record.diagnosticOpId != failedOpId) return rows.insert(record)
                // Assertions here would be caught by the repository's write failure handler.
                spilledTextAtInsert = spill.readSpilledText(record.payloadFileName)
                throw IOException("insert failed for $spilledTextAtInsert", SecurityException("private cause"))
            }
        }
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val repo = TransferHistoryRepository(
            store = store,
            spillStore = spill,
            scope = this,
            retentionPolicyProvider = { HistoryRetentionPolicy() },
            diagnostics = diagnostics,
            ioDispatcher = dispatcher,
            writeDispatcher = dispatcher,
        )
        val writes = mutableListOf<RemoteClip>()
        val receiver = ClipboardReceiver(
            clipboard = RemoteClipboard { clip, _ -> writes += clip; ClipboardWriteResult.WRITTEN },
            history = lazyOf(repo),
            diagnostics = diagnostics,
        ) { _, _ -> error("unexpected image") }

        val text = "private clipboard text"
        val receipt = withContext(DiagnosticOperationContext(failedOpId)) {
            receiver.text(ClipboardRequest("dev"), "PC", text)
        }
        val link = checkNotNull((receipt as ClipboardReceipt.Received).history)
        assertEquals(failedOpId, link.opId)
        assertEquals(ClipboardReceipt.Received(RemoteClip.Text(text), ClipboardWriteResult.WRITTEN, link), receipt)
        assertEquals(listOf(RemoteClip.Text(text)), writes)
        assertNull(spilledTextAtInsert)

        // Incoming lookups share the write queue, so a missing result here cannot be a pending insert.
        assertEquals(HistoryTextContent.Unavailable, repo.loadIncomingText(failedOpId))
        assertFalse(link.revokedByUser)
        assertEquals(text, spilledTextAtInsert)
        assertTrue(checkNotNull(spillDir.listFiles()).isEmpty())
        assertEquals(0L, repo.changeVersion.value)
        val events = diagnostics.recentEvents()
        val failure = events.single { it.event == "history.write.failed" }
        assertEquals(failedOpId, failure.opId)
        assertEquals("IOException", failure.fields["errorType"])
        assertEquals("SecurityException", failure.fields["causeType"])
        assertFalse(diagnostics.exportBundleText().contains("private"))
        assertFalse(events.any { it.event == "history.recorded" })
        assertFalse(events.any { it.toString().contains(text) })

        repo.recordTextAsync(HistoryDirection.INCOMING, "dev", "PC", "next", "second-copy")
        assertEquals(HistoryTextContent.Complete("next"), repo.loadIncomingText("second-copy"))
        assertEquals(1L, repo.changeVersion.value)
    }

    @Test
    fun recordsFiltersPaginatesAndResolvesFullTextWithoutLeakingTextToDiagnostics() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillStore = HistoryTextSpillStore(
            spillDir = tempFolder.newFolder("repo-spill"),
            inlineMaxBytes = 64,
            previewMaxChars = 24,
        )
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        val clock = AtomicLong(1_700_000_000_000L)

        try {
            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { HistoryRetentionPolicy(maxDays = 30, maxCount = 100) },
                diagnostics = diagnostics,
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { clock.getAndAdd(1_000L) },
            )

            // 1. Record short inline text, large spilled text, incoming image, and outgoing batch
            repo.recordTextAsync(
                direction = HistoryDirection.INCOMING,
                peerDeviceId = "dev-a",
                peerDeviceName = "MacBook",
                text = "short-secret-clipboard",
                diagnosticOpId = "op-1",
            )
            val hugeText = "LONG_PAYLOAD_" + "x".repeat(200)
            repo.recordTextAsync(
                direction = HistoryDirection.OUTGOING,
                peerDeviceId = "dev-b",
                peerDeviceName = "WindowsPC",
                text = hugeText,
                diagnosticOpId = "op-2",
            )
            assertEquals(HistoryTextContent.Complete("short-secret-clipboard"), repo.loadIncomingText("op-1"))
            assertEquals(HistoryTextContent.Unavailable, repo.loadIncomingText("op-2"))
            assertEquals(null, repo.incomingResult("op-2"))
            assertEquals(null, repo.incomingResult("missing"))
            repo.recordClipboardImageAsync(
                direction = HistoryDirection.INCOMING,
                peerDeviceId = "dev-a",
                peerDeviceName = "MacBook",
                fileName = "shot.png",
                sizeBytes = 2048L,
                mimeType = "image/png",
                locationUri = "content://media/external/images/42",
                uriAccess = HistoryUriAccess.PERSISTENT,
                diagnosticOpId = "op-3",
            )
            repo.recordFileTransferAsync(
                direction = HistoryDirection.OUTGOING,
                peerDeviceId = "dev-b",
                peerDeviceName = "WindowsPC",
                items = listOf(
                    HistoryFileItem(name = "a.pdf", sizeBytes = 500L, uriAccess = HistoryUriAccess.TEMPORARY),
                    HistoryFileItem(name = "b.pdf", sizeBytes = 700L, uriAccess = HistoryUriAccess.TEMPORARY),
                ),
                totalBytes = 1200L,
                diagnosticOpId = "op-4",
            )

            // Verify all 4 entries stored and ordered newest-first.
            val allPage = repo.queryPage(HistoryQuery(limit = 10, offset = 0))
            assertEquals(4, allPage.items.size)
            assertFalse(allPage.hasMore)
            assertEquals(HistoryContentType.BATCH, allPage.items[0].contentType)
            assertEquals(HistoryContentType.IMAGE, allPage.items[1].contentType)
            assertEquals(HistoryContentType.TEXT, allPage.items[2].contentType)
            assertEquals(HistoryContentType.TEXT, allPage.items[3].contentType)

            // SQL-level FILES tab filters directly without empty pages.
            val filesPage = repo.queryPage(HistoryQuery(tab = HistoryTabFilter.FILES, limit = 1, offset = 0))
            assertEquals(1, filesPage.items.size)
            assertTrue(filesPage.hasMore)
            assertEquals(HistoryContentType.BATCH, filesPage.items[0].contentType)

            // Direction + peer + search filters combine cleanly.
            val incomingFromA = repo.queryPage(
                HistoryQuery(
                    direction = HistoryDirectionFilter.INCOMING,
                    peerDeviceId = "dev-a",
                    searchQuery = "shot",
                ),
            )
            assertEquals(1, incomingFromA.items.size)
            assertEquals("shot.png", incomingFromA.items.first().filesPayload.firstItem?.name)

            // Full text loads from preview fast-path AND from spill file.
            assertEquals(HistoryTextContent.Complete("short-secret-clipboard"), repo.loadTextContent(allPage.items[3]))
            assertEquals(HistoryTextContent.Complete(hugeText), repo.loadTextContent(allPage.items[2]))

            // Diagnostics must record metadata but NEVER raw clipboard text.
            val events = diagnostics.recentEvents(query = "history.recorded")
            assertEquals(4, events.size)
            assertFalse(events.any { it.toString().contains("short-secret-clipboard") })
            assertFalse(events.any { it.toString().contains("LONG_PAYLOAD_") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enforcesPinOrderingRetentionCleanupAndDeletesSpillFiles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillDir = tempFolder.newFolder("cleanup-spill")
        val spillStore = HistoryTextSpillStore(spillDir = spillDir, inlineMaxBytes = 16)
        val baseTime = 1_700_000_000_000L
        var nowMs = baseTime

        try {
            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { HistoryRetentionPolicy(maxDays = 7, maxCount = 2) },
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs },
                autoCleanupWriteInterval = 100,
                autoCleanupTimeIntervalMs = TimeUnit.DAYS.toMillis(365),
            )

            // Old record (10 days ago) - pinned, must survive age & count cleanup!
            nowMs = baseTime - TimeUnit.DAYS.toMillis(10)
            repo.recordTextAsync(HistoryDirection.INCOMING, "dev-1", "PC", "pinned-old-spilled-payload-0123456789")
            val pinnedId = repo.queryPage(HistoryQuery()).items.first().id
            assertTrue(repo.setPinned(pinnedId, true))

            // Old unpinned record (10 days ago) - should be removed by age cleanup.
            nowMs = baseTime - TimeUnit.DAYS.toMillis(10) + 1_000L
            repo.recordTextAsync(HistoryDirection.INCOMING, "dev-1", "PC", "expired-spilled-payload-0123456789")
            val expiredFile = repo.queryPage(HistoryQuery()).items.first { !it.isPinned }.payloadFileName
            assertNotNull(expiredFile)

            // 3 recent unpinned records (exceeds maxCount = 2 by 1).
            nowMs = baseTime - 3_000L
            repo.recordTextAsync(HistoryDirection.OUTGOING, "dev-1", "PC", "recent-1")
            nowMs = baseTime - 2_000L
            repo.recordTextAsync(HistoryDirection.OUTGOING, "dev-1", "PC", "recent-2")
            nowMs = baseTime - 1_000L
            repo.recordTextAsync(HistoryDirection.OUTGOING, "dev-1", "PC", "recent-3")

            nowMs = baseTime
            val summary = repo.runCleanup(policy = HistoryRetentionPolicy(maxDays = 7, maxCount = 2))
            assertEquals(1, summary.deletedByAge)
            assertEquals(1, summary.deletedByCount)
            assertEquals(null, spillStore.readSpilledText(expiredFile))

            val remaining = repo.queryPage(HistoryQuery()).items
            assertEquals(3, remaining.size)
            assertTrue("Pinned entry must come first", remaining[0].isPinned)
            assertEquals(pinnedId, remaining[0].id)
            assertEquals("recent-3", remaining[1].textPreview)
            assertEquals("recent-2", remaining[2].textPreview)

            // Clear unpinned preserves pinned entry; clear all removes everything including spill file.
            val clearedUnpinned = repo.clearHistory(includePinned = false)
            assertEquals(2, clearedUnpinned)
            assertEquals(1, repo.queryPage(HistoryQuery()).items.size)
            assertNotNull(repo.getEntryById(pinnedId))

            val clearedAll = repo.clearHistory(includePinned = true)
            assertEquals(1, clearedAll)
            assertEquals(0, repo.queryPage(HistoryQuery()).items.size)
            assertEquals(null, repo.getEntryById(pinnedId))
            assertEquals(0, spillDir.listFiles()?.size ?: 0)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun unlimitedRetentionPolicySkipsBothAgeAndCountPruning() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillStore = HistoryTextSpillStore(spillDir = tempFolder.newFolder("unlimited"))
        val nowMs = 1_700_000_000_000L

        try {
            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { HistoryRetentionPolicy(maxDays = 0, maxCount = 0) },
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs - TimeUnit.DAYS.toMillis(500) },
            )
            repeat(5) { idx ->
                repo.recordTextAsync(HistoryDirection.INCOMING, "dev-1", "PC", "msg-$idx")
            }
            val summary = repo.runCleanup(policy = HistoryRetentionPolicy(maxDays = 0, maxCount = 0))
            assertEquals(0, summary.totalDeletedRecords)
            assertEquals(5, repo.queryPage(HistoryQuery()).items.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun policyChangeCleanupImmediatelyEnforcesLatestTightenedLimitsAndPreservesPinned() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillDir = tempFolder.newFolder("policy-change-spill")
        val spillStore = HistoryTextSpillStore(spillDir = spillDir, inlineMaxBytes = 16)
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.INFO)
        val baseTime = 1_700_000_000_000L
        var nowMs = baseTime
        var activePolicy = HistoryRetentionPolicy(maxDays = 30, maxCount = 100)

        try {
            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { activePolicy },
                diagnostics = diagnostics,
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs },
                autoCleanupWriteInterval = 100,
                autoCleanupTimeIntervalMs = TimeUnit.DAYS.toMillis(365),
            )

            // 15-day-old pinned entry + 15-day-old unpinned spilled entry + 4 recent unpinned entries.
            nowMs = baseTime - TimeUnit.DAYS.toMillis(15)
            repo.recordTextAsync(HistoryDirection.INCOMING, "dev-1", "PC", "pinned-15d-payload-0123456789")
            val pinnedId = repo.queryPage(HistoryQuery()).items.first().id
            assertTrue(repo.setPinned(pinnedId, true))

            nowMs = baseTime - TimeUnit.DAYS.toMillis(15) + 1_000L
            repo.recordTextAsync(HistoryDirection.INCOMING, "dev-1", "PC", "expired-15d-payload-0123456789")
            val expiredSpill = repo.queryPage(HistoryQuery()).items.first { !it.isPinned }.payloadFileName
            assertNotNull(expiredSpill)

            repeat(4) { idx ->
                nowMs = baseTime - (4 - idx) * 1_000L
                repo.recordTextAsync(HistoryDirection.OUTGOING, "dev-1", "PC", "recent-$idx")
            }

            // Tighten retention limits in Settings -> immediate cleanup applies latest policy.
            nowMs = baseTime
            activePolicy = HistoryRetentionPolicy(maxDays = 7, maxCount = 2)
            val versionBefore = repo.changeVersion.value
            val summary = repo.runPolicyChangeCleanup()

            assertEquals(1, summary.deletedByAge)
            assertEquals(2, summary.deletedByCount)
            assertTrue(repo.changeVersion.value > versionBefore)
            assertEquals(null, spillStore.readSpilledText(expiredSpill))

            val remaining = repo.queryPage(HistoryQuery()).items
            assertEquals(3, remaining.size)
            assertEquals(pinnedId, remaining[0].id)
            assertEquals("recent-3", remaining[1].textPreview)
            assertEquals("recent-2", remaining[2].textPreview)

            val cleanupEvents = diagnostics.recentEvents(query = "history.cleanup.complete")
            assertEquals(1, cleanupEvents.size)
            assertEquals("policy_change", cleanupEvents.first().fields["trigger"])

            // Unlimited policy is a strict no-op.
            activePolicy = HistoryRetentionPolicy(maxDays = 0, maxCount = 0)
            val unlimitedSummary = repo.runPolicyChangeCleanup()
            assertEquals(0, unlimitedSummary.totalDeletedRecords)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun openScreenCleanupExpiresStaleUnpinnedEntriesPreservesPinnedAndThrottlesRepeatOpens() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillDir = tempFolder.newFolder("open-cleanup-spill")
        val spillStore = HistoryTextSpillStore(spillDir = spillDir, inlineMaxBytes = 16)
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.INFO)
        val baseTime = 1_700_000_000_000L
        var nowMs = baseTime

        try {
            // Seed pre-existing records directly into the store to simulate a fresh process
            // where the user opens HistoryScreen for read-only browsing without any new writes.
            val pinnedPrepared = spillStore.prepareForStorage("pinned-10d-payload-0123456789", "PC")
            val pinnedId = fakeStore.insert(
                NewHistoryRecord(
                    createdAtEpochMs = baseTime - TimeUnit.DAYS.toMillis(10),
                    direction = HistoryDirection.INCOMING,
                    contentType = HistoryContentType.TEXT,
                    peerDeviceId = "dev-1",
                    peerDeviceName = "PC",
                    dataSizeBytes = pinnedPrepared.byteSize,
                    textPreview = pinnedPrepared.preview,
                    inlineText = pinnedPrepared.inlineText,
                    textCharCount = pinnedPrepared.charCount,
                    payloadFileName = pinnedPrepared.payloadFileName,
                    filesJson = null,
                    searchText = pinnedPrepared.searchText,
                ),
            )
            fakeStore.setPinned(pinnedId, true)

            val expiredPrepared = spillStore.prepareForStorage("expired-10d-payload-0123456789", "PC")
            val expiredSpill = expiredPrepared.payloadFileName
            assertNotNull(expiredSpill)
            fakeStore.insert(
                NewHistoryRecord(
                    createdAtEpochMs = baseTime - TimeUnit.DAYS.toMillis(10),
                    direction = HistoryDirection.INCOMING,
                    contentType = HistoryContentType.TEXT,
                    peerDeviceId = "dev-1",
                    peerDeviceName = "PC",
                    dataSizeBytes = expiredPrepared.byteSize,
                    textPreview = expiredPrepared.preview,
                    inlineText = expiredPrepared.inlineText,
                    textCharCount = expiredPrepared.charCount,
                    payloadFileName = expiredSpill,
                    filesJson = null,
                    searchText = expiredPrepared.searchText,
                ),
            )

            // Entry aged 6d 22h: still valid on first open, expires 3 hours later.
            fakeStore.insert(
                NewHistoryRecord(
                    createdAtEpochMs = baseTime - TimeUnit.DAYS.toMillis(7) + TimeUnit.HOURS.toMillis(2),
                    direction = HistoryDirection.OUTGOING,
                    contentType = HistoryContentType.TEXT,
                    peerDeviceId = "dev-1",
                    peerDeviceName = "PC",
                    dataSizeBytes = 10L,
                    textPreview = "borderline",
                    inlineText = "borderline",
                    textCharCount = 10,
                    payloadFileName = null,
                    filesJson = null,
                    searchText = "borderline",
                ),
            )

            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { HistoryRetentionPolicy(maxDays = 7, maxCount = 100) },
                diagnostics = diagnostics,
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs },
                autoCleanupTimeIntervalMs = TimeUnit.HOURS.toMillis(6),
            )

            val versionBefore = repo.changeVersion.value
            repo.scheduleOpenCleanupAsync()

            assertEquals(1, fakeStore.deleteExpiredCalls)
            assertEquals(1, fakeStore.deleteExcessCalls)
            assertTrue(repo.changeVersion.value > versionBefore)
            assertEquals(null, spillStore.readSpilledText(expiredSpill!!))

            val afterFirstOpen = repo.queryPage(HistoryQuery()).items
            assertEquals(2, afterFirstOpen.size)
            assertEquals(pinnedId, afterFirstOpen[0].id)
            assertEquals("borderline", afterFirstOpen[1].textPreview)

            val events = diagnostics.recentEvents(query = "history.cleanup.complete")
            assertEquals(1, events.size)
            assertEquals("history_open", events.first().fields["trigger"])
            assertEquals("1", events.first().fields["deletedByAge"])

            // Re-opening 3 hours later (within the 6-hour throttle window) must skip DB cleanup.
            nowMs = baseTime + TimeUnit.HOURS.toMillis(3)
            repo.scheduleOpenCleanupAsync()
            assertEquals(1, fakeStore.deleteExpiredCalls)
            assertEquals(2, repo.queryPage(HistoryQuery()).items.size)

            // Re-opening after the 6-hour throttle window elapses sweeps the newly expired entry.
            nowMs = baseTime + TimeUnit.HOURS.toMillis(6)
            repo.scheduleOpenCleanupAsync()
            assertEquals(2, fakeStore.deleteExpiredCalls)
            val afterSecondOpen = repo.queryPage(HistoryQuery()).items
            assertEquals(1, afterSecondOpen.size)
            assertEquals(pinnedId, afterSecondOpen[0].id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun openScreenCleanupSkipsUnlimitedPolicyRespectsManualThrottleAndHandlesClockRewind() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val fakeStore = InMemoryHistoryStore()
        val spillStore = HistoryTextSpillStore(spillDir = tempFolder.newFolder("open-throttle-spill"))
        val baseTime = 1_700_000_000_000L
        var nowMs = baseTime
        var activePolicy = HistoryRetentionPolicy(maxDays = 0, maxCount = 0)

        try {
            val repo = TransferHistoryRepository(
                store = fakeStore,
                spillStore = spillStore,
                scope = scope,
                retentionPolicyProvider = { activePolicy },
                ioDispatcher = Dispatchers.Unconfined,
                writeDispatcher = Dispatchers.Unconfined,
                nowEpochMs = { nowMs },
                autoCleanupTimeIntervalMs = TimeUnit.HOURS.toMillis(6),
            )

            // Unlimited policy must never touch the store on open.
            repo.scheduleOpenCleanupAsync()
            assertEquals(0, fakeStore.deleteExpiredCalls)
            assertEquals(0, fakeStore.deleteExcessCalls)

            // Manual cleanup refreshes the throttle clock so reopening immediately does not re-sweep.
            activePolicy = HistoryRetentionPolicy(maxDays = 7, maxCount = 50)
            repo.runCleanup(policy = activePolicy)
            assertEquals(1, fakeStore.deleteExpiredCalls)

            nowMs = baseTime + TimeUnit.MINUTES.toMillis(5)
            repo.scheduleOpenCleanupAsync()
            assertEquals(1, fakeStore.deleteExpiredCalls)

            // Backward wall-clock jump clamps the anchor instead of wedging cleanup indefinitely.
            nowMs = baseTime - TimeUnit.HOURS.toMillis(12)
            repo.scheduleOpenCleanupAsync()
            assertEquals(1, fakeStore.deleteExpiredCalls)

            nowMs = baseTime - TimeUnit.HOURS.toMillis(6)
            repo.scheduleOpenCleanupAsync()
            assertEquals(2, fakeStore.deleteExpiredCalls)
        } finally {
            scope.cancel()
        }
    }

    private class InMemoryHistoryStore : TransferHistoryStore {
        var deleteExpiredCalls: Int = 0
            private set
        var deleteExcessCalls: Int = 0
            private set
        private data class StoredRow(
            val entry: TransferHistoryEntry,
            val searchText: String,
        )

        private var nextId: Long = 1L
        private val rows = mutableListOf<StoredRow>()

        override fun insert(record: NewHistoryRecord): Long {
            val id = nextId++
            rows.add(
                StoredRow(
                    entry = TransferHistoryEntry(
                        id = id,
                        createdAtEpochMs = record.createdAtEpochMs,
                        direction = record.direction,
                        contentType = record.contentType,
                        peerDeviceId = record.peerDeviceId,
                        peerDeviceName = record.peerDeviceName,
                        dataSizeBytes = record.dataSizeBytes,
                        isPinned = false,
                        pinOrder = null,
                        textPreview = record.textPreview,
                        inlineText = record.inlineText,
                        textCharCount = record.textCharCount,
                        payloadFileName = record.payloadFileName,
                        filesPayload = HistoryFilesCodec.decode(record.filesJson),
                        diagnosticOpId = record.diagnosticOpId,
                    ),
                    searchText = record.searchText,
                ),
            )
            return id
        }

        override fun queryPage(query: HistoryQuery): HistoryPageResult {
            val dir = query.direction.toDirectionOrNull()
            val keyword = query.searchQuery.trim()
            val filtered = rows.filter { row ->
                val e = row.entry
                val tabMatch = when (query.tab) {
                    HistoryTabFilter.ALL -> true
                    HistoryTabFilter.TEXT -> e.contentType == HistoryContentType.TEXT
                    HistoryTabFilter.FILES -> e.contentType != HistoryContentType.TEXT
                }
                val dirMatch = dir == null || e.direction == dir
                val peerMatch = query.peerDeviceId.isNullOrBlank() || e.peerDeviceId == query.peerDeviceId
                val searchMatch = keyword.isEmpty() || row.searchText.contains(keyword, ignoreCase = true)
                tabMatch && dirMatch && peerMatch && searchMatch
            }.sortedWith(
                compareByDescending<StoredRow> { it.entry.isPinned }
                    .thenByDescending { it.entry.pinOrder ?: Double.NEGATIVE_INFINITY }
                    .thenByDescending { it.entry.createdAtEpochMs }
                    .thenByDescending { it.entry.id },
            )
            val slice = filtered.drop(query.offset).take(query.limit + 1).map {
                // Mirror SqliteTransferHistoryStore list projection omitting inlineText.
                it.entry.copy(inlineText = null)
            }
            val hasMore = slice.size > query.limit
            return HistoryPageResult(
                items = if (hasMore) slice.take(query.limit) else slice,
                hasMore = hasMore,
            )
        }

        var detailReadCount: Int = 0
            private set

        override fun getById(id: Long): TransferHistoryEntry? {
            detailReadCount++
            return rows.firstOrNull { it.entry.id == id }?.entry
        }

        override fun getIncomingByOperation(opId: String): TransferHistoryEntry? =
            rows.lastOrNull { it.entry.diagnosticOpId == opId && it.entry.direction == HistoryDirection.INCOMING }?.entry

        override fun getDistinctPeers(): List<HistoryPeerOption> {
            return rows.groupBy { it.entry.peerDeviceId }
                .values
                .map { group -> group.maxBy { it.entry.id }.entry }
                .sortedByDescending { it.createdAtEpochMs }
                .map { HistoryPeerOption(it.peerDeviceId, it.peerDeviceName) }
        }

        override fun setPinned(id: Long, pinned: Boolean): Boolean {
            val idx = rows.indexOfFirst { it.entry.id == id }
            if (idx < 0) return false
            val maxOrder = rows.mapNotNull { if (it.entry.isPinned) it.entry.pinOrder else null }.maxOrNull() ?: 0.0
            val next = rows[idx].entry.copy(
                isPinned = pinned,
                pinOrder = if (pinned) maxOrder + 1.0 else null,
            )
            rows[idx] = rows[idx].copy(entry = next)
            return true
        }

        override fun deleteById(id: Long): HistoryDeletionBatch {
            val removed = rows.filter { it.entry.id == id }
            rows.removeAll(removed)
            return HistoryDeletionBatch(
                deletedRows = removed.size,
                removedIds = removed.mapTo(mutableSetOf()) { it.entry.id },
                removedPayloadFiles = removed.mapNotNull { it.entry.payloadFileName },
            )
        }

        override fun deleteAll(includePinned: Boolean): HistoryDeletionBatch {
            val removed = rows.filter { includePinned || !it.entry.isPinned }
            rows.removeAll(removed)
            return HistoryDeletionBatch(
                deletedRows = removed.size,
                removedIds = removed.mapTo(mutableSetOf()) { it.entry.id },
                removedPayloadFiles = removed.mapNotNull { it.entry.payloadFileName },
            )
        }

        override fun deleteExpired(cutoffEpochMs: Long): HistoryDeletionBatch {
            deleteExpiredCalls++
            val removed = rows.filter { !it.entry.isPinned && it.entry.createdAtEpochMs < cutoffEpochMs }
            rows.removeAll(removed)
            return HistoryDeletionBatch(
                deletedRows = removed.size,
                removedIds = removed.mapTo(mutableSetOf()) { it.entry.id },
                removedPayloadFiles = removed.mapNotNull { it.entry.payloadFileName },
            )
        }

        override fun deleteExcess(maxUnpinnedCount: Int): HistoryDeletionBatch {
            deleteExcessCalls++
            val unpinned = rows.filter { !it.entry.isPinned }
                .sortedWith(compareBy<StoredRow> { it.entry.createdAtEpochMs }.thenBy { it.entry.id })
            val excess = (unpinned.size - maxUnpinnedCount).coerceAtLeast(0)
            val removed = unpinned.take(excess)
            rows.removeAll(removed)
            return HistoryDeletionBatch(
                deletedRows = removed.size,
                removedIds = removed.mapTo(mutableSetOf()) { it.entry.id },
                removedPayloadFiles = removed.mapNotNull { it.entry.payloadFileName },
            )
        }

        override fun listReferencedPayloadFiles(): Set<String> {
            return rows.mapNotNullTo(HashSet()) { it.entry.payloadFileName }
        }
    }
}
