package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.WindSendSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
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

/**
 * Abstraction for opening an authenticated [WindSendSession] over either direct LAN TLS or a
 * future relay tunnel without coupling uploaders/downloaders to transport selection.
 */
fun interface SessionConnector {
    suspend fun open(preference: ConnectionPreference): OpenedSession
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
    private var relayCreateDeferred: CompletableDeferred<Unit>? = null

    private var liveConnections: Int = 0
    private var peakConnections: Int = 0
    private var totalCreated: Int = 0
    private var reusedCount: Int = 0

    suspend fun acquire(
        preference: ConnectionPreference = ConnectionPreference.AUTO,
    ): OpenedSession {
        while (true) {
            val action = selectAcquireAction(preference)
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

                is AcquireAction.WaitRelayCreate -> {
                    action.deferred.await()
                }

                is AcquireAction.LeadRelayCreate -> {
                    val opened = executeRelayOpen(action.deferred)
                    if (opened != null) return opened
                }

                is AcquireAction.WaitCapacity -> {
                    try {
                        action.waiter.await()
                    } catch (err: CancellationException) {
                        withContext(NonCancellable) {
                            mutex.withLock { waiters.remove(action.waiter) }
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
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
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
                liveConnections = (liveConnections - 1).coerceAtLeast(0)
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
            activeConnections = liveConnections - idle.size,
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
                    liveConnections = (liveConnections - toClose.size).coerceAtLeast(0)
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

    private suspend fun selectAcquireAction(preference: ConnectionPreference): AcquireAction {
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
                liveConnections = (liveConnections - 1).coerceAtLeast(0)
            }

            when (resolvedMode) {
                null -> {
                    val existingProbe = probeDeferred
                    if (existingProbe != null) {
                        AcquireAction.WaitProbe(existingProbe)
                    } else {
                        val created = CompletableDeferred<ConnectionMode?>()
                        probeDeferred = created
                        liveConnections++
                        peakConnections = maxOf(peakConnections, liveConnections)
                        AcquireAction.LeadProbe(created)
                    }
                }

                ConnectionMode.DIRECT -> {
                    if (liveConnections < maxDirectConnections) {
                        liveConnections++
                        peakConnections = maxOf(peakConnections, liveConnections)
                        AcquireAction.OpenDirect
                    } else {
                        val waiter = CompletableDeferred<Unit>()
                        waiters.addLast(waiter)
                        AcquireAction.WaitCapacity(waiter)
                    }
                }

                ConnectionMode.RELAY -> {
                    val existingRelayCreate = relayCreateDeferred
                    if (existingRelayCreate != null) {
                        AcquireAction.WaitRelayCreate(existingRelayCreate)
                    } else if (liveConnections < effectiveMaxRelayConnections) {
                        val created = CompletableDeferred<Unit>()
                        relayCreateDeferred = created
                        liveConnections++
                        peakConnections = maxOf(peakConnections, liveConnections)
                        AcquireAction.LeadRelayCreate(created)
                    } else {
                        val waiter = CompletableDeferred<Unit>()
                        waiters.addLast(waiter)
                        AcquireAction.WaitCapacity(waiter)
                    }
                }
            }
        }
    }

    private suspend fun executeLeadProbe(
        preference: ConnectionPreference,
        deferred: CompletableDeferred<ConnectionMode?>,
    ): OpenedSession {
        val opened = try {
            connector.open(preference)
        } catch (err: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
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
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
                    deferred.cancel(CancellationException("SessionPool closed during probe"))
                    wakeOneWaiterLocked()
                    false
                } else {
                    resolvedMode = opened.mode
                    totalCreated++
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
            connector.open(ConnectionPreference.ONLY_DIRECT)
        } catch (err: Throwable) {
            withContext(NonCancellable) {
                mutex.withLock {
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
                    wakeOneWaiterLocked()
                }
            }
            throw err
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                if (closed) {
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
                    wakeOneWaiterLocked()
                    false
                } else {
                    totalCreated++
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

    private suspend fun executeRelayOpen(deferred: CompletableDeferred<Unit>): OpenedSession? {
        val opened = try {
            connector.open(ConnectionPreference.ONLY_RELAY)
        } catch (err: Throwable) {
            var degradedToExisting = false
            withContext(NonCancellable) {
                mutex.withLock {
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
                    if (relayCreateDeferred === deferred) {
                        relayCreateDeferred = null
                    }
                    if (!closed && err is ProtocolException.RelayDeviceBusy && liveConnections > 0) {
                        // Scaling out an extra relay channel hit DEVICE_BUSY while at least one
                        // live relay session is healthy: cap scale-out to the live count and let
                        // this worker and all waiting workers reuse the active session(s).
                        effectiveMaxRelayConnections = minOf(effectiveMaxRelayConnections, liveConnections)
                        degradedToExisting = true
                        if (!deferred.isCompleted) {
                            deferred.complete(Unit)
                        }
                    } else if (!deferred.isCompleted) {
                        if (err is CancellationException) {
                            deferred.complete(Unit)
                        } else {
                            deferred.completeExceptionally(err)
                        }
                    }
                    wakeOneWaiterLocked()
                }
            }
            if (degradedToExisting) {
                return null
            }
            throw err
        }
        val accepted = withContext(NonCancellable) {
            mutex.withLock {
                if (relayCreateDeferred === deferred) {
                    relayCreateDeferred = null
                }
                if (closed) {
                    liveConnections = (liveConnections - 1).coerceAtLeast(0)
                    deferred.cancel(CancellationException("SessionPool closed during relay connect"))
                    wakeOneWaiterLocked()
                    false
                } else {
                    totalCreated++
                    deferred.complete(Unit)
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
        data class WaitRelayCreate(val deferred: CompletableDeferred<Unit>) : AcquireAction
        data class LeadRelayCreate(val deferred: CompletableDeferred<Unit>) : AcquireAction
        data class WaitCapacity(val waiter: CompletableDeferred<Unit>) : AcquireAction
    }

    companion object {
        const val DEFAULT_MAX_RELAY_CONNECTIONS: Int = 2
    }
}
