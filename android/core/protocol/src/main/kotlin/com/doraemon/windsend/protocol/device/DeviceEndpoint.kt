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
            if (normalized.startsWith('[') && normalized.endsWith(']') && normalized.length > 2) {
                normalized = normalized.substring(1, normalized.length - 1).trim()
            }
            return DeviceEndpoint(host = normalized, port = port)
        }

        fun parseOrNull(rawHost: String, port: Int = DEFAULT_PORT): DeviceEndpoint? {
            return runCatching { create(rawHost, port) }.getOrNull()
        }
    }
}
