package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.WindSendSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class ConnectionMode(val wireTag: String) {
    DIRECT("direct"),
    RELAY("relay"),
}

enum class ConnectionPreference {
    AUTO,
    ONLY_DIRECT,
    ONLY_RELAY,
}

data class OpenedSession(
    val session: WindSendSession,
    val mode: ConnectionMode,
)

/** A relay-only preference can still be the first, indispensable connection. */
sealed interface SessionRequest {
    data class Required(val preference: ConnectionPreference) : SessionRequest
    data object ExpandRelay : SessionRequest
}

fun interface SessionConnector {
    suspend fun open(request: SessionRequest): OpenedSession
}

data class SessionPoolStats(
    val mode: ConnectionMode?,
    val peakConnections: Int,
    val totalCreated: Int,
    val reusedCount: Int,
    val activeConnections: Int,
)

/**
 * One pool per transfer. The first session selects the transport for the remaining ranges.
 * LAN workers can dial in parallel. The desktop replenishes a single idle relay bridge, so
 * [scope] owns at most one expansion and every waiting range can use a returned session.
 * Call [close] before leaving the transfer scope to cancel any unneeded dial.
 */
class SessionPool(
    private val scope: CoroutineScope,
    private val connector: SessionConnector,
    private val maxDirectConnections: Int,
    private val maxRelayConnections: Int = DEFAULT_MAX_RELAY_CONNECTIONS,
    private val relayEndTimeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val trace: OperationTrace? = null,
) {
    init {
        require(maxDirectConnections > 0) {
            "maxDirectConnections must be > 0, got $maxDirectConnections"
        }
        require(maxRelayConnections > 0) {
            "maxRelayConnections must be > 0, got $maxRelayConnections"
        }
    }

    private val mutex = Mutex()
    private val idle = ArrayDeque<AvailableSession>()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    private var closed: Boolean = false
    private var resolvedMode: ConnectionMode? = null
    private var effectiveMaxRelayConnections: Int = maxRelayConnections
    private var probeDeferred: CompletableDeferred<ConnectionMode?>? = null

    // In-flight dials reserve capacity but cannot serve a range or justify recovery.
    private var expansion: Job? = null
    private var requiredOpens = 0
    private val connected = mutableSetOf<WindSendSession>()
    private var peakConnections: Int = 0
    private var totalCreated: Int = 0
    private var reusedCount: Int = 0

    suspend fun acquire(
        preference: ConnectionPreference = ConnectionPreference.AUTO,
    ): OpenedSession {
        while (true) {
            currentCoroutineContext().ensureActive()
            val action = selectAcquireAction()
            when (action) {
                is AvailableSession -> return action.opened

                is AcquireAction.WaitProbe -> {
                    action.deferred.await()
                }

                is AcquireAction.LeadProbe -> {
                    return executeLeadProbe(preference, action.deferred)
                }

                is AcquireAction.OpenRequired -> return executeRequiredOpen(action.preference)

                is AcquireAction.WaitCapacity -> {
                    try {
                        action.waiter.await()
                    } catch (err: CancellationException) {
                        withContext(NonCancellable) {
                            mutex.withLock {
                                if (!waiters.remove(action.waiter)) wakeOneWaiterLocked()
                            }
                        }
                        throw err
                    }
                }
            }
        }
    }

    suspend fun release(opened: OpenedSession) {
        val shouldClose = withContext(NonCancellable) {
            mutex.withLock {
                if (closed || opened.session.isClosed) {
                    connected.remove(opened.session)
                    wakeOneWaiterLocked()
                    true
                } else {
                    idle.addLast(AvailableSession.Returned(opened))
                    wakeOneWaiterLocked()
                    false
                }
            }
        }
        if (shouldClose) {
            closeSessionSafely(opened, gracefulEnd = true)
        }
    }

    suspend fun discard(opened: OpenedSession) {
        withContext(NonCancellable) {
            mutex.withLock {
                connected.remove(opened.session)
                wakeOneWaiterLocked()
            }
            // Broken/desynchronized sessions must close immediately without writing endConnection
            // into a potentially corrupted or wedged relay stream.
            closeSessionSafely(opened, gracefulEnd = false)
        }
    }

    suspend fun stats(): SessionPoolStats = mutex.withLock {
        SessionPoolStats(
            mode = resolvedMode,
            peakConnections = peakConnections,
            totalCreated = totalCreated,
            reusedCount = reusedCount,
            activeConnections = connected.size - idle.size,
        )
    }

    suspend fun close() {
        val toClose: List<OpenedSession>
        val pending: Job?
        withContext(NonCancellable) {
            mutex.withLock {
                pending = expansion
                if (closed) {
                    toClose = emptyList()
                } else {
                    closed = true
                    toClose = idle.map { it.opened }
                    idle.clear()
                    toClose.forEach { connected.remove(it.session) }
                    while (waiters.isNotEmpty()) {
                        waiters.removeFirst().cancel(CancellationException("SessionPool closed"))
                    }
                }
            }
            pending?.cancelAndJoin()
            if (toClose.size <= 1) {
                for (opened in toClose) {
                    closeSessionSafely(opened, gracefulEnd = true)
                }
            } else {
                coroutineScope {
                    for (opened in toClose) {
                        launch { closeSessionSafely(opened, gracefulEnd = true) }
                    }
                }
            }
        }
    }

    private suspend fun selectAcquireAction(): AcquireAction {
        return mutex.withLock {
            if (closed) {
                throw CancellationException("SessionPool is closed")
            }
            while (idle.isNotEmpty()) {
                val candidate = idle.removeLast()
                if (!candidate.opened.session.isClosed) {
                    if (candidate is AvailableSession.Returned) reusedCount++
                    return@withLock candidate
                }
                connected.remove(candidate.opened.session)
            }

            when (resolvedMode) {
                null -> {
                    val existingProbe = probeDeferred
                    if (existingProbe != null) {
                        AcquireAction.WaitProbe(existingProbe)
                    } else {
                        val created = CompletableDeferred<ConnectionMode?>()
                        probeDeferred = created
                        AcquireAction.LeadProbe(created)
                    }
                }

                ConnectionMode.DIRECT -> {
                    if (connected.size + requiredOpens < maxDirectConnections) {
                        requiredOpens++
                        AcquireAction.OpenRequired(ConnectionPreference.ONLY_DIRECT)
                    } else {
                        waitForCapacityLocked()
                    }
                }

                ConnectionMode.RELAY -> {
                    when {
                        requiredOpens > 0 || expansion != null || connected.size >= effectiveMaxRelayConnections ->
                            waitForCapacityLocked()
                        connected.none { !it.isClosed } -> {
                            requiredOpens++
                            AcquireAction.OpenRequired(ConnectionPreference.ONLY_RELAY)
                        }
                        else -> {
                            // The transfer owns the dial. Even the worker that triggered it may take
                            // an earlier return, including when there are only two ranges in total.
                            val action = waitForCapacityLocked()
                            expansion = scope.launch { expandRelay() }
                            action
                        }
                    }
                }
            }
        }
    }

    private fun waitForCapacityLocked(): AcquireAction.WaitCapacity {
        val waiter = CompletableDeferred<Unit>()
        waiters.addLast(waiter)
        return AcquireAction.WaitCapacity(waiter)
    }

    private fun registerLocked(opened: OpenedSession) {
        connected.add(opened.session)
        peakConnections = maxOf(peakConnections, connected.size)
        totalCreated++
    }

    private suspend fun executeLeadProbe(
        preference: ConnectionPreference,
        deferred: CompletableDeferred<ConnectionMode?>,
    ): OpenedSession {
        val opened = try {
            connector.open(SessionRequest.Required(preference))
        } catch (err: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    if (probeDeferred === deferred) {
                        probeDeferred = null
                    }
                    if (!deferred.isCompleted) {
                        if (err is CancellationException) {
                            // Wake waiting followers so a surviving worker takes over the probe
                            // instead of being killed by the leader's cancellation.
                            deferred.complete(null)
                        } else {
                            deferred.completeExceptionally(err)
                        }
                    }
                    wakeOneWaiterLocked()
                }
            }
            throw err
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                if (probeDeferred === deferred) {
                    probeDeferred = null
                }
                if (closed) {
                    deferred.cancel(CancellationException("SessionPool closed during probe"))
                    wakeOneWaiterLocked()
                    false
                } else {
                    resolvedMode = opened.mode
                    registerLocked(opened)
                    deferred.complete(opened.mode)
                    true
                }
            }
        }
        if (!accepted) {
            closeSessionSafely(opened, gracefulEnd = true)
            throw CancellationException("SessionPool closed during probe")
        }
        return opened
    }

    private suspend fun executeRequiredOpen(preference: ConnectionPreference): OpenedSession {
        val opened = try {
            connector.open(SessionRequest.Required(preference))
        } catch (err: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    requiredOpens--
                    if (preference == ConnectionPreference.ONLY_RELAY && err !is CancellationException) {
                        failWaitersLocked(err)
                    } else {
                        wakeOneWaiterLocked()
                    }
                }
            }
            throw err
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                requiredOpens--
                if (closed) {
                    wakeOneWaiterLocked()
                    false
                } else {
                    registerLocked(opened)
                    if (opened.mode == ConnectionMode.RELAY) wakeOneWaiterLocked()
                    true
                }
            }
        }
        if (!accepted) {
            closeSessionSafely(opened, gracefulEnd = true)
            throw CancellationException("SessionPool closed during required connect")
        }
        return opened
    }

    private suspend fun expandRelay() {
        val opened = try {
            if (!expansionNeeded()) return
            try {
                connector.open(SessionRequest.ExpandRelay)
            } catch (busy: ProtocolException.RelayDeviceBusy) {
                // The desktop replenishes its single idle bridge after each handoff. Give it one
                // opportunity to catch up, without taking a range away from a returning session.
                if (mutex.withLock { closed || connected.none { !it.isClosed } }) throw busy
                delay(BRIDGE_REPLENISH_DELAY_MS)
                if (!expansionNeeded(busy)) return
                trace?.milestone(
                    event = "transfer.relay.expansion_retry",
                    level = DiagnosticLevel.DEBUG,
                    fields = mapOf("delayMs" to BRIDGE_REPLENISH_DELAY_MS.toString()),
                )
                connector.open(SessionRequest.ExpandRelay)
            }
        } catch (err: Throwable) {
            finishFailedExpansion(err)
            return
        }

        withContext(NonCancellable) {
            val accepted = mutex.withLock {
                expansion = null
                if (closed) return@withLock false
                registerLocked(opened)
                idle.addLast(AvailableSession.Fresh(opened))
                wakeOneWaiterLocked()
                if (connected.size < effectiveMaxRelayConnections) wakeOneWaiterLocked()
                true
            }
            if (!accepted) closeSessionSafely(opened, gracefulEnd = false)
        }
    }

    private suspend fun expansionNeeded(busy: ProtocolException.RelayDeviceBusy? = null): Boolean =
        mutex.withLock {
            val healthy = connected.any { !it.isClosed }
            if (!closed && !healthy && busy != null) throw busy
            if (!closed && healthy && waiters.isNotEmpty()) return@withLock true
            expansion = null
            wakeOneWaiterLocked()
            false
        }

    private suspend fun finishFailedExpansion(err: Throwable) = withContext(NonCancellable) {
        val limit = mutex.withLock {
            expansion = null
            if (closed) return@withLock null
            val healthy = connected.count { !it.isClosed }
            if (healthy > 0 && (err is ProtocolException.RelayDeviceBusy || err is ProtocolException.Timeout)) {
                effectiveMaxRelayConnections = healthy
                wakeOneWaiterLocked()
                healthy
            } else {
                // A return may already have woken the last waiter. The transfer still owns
                // a terminal failure that cannot be delivered to any pending acquire().
                if (waiters.isEmpty()) throw err
                failWaitersLocked(err)
                null
            }
        }
        if (limit != null && err is ProtocolException) {
            trace?.milestone(
                event = "transfer.relay.reuse_existing",
                level = DiagnosticLevel.INFO,
                fields = mapOf("reason" to err.errorKind.name, "limit" to limit.toString()),
            )
        }
    }

    private fun failWaitersLocked(err: Throwable) {
        while (waiters.isNotEmpty()) waiters.removeFirst().completeExceptionally(err)
    }

    private fun wakeOneWaiterLocked() {
        while (waiters.isNotEmpty()) {
            val next = waiters.removeFirst()
            if (next.complete(Unit)) {
                return
            }
        }
    }

    private suspend fun closeSessionSafely(opened: OpenedSession, gracefulEnd: Boolean) {
        if (gracefulEnd && opened.mode == ConnectionMode.RELAY && !opened.session.isClosed) {
            runCatching {
                opened.session.endConnection(writeTimeoutMs = relayEndTimeoutMs)
            }
        }
        withContext(NonCancellable + ioDispatcher) {
            runCatching { opened.session.close() }
        }
    }

    private sealed interface AvailableSession : AcquireAction {
        val opened: OpenedSession
        class Fresh(override val opened: OpenedSession) : AvailableSession
        class Returned(override val opened: OpenedSession) : AvailableSession
    }

    private sealed interface AcquireAction {
        data class WaitProbe(val deferred: CompletableDeferred<ConnectionMode?>) : AcquireAction
        data class LeadProbe(val deferred: CompletableDeferred<ConnectionMode?>) : AcquireAction
        data class OpenRequired(val preference: ConnectionPreference) : AcquireAction
        data class WaitCapacity(val waiter: CompletableDeferred<Unit>) : AcquireAction
    }

    companion object {
        const val DEFAULT_MAX_RELAY_CONNECTIONS: Int = 2
        private const val BRIDGE_REPLENISH_DELAY_MS = 500L
    }
}
