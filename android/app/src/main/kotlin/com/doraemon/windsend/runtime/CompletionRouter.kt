package com.doraemon.windsend.runtime

import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal sealed interface AppCompletion {
    data class Files(val event: TransferCompletionEvent) : AppCompletion
    data class Clipboard(val opId: String, val peer: String, val result: ClipboardOutcome.Immediate) : AppCompletion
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
            if (postBackgroundNotification(completion)) return
            if (completion is AppCompletion.Files && completion.event.outcome is TransferOutcome.Cancelled) return
        }
        // Deferring until RESUMED is also necessary when the main composition survives
        // behind another task. A transient toast can be suppressed along with notifications.
        pending.update { (it + completion).takeLast(maxPendingEvents) }
    }

    fun acknowledge(completion: AppCompletion) {
        pending.update { queue -> queue.filterNot { it === completion } }
    }

    private companion object {
        const val DEFAULT_MAX_PENDING_EVENTS = 8
    }
}
