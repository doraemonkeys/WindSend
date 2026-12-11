package com.doraemon.windsend.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class StartupSplashGateTest {
    @Test
    fun alreadyHydratedReleasesImmediatelyWithoutHolding() {
        var nowNanos = 1_000_000L
        val gate = StartupSplashGate(
            isUiHydrated = { true },
            nowNanos = { nowNanos },
            maxHoldMs = 50L,
        )

        assertTrue(gate.initialWasHydrated)
        assertEquals(SplashGateReleaseReason.ALREADY_HYDRATED, gate.releaseReason)
        assertFalse(gate.shouldKeepOnScreen())
    }

    @Test
    fun holdsUntilUiHydratesWithinBudgetThenStaysReleased() {
        var hydrated = false
        var nowNanos = 10_000_000L
        val gate = StartupSplashGate(
            isUiHydrated = { hydrated },
            nowNanos = { nowNanos },
            maxHoldMs = 50L,
        )

        assertFalse(gate.initialWasHydrated)
        assertNull(gate.releaseReason)
        assertTrue(gate.shouldKeepOnScreen())

        nowNanos += TimeUnit.MILLISECONDS.toNanos(12L)
        assertTrue(gate.shouldKeepOnScreen())

        hydrated = true
        assertFalse(gate.shouldKeepOnScreen())
        assertEquals(SplashGateReleaseReason.HYDRATED, gate.releaseReason)
        assertEquals(12L, gate.elapsedWaitMillis())

        // Once released, never re-engages even if queried again.
        hydrated = false
        assertFalse(gate.shouldKeepOnScreen())
    }

    @Test
    fun releasesOnHardTimeoutCapWhenHydrationStalls() {
        var nowNanos = 5_000_000L
        val gate = StartupSplashGate(
            isUiHydrated = { false },
            nowNanos = { nowNanos },
            maxHoldMs = 50L,
        )

        nowNanos += TimeUnit.MILLISECONDS.toNanos(49L)
        assertTrue(gate.shouldKeepOnScreen())

        nowNanos += TimeUnit.MILLISECONDS.toNanos(1L)
        assertFalse(gate.shouldKeepOnScreen())
        assertEquals(SplashGateReleaseReason.TIMEOUT, gate.releaseReason)
        assertEquals(50L, gate.elapsedWaitMillis())
    }

    @Test
    fun forceTimeoutReleaseHandlesSubMillisecondTimerJitterCleanly() {
        var nowNanos = 5_000_000L
        var hydrated = false
        val gate = StartupSplashGate(
            isUiHydrated = { hydrated },
            nowNanos = { nowNanos },
            maxHoldMs = 50L,
        )

        // Simulate Handler/coroutine timer firing 0.5ms before wall-clock 50ms.
        nowNanos += TimeUnit.MILLISECONDS.toNanos(49L) + 500_000L
        assertTrue(gate.shouldKeepOnScreen())

        gate.forceTimeoutRelease()
        assertFalse(gate.shouldKeepOnScreen())
        assertEquals(SplashGateReleaseReason.TIMEOUT, gate.releaseReason)

        // If hydration actually finished right as timeout ran, records HYDRATED.
        val gate2 = StartupSplashGate(
            isUiHydrated = { hydrated },
            nowNanos = { nowNanos },
            maxHoldMs = 50L,
        )
        hydrated = true
        gate2.forceTimeoutRelease()
        assertFalse(gate2.shouldKeepOnScreen())
        assertEquals(SplashGateReleaseReason.HYDRATED, gate2.releaseReason)
    }
}
