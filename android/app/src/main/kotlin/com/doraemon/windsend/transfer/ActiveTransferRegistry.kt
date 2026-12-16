package com.doraemon.windsend.transfer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update

/**
 * Jobs and their URI requirements must be visible together before a lazy transfer can run or be cancelled.
 * Progress is independent of membership and never needs to wake the foreground controller.
 */
class ActiveTransferRegistry {
    private val lock = Any()
    // Membership controls cancellation. Only file transfers occupy a device slot, and
    // a clipboard request only needs the foreground service after its window leaves.
    private data class Member(val deviceId: String, val job: Job)
    private val members = mutableMapOf<TransferId, Member>()
    private val serviceGrants = mutableMapOf<TransferId, ReadGrantCandidates>()
    private var session: ForegroundSessionId? = null
    private val states = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = states.asStateFlow()
    // A window may be forced to leave even if Android rejects service promotion.
    // Such work remains visible and cancellable without claiming a file slot.
    private val background = MutableStateFlow<Map<TransferId, ActiveTransferState>>(emptyMap())
    internal val backgroundRequests = background.asStateFlow()
    private val preparing = MutableStateFlow<Map<TransferId, ActiveTransferState>>(emptyMap())
    internal val serviceChanges = combine(activeTransfers, preparing) { _, _ -> Unit }

    private fun serviceTransfers(): Collection<ActiveTransferState> =
        if (preparing.value.isEmpty()) states.value.values else states.value.values + preparing.value.values

    private fun joinService(id: TransferId, grants: ReadGrantCandidates) {
        if (session == null) session = ForegroundSessionId(id.value)
        serviceGrants[id] = grants
    }

    private fun leaveService(id: TransferId) {
        serviceGrants.remove(id)
        if (serviceGrants.isEmpty()) session = null
    }

    internal fun registerRequest(
        state: ActiveTransferState,
        job: Job,
        onReleased: () -> Unit,
    ): ClipboardRequestRegistration {
        val id = state.transferId
        synchronized(lock) { members[id] = Member(state.deviceId, job) }
        fun detach(remove: Boolean) {
            synchronized(lock) {
                if (remove) {
                    members.remove(id)
                    if (id in background.value) background.value -= id
                }
                if (id !in serviceGrants) return
                leaveService(id)
                preparing.value -= id
            }
            onReleased()
        }
        // File admission precedes release, preserving the service session across a late reply.
        val subscription = job.invokeOnCompletion { detach(true) }
        return ClipboardRequestRegistration(
            protect = { promote ->
                synchronized(lock) {
                    if (id !in members || !job.isActive) return@ClipboardRequestRegistration false
                    joinService(id, ReadGrantCandidates.None)
                    preparing.value += id to state
                }
                var accepted = false
                try {
                    accepted = promote(id)
                    accepted
                } finally {
                    // A rejected handoff stays cancellable by device even without a service.
                    if (!accepted) detach(false)
                }
            },
            showInBackground = {
                synchronized(lock) {
                    if (id in members && job.isActive) background.value += id to state
                }
            },
            release = {
                subscription.dispose()
                detach(true)
            },
        )
    }

    internal fun claim(
        initial: ActiveTransferState,
        readGrants: ReadGrantCandidates,
        createLazyJob: () -> Job,
    ): Job? = synchronized(lock) {
        if (initial.deviceId in states.value) return null
        val job = createLazyJob()
        members[initial.transferId] = Member(initial.deviceId, job)
        joinService(initial.transferId, readGrants)
        states.update { it + (initial.deviceId to initial) }
        job
    }

    internal fun release(deviceId: String, transferId: TransferId): Unit = synchronized(lock) {
        if (states.value[deviceId]?.transferId != transferId) return
        members.remove(transferId)
        leaveService(transferId)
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
        if (session == sessionId) serviceTransfers() else emptyList()
    }

    fun foregroundSession(): ForegroundTransferSession? = synchronized(lock) {
        val sessionId = session ?: return null
        ForegroundTransferSession(
            sessionId = sessionId,
            transfers = serviceTransfers(),
            grantsByTransfer = serviceGrants.toMap(),
        )
    }

    internal fun cancelDevice(deviceId: String) {
        val targets = synchronized(lock) { members.values.filter { it.deviceId == deviceId }.map { it.job } }
        targets.forEach { it.cancelByUser() }
    }

    // A fading progress row may still refer to a completed job on the same device.
    internal fun cancelTransfer(transferId: TransferId) {
        cancelTransfers(setOf(transferId))
    }

    internal fun cancelTransfers(transferIds: Set<TransferId>): Int {
        // Select once under the lock. Cancelling a lazy job can synchronously release its
        // device and admit a replacement, which must never inherit the original request.
        val targets = synchronized(lock) {
            transferIds.mapNotNull { members[it]?.job }
        }
        targets.forEach { it.cancelByUser() }
        return targets.size
    }

    internal fun cancelSessionOnTimeout(sessionId: ForegroundSessionId) {
        val targets = synchronized(lock) {
            if (session != sessionId) return
            serviceGrants.keys.mapNotNull { members[it]?.job }
        }
        targets.forEach { it.cancel(CancellationException("Transfer foreground service timed out")) }
    }

    private fun Job.cancelByUser() = cancel(CancellationException("Transfer cancelled by user"))
}

internal class ClipboardRequestRegistration(
    val protect: ((TransferId) -> Boolean) -> Boolean,
    val showInBackground: () -> Unit,
    val release: () -> Unit,
)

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
