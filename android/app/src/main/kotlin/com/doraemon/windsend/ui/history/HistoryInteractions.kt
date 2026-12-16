package com.doraemon.windsend.ui.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.setValue
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.TransferHistoryEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// Each opening owns its callbacks. Even reopening the same record must invalidate old work.
internal sealed class HistoryInteraction(val traceName: String) {
    data object Browsing : HistoryInteraction("browsing")
    sealed class Lookup(traceName: String) : HistoryInteraction(traceName) {
        class Incoming(val opId: String) : Lookup("incoming")
        class Restore(val entryId: Long) : Lookup("restore")
    }

    class Detail(entry: TransferHistoryEntry) : HistoryInteraction("detail") {
        var entry by mutableStateOf(entry)
            internal set
    }

    class Preview(val file: HistoryFileItem, val parent: Detail?) : HistoryInteraction("preview")
    class Delete(val entryId: Long) : HistoryInteraction("delete")
    class Resend(val entry: TransferHistoryEntry) : HistoryInteraction("resend")
    class Cleanup : HistoryInteraction("cleanup")
    class Clear : HistoryInteraction("clear")
}

internal class HistoryInteractions(
    private val diagnostics: DiagnosticRecorder,
    initial: HistoryInteraction = HistoryInteraction.Browsing,
) {
    var current by mutableStateOf(initial)
        private set

    val detail: HistoryInteraction.Detail?
        get() = when (val open = current) {
            is HistoryInteraction.Detail -> open
            is HistoryInteraction.Preview -> open.parent
            else -> null
        }

    fun show(next: HistoryInteraction) {
        if (next is HistoryInteraction.Lookup.Incoming) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
                event = "ui.history.incoming_opened", opId = next.opId,
                fields = mapOf("replaced" to current.traceName),
            )
        }
        current = next
    }

    fun openDetail(entry: TransferHistoryEntry) = show(HistoryInteraction.Detail(entry))

    fun preview(file: HistoryFileItem) = show(HistoryInteraction.Preview(file, detail))

    // A dialog can still deliver an event while its window is being removed.
    fun dismiss(owner: HistoryInteraction): Boolean {
        if (current !== owner) return false
        current = (owner as? HistoryInteraction.Preview)?.parent ?: HistoryInteraction.Browsing
        return true
    }

    suspend fun resolve(
        request: HistoryInteraction.Lookup,
        incoming: suspend (String) -> TransferHistoryEntry?,
        byId: suspend (Long) -> TransferHistoryEntry?,
        onMissing: () -> Unit,
        onFailure: (Exception) -> Unit,
    ) {
        if (current !== request) return
        val result = try {
            when (request) {
                is HistoryInteraction.Lookup.Incoming -> incoming(request.opId)
                is HistoryInteraction.Lookup.Restore -> byId(request.entryId)
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (dismiss(request)) {
                traceLookup(request, "failed")
                onFailure(error)
            }
            return
        }
        currentCoroutineContext().ensureActive()
        when {
            current !== request -> traceLookup(request, "superseded", result)
            result != null -> {
                traceLookup(request, "opened", result)
                openDetail(result)
            }
            else -> {
                traceLookup(request, "missing")
                dismiss(request)
                onMissing()
            }
        }
    }

    private fun traceLookup(
        request: HistoryInteraction.Lookup,
        outcome: String,
        result: TransferHistoryEntry? = null,
    ) {
        val id = (request as? HistoryInteraction.Lookup.Restore)?.entryId ?: result?.id
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.history.lookup_finished",
            opId = (request as? HistoryInteraction.Lookup.Incoming)?.opId ?: result?.diagnosticOpId,
            fields = buildMap {
                put("source", request.traceName)
                put("outcome", outcome)
                if (id != null) put("entryId", id.toString())
            },
        )
    }

    suspend fun refreshDetail(
        open: HistoryInteraction.Detail,
        entries: List<TransferHistoryEntry>,
        byId: suspend (Long) -> TransferHistoryEntry?,
    ) {
        if (detail !== open) return
        val id = open.entry.id
        // A notification can open a record outside the current filters or loaded page.
        val updated = try {
            entries.firstOrNull { it.id == id } ?: byId(id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (detail !== open) return
            throw error
        }
        currentCoroutineContext().ensureActive()
        if (detail !== open) return
        if (updated == null) current = HistoryInteraction.Browsing else open.entry = updated
    }

    companion object {
        // Only a read-only destination survives recreation. Never save a payload or an armed action.
        private const val OP_ID = "incomingOpId"
        private const val ENTRY_ID = "entryId"

        fun saver(diagnostics: DiagnosticRecorder) = mapSaver(
            save = { history: HistoryInteractions ->
                when (val open = history.current) {
                    is HistoryInteraction.Lookup.Incoming -> mapOf(OP_ID to open.opId)
                    is HistoryInteraction.Lookup.Restore -> mapOf(ENTRY_ID to open.entryId)
                    else -> history.detail?.let { mapOf(ENTRY_ID to it.entry.id) }.orEmpty()
                }
            },
            restore = { saved ->
                val target = when {
                    OP_ID in saved -> HistoryInteraction.Lookup.Incoming(saved.getValue(OP_ID) as String)
                    ENTRY_ID in saved -> HistoryInteraction.Lookup.Restore(saved.getValue(ENTRY_ID) as Long)
                    else -> HistoryInteraction.Browsing
                }
                HistoryInteractions(diagnostics, target)
            },
        )
    }
}
