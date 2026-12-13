package com.doraemon.windsend.protocol.transport

import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * A native getByName may ignore interruption. Bound outstanding work and let cancellation
 * detach the waiter immediately. Separate instances keep a slow VPN alternative from occupying
 * every worker needed by the system fallback.
 */
class BlockingDns {
    private val workers by lazy {
        ThreadPoolExecutor(
            MAX_WORKERS, MAX_WORKERS, IDLE_SECONDS, TimeUnit.SECONDS, ArrayBlockingQueue(MAX_QUEUED),
            { task -> Thread(task, "WindSend-DNS").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }
    }

    suspend fun resolve(lookup: () -> InetAddress): InetAddress = suspendCancellableCoroutine { continuation ->
        val task = FutureTask {
            if (continuation.isActive) continuation.resumeWith(runCatching(lookup))
        }
        continuation.invokeOnCancellation {
            task.cancel(true)
            workers.remove(task)
        }
        try {
            if (continuation.isActive) workers.execute(task)
        } catch (err: RejectedExecutionException) {
            continuation.resumeWithException(UnknownHostException("DNS resolver busy").apply { initCause(err) })
        }
    }

    private companion object {
        const val MAX_WORKERS = 4
        const val MAX_QUEUED = 32
        const val IDLE_SECONDS = 30L
    }
}

/** Only literal addresses can skip the resolver selected for a network. */
internal fun numericAddress(host: String): InetAddress? {
    if (':' in host) return InetAddress.getByName(host)
    if (host.any { it !in '0'..'9' && it != '.' }) return null
    val parts = host.split('.')
    if (parts.size != 4) return null
    val address = ByteArray(4)
    for (index in parts.indices) {
        val octet = parts[index].toIntOrNull() ?: return null
        if (octet !in 0..255) return null
        address[index] = octet.toByte()
    }
    return InetAddress.getByAddress(address)
}
