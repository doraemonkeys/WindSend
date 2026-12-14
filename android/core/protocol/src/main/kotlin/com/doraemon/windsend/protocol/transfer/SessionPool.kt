package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.WindSendSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
 * Leader-Probe + Mode-Dependent Fan-out pool for persistent [WindSendSession] connections.
 *
 * Design rationale:
 * - Zero overhead on the high-frequency Direct LAN path: the first caller (typically `uploadInfo`)
 *   resolves [ConnectionMode.DIRECT] and warms connection #1; subsequent workers reuse idle
 *   sessions immediately or dial in parallel up to [maxDirectConnections] without serialization.
 * - Relay-ready without rewriting transfer engines: once [ConnectionMode.RELAY] is detected, new
 *   connections serialize one at a time up to [maxRelayConnections] (aligning with `windSend-rs`'s
 *   single-idle-bridge replenishment loop), and [close] sends `endConnection` only for relay
 *   tunnels so direct LAN teardown incurs zero extra RTT.
 */
class SessionPool(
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
    private val idle = ArrayDeque<OpenedSession>()
    private val waiters = ArrayDeque<CompletableDeferred<Unit>>()

    private var closed: Boolean = false
    private var resolvedMode: ConnectionMode? = null
    private var effectiveMaxRelayConnections: Int = maxRelayConnections
    private var probeDeferred: CompletableDeferred<ConnectionMode?>? = null

    // In-flight dials reserve capacity but cannot serve a range or justify recovery.
    private var opening = 0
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
                is AcquireAction.Reuse -> return action.session

                is AcquireAction.WaitProbe -> {
                    action.deferred.await()
                }

                is AcquireAction.LeadProbe -> {
                    return executeLeadProbe(preference, action.deferred)
                }

                is AcquireAction.OpenDirect -> {
                    return executeDirectOpen()
                }

                is AcquireAction.LeadRelayCreate -> {
                    val opened = executeRelayOpen(action.request)
                    if (opened != null) return opened
                }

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
                    idle.addLast(opened)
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
        withContext(NonCancellable) {
            mutex.withLock {
                if (closed) {
                    toClose = emptyList()
                } else {
                    closed = true
                    toClose = idle.toList()
                    idle.clear()
                    toClose.forEach { connected.remove(it.session) }
                    while (waiters.isNotEmpty()) {
                        waiters.removeFirst().cancel(CancellationException("SessionPool closed"))
                    }
                }
            }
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
                if (!candidate.session.isClosed) {
                    reusedCount++
                    return@withLock AcquireAction.Reuse(candidate)
                }
                connected.remove(candidate.session)
            }

            when (resolvedMode) {
                null -> {
                    val existingProbe = probeDeferred
                    if (existingProbe != null) {
                        AcquireAction.WaitProbe(existingProbe)
                    } else {
                        val created = CompletableDeferred<ConnectionMode?>()
                        probeDeferred = created
                        opening++
                        AcquireAction.LeadProbe(created)
                    }
                }

                ConnectionMode.DIRECT -> {
                    if (connected.size + opening < maxDirectConnections) {
                        opening++
                        AcquireAction.OpenDirect
                    } else {
                        waitForCapacityLocked()
                    }
                }

                ConnectionMode.RELAY -> {
                    // A returned session can serve a waiter before the pending dial finishes.
                    if (opening > 0 || connected.size >= effectiveMaxRelayConnections) {
                        waitForCapacityLocked()
                    } else {
                        val request = if (connected.all { it.isClosed }) {
                            SessionRequest.Required(ConnectionPreference.ONLY_RELAY)
                        } else {
                            SessionRequest.ExpandRelay
                        }
                        opening++
                        AcquireAction.LeadRelayCreate(request)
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
        opening--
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
                    opening--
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
                    opening--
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

    private suspend fun executeDirectOpen(): OpenedSession {
        val opened = try {
            connector.open(SessionRequest.Required(ConnectionPreference.ONLY_DIRECT))
        } catch (err: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    opening--
                    wakeOneWaiterLocked()
                }
            }
            throw err
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                if (closed) {
                    opening--
                    wakeOneWaiterLocked()
                    false
                } else {
                    registerLocked(opened)
                    true
                }
            }
        }
        if (!accepted) {
            closeSessionSafely(opened, gracefulEnd = true)
            throw CancellationException("SessionPool closed during direct connect")
        }
        return opened
    }

    private suspend fun executeRelayOpen(request: SessionRequest): OpenedSession? {
        val opened = try {
            connector.open(request)
        } catch (err: Throwable) {
            val failure = when (err) {
                is ProtocolException.RelayDeviceBusy -> err.errorKind
                is ProtocolException.Timeout -> err.errorKind
                else -> null
            }
            val reducedLimit = withContext(NonCancellable) {
                mutex.withLock {
                    opening--
                    val healthy = connected.count { !it.isClosed }
                    when {
                        !closed && request == SessionRequest.ExpandRelay && failure != null && healthy > 0 -> {
                            // Only an unassigned range can wait for reuse. Never replay a failed transfer.
                            effectiveMaxRelayConnections = healthy
                            wakeOneWaiterLocked()
                            healthy
                        }
                        err is CancellationException -> {
                            wakeOneWaiterLocked()
                            null
                        }
                        else -> {
                            while (waiters.isNotEmpty()) waiters.removeFirst().completeExceptionally(err)
                            null
                        }
                    }
                }
            }
            if (reducedLimit == null || failure == null) throw err
            trace?.milestone(
                event = "transfer.relay.reuse_existing",
                level = DiagnosticLevel.INFO,
                fields = mapOf("reason" to failure.name, "limit" to reducedLimit.toString()),
            )
            return null
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                if (closed) {
                    opening--
                    false
                } else {
                    registerLocked(opened)
                    if (connected.size < effectiveMaxRelayConnections) wakeOneWaiterLocked()
                    true
                }
            }
        }
        if (!accepted) {
            closeSessionSafely(opened, gracefulEnd = true)
            throw CancellationException("SessionPool closed during relay connect")
        }
        return opened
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

    private sealed interface AcquireAction {
        data class Reuse(val session: OpenedSession) : AcquireAction
        data class WaitProbe(val deferred: CompletableDeferred<ConnectionMode?>) : AcquireAction
        data class LeadProbe(val deferred: CompletableDeferred<ConnectionMode?>) : AcquireAction
        data object OpenDirect : AcquireAction
        data class LeadRelayCreate(val request: SessionRequest) : AcquireAction
        data class WaitCapacity(val waiter: CompletableDeferred<Unit>) : AcquireAction
    }

    companion object {
        const val DEFAULT_MAX_RELAY_CONNECTIONS: Int = 2
    }
}
