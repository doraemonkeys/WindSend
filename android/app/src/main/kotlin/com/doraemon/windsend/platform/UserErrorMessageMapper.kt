package com.doraemon.windsend.platform

import android.content.res.Resources
import androidx.annotation.StringRes
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.io.FolderScanException
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.discovery.DiscoveryException
import com.doraemon.windsend.transfer.TransferFailureKind
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

// Feedback may outlive the window that produced the error. Keep only the display arguments,
// so resolving it in the next window needs neither the old locale nor the exception graph.
internal data class UserErrorMessage(@param:StringRes val resourceId: Int, private val argument: Any? = null) {
    fun resolve(resources: Resources): String = if (argument == null) {
        resources.getString(resourceId)
    } else {
        resources.getString(resourceId, argument)
    }
}

/**
 * Single source of truth for classifying failures into [DiagnosticErrorKind] and formatting
 * actionable, localized user-facing error messages across Home, Share, Notifications, Text
 * Composer, and Device Settings without leaking raw English exception strings into localized UIs.
 */
object UserErrorMessageMapper {
    private const val GENERIC_SERVER_REJECTED_PREFIX = "Server rejected request with code "
    private const val BYTES_PER_MIB = 1024 * 1024

    fun classifyErrorKind(err: Throwable): DiagnosticErrorKind {
        return when (err) {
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
            is ClipboardImageTooLargeException -> DiagnosticErrorKind.IO_SOURCE
            is IOException -> DiagnosticErrorKind.IO_SOURCE
            else -> DiagnosticErrorKind.UNKNOWN
        }
    }

    fun formatTransferFailure(
        resources: Resources,
        outcome: TransferOutcome.Failed,
    ): String {
        return when (outcome.failureKind) {
            TransferFailureKind.DEVICE_LOAD_FAILED -> resources.getString(R.string.err_device_load_failed)
            TransferFailureKind.DEVICE_NOT_FOUND -> resources.getString(R.string.err_device_not_found)
            TransferFailureKind.DEVICE_BUSY_LOCAL -> resources.getString(
                R.string.err_device_transfer_busy,
                outcome.deviceName ?: resources.getString(R.string.transfer_target_device),
            )

            TransferFailureKind.NO_FILES_TO_UPLOAD -> resources.getString(R.string.err_no_files_to_upload)
            TransferFailureKind.NO_FILES_TO_DOWNLOAD -> resources.getString(R.string.err_no_files_to_download)
            TransferFailureKind.FOLDER_NOT_READY -> resources.getString(R.string.err_upload_folder_not_ready)
            TransferFailureKind.FOLDER_UNREADABLE -> resources.getString(R.string.err_upload_folder_unreadable)
            TransferFailureKind.FOLDER_PERMISSION_DENIED -> resources.getString(R.string.err_upload_folder_permission)
            TransferFailureKind.SOURCE_LENGTH_MISMATCH -> resources.getString(R.string.err_upload_size_mismatch)
            TransferFailureKind.SOURCE_EOF_TIMEOUT -> resources.getString(R.string.err_upload_eof_timeout)
            TransferFailureKind.SERVER_REJECTED -> serverRejection(
                statusCode = outcome.serverStatusCode,
                rawMessage = outcome.detailMessage,
            ).resolve(resources)

            TransferFailureKind.PROTOCOL_OR_IO -> formatErrorKind(
                resources = resources,
                errorKind = outcome.errorKind,
            )
        }
    }

    fun formatThrowable(resources: Resources, err: Throwable): String = describeThrowable(err).resolve(resources)

    internal fun describeThrowable(err: Throwable): UserErrorMessage {
        return when (err) {
            is ClipboardImageTooLargeException -> {
                val maxMiB = (err.maxBytes / BYTES_PER_MIB).coerceAtLeast(1)
                UserErrorMessage(R.string.err_clipboard_image_too_large, maxMiB)
            }

            is DiscoveryException.NoLocalNetwork -> UserErrorMessage(R.string.pairing_err_no_network)
            is DiscoveryException.NoPairableDevice -> if (err.sawPairingRejectedPeer) {
                UserErrorMessage(R.string.pairing_err_found_but_disabled)
            } else {
                UserErrorMessage(R.string.pairing_err_no_device)
            }

            is DiscoveryException.PairingRejected -> UserErrorMessage(R.string.pairing_err_rejected)
            is DiscoveryException.ConnectionFailed -> UserErrorMessage(
                R.string.pairing_err_connection,
                err.endpoint.authority,
            )

            is DiscoveryException.ProtocolFailed -> UserErrorMessage(
                R.string.pairing_err_protocol,
                err.endpoint.authority,
            )

            is ProtocolException.UnconfirmedClipboardWrite -> when (err.operation) {
                ProtocolException.UnconfirmedClipboardWrite.Operation.SWAP ->
                    UserErrorMessage(R.string.err_swap_unconfirmed)
                ProtocolException.UnconfirmedClipboardWrite.Operation.PUSH_TEXT ->
                    UserErrorMessage(R.string.err_text_delivery_unconfirmed)
            }

            is ProtocolException.RequestRejected -> {
                if (err.errorKind == DiagnosticErrorKind.AUTH_UNAUTHORIZED) {
                    describeErrorKind(DiagnosticErrorKind.AUTH_UNAUTHORIZED)
                } else {
                    serverRejection(
                        statusCode = err.statusCode,
                        rawMessage = err.message,
                    )
                }
            }

            else -> describeErrorKind(classifyErrorKind(err))
        }
    }

    fun formatErrorKind(resources: Resources, errorKind: DiagnosticErrorKind): String =
        describeErrorKind(errorKind).resolve(resources)

    private fun describeErrorKind(errorKind: DiagnosticErrorKind): UserErrorMessage {
        val stringRes = when (errorKind) {
            DiagnosticErrorKind.NETWORK_UNREACHABLE -> R.string.err_network_unreachable
            DiagnosticErrorKind.TIMEOUT -> R.string.err_timeout
            DiagnosticErrorKind.TLS_HANDSHAKE -> R.string.err_tls_handshake
            DiagnosticErrorKind.AUTH_UNAUTHORIZED -> R.string.err_auth_unauthorized
            DiagnosticErrorKind.PAIRING_REJECTED -> R.string.err_pairing_rejected
            DiagnosticErrorKind.RELAY_DEVICE_BUSY -> R.string.err_relay_device_busy
            DiagnosticErrorKind.RELAY_DEVICE_OFFLINE -> R.string.err_relay_device_offline
            DiagnosticErrorKind.RELAY_AUTH_FAILED -> R.string.err_relay_auth_failed
            DiagnosticErrorKind.RELAY_SALT_MISMATCH -> R.string.err_relay_salt_mismatch
            DiagnosticErrorKind.PROTOCOL_FRAMING -> R.string.err_protocol_framing
            DiagnosticErrorKind.CRYPTO_FAILURE -> R.string.err_crypto_failure
            DiagnosticErrorKind.STORAGE_PERMISSION -> R.string.err_storage_permission
            DiagnosticErrorKind.IO_SOURCE -> R.string.err_io_source
            DiagnosticErrorKind.CANCELLED -> R.string.err_cancelled
            DiagnosticErrorKind.UNCAUGHT_CRASH,
            DiagnosticErrorKind.UNKNOWN,
            -> R.string.err_unknown
        }
        return UserErrorMessage(stringRes)
    }

    private fun serverRejection(
        statusCode: Int?,
        rawMessage: String?,
    ): UserErrorMessage {
        val cleaned = rawMessage?.trim()?.takeIf {
            it.isNotEmpty() && !it.startsWith(GENERIC_SERVER_REJECTED_PREFIX)
        }
        return when {
            cleaned != null -> UserErrorMessage(R.string.err_server_rejected_with_reason, cleaned)
            statusCode != null -> UserErrorMessage(R.string.err_server_rejected_code, statusCode)
            else -> UserErrorMessage(R.string.err_unknown)
        }
    }
}
