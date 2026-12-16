package com.doraemon.windsend.transfer

import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticEvent
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ClipboardImageTooLargeException
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.discovery.DiscoveryException
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.CompletionRouter
import com.doraemon.windsend.ui.diagnostics.DiagnosticLogSource
import com.doraemon.windsend.ui.diagnostics.resolveInitialDiagnosticSource
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferCompletionRouterAndErrorClassificationTest {
    @Test
    fun routesForegroundCompletionsWithoutNotificationAndBackgroundWithoutForegroundQueue() {
        var isMainResumed = true
        val postedBackground = mutableListOf<AppCompletion>()
        val router = CompletionRouter(
            isMainActivityResumed = { isMainResumed },
            postBackgroundNotification = { outcome ->
                postedBackground.add(outcome)
                true
            },
            maxPendingEvents = 3,
        )

        val fg1 = AppCompletion.Files(sampleFailureEvent("t-1"))
        val fg2 = sampleFailureEvent("t-2")
        router.route(fg1)
        router.route(AppCompletion.Files(fg2))
        assertEquals(listOf("t-1", "t-2"), router.pendingForegroundEvents.value.map { (it as AppCompletion.Files).event.transferId.value })
        assertTrue("Resumed MainActivity must not fire duplicate notifications", postedBackground.isEmpty())

        // Background transfer posts notification ONLY and never leaks into foreground pending queue.
        isMainResumed = false
        val bg = sampleFailureEvent("t-bg")
        router.route(AppCompletion.Files(bg))
        assertEquals(1, postedBackground.size)
        assertEquals(listOf("t-1", "t-2"), router.pendingForegroundEvents.value.map { (it as AppCompletion.Files).event.transferId.value })

        assertEquals(listOf(fg1, AppCompletion.Files(fg2)), router.drain())
        assertTrue(router.drain().isEmpty())

        // Bounded queue drops oldest entries cleanly when exceeding capacity.
        isMainResumed = true
        router.route(AppCompletion.Files(fg2))
        router.route(AppCompletion.Files(sampleFailureEvent("t-3")))
        router.route(AppCompletion.Files(sampleFailureEvent("t-4")))
        router.route(AppCompletion.Files(sampleFailureEvent("t-5")))
        assertEquals(listOf("t-3", "t-4", "t-5"), router.pendingForegroundEvents.value.map { (it as AppCompletion.Files).event.transferId.value })
    }

    @Test
    fun fallsBackToForegroundQueueWhenBackgroundNotificationCannotBePostedExceptCancelled() {
        val postedBackground = mutableListOf<AppCompletion>()
        val router = CompletionRouter(
            isMainActivityResumed = { false },
            postBackgroundNotification = { outcome ->
                postedBackground.add(outcome)
                false
            },
        )

        val failedEvent = sampleFailureEvent("t-bg-fail")
        val cancelledEvent = TransferCompletionEvent(
            transferId = TransferId("t-bg-cancel"),
            outcome = TransferOutcome.Cancelled(
                deviceId = "dev-1",
                deviceName = "Desktop",
                direction = TransferDirection.UPLOAD,
                diagnosticOpId = "op-cancel",
            ),
        )
        router.route(AppCompletion.Files(failedEvent))
        router.route(AppCompletion.Files(cancelledEvent))

        assertEquals(2, postedBackground.size)
        assertEquals(
            listOf("t-bg-fail"),
            router.pendingForegroundEvents.value.map { (it as AppCompletion.Files).event.transferId.value },
        )
    }

    @Test
    fun clipboardAndFileResultsShareTheSameFallbackAndAcknowledgementOrder() {
        var allowed = false
        val router = CompletionRouter({ false }, { allowed })
        val clip = AppCompletion.Clipboard("op", "Laptop", ClipboardOutcome.Pushed)
        val file = AppCompletion.Files(sampleFailureEvent("file"))
        router.route(clip)
        router.route(file)
        allowed = true
        router.route(clip.copy(opId = "posted"))
        assertEquals(listOf(clip, file), router.pendingForegroundEvents.value)
        assertEquals(listOf(clip, file), router.drain())
        assertTrue(router.pendingForegroundEvents.value.isEmpty())
    }

    @Test
    fun boundedQueuePrefersPendingCopiesAndAlwaysKeepsTheLatestResult() {
        val router = CompletionRouter({ false }, { false }, maxPendingEvents = 2)
        val pendingCopy = AppCompletion.Clipboard(
            "a", "Laptop", ClipboardOutcome.Received(ClipboardReceipt.TextReference(ClipboardWriteResult.NEWER_CLIP, "preview")),
        )
        val second = pendingCopy.copy(opId = "b")
        val latest = AppCompletion.Files(sampleFailureEvent("latest"))
        router.route(pendingCopy)
        router.route(pendingCopy.copy(opId = "hint", result = ClipboardOutcome.Pushed))
        router.route(second)
        assertEquals(listOf(pendingCopy, second), router.pendingForegroundEvents.value)
        router.route(latest)
        assertEquals(listOf(second, latest), router.drain())
    }

    @Test
    fun backgroundResultsKeepTheOperationButNeverQueueLargeBodies() {
        val router = CompletionRouter({ false }, { false })
        val write = ClipboardWriteResult.UNVERIFIED_CLIP
        fun incoming(text: String) = AppCompletion.Clipboard(
            "operation", "Laptop", ClipboardOutcome.Received(ClipboardReceipt.Received(RemoteClip.Text(text), write)),
        )
        val large = incoming("?".repeat(100_000))
        val small = incoming("hello")
        assertEquals(ClipboardDestination.RECEIVED, large.tapDestination())
        assertEquals(ClipboardDestination.HOME, small.copy(result = ClipboardOutcome.Pushed).tapDestination())
        assertEquals(
            ClipboardDestination.DIAGNOSTICS,
            small.copy(
                result = ClipboardOutcome.Error(TransferDirection.DOWNLOAD, UserErrorMessageMapper.describeThrowable(IOException())),
            ).tapDestination(),
        )
        router.route(large)
        router.route(small)
        val queued = router.drain()
        val reference = ClipboardReceipt.TextReference(write, "?".repeat(40) + "…")
        assertEquals(large.copy(result = ClipboardOutcome.Received(reference)), queued.first())
        assertEquals(small, queued.last())
    }

    @Test
    fun deferredErrorsPreserveSpecificGuidanceAndOnlyUserFacingArguments() {
        val unconfirmed = ProtocolException.UnconfirmedClipboardWrite(
            ProtocolException.UnconfirmedClipboardWrite.Operation.PUSH_TEXT,
            ProtocolException.UnconfirmedClipboardWrite.Phase.RESPONSE,
            ProtocolException.Timeout("internal detail"),
        )
        assertEquals(
            UserErrorMessage(R.string.err_text_delivery_unconfirmed),
            UserErrorMessageMapper.describeThrowable(unconfirmed),
        )
        assertEquals(
            UserErrorMessage(R.string.err_auth_unauthorized),
            UserErrorMessageMapper.describeThrowable(
                ProtocolException.RequestRejected(RouteResponseHead.HTTP_UNAUTHORIZED, "internal detail"),
            ),
        )
        assertEquals(
            UserErrorMessage(R.string.err_clipboard_image_too_large, 64),
            UserErrorMessageMapper.describeThrowable(ClipboardImageTooLargeException(70L * 1024 * 1024, 64 * 1024 * 1024)),
        )
    }

    @Test
    fun classifiesProtocolStorageAndPlatformThrowablesIntoDiagnosticErrorKinds() {
        assertEquals(
            DiagnosticErrorKind.STORAGE_PERMISSION,
            UserErrorMessageMapper.classifyErrorKind(ProtocolException.StoragePermission("SAF revoked")),
        )
        assertEquals(
            DiagnosticErrorKind.STORAGE_PERMISSION,
            UserErrorMessageMapper.classifyErrorKind(SecurityException("denied")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_AUTH_FAILED,
            UserErrorMessageMapper.classifyErrorKind(ProtocolException.RelayAuthFailed("bad key")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_DEVICE_OFFLINE,
            UserErrorMessageMapper.classifyErrorKind(ProtocolException.RelayDeviceOffline("offline")),
        )
        assertEquals(
            DiagnosticErrorKind.RELAY_DEVICE_BUSY,
            UserErrorMessageMapper.classifyErrorKind(ProtocolException.RelayDeviceBusy("busy")),
        )
        assertEquals(
            DiagnosticErrorKind.AUTH_UNAUTHORIZED,
            UserErrorMessageMapper.classifyErrorKind(
                ProtocolException.RequestRejected(RouteResponseHead.HTTP_UNAUTHORIZED, "401"),
            ),
        )
        assertEquals(
            DiagnosticErrorKind.TIMEOUT,
            UserErrorMessageMapper.classifyErrorKind(SocketTimeoutException("read timed out")),
        )
        assertEquals(
            DiagnosticErrorKind.TLS_HANDSHAKE,
            UserErrorMessageMapper.classifyErrorKind(SSLHandshakeException("cert mismatch")),
        )
        assertEquals(
            DiagnosticErrorKind.TLS_HANDSHAKE,
            UserErrorMessageMapper.classifyErrorKind(SSLPeerUnverifiedException("unverified peer")),
        )
        assertEquals(
            DiagnosticErrorKind.NETWORK_UNREACHABLE,
            UserErrorMessageMapper.classifyErrorKind(SSLException("Read error: Connection reset by peer")),
        )
        assertEquals(
            DiagnosticErrorKind.IO_SOURCE,
            UserErrorMessageMapper.classifyErrorKind(ClipboardImageTooLargeException(70L * 1024 * 1024, 64 * 1024 * 1024)),
        )
        assertEquals(
            DiagnosticErrorKind.IO_SOURCE,
            UserErrorMessageMapper.classifyErrorKind(IOException("disk full")),
        )
        assertEquals(
            DiagnosticErrorKind.PAIRING_REJECTED,
            UserErrorMessageMapper.classifyErrorKind(
                DiscoveryException.PairingRejected(DeviceEndpoint("192.168.1.2", 6779), 401, "disabled"),
            ),
        )
        assertEquals(
            DiagnosticErrorKind.CANCELLED,
            UserErrorMessageMapper.classifyErrorKind(CancellationException("cancelled")),
        )
        assertEquals(
            DiagnosticErrorKind.UNKNOWN,
            UserErrorMessageMapper.classifyErrorKind(IllegalStateException("boom")),
        )
    }

    @Test
    fun routesFailedNotificationToDiagnosticsWhenOpIdPresentAndFallsBackToMainAppWhenBlank() {
        assertEquals(
            FailureNotificationTarget.Diagnostics("op-42"),
            TransferNotificationManager.resolveFailureNotificationTarget("  op-42  "),
        )
        assertEquals(
            FailureNotificationTarget.MainApp,
            TransferNotificationManager.resolveFailureNotificationTarget(null),
        )
        assertEquals(
            FailureNotificationTarget.MainApp,
            TransferNotificationManager.resolveFailureNotificationTarget("   "),
        )
    }

    @Test
    fun selectsCurrentSessionWhenDeepLinkOpIdIsInMemoryAndDiskHistoryAfterProcessDeath() {
        val inMemory = listOf(
            DiagnosticEvent(
                tsEpochMs = 1_000L,
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.upload.failed",
                opId = "op-warm-1",
            ),
        )

        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource(initialQuery = "", currentSessionEvents = emptyList()),
        )
        assertEquals(
            DiagnosticLogSource.CURRENT_SESSION,
            resolveInitialDiagnosticSource(initialQuery = "op-warm-1", currentSessionEvents = inMemory),
        )
        assertEquals(
            DiagnosticLogSource.DISK_HISTORY,
            resolveInitialDiagnosticSource(initialQuery = "op-before-death-9", currentSessionEvents = inMemory),
        )
    }

    private fun sampleFailureEvent(transferId: String): TransferCompletionEvent {
        return TransferCompletionEvent(
            transferId = TransferId(transferId),
            outcome = TransferOutcome.Failed(
                deviceId = "dev-1",
                deviceName = "Desktop",
                direction = TransferDirection.UPLOAD,
                failureKind = TransferFailureKind.PROTOCOL_OR_IO,
                errorKind = DiagnosticErrorKind.TIMEOUT,
                diagnosticOpId = "op-$transferId",
            ),
        )
    }
}
