package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import kotlinx.serialization.Serializable

/**
 * Immutable persisted configuration for a paired desktop peer.
 *
 * Supports both direct LAN peers and relay-only peers (`ip.isBlank()` with valid relay settings).
 * Runtime reachability, error caches, and in-flight LAN rediscovery live separately in
 * [DeviceConnectionState] / [DeviceRuntimeRegistry] so persistence and UI snapshots stay clean.
 */
@Serializable
data class DeviceProfile(
    val id: String,
    val name: String,
    val ip: String,
    val port: Int = DeviceEndpoint.DEFAULT_PORT,
    val secretKeyHex: String,
    val trustedCertificatePem: String,
    val autoSelect: Boolean = true,
    val unfolded: Boolean = true,
    val actionCopy: Boolean = true,
    val actionPasteText: Boolean = true,
    val actionPasteFile: Boolean = true,
    val uploadThreads: Int = DEFAULT_UPLOAD_THREADS,
    val downloadThreads: Int = DEFAULT_DOWNLOAD_THREADS,
    val enableRelay: Boolean = false,
    val onlyUseRelay: Boolean = false,
    val relayServerAddress: String = "",
    val relaySecretKey: String? = null,
    val relayKdfSaltB64: String? = null,
    val relayKdfSecretB64: String? = null,
) {
    val directEndpointOrNull: DeviceEndpoint?
        get() = DeviceEndpoint.parseOrNull(ip, port)

    val relayEndpointOrNull: DeviceEndpoint?
        get() = DeviceEndpoint.parseAuthorityOrNull(relayServerAddress)

    val hasDirectEndpoint: Boolean
        get() = directEndpointOrNull != null

    val canUseRelay: Boolean
        get() = enableRelay && relayEndpointOrNull != null

    val isRelayOnly: Boolean
        get() = canUseRelay && (onlyUseRelay || !hasDirectEndpoint)

    val displayAuthority: String
        get() = directEndpointOrNull?.authority
            ?: relayEndpointOrNull?.authority
            ?: ip.ifBlank { relayServerAddress }

    val tlsPolicy: TlsTrustPolicy.PinnedCa
        get() = TlsTrustPolicy.PinnedCa(trustedCertificatePem)

    val relayKdfCache: RelayKdfCache?
        get() {
            val salt = relayKdfSaltB64?.takeIf { it.isNotBlank() } ?: return null
            val secret = relayKdfSecretB64?.takeIf { it.isNotBlank() } ?: return null
            if (relaySecretKey == null) return null
            return RelayKdfCache(saltB64 = salt, kdfSecretB64 = secret)
        }

    fun withUpdatedIp(newIp: String): DeviceProfile = copy(ip = newIp.trim())

    fun withRelayKdfCache(cache: RelayKdfCache): DeviceProfile = copy(
        relayKdfSaltB64 = cache.saltB64,
        relayKdfSecretB64 = cache.kdfSecretB64,
    )

    fun withRelayServer(
        serverAddress: String,
        secretKey: String?,
        kdfCache: RelayKdfCache? = null,
    ): DeviceProfile {
        val cleanAddress = serverAddress.trim()
        val keepExistingCache = cleanAddress == relayServerAddress && secretKey == relaySecretKey
        return copy(
            relayServerAddress = cleanAddress,
            relaySecretKey = secretKey,
            relayKdfSaltB64 = when {
                secretKey == null -> null
                kdfCache != null -> kdfCache.saltB64
                keepExistingCache -> relayKdfSaltB64
                else -> null
            },
            relayKdfSecretB64 = when {
                secretKey == null -> null
                kdfCache != null -> kdfCache.kdfSecretB64
                keepExistingCache -> relayKdfSecretB64
                else -> null
            },
        )
    }

    companion object {
        const val DEFAULT_UPLOAD_THREADS: Int = 10
        const val DEFAULT_DOWNLOAD_THREADS: Int = 6
        const val MIN_TRANSFER_THREADS: Int = 1
        const val MAX_TRANSFER_THREADS: Int = 30
    }
}
