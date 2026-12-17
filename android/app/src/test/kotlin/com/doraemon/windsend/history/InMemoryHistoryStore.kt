package com.doraemon.windsend.history

internal class InMemoryHistoryStore : TransferHistoryStore {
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
