package com.doraemon.windsend.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.RouteInfo
import android.os.Build
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Track the default network separately from physical links. A VPN can keep its identity while
 * the underlying Wi-Fi changes, invalidating both reachability caches and LAN socket bindings.
 */
class AndroidNetworkMonitor(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
    private val preferVpnBypass: () -> Boolean,
) : NetworkEnvironmentProvider, SocketRouteSelector {
    private val started = AtomicBoolean()
    private val initialSnapshotReady = CompletableDeferred<Unit>()
    private val initialLinkReady = CompletableDeferred<Unit>()
    private val links = linkedMapOf<Network, AndroidRoute>()
    private var active = ActiveNetwork()
    private var published: State? = null
    private var generation = 0L

    suspend fun awaitInitialSnapshot() {
        initialSnapshotReady.await()
        if (initialLinkReady.isCompleted) return
        val routes = current().routes
        if (!routes.vpnActive || !routes.preferBypass) return
        // A cold share can race the first link-properties callback. A VPN may also hide
        // physical networks entirely, so wait at most once per process, never per dial.
        if (withTimeoutOrNull(INITIAL_LINK_WAIT_MS) { initialLinkReady.await() } == null &&
            initialLinkReady.complete(Unit)
        ) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CONNECTION,
                event = "network.initial_link_timeout",
                fields = mapOf("generation" to snapshot().generation.toString()),
            )
        }
    }

    fun registerAsync() {
        if (!started.compareAndSet(false, true)) return
        try {
            val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
            // Seed cold shares off-main so they need not wait for asynchronous callbacks.
            val network = runCatching { manager.activeNetwork }.getOrNull()
            val caps = network?.let { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() }
            updateDefault(network, caps)
            register("physical") {
                val request = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                manager.registerNetworkCallback(request, physicalCallback())
            }
            if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true) initialLinkReady.complete(Unit)
            register("default") {
                manager.registerDefaultNetworkCallback(defaultCallback())
            }
        } finally {
            initialSnapshotReady.complete(Unit)
        }
    }

    private fun register(kind: String, registerCallback: () -> Unit) {
        runCatching(registerCallback).onFailure { err ->
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CONNECTION,
                event = "network_monitor.register_failed",
                fields = mapOf("kind" to kind, "error" to (err.message ?: err.javaClass.simpleName)),
            )
        }
    }

    private fun defaultCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateDefault(network, networkCapabilities)
        }

        override fun onLost(network: Network) = synchronized(this@AndroidNetworkMonitor) {
            if (network == active.network) updateDefault(null, null)
        }
    }

    private fun physicalCallback() = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateLink(network) { previous ->
                val caps = networkCapabilities
                val lan = caps.hasLanTransport()
                val cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || (!lan && !cellular)) {
                    return@updateLink null
                }
                AndroidRoute(
                    network = network,
                    cellular = cellular && !lan,
                    validatedInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    localRoutes = previous?.localRoutes.orEmpty(),
                )
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            // API 26+ delivers capabilities before link properties. Do not re-query Binder
            // inside callbacks or once per probe during a /24 scan.
            updateLink(network) { previous ->
                previous?.copy(localRoutes = linkProperties.routes.filter {
                    !it.isDefaultRoute && it.gateway?.isAnyLocalAddress != false
                })
            }
            synchronized(this@AndroidNetworkMonitor) {
                if (links[network]?.cellular == active.vpnOnCellular) initialLinkReady.complete(Unit)
            }
        }

        override fun onLost(network: Network) = updateLink(network) { null }
    }

    @Synchronized
    private fun updateLink(network: Network, change: (AndroidRoute?) -> AndroidRoute?) {
        val next = change(links[network])
        if (next == null) links.remove(network) else links[network] = next
        publish()
    }

    @Synchronized
    private fun updateDefault(network: Network?, caps: NetworkCapabilities?) {
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val lan = caps?.hasLanTransport() == true
        active = ActiveNetwork(
            network = network,
            // A VPN may itself route a private LAN, including on cellular.
            hasLanTransport = caps == null || lan || vpn,
            vpn = vpn,
            vpnOnCellular = vpn && !lan && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        )
        publish()
    }

    @Synchronized
    private fun current(): State {
        val previous = published
        if (previous == null || previous.routes.preferBypass != preferVpnBypass()) return publish()
        return previous
    }

    private fun publish(): State {
        val preferBypass = preferVpnBypass()
        val routes = VpnRoutes(
            vpnActive = active.vpn,
            preferBypass = preferBypass,
            vpnOnCellular = active.vpnOnCellular,
            networks = if (active.vpn && preferBypass) links.values.toList() else emptyList(),
        )
        val previous = published
        if (previous?.active == active && previous.routes == routes) return previous
        if (previous != null) generation++
        val state = State(active, routes, NetworkSnapshot(generation, active.hasLanTransport))
        published = state
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CONNECTION,
            event = if (previous == null) "network.initial" else "network.changed",
            fields = mapOf(
                "generation" to generation.toString(),
                "hasLanTransport" to active.hasLanTransport.toString(),
                "vpn" to active.vpn.toString(),
                "preferVpnBypass" to preferBypass.toString(),
                "vpnOnCellular" to active.vpnOnCellular.toString(),
                "physicalRoutes" to routes.networks.joinToString { it.name },
                "validatedRoutes" to routes.networks.filter { it.validatedInternet }.joinToString { it.name },
            ),
        )
        return state
    }

    override fun snapshot(): NetworkSnapshot = current().snapshot

    override fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute? =
        current().routes.preferredRoute(host, mode)

    private data class State(val active: ActiveNetwork, val routes: VpnRoutes, val snapshot: NetworkSnapshot)

    private data class ActiveNetwork(
        val network: Network? = null,
        val hasLanTransport: Boolean = true,
        val vpn: Boolean = false,
        val vpnOnCellular: Boolean = false,
    )

    private data class AndroidRoute(
        val network: Network,
        override val cellular: Boolean,
        override val validatedInternet: Boolean,
        val localRoutes: List<RouteInfo>,
    ) : PhysicalRoute {
        override val name: String get() = if (cellular) "cellular" else "lan"
        override fun isOnLink(address: InetAddress): Boolean = localRoutes.any { it.matches(address) }
        override fun bind(socket: Socket) = network.bindSocket(socket)
        override fun resolve(host: String): InetAddress = network.getByName(host)
    }

    private companion object {
        // Shorter than one LAN probe, leaving the normal connection deadline untouched.
        const val INITIAL_LINK_WAIT_MS = 250L
    }

    private fun NetworkCapabilities.hasLanTransport(): Boolean =
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasTransport(NetworkCapabilities.TRANSPORT_USB))
}
