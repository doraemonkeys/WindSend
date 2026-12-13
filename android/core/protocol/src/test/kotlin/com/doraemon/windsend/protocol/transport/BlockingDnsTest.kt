package com.doraemon.windsend.protocol.transport

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BlockingDnsTest {
    @Test
    fun `same network shares a lookup and cancelling a waiter leaves followers alive`() = runBlocking {
        val count = AtomicInteger()
        val release = CountDownLatch(1)
        val dns = BlockingDns {
            count.incrementAndGet()
            check(release.await(5, TimeUnit.SECONDS))
            InetAddress.getLoopbackAddress()
        }
        fun request(generation: Long) = async(start = CoroutineStart.UNDISPATCHED) {
            dns.resolve("device.test", generation)
        }
        val leader = request(1)
        val followers = List(10) { request(1) }
        val nextNetwork = request(2)
        leader.cancelAndJoin()
        release.countDown()
        (followers + nextNetwork).forEach { assertTrue(it.await().isLoopbackAddress) }
        assertEquals(2, count.get())
    }

    @Test
    fun `four abandoned native queries cannot block an unrelated device`() = runBlocking {
        val started = CountDownLatch(4)
        val release = CountDownLatch(1)
        val dns = BlockingDns { name ->
            if (name.startsWith("slow")) {
                started.countDown()
                while (release.count > 0) {
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) break
                    } catch (_: InterruptedException) {
                        // The native resolver may ignore interruption even after all waiters leave.
                    }
                }
            }
            InetAddress.getLoopbackAddress()
        }
        try {
            val abandoned = List(4) { index ->
                async(start = CoroutineStart.UNDISPATCHED) { dns.resolve("slow$index", 1L) }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            abandoned.forEach { it.cancelAndJoin() }
            assertTrue(withTimeout(1000) { dns.resolve("fast", 1L) }.isLoopbackAddress)
        } finally {
            release.countDown()
        }
    }
}
