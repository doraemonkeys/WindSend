package com.doraemon.windsend.protocol.device

import kotlinx.serialization.Serializable

/**
 * Validated host + port network target used for directed pairing, direct TLS RPCs, and LAN scans.
 */
@Serializable
data class DeviceEndpoint(
    val host: String,
    val port: Int = DEFAULT_PORT,
) {
    init {
        require(host.isNotBlank()) { "Endpoint host must not be blank" }
        require(host.none { it.isWhitespace() }) { "Endpoint host must not contain whitespace" }
        require(port in MIN_PORT..MAX_PORT) { "Endpoint port must be in $MIN_PORT..$MAX_PORT, got $port" }
    }

    val authority: String
        get() = if (host.contains(':') && !host.startsWith('[')) "[$host]:$port" else "$host:$port"

    companion object {
        const val DEFAULT_PORT: Int = 6779
        const val MIN_PORT: Int = 1
        const val MAX_PORT: Int = 65_535

        fun create(rawHost: String, port: Int = DEFAULT_PORT): DeviceEndpoint {
            var normalized = rawHost.trim()
            if (normalized.startsWith('[') && normalized.endsWith(']') && normalized.length >= 2) {
                normalized = normalized.substring(1, normalized.length - 1).trim()
            }
            return DeviceEndpoint(host = normalized, port = port)
        }

        fun parseOrNull(rawHost: String, port: Int = DEFAULT_PORT): DeviceEndpoint? {
            return runCatching { create(rawHost, port) }.getOrNull()
        }

        /**
         * Parses `host:port` or `[ipv6]:port` authority strings used by relay server configuration.
         */
        fun parseAuthorityOrNull(authority: String, defaultPort: Int? = null): DeviceEndpoint? {
            val trimmed = authority.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith('[')) {
                val closeIdx = trimmed.indexOf(']')
                if (closeIdx <= 1) return null
                val host = trimmed.substring(1, closeIdx).trim()
                val remainder = trimmed.substring(closeIdx + 1)
                val port = when {
                    remainder.isEmpty() -> defaultPort ?: return null
                    remainder.startsWith(':') -> remainder.substring(1).toIntOrNull() ?: return null
                    else -> return null
                }
                return parseOrNull(host, port)
            }
            val firstColon = trimmed.indexOf(':')
            val lastColon = trimmed.lastIndexOf(':')
            return when {
                firstColon < 0 -> {
                    val port = defaultPort ?: return null
                    parseOrNull(trimmed, port)
                }

                firstColon == lastColon -> {
                    val host = trimmed.substring(0, lastColon).trim()
                    val port = trimmed.substring(lastColon + 1).trim().toIntOrNull() ?: return null
                    parseOrNull(host, port)
                }

                else -> {
                    // Bare IPv6 address without brackets; only valid if caller provided a defaultPort.
                    val port = defaultPort ?: return null
                    parseOrNull(trimmed, port)
                }
            }
        }
    }
}

/** The generation belongs to the connection that completed the authenticated ping. */
data class VerifiedLanEndpoint(
    val endpoint: DeviceEndpoint,
    val networkGeneration: Long,
) {
    fun isCurrent(network: NetworkSnapshot): Boolean =
        network.hasLanTransport && network.generation == networkGeneration
}
