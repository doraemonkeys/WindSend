package com.doraemon.windsend.platform

import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.DiscoveryException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Test

class OperationFailureTest {
    @Test
    fun deferredErrorsPreserveSpecificGuidanceAndOnlyUserFacingArguments() {
        val unconfirmed = ProtocolException.UnconfirmedClipboardWrite(
            ProtocolException.UnconfirmedClipboardWrite.Operation.PUSH_TEXT,
            ProtocolException.UnconfirmedClipboardWrite.Phase.RESPONSE,
            ProtocolException.Timeout("internal detail"),
        )
        assertEquals(
            UserErrorMessage(R.string.err_text_delivery_unconfirmed),
            UserErrorMessageMapper.describeFailure(OperationFailure.from(unconfirmed)),
        )
        assertEquals(
            UserErrorMessage(R.string.err_auth_unauthorized),
            UserErrorMessageMapper.describeFailure(
                OperationFailure.from(ProtocolException.RequestRejected(RouteResponseHead.HTTP_UNAUTHORIZED, "internal detail")),
            ),
        )
        assertEquals(
            UserErrorMessage(R.string.err_clipboard_image_too_large, 64),
            UserErrorMessageMapper.describeFailure(
                OperationFailure.from(ClipboardImageTooLargeException(70L * 1024 * 1024, 64 * 1024 * 1024)),
            ),
        )
    }

    @Test
    fun classifiesProtocolStorageAndPlatformThrowablesIntoDiagnosticErrorKinds() {
        assertEquals(
            DiagnosticErrorKind.STORAGE_PERMISSION,
            classifyErrorKind(ProtocolException.StoragePermission("SAF revoked")),
        )
        assertEquals(
            DiagnosticErrorKind.STORAGE_PERMISSION,
            classifyErrorKind(SecurityException("denied")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_AUTH_FAILED,
            classifyErrorKind(ProtocolException.RelayAuthFailed("bad key")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_DEVICE_OFFLINE,
            classifyErrorKind(ProtocolException.RelayDeviceOffline("offline")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_DEVICE_BUSY,
            classifyErrorKind(ProtocolException.RelayDeviceBusy("busy")),
        )
        assertEquals(
            DiagnosticErrorKind.AUTH_UNAUTHORIZED,
            classifyErrorKind(
                ProtocolException.RequestRejected(RouteResponseHead.HTTP_UNAUTHORIZED, "401"),
            ),
        )
        assertEquals(
            DiagnosticErrorKind.TIMEOUT,
            classifyErrorKind(SocketTimeoutException("read timed out")),
        )
        assertEquals(
            DiagnosticErrorKind.TLS_HANDSHAKE,
            classifyErrorKind(SSLHandshakeException("cert mismatch")),
        )
        assertEquals(
            DiagnosticErrorKind.TLS_HANDSHAKE,
            classifyErrorKind(SSLPeerUnverifiedException("unverified peer")),
        )
        assertEquals(
            DiagnosticErrorKind.NETWORK_UNREACHABLE,
            classifyErrorKind(SSLException("Read error: Connection reset by peer")),
        )
        assertEquals(
            DiagnosticErrorKind.IO_SOURCE,
            classifyErrorKind(ClipboardImageTooLargeException(70L * 1024 * 1024, 64 * 1024 * 1024)),
        )
        assertEquals(
            DiagnosticErrorKind.IO_SOURCE,
            classifyErrorKind(IOException("disk full")),
        )
        assertEquals(
            DiagnosticErrorKind.PAIRING_REJECTED,
            classifyErrorKind(
                DiscoveryException.PairingRejected(DeviceEndpoint("192.168.1.2", 6779), 401, "disabled"),
            ),
        )
        assertEquals(
            DiagnosticErrorKind.CANCELLED,
            classifyErrorKind(CancellationException("cancelled")),
        )
        assertEquals(
            DiagnosticErrorKind.UNKNOWN,
            classifyErrorKind(IllegalStateException("boom")),
        )
    }
}
