package com.doraemon.windsend.platform

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.discovery.JvmLocalNetworkProvider
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Publish immutable routing decisions on callbacks, keeping every snapshot and /24 probe read-only. */
internal class NetworkRouting(
    private val diagnostics: DiagnosticRecorder,
) : NetworkEnvironmentProvider, SocketRouteSelector {
    private val initialSnapshot = CompletableDeferred<Unit>()
    private val initialLinkWaits = LinkType.entries.associateWith { CompletableDeferred<Unit>() }

    @Volatile
    private var current = Published(VpnRoutes(), NetworkSnapshot(), 0L)

    override fun snapshot(): NetworkSnapshot = current.snapshot

    suspend fun awaitInitialSnapshot() = initialSnapshot.await()

    override fun readiness(host: String, mode: ConnectionMode): (suspend () -> Unit)? {
        val routes = current.routes
        if (!routes.policy.allows(mode) || (initialSnapshot.isCompleted && !routes.vpnActive)) return null
        val local = JvmLocalNetworkProvider.isPrivateIpv4(host)
        if (!local && (mode != ConnectionMode.RELAY || LanAddressClassifier.isPrivateLanHost(host))) return null
        if (initialSnapshot.isCompleted) {
            val type = if (local) LinkType.LAN else routes.active.underlay.relayLink ?: return null
            if (initialLinkWaits.getValue(type).isCompleted) return null
        }
        return { waitForInitialLink(local, mode) }
    }

    private suspend fun waitForInitialLink(local: Boolean, mode: ConnectionMode) {
        var waitingFor: LinkType? = null
        val completed = withTimeoutOrNull(INITIAL_LINK_WAIT_MS) {
            initialSnapshot.await()
            val routes = current.routes
            if (!routes.vpnActive || !routes.policy.allows(mode)) return@withTimeoutOrNull
            val type = if (local) LinkType.LAN else routes.active.underlay.relayLink ?: return@withTimeoutOrNull
            waitingFor = type
            initialLinkWaits.getValue(type).await()
        }
        // A caller's shorter deadline must not exhaust the cold-start allowance for other dials.
        val type = waitingFor ?: return
        if (completed == null && initialLinkWaits.getValue(type).complete(Unit)) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CONNECTION,
                event = "network.initial_link_timeout",
                fields = mapOf("networkGeneration" to snapshot().generation.toString(), "type" to type.name),
            )
        }
    }

    override fun select(host: String, mode: ConnectionMode): RouteIdentity {
        val state = current
        val route = state.routes.preferredRoute(host, mode)
        val routeRevision = if (mode == ConnectionMode.RELAY) state.relayRouteRevision else state.snapshot.generation
        return RouteIdentity(route, networkGeneration = state.snapshot.generation, routeRevision = routeRevision)
    }

    @Synchronized
    fun updateDefault(active: DefaultNetwork) {
        publish(current.routes.copy(active = active))
        // A share can start immediately, even when registration of either callback stalls.
        initialSnapshot.complete(Unit)
    }

    @Synchronized
    fun lostDefault(handle: Long) {
        if (current.routes.active.handle == handle) updateDefault(DefaultNetwork())
    }

    @Synchronized
    fun updatePolicy(policy: VpnRouting) {
        val routes = current.routes.copy(policy = policy)
        if (initialSnapshot.isCompleted) publish(routes) else current = current.copy(routes = routes)
    }

    @Synchronized
    fun updateLink(handle: Long, link: PhysicalLink?) {
        val links = current.routes.links
        if (links[handle] == link) return
        val updated = if (link == null) links - handle else links + (handle to link)
        publish(current.routes.copy(links = updated))
        if (link != null) initialLinkWaits.getValue(link.type).complete(Unit)
    }

    fun physicalMonitoringUnavailable() {
        initialLinkWaits.values.forEach { it.complete(Unit) }
    }

    private fun publish(routes: VpnRoutes) {
        val previous = current
        val old = previous.routes
        val initial = !initialSnapshot.isCompleted
        if (!initial && old == routes) return
        val directPolicyChanged = old.policy.allows(ConnectionMode.DIRECT) != routes.policy.allows(ConnectionMode.DIRECT)
        // A default VPN already reporting LAN can announce that same link after the first
        // system dial starts. This fills in its identity without moving the user to another LAN.
        val initialLan = !initialLinkWaits.getValue(LinkType.LAN).isCompleted &&
            old.lanPaths.isEmpty() && !routes.policy.allows(ConnectionMode.DIRECT) &&
            (routes.active.underlay == VpnTransportHint.LAN || routes.active.underlay == VpnTransportHint.MIXED)
        val networkChanged = old.active != routes.active || (!initialLan && old.lanPaths != routes.lanPaths) ||
            (routes.vpnActive && directPolicyChanged)
        // A relay-only change must leave direct reachability, LAN scan sharing and prewarm cooldown intact.
        val relayChanged = networkChanged || old.relayRoute != routes.relayRoute ||
            (routes.vpnActive && old.policy != routes.policy)
        val generation = previous.snapshot.generation + if (!initial && networkChanged) 1 else 0
        val relayRouteRevision = previous.relayRouteRevision + if (relayChanged) 1 else 0
        current = Published(routes, NetworkSnapshot(generation, routes.active.hasLanTransport), relayRouteRevision)
        if (!initial && !relayChanged && old.policy == routes.policy) return
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CONNECTION,
            event = if (initial) "network.initial" else "network.changed",
            fields = mapOf(
                "networkGeneration" to generation.toString(),
                "relayRouteRevision" to relayRouteRevision.toString(),
                "hasLanTransport" to routes.active.hasLanTransport.toString(),
                "vpnTransportHint" to routes.active.underlay.name,
                "policy" to routes.policy.name,
                "lanPaths" to routes.lanPaths.size.toString(),
                "relayNetwork" to (routes.relayRoute?.name ?: "system"),
            ),
        )
    }

    private data class Published(val routes: VpnRoutes, val snapshot: NetworkSnapshot, val relayRouteRevision: Long)

    private companion object {
        const val INITIAL_LINK_WAIT_MS = 250L
    }
}
