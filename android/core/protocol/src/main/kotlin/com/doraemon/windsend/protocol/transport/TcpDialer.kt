package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** A network's resolver and socket binding must agree, especially with VPN split DNS. */
interface SocketRoute {
    val name: String
    fun bind(socket: Socket)
    fun resolve(host: String): InetAddress
}

fun interface SocketRouteSelector {
    /** Null leaves both routing and DNS to the OS. Called for each new connection. */
    fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute?

    companion object {
        val System = SocketRouteSelector { _, _ -> null }
    }
}

/**
 * Called on the connector's IO dispatcher. Only the TCP dial may switch networks. Retrying
 * after the handshake starts could replay a relay request or mask an authentication failure.
 */
class TcpDialer(
    private val routes: SocketRouteSelector = SocketRouteSelector.System,
    private val diagnostics: DiagnosticRecorder? = null,
) {
    internal suspend fun connect(
        endpoint: DeviceEndpoint,
        mode: ConnectionMode,
        deadlineNanos: Long,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        currentCoroutineContext().ensureActive()
        requireTimeRemaining(deadlineNanos)
        val preferred = routes.preferredRoute(endpoint.host, mode)
        if (preferred != null) {
            val opId = currentDiagnosticOpId() ?: diagnostics?.nextOperationId()
            val fields = mapOf("mode" to mode.wireTag, "network" to preferred.name)
            try {
                val socket = dial(endpoint, preferred, deadlineNanos, trackSocket)
                diagnostics?.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.CONNECTION,
                    event = "tcp.network.connected",
                    opId = opId,
                    fields = fields,
                )
                return socket
            } catch (err: Exception) {
                currentCoroutineContext().ensureActive()
                if (err !is IOException && err !is SecurityException) throw err
                requireTimeRemaining(deadlineNanos)
                diagnostics?.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.CONNECTION,
                    event = "tcp.network.fallback_default",
                    opId = opId,
                    fields = fields + ("cause" to err.javaClass.simpleName),
                )
            }
        }
        return dial(endpoint, null, deadlineNanos, trackSocket)
    }

    private fun requireTimeRemaining(deadlineNanos: Long): Long {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0L) throw SocketTimeoutException("TCP connect deadline exceeded")
        return remaining
    }

    private suspend fun dial(
        endpoint: DeviceEndpoint,
        route: SocketRoute?,
        deadlineNanos: Long,
        trackSocket: (Socket) -> Unit,
    ): Socket {
        val socket = Socket()
        try {
            // Publish every socket before checking cancellation so the connector's cancellation
            // watcher cannot miss a new socket in the gap between attempts.
            trackSocket(socket)
            currentCoroutineContext().ensureActive()
            socket.tcpNoDelay = true
            route?.bind(socket)
            val address = if (route == null) {
                InetSocketAddress(endpoint.host, endpoint.port)
            } else {
                InetSocketAddress(route.resolve(endpoint.host), endpoint.port)
            }
            currentCoroutineContext().ensureActive()
            val remaining = requireTimeRemaining(deadlineNanos)
            // Reserve half the remaining budget for the system route if the first SYN is dropped.
            val budget = if (route == null) remaining else remaining / 2
            val timeoutMs = TimeUnit.NANOSECONDS.toMillis(budget).coerceAtLeast(1).toInt()
            socket.connect(address, timeoutMs)
            currentCoroutineContext().ensureActive()
            return socket
        } catch (err: Throwable) {
            runCatching { socket.close() }
            throw err
        }
    }
}
