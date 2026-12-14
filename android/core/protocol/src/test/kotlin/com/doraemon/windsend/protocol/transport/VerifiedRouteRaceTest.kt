package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode.RELAY
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class VerifiedRouteRaceTest {
    private val clock = TestCoroutineScheduler()
    private val dispatcher = StandardTestDispatcher(clock)
    private val local = InetAddress.getByName("127.0.0.1")
    private val handoffs = mutableListOf<Socket>()
    private val bindings = mutableListOf<Socket>()
    private val lookups = mutableListOf<Pair<Path, Long>>()
    private var allowPhysical = true
    private var onBind: () -> Unit = {}
    private var physicalDns: suspend () -> InetAddress = { local }
    private var systemDns: suspend () -> InetAddress = { local }

    private val wifi = object : SocketRoute {
        override val name = "wifi"
        override fun bind(socket: Socket) {
            bindings.add(socket)
            onBind()
        }
        override suspend fun resolve(host: String): InetAddress {
            lookups.add(Path.PHYSICAL to clock.currentTime)
            return physicalDns()
        }
    }
    private val routes = TcpRoutes(SocketRouteSelector { _, _ ->
        if (allowPhysical) RouteIdentity(wifi, 3, 9) else RouteIdentity(null, 4, 10)
    }, ::nowNanos)
    private val diagnostics = DiagnosticRecorder()
    private val dialer = TcpDialer(
        routes, diagnostics,
        systemDns = HostResolver { _, _ ->
            lookups.add(Path.SYSTEM to clock.currentTime)
            systemDns()
        },
        dialDispatcher = dispatcher,
    )

    private fun nowNanos() = TimeUnit.MILLISECONDS.toNanos(clock.currentTime)

    // The deadline and both DNS waits share virtual time. Only the winning TCP connect uses loopback.
    private fun withVerifiedRoute(
        first: Path,
        block: suspend TestScope.(DeviceEndpoint) -> Unit,
    ) = runTest(dispatcher) {
        ServerSocket(0, 4, local).use { server ->
            val endpoint = DeviceEndpoint("relay.example", server.localPort)
            routes.record(requireNotNull(routes.plan(endpoint, RELAY)), first, RouteOutcome.VERIFIED)
            block(endpoint)
        }
    }

    private suspend fun connect(endpoint: DeviceEndpoint, budgetMs: Long) =
        dialer.dialForTest(endpoint, RELAY, ConnectionDeadline.after(budgetMs, ::nowNanos), trackSocket = handoffs::add)

    @Test
    fun `a silent verified physical route yields one socket and only verification changes preference`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            physicalDns = { awaitCancellation() }
            val tcp = connect(endpoint, 2_000)
            tcp.verification.verify {
                tcp.value.use { socket ->
                    assertSame(socket, handoffs.single())
                    assertTrue(bindings.single().isClosed)
                    val original = requireNotNull(routes.plan(endpoint, RELAY))
                    assertTrue(original.verified && original.first == Path.PHYSICAL)
                }
            }
            assertTrue(routes.plan(endpoint, RELAY)!!.systemFirst)
            assertEquals(listOf(Path.PHYSICAL to 0L, Path.SYSTEM to 1_000L), lookups)
        }

    @Test
    fun `a slow proven resolver keeps its lead over an instant unverified answer`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            physicalDns = {
                delay(950)
                local
            }
            connect(endpoint, 1_600).value.use { socket ->
                // A TCP-only winner would discard the socket for the known peer before verification.
                assertSame(bindings.single(), socket)
                assertSame(socket, handoffs.single())
            }
            assertEquals(listOf(Path.PHYSICAL to 0L), lookups)
            assertTrue(diagnostics.recentEvents().isEmpty())
        }

    @Test
    fun `a verified connection can still win after the other resolver has started`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            physicalDns = {
                delay(1_100)
                local
            }
            systemDns = { awaitCancellation() }
            connect(endpoint, 1_600).value.use { socket ->
                assertSame(bindings.single(), socket)
                assertSame(socket, handoffs.single())
                assertFalse(socket.isClosed)
            }
            assertEquals(listOf(Path.PHYSICAL to 0L, Path.SYSTEM to 1_000L), lookups)
            val event = diagnostics.recentEvents().single()
            assertEquals(DiagnosticLevel.INFO, event.level)
            assertEquals("tcp.network.connected", event.event)
            assertFalse(event.opId.isNullOrBlank())
            assertEquals("VERIFIED_CACHE", event.fields["firstSource"])
            assertEquals("PHYSICAL", event.fields["first"])
            assertEquals("FIRST_PENDING", event.fields["fallbackReason"])
            assertEquals("600", event.fields["remainingMsAtFallback"])
            assertEquals("PHYSICAL", event.fields["selected"])
            assertEquals("wifi", event.fields["selectedNetwork"])
        }

    @Test
    fun `an explicit failure starts the alternative immediately and evicts a failed preference`() =
        withVerifiedRoute(Path.SYSTEM) { endpoint ->
            systemDns = { throw SocketException("link lost") }
            connect(endpoint, 5_000).value.use { assertSame(it, bindings.single()) }
            assertEquals(listOf(Path.SYSTEM to 0L, Path.PHYSICAL to 0L), lookups)
            assertFalse(routes.plan(endpoint, RELAY)!!.verified)
        }

    @Test
    fun `both pending lookups end at the original deadline`() = withVerifiedRoute(Path.PHYSICAL) { endpoint ->
        physicalDns = { awaitCancellation() }
        systemDns = { awaitCancellation() }
        assertFailsWith<SocketTimeoutException> { connect(endpoint, 600) }
        assertEquals(600L, clock.currentTime)
        assertEquals(listOf(Path.PHYSICAL to 0L, Path.SYSTEM to 450L), lookups)
        assertTrue(bindings.single().isClosed && handoffs.isEmpty())
        val event = diagnostics.recentEvents().single()
        assertEquals("tcp.network.failed", event.event)
        assertEquals("FIRST_PENDING", event.fields["fallbackReason"])
        assertEquals("150", event.fields["remainingMsAtFallback"])
        assertEquals("SocketTimeoutException", event.fields["errorType"])
        assertFalse("selected" in event.fields)
    }

    @Test
    fun `a relay deadline interrupting the race preserves the fallback context without naming a winner`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            physicalDns = { awaitCancellation() }
            systemDns = { awaitCancellation() }
            val deadline = ConnectionDeadline.after(600, ::nowNanos)
            assertFailsWith<SocketTimeoutException> {
                deadline.withSocketDeadline(dispatcher) { track ->
                    dialer.dialForTest(endpoint, RELAY, deadline, trackSocket = track)
                }
            }
            val event = diagnostics.recentEvents().single()
            assertEquals(DiagnosticLevel.INFO, event.level)
            assertEquals("tcp.network.interrupted", event.event)
            assertEquals("TIMEOUT", event.fields["reason"])
            assertEquals("150", event.fields["remainingMsAtFallback"])
            assertFalse("selected" in event.fields)
        }

    @Test
    fun `revocation during bind prevents a new network DNS request`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            onBind = { allowPhysical = false }
            connect(endpoint, 2_000).value.use { assertSame(it, handoffs.single()) }
            assertEquals(listOf(Path.SYSTEM to 0L), lookups)
            assertTrue(bindings.single().isClosed)
            val fields = diagnostics.recentEvents().single().fields
            assertEquals("wifi", fields["plannedPhysicalNetwork"])
            assertEquals("3", fields["plannedNetworkGeneration"])
            assertEquals("9", fields["plannedRouteRevision"])
            assertEquals("SYSTEM", fields["selected"])
            assertEquals("system", fields["selectedNetwork"])
            assertEquals("4", fields["selectedNetworkGeneration"])
            assertEquals("10", fields["selectedRouteRevision"])
        }

    @Test
    fun `revocation before the delayed backup leaves the in-flight system connection alone`() =
        withVerifiedRoute(Path.SYSTEM) { endpoint ->
            systemDns = {
                delay(100)
                allowPhysical = false
                delay(1_600)
                local
            }
            connect(endpoint, 2_000).value.use { assertSame(it, handoffs.single()) }
            assertTrue(bindings.isEmpty())
            assertEquals(listOf(Path.SYSTEM to 0L), lookups)
        }

    @Test
    fun `cancellation during a verified race closes both attempts without evicting the preference`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            val started = CompletableDeferred<Unit>()
            physicalDns = { awaitCancellation() }
            systemDns = {
                started.complete(Unit)
                awaitCancellation()
            }
            val pending = async { connect(endpoint, 2_000) }
            started.await()
            pending.cancelAndJoin()
            assertTrue(diagnostics.recentEvents().isEmpty())
            assertTrue(bindings.single().isClosed && handoffs.isEmpty())
            assertTrue(routes.plan(endpoint, RELAY)!!.verified)
        }

    @Test
    fun `repeated physical verifications refresh its lead across the initial ttl while idle expiry still applies`() =
        withVerifiedRoute(Path.PHYSICAL) { endpoint ->
            physicalDns = {
                delay(450)
                local
            }
            delay(29_500)
            connect(endpoint, 2_000).let { tcp ->
                tcp.verification.verify {
                    tcp.value.use { assertSame(bindings.last(), it) }
                }
            }
            delay(150)
            assertTrue(routes.plan(endpoint, RELAY)!!.verified)
            connect(endpoint, 2_000).let { tcp ->
                tcp.verification.verify {
                    tcp.value.use { assertSame(bindings.last(), it) }
                }
            }
            assertEquals(listOf(Path.PHYSICAL to 29_500L, Path.PHYSICAL to 30_100L), lookups)
            assertTrue(diagnostics.recentEvents().isEmpty())

            delay(30_000)
            assertFalse(routes.plan(endpoint, RELAY)!!.verified)
            connect(endpoint, 2_000).value.use { socket ->
                assertSame(handoffs.last(), socket)
                assertTrue(bindings.last().isClosed)
            }
            assertEquals(listOf(Path.PHYSICAL to 60_550L, Path.SYSTEM to 60_800L), lookups.takeLast(2))
        }

    @Test
    fun `repeated system verifications still yield back to a recovered physical route after cooldown`() =
        withVerifiedRoute(Path.SYSTEM) { endpoint ->
            delay(29_500)
            connect(endpoint, 2_000).let { tcp ->
                tcp.verification.verify {
                    tcp.value.use { assertSame(handoffs.single(), it) }
                }
            }
            assertTrue(bindings.isEmpty())

            delay(600)
            val expired = requireNotNull(routes.plan(endpoint, RELAY))
            assertFalse(expired.systemFirst)
            assertFalse(expired.verified)

            connect(endpoint, 2_000).let { tcp ->
                tcp.verification.verify {
                    tcp.value.use { assertSame(bindings.single(), it) }
                }
            }
            val recovered = requireNotNull(routes.plan(endpoint, RELAY))
            assertTrue(recovered.verified && !recovered.systemFirst)
            assertEquals(listOf(Path.SYSTEM to 29_500L, Path.PHYSICAL to 30_100L), lookups)
        }
}
