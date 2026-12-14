package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.protocol.client.ClientTimeouts
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelayTunnelBudgetTest {
    private fun ms(value: Long) = TimeUnit.MILLISECONDS.toNanos(value)
    private val budget = RelayTunnelBudget(ClientTimeouts.DEFAULT_RELAY_CONNECT_TIMEOUT_MS, startedNanos = 0)

    @Test
    fun `a busy retry gets at most one normal attempt and cannot restart the recovery clock`() {
        assertEquals(ms(5_000), budget.deadlineNanos(0))
        assertTrue(budget.canRetryAfter(500, ms(4_800)))
        assertEquals(ms(10_000), budget.deadlineNanos(ms(5_300)))
        assertEquals(ms(10_000), budget.deadlineNanos(ms(9_000)))
        assertFalse(budget.canRetryAfter(500, ms(9_500)))
        assertFailsWith<SocketTimeoutException> { budget.deadlineNanos(ms(10_000)) }
    }

    @Test
    fun `an accepted bridge retains its TLS window up to the recovery limit`() {
        assertEquals(4_000, budget.tlsTimeoutMs(ms(5_000), ms(1_000)))
        assertEquals(2_000, budget.tlsTimeoutMs(ms(5_000), ms(4_000)))
        assertEquals(500, budget.tlsTimeoutMs(ms(10_000), ms(9_500)))
        assertFailsWith<SocketTimeoutException> { budget.tlsTimeoutMs(ms(10_000), ms(10_000)) }
    }
}
