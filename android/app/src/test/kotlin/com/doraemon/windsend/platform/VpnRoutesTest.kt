package com.doraemon.windsend.platform

import com.doraemon.windsend.protocol.transfer.ConnectionMode.DIRECT
import com.doraemon.windsend.protocol.transfer.ConnectionMode.RELAY
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.net.InetAddress
import java.net.Socket

class VpnRoutesTest {
    private val local = TestLink(validatedInternet = false)
    private val wifi = TestLink()
    private val mobile = TestLink(cellular = true)
    private val routes = VpnRoutes(
        vpnActive = true,
        preferBypass = true,
        vpnOnCellular = false,
        networks = listOf(mobile, local, wifi),
    )

    @Test
    fun bothActiveVpnAndConsentAreRequired() {
        for (disabled in listOf(routes.copy(vpnActive = false), routes.copy(preferBypass = false))) {
            assertNull(disabled.preferredRoute(LAN_IP, DIRECT))
            assertNull(disabled.preferredRoute(RELAY_HOST, RELAY))
        }
    }

    @Test
    fun onlyOnLinkPrivateAddressesUseTheLanEvenWithoutInternet() {
        assertSame(local, routes.preferredRoute(LAN_IP, DIRECT))
        assertSame(local, routes.preferredRoute(LAN_IP, RELAY))
        for (host in listOf("192.168.1.234", "10.0.0.5", "127.0.0.1", "localhost", "desk.local", "fd00::1")) {
            assertNull(host, routes.preferredRoute(host, DIRECT))
            assertNull(host, routes.preferredRoute(host, RELAY))
        }
        assertNull(routes.preferredRoute(RELAY_HOST, DIRECT))
        assertNull(routes.copy(networks = listOf(mobile)).preferredRoute(LAN_IP, DIRECT))
    }

    @Test
    fun relayUsesValidatedInternetWithoutActivatingStandbyMobileData() {
        assertSame(wifi, routes.preferredRoute(RELAY_HOST, RELAY))
        assertSame(mobile, routes.copy(vpnOnCellular = true).preferredRoute(RELAY_HOST, RELAY))
        assertNull(routes.copy(networks = listOf(local, mobile)).preferredRoute(RELAY_HOST, RELAY))
        assertNull(routes.copy(networks = emptyList()).preferredRoute(RELAY_HOST, RELAY))
    }

    private class TestLink(
        override val cellular: Boolean = false,
        override val validatedInternet: Boolean = true,
    ) : PhysicalRoute {
        override val name = "test"
        override fun isOnLink(address: InetAddress) = address.hostAddress == LAN_IP
        override fun bind(socket: Socket) = error("selection must not open sockets")
        override fun resolve(host: String) = error("selection must not query DNS")
    }

    private companion object {
        const val LAN_IP = "192.168.0.10"
        const val RELAY_HOST = "relay.example"
    }
}
