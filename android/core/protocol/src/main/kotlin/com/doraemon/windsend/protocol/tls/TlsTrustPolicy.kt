package com.doraemon.windsend.protocol.tls

/**
 * Explicit TLS verification policy making insecure trust-all connections unrepresentable for
 * regular authenticated traffic.
 *
 * - [PinnedCa]: Mandatory for every authenticated WindSend RPC (`ping`, `copy`, `pasteText`,
 *   `syncText`, file transfers). Strictly pins trust to the device's CA PEM and enforces HTTPS
 *   hostname/SAN verification against the certificate's selected SNI identity.
 * - [BootstrapPairing]: Exclusively permitted for the one-shot `match` Quick Pair handshake that
 *   retrieves the desktop's CA certificate for subsequent pinned connections.
 */
sealed interface TlsTrustPolicy {
    data class PinnedCa(val caCertificatePem: String) : TlsTrustPolicy

    data object BootstrapPairing : TlsTrustPolicy
}
