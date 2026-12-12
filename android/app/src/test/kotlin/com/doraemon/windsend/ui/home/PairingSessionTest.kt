package com.doraemon.windsend.ui.home

import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PairingSessionTest {
    private val endpoint = requireNotNull(DeviceEndpoint.parseOrNull("127.0.0.1", 6780))
    private val match = MatchOutcome("Desktop", "test-key", "test-cert", endpoint)

    @Test
    fun directMatchSurvivesReattachmentWithoutReplayingTheRequest() {
        val session = PairingSession(Dispatchers.Unconfined)
        session.selectMode(PairingMode.DIRECT)
        session.changeHost(endpoint.host)
        session.changePort("67x80")
        val result = CompletableDeferred<MatchOutcome>()
        var calls = 0
        var observedId: String? = null
        session.start(endpoint, "original", listOf("Desktop")) {
            calls++
            observedId = currentDiagnosticOpId()
            result.await()
        }
        session.start(endpoint, "duplicate", emptyList()) {
            calls++
            match
        }
        session.changeHost("other")
        session.selectMode(PairingMode.AUTO)
        assertEquals(PairingMode.DIRECT, session.mode)
        assertEquals("127.0.0.1", session.host)
        assertEquals("6780", session.portText)
        assertEquals(PairingAttempt.Running(endpoint.authority), session.attempt)
        result.complete(match)
        assertEquals(1, calls)
        assertEquals("original", observedId)
        assertEquals(PairingAttempt.Ready(match), session.attempt)
        assertEquals("Desktop (2)", session.pairedDeviceName)
        session.changePort("6781")
        assertEquals(PairingAttempt.Idle, session.attempt)
        session.close()
    }

    @Test
    fun retryReplacesFailureAndDismissCancelsDiscovery() {
        val session = PairingSession(Dispatchers.Unconfined)
        val failure = IOException("offline")
        session.start(null, "failed", emptyList()) { throw failure }
        assertEquals(PairingAttempt.Failed(failure, "failed"), session.attempt)
        var cancelled = false
        session.start(null, "retry", emptyList()) {
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        assertEquals(PairingAttempt.Running(null), session.attempt)
        session.close()
        assertTrue(cancelled)
    }
}
