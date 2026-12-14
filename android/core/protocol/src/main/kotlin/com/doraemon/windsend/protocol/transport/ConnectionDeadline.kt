package com.doraemon.windsend.protocol.transport

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/** An absolute end and its monotonic time source travel together through DNS, TCP and TLS. */
class ConnectionDeadline internal constructor(
    internal val expiresAtNanos: Long,
    private val nowNanos: () -> Long,
) {
    fun remainingMillis(): Int {
        val nanos = expiresAtNanos - nowNanos()
        if (nanos <= 0) return 0
        // Socket APIs interpret zero as infinite. Round the final fraction up until expiry.
        return (TimeUnit.NANOSECONDS.toMillis(nanos - 1) + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    internal fun requireMillis(message: String): Int = remainingMillis().also {
        if (it == 0) throw SocketTimeoutException(message)
    }

    internal companion object {
        fun after(timeoutMs: Long, nowNanos: () -> Long = System::nanoTime): ConnectionDeadline {
            require(timeoutMs > 0)
            return ConnectionDeadline(nowNanos() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), nowNanos)
        }
    }
}
