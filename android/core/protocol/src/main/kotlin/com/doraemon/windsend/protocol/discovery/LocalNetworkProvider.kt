package com.doraemon.windsend.protocol.discovery

import java.net.Inet4Address
import java.net.NetworkInterface

interface LocalNetworkProvider {
    /**
     * Returns one representative RFC1918 IPv4 address per physical LAN `/24` subnet currently
     * attached to this device.
     */
    fun localPrivateIpv4Addresses(): List<String>
}

/**
 * Pure-JVM / Android local LAN interface enumerator.
 *
 * Uses address semantics (RFC1918 private IPv4) plus a virtual/VPN/cellular interface denylist
 * rather than adapter name allowlists, which break across localized OS interface names.
 */
object JvmLocalNetworkProvider : LocalNetworkProvider {
    private val NON_LAN_INTERFACE_MARKERS = listOf(
        "virtual",
        "vethernet",
        "vmware",
        "vbox",
        "hyper-v",
        "docker",
        "wsl",
        "loopback",
        "tun",
        "tap",
        "utun",
        "wg",
        "tailscale",
        "zerotier",
        "rmnet",
        "ccmni",
        "pdp",
        "dummy",
        "r_submix",
    )

    override fun localPrivateIpv4Addresses(): List<String> {
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull()
            ?: return emptyList()
        val bySubnetPrefix = LinkedHashMap<String, String>()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isEligible = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isEligible) continue
            if (isVirtualOrNonLanInterface(iface.name) || isVirtualOrNonLanInterface(iface.displayName)) {
                continue
            }
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr !is Inet4Address || addr.isLoopbackAddress || addr.isLinkLocalAddress) {
                    continue
                }
                val ip = addr.hostAddress ?: continue
                if (!isPrivateIpv4(ip)) continue
                val prefix = ipv4Prefix(ip) ?: continue
                bySubnetPrefix.putIfAbsent(prefix, ip)
            }
        }
        return bySubnetPrefix.values.toList()
    }

    fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in 0..3) {
            val parsed = parts[i].toIntOrNull() ?: return false
            if (parsed !in 0..255) return false
            octets[i] = parsed
        }
        return octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)
    }

    fun isVirtualOrNonLanInterface(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase()
        if (lower == "lo" || lower.startsWith("lo0")) return true
        return NON_LAN_INTERFACE_MARKERS.any { marker -> lower.contains(marker) }
    }

    internal fun ipv4Prefix(ip: String): String? {
        val lastDot = ip.lastIndexOf('.')
        if (lastDot <= 0) return null
        return ip.substring(0, lastDot)
    }
}
