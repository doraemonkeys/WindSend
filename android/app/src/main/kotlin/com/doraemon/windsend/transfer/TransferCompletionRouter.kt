package com.doraemon.windsend.transfer

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single-decision router ensuring every completed transfer is surfaced exactly once:
 * - When `MainActivity` is resumed -> queued into [pendingForegroundEvents] for immediate
 *   in-app `ActionFeedbackBar` display (including secondary screens and configuration changes).
 * - When `MainActivity` is not resumed -> dispatched exclusively to [postBackgroundNotification],
 *   preventing duplicate alerts when the user later returns to the app.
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
            _pendingForegroundEvents.update { current ->
                val next = current + event
                if (next.size > maxPendingEvents) next.takeLast(maxPendingEvents) else next
            }
        } else {
            postBackgroundNotification(event.outcome)
        }
    }

    fun acknowledge(transferId: String) {
        _pendingForegroundEvents.update { current ->
            current.filterNot { it.transferId == transferId }
        }
    }

    companion object {
        const val DEFAULT_MAX_PENDING_EVENTS: Int = 8
    }
}
