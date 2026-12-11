package com.doraemon.windsend.share

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.SocketTimeoutException

class ShareCompanionTextDelivererTest {
    @Test
    fun skipsBlankCompanionTextWithoutInvokingTransportOrDiagnostics() = runBlocking {
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        var called = false

        val resultNull = ShareCompanionTextDeliverer.deliver(
            deviceId = "dev-1",
            companionText = null,
            opId = "op-1",
            source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
            diagnostics = diagnostics,
            sendText = { _, _ -> called = true },
        )
        val resultBlank = ShareCompanionTextDeliverer.deliver(
            deviceId = "dev-1",
            companionText = "   \n\t ",
            opId = "op-1",
            source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
            diagnostics = diagnostics,
            sendText = { _, _ -> called = true },
        )

        assertEquals(CompanionTextDeliveryResult.Skipped, resultNull)
        assertEquals(CompanionTextDeliveryResult.Skipped, resultBlank)
        assertFalse(called)
        assertTrue(diagnostics.recentEvents().isEmpty())
    }

    @Test
    fun propagatesDiagnosticOpIdOnSuccessfulDelivery() = runBlocking {
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        var observedOpId: String? = null
        var sentPair: Pair<String, String>? = null

        val result = ShareCompanionTextDeliverer.deliver(
            deviceId = "dev-1",
            companionText = "Photo caption",
            opId = "op-share-42",
            source = ShareCompanionTextDeliverer.SOURCE_BACKGROUND_HANDOFF,
            diagnostics = diagnostics,
            sendText = { deviceId, text ->
                observedOpId = currentDiagnosticOpId()
                sentPair = deviceId to text
            },
        )

        assertEquals(CompanionTextDeliveryResult.Delivered, result)
        assertEquals("op-share-42", observedOpId)
        assertEquals("dev-1" to "Photo caption", sentPair)
        assertTrue(diagnostics.recentEvents().isEmpty())
    }

    @Test
    fun recordsPrivacySafeDiagnosticTraceWhenDeliveryFails() = runBlocking {
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        val secretCaption = "SENSITIVE_CAPTION_TOKEN_987654"

        val result = ShareCompanionTextDeliverer.deliver(
            deviceId = "dev-9",
            companionText = secretCaption,
            opId = "op-share-99",
            source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
            diagnostics = diagnostics,
            sendText = { _, _ -> throw SocketTimeoutException("read timed out") },
        )

        assertTrue(result is CompanionTextDeliveryResult.Failed)
        val failed = result as CompanionTextDeliveryResult.Failed
        assertEquals(DiagnosticErrorKind.TIMEOUT, failed.errorKind)

        val events = diagnostics.recentEvents(query = "share.companion_text.failed")
        assertEquals(1, events.size)
        val event = events.first()
        assertEquals(DiagnosticLevel.WARN, event.level)
        assertEquals(DiagnosticStage.SHARE, event.stage)
        assertEquals("op-share-99", event.opId)
        assertEquals("dev-9", event.deviceId)
        assertEquals(DiagnosticErrorKind.TIMEOUT, event.errorKind)
        assertEquals(ShareCompanionTextDeliverer.SOURCE_FOREGROUND, event.fields["source"])
        assertEquals(secretCaption.length.toString(), event.fields["textLength"])
        assertFalse("Diagnostic event must never leak raw companion text", event.toString().contains(secretCaption))
    }

    @Test
    fun rethrowsCancellationExceptionWithoutRecordingFailure() = runBlocking {
        val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
        try {
            ShareCompanionTextDeliverer.deliver(
                deviceId = "dev-1",
                companionText = "caption",
                opId = "op-cancel",
                source = ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
                diagnostics = diagnostics,
                sendText = { _, _ -> throw CancellationException("sheet closed") },
            )
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // Expected structured concurrency behavior.
        }
        assertTrue(diagnostics.recentEvents().isEmpty())
    }
}
