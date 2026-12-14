package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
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
    val networkGeneration: Long = 0L,
    val routeRevision: Long = networkGeneration,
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

class TcpRoutes(
    private val selector: SocketRouteSelector = SocketRouteSelector.System,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private sealed interface Preference {
        val path: Path
        fun validAt(now: Long): Boolean

        // Freshness slides with each verified physical dial so continuous traffic keeps its lead.
        data class VerifiedPhysical(val lastVerifiedAt: Long) : Preference {
            override val path get() = Path.PHYSICAL
            override fun validAt(now: Long) = now - lastVerifiedAt < PHYSICAL_FRESHNESS_NANOS
        }

        // Fixed retry window so repeated system successes do not suppress a recovered physical path forever.
        data class SystemFallback(val startedAt: Long) : Preference {
            override val path get() = Path.SYSTEM
            override fun validAt(now: Long) = now - startedAt < SYSTEM_FALLBACK_COOLDOWN_NANOS
        }
    }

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
            preferences[key]?.takeIf { it.validAt(nowNanos()) }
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
            val now = nowNanos()
            when (path) {
                Path.PHYSICAL -> preferences[plan.key] = Preference.VerifiedPhysical(lastVerifiedAt = now)
                Path.SYSTEM -> if (previous !is Preference.SystemFallback || !previous.validAt(now)) {
                    preferences[plan.key] = Preference.SystemFallback(startedAt = now)
                }
            }
        }
    }

    private companion object {
        const val MAX_RECENT_ROUTES = 128
        val PHYSICAL_FRESHNESS_NANOS = TimeUnit.SECONDS.toNanos(30)
        val SYSTEM_FALLBACK_COOLDOWN_NANOS = TimeUnit.SECONDS.toNanos(30)
    }
}
