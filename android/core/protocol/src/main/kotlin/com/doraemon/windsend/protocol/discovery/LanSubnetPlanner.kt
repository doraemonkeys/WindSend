package com.doraemon.windsend.protocol.discovery

data class LanProbePlan(
    val priorityIps: List<String>,
    val remainingIps: List<String>,
) {
    val totalCount: Int get() = priorityIps.size + remainingIps.size
}

/**
 * Pure `/24` LAN probe planner prioritizing likely targets to minimize discovery latency:
 * 1. Optional [preferredIp] (if it belongs to one of the active local subnets)
 * 2. Outward ±[nearbyRadius] neighborhood around each local IP (adjacent DHCP leases hit fastest)
 * 3. Remaining `.1..254` hosts across all active subnets, never probing our own local IP(s)
 */
object LanSubnetPlanner {
    const val DEFAULT_NEARBY_RADIUS: Int = 15
    private const val MIN_HOST_OCTET: Int = 1
    private const val MAX_HOST_OCTET: Int = 254

    fun planProbeSequence(
        localIps: List<String>,
        preferredIp: String? = null,
        nearbyRadius: Int = DEFAULT_NEARBY_RADIUS,
    ): LanProbePlan {
        require(nearbyRadius >= 0) { "nearbyRadius must be non-negative, got $nearbyRadius" }
        val parsedSubnets = parseSubnets(localIps)
        if (parsedSubnets.isEmpty()) {
            return LanProbePlan(emptyList(), emptyList())
        }

        val selfIps = parsedSubnets.mapTo(HashSet()) { it.fullIp }
        val activePrefixes = parsedSubnets.mapTo(HashSet()) { it.prefix }
        val seen = HashSet<String>(selfIps)
        val priority = ArrayList<String>()
        val remaining = ArrayList<String>()

        val normalizedPreferred = preferredIp?.trim()
        if (normalizedPreferred != null) {
            val prefPrefix = JvmLocalNetworkProvider.ipv4Prefix(normalizedPreferred)
            if (prefPrefix != null && prefPrefix in activePrefixes && seen.add(normalizedPreferred)) {
                priority.add(normalizedPreferred)
            }
        }

        for (subnet in parsedSubnets) {
            for (distance in 1..nearbyRadius) {
                val lower = subnet.hostOctet - distance
                if (lower >= MIN_HOST_OCTET) {
                    val candidate = "${subnet.prefix}.$lower"
                    if (seen.add(candidate)) priority.add(candidate)
                }
                val upper = subnet.hostOctet + distance
                if (upper <= MAX_HOST_OCTET) {
                    val candidate = "${subnet.prefix}.$upper"
                    if (seen.add(candidate)) priority.add(candidate)
                }
            }
        }

        for (subnet in parsedSubnets) {
            for (octet in MIN_HOST_OCTET..MAX_HOST_OCTET) {
                val candidate = "${subnet.prefix}.$octet"
                if (seen.add(candidate)) {
                    remaining.add(candidate)
                }
            }
        }

        return LanProbePlan(priorityIps = priority, remainingIps = remaining)
    }

    private fun parseSubnets(localIps: List<String>): List<SubnetHost> {
        val byPrefix = LinkedHashMap<String, SubnetHost>()
        for (raw in localIps) {
            val trimmed = raw.trim()
            val lastDot = trimmed.lastIndexOf('.')
            if (lastDot <= 0 || lastDot >= trimmed.lastIndex) continue
            val prefix = trimmed.substring(0, lastDot)
            val octet = trimmed.substring(lastDot + 1).toIntOrNull() ?: continue
            if (octet !in MIN_HOST_OCTET..MAX_HOST_OCTET) continue
            byPrefix.putIfAbsent(prefix, SubnetHost(fullIp = trimmed, prefix = prefix, hostOctet = octet))
        }
        return byPrefix.values.toList()
    }

    private data class SubnetHost(
        val fullIp: String,
        val prefix: String,
        val hostOctet: Int,
    )
}
