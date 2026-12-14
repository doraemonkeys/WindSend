package com.doraemon.windsend.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Jobs and URI grants must become visible together, before a lazy transfer can run or be cancelled.
 * Progress is independent of membership and never needs to wake the foreground controller.
 */
class ActiveTransferRegistry {
    private val lock = Any()
    private val jobs = mutableMapOf<String, Entry>()
    private val states = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = states.asStateFlow()

    internal fun claim(
        initial: ActiveTransferState,
        retainedUris: List<String>,
        createLazyJob: () -> Job,
    ): Job? = synchronized(lock) {
        if (initial.deviceId in jobs) return null
        // A gap with no jobs ends the grace period and all service grants, even if the idle
        // notification is delivered after the next claim. Overlapping jobs share the first ID.
        val sessionId = jobs.values.firstOrNull()?.sessionId ?: initial.transferId
        val job = createLazyJob()
        jobs[initial.deviceId] = Entry(initial.transferId, sessionId, job, retainedUris)
        states.update { it + (initial.deviceId to initial) }
        job
    }

    internal fun release(deviceId: String, transferId: String): Unit = synchronized(lock) {
        if (jobs[deviceId]?.transferId != transferId) return
        jobs.remove(deviceId)
        states.update { it - deviceId }
    }

    internal fun updateState(
        deviceId: String,
        transferId: String,
        transform: (ActiveTransferState) -> ActiveTransferState,
    ) {
        states.update { current ->
            val existing = current[deviceId] ?: return@update current
            if (existing.transferId != transferId) return@update current
            current + (deviceId to transform(existing))
        }
    }

    fun foregroundSession(): ForegroundTransferSession? = synchronized(lock) {
        val first = jobs.values.firstOrNull() ?: return null
        ForegroundTransferSession(
            sessionId = first.sessionId,
            transfers = states.value.values,
            retainedUris = jobs.values.flatMap { it.retainedUris }.distinct(),
        )
    }

    internal fun cancelDevice(deviceId: String) {
        synchronized(lock) { jobs[deviceId]?.job }?.cancelByUser()
    }

    internal fun cancelTransfer(transferId: String) {
        synchronized(lock) { jobs.values.firstOrNull { it.transferId == transferId }?.job }?.cancelByUser()
    }

    internal fun cancelAll() {
        // Cancelling a lazy job may synchronously run its completion handler and release the claim.
        synchronized(lock) { jobs.values.map { it.job } }.forEach { it.cancelByUser() }
    }

    private fun Job.cancelByUser() = cancel(CancellationException("Transfer cancelled by user"))

    private data class Entry(
        val transferId: String,
        val sessionId: String,
        val job: Job,
        val retainedUris: List<String>,
    )
}

class ForegroundTransferSession(
    val sessionId: String,
    val transfers: Collection<ActiveTransferState>,
    val retainedUris: List<String>,
)
