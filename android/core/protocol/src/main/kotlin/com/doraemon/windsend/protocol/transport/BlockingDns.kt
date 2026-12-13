package com.doraemon.windsend.protocol.transport

import kotlinx.coroutines.CompletableDeferred
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

fun interface HostResolver {
    suspend fun resolve(host: String, generation: Long): InetAddress
}

/**
 * In-flight lookups are shared within one network only. A caller's timeout detaches that waiter,
 * while the last waiter retires the lookup even if native DNS ignores thread interruption.
 * Direct handoff leaves capacity for unrelated names without queuing behind abandoned requests.
 */
class BlockingDns(
    private val lookup: (String) -> InetAddress = InetAddress::getByName,
) : HostResolver {
    private data class Key(val host: String, val network: Any)
    private class Lookup {
        val answer = CompletableDeferred<InetAddress>()
        lateinit var task: FutureTask<Unit>
        var waiters = 0
    }

    private val pending = mutableMapOf<Key, Lookup>()
    private val workers by lazy {
        ThreadPoolExecutor(
            0, MAX_WORKERS, IDLE_SECONDS, TimeUnit.SECONDS, SynchronousQueue(),
            { task -> Thread(task, "WindSend-DNS").apply { isDaemon = true } },
        )
    }

    override suspend fun resolve(host: String, generation: Long): InetAddress =
        resolveOnNetwork(host, generation) { lookup(host) }

    suspend fun resolveOnNetwork(host: String, network: Any, query: () -> InetAddress): InetAddress {
        val key = Key(host, network)
        val request = synchronized(pending) {
            pending.getOrPut(key) {
                val work = Lookup()
                work.task = FutureTask {
                    try {
                        work.answer.complete(query())
                    } catch (err: Throwable) {
                        work.answer.completeExceptionally(err)
                    }
                }
                try {
                    workers.execute(work.task)
                } catch (err: RejectedExecutionException) {
                    throw UnknownHostException("DNS resolver busy").apply { initCause(err) }
                }
                work
            }.also { it.waiters++ }
        }
        try {
            return request.answer.await()
        } finally {
            synchronized(pending) {
                if (--request.waiters == 0) {
                    pending.remove(key)
                    request.task.cancel(true)
                }
            }
        }
    }

    private companion object {
        // A large upload fans out to the same name. Reserve workers for distinct devices and
        // lingering native calls, without multiplying the limit by the number of transfer workers.
        const val MAX_WORKERS = 16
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
