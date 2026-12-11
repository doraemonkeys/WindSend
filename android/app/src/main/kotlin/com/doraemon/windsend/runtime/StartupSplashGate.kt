package com.doraemon.windsend.runtime

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Release outcome for [StartupSplashGate], recorded in startup diagnostics when a cold start
 * briefly held the splash screen awaiting UI hydration.
 */
enum class SplashGateReleaseReason(val wireName: String) {
    ALREADY_HYDRATED("already_hydrated"),
    HYDRATED("hydrated"),
    TIMEOUT("timeout"),
}

/**
 * Bounded cold-start splash gate preventing a 1-frame blank or default-theme flash while
 * `AppSettingsStore` and `DeviceRepository` finish reading tiny local files off-main.
 *
 * High-frequency contract:
 * - Only waits on UI hydration (settings + device list), NEVER on network registration or I/O
 *   unrelated to frame 1.
 * - Immediately returns `false` on warm launches / recreations where stores are already hydrated.
 * - Enforces a strict [maxHoldMs] ceiling so slow storage can never stall cold start.
 */
class StartupSplashGate(
    private val isUiHydrated: () -> Boolean,
    private val nowNanos: () -> Long,
    private val maxHoldMs: Long = DEFAULT_MAX_HOLD_MS,
) {
    init {
        require(maxHoldMs >= 0L) { "maxHoldMs must be >= 0, got $maxHoldMs" }
    }

    private val createdAtNanos: Long = nowNanos()
    private val maxHoldNanos: Long = TimeUnit.MILLISECONDS.toNanos(maxHoldMs)
    private val releaseReasonRef = AtomicReference<SplashGateReleaseReason?>(
        if (isUiHydrated()) SplashGateReleaseReason.ALREADY_HYDRATED else null,
    )

    val initialWasHydrated: Boolean
        get() = releaseReasonRef.get() == SplashGateReleaseReason.ALREADY_HYDRATED

    val releaseReason: SplashGateReleaseReason?
        get() = releaseReasonRef.get()

    fun shouldKeepOnScreen(): Boolean {
        if (releaseReasonRef.get() != null) return false
        if (isUiHydrated()) {
            releaseReasonRef.compareAndSet(null, SplashGateReleaseReason.HYDRATED)
            return false
        }
        val elapsedNanos = (nowNanos() - createdAtNanos).coerceAtLeast(0L)
        if (elapsedNanos >= maxHoldNanos) {
            releaseReasonRef.compareAndSet(null, SplashGateReleaseReason.TIMEOUT)
            return false
        }
        return true
    }

    /**
     * Explicit timeout release invoked when a bounded coroutine timer (`withTimeoutOrNull`)
     * expires, preventing sub-millisecond clock jitter from deferring release past the next draw.
     */
    fun forceTimeoutRelease() {
        if (isUiHydrated()) {
            releaseReasonRef.compareAndSet(null, SplashGateReleaseReason.HYDRATED)
        } else {
            releaseReasonRef.compareAndSet(null, SplashGateReleaseReason.TIMEOUT)
        }
    }

    fun elapsedWaitMillis(): Long {
        return TimeUnit.NANOSECONDS.toMillis((nowNanos() - createdAtNanos).coerceAtLeast(0L))
    }

    companion object {
        const val DEFAULT_MAX_HOLD_MS: Long = 50L
    }
}
