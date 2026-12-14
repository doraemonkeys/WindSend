package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

/** Only TCP dials can overlap. The connector gets exactly one socket before starting its handshake. */
class TcpDialer(
    private val routes: TcpRoutes = TcpRoutes(),
    private val diagnostics: DiagnosticRecorder? = null,
    private val systemDns: HostResolver = BlockingDns(),
    private val dialDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    internal suspend fun connect(
        endpoint: DeviceEndpoint,
        mode: ConnectionMode,
        deadline: ConnectionDeadline,
        attempt: RouteAttempt = RouteAttempt(),
        trackSocket: (Socket) -> Unit,
    ): Socket {
        currentCoroutineContext().ensureActive()
        if (!routes.awaitReady(endpoint.host, mode, deadline)) {
            throw SocketTimeoutException("Route readiness deadline exceeded")
        }
        deadline.requireMillis(TCP_TIMEOUT_MESSAGE)
        val identity = routes.select(endpoint, mode)
        attempt.selected(identity)
        val plan = routes.plan(endpoint, mode, identity, attempt.hint)
            ?: return dial(endpoint, null, identity.generation, deadline, trackSocket)
        val headStartMs = plan.headStartMs(deadline.requireMillis(TCP_TIMEOUT_MESSAGE).toLong())
        val opId = currentDiagnosticOpId() ?: diagnostics?.nextOperationId()
        val fields = mapOf(
            "mode" to mode.wireTag,
            "network" to requireNotNull(identity.physical).name,
            "generation" to identity.generation.toString(),
            "epoch" to identity.epoch.toString(),
            "headStartMs" to headStartMs.toString(),
            "first" to plan.first.name,
            "verified" to plan.verified.toString(),
        )
        fun logFallback(error: Throwable?) {
            val remaining = deadline.remainingMillis()
            diagnostics?.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CONNECTION,
                event = if (plan.systemFirst) "tcp.network.retry_physical" else "tcp.network.fallback_default",
                opId = opId,
                fields = fields + mapOf(
                    "cause" to (error?.javaClass?.simpleName ?: "pending"),
                    "remainingMs" to remaining.toString(),
                ),
            )
        }
        suspend fun open(path: Path, publish: (Socket) -> Unit): Connected {
            val selected = routes.select(endpoint, mode)
            if (path == Path.PHYSICAL && selected != identity) throw IOException("Route no longer available")
            val physicalPlan = plan.takeIf { path == Path.PHYSICAL }
            val socket = dial(endpoint, physicalPlan, selected.generation, deadline, publish)
            return Connected(path, socket, selected)
        }

        val winner = race(plan, headStartMs, trackSocket, ::logFallback, ::open)
        // A fallback on a newly selected system network says nothing about the original path.
        attempt.selected(winner.identity)
        if (winner.identity == identity) attempt.connected(routes, plan, winner.path)
        diagnostics?.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CONNECTION,
            event = "tcp.network.connected",
            opId = opId,
            fields = fields + mapOf("selected" to winner.path.name, "generation" to winner.identity.generation.toString()),
        )
        return winner.socket
    }

    private data class Connected(val path: Path, val socket: Socket, val identity: RouteIdentity)

    private suspend fun requireRetryable(err: Exception) {
        currentCoroutineContext().ensureActive()
        if (err !is IOException && err !is SecurityException) throw err
    }

    private suspend fun race(
        plan: RoutePlan,
        headStartMs: Long,
        trackSocket: (Socket) -> Unit,
        onFallback: (Throwable?) -> Unit,
        open: suspend (Path, (Socket) -> Unit) -> Connected,
    ): Connected {
        val firstSocket = AtomicReference<Socket>()
        val nextSocket = AtomicReference<Socket>()
        fun closeExcept(winner: Socket?) {
            for (slot in listOf(firstSocket, nextSocket)) {
                slot.get()?.takeUnless { it === winner }?.let { runCatching { it.close() } }
            }
        }
        try {
            val connected = coroutineScope {
                fun start(path: Path, slot: AtomicReference<Socket>) = async(dialDispatcher) {
                    try {
                        Result.success(open(path, slot::set))
                    } catch (err: Exception) {
                        requireRetryable(err)
                        // Losing the race is inconclusive. Only a real dial failure evicts a preference.
                        if (plan.verified && path == plan.first) routes.record(plan, path, RouteOutcome.FAILED)
                        Result.failure(err)
                    }
                }
                var winner: Connected? = null
                val first = start(plan.first, firstSocket)
                try {
                    val early = withTimeoutOrNull(headStartMs) { first.await() }
                    if (early?.isSuccess == true) {
                        winner = early.getOrThrow()
                    } else if (plan.systemFirst && !routes.current(plan)) {
                        // Revocation removes the alternative, not the system dial already in flight.
                        winner = first.await().getOrThrow()
                    } else {
                        onFallback(early?.exceptionOrNull())
                        val second = start(plan.fallback, nextSocket)
                        try {
                            val result = select<Result<Connected>> {
                                first.onAwait { it }
                                second.onAwait { it }
                            }
                            winner = result.getOrNull() ?: first.await().getOrNull() ?: second.await().getOrThrow()
                        } finally {
                            second.cancel()
                        }
                    }
                    requireNotNull(winner)
                } finally {
                    // Close before joining a loser blocked in Socket.connect. A late child observes
                    // cancellation immediately after publishing into its own slot.
                    first.cancel()
                    closeExcept(winner?.socket)
                }
            }
            // Only the joined winner may update the connector's single cancellation handle.
            trackSocket(connected.socket)
            currentCoroutineContext().ensureActive()
            return connected
        } catch (err: Throwable) {
            closeExcept(null)
            throw err
        }
    }

    private suspend fun dial(
        endpoint: DeviceEndpoint,
        physicalPlan: RoutePlan?,
        generation: Long,
        deadline: ConnectionDeadline,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        deadline.requireMillis(TCP_TIMEOUT_MESSAGE)
        val socket = Socket()
        try {
            // Publish before checking cancellation so a late dial cannot escape its owner.
            trackSocket(socket)
            currentCoroutineContext().ensureActive()
            socket.tcpNoDelay = true
            val route = physicalPlan?.route(Path.PHYSICAL)
            route?.bind(socket)
            val host = endpoint.host
            // Numeric LAN addresses never need a resolver thread or a timeout coroutine.
            val address = numericAddress(host) ?: withTimeoutOrNull(deadline.requireMillis("DNS lookup deadline exceeded").toLong()) {
                route?.resolve(host) ?: systemDns.resolve(host, generation)
            } ?: throw SocketTimeoutException("DNS lookup deadline exceeded")
            currentCoroutineContext().ensureActive()
            // VPN policy may have changed while the network-specific resolver was suspended.
            if (physicalPlan != null && !routes.current(physicalPlan)) throw IOException("Route no longer available")
            socket.connect(InetSocketAddress(address, endpoint.port), deadline.requireMillis(TCP_TIMEOUT_MESSAGE))
            currentCoroutineContext().ensureActive()
            return socket
        } catch (err: Throwable) {
            runCatching { socket.close() }
            throw err
        }
    }

    private companion object {
        const val TCP_TIMEOUT_MESSAGE = "TCP connect deadline exceeded"
    }
}
