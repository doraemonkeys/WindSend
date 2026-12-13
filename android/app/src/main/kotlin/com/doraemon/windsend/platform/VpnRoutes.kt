package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.discovery.JvmLocalNetworkProvider
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import java.net.InetAddress

internal interface PhysicalRoute : SocketRoute {
    val cellular: Boolean
    val validatedInternet: Boolean
    fun isOnLink(address: InetAddress): Boolean
}

internal data class VpnRoutes(
    val vpnActive: Boolean,
    val preferBypass: Boolean,
    val vpnOnCellular: Boolean,
    val networks: List<PhysicalRoute>,
) : SocketRouteSelector {
    override fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute? {
        if (!vpnActive || !preferBypass) return null

        // A private address can belong to a remote VPN peer. A physical default route is
        // insufficient evidence that the peer lives on this LAN.
        if (JvmLocalNetworkProvider.isPrivateIpv4(host)) {
            val address = InetAddress.getByName(host)
            return networks.firstOrNull { !it.cellular && it.isOnLink(address) }
        }
        if (mode != ConnectionMode.RELAY || LanAddressClassifier.isPrivateLanHost(host)) return null

        // Android may keep cellular connected behind Wi-Fi. Do not accidentally move a large
        // transfer onto that standby connection, or use a captive portal for relay DNS.
        return networks.firstOrNull { it.validatedInternet && it.cellular == vpnOnCellular }
    }
}
