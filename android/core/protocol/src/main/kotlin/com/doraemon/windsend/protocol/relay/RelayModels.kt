package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.protocol.WireEnumSerializer
import com.doraemon.windsend.protocol.crypto.HexEncoding
import kotlinx.serialization.Serializable
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Relay server wire models mirroring `windSend-rs/src/relay/protocol.rs` and
 * `flutter/wind_send/lib/protocol/relay/model.dart`.
 */
object RelayStatusCode {
    const val ERROR: Int = 0
    const val SUCCESS: Int = -1
    const val AUTH_FAILED: Int = 1
    const val KDF_SALT_MISMATCH: Int = 2
    const val DEVICE_BUSY: Int = 3
    const val DEVICE_OFFLINE: Int = 4
}

@Serializable(with = RelayActionSerializer::class)
enum class RelayAction(val wireName: String) {
    CONNECT("connect"),
    PING("ping"),
    RELAY("relay"),
    CLOSE("close"),
    HEARTBEAT("heartbeat"),
    UNKNOWN("unknown"),
}

internal object RelayActionSerializer : WireEnumSerializer<RelayAction>(
    serialName = "com.doraemon.windsend.protocol.relay.RelayAction",
    entries = RelayAction.entries,
    wireNameOf = RelayAction::wireName,
    fallback = RelayAction.UNKNOWN,
)

@Serializable
data class RelayHandshakeReq(
    val secretKeySelector: String? = null,
    val authFieldB64: String? = null,
    val authAAD: String? = null,
    val kdfSaltB64: String? = null,
    val ecdhPublicKeyB64: String,
)

@Serializable
data class RelayHandshakeResp(
    val code: Int,
    val msg: String = "",
    val kdfSaltB64: String? = null,
    val ecdhPublicKeyB64: String = "",
)

@Serializable
data class RelayReqHead(
    val action: RelayAction,
    val dataLen: Int = 0,
)

@Serializable
data class RelayRespHead(
    val code: Int,
    val msg: String = "",
    val action: RelayAction = RelayAction.UNKNOWN,
    val dataLen: Int = 0,
)

@Serializable
data class RelayTargetReq(
    val id: String,
)

data class RelayKdfCache(
    val saltB64: String,
    val kdfSecretB64: String,
)

/**
 * Derives the 16-hex-char relay routing identifier matching
 * `windSend-rs/src/config.rs::get_secret_key_id` and Flutter `RelayRouteId.fromSharedSecret`.
 */
object RelayRouteId {
    private const val ROUTE_ID_HEX_CHARS: Int = 16

    fun fromSecretKeyHex(secretKeyHex: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val first = digest.digest(secretKeyHex.toByteArray(StandardCharsets.UTF_8))
        digest.reset()
        val second = digest.digest(first)
        return HexEncoding.encode(second).substring(0, ROUTE_ID_HEX_CHARS)
    }
}
