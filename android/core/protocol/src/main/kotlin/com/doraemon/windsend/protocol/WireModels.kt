package com.doraemon.windsend.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Wire protocol contracts mirroring `windSend-rs/src/route/protocol.rs`.
 * Server wire names are fixed until the native rewrite is complete.
 */
@Serializable
enum class RouteAction {
    @SerialName("ping")
    PING,

    @SerialName("pasteText")
    PASTE_TEXT,

    @SerialName("pasteFile")
    PASTE_FILE,

    @SerialName("copy")
    COPY,

    @SerialName("download")
    DOWNLOAD,

    @SerialName("match")
    MATCH,

    @SerialName("syncText")
    SYNC_TEXT,

    @SerialName("subscribeClipboard")
    SUBSCRIBE_CLIPBOARD,

    @SerialName("setRelayServer")
    SET_RELAY_SERVER,

    @SerialName("endConnection")
    END_CONNECTION,
}

@Serializable
enum class RouteDataType {
    @SerialName("text")
    TEXT,

    @SerialName("clip-image")
    CLIP_IMAGE,

    @SerialName("files")
    FILES,

    @SerialName("binary")
    BINARY,
}

@Serializable
enum class UploadType {
    @SerialName("dir")
    DIR,

    @SerialName("file")
    FILE,

    @SerialName("uploadInfo")
    UPLOAD_INFO,
}

@Serializable
enum class PathType {
    @SerialName("dir")
    DIR,

    @SerialName("file")
    FILE,
}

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
