package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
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
    internal data class DialTarget(
        val endpoint: DeviceEndpoint,
        val mode: ConnectionMode,
        val deadline: ConnectionDeadline,
        val identity: RouteIdentity,
    )

    // Readiness can change the network. Capture it before I/O so even a failed dial has an owner.
    internal suspend fun selectTarget(
        endpoint: DeviceEndpoint,
        mode: ConnectionMode,
        deadline: ConnectionDeadline,
    ): DialTarget {
        currentCoroutineContext().ensureActive()
        if (!routes.awaitReady(endpoint.host, mode, deadline)) {
            throw SocketTimeoutException("Route readiness deadline exceeded")
        }
        deadline.requireMillis(TCP_TIMEOUT_MESSAGE)
        return DialTarget(endpoint, mode, deadline, routes.select(endpoint, mode))
    }

    internal suspend fun connect(
        target: DialTarget,
        hint: RouteHint? = null,
        trackSocket: (Socket) -> Unit,
    ): NetworkResult.Success<Socket> {
        val (endpoint, mode, deadline, identity) = target
        val plan = routes.plan(endpoint, mode, identity, hint)
        if (plan == null) {
            val socket = dial(endpoint, null, identity.networkGeneration, deadline, trackSocket)
            return NetworkResult.Success(socket, identity.networkGeneration)
        }
        val fallbackDelayMs = plan.fallbackDelayMs(deadline.requireMillis(TCP_TIMEOUT_MESSAGE))
        val trace = if (diagnostics != null && currentCoroutineContext()[AggregateRouteDiagnostics] == null) {
            TcpRouteTrace(diagnostics, plan, fallbackDelayMs)
        } else null
        val winner = try {
            race(plan, deadline, fallbackDelayMs, trackSocket, trace)
        } catch (err: Exception) {
            trace?.failed(err)
            throw err
        }
        // A fallback on a newly selected system network says nothing about the original path.
        val verification = if (winner.identity == identity) RouteVerification(routes, plan, winner.path) else null
        trace?.connected(winner.path, winner.identity)
        return NetworkResult.Success(winner.socket, winner.identity.networkGeneration, verification)
    }

    private data class Connected(val path: Path, val socket: Socket, val identity: RouteIdentity)

    private suspend fun dialCandidate(
        plan: RoutePlan,
        path: Path,
        deadline: ConnectionDeadline,
        publish: (Socket) -> Unit,
    ): Result<Connected> {
        val (endpoint, mode, identity) = plan.key
        return try {
            val selected = routes.select(endpoint, mode)
            val physicalPlan = plan.takeIf { path == Path.PHYSICAL }
            if (physicalPlan != null && selected != identity) return Result.failure(IOException(ROUTE_UNAVAILABLE))
            val socket = dial(endpoint, physicalPlan, selected.networkGeneration, deadline, publish)
            Result.success(Connected(path, socket, selected))
        } catch (err: Exception) {
            // Closing a losing socket can surface as an I/O failure. Only independent
            // connection failures count against a previously verified preference.
            currentCoroutineContext().ensureActive()
            if (err !is IOException && err !is SecurityException) throw err
            if (plan.verified && path == plan.first) routes.record(plan, path, RouteOutcome.FAILED)
            Result.failure(err)
        }
    }

    private suspend fun race(
        plan: RoutePlan,
        deadline: ConnectionDeadline,
        fallbackDelayMs: Long,
        trackSocket: (Socket) -> Unit,
        trace: TcpRouteTrace?,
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
                    dialCandidate(plan, path, deadline, slot::set)
                }
                var winner: Socket? = null
                val first = start(plan.first, firstSocket)
                try {
                    // Only the wait expires. A completed dial takes priority even if the timer
                    // resumed the caller first. Both sockets still use the original deadline.
                    val early = withTimeoutOrNull(fallbackDelayMs) { first.await() }
                        ?: if (first.isCompleted) first.await() else null
                    when {
                        early?.isSuccess == true -> early.getOrThrow()
                        deadline.remainingMillis() == 0 -> first.await().getOrThrow()
                        plan.systemFirst && !routes.current(plan) -> first.await().getOrThrow()
                        else -> {
                            trace?.fallbackStarted(early?.exceptionOrNull(), deadline.remainingMillis())
                            val second = start(plan.fallback, nextSocket)
                            try {
                                select<Connected> {
                                    first.onAwait { result -> result.getOrElse { second.await().getOrThrow() } }
                                    second.onAwait { result -> result.getOrElse { first.await().getOrThrow() } }
                                }
                            } finally {
                                second.cancel()
                            }
                        }
                    }.also { winner = it.socket }
                } finally {
                    // Close before joining a loser blocked in Socket.connect. A late child observes
                    // cancellation immediately after publishing into its own slot.
                    first.cancel()
                    closeExcept(winner)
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
                // Binding can block across a policy change. A revoked network must not see a new DNS request.
                if (physicalPlan != null && !routes.current(physicalPlan)) throw IOException(ROUTE_UNAVAILABLE)
                route?.resolve(host) ?: systemDns.resolve(host, generation)
            } ?: throw SocketTimeoutException("DNS lookup deadline exceeded")
            currentCoroutineContext().ensureActive()
            // VPN policy may have changed while the network-specific resolver was suspended.
            if (physicalPlan != null && !routes.current(physicalPlan)) throw IOException(ROUTE_UNAVAILABLE)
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
        const val ROUTE_UNAVAILABLE = "Route no longer available"
    }
}
