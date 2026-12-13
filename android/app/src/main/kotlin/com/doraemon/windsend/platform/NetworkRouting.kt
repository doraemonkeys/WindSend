package com.doraemon.windsend.platform

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.discovery.JvmLocalNetworkProvider
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Publish immutable routing decisions on callbacks, keeping every snapshot and /24 probe read-only. */
internal class NetworkRouting(
    private val diagnostics: DiagnosticRecorder,
) : NetworkEnvironmentProvider, SocketRouteSelector {
    private val initialSnapshot = CompletableDeferred<Unit>()
    private val initialLinks = LinkType.entries.associateWith { CompletableDeferred<Unit>() }

    @Volatile
    private var current = Published(VpnRoutes(), NetworkSnapshot(), 0L)

    override fun snapshot(): NetworkSnapshot = current.snapshot

    suspend fun awaitInitialSnapshot() = initialSnapshot.await()

    override suspend fun awaitReady(host: String, mode: ConnectionMode) {
        if (!current.routes.policy.allows(mode)) return
        val local = JvmLocalNetworkProvider.isPrivateIpv4(host)
        if (!local && (mode != ConnectionMode.RELAY || LanAddressClassifier.isPrivateLanHost(host))) return
        if (!initialSnapshot.isCompleted &&
            withTimeoutOrNull(INITIAL_LINK_WAIT_MS) { initialSnapshot.await() } == null
        ) return
        val routes = current.routes
        if (!routes.vpnActive || !routes.policy.allows(mode)) return
        val type = if (local) LinkType.LAN else routes.active.underlay.relayLink ?: return
        val ready = initialLinks.getValue(type)
        if (ready.isCompleted || routes.preferredRoute(host, mode) != null) return
        // Some VPNs hide physical links. Spend the cold-start allowance only once per link type.
        if (withTimeoutOrNull(INITIAL_LINK_WAIT_MS) { ready.await() } == null && ready.complete(Unit)) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CONNECTION,
                event = "network.initial_link_timeout",
                fields = mapOf("generation" to snapshot().generation.toString(), "type" to type.name),
            )
        }
    }

    override fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute? {
        val state = current
        val route = state.routes.preferredRoute(host, mode) ?: return null
        val epoch = if (mode == ConnectionMode.RELAY) state.relayEpoch else state.snapshot.generation
        return ScopedRoute(route, epoch)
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
        if (link != null) initialLinks.getValue(link.type).complete(Unit)
    }

    fun physicalMonitoringUnavailable() {
        initialLinks.values.forEach { it.complete(Unit) }
    }

    private fun publish(routes: VpnRoutes) {
        val previous = current
        val old = previous.routes
        val initial = !initialSnapshot.isCompleted
        if (!initial && old == routes) return
        val directPolicyChanged = old.policy.allows(ConnectionMode.DIRECT) != routes.policy.allows(ConnectionMode.DIRECT)
        val changed = old.active != routes.active || old.lanPaths != routes.lanPaths ||
            (routes.vpnActive && directPolicyChanged)
        val relayChanged = changed || old.relayRoute != routes.relayRoute ||
            (routes.vpnActive && old.policy != routes.policy)
        val generation = previous.snapshot.generation + if (!initial && changed) 1 else 0
        val relayEpoch = previous.relayEpoch + if (relayChanged) 1 else 0
        current = Published(routes, NetworkSnapshot(generation, routes.active.hasLanTransport), relayEpoch)
        if (!initial && !relayChanged && old.policy == routes.policy) return
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CONNECTION,
            event = if (initial) "network.initial" else "network.changed",
            fields = mapOf(
                "generation" to generation.toString(),
                "relayEpoch" to relayEpoch.toString(),
                "hasLanTransport" to routes.active.hasLanTransport.toString(),
                "vpnUnderlay" to routes.active.underlay.name,
                "policy" to routes.policy.name,
                "lanPaths" to routes.lanPaths.size.toString(),
                "relayNetwork" to (routes.relayRoute?.name ?: "system"),
            ),
        )
    }

    private data class Published(val routes: VpnRoutes, val snapshot: NetworkSnapshot, val relayEpoch: Long)
    private data class ScopedRoute(val delegate: SocketRoute, val epoch: Long) : SocketRoute by delegate

    private companion object {
        const val INITIAL_LINK_WAIT_MS = 250L
    }
}
