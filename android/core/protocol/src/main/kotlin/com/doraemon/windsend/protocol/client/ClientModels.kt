package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.device.DeviceEndpoint

data class ClientTimeouts(
    val connectMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    val relayConnectMs: Int = DEFAULT_RELAY_CONNECT_TIMEOUT_MS,
    val readMs: Int = DEFAULT_READ_TIMEOUT_MS,
    val clipboardReadMs: Int = DEFAULT_CLIPBOARD_READ_TIMEOUT_MS,
    val probeMs: Int = DEFAULT_PROBE_TIMEOUT_MS,
    val matchMs: Int = DEFAULT_MATCH_TIMEOUT_MS,
    val transferReadMs: Int = DEFAULT_TRANSFER_READ_TIMEOUT_MS,
) {
    init {
        require(connectMs > 0) { "connectMs must be > 0, got $connectMs" }
        require(relayConnectMs > 0) { "relayConnectMs must be > 0, got $relayConnectMs" }
        require(readMs > 0) { "readMs must be > 0, got $readMs" }
        require(clipboardReadMs > 0) { "clipboardReadMs must be > 0, got $clipboardReadMs" }
        require(probeMs > 0) { "probeMs must be > 0, got $probeMs" }
        require(matchMs > 0) { "matchMs must be > 0, got $matchMs" }
        require(transferReadMs > 0) { "transferReadMs must be > 0, got $transferReadMs" }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 2_000
        // Relay tunnels traverse two internet hops (client -> Go relay -> desktop TLS accept).
        const val DEFAULT_RELAY_CONNECT_TIMEOUT_MS: Int = 5_000
        const val DEFAULT_READ_TIMEOUT_MS: Int = 5_000
        // Desktop PNG encoding of 4K screenshots + LAN transfer can exceed 5s; connectMs stays 2s.
        const val DEFAULT_CLIPBOARD_READ_TIMEOUT_MS: Int = 15_000
        // Fast TCP SYN reachability window for LAN /24 sweeps; generous for ARP + Wi-Fi PSM wakeup.
        const val DEFAULT_LAN_TCP_PROBE_TIMEOUT_MS: Int = 600
        // Full TLS + encrypted ping/match budget after TCP reachability is confirmed.
        const val DEFAULT_PROBE_TIMEOUT_MS: Int = 1_500
        const val DEFAULT_MATCH_TIMEOUT_MS: Int = 3_000
        // File chunk ACKs wait for the server to flush multi-megabyte buffers to disk.
        const val DEFAULT_TRANSFER_READ_TIMEOUT_MS: Int = 60_000
    }
}

data class MatchOutcome(
    val deviceName: String,
    val secretKeyHex: String,
    val caCertificatePem: String,
    val endpoint: DeviceEndpoint,
)

sealed interface CopyPayload {
    data class Text(val text: String) : CopyPayload

    data class Image(val fileName: String, val pngBytes: ByteArray) : CopyPayload {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false
            return fileName == other.fileName && pngBytes.contentEquals(other.pngBytes)
        }

        override fun hashCode(): Int = 31 * fileName.hashCode() + pngBytes.contentHashCode()
    }

    data class Files(
        val items: List<RouteTransferInfo>,
        val totalFileSize: Long,
    ) : CopyPayload
}

sealed interface SyncClipboardInput {
    data class Text(val text: String) : SyncClipboardInput

    data class Image(val imageBytes: ByteArray) : SyncClipboardInput {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false
            return imageBytes.contentEquals(other.imageBytes)
        }

        override fun hashCode(): Int = imageBytes.contentHashCode()
    }
}

sealed interface SyncClipboardPayload {
    data class Text(val text: String) : SyncClipboardPayload

    data class Image(val fileName: String, val pngBytes: ByteArray) : SyncClipboardPayload {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false
            return fileName == other.fileName && pngBytes.contentEquals(other.pngBytes)
        }

        override fun hashCode(): Int = 31 * fileName.hashCode() + pngBytes.contentHashCode()
    }
}
