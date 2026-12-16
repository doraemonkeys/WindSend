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

internal sealed class HistoryMenuAnchor(val traceName: String) {
    data object Toolbar : HistoryMenuAnchor("toolbar_menu")
    data object DeviceFilter : HistoryMenuAnchor("device_filter_menu")
    data class Entry(val entryId: Long) : HistoryMenuAnchor("entry_menu")
}

// Each opening owns its callbacks. Even reopening the same record must invalidate old work.
internal sealed class HistoryInteraction(val traceName: String) {
    data object Browsing : HistoryInteraction("browsing")
    class Menu(val anchor: HistoryMenuAnchor) : HistoryInteraction(anchor.traceName)
    sealed class Lookup(traceName: String) : HistoryInteraction(traceName) {
        class Incoming(val opId: String) : Lookup("incoming")
        class Restore(val entryId: Long) : Lookup("restore")
    }

    class Detail(entry: TransferHistoryEntry, val origin: Origin) : HistoryInteraction("detail") {
        enum class Origin { LIST, LOOKUP }

        var entry by mutableStateOf(entry)
            private set

        fun refreshFrom(row: TransferHistoryEntry) {
            require(row.id == entry.id)
            // Only pin metadata changes after insertion. An ID lookup can supply the inline
            // body, but the lighter list projection must never evict it from the sheet.
            if (entry.inlineText == null && row.inlineText != null) {
                entry = row
            } else if (entry.isPinned != row.isPinned || entry.pinOrder != row.pinOrder) {
                entry = entry.copy(isPinned = row.isPinned, pinOrder = row.pinOrder)
            }
        }
    }

    class Preview(
        val file: HistoryFileItem,
        val parent: Detail?,
        val incomingOpId: String?,
    ) : HistoryInteraction("preview")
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

    fun openMenu(anchor: HistoryMenuAnchor) = show(HistoryInteraction.Menu(anchor))

    fun menuAt(anchor: HistoryMenuAnchor): HistoryInteraction.Menu? =
        (current as? HistoryInteraction.Menu)?.takeIf { it.anchor == anchor }

    // The popup can still receive clicks during its exit animation, even after a new opening
    // at the same anchor. Only the opening that rendered the item can authorize its action.
    fun selectMenuItem(owner: HistoryInteraction.Menu, action: () -> Unit) {
        if (dismiss(owner)) action()
    }

    fun openFromList(entry: TransferHistoryEntry) =
        show(HistoryInteraction.Detail(entry, HistoryInteraction.Detail.Origin.LIST))

    fun preview(file: HistoryFileItem, incomingOpId: String? = null) =
        show(HistoryInteraction.Preview(file, detail, incomingOpId))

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
                show(HistoryInteraction.Detail(result, HistoryInteraction.Detail.Origin.LOOKUP))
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
        detailAtStart: HistoryInteraction.Detail?,
        entries: List<TransferHistoryEntry>,
        byId: suspend (Long) -> TransferHistoryEntry?,
    ) {
        val open = detail ?: return
        currentCoroutineContext().ensureActive()
        // A list tap during reload uses the previous page. A notification or restoration
        // that opened meanwhile has its own database snapshot, possibly newer than this page.
        if (open !== detailAtStart && open.origin == HistoryInteraction.Detail.Origin.LOOKUP) {
            traceRefresh(open, "newer_lookup")
            return
        }

        val id = open.entry.id
        // Unpinning can move a row off the loaded page. Only a fresh ID read proves deletion.
        val updated = try {
            entries.firstOrNull { it.id == id } ?: byId(id)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            if (detail !== open) {
                traceRefresh(open, "superseded_error")
                return
            }
            throw error
        }
        currentCoroutineContext().ensureActive()
        when {
            detail !== open -> traceRefresh(open, "superseded")
            updated == null -> {
                traceRefresh(open, "deleted")
                current = HistoryInteraction.Browsing
            }
            else -> {
                open.refreshFrom(updated)
                if (open !== detailAtStart) traceRefresh(open, "opened_during_reload")
            }
        }
    }

    private fun traceRefresh(open: HistoryInteraction.Detail, outcome: String) {
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.history.detail_refresh", opId = open.entry.diagnosticOpId,
            fields = mapOf(
                "entryId" to open.entry.id.toString(),
                "origin" to open.origin.name,
                "outcome" to outcome,
            ),
        )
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
