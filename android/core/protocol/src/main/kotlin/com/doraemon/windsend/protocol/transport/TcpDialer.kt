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
import java.util.concurrent.TimeUnit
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
        deadlineNanos: Long,
        attempt: RouteAttempt = RouteAttempt(),
        trackSocket: (Socket) -> Unit,
    ): Socket {
        currentCoroutineContext().ensureActive()
        if (!routes.awaitReady(endpoint.host, mode, deadlineNanos)) {
            throw SocketTimeoutException("Route readiness deadline exceeded")
        }
        remainingMillis(deadlineNanos)
        val identity = routes.select(endpoint, mode)
        attempt.selected(identity)
        val plan = routes.plan(endpoint, mode, identity, attempt.hint)
            ?: return dial(endpoint, null, identity.generation, deadlineNanos, trackSocket)
        val opId = currentDiagnosticOpId() ?: diagnostics?.nextOperationId()
        val fields = mapOf(
            "mode" to mode.wireTag,
            "network" to requireNotNull(identity.physical).name,
            "generation" to identity.generation.toString(),
            "first" to plan.first.name,
            "verified" to plan.verified.toString(),
        )
        fun logFallback(error: Throwable?) {
            diagnostics?.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CONNECTION,
                event = if (plan.systemFirst) "tcp.network.retry_physical" else "tcp.network.fallback_default",
                opId = opId,
                fields = fields + ("cause" to (error?.javaClass?.simpleName ?: "pending")),
            )
        }
        suspend fun open(path: Path, publish: (Socket) -> Unit): Connected {
            val selected = routes.select(endpoint, mode)
            if (path == Path.PHYSICAL && selected != identity) throw IOException("Route no longer available")
            val socket = dial(endpoint, plan.route(path), selected.generation, deadlineNanos, publish)
            return Connected(path, socket, selected)
        }

        val winner = if (plan.verified) {
            // A prior success is entitled to the full budget, including a slow system DNS lookup.
            try {
                open(plan.first, trackSocket)
            } catch (err: Exception) {
                requireRetryable(err)
                routes.record(plan, plan.first, RouteOutcome.FAILED)
                remainingMillis(deadlineNanos)
                if (plan.systemFirst && !routes.current(plan)) throw err
                logFallback(err)
                open(plan.fallback, trackSocket)
            }
        } else {
            val graceMs = minOf(MAX_HEAD_START_MS, remainingMillis(deadlineNanos) / 2)
            race(plan, graceMs, trackSocket, ::logFallback, ::open)
        }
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
        graceMs: Long,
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
                        Result.failure(err)
                    }
                }
                var winner: Connected? = null
                val first = start(plan.first, firstSocket)
                try {
                    val early = withTimeoutOrNull(graceMs) { first.await() }
                    if (early?.isSuccess == true) {
                        winner = early.getOrThrow()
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

    private fun remainingMillis(deadline: Long): Long {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) throw SocketTimeoutException("TCP connect deadline exceeded")
        return TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
    }

    private suspend fun dial(
        endpoint: DeviceEndpoint,
        route: SocketRoute?,
        generation: Long,
        deadlineNanos: Long,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        remainingMillis(deadlineNanos)
        val socket = Socket()
        try {
            // Publish before checking cancellation so a late dial cannot escape its owner.
            trackSocket(socket)
            currentCoroutineContext().ensureActive()
            socket.tcpNoDelay = true
            route?.bind(socket)
            val host = endpoint.host
            // Numeric LAN addresses never need a resolver thread or a timeout coroutine.
            val address = numericAddress(host) ?: withTimeoutOrNull(remainingMillis(deadlineNanos)) {
                route?.resolve(host) ?: systemDns.resolve(host, generation)
            } ?: throw SocketTimeoutException("DNS lookup deadline exceeded")
            currentCoroutineContext().ensureActive()
            socket.connect(InetSocketAddress(address, endpoint.port), remainingMillis(deadlineNanos).toInt())
            currentCoroutineContext().ensureActive()
            return socket
        } catch (err: Throwable) {
            runCatching { socket.close() }
            throw err
        }
    }

    private companion object {
        const val MAX_HEAD_START_MS = 250L
    }
}
