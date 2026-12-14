package com.doraemon.windsend.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Jobs and their URI requirements must be visible together before a lazy transfer can run or be cancelled.
 * Progress is independent of membership and never needs to wake the foreground controller.
 */
class ActiveTransferRegistry {
    private val lock = Any()
    private val jobs = mutableMapOf<String, Entry>()
    private val states = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = states.asStateFlow()

    internal fun claim(
        initial: ActiveTransferState,
        readGrants: ReadGrantCandidates,
        createLazyJob: () -> Job,
    ): Job? = synchronized(lock) {
        if (initial.deviceId in jobs) return null
        // The first UUID is already unique across idle gaps. Its session outlives that
        // transfer if other devices are still busy, including during a conflated handoff.
        val sessionId = jobs.values.firstOrNull()?.sessionId ?: ForegroundSessionId(initial.transferId.value)
        val job = createLazyJob()
        jobs[initial.deviceId] = Entry(initial.transferId, sessionId, job, readGrants)
        states.update { it + (initial.deviceId to initial) }
        job
    }

    internal fun release(deviceId: String, transferId: TransferId): Unit = synchronized(lock) {
        if (jobs[deviceId]?.transferId != transferId) return
        jobs.remove(deviceId)
        states.update { it - deviceId }
    }

    internal fun updateState(
        deviceId: String,
        transferId: TransferId,
        transform: (ActiveTransferState) -> ActiveTransferState,
    ) {
        states.update { current ->
            val existing = current[deviceId] ?: return@update current
            if (existing.transferId != transferId) return@update current
            current + (deviceId to transform(existing))
        }
    }

    // StateFlow can conflate an empty interval with a replacement on the same device.
    // Read identity and progress together without flattening the URI list on every tick.
    internal fun transfersFor(sessionId: ForegroundSessionId): Collection<ActiveTransferState> = synchronized(lock) {
        if (jobs.values.firstOrNull()?.sessionId == sessionId) states.value.values else emptyList()
    }

    fun foregroundSession(): ForegroundTransferSession? = synchronized(lock) {
        val first = jobs.values.firstOrNull() ?: return null
        ForegroundTransferSession(
            sessionId = first.sessionId,
            transfers = states.value.values,
            grantsByTransfer = jobs.values.associate { it.transferId to it.readGrants },
        )
    }

    internal fun cancelDevice(deviceId: String) {
        synchronized(lock) { jobs[deviceId]?.job }?.cancelByUser()
    }

    internal fun cancelTransfers(transferIds: Set<TransferId>): Int {
        // Select once under the lock. Cancelling a lazy job can synchronously release its
        // device and admit a replacement, which must never inherit the original request.
        val targets = synchronized(lock) {
            jobs.values.mapNotNull { if (it.transferId in transferIds) it.job else null }
        }
        targets.forEach { it.cancelByUser() }
        return targets.size
    }

    internal fun cancelSessionOnTimeout(sessionId: ForegroundSessionId) {
        val targets = synchronized(lock) {
            if (jobs.values.firstOrNull()?.sessionId != sessionId) return
            jobs.values.map { it.job }
        }
        targets.forEach { it.cancel(CancellationException("Transfer foreground service timed out")) }
    }

    private fun Job.cancelByUser() = cancel(CancellationException("Transfer cancelled by user"))

    private data class Entry(
        val transferId: TransferId,
        val sessionId: ForegroundSessionId,
        val job: Job,
        val readGrants: ReadGrantCandidates,
    )
}

class ForegroundTransferSession(
    val sessionId: ForegroundSessionId,
    val transfers: Collection<ActiveTransferState>,
    private val grantsByTransfer: Map<TransferId, ReadGrantCandidates>,
) {
    fun pendingReadGrants(submitted: Set<String> = emptySet()): ReadGrantCandidates =
        ReadGrantCandidates.pending(grantsByTransfer.values, submitted)

    // An empty set can be handed off with a bare start. A missing transfer cannot.
    fun readGrantsFor(transferId: TransferId): ReadGrantCandidates? = grantsByTransfer[transferId]
}
