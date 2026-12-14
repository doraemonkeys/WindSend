package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.relay.RelayTunnelPurpose.EXPANSION
import com.doraemon.windsend.protocol.relay.RelayTunnelPurpose.REQUIRED
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class RelayTunnelBudgetTest {
    private var elapsedMs = 0L
    private val budget = RelayTunnelBudget(ClientTimeouts.DEFAULT_RELAY_CONNECT_TIMEOUT_MS) {
        TimeUnit.MILLISECONDS.toNanos(elapsedMs)
    }

    @Test
    fun `only an in-time bridge can extend the ordinary five second window`() {
        val initial = budget.firstAttempt
        assertEquals(5_000, initial.remainingMillis())
        elapsedMs = 1_000
        assertEquals(4_000, budget.tlsDeadline(initial).remainingMillis())
        elapsedMs = 4_999
        val tls = budget.tlsDeadline(initial)
        assertEquals(2_000, tls.remainingMillis())
        elapsedMs = 5_000
        assertFailsWith<SocketTimeoutException> { budget.tlsDeadline(initial) }
        elapsedMs = 6_999
        assertEquals(0, tls.remainingMillis())
    }

    @Test
    fun `each busy retry stays within the original eight seconds including TLS`() {
        elapsedMs = 600
        assertEquals(5_000, budget.retryDeadline().remainingMillis())
        elapsedMs = 4_800
        assertEquals(500L, budget.retryDelayMillis(REQUIRED, 0))
        elapsedMs += 500
        val retry = budget.retryDeadline()
        assertEquals(2_700, retry.remainingMillis())
        elapsedMs = 7_500
        assertNull(budget.retryDelayMillis(REQUIRED, 1))
        assertEquals(500, budget.tlsDeadline(retry).remainingMillis())
        elapsedMs = 8_000
        assertFailsWith<SocketTimeoutException> { budget.retryDeadline() }
        assertFailsWith<SocketTimeoutException> { budget.tlsDeadline(retry) }
    }

    @Test
    fun `two quick retries followed by one desktop reconnect opportunity only for required tunnels`() {
        assertNull(budget.retryDelayMillis(EXPANSION, 0))
        assertEquals(500L, budget.retryDelayMillis(REQUIRED, 0))
        elapsedMs = 500
        assertEquals(500L, budget.retryDelayMillis(REQUIRED, 1))
        elapsedMs = 1_200
        assertEquals(1_800L, budget.retryDelayMillis(REQUIRED, 2))
        assertNull(budget.retryDelayMillis(REQUIRED, 3))
        elapsedMs = 3_001
        assertNull(budget.retryDelayMillis(REQUIRED, 2))
    }
}
