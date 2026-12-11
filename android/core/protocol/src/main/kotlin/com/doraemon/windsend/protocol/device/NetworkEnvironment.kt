package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.protocol.discovery.JvmLocalNetworkProvider

/**
 * Lightweight immutable view of the device's current network transport state.
 *
 * [generation] increments monotonically on every network transition (e.g. cellular -> Wi-Fi or
 * switching Wi-Fi networks) so cached reachability states invalidate immediately without probing
 * sockets on cold start.
 */
data class NetworkSnapshot(
    val generation: Long = 0L,
    val hasLanTransport: Boolean = true,
)

fun interface NetworkEnvironmentProvider {
    fun snapshot(): NetworkSnapshot

    companion object {
        val DefaultLan: NetworkEnvironmentProvider = NetworkEnvironmentProvider {
            NetworkSnapshot(generation = 0L, hasLanTransport = true)
        }
    }
}

/**
 * Classifies whether a target host is reachable only on a private LAN (RFC 1918, link-local,
 * loopback, `.local` mDNS, or IPv6 ULA/link-local) versus a public IP/DNS host.
 *
 * Used by [com.doraemon.windsend.protocol.client.TransportRouter] to skip guaranteed-to-fail 2s
 * LAN TCP timeouts when the phone is on cellular-only (`!hasLanTransport`) and relay is enabled.
 */
object LanAddressClassifier {
    fun isPrivateLanHost(rawHost: String): Boolean {
        var host = rawHost.trim().lowercase()
        if (host.isEmpty()) return false
        if (host.startsWith('[') && host.endsWith(']') && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        if (host == "localhost" || host.endsWith(".local")) return true
        if (JvmLocalNetworkProvider.isPrivateIpv4(host)) return true

        val octets = host.split('.')
        if (octets.size == 4) {
            val b0 = octets[0].toIntOrNull()
            val b1 = octets[1].toIntOrNull()
            val b2 = octets[2].toIntOrNull()
            val b3 = octets[3].toIntOrNull()
            if (b0 != null && b1 != null && b2 != null && b3 != null &&
                b0 in 0..255 && b1 in 0..255 && b2 in 0..255 && b3 in 0..255
            ) {
                // Loopback (127.0.0.0/8) or IPv4 link-local (169.254.0.0/16)
                return b0 == 127 || (b0 == 169 && b1 == 254)
            }
        }

        // IPv6 loopback (::1), link-local (fe80::/10), or unique local address (fc00::/7)
        if (host.contains(':')) {
            val withoutZone = host.substringBefore('%')
            if (withoutZone == "::1") return true
            val firstGroup = withoutZone.substringBefore(':').toIntOrNull(16) ?: return false
            val isLinkLocal = (firstGroup and 0xFFC0) == 0xFE80
            val isUniqueLocal = (firstGroup and 0xFE00) == 0xFC00
            return isLinkLocal || isUniqueLocal
        }
        return false
    }
}
