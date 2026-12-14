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
        // Overlapping jobs share the first ID. Never carry a grace window or assume previously
        // submitted grants cover a new session, even if the idle callback has yet to arrive.
        val sessionId = jobs.values.firstOrNull()?.sessionId ?: initial.transferId
        val job = createLazyJob()
        jobs[initial.deviceId] = Entry(initial.transferId, sessionId, job, readGrants)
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

    // StateFlow can conflate an empty interval with a replacement on the same device.
    // Read identity and progress together without flattening the URI list on every tick.
    internal fun transfersFor(sessionId: String): Collection<ActiveTransferState> = synchronized(lock) {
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

    internal fun cancelTransfer(transferId: String) {
        synchronized(lock) { jobs.values.firstOrNull { it.transferId == transferId }?.job }?.cancelByUser()
    }

    internal fun cancelSession(sessionId: String): Boolean {
        // A late notification tap must never target jobs admitted after an idle gap.
        val targets = synchronized(lock) {
            if (jobs.values.firstOrNull()?.sessionId != sessionId) return false
            jobs.values.map { it.job }
        }
        // Lazy cancellation can synchronously release a claim.
        targets.forEach { it.cancelByUser() }
        return true
    }

    private fun Job.cancelByUser() = cancel(CancellationException("Transfer cancelled by user"))

    private data class Entry(
        val transferId: String,
        val sessionId: String,
        val job: Job,
        val readGrants: ReadGrantCandidates,
    )
}

class ForegroundTransferSession(
    val sessionId: String,
    val transfers: Collection<ActiveTransferState>,
    private val grantsByTransfer: Map<String, ReadGrantCandidates>,
) {
    fun pendingReadGrants(submitted: Set<String> = emptySet()): ReadGrantCandidates =
        ReadGrantCandidates.pending(grantsByTransfer.values, submitted)

    // An empty set can be handed off with a bare start. A missing transfer cannot.
    fun readGrantsFor(transferId: String): ReadGrantCandidates? = grantsByTransfer[transferId]
}
