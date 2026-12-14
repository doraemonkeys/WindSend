package com.doraemon.windsend.platform

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.transfer.ConnectionMode.DIRECT
import com.doraemon.windsend.protocol.transfer.ConnectionMode.RELAY
import com.doraemon.windsend.protocol.transport.SocketRoute
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class VpnRoutesTest {
    private val subnet = LocalSubnet { it.hostAddress == LAN_IP }
    private val wifi = PhysicalLink(TestRoute("wifi"), LinkType.LAN, true, setOf(subnet))
    private val mobile = PhysicalLink(TestRoute("mobile"), LinkType.CELLULAR, true)
    private val vpn = DefaultNetwork(handle = 1, underlay = VpnTransportHint.LAN)
    private val routes = VpnRoutes(vpn, VpnRouting.LAN_AND_RELAY, mapOf(2L to mobile, 3L to wifi))

    @Test
    fun bothActiveVpnAndConsentAreRequired() {
        for (disabled in listOf(routes.copy(active = DefaultNetwork()), routes.copy(policy = VpnRouting.SYSTEM))) {
            assertNull(disabled.preferredRoute(LAN_IP, DIRECT))
            assertNull(disabled.preferredRoute(RELAY_HOST, RELAY))
        }
    }

    @Test
    fun lanConsentCannotChangeAnyRelayConnection() {
        val lanOnly = routes.copy(policy = VpnRouting.LAN_ONLY)
        assertSame(wifi.route, lanOnly.preferredRoute(LAN_IP, DIRECT))
        assertNull(lanOnly.preferredRoute(LAN_IP, RELAY))
        assertNull(lanOnly.preferredRoute(RELAY_HOST, RELAY))
    }

    @Test
    fun relayOnlyLeavesDiscoveryAndDirectConnectionsOnSystem() {
        val relayOnly = routes.copy(policy = VpnRouting.RELAY_ONLY)
        assertNull(relayOnly.preferredRoute(LAN_IP, DIRECT))
        assertSame(wifi.route, relayOnly.preferredRoute(RELAY_HOST, RELAY))
        assertSame(wifi.route, relayOnly.preferredRoute(LAN_IP, RELAY))
    }

    @Test
    fun onlyOnLinkPrivateAddressesUseTheLanEvenWithoutInternet() {
        val localOnly = routes.copy(links = mapOf(3L to wifi.copy(validatedInternet = false)))
        assertSame(wifi.route, localOnly.preferredRoute(LAN_IP, DIRECT))
        assertSame(wifi.route, localOnly.preferredRoute(LAN_IP, RELAY))
        assertNull(localOnly.preferredRoute(RELAY_HOST, RELAY))
        for (host in listOf("192.168.1.234", "10.0.0.5", "127.0.0.1", "localhost", "desk.local", "fd00::1")) {
            assertNull(host, routes.preferredRoute(host, DIRECT))
            assertNull(host, routes.preferredRoute(host, RELAY))
        }
        assertNull(routes.preferredRoute(RELAY_HOST, DIRECT))
        assertNull(routes.copy(links = mapOf(2L to mobile)).preferredRoute(LAN_IP, DIRECT))
    }

    @Test
    fun relayNeverGuessesTheUnderlyingTransportOrActivatesStandbyMobileData() {
        assertSame(wifi.route, routes.preferredRoute(RELAY_HOST, RELAY))
        val onMobile = routes.copy(active = vpn.copy(underlay = VpnTransportHint.CELLULAR))
        assertSame(mobile.route, onMobile.preferredRoute(RELAY_HOST, RELAY))
        assertNull(routes.copy(links = mapOf(2L to mobile)).preferredRoute(RELAY_HOST, RELAY))
        for (ambiguous in listOf(
            VpnTransportHint.classify(vpn = true, lan = true, cellular = true),
            VpnTransportHint.classify(vpn = true, lan = false, cellular = false),
        )) {
            val unclear = routes.copy(active = vpn.copy(underlay = ambiguous))
            assertNull(unclear.preferredRoute(RELAY_HOST, RELAY))
            assertSame(wifi.route, unclear.preferredRoute(LAN_IP, DIRECT))
        }
    }

    @Test
    fun overlappingNetworksAreIndependentOfCallbackOrder() {
        val ethernet = wifi.copy(route = TestRoute("ethernet"))
        for (links in listOf(mapOf(3L to wifi, 4L to ethernet), mapOf(4L to ethernet, 3L to wifi))) {
            val ambiguous = routes.copy(links = links)
            assertNull(ambiguous.preferredRoute(LAN_IP, DIRECT))
            assertNull(ambiguous.preferredRoute(RELAY_HOST, RELAY))
        }
    }

    @Test
    fun aColdShareCanStartBeforeCallbacksAndOnlyEligibleDialsWaitForLinks() = runBlocking {
        val routing = NetworkRouting(DiagnosticRecorder())
        val start = async(start = CoroutineStart.UNDISPATCHED) { routing.awaitInitialSnapshot() }
        assertFalse(start.isCompleted)
        // A direct-only share can dial before Android publishes its first network snapshot.
        assertNull(routing.readiness(LAN_IP, DIRECT))
        assertNull(routing.select(LAN_IP, DIRECT).physical)
        routing.updateDefault(vpn)
        start.await()
        fun ready(host: String, relay: Boolean = false) = async(start = CoroutineStart.UNDISPATCHED) {
            routing.readiness(host, if (relay) RELAY else DIRECT)?.invoke()
        }
        assertTrue(ready(LAN_IP).isCompleted)
        routing.updatePolicy(VpnRouting.LAN_ONLY)
        assertTrue(ready(RELAY_HOST, relay = true).isCompleted)
        assertTrue(ready("desktop.local").isCompleted)
        val waiting = ready(LAN_IP)
        assertFalse(waiting.isCompleted)
        routing.updateLink(2L, mobile)
        assertFalse(waiting.isCompleted)
        routing.updateLink(3L, wifi)
        waiting.await()
        assertTrue(ready(LAN_IP).isCompleted)
    }

    @Test
    fun standbyChangesLeaveLanFailuresCachedButReturningToAnotherWifiInvalidatesThem() {
        for (policy in VpnRouting.entries) {
            val routing = NetworkRouting(DiagnosticRecorder())
            routing.updatePolicy(policy)
            routing.updateDefault(vpn)
            routing.updateLink(3L, wifi)
            val snapshot = routing.snapshot()
            val direct = routing.select(LAN_IP, DIRECT)
            val relay = routing.select(RELAY_HOST, RELAY)
            routing.updateLink(2L, mobile)
            routing.updateLink(2L, mobile.copy(validatedInternet = false))
            routing.updateLink(2L, null)
            assertEquals(snapshot, routing.snapshot())
            assertEquals(relay, routing.select(RELAY_HOST, RELAY))
            routing.updateLink(3L, wifi.copy(validatedInternet = false))
            assertEquals(snapshot, routing.snapshot())
            assertEquals(direct, routing.select(LAN_IP, DIRECT))
            assertNull(routing.select(RELAY_HOST, RELAY).physical)
            routing.updateLink(3L, wifi)
            if (relay.physical != null) assertNotEquals(relay, routing.select(RELAY_HOST, RELAY))
            routing.updateLink(3L, null)
            routing.updateLink(4L, wifi)
            assertTrue(routing.snapshot().generation > snapshot.generation)
            if (direct.physical != null) assertNotEquals(direct, routing.select(LAN_IP, DIRECT))
        }
    }

    @Test
    fun firstLanMetadataOnSystemRouteKeepsEarlyObservationsButSwitchingLanInvalidatesThem() {
        val routing = NetworkRouting(DiagnosticRecorder())
        routing.updateDefault(vpn)
        val first = routing.select(LAN_IP, DIRECT)
        routing.updateLink(3L, wifi)
        assertEquals(first, routing.select(LAN_IP, DIRECT))
        routing.updateLink(3L, null)
        routing.updateLink(4L, wifi)
        assertNotEquals(first, routing.select(LAN_IP, DIRECT))
    }

    @Test
    fun wideningConsentForRelayPreservesTheDirectPath() {
        val routing = NetworkRouting(DiagnosticRecorder())
        routing.updateDefault(vpn)
        routing.updateLink(3L, wifi)
        routing.updatePolicy(VpnRouting.LAN_ONLY)
        val direct = routing.select(LAN_IP, DIRECT)
        val before = routing.snapshot()
        val originalRelay = routing.select(RELAY_HOST, RELAY)
        routing.updatePolicy(VpnRouting.LAN_AND_RELAY)
        assertEquals(before, routing.snapshot())
        assertEquals(direct, routing.select(LAN_IP, DIRECT))
        val relay = routing.select(RELAY_HOST, RELAY)
        assertEquals("wifi", relay.physical?.name)
        assertEquals(originalRelay.networkGeneration, relay.networkGeneration)
        assertNotEquals(originalRelay.routeRevision, relay.routeRevision)
        assertEquals(direct.networkGeneration, direct.routeRevision)
    }

    @Test
    fun policyRevocationAndVpnReconnectionDiscardPreviousRouteIdentities() {
        val routing = NetworkRouting(DiagnosticRecorder())
        routing.updateDefault(vpn)
        routing.updateLink(3L, wifi)
        routing.updatePolicy(VpnRouting.LAN_ONLY)
        val original = routing.select(LAN_IP, DIRECT)
        routing.updatePolicy(VpnRouting.SYSTEM)
        assertNull(routing.select(LAN_IP, DIRECT).physical)
        routing.updatePolicy(VpnRouting.LAN_ONLY)
        val enabled = routing.select(LAN_IP, DIRECT)
        assertNotEquals(original, enabled)
        routing.updateDefault(vpn.copy(handle = 5))
        routing.lostDefault(1)
        assertNotEquals(enabled, routing.select(LAN_IP, DIRECT))
        routing.lostDefault(5)
        assertNull(routing.select(LAN_IP, DIRECT).physical)
    }

    private class TestRoute(override val name: String) : SocketRoute {
        override fun bind(socket: Socket) = error("selection must not open sockets")
        override suspend fun resolve(host: String): InetAddress = error("selection must not query DNS")
    }

    private companion object {
        const val LAN_IP = "192.168.0.10"
        const val RELAY_HOST = "relay.example"
    }
}
