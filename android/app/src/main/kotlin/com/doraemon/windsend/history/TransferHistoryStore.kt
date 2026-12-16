package com.doraemon.windsend.history

data class HistoryDeletionBatch(
    val deletedRows: Int,
    val removedPayloadFiles: List<String>,
    val removedIds: Set<Long> = emptySet(),
)

/**
 * Storage contract backing [TransferHistoryRepository].
 *
 * Kept Android-free so [TransferHistoryRepository] can be thoroughly unit-tested on pure JVM with
 * an in-memory fake while production uses lazy WAL-enabled [SqliteTransferHistoryStore].
 */
interface TransferHistoryStore {
    fun insert(record: NewHistoryRecord): Long

    fun queryPage(query: HistoryQuery): HistoryPageResult

    fun getById(id: Long): TransferHistoryEntry?

    fun getIncomingByOperation(opId: String): TransferHistoryEntry?

    fun getDistinctPeers(): List<HistoryPeerOption>

    fun setPinned(id: Long, pinned: Boolean): Boolean

    fun deleteById(id: Long): HistoryDeletionBatch

    fun deleteAll(includePinned: Boolean): HistoryDeletionBatch

    fun deleteExpired(cutoffEpochMs: Long): HistoryDeletionBatch

    fun deleteExcess(maxUnpinnedCount: Int): HistoryDeletionBatch

    fun listReferencedPayloadFiles(): Set<String>
}
