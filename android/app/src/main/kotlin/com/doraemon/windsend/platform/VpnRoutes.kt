package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.discovery.JvmLocalNetworkProvider
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.SocketRoute
import java.net.InetAddress

enum class VpnRouting {
    SYSTEM,
    LAN_ONLY,
    RELAY_ONLY,
    LAN_AND_RELAY;

    internal fun allows(mode: ConnectionMode): Boolean = when (this) {
        SYSTEM -> false
        LAN_ONLY -> mode == ConnectionMode.DIRECT
        RELAY_ONLY -> mode == ConnectionMode.RELAY
        LAN_AND_RELAY -> true
    }

    companion object {
        fun fromPersisted(value: String?): VpnRouting = entries.firstOrNull { it.name == value } ?: SYSTEM
    }
}

internal enum class LinkType { LAN, CELLULAR }

internal enum class VpnTransportHint(val relayLink: LinkType?) {
    NO_VPN(null),
    LAN(LinkType.LAN),
    CELLULAR(LinkType.CELLULAR),
    MIXED(null),
    UNKNOWN(null);

    companion object {
        fun classify(vpn: Boolean, lan: Boolean, cellular: Boolean) = when {
            !vpn -> NO_VPN
            lan && cellular -> MIXED
            lan -> LAN
            cellular -> CELLULAR
            else -> UNKNOWN
        }
    }
}

internal data class DefaultNetwork(
    val handle: Long? = null,
    val hasLanTransport: Boolean = true,
    val underlay: VpnTransportHint = VpnTransportHint.NO_VPN,
)

internal fun interface LocalSubnet {
    fun matches(address: InetAddress): Boolean
}

internal data class PhysicalLink(
    val route: SocketRoute,
    val type: LinkType,
    val validatedInternet: Boolean,
    val subnets: Set<LocalSubnet> = emptySet(),
)

/** Network callbacks are unordered across links. An ambiguous match must never pick an arbitrary NIC. */
internal data class VpnRoutes(
    val active: DefaultNetwork = DefaultNetwork(),
    val policy: VpnRouting = VpnRouting.SYSTEM,
    val links: Map<Long, PhysicalLink> = emptyMap(),
) {
    val vpnActive: Boolean get() = active.underlay != VpnTransportHint.NO_VPN

    // Include the LAN identity behind a stable VPN even under system routing. Ignore validation
    // churn and standby cellular changes: neither alters direct LAN reachability.
    val lanPaths = if (vpnActive) {
        links.filterValues { it.type == LinkType.LAN && it.subnets.isNotEmpty() }.mapValues { it.value.subnets }
    } else {
        emptyMap()
    }

    val relayRoute = if (policy.allows(ConnectionMode.RELAY)) {
        active.underlay.relayLink?.let { type ->
            links.values.singleOrNull { it.type == type && it.validatedInternet }?.route
        }
    } else {
        null
    }

    fun preferredRoute(host: String, mode: ConnectionMode): SocketRoute? {
        if (!vpnActive || !policy.allows(mode)) return null
        if (JvmLocalNetworkProvider.isPrivateIpv4(host)) {
            // An RFC 1918 address alone may refer to a remote peer on the VPN.
            val address = InetAddress.getByName(host)
            val lan = lanPaths.entries.singleOrNull { (_, subnets) -> subnets.any { it.matches(address) } }
            return lan?.let { links[it.key]?.route }
        }
        if (mode != ConnectionMode.RELAY || LanAddressClassifier.isPrivateLanHost(host)) return null
        return relayRoute
    }
}
