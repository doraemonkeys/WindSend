package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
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

internal enum class RouteSource { DISCOVERY_HINT, VERIFIED_CACHE, BYPASS_POLICY }

internal data class RoutePlan(val key: RouteKey, private val hinted: Path?, private val verifiedPath: Path?) {
    // A discovery hint takes precedence but only a matching cached verification earns a longer lead.
    val first = hinted ?: verifiedPath ?: Path.PHYSICAL
    val verified get() = first == verifiedPath
    val firstSource get() = when {
        hinted != null -> RouteSource.DISCOVERY_HINT
        verifiedPath != null -> RouteSource.VERIFIED_CACHE
        else -> RouteSource.BYPASS_POLICY
    }

    val systemFirst get() = first == Path.SYSTEM
    val fallback get() = if (systemFirst) Path.PHYSICAL else Path.SYSTEM
    fun route(path: Path) = if (path == Path.SYSTEM) null else requireNotNull(key.identity.physical)

    // Android bypasses direct traffic only for local IPv4 literals. A verified relay may
    // need network-specific DNS, and a faster TCP listener can still fail its handshake.
    // Reserve at least a quarter of short budgets for a backup under the same deadline.
    fun fallbackDelayMs(remainingMs: Int): Long {
        if (!verified) return minOf(INITIAL_LEAD_MS, remainingMs / 2L)
        val limit = when (key.mode) {
            ConnectionMode.DIRECT -> VERIFIED_LAN_LEAD_MS
            ConnectionMode.RELAY -> VERIFIED_RELAY_LEAD_MS
        }
        return minOf(limit, remainingMs * 3L / 4)
    }

    private companion object {
        const val INITIAL_LEAD_MS = 250L
        const val VERIFIED_LAN_LEAD_MS = 500L
        const val VERIFIED_RELAY_LEAD_MS = 1_000L
    }
}

internal enum class RouteOutcome { VERIFIED, FAILED, INCONCLUSIVE }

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

    internal suspend fun <T> verify(
        onFailure: (Throwable) -> RouteOutcome = { if (it is IOException) RouteOutcome.FAILED else RouteOutcome.INCONCLUSIVE },
        block: suspend () -> T,
    ): T {
        var outcome = RouteOutcome.INCONCLUSIVE
        try {
            val result = block()
            outcome = RouteOutcome.VERIFIED
            return result
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            outcome = onFailure(err)
            throw err
        } finally {
            val publish = report
            report = null
            // Closing a blocked socket on cancellation can surface as a plain IOException before
            // the connector translates it. Neither a late success nor that exception is evidence.
            if (publish != null && currentCoroutineContext().isActive) publish(outcome)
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

    internal suspend fun awaitReady(host: String, mode: ConnectionMode, deadline: ConnectionDeadline): Boolean {
        val remaining = deadline.remainingMillis()
        if (remaining == 0) return false
        val wait = selector.readiness(host, mode) ?: return true
        return withTimeoutOrNull(remaining.toLong()) {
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
        return RoutePlan(key, hint?.takeIf { it.key == key }?.path, cached?.path)
    }

    internal fun current(plan: RoutePlan): Boolean =
        select(plan.key.endpoint, plan.key.mode) == plan.key.identity

    internal fun record(plan: RoutePlan, path: Path, outcome: RouteOutcome) {
        if (outcome == RouteOutcome.INCONCLUSIVE || !current(plan)) return
        synchronized(preferences) {
            val previous = preferences[plan.key]
            if (outcome == RouteOutcome.FAILED) {
                if (previous?.path == path) preferences.remove(plan.key)
                return
            }
            // Repeated system successes must not suppress a recovered physical path forever.
            val now = nowNanos()
            if (previous?.path != path || now - previous.verifiedAt >= PREFERENCE_TTL_NANOS) {
                preferences[plan.key] = Preference(path, now)
            }
        }
    }

    private companion object {
        const val MAX_RECENT_ROUTES = 128
        val PREFERENCE_TTL_NANOS = TimeUnit.SECONDS.toNanos(30)
    }
}
