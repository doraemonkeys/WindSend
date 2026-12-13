package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Called on the connector's IO dispatcher. Only the TCP dial may switch networks. Retrying
 * after the handshake starts could replay a relay request or mask an authentication failure.
 */
class TcpDialer(
    private val routes: TcpRoutes = TcpRoutes(),
    private val diagnostics: DiagnosticRecorder? = null,
) {
    internal suspend fun connect(
        endpoint: DeviceEndpoint,
        mode: ConnectionMode,
        deadlineNanos: Long,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        currentCoroutineContext().ensureActive()
        remainingMillis(deadlineNanos)
        routes.awaitReady(endpoint.host, mode)
        val plan = routes.plan(endpoint, mode) ?: return dial(endpoint, null, deadlineNanos, trackSocket)
        val opId = currentDiagnosticOpId() ?: diagnostics?.nextOperationId()
        val fields = mapOf(
            "mode" to mode.wireTag,
            "network" to plan.key.physical.name,
            "systemFirst" to plan.systemFirst.toString(),
        )
        val firstDeadline = plan.firstDeadline(System.nanoTime(), deadlineNanos)
        val socket = try {
            dial(endpoint, plan.firstRoute, firstDeadline, trackSocket)
        } catch (err: Exception) {
            currentCoroutineContext().ensureActive()
            if (err !is IOException && err !is SecurityException) throw err
            remainingMillis(deadlineNanos)
            if (!routes.canRetry(plan)) throw err
            diagnostics?.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CONNECTION,
                event = if (plan.systemFirst) "tcp.network.retry_physical" else "tcp.network.fallback_default",
                opId = opId,
                fields = fields + ("cause" to err.javaClass.simpleName),
            )
            return dial(endpoint, plan.fallbackRoute, deadlineNanos, trackSocket).also {
                routes.connected(plan, plan.fallbackRoute)
            }
        }
        routes.connected(plan, plan.firstRoute)
        diagnostics?.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CONNECTION,
            event = "tcp.network.connected",
            opId = opId,
            fields = fields,
        )
        return socket
    }

    private fun remainingMillis(deadline: Long): Long {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0L) throw SocketTimeoutException("TCP connect deadline exceeded")
        return TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1)
    }

    private suspend fun dial(
        endpoint: DeviceEndpoint,
        route: SocketRoute?,
        deadlineNanos: Long,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        remainingMillis(deadlineNanos)
        val socket = Socket()
        try {
            // Publish every socket before checking cancellation so the connector's cancellation
            // watcher cannot miss a new socket in the gap between attempts.
            trackSocket(socket)
            currentCoroutineContext().ensureActive()
            socket.tcpNoDelay = true
            route?.bind(socket)
            val host = endpoint.host
            // Numeric LAN addresses never need a resolver thread or a timeout coroutine.
            val address = numericAddress(host) ?: withTimeoutOrNull(remainingMillis(deadlineNanos)) {
                route?.resolve(host) ?: systemDns.resolve { InetAddress.getByName(host) }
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
        val systemDns = BlockingDns()
    }
}
