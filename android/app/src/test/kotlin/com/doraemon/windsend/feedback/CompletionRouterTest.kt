package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFailureKind
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionRouterTest {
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
        val fg2 = AppCompletion.Files(sampleFailureEvent("t-2"))
        router.route(fg1)
        router.route(fg2)
        assertEquals(listOf(fg1, fg2), router.pendingForegroundEvents.value)
        assertTrue("Resumed MainActivity must not fire duplicate notifications", postedBackground.isEmpty())

        isMainResumed = false
        val bg = AppCompletion.Files(sampleFailureEvent("t-bg"))
        router.route(bg)
        assertEquals(listOf(bg), postedBackground)
        assertEquals(listOf(fg1, fg2), router.pendingForegroundEvents.value)

        assertEquals(listOf(fg1, fg2), router.drain())
        assertTrue(router.drain().isEmpty())

        isMainResumed = true
        router.route(fg2)
        val newest = (3..5).map { AppCompletion.Files(sampleFailureEvent("t-$it")) }
        newest.forEach(router::route)
        assertEquals(newest, router.drain())
    }

    @Test
    fun resumedWindowReceivesClipboardResultsAndCancellationWithoutTouchingTheNotificationService() {
        val router = CompletionRouter({ true }, { error("A foreground result must not require notifications") })
        val clip = AppCompletion.Clipboard("push", "Laptop", ClipboardOutcome.Pushed)
        val cancelled = AppCompletion.Files(
            TransferCompletionEvent(TransferId("cancel"), TransferOutcome.Cancelled("dev", "Laptop", TransferDirection.UPLOAD)),
        )
        router.route(clip)
        router.route(cancelled)
        assertEquals(listOf(clip, cancelled), router.drain())
        assertTrue(router.drain().isEmpty())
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

        assertEquals(listOf(AppCompletion.Files(failedEvent)), postedBackground)
        assertEquals(listOf(AppCompletion.Files(failedEvent)), router.drain())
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
        router.route(large)
        router.route(small)
        val queued = router.drain()
        val reference = ClipboardReceipt.TextReference(write, "?".repeat(40) + "…")
        assertEquals(large.copy(result = ClipboardOutcome.Received(reference)), queued.first())
        assertEquals(small, queued.last())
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
