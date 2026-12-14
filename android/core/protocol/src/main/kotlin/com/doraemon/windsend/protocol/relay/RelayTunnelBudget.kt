package com.doraemon.windsend.protocol.relay

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

enum class RelayTunnelPurpose { REQUIRED, EXPANSION }

/** Only a busy reply can start another attempt. All attempts and TLS share one recovery limit. */
internal class RelayTunnelBudget(timeoutMs: Int, startedNanos: Long) {
    private val attemptNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    private val tlsFloorNanos = minOf(attemptNanos, TimeUnit.MILLISECONDS.toNanos(TLS_WINDOW_MS))
    private val recoveryEnd = startedNanos + attemptNanos + minOf(attemptNanos, MAX_RECOVERY_NANOS)

    fun deadlineNanos(now: Long): Long = now + minOf(attemptNanos, remainingNanos(now))

    fun canRetryAfter(delayMs: Long, now: Long): Boolean =
        recoveryEnd - now > TimeUnit.MILLISECONDS.toNanos(delayMs)

    fun tlsTimeoutMs(attemptDeadline: Long, now: Long): Int {
        // A successful bridge is progress. Give the desktop time to answer even after a slow relay.
        val window = minOf(maxOf(attemptDeadline - now, tlsFloorNanos), remainingNanos(now))
        return TimeUnit.NANOSECONDS.toMillis(window).coerceAtLeast(1).toInt()
    }

    private fun remainingNanos(now: Long): Long {
        val remaining = recoveryEnd - now
        if (remaining <= 0) throw SocketTimeoutException("Relay recovery deadline exceeded")
        return remaining
    }

    private companion object {
        const val TLS_WINDOW_MS = 2_000L
        val MAX_RECOVERY_NANOS = TimeUnit.SECONDS.toNanos(5)
    }
}
