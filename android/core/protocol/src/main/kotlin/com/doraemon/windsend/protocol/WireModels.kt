package com.doraemon.windsend.protocol

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Wire protocol contracts mirroring `windSend-rs/src/route/protocol.rs`.
 * Server wire names are fixed until the native rewrite is complete.
 */
internal abstract class WireEnumSerializer<T : Enum<T>>(
    serialName: String,
    private val entries: List<T>,
    private val wireNameOf: (T) -> String,
    private val fallback: T,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor(serialName, PrimitiveKind.STRING)

    private val lookup: Map<String, T> = entries.associateBy(wireNameOf)

    override fun serialize(encoder: Encoder, value: T) {
        encoder.encodeString(wireNameOf(value))
    }

    override fun deserialize(decoder: Decoder): T {
        val raw = decoder.decodeString()
        return lookup[raw] ?: fallback
    }
}

@Serializable(with = RouteActionSerializer::class)
enum class RouteAction(val wireName: String) {
    PING("ping"),
    PASTE_TEXT("pasteText"),
    PASTE_FILE("pasteFile"),
    COPY("copy"),
    DOWNLOAD("download"),
    MATCH("match"),
    SYNC_TEXT("syncText"),
    SUBSCRIBE_CLIPBOARD("subscribeClipboard"),
    SET_RELAY_SERVER("setRelayServer"),
    END_CONNECTION("endConnection"),
    UNKNOWN("unknown"),
}

internal object RouteActionSerializer : WireEnumSerializer<RouteAction>(
    serialName = "com.doraemon.windsend.protocol.RouteAction",
    entries = RouteAction.entries,
    wireNameOf = RouteAction::wireName,
    fallback = RouteAction.UNKNOWN,
)

/**
 * Mirrors `RouteDataType` in `windSend-rs/src/route/protocol.rs`, including `#[serde(other)]`
 * tolerance so empty or future wire values decode to [UNKNOWN] rather than failing framing.
 */
@Serializable(with = RouteDataTypeSerializer::class)
enum class RouteDataType(val wireName: String) {
    TEXT("text"),
    CLIP_IMAGE("clip-image"),
    FILES("files"),
    BINARY("binary"),
    UNKNOWN("unknown"),
}

internal object RouteDataTypeSerializer : WireEnumSerializer<RouteDataType>(
    serialName = "com.doraemon.windsend.protocol.RouteDataType",
    entries = RouteDataType.entries,
    wireNameOf = RouteDataType::wireName,
    fallback = RouteDataType.UNKNOWN,
)

@Serializable(with = UploadTypeSerializer::class)
enum class UploadType(val wireName: String) {
    DIR("dir"),
    FILE("file"),
    UPLOAD_INFO("uploadInfo"),
    UNKNOWN("unknown"),
}

internal object UploadTypeSerializer : WireEnumSerializer<UploadType>(
    serialName = "com.doraemon.windsend.protocol.UploadType",
    entries = UploadType.entries,
    wireNameOf = UploadType::wireName,
    fallback = UploadType.UNKNOWN,
)

@Serializable(with = PathTypeSerializer::class)
enum class PathType(val wireName: String) {
    DIR("dir"),
    FILE("file"),
    UNKNOWN("unknown"),
}

internal object PathTypeSerializer : WireEnumSerializer<PathType>(
    serialName = "com.doraemon.windsend.protocol.PathType",
    entries = PathType.entries,
    wireNameOf = PathType::wireName,
    fallback = PathType.UNKNOWN,
)

@Serializable
data class RouteRequestHead(
    val action: RouteAction,
    val deviceName: String,
    val timeIp: String,
    val aad: String,
    val fileID: Long = 0L,
    val fileSize: Long = 0L,
    val path: String = "",
    val uploadType: UploadType? = null,
    val start: Long = 0L,
    val end: Long = 0L,
    val dataLen: Long = 0L,
    val opID: Long = 0L,
    val syncDataType: RouteDataType? = null,
)

@Serializable
data class RouteResponseHead(
    val code: Int,
    val msg: String = "",
    val totalFileSize: Long? = null,
    val dataType: RouteDataType = RouteDataType.TEXT,
    val dataLen: Long = 0L,
) {
    val isSuccess: Boolean get() = code == HTTP_OK
    val isUnauthorized: Boolean get() = code == HTTP_UNAUTHORIZED

    companion object {
        const val HTTP_OK: Int = 200
        const val HTTP_BAD_REQUEST: Int = 400
        const val HTTP_UNAUTHORIZED: Int = 401
    }
}

@Serializable
data class UploadOperationInfo(
    val filesSizeInThisOp: Long,
    val filesCountInThisOp: Int,
    val uploadPaths: Map<String, PathInfo>? = null,
    val emptyDirs: List<String>? = null,
)

@Serializable
data class PathInfo(
    val path: String,
    val type: PathType,
    val size: Long? = null,
)

@Serializable
data class RouteTransferInfo(
    @SerialName("path")
    val remotePath: String,
    val size: Long,
    val type: PathType,
    val savePath: String = "",
)

@Serializable
data class MatchResponseBody(
    val deviceName: String,
    val secretKeyHex: String,
    val caCertificate: String,
)

@Serializable
data class SetRelayServerRequest(
    val relayServerAddress: String,
    val relaySecretKey: String? = null,
    val enableRelay: Boolean = false,
)
