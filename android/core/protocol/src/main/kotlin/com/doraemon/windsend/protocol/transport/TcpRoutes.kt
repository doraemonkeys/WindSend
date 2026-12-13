package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

interface SocketRoute {
    val name: String
    fun bind(socket: Socket)
    suspend fun resolve(host: String): InetAddress
}

/** Read atomically. Relay policy changes can invalidate a path without invalidating LAN reachability. */
data class RouteIdentity(
    val physical: SocketRoute?,
    val generation: Long = 0L,
    val epoch: Long = generation,
)

fun interface SocketRouteSelector {
    fun select(host: String, mode: ConnectionMode): RouteIdentity
    fun readiness(host: String, mode: ConnectionMode): (suspend () -> Unit)? = null

    companion object {
        private val default = RouteIdentity(null)
        val System = SocketRouteSelector { _, _ -> default }
    }
}

internal data class RouteKey(val endpoint: DeviceEndpoint, val mode: ConnectionMode, val identity: RouteIdentity)
internal enum class Path { PHYSICAL, SYSTEM }

/** A port answering the discovery scan is a hint for its own verifier only. */
class RouteHint internal constructor(internal val key: RouteKey, internal val path: Path)

internal data class RoutePlan(val key: RouteKey, val first: Path, val verified: Boolean) {
    val systemFirst get() = first == Path.SYSTEM
    val fallback get() = if (systemFirst) Path.PHYSICAL else Path.SYSTEM
    fun route(path: Path) = if (path == Path.SYSTEM) null else requireNotNull(key.identity.physical)
}

internal enum class RouteOutcome { VERIFIED, FAILED }

/**
 * Owned by one logical connection, including its handshake. The dial may wait for an initial
 * snapshot, so using the generation read by the caller before suspending can mislabel failures.
 */
class RouteAttempt(internal val hint: RouteHint? = null) {
    var generation: Long? = null
        private set
    private var report: ((RouteOutcome) -> Unit)? = null

    internal fun selected(identity: RouteIdentity) {
        generation = identity.generation
        report = null
    }

    internal fun connected(routes: TcpRoutes, plan: RoutePlan, path: Path) {
        report = { outcome -> routes.record(plan, path, outcome) }
    }

    internal suspend fun <T> verify(block: suspend () -> T): T {
        try {
            val result = block()
            report?.invoke(RouteOutcome.VERIFIED)
            return result
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            report?.invoke(RouteOutcome.FAILED)
            throw err
        } finally {
            report = null
        }
    }
}

class TcpRoutes(
    private val selector: SocketRouteSelector = SocketRouteSelector.System,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private data class Preference(val path: Path, val verifiedAt: Long)

    private val preferences = object : LinkedHashMap<RouteKey, Preference>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<RouteKey, Preference>) =
            size > MAX_RECENT_ROUTES
    }

    internal suspend fun awaitReady(host: String, mode: ConnectionMode, deadlineNanos: Long): Boolean {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0L) return false
        val wait = selector.readiness(host, mode) ?: return true
        return withTimeoutOrNull(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)) {
            wait()
            true
        } == true
    }

    internal fun select(endpoint: DeviceEndpoint, mode: ConnectionMode) = selector.select(endpoint.host, mode)

    internal fun plan(
        endpoint: DeviceEndpoint,
        mode: ConnectionMode,
        identity: RouteIdentity = select(endpoint, mode),
        hint: RouteHint? = null,
    ): RoutePlan? {
        if (identity.physical == null) return null
        val key = RouteKey(endpoint, mode, identity)
        val cached = synchronized(preferences) {
            preferences[key]?.takeIf { nowNanos() - it.verifiedAt < PREFERENCE_TTL_NANOS }
        }
        val first = hint?.takeIf { it.key == key }?.path ?: cached?.path ?: Path.PHYSICAL
        return RoutePlan(key, first, cached?.path == first)
    }

    internal fun current(plan: RoutePlan): Boolean =
        select(plan.key.endpoint, plan.key.mode) == plan.key.identity

    internal fun record(plan: RoutePlan, path: Path, outcome: RouteOutcome) {
        if (!current(plan)) return
        synchronized(preferences) {
            val previous = preferences[plan.key]
            when (outcome) {
                RouteOutcome.FAILED -> if (previous?.path == path) preferences.remove(plan.key)
                RouteOutcome.VERIFIED -> {
                    // Repeated system successes must not suppress a recovered physical path forever.
                    if (previous?.path != path || nowNanos() - previous.verifiedAt >= PREFERENCE_TTL_NANOS) {
                        preferences[plan.key] = Preference(path, nowNanos())
                    }
                }
            }
        }
    }

    private companion object {
        const val MAX_RECENT_ROUTES = 128
        val PREFERENCE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30)
    }
}
