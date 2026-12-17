package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.copySource
import com.doraemon.windsend.clipboard.forRetention
import com.doraemon.windsend.clipboard.textHistory
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

internal sealed interface AppCompletion {
    val opId: String?
    val copySource: CopySource?
    val textHistory: IncomingRecord? get() = null

    data class Files(val event: TransferCompletionEvent) : AppCompletion {
        override val opId get() = event.outcome.diagnosticOpId
        val recoveryId get() = opId?.takeIf(String::isNotBlank) ?: event.transferId.value
        override val copySource get() = CopySource.SavedFile.from(event.outcome)
    }

    data class Clipboard(
        override val opId: String,
        val peer: String,
        val result: ClipboardOutcome.Immediate,
    ) : AppCompletion {
        private val receipt get() = (result as? ClipboardOutcome.Reply)?.receipt
        override val copySource get() = receipt?.copySource
        override val textHistory get() = receipt?.textHistory

        fun forRetention(): Clipboard {
            if (result !is ClipboardOutcome.Reply) return this
            val receipt = result.receipt.forRetention()
            return if (receipt === result.receipt) this else copy(result = ClipboardOutcome.Reply(receipt))
        }
    }
}

/** The foreground window and the notification drawer must not both announce the same result. */
internal class CompletionRouter(
    private val isMainActivityResumed: () -> Boolean,
    private val postBackgroundNotification: (AppCompletion) -> NotificationPostResult,
    private val diagnostics: DiagnosticRecorder,
    private val maxPendingEvents: Int = DEFAULT_MAX_PENDING_EVENTS,
    private val onBackgroundCopy: (AppCompletion) -> Unit = {},
) {
    init { require(maxPendingEvents > 0) }

    private val pending = MutableStateFlow<List<AppCompletion>>(emptyList())
    val pendingForegroundEvents = pending.asStateFlow()

    fun route(completion: AppCompletion) {
        if (isMainActivityResumed()) return enqueue(completion, "main_resumed")
        if (completion.textHistory?.revokedByUser == true) {
            return completion.recordRoute("suppressed", "text_revoked")
        }
        // Cancellation already has immediate feedback from the progress UI.
        if (completion is AppCompletion.Files && completion.event.outcome is TransferOutcome.Cancelled) {
            return completion.recordRoute("suppressed", "background_cancelled")
        }
        // Announcing a result never consumes the user's opportunity to copy it.
        if (completion.copySource != null) onBackgroundCopy(completion)
        val result = postBackgroundNotification(completion)
        val reason = result.name.lowercase()
        if (result == NotificationPostResult.POSTED) {
            completion.recordRoute("notification", reason)
        } else {
            // A transient toast can be suppressed along with notifications.
            enqueue(completion, reason)
        }
    }

    fun discard(record: IncomingRecord) {
        pending.update { batch -> batch.filterNot { it.textHistory === record } }
    }

    private fun enqueue(completion: AppCompletion, reason: String) {
        val deferred = if (completion is AppCompletion.Clipboard) completion.forRetention() else completion
        while (true) {
            val queued = pending.value
            if (deferred.textHistory?.revokedByUser == true) {
                return completion.recordRoute("suppressed", "text_revoked")
            }
            val next = ArrayList<AppCompletion>(queued.size + 1)
            next.addAll(queued)
            val evicted = if (next.size == maxPendingEvents) {
                // Keep the newest result and evict a passive hint before a pending copy.
                val oldestHint = next.indexOfFirst { it.copySource == null }
                next.removeAt(oldestHint.coerceAtLeast(0))
            } else null
            next.add(deferred)
            // A concurrent drain can invalidate an eviction. Only report the committed decision.
            if (!pending.compareAndSet(queued, next)) continue
            completion.recordRoute("foreground_queue", reason)
            evicted?.record("completion.evicted", DiagnosticLevel.WARN) {
                put("capacity", maxPendingEvents.toString())
                put("pendingCopy", (evicted.copySource != null).toString())
            }
            return
        }
    }

    private fun AppCompletion.recordRoute(destination: String, reason: String) =
        record("completion.routed", DiagnosticLevel.INFO) {
            put("destination", destination)
            put("reason", reason)
        }

    private inline fun AppCompletion.record(
        event: String,
        level: DiagnosticLevel,
        fields: MutableMap<String, String>.() -> Unit,
    ) {
        if (level.priority < diagnostics.minLevel.priority) return
        diagnostics.record(
            level = level, stage = DiagnosticStage.UI, event = event, opId = opId,
            fields = buildMap {
                if (this@record is AppCompletion.Files) put("transferId", this@record.event.transferId.value)
                fields()
            },
        )
    }

    // A single resumed window consumes the batch. New arrivals cannot be lost
    // between reading the snapshot and acknowledging the last element.
    fun drain(): List<AppCompletion> = pending.getAndUpdate { emptyList() }

    private companion object {
        const val DEFAULT_MAX_PENDING_EVENTS = 8
    }
}
