package com.doraemon.windsend.transfer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch

/**
 * Confined to the service main dispatcher. The last notify must return before the only
 * stop request, even if the registry drains while Android is building or posting progress.
 */
internal class TransferServiceLifecycle(
    private val scope: CoroutineScope,
    private val registry: ActiveTransferRegistry,
    private val elapsedMs: () -> Long,
    private val promote: (ForegroundSessionId, Collection<ActiveTransferState>) -> Boolean,
    private val publish: (ForegroundSessionId, Collection<ActiveTransferState>) -> Unit,
    private val stop: (ForegroundSessionId, Int) -> Unit,
) {
    private data class Observation(val sessionId: ForegroundSessionId, val startId: Int, val job: Job)

    private var observation: Observation? = null

    fun start(sessionId: ForegroundSessionId, startId: Int) {
        // A grant refresh also advances Android's startId. Only the latest observer may stop.
        observation?.job?.cancel()
        observation = null
        val initial = registry.transfersFor(sessionId)
        // Android still expects promotion if the transfer finished before onStartCommand.
        if (!promote(sessionId, initial) || initial.isEmpty()) {
            stop(sessionId, startId)
            return
        }

        var lastPublishedAtMs = elapsedMs()
        var lastPublished = initial
        val observer = scope.launch {
            registry.activeTransfers
                .map { registry.transfersFor(sessionId) }
                .takeWhile { it.isNotEmpty() }
                .collect { current ->
                    val now = elapsedMs()
                    val progressDue = now - lastPublishedAtMs >= MIN_UPDATE_INTERVAL_MS
                    if (progressDue || notificationContextChanged(lastPublished, current)) {
                        publish(sessionId, current)
                        lastPublishedAtMs = now
                        lastPublished = current
                    }
                }
            observation = null
            stop(sessionId, startId)
        }
        observation = Observation(sessionId, startId, observer)
    }

    fun timeout(startId: Int): ForegroundSessionId? {
        val current = observation?.takeIf { it.startId == startId } ?: return null
        observation = null
        current.job.cancel()
        registry.cancelSessionOnTimeout(current.sessionId)
        stop(current.sessionId, startId)
        return current.sessionId
    }

    // StateFlow can skip the overlap between two transfers. A stalled successor may never
    // emit another progress update, so compare against the last post in display order.
    private fun notificationContextChanged(
        previous: Collection<ActiveTransferState>,
        current: Collection<ActiveTransferState>,
    ): Boolean {
        if (previous.size != current.size) return true
        val published = previous.iterator()
        return current.any { transfer ->
            val prior = published.next()
            prior.transferId != transfer.transferId ||
                prior.deviceId != transfer.deviceId ||
                prior.deviceName != transfer.deviceName ||
                prior.direction != transfer.direction ||
                prior.phase != transfer.phase
        }
    }

    private companion object {
        const val MIN_UPDATE_INTERVAL_MS = 350L
    }
}
