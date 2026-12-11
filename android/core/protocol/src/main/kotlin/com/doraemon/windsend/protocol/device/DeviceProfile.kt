package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import kotlinx.serialization.Serializable

/**
 * Immutable persisted configuration for a paired desktop peer.
 *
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
) {
    val endpoint: DeviceEndpoint
        get() = DeviceEndpoint.create(ip, port)

    val tlsPolicy: TlsTrustPolicy.PinnedCa
        get() = TlsTrustPolicy.PinnedCa(trustedCertificatePem)

    fun withUpdatedIp(newIp: String): DeviceProfile = copy(ip = newIp.trim())

    companion object {
        const val DEFAULT_UPLOAD_THREADS: Int = 10
        const val DEFAULT_DOWNLOAD_THREADS: Int = 6
    }
}
