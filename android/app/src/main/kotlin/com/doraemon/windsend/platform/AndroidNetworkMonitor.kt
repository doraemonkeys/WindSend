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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/** Android owns the callbacks for the process lifetime. All Binder registration happens off-main. */
internal class AndroidNetworkMonitor(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
    private val routing: NetworkRouting,
    private val scope: CoroutineScope,
) {
    private val observingLinks = AtomicBoolean()

    fun register() {
        val manager = runCatching { context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
        val network = runCatching { manager?.activeNetwork }.getOrNull()
        val caps = network?.let { runCatching { manager?.getNetworkCapabilities(it) }.getOrNull() }
        reportDefault(manager, network, caps)
        if (manager == null) return
        register("default") {
            manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    reportDefault(manager, network, networkCapabilities)
                }

                override fun onLost(network: Network) = routing.lostDefault(network.networkHandle)
            })
        }
    }

    private fun reportDefault(manager: ConnectivityManager?, network: Network?, caps: NetworkCapabilities?) {
        val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val lan = caps?.hasLanTransport() == true
        val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        routing.updateDefault(
            DefaultNetwork(
                handle = network?.networkHandle,
                // A VPN can route private peers even when its only transport is cellular.
                hasLanTransport = caps == null || lan || vpn,
                underlay = VpnTransportHint.classify(vpn, lan, cellular),
            ),
        )
        // Physical changes behind a stable VPN matter to the direct reachability cache even if
        // the user follows system routing. Processes that never see a VPN need no second callback.
        if (vpn && manager != null && observingLinks.compareAndSet(false, true)) {
            scope.launch {
                val registered = register("physical") {
                    val request = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build()
                    manager.registerNetworkCallback(request, PhysicalCallback(routing))
                }
                if (!registered) routing.physicalMonitoringUnavailable()
            }
        }
    }

    private fun register(kind: String, block: () -> Unit): Boolean = runCatching(block).onFailure { err ->
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.CONNECTION,
            event = "network_monitor.register_failed",
            fields = mapOf("kind" to kind, "error" to (err.message ?: err.javaClass.simpleName)),
        )
    }.isSuccess

    private class PhysicalCallback(private val routing: NetworkRouting) : ConnectivityManager.NetworkCallback() {
        // The callback thread delivers capabilities before properties on API 26+. Publishing the
        // pair together avoids a spurious generation and a cold probe with an empty route table.
        private val capabilities = mutableMapOf<Network, NetworkCapabilities>()
        private val subnets = mutableMapOf<Network, Set<LocalSubnet>>()

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            capabilities[network] = networkCapabilities
            publish(network)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            subnets[network] = linkProperties.routes.filter {
                it.destination.address is Inet4Address && it.destination.prefixLength > 0 &&
                    it.gateway?.isAnyLocalAddress != false &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || it.type == RouteInfo.RTN_UNICAST)
            }.mapTo(mutableSetOf(), ::AndroidSubnet)
            publish(network)
        }

        override fun onLost(network: Network) {
            capabilities.remove(network)
            subnets.remove(network)
            routing.updateLink(network.networkHandle, null)
        }

        private fun publish(network: Network) {
            val caps = capabilities[network] ?: return
            val local = subnets[network] ?: return
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> null
                caps.hasLanTransport() -> LinkType.LAN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkType.CELLULAR
                else -> null
            }
            routing.updateLink(
                network.networkHandle,
                type?.let {
                    PhysicalLink(
                        route = AndroidSocketRoute(network, it),
                        type = it,
                        validatedInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                        subnets = local,
                    )
                },
            )
        }
    }

    private data class AndroidSubnet(val info: RouteInfo) : LocalSubnet {
        override fun matches(address: InetAddress): Boolean = info.matches(address)
    }
}

private fun NetworkCapabilities.hasLanTransport(): Boolean =
    hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
        hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasTransport(NetworkCapabilities.TRANSPORT_USB))
