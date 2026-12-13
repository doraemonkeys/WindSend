package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Equal routes must represent the same network and routing policy, including across reconnects. */
interface SocketRoute {
    val name: String
    fun bind(socket: Socket)

    /** Resolve on the bound network. Implementations must suspend cancellably while waiting for DNS. */
    suspend fun resolve(host: String): InetAddress
}

fun interface SocketRouteSelector {
    /** Null leaves both routing and DNS to the OS. */
    fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute?

    suspend fun awaitReady(host: String, mode: ConnectionMode) {}

    companion object {
        val System = SocketRouteSelector { _, _ -> null }
    }
}

/**
 * Only remember a failed physical path when the same endpoint actually answered on the default
 * path. Offline peers and empty scan addresses teach us nothing about the network.
 */
class TcpRoutes(
    private val selector: SocketRouteSelector = SocketRouteSelector.System,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val fallbackTimes = object : LinkedHashMap<RouteKey, Long>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RouteKey, Long>) =
            size > MAX_RECENT_FALLBACKS
    }

    internal suspend fun awaitReady(host: String, mode: ConnectionMode) = selector.awaitReady(host, mode)

    internal fun plan(endpoint: DeviceEndpoint, mode: ConnectionMode): RoutePlan? {
        val physical = selector.preferredRoute(endpoint.host, mode) ?: return null
        val key = RouteKey(endpoint, mode, physical)
        val systemFirst = synchronized(fallbackTimes) {
            val last = fallbackTimes[key]
            last != null && nowNanos() - last < FALLBACK_TTL_NANOS
        }
        return RoutePlan(key, systemFirst)
    }

    internal fun canRetry(plan: RoutePlan): Boolean {
        // The user can revoke permission or change networks while the first attempt is pending.
        val key = plan.key
        return !plan.systemFirst || selector.preferredRoute(key.endpoint.host, key.mode) == key.physical
    }

    internal fun connected(plan: RoutePlan, via: SocketRoute?) {
        synchronized(fallbackTimes) {
            if (via != null) {
                fallbackTimes.remove(plan.key)
            } else if (!plan.systemFirst) {
                // A cached success must not extend the cooldown indefinitely.
                fallbackTimes[plan.key] = nowNanos()
            }
        }
    }

    private companion object {
        const val MAX_RECENT_FALLBACKS = 128
        val FALLBACK_TTL_NANOS = TimeUnit.SECONDS.toNanos(30)
    }
}

internal data class RouteKey(val endpoint: DeviceEndpoint, val mode: ConnectionMode, val physical: SocketRoute)

internal data class RoutePlan(val key: RouteKey, val systemFirst: Boolean) {
    val firstRoute: SocketRoute? get() = if (systemFirst) null else key.physical
    val fallbackRoute: SocketRoute? get() = if (systemFirst) key.physical else null

    // Split the whole attempt before binding or resolving. Retrying never resets the outer deadline.
    fun firstDeadline(start: Long, deadline: Long): Long = start + (deadline - start) / 2
}
