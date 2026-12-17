package com.doraemon.windsend.history

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import kotlinx.coroutines.CancellationException
import java.util.WeakHashMap

/** Confined to the repository's write dispatcher. Retention never revokes a usable local copy. */
internal class HistoryDeletions(
    private val store: TransferHistoryStore,
    private val spillStore: HistoryTextSpillStore,
    private val diagnostics: DiagnosticRecorder,
    private val onIncomingDeleted: (IncomingRecord) -> Unit,
    private val onChanged: () -> Unit,
) {
    // Only live results own receipts. Keeping every row ID or clipboard body here would outlive the offers.
    private val incomingRows = WeakHashMap<IncomingRecord, Long>()

    fun track(receipt: IncomingRecord?, rowId: Long) {
        if (receipt != null) incomingRows[receipt] = rowId
    }

    suspend fun deleteEntry(id: Long): Boolean {
        val opId = currentDiagnosticOpId() ?: diagnostics.nextOperationId()
        val fields = mapOf("entryId" to id.toString())
        val count = delete(opId, fields) { store.deleteById(id) }
        diagnostics.record(
            level = DiagnosticLevel.INFO, stage = DiagnosticStage.STORAGE, event = "history.deleted", opId = opId,
            fields = fields + ("deletedRows" to count.toString()),
        )
        return count > 0
    }

    suspend fun clearHistory(includePinned: Boolean): Int {
        val opId = currentDiagnosticOpId() ?: diagnostics.nextOperationId()
        val fields = mapOf("includePinned" to includePinned.toString())
        val count = delete(opId, fields) { store.deleteAll(includePinned) }
        // Without an authoritative reference set, even a pinned document could look orphaned.
        val orphans = afterCommit(opId, "history.orphan_sweep.failed") {
            spillStore.deleteOrphanFiles(store.listReferencedPayloadFiles())
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO, stage = DiagnosticStage.STORAGE, event = "history.cleared", opId = opId,
            fields = buildMap {
                putAll(fields)
                put("deletedRows", count.toString())
                if (orphans != null) put("orphanFilesRemoved", orphans.toString())
            },
        )
        return count
    }

    private inline fun delete(opId: String, fields: Map<String, String>, commit: () -> HistoryDeletionBatch): Int {
        val batch = try {
            commit()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            diagnostics.record(
                level = DiagnosticLevel.ERROR, stage = DiagnosticStage.STORAGE, event = "history.delete.failed",
                opId = opId, errorKind = DiagnosticErrorKind.IO_SOURCE,
                fields = fields + ("errorType" to error.javaClass.simpleName),
            )
            throw error
        }
        if (batch.deletedRows == 0) return 0

        // The transaction has committed. Publish its effects before fallible file maintenance.
        revokeDeleted(batch.removedIds, opId)
        onChanged()
        if (batch.removedPayloadFiles.isNotEmpty()) {
            afterCommit(opId, "history.spill_cleanup.failed") {
                val removed = spillStore.deleteSpilledFiles(batch.removedPayloadFiles)
                // A file can already be missing. Report the difference without exposing its name or contents.
                if (removed < batch.removedPayloadFiles.size) {
                    diagnostics.record(
                        level = DiagnosticLevel.WARN, stage = DiagnosticStage.STORAGE,
                        event = "history.spill_cleanup.incomplete", opId = opId,
                        fields = mapOf("requested" to batch.removedPayloadFiles.size.toString(), "removed" to removed.toString()),
                    )
                }
            }
        }
        return batch.deletedRows
    }

    private fun revokeDeleted(removedIds: Set<Long>, opId: String) {
        val entries = incomingRows.entries.iterator()
        while (entries.hasNext()) {
            val (receipt, row) = entries.next()
            if (row !in removedIds) continue
            receipt.revokeByUser()
            entries.remove()
            // One failing observer must not leave the rest of a committed batch available to copy.
            afterCommit(opId, "history.incoming.discard_failed") { onIncomingDeleted(receipt) }
            diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.STORAGE,
                event = "history.incoming.deleted", opId = receipt.opId,
                fields = mapOf("entryId" to row.toString(), "deletionOpId" to opId),
            )
        }
    }

    private inline fun <T> afterCommit(opId: String, event: String, action: () -> T): T? = try {
        action()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        diagnostics.record(
            level = DiagnosticLevel.WARN, stage = DiagnosticStage.STORAGE, event = event, opId = opId,
            fields = mapOf("errorType" to error.javaClass.simpleName),
        )
        null
    }
}
