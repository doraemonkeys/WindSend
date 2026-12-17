package com.doraemon.windsend.history

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * Consumer-side fire-and-forget recording contract injected into [com.doraemon.windsend.runtime.DeviceOperations]
 * and [com.doraemon.windsend.transfer.TransferCoordinator] (the two single-source-of-truth domain
 * chokepoints so UI screens and ShareReceiverActivity never double-record).
 */
interface TransferHistoryRecorder {
    fun recordTextAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        text: String,
        diagnosticOpId: String? = null,
    ): IncomingRecord?

    fun recordClipboardImageAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        fileName: String,
        sizeBytes: Long,
        mimeType: String,
        locationUri: String?,
        uriAccess: HistoryUriAccess,
        diagnosticOpId: String? = null,
    ): IncomingRecord?

    fun recordFileTransferAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        items: List<HistoryFileItem>,
        totalBytes: Long,
        totalFileCount: Int = items.count { !it.isDirectory },
        totalDirectoryCount: Int = items.count { it.isDirectory },
        diagnosticOpId: String? = null,
    ): IncomingRecord?

    companion object {
        val NoOp: TransferHistoryRecorder = object : TransferHistoryRecorder {
            override fun recordTextAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                text: String,
                diagnosticOpId: String?,
            ): IncomingRecord? = null

            override fun recordClipboardImageAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                fileName: String,
                sizeBytes: Long,
                mimeType: String,
                locationUri: String?,
                uriAccess: HistoryUriAccess,
                diagnosticOpId: String?,
            ): IncomingRecord? = null

            override fun recordFileTransferAsync(
                direction: HistoryDirection,
                peerDeviceId: String,
                peerDeviceName: String,
                items: List<HistoryFileItem>,
                totalBytes: Long,
                totalFileCount: Int,
                totalDirectoryCount: Int,
                diagnosticOpId: String?,
            ): IncomingRecord? = null
        }
    }
}

/**
 * Coordinates strictly lazy, non-blocking transfer history persistence, querying, spill-file
 * lifecycle, and piggybacked throttled retention cleanup.
 *
 * Hot-path isolation:
 * - Recording APIs dispatch immediately onto a single-lane [writeDispatcher] so rapid Copy / Push /
 *   Share completions never block on SQLite and chronological write ordering stays deterministic
 *   without lock contention.
 * - Automatic retention cleanup piggybacks onto actual writes (throttled by write count / wall-clock
 *   interval) and onto HistoryScreen opens (throttled by wall-clock interval) instead of running on
 *   cold start, so launches that never touch history never open SQLite.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TransferHistoryRepository(
    private val store: TransferHistoryStore,
    private val spillStore: HistoryTextSpillStore,
    private val scope: CoroutineScope,
    private val retentionPolicyProvider: () -> HistoryRetentionPolicy,
    private val diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val writeDispatcher: CoroutineDispatcher = ioDispatcher.limitedParallelism(1),
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val autoCleanupWriteInterval: Int = DEFAULT_AUTO_CLEANUP_WRITE_INTERVAL,
    private val autoCleanupTimeIntervalMs: Long = DEFAULT_AUTO_CLEANUP_TIME_INTERVAL_MS,
    private val onIncomingDeleted: (IncomingRecord) -> Unit = {},
) : TransferHistoryRecorder {
    private val _changeVersion = MutableStateFlow(0L)
    val changeVersion: StateFlow<Long> = _changeVersion.asStateFlow()

    // Owned exclusively by the single-lane [writeDispatcher].
    // Receipts are owned by live results. Never retain clipboard bodies or a permanent set of deleted ids.
    private val incomingRows = WeakHashMap<IncomingRecord, Long>()
    private var writesSinceAutoCleanup: Int = 0
    private var lastAutoCleanupEpochMs: Long = 0L

    override fun recordTextAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        text: String,
        diagnosticOpId: String?,
    ): IncomingRecord? {
        if (text.isEmpty() || peerDeviceId.isBlank()) return null
        val receipt = if (direction == HistoryDirection.INCOMING) IncomingRecord(diagnosticOpId) else null
        val timestampMs = nowEpochMs()
        scope.launch(writeDispatcher) {
            recordTextInternal(
                receipt = receipt,
                timestampMs = timestampMs,
                direction = direction,
                peerDeviceId = peerDeviceId,
                peerDeviceName = peerDeviceName,
                text = text,
                diagnosticOpId = diagnosticOpId,
            )
        }
        return receipt
    }

    override fun recordClipboardImageAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        fileName: String,
        sizeBytes: Long,
        mimeType: String,
        locationUri: String?,
        uriAccess: HistoryUriAccess,
        diagnosticOpId: String?,
    ): IncomingRecord? {
        if (peerDeviceId.isBlank()) return null
        val safeName = fileName.ifBlank { DEFAULT_IMAGE_NAME }
        val safeSize = sizeBytes.coerceAtLeast(0L)
        val item = HistoryFileItem(
            name = safeName,
            relativePath = safeName,
            sizeBytes = safeSize,
            isDirectory = false,
            mimeType = mimeType.ifBlank { DEFAULT_IMAGE_MIME },
            locationUri = locationUri,
            uriAccess = if (locationUri.isNullOrBlank()) HistoryUriAccess.UNAVAILABLE else uriAccess,
        )
        val receipt = if (direction == HistoryDirection.INCOMING) IncomingRecord(diagnosticOpId) else null
        val timestampMs = nowEpochMs()
        scope.launch(writeDispatcher) {
            recordFilesInternal(
                receipt = receipt,
                timestampMs = timestampMs,
                direction = direction,
                peerDeviceId = peerDeviceId,
                peerDeviceName = peerDeviceName,
                items = listOf(item),
                totalBytes = safeSize,
                totalFileCount = 1,
                totalDirectoryCount = 0,
                explicitType = HistoryContentType.IMAGE,
                diagnosticOpId = diagnosticOpId,
            )
        }
        return receipt
    }

    override fun recordFileTransferAsync(
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        items: List<HistoryFileItem>,
        totalBytes: Long,
        totalFileCount: Int,
        totalDirectoryCount: Int,
        diagnosticOpId: String?,
    ): IncomingRecord? {
        if ((items.isEmpty() && totalFileCount <= 0 && totalDirectoryCount <= 0) || peerDeviceId.isBlank()) return null
        val receipt = if (direction == HistoryDirection.INCOMING) IncomingRecord(diagnosticOpId) else null
        val timestampMs = nowEpochMs()
        scope.launch(writeDispatcher) {
            recordFilesInternal(
                receipt = receipt,
                timestampMs = timestampMs,
                direction = direction,
                peerDeviceId = peerDeviceId,
                peerDeviceName = peerDeviceName,
                items = items,
                totalBytes = totalBytes.coerceAtLeast(0L),
                totalFileCount = totalFileCount,
                totalDirectoryCount = totalDirectoryCount,
                explicitType = null,
                diagnosticOpId = diagnosticOpId,
            )
        }
        return receipt
    }

    suspend fun queryPage(query: HistoryQuery): HistoryPageResult = withContext(ioDispatcher) {
        store.queryPage(query)
    }

    suspend fun getDistinctPeers(): List<HistoryPeerOption> = withContext(ioDispatcher) {
        store.getDistinctPeers()
    }

    suspend fun getEntryById(id: Long): TransferHistoryEntry? = withContext(ioDispatcher) {
        store.getById(id)
    }

    // Notification taps can race the initial asynchronous insert. Queue this one
    // lookup behind pending writes without making clipboard delivery wait on SQLite.
    suspend fun incomingResult(opId: String): TransferHistoryEntry? = withContext(writeDispatcher) {
        store.getIncomingByOperation(opId)
    }

    internal suspend fun loadIncomingText(opId: String): HistoryTextContent {
        val entry = incomingResult(opId)
        if (entry != null) return loadTextContent(entry)

        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STORAGE,
            event = "history.incoming_text.missing",
            opId = opId,
        )
        return HistoryTextContent.Unavailable
    }

    internal suspend fun loadTextContent(entry: TransferHistoryEntry): HistoryTextContent {
        if (entry.contentType != HistoryContentType.TEXT) return HistoryTextContent.Unavailable
        entry.cachedFullText?.let { return it }

        return withContext(ioDispatcher) {
            // A spill reference is already present in the list projection. Only inline bodies need
            // a detail query, and reading a missing spill a second time cannot restore it.
            val body = try {
                when {
                    entry.inlineText != null -> entry.inlineText
                    entry.payloadFileName != null -> spillStore.readSpilledText(entry.payloadFileName)
                    else -> store.getById(entry.id)?.inlineText
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.STORAGE,
                    event = "history.text.read_failed",
                    opId = entry.diagnosticOpId,
                    deviceId = entry.peerDeviceId,
                    errorKind = DiagnosticErrorKind.IO_SOURCE,
                    fields = mapOf("entryId" to entry.id.toString(), "errorType" to error.javaClass.simpleName),
                )
                null
            }
            entry.verifyFullText(body) ?: incompleteText(entry, body)
        }
    }

    private fun incompleteText(entry: TransferHistoryEntry, body: String?): HistoryTextContent {
        // A capped spill can retain much more than the preview. A damaged file may retain less.
        val retained = if (body.orEmpty().length > entry.textPreview.orEmpty().length) body else entry.textPreview
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.STORAGE,
            event = "history.text.incomplete",
            opId = entry.diagnosticOpId,
            deviceId = entry.peerDeviceId,
            fields = mapOf(
                "entryId" to entry.id.toString(),
                "originalChars" to entry.textCharCount.toString(),
                "bodyChars" to body?.length.toString(),
                "retainedChars" to retained.orEmpty().length.toString(),
                "spilled" to (entry.payloadFileName != null).toString(),
            ),
        )
        return if (retained.isNullOrEmpty()) HistoryTextContent.Unavailable else HistoryTextContent.Partial(retained)
    }

    suspend fun setPinned(id: Long, pinned: Boolean): Boolean = withContext(writeDispatcher) {
        val updated = store.setPinned(id, pinned)
        if (updated) {
            bumpChangeVersion()
        }
        updated
    }

    private fun revokeDeleted(batch: HistoryDeletionBatch) {
        if (batch.deletedRows == 0 || batch.removedIds.isEmpty()) return
        val entries = incomingRows.entries.iterator()
        while (entries.hasNext()) {
            val (receipt, row) = entries.next()
            if (row !in batch.removedIds) continue
            receipt.revokeByUser()
            entries.remove()
            onIncomingDeleted(receipt)
            diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.STORAGE,
                event = "history.incoming.deleted", opId = receipt.opId,
                fields = mapOf("entryId" to row.toString()),
            )
        }
    }

    suspend fun deleteEntry(id: Long): Boolean = withContext(writeDispatcher) {
        val batch = store.deleteById(id)
        revokeDeleted(batch)
        if (batch.removedPayloadFiles.isNotEmpty()) {
            spillStore.deleteSpilledFiles(batch.removedPayloadFiles)
        }
        if (batch.deletedRows > 0) {
            bumpChangeVersion()
        }
        batch.deletedRows > 0
    }

    suspend fun clearHistory(includePinned: Boolean): Int = withContext(writeDispatcher) {
        val batch = store.deleteAll(includePinned = includePinned)
        revokeDeleted(batch)
        if (batch.removedPayloadFiles.isNotEmpty()) {
            spillStore.deleteSpilledFiles(batch.removedPayloadFiles)
        }
        val orphans = spillStore.deleteOrphanFiles(store.listReferencedPayloadFiles())
        if (batch.deletedRows > 0) {
            bumpChangeVersion()
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.STORAGE,
            event = "history.cleared",
            fields = mapOf(
                "deletedRows" to batch.deletedRows.toString(),
                "includePinned" to includePinned.toString(),
                "orphanFilesRemoved" to orphans.toString(),
            ),
        )
        batch.deletedRows
    }

    suspend fun runCleanup(
        policy: HistoryRetentionPolicy = retentionPolicyProvider(),
        sweepOrphans: Boolean = true,
    ): HistoryCleanupSummary = withContext(writeDispatcher) {
        val summary = runCleanupLocked(policy = policy, sweepOrphans = sweepOrphans, trigger = TRIGGER_MANUAL)
        writesSinceAutoCleanup = 0
        lastAutoCleanupEpochMs = nowEpochMs()
        summary
    }

    /**
     * Lightweight retention enforcement invoked after the user tightens retention settings.
     *
     * Reads [retentionPolicyProvider] on the single-lane [writeDispatcher] so rapid consecutive
     * edits always apply the latest policy, and skips full orphan directory walks because deleted
     * rows already clean up their own spill files.
     */
    suspend fun runPolicyChangeCleanup(): HistoryCleanupSummary = withContext(writeDispatcher) {
        executeAutoCleanupLocked(
            nowMs = nowEpochMs(),
            policy = retentionPolicyProvider(),
            trigger = TRIGGER_POLICY_CHANGE,
        )
    }

    /**
     * Schedules a time-throttled background retention pass when the user opens HistoryScreen so
     * read-only sessions still expire old unpinned records without ever opening SQLite on cold start.
     */
    fun scheduleOpenCleanupAsync() {
        scope.launch(writeDispatcher) {
            maybeRunOpenCleanupLocked(nowEpochMs())
        }
    }

    private fun recordTextInternal(
        receipt: IncomingRecord?,
        timestampMs: Long,
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        text: String,
        diagnosticOpId: String?,
    ) {
        var spilledFile: String? = null
        try {
            val prepared = spillStore.prepareForStorage(rawText = text, peerDeviceName = peerDeviceName)
            spilledFile = prepared.payloadFileName
            val record = NewHistoryRecord(
                createdAtEpochMs = timestampMs,
                direction = direction,
                contentType = HistoryContentType.TEXT,
                peerDeviceId = peerDeviceId,
                peerDeviceName = peerDeviceName.ifBlank { peerDeviceId },
                dataSizeBytes = prepared.byteSize,
                textPreview = prepared.preview,
                inlineText = prepared.inlineText,
                textCharCount = prepared.charCount,
                payloadFileName = prepared.payloadFileName,
                filesJson = null,
                searchText = prepared.searchText,
                diagnosticOpId = diagnosticOpId,
            )
            val rowId = store.insert(record)
            if (receipt != null) incomingRows[receipt] = rowId
            spilledFile = null
            bumpChangeVersion()
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "history.recorded",
                opId = diagnosticOpId,
                deviceId = peerDeviceId,
                fields = mapOf(
                    "type" to HistoryContentType.TEXT.name,
                    "direction" to direction.name,
                    "sizeBytes" to prepared.byteSize.toString(),
                    "spilled" to (prepared.payloadFileName != null).toString(),
                ),
            )
            maybeRunPiggybackedCleanup(timestampMs)
        } catch (err: Throwable) {
            if (spilledFile != null) {
                spillStore.deleteSpilledFile(spilledFile)
            }
            recordWriteFailure(err, diagnosticOpId, peerDeviceId, HistoryContentType.TEXT)
        }
    }

    private fun recordFilesInternal(
        receipt: IncomingRecord?,
        timestampMs: Long,
        direction: HistoryDirection,
        peerDeviceId: String,
        peerDeviceName: String,
        items: List<HistoryFileItem>,
        totalBytes: Long,
        totalFileCount: Int,
        totalDirectoryCount: Int,
        explicitType: HistoryContentType?,
        diagnosticOpId: String?,
    ) {
        try {
            val payload = HistoryFilesCodec.buildPayload(
                items = items,
                totalBytes = totalBytes,
                totalFileCount = totalFileCount,
                totalDirectoryCount = totalDirectoryCount,
            )
            val contentType = explicitType ?: HistoryFilesCodec.classifyFileTransferType(payload)
            val filesJson = HistoryFilesCodec.encode(payload)
            val searchText = HistoryFilesCodec.buildFileSearchText(
                items = payload.items,
                peerDeviceName = peerDeviceName,
            )
            val record = NewHistoryRecord(
                createdAtEpochMs = timestampMs,
                direction = direction,
                contentType = contentType,
                peerDeviceId = peerDeviceId,
                peerDeviceName = peerDeviceName.ifBlank { peerDeviceId },
                dataSizeBytes = payload.totalBytes,
                filesJson = filesJson,
                searchText = searchText,
                diagnosticOpId = diagnosticOpId,
            )
            val rowId = store.insert(record)
            if (receipt != null) incomingRows[receipt] = rowId
            bumpChangeVersion()
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "history.recorded",
                opId = diagnosticOpId,
                deviceId = peerDeviceId,
                fields = mapOf(
                    "type" to contentType.name,
                    "direction" to direction.name,
                    "sizeBytes" to payload.totalBytes.toString(),
                    "itemCount" to (payload.totalFileCount + payload.totalDirectoryCount).toString(),
                ),
            )
            maybeRunPiggybackedCleanup(timestampMs)
        } catch (err: Throwable) {
            recordWriteFailure(err, diagnosticOpId, peerDeviceId, explicitType ?: HistoryContentType.BATCH)
        }
    }

    private fun maybeRunPiggybackedCleanup(nowMs: Long) {
        writesSinceAutoCleanup++
        val hitWriteQuota = writesSinceAutoCleanup >= autoCleanupWriteInterval
        val hitTimeQuota = isTimeThrottleElapsedLocked(nowMs)
        if (!hitWriteQuota && !hitTimeQuota) return

        val policy = retentionPolicyProvider()
        if (policy.sanitizedMaxDays == 0 && policy.sanitizedMaxCount == 0) {
            writesSinceAutoCleanup = 0
            lastAutoCleanupEpochMs = nowMs
            return
        }
        executeAutoCleanupLocked(
            nowMs = nowMs,
            policy = policy,
            trigger = TRIGGER_AUTO,
        )
    }

    private fun maybeRunOpenCleanupLocked(nowMs: Long): HistoryCleanupSummary {
        val policy = retentionPolicyProvider()
        if (policy.sanitizedMaxDays == 0 && policy.sanitizedMaxCount == 0) {
            return HistoryCleanupSummary()
        }
        if (!isTimeThrottleElapsedLocked(nowMs)) {
            return HistoryCleanupSummary()
        }
        return executeAutoCleanupLocked(
            nowMs = nowMs,
            policy = policy,
            trigger = TRIGGER_HISTORY_OPEN,
        )
    }

    private fun isTimeThrottleElapsedLocked(nowMs: Long): Boolean {
        if (lastAutoCleanupEpochMs == 0L) return true
        if (nowMs < lastAutoCleanupEpochMs) {
            // Clamp backward wall-clock jumps so throttling recovers instead of stalling indefinitely.
            lastAutoCleanupEpochMs = nowMs
            return false
        }
        return (nowMs - lastAutoCleanupEpochMs) >= autoCleanupTimeIntervalMs
    }

    private fun executeAutoCleanupLocked(
        nowMs: Long,
        policy: HistoryRetentionPolicy,
        trigger: String,
    ): HistoryCleanupSummary {
        if (policy.sanitizedMaxDays == 0 && policy.sanitizedMaxCount == 0) {
            return HistoryCleanupSummary()
        }
        writesSinceAutoCleanup = 0
        lastAutoCleanupEpochMs = nowMs
        return try {
            runCleanupLocked(
                policy = policy,
                sweepOrphans = false,
                trigger = trigger,
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.STORAGE,
                event = "history.cleanup.failed",
                errorKind = DiagnosticErrorKind.IO_SOURCE,
                fields = mapOf(
                    "trigger" to trigger,
                    "error" to (err.message ?: err::class.java.simpleName),
                ),
            )
            HistoryCleanupSummary()
        }
    }

    private fun runCleanupLocked(
        policy: HistoryRetentionPolicy,
        sweepOrphans: Boolean,
        trigger: String,
    ): HistoryCleanupSummary {
        val maxDays = policy.sanitizedMaxDays
        val maxCount = policy.sanitizedMaxCount
        val removedPayloadFiles = ArrayList<String>()

        val deletedByAge = if (maxDays > 0) {
            val cutoffMs = nowEpochMs() - TimeUnit.DAYS.toMillis(maxDays.toLong())
            val batch = store.deleteExpired(cutoffMs)
            removedPayloadFiles.addAll(batch.removedPayloadFiles)
            batch.deletedRows
        } else {
            0
        }

        val deletedByCount = if (maxCount > 0) {
            val batch = store.deleteExcess(maxCount)
            removedPayloadFiles.addAll(batch.removedPayloadFiles)
            batch.deletedRows
        } else {
            0
        }

        if (removedPayloadFiles.isNotEmpty()) {
            spillStore.deleteSpilledFiles(removedPayloadFiles)
        }
        val deletedOrphans = if (sweepOrphans) {
            spillStore.deleteOrphanFiles(store.listReferencedPayloadFiles())
        } else {
            0
        }

        val summary = HistoryCleanupSummary(
            deletedByAge = deletedByAge,
            deletedByCount = deletedByCount,
            deletedOrphanFiles = deletedOrphans,
        )
        if (summary.totalDeletedRecords > 0) {
            bumpChangeVersion()
        }
        if (trigger == TRIGGER_MANUAL || summary.totalDeletedRecords > 0 || summary.deletedOrphanFiles > 0) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.STORAGE,
                event = "history.cleanup.complete",
                fields = mapOf(
                    "trigger" to trigger,
                    "deletedByAge" to deletedByAge.toString(),
                    "deletedByCount" to deletedByCount.toString(),
                    "deletedOrphans" to deletedOrphans.toString(),
                ),
            )
        }
        return summary
    }

    private fun recordWriteFailure(
        err: Throwable,
        opId: String?,
        peerDeviceId: String,
        contentType: HistoryContentType,
    ) {
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.STORAGE,
            event = "history.write.failed",
            opId = opId,
            deviceId = peerDeviceId,
            errorKind = DiagnosticErrorKind.IO_SOURCE,
            fields = mapOf(
                "type" to contentType.name,
                "errorType" to err::class.java.simpleName,
                "errorMessage" to (err.message ?: "no message"),
            ),
        )
    }

    private fun bumpChangeVersion() {
        _changeVersion.update { it + 1L }
    }

    companion object {
        const val DEFAULT_AUTO_CLEANUP_WRITE_INTERVAL: Int = 20
        val DEFAULT_AUTO_CLEANUP_TIME_INTERVAL_MS: Long = TimeUnit.HOURS.toMillis(6L)
        private const val TRIGGER_MANUAL: String = "manual"
        private const val TRIGGER_AUTO: String = "auto"
        private const val TRIGGER_POLICY_CHANGE: String = "policy_change"
        private const val TRIGGER_HISTORY_OPEN: String = "history_open"
        private const val DEFAULT_IMAGE_NAME: String = "clipboard_image.png"
        private const val DEFAULT_IMAGE_MIME: String = "image/png"
    }
}
