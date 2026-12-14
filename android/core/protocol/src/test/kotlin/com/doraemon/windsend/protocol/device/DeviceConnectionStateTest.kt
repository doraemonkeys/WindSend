package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceConnectionStateTest {
    @Test
    fun `late direct and relay completions cannot displace the new network's observations`() {
        val state = DeviceConnectionState()
        state.recordDirectFailure(DiagnosticErrorKind.TIMEOUT, 100, 2)
        state.recordRelaySuccess(101, 2)
        state.recordDirectSuccess(102, 1)
        assertFalse(state.acceptRediscovery(1, VerifiedLanEndpoint(DeviceEndpoint("192.168.1.2"), 1)))
        state.recordRelayFailure(DiagnosticErrorKind.NETWORK_UNREACHABLE, 103, 1)
        assertTrue(state.shouldPreferRelayFirst(104, 2))
        assertFalse(state.shouldPreferRelayFirst(104, 1))

        state.recordDirectSuccess(105, 3)
        state.recordDirectFailure(DiagnosticErrorKind.TIMEOUT, 106, 2)
        state.recordRelaySuccess(107, 2)
        assertEquals(EndpointReachability.Reachable(105), state.directReachability)
        assertEquals(EndpointReachability.Unknown, state.relayReachability)
        assertFalse(state.shouldPreferRelayFirst(108, 3))
    }
}
