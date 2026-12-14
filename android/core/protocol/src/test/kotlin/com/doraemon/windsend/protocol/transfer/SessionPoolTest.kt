package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.client.WindSendSession
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.AuthHeaderGenerator
import com.doraemon.windsend.protocol.tls.TransportConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SessionPoolTest {
    @Test
    fun `direct mode probes once, fans out in parallel, respects cap, and skips endConnection`() = runBlocking {
        val activeOpens = AtomicInteger(0)
        val peakConcurrentOpens = AtomicInteger(0)
        val createdTransports = CopyOnWriteArrayList<FakeTransportConnection>()
        val openPreferences = CopyOnWriteArrayList<ConnectionPreference>()

        val pool = SessionPool(
            connector = SessionConnector { request ->
                openPreferences.add((request as SessionRequest.Required).preference)
                val concurrent = activeOpens.incrementAndGet()
                peakConcurrentOpens.accumulateAndGet(concurrent, ::maxOf)
                delay(40)
                activeOpens.decrementAndGet()
                val transport = FakeTransportConnection()
                createdTransports.add(transport)
                OpenedSession(buildSession(transport), ConnectionMode.DIRECT)
            },
            maxDirectConnections = 3,
        )

        // 5 concurrent callers share 1 leader probe, then fan out up to cap=3.
        val jobs = (1..5).map {
            async(Dispatchers.Default) {
                val opened = pool.acquire()
                delay(60)
                pool.release(opened)
            }
        }
        jobs.awaitAll()

        val stats = pool.stats()
        assertEquals(ConnectionMode.DIRECT, stats.mode)
        assertEquals(3, stats.peakConnections)
        assertEquals(3, stats.totalCreated)
        assertEquals(2, stats.reusedCount)
        assertEquals(ConnectionPreference.AUTO, openPreferences.first())
        assertTrue(openPreferences.drop(1).all { it == ConnectionPreference.ONLY_DIRECT })
        assertTrue(peakConcurrentOpens.get() >= 2, "Expected parallel direct opens after probe")

        pool.close()
        assertTrue(createdTransports.all { it.closed.get() })
        assertTrue(createdTransports.all { it.writtenBytes().isEmpty() }, "Direct close must skip endConnection")
    }

    @Test
    fun `relay mode serializes creation, enforces relay cap, and sends endConnection on close`() = runBlocking {
        val activeOpens = AtomicInteger(0)
        val peakConcurrentOpens = AtomicInteger(0)
        val createdTransports = CopyOnWriteArrayList<FakeTransportConnection>()

        val pool = SessionPool(
            connector = SessionConnector {
                val concurrent = activeOpens.incrementAndGet()
                peakConcurrentOpens.accumulateAndGet(concurrent, ::maxOf)
                delay(35)
                activeOpens.decrementAndGet()
                val transport = FakeTransportConnection()
                createdTransports.add(transport)
                OpenedSession(buildSession(transport), ConnectionMode.RELAY)
            },
            maxDirectConnections = 8,
            maxRelayConnections = 2,
        )

        val jobs = (1..4).map {
            async(Dispatchers.Default) {
                val opened = pool.acquire()
                delay(50)
                pool.release(opened)
            }
        }
        jobs.awaitAll()

        val stats = pool.stats()
        assertEquals(ConnectionMode.RELAY, stats.mode)
        assertEquals(2, stats.peakConnections)
        assertEquals(2, stats.totalCreated)
        assertEquals(1, peakConcurrentOpens.get(), "Relay connections must be created serially")

        pool.close()
        assertEquals(2, createdTransports.size)
        for (transport in createdTransports) {
            assertTrue(transport.closed.get())
            val head = WireFrameCodec.readRequestHead(ByteArrayInputStream(transport.writtenBytes()))
            assertEquals(RouteAction.END_CONNECTION, head.action)
        }
    }

    @Test
    fun `probe failure propagates to all waiting followers without deadlocking`() = runBlocking {
        val attempts = AtomicInteger(0)
        val pool = SessionPool(
            connector = SessionConnector {
                attempts.incrementAndGet()
                delay(30)
                throw ProtocolException.Timeout("probe timed out")
            },
            maxDirectConnections = 4,
        )

        val results = (1..4).map {
            async(Dispatchers.Default) {
                runCatching { pool.acquire() }
            }
        }.awaitAll()

        assertEquals(1, attempts.get(), "Followers must share the leader's probe failure")
        for (res in results) {
            assertInstanceOf(ProtocolException.Timeout::class.java, res.exceptionOrNull())
        }
        pool.close()
    }

    @Test
    fun `discarding broken session and cancelling a waiter never leaks pool capacity`() = runBlocking {
        val created = AtomicInteger(0)
        val pool = SessionPool(
            connector = SessionConnector {
                created.incrementAndGet()
                OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.DIRECT)
            },
            maxDirectConnections = 1,
        )

        val first = pool.acquire()

        val cancelledWaiterStarted = CompletableDeferred<Unit>()
        val cancelledWaiter = launch(Dispatchers.Default) {
            cancelledWaiterStarted.complete(Unit)
            pool.acquire()
        }
        cancelledWaiterStarted.await()
        delay(20)
        cancelledWaiter.cancelAndJoin()

        val secondWaiter = async(Dispatchers.Default) {
            pool.acquire()
        }
        delay(20)

        // Discarding the broken first session must wake the surviving waiter cleanly.
        pool.discard(first)
        val replacement = secondWaiter.await()
        assertEquals(2, created.get())
        pool.release(replacement)
        pool.close()
    }

    @Test
    fun `discarding a broken relay session closes socket immediately without sending endConnection`() = runBlocking {
        val transport = FakeTransportConnection()
        val pool = SessionPool(
            connector = SessionConnector {
                OpenedSession(buildSession(transport), ConnectionMode.RELAY)
            },
            maxDirectConnections = 2,
            maxRelayConnections = 2,
        )

        val opened = pool.acquire()
        pool.discard(opened)

        assertTrue(transport.closed.get(), "Discarded relay session must close underlying socket")
        assertTrue(
            transport.writtenBytes().isEmpty(),
            "Discarding a broken relay session must skip endConnection frame writes",
        )
        pool.close()
    }

    @Test
    fun `relay scale-out DEVICE_BUSY degrades cleanly to reusing existing healthy session`() = runBlocking {
        val dialAttempts = AtomicInteger(0)
        val createdTransports = CopyOnWriteArrayList<FakeTransportConnection>()
        val pool = SessionPool(
            connector = SessionConnector {
                val attempt = dialAttempts.incrementAndGet()
                if (attempt == 1) {
                    val transport = FakeTransportConnection()
                    createdTransports.add(transport)
                    OpenedSession(buildSession(transport), ConnectionMode.RELAY)
                } else {
                    delay(25)
                    throw ProtocolException.RelayDeviceBusy("Only one desktop bridge ready")
                }
            },
            maxDirectConnections = 4,
            maxRelayConnections = 2,
        )

        // Worker 1 establishes relay session #1 and holds it while workers 2..4 contend.
        val first = pool.acquire()
        val followers = (1..3).map {
            async(Dispatchers.Default) {
                val acquired = pool.acquire()
                delay(15)
                pool.release(acquired)
            }
        }
        delay(60)
        pool.release(first)
        followers.awaitAll()

        val stats = pool.stats()
        assertEquals(ConnectionMode.RELAY, stats.mode)
        assertEquals(1, stats.totalCreated, "Only the initial healthy relay session should be created")
        assertEquals(1, stats.peakConnections, "A failed attempt never becomes an established channel")
        assertEquals(3, stats.reusedCount, "All contending workers must reuse session #1 after busy scale-out")
        assertEquals(2, dialAttempts.get(), "Pool must cap relay scale-out after DEVICE_BUSY instead of busy-looping")
        pool.close()
        assertEquals(1, createdTransports.size)
        assertTrue(createdTransports.single().closed.get())
    }

    @Test
    fun `a released relay serves waiters while expansion is still pending, then a timeout caps concurrency`() = runBlocking {
        val attempts = AtomicInteger()
        val releaseDial = CompletableDeferred<Unit>()
        val first = OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.RELAY)
        val pool = SessionPool(
            connector = SessionConnector {
                when (attempts.incrementAndGet()) {
                    1 -> first
                    2 -> {
                        releaseDial.await()
                        throw ProtocolException.Timeout("second channel timed out")
                    }
                    else -> error("Unexpected repeated expansion")
                }
            },
            maxDirectConnections = 4,
        )
        val held = pool.acquire()
        val expansion = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire() }
        val follower = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire() }
        try {
            pool.release(held)
            assertEquals(first, withTimeout(2_000) { follower.await() })
            releaseDial.complete(Unit)
            pool.release(first)
            assertEquals(first, expansion.await())
            assertEquals(2, attempts.get())
            pool.release(first)
        } finally {
            releaseDial.complete(Unit)
            pool.close()
        }
    }

    @Test
    fun `a failed expansion cannot hide authentication, cancellation or loss of the last channel`() = runBlocking {
        for (error in listOf(
            ProtocolException.RelayAuthFailed("rejected"),
            CancellationException("cancelled"),
            ProtocolException.Timeout("no remaining session"),
            ProtocolException.RelayDeviceBusy("no remaining session"),
        )) {
            val first = OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.RELAY)
            val finish = CompletableDeferred<Unit>()
            val attempts = AtomicInteger()
            val pool = SessionPool(
                connector = SessionConnector {
                    if (attempts.incrementAndGet() == 1) first else {
                        finish.await()
                        throw error
                    }
                },
                maxDirectConnections = 2,
            )
            val held = pool.acquire()
            val expansion = async(start = CoroutineStart.UNDISPATCHED) { runCatching { pool.acquire() } }
            if (error is ProtocolException.RelayDeviceBusy) pool.discard(held)
            if (error is ProtocolException.Timeout) held.session.close()
            finish.complete(Unit)
            assertEquals(error, withTimeout(2_000) { expansion.await() }.exceptionOrNull())
            if (error !is ProtocolException.RelayDeviceBusy) pool.release(held)
            pool.close()
        }
    }

    @Test
    fun `closing a pool during direct or relay connect leaves only the held session active`() = runBlocking {
        // 1. Direct connect race: one session active while second direct dial is in flight during close().
        val directDialStarted = CompletableDeferred<Unit>()
        val directDialRelease = CompletableDeferred<Unit>()
        val directCount = AtomicInteger(0)
        val directPool = SessionPool(
            connector = SessionConnector {
                val n = directCount.incrementAndGet()
                if (n == 2) {
                    directDialStarted.complete(Unit)
                    directDialRelease.await()
                }
                OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.DIRECT)
            },
            maxDirectConnections = 4,
        )
        val heldDirect = directPool.acquire()
        val racingDirect = async(Dispatchers.Default) {
            runCatching { directPool.acquire() }
        }
        directDialStarted.await()
        directPool.close()
        directDialRelease.complete(Unit)
        val directResult = racingDirect.await()
        assertTrue(directResult.exceptionOrNull() is CancellationException)
        assertEquals(
            1,
            directPool.stats().activeConnections,
            "Held direct session must remain counted (no double-decrement on close race)",
        )
        directPool.release(heldDirect)
        assertEquals(0, directPool.stats().activeConnections)

        // 2. Relay connect race: one session active while second relay dial is in flight during close().
        val relayDialStarted = CompletableDeferred<Unit>()
        val relayDialRelease = CompletableDeferred<Unit>()
        val relayCount = AtomicInteger(0)
        val relayPool = SessionPool(
            connector = SessionConnector {
                val n = relayCount.incrementAndGet()
                if (n == 2) {
                    relayDialStarted.complete(Unit)
                    relayDialRelease.await()
                }
                OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.RELAY)
            },
            maxDirectConnections = 4,
            maxRelayConnections = 2,
        )
        val heldRelay = relayPool.acquire()
        val racingRelay = async(Dispatchers.Default) {
            runCatching { relayPool.acquire() }
        }
        relayDialStarted.await()
        relayPool.close()
        relayDialRelease.complete(Unit)
        val relayResult = racingRelay.await()
        assertTrue(relayResult.exceptionOrNull() is CancellationException)
        assertEquals(
            1,
            relayPool.stats().activeConnections,
            "Held relay session must remain counted (no double-decrement on close race)",
        )
        relayPool.release(heldRelay)
        assertEquals(0, relayPool.stats().activeConnections)
    }

    @Test
    fun `closing pool bounds wedged relay endConnection write timeout inside NonCancellable`() = runBlocking {
        val writeBlocked = CompletableDeferred<Unit>()
        val closedLatch = java.util.concurrent.CountDownLatch(1)
        val wedgedTransport = object : TransportConnection {
            val closedFlag = AtomicBoolean(false)
            override val input: InputStream = ByteArrayInputStream(ByteArray(0))
            override val output: OutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    blockUntilClosed()
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    blockUntilClosed()
                }

                private fun blockUntilClosed() {
                    writeBlocked.complete(Unit)
                    closedLatch.await()
                    throw java.net.SocketException("Socket closed")
                }
            }
            override val peerCertificates: List<X509Certificate> = emptyList()
            override val sniHost: String = "relay.example"
            override fun setReadTimeoutMillis(timeoutMs: Int) = Unit
            override fun close() {
                closedFlag.set(true)
                closedLatch.countDown()
            }
        }

        val cipher = AesGcmCipher.fromHex(TEST_SECRET_HEX)
        val pool = SessionPool(
            connector = SessionConnector {
                OpenedSession(
                    WindSendSession(
                        connection = wedgedTransport,
                        localDeviceName = "Pixel-Test",
                        targetIp = "127.0.0.1",
                        cipher = cipher,
                        authGenerator = AuthHeaderGenerator(cipher),
                    ),
                    ConnectionMode.RELAY,
                )
            },
            maxDirectConnections = 2,
            maxRelayConnections = 2,
            relayEndTimeoutMs = 150,
        )

        val opened = pool.acquire()
        pool.release(opened)

        withTimeout(2_000L) {
            pool.close()
        }
        assertTrue(writeBlocked.isCompleted)
        assertTrue(wedgedTransport.closedFlag.get(), "Timed-out relay endConnection must close wedged socket")
    }

    @Test
    fun `cancelling initial probe leader wakes surviving follower to take over probe`() = runBlocking {
        val attempts = AtomicInteger(0)
        val leaderEntered = CompletableDeferred<Unit>()
        val pool = SessionPool(
            connector = SessionConnector {
                val n = attempts.incrementAndGet()
                if (n == 1) {
                    leaderEntered.complete(Unit)
                    delay(5_000L)
                }
                OpenedSession(buildSession(FakeTransportConnection()), ConnectionMode.DIRECT)
            },
            maxDirectConnections = 2,
        )

        val leader = launch(Dispatchers.Default) {
            pool.acquire()
        }
        leaderEntered.await()

        val follower = async(Dispatchers.Default) {
            pool.acquire()
        }
        delay(30L)
        leader.cancelAndJoin()

        val acquired = withTimeout(2_000L) { follower.await() }
        assertEquals(ConnectionMode.DIRECT, acquired.mode)
        assertEquals(2, attempts.get())
        pool.release(acquired)
        pool.close()
    }

    private fun buildSession(transport: FakeTransportConnection): WindSendSession {
        val cipher = AesGcmCipher.fromHex(TEST_SECRET_HEX)
        return WindSendSession(
            connection = transport,
            localDeviceName = "Pixel-Test",
            targetIp = "127.0.0.1",
            cipher = cipher,
            authGenerator = AuthHeaderGenerator(cipher),
        )
    }

    private class FakeTransportConnection : TransportConnection {
        private val outBuffer = ByteArrayOutputStream()
        val closed = AtomicBoolean(false)

        override val input: InputStream = ByteArrayInputStream(ByteArray(0))
        override val output: OutputStream = outBuffer
        override val peerCertificates: List<X509Certificate> = emptyList()
        override val sniHost: String = "127.0.0.1"

        override fun setReadTimeoutMillis(timeoutMs: Int) = Unit

        override fun close() {
            closed.set(true)
        }

        fun writtenBytes(): ByteArray = outBuffer.toByteArray()
    }

    companion object {
        private const val TEST_SECRET_HEX =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    }
}
