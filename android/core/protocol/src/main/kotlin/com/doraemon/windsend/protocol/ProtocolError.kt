package com.doraemon.windsend.protocol

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.protocol.io.StreamLengthException

/**
 * Typed protocol and transport errors mapped directly to [DiagnosticErrorKind] so retry and LAN
 * rediscovery policies stay explicit and testable without inspecting raw exception messages.
 */
sealed class ProtocolException(
    val errorKind: DiagnosticErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    // A timeout can mean either a stale address or a lost reply after the peer already
    // changed its clipboard. Preserve the underlying failure for transport diagnostics.
    class UnconfirmedClipboardWrite(
        val operation: Operation,
        val phase: Phase,
        cause: ProtocolException,
    ) : ProtocolException(cause.errorKind, "Clipboard write unconfirmed ($operation, $phase)", cause) {
        enum class Operation { SWAP, PUSH_TEXT }
        enum class Phase { WRITE, RESPONSE }
    }

    class UnexpectedSessionFailure(cause: Exception) :
        ProtocolException(DiagnosticErrorKind.UNKNOWN, "Unexpected session failure", cause)

    class NetworkUnreachable(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.NETWORK_UNREACHABLE, message, cause)

    class Timeout(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.TIMEOUT, message, cause)

    class TlsHandshake(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.TLS_HANDSHAKE, message, cause)

    class Unauthorized(message: String) :
        ProtocolException(DiagnosticErrorKind.AUTH_UNAUTHORIZED, message)

    class PairingRejected(val statusCode: Int, message: String) :
        ProtocolException(DiagnosticErrorKind.PAIRING_REJECTED, message)

    class RelayDeviceBusy(message: String) :
        ProtocolException(DiagnosticErrorKind.RELAY_DEVICE_BUSY, message)

    class RelayDeviceOffline(message: String) :
        ProtocolException(DiagnosticErrorKind.RELAY_DEVICE_OFFLINE, message)

    class RelayAuthFailed(message: String) :
        ProtocolException(DiagnosticErrorKind.RELAY_AUTH_FAILED, message)

    class RelaySaltMismatch(val newSaltB64: String, message: String) :
        ProtocolException(DiagnosticErrorKind.RELAY_SALT_MISMATCH, message)

    class Framing(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.PROTOCOL_FRAMING, message, cause)

    class Crypto(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.CRYPTO_FAILURE, message, cause)

    class StoragePermission(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.STORAGE_PERMISSION, message, cause)

    open class IoSource(message: String, cause: Throwable? = null) :
        ProtocolException(DiagnosticErrorKind.IO_SOURCE, message, cause)

    class UploadLength(val fileId: Long, val failure: StreamLengthException) :
        IoSource("Invalid upload stream for file $fileId: ${failure.message}", failure)

    class RequestRejected(val statusCode: Int, message: String) :
        ProtocolException(
            errorKind = if (statusCode == RouteResponseHead.HTTP_UNAUTHORIZED) {
                DiagnosticErrorKind.AUTH_UNAUTHORIZED
            } else {
                DiagnosticErrorKind.UNKNOWN
            },
            message = message,
        )
}
