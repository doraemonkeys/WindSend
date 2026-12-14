package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.protocol.transport.ConnectionDeadline
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

enum class RelayTunnelPurpose { REQUIRED, EXPANSION }

/** Only DEVICE_BUSY can open another attempt. The recovery limit starts before the first dial. */
internal class RelayTunnelBudget(
    timeoutMs: Int,
    private val nowNanos: () -> Long,
) {
    private val started = nowNanos()
    private val attemptNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
    private val recoveryNanos = attemptNanos + minOf(attemptNanos, MAX_EXTRA_NANOS)
    val firstAttempt = ConnectionDeadline(started + attemptNanos, nowNanos)

    fun retryDelayMillis(purpose: RelayTunnelPurpose, retries: Int): Long? {
        if (purpose == RelayTunnelPurpose.EXPANSION) return null
        val elapsed = nowNanos() - started
        val delayMs = when {
            retries < QUICK_RETRIES -> QUICK_RETRY_MS
            // The desktop replenishes its idle bridge immediately, but backs off for 3s on failure.
            // Do not add a full backoff when network round trips already covered that interval.
            retries == QUICK_RETRIES -> DESKTOP_RECONNECT_MS - TimeUnit.NANOSECONDS.toMillis(elapsed)
            else -> return null
        }
        return delayMs.takeIf { it > 0 && TimeUnit.MILLISECONDS.toNanos(it) < recoveryNanos - elapsed }
    }

    fun retryDeadline(): ConnectionDeadline = cappedDeadline(nowNanos(), attemptNanos)

    fun tlsDeadline(attempt: ConnectionDeadline): ConnectionDeadline {
        val now = nowNanos()
        val left = attempt.expiresAtNanos - now
        if (left <= 0L) throw SocketTimeoutException("Relay bridge deadline exceeded")
        // Grant the floor only for a response received in time. Silence never buys a TLS window.
        return cappedDeadline(now, maxOf(left, minOf(attemptNanos, TLS_WINDOW_NANOS)))
    }

    private fun cappedDeadline(now: Long, requestedNanos: Long): ConnectionDeadline {
        val left = recoveryNanos - (now - started)
        if (left <= 0L) throw SocketTimeoutException("Relay recovery deadline exceeded")
        return ConnectionDeadline(now + minOf(left, requestedNanos), nowNanos)
    }

    private companion object {
        const val QUICK_RETRIES = 2
        const val QUICK_RETRY_MS = 500L
        const val DESKTOP_RECONNECT_MS = 3_000L
        val TLS_WINDOW_NANOS = TimeUnit.SECONDS.toNanos(2)
        val MAX_EXTRA_NANOS = TimeUnit.SECONDS.toNanos(3)
    }
}
