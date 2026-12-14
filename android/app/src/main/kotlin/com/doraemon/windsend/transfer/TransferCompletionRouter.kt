package com.doraemon.windsend.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single-decision router ensuring every completed transfer is surfaced cleanly:
 * - When `MainActivity` is resumed -> queued into [pendingForegroundEvents] for immediate
 *   in-app `ActionFeedbackBar` display (including secondary screens and configuration changes).
 * - When `MainActivity` is not resumed -> dispatched to [postBackgroundNotification]; if the
 *   notification was posted (`true`), nothing enters [pendingForegroundEvents] so returning to
 *   the app never duplicates the alert. If the notification could not be posted (e.g. Android 13+
 *   without notification permission or Activity momentarily paused behind a system picker), non-
 *   cancelled outcomes fall back into [pendingForegroundEvents] so results are never silently lost.
 */
class TransferCompletionRouter(
    private val isMainActivityResumed: () -> Boolean,
    private val postBackgroundNotification: (TransferOutcome) -> Boolean,
    private val maxPendingEvents: Int = DEFAULT_MAX_PENDING_EVENTS,
) {
    init {
        require(maxPendingEvents > 0) { "maxPendingEvents must be > 0, got $maxPendingEvents" }
    }

    private val _pendingForegroundEvents = MutableStateFlow<List<TransferCompletionEvent>>(emptyList())
    val pendingForegroundEvents: StateFlow<List<TransferCompletionEvent>> = _pendingForegroundEvents.asStateFlow()

    fun route(event: TransferCompletionEvent) {
        if (isMainActivityResumed()) {
            enqueueForeground(event)
        } else {
            val notified = postBackgroundNotification(event.outcome)
            if (!notified && event.outcome !is TransferOutcome.Cancelled) {
                enqueueForeground(event)
            }
        }
    }

    private fun enqueueForeground(event: TransferCompletionEvent) {
        _pendingForegroundEvents.update { current ->
            val next = current + event
            if (next.size > maxPendingEvents) next.takeLast(maxPendingEvents) else next
        }
    }

    fun acknowledge(transferId: TransferId) {
        _pendingForegroundEvents.update { current ->
            current.filterNot { it.transferId == transferId }
        }
    }

    companion object {
        const val DEFAULT_MAX_PENDING_EVENTS: Int = 8
    }
}
