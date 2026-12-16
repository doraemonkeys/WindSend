package com.doraemon.windsend.platform

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.io.FolderScanException
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.discovery.DiscoveryException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException

// Deferred results can outlive the window and its locale. Retain just the facts needed
// to explain the failure, without carrying a throwable graph or Android resource IDs.
internal sealed interface OperationFailure {
    data class Classified(val kind: DiagnosticErrorKind) : OperationFailure
    data class ImageTooLarge(val maxBytes: Int) : OperationFailure
    data class UnconfirmedWrite(val operation: ProtocolException.UnconfirmedClipboardWrite.Operation) : OperationFailure
    data class Rejected(val statusCode: Int, val reason: String?) : OperationFailure
    data object NoLocalNetwork : OperationFailure
    data class NoPairableDevice(val pairingDisabled: Boolean) : OperationFailure
    data object PairingRejected : OperationFailure
    data class PairingConnection(val authority: String) : OperationFailure
    data class PairingProtocol(val authority: String) : OperationFailure

    companion object {
        fun from(error: Throwable): OperationFailure = when (error) {
            is ClipboardImageTooLargeException -> ImageTooLarge(error.maxBytes)
            is DiscoveryException.NoLocalNetwork -> NoLocalNetwork
            is DiscoveryException.NoPairableDevice -> NoPairableDevice(error.sawPairingRejectedPeer)
            is DiscoveryException.PairingRejected -> PairingRejected
            is DiscoveryException.ConnectionFailed -> PairingConnection(error.endpoint.authority)
            is DiscoveryException.ProtocolFailed -> PairingProtocol(error.endpoint.authority)
            is ProtocolException.UnconfirmedClipboardWrite -> UnconfirmedWrite(error.operation)
            is ProtocolException.RequestRejected -> if (error.errorKind == DiagnosticErrorKind.AUTH_UNAUTHORIZED) {
                Classified(error.errorKind)
            } else {
                Rejected(error.statusCode, error.message)
            }
            else -> Classified(classifyErrorKind(error))
        }
    }
}

internal fun classifyErrorKind(err: Throwable): DiagnosticErrorKind = when (err) {
    is CancellationException -> DiagnosticErrorKind.CANCELLED
    is ProtocolException -> err.errorKind
    is DiscoveryException -> err.errorKind
    is FolderScanException -> if (err.reason == FolderScanException.Reason.PERMISSION_DENIED) {
        DiagnosticErrorKind.STORAGE_PERMISSION
    } else {
        DiagnosticErrorKind.IO_SOURCE
    }
    is SecurityException -> DiagnosticErrorKind.STORAGE_PERMISSION
    is SocketTimeoutException -> DiagnosticErrorKind.TIMEOUT
    is SSLHandshakeException, is SSLPeerUnverifiedException -> DiagnosticErrorKind.TLS_HANDSHAKE
    is SSLException -> DiagnosticErrorKind.NETWORK_UNREACHABLE
    is IOException -> DiagnosticErrorKind.IO_SOURCE
    else -> DiagnosticErrorKind.UNKNOWN
}
