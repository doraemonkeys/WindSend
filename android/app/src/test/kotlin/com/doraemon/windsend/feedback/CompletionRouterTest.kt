package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.transfer.TransferCompletionEvent
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFailureKind
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompletionRouterTest {
    private val diagnostics = DiagnosticRecorder()

    @Test
    fun routesForegroundCompletionsWithoutNotificationAndBackgroundWithoutForegroundQueue() {
        var isMainResumed = true
        val postedBackground = mutableListOf<AppCompletion>()
        val router = CompletionRouter(
            isMainActivityResumed = { isMainResumed },
            postBackgroundNotification = { outcome ->
                postedBackground.add(outcome)
                NotificationPostResult.POSTED
            },
            diagnostics = diagnostics,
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
        val routes = diagnostics.recentEvents().filter { it.event == "completion.routed" }
        assertEquals(listOf("op-t-1", "op-t-2", "op-t-bg"), routes.map { it.opId })
        assertEquals(listOf("foreground_queue", "foreground_queue", "notification"), routes.map { it.fields["destination"] })
        assertEquals(listOf("main_resumed", "main_resumed", "posted"), routes.map { it.fields["reason"] })
        assertEquals(listOf("t-1", "t-2", "t-bg"), routes.map { it.fields["transferId"] })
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
        val router = CompletionRouter({ true }, { error("A foreground result must not require notifications") }, diagnostics)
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
                NotificationPostResult.CHANNEL_UNAVAILABLE
            },
            diagnostics = diagnostics,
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
        val suppressed = diagnostics.recentEvents().single { it.opId == "op-cancel" }
        assertEquals("suppressed", suppressed.fields["destination"])
        assertEquals("background_cancelled", suppressed.fields["reason"])
    }

    @Test
    fun clipboardAndFileResultsShareTheSameFallbackAndAcknowledgementOrder() {
        var notification = NotificationPostResult.NOTIFICATIONS_DISABLED
        val router = CompletionRouter({ false }, { notification }, diagnostics)
        val clip = AppCompletion.Clipboard("op", "Laptop", ClipboardOutcome.Pushed)
        val file = AppCompletion.Files(sampleFailureEvent("file"))
        router.route(clip)
        router.route(file)
        notification = NotificationPostResult.POSTED
        router.route(clip.copy(opId = "posted"))
        assertEquals(listOf(clip, file), router.pendingForegroundEvents.value)
        assertEquals(listOf(clip, file), router.drain())
        assertTrue(router.pendingForegroundEvents.value.isEmpty())
    }

    @Test
    fun everyUnpostedResultExplainsTheFallbackWithoutRecordingContent() {
        val attempts = mapOf(
            NotificationPostResult.NOTIFICATIONS_DISABLED to "notifications_disabled",
            NotificationPostResult.CHANNEL_UNAVAILABLE to "channel_unavailable",
            NotificationPostResult.NO_CONTENT to "no_content",
            NotificationPostResult.FAILED to "failed",
        )
        val receipt = ClipboardReceipt.Received(RemoteClip.Text("private text"), ClipboardWriteResult.NEWER_CLIP)
        for ((result, reason) in attempts) {
            val router = CompletionRouter({ false }, { result }, diagnostics)
            val clip = AppCompletion.Clipboard("op-$reason", "private device", ClipboardOutcome.Reply(receipt))
            router.route(clip)
            assertEquals(listOf(clip), router.drain())
            val routed = diagnostics.recentEvents().single { it.opId == clip.opId }
            assertEquals("completion.routed", routed.event)
            assertEquals(mapOf("destination" to "foreground_queue", "reason" to reason), routed.fields)
        }
        assertFalse(diagnostics.exportBundleText().contains("private"))
    }

    @Test
    fun boundedQueuePrefersPendingCopiesAndAlwaysKeepsTheLatestResult() {
        val router = CompletionRouter({ false }, { NotificationPostResult.FAILED }, diagnostics, maxPendingEvents = 2)
        val pendingCopy = AppCompletion.Clipboard(
            "a", "Laptop", ClipboardOutcome.Reply(ClipboardReceipt.TextReference(ClipboardWriteResult.NEWER_CLIP, "preview")),
        )
        val second = pendingCopy.copy(opId = "b")
        val latest = AppCompletion.Files(sampleFailureEvent("latest"))
        router.route(pendingCopy)
        router.route(pendingCopy.copy(opId = "hint", result = ClipboardOutcome.Pushed))
        router.route(second)
        assertEquals(listOf(pendingCopy, second), router.pendingForegroundEvents.value)
        router.route(latest)
        assertEquals(listOf(second, latest), router.drain())
        val evictions = diagnostics.recentEvents().filter { it.event == "completion.evicted" }
        assertEquals(listOf("hint", "a"), evictions.map { it.opId })
        assertEquals(listOf("false", "true"), evictions.map { it.fields["pendingCopy"] })
        assertFalse(diagnostics.recentEvents().toString().contains("preview"))
    }

    @Test
    fun concurrentProducersAndDrainAccountForEachResultExactlyOnce() = runBlocking {
        val router = CompletionRouter({ true }, { error("unexpected notification") }, diagnostics, maxPendingEvents = 2)
        val ids = List(64) { "op-$it" }
        val drained = mutableListOf<AppCompletion>()
        coroutineScope {
            for (id in ids) {
                launch(Dispatchers.Default) { router.route(AppCompletion.Clipboard(id, "peer", ClipboardOutcome.Pushed)) }
            }
            launch(Dispatchers.Default) { drained += router.drain() }
        }
        drained += router.drain()
        val events = diagnostics.recentEvents()
        val routed = events.filter { it.event == "completion.routed" }.map { checkNotNull(it.opId) }
        val evicted = events.filter { it.event == "completion.evicted" }.map { checkNotNull(it.opId) }
        assertEquals(ids.sorted(), routed.sorted())
        assertEquals(ids.sorted(), (evicted + drained.map { checkNotNull(it.opId) }).sorted())
    }

    @Test
    fun backgroundResultsKeepTheOperationButNeverQueueLargeBodies() {
        val router = CompletionRouter({ false }, { NotificationPostResult.NOTIFICATIONS_DISABLED }, diagnostics)
        val write = ClipboardWriteResult.UNVERIFIED_CLIP
        fun incoming(text: String) = AppCompletion.Clipboard(
            "operation", "Laptop", ClipboardOutcome.Reply(ClipboardReceipt.Received(RemoteClip.Text(text), write)),
        )
        val large = incoming("?".repeat(100_000))
        val small = incoming("hello")
        router.route(large)
        router.route(small)
        val queued = router.drain()
        val reference = ClipboardReceipt.TextReference(write, "?".repeat(40) + "…")
        assertEquals(large.copy(result = ClipboardOutcome.Reply(reference)), queued.first())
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
