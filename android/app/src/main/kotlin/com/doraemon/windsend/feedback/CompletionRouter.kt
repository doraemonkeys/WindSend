package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.copySource
import com.doraemon.windsend.clipboard.forRetention
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

internal sealed interface AppCompletion {
    val copySource: CopySource?

    data class Files(val event: TransferCompletionEvent) : AppCompletion {
        override val copySource get() = CopySource.SavedFile.from(event.outcome)
    }

    data class Clipboard(val opId: String, val peer: String, val result: ClipboardOutcome.Immediate) : AppCompletion {
        override val copySource get() = (result as? ClipboardOutcome.Received)?.receipt?.copySource

        fun forRetention(): Clipboard {
            if (result !is ClipboardOutcome.Received) return this
            val receipt = result.receipt.forRetention()
            return if (receipt === result.receipt) this else copy(result = ClipboardOutcome.Received(receipt))
        }
    }
}

/** The foreground window and the notification drawer must not both announce the same result. */
internal class CompletionRouter(
    private val isMainActivityResumed: () -> Boolean,
    private val postBackgroundNotification: (AppCompletion) -> Boolean,
    private val maxPendingEvents: Int = DEFAULT_MAX_PENDING_EVENTS,
) {
    init { require(maxPendingEvents > 0) }

    private val pending = MutableStateFlow<List<AppCompletion>>(emptyList())
    val pendingForegroundEvents = pending.asStateFlow()

    fun route(completion: AppCompletion) {
        if (!isMainActivityResumed()) {
            // Cancellation already has immediate feedback from the progress UI.
            if (completion is AppCompletion.Files && completion.event.outcome is TransferOutcome.Cancelled) return
            if (postBackgroundNotification(completion)) return
        }
        // Deferring until RESUMED is also necessary when the main composition survives
        // behind another task. A transient toast can be suppressed along with notifications.
        val deferred = if (completion is AppCompletion.Clipboard) completion.forRetention() else completion
        pending.update { queued ->
            if (queued.size < maxPendingEvents) return@update queued + deferred
            // Keep the newest result and evict a passive hint before a pending copy.
            val oldestHint = queued.indexOfFirst { it.copySource == null }
            queued.toMutableList().apply {
                removeAt(oldestHint.coerceAtLeast(0))
                add(deferred)
            }
        }
    }

    // A single resumed window consumes the batch. New arrivals cannot be lost
    // between reading the snapshot and acknowledging the last element.
    fun drain(): List<AppCompletion> = pending.getAndUpdate { emptyList() }

    private companion object {
        const val DEFAULT_MAX_PENDING_EVENTS = 8
    }
}
