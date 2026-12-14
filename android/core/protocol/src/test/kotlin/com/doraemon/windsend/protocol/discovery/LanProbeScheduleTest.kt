package com.doraemon.windsend.protocol.discovery

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.RouteIdentity
import com.doraemon.windsend.protocol.transport.SocketRoute
import com.doraemon.windsend.protocol.transport.SocketRouteSelector
import com.doraemon.windsend.protocol.transport.TcpRoutes
import org.junit.jupiter.api.Test
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class LanProbeScheduleTest {
    private val schedule = LanProbeSchedule(
        LanProbePlan(listOf(NEARBY), listOf(FIRST_SUBNET, SECOND_SUBNET)),
        releaseAtNanos = 100L,
    )
    private val wifi = object : SocketRoute {
        override val name = "wifi"
        override fun bind(socket: Socket) = error("Scheduling must not open sockets")
        override suspend fun resolve(host: String) = error("Scheduling must not resolve hosts")
    }
    private val routes = TcpRoutes(SocketRouteSelector { _, _ -> RouteIdentity(wifi) })
    private fun plan(probe: ProbeCandidate) =
        requireNotNull(routes.plan(DeviceEndpoint(probe.ip), ConnectionMode.DIRECT))

    @Test
    fun `remaining wave waits for the lead while priority sockets are pending`() {
        assertEquals(NEARBY, schedule.next(0, false)?.ip)
        assertNull(schedule.next(99, true))
        assertEquals(100L, schedule.nextReleaseNanos)
        assertEquals(FIRST_SUBNET, schedule.next(100, true)?.ip)
        assertNull(schedule.nextReleaseNanos)
        assertEquals(SECOND_SUBNET, schedule.next(101, true)?.ip)
        assertFalse(schedule.hasPending)
    }

    @Test
    fun `a priority timeout gets one immediate fallback before early release`() {
        val primary = requireNotNull(schedule.next(0, false))
        val route = plan(primary)
        schedule.failed(primary, route, timedOut = true)
        val retry = requireNotNull(schedule.next(5, false))
        assertSame(route, retry.retryOf)
        assertEquals(NEARBY, retry.ip)
        assertNull(schedule.next(6, true))
        schedule.failed(retry, route, timedOut = false)
        assertEquals(FIRST_SUBNET, schedule.next(7, false)?.ip)
        assertNull(schedule.nextReleaseNanos)
    }

    @Test
    fun `a silent subnet cannot starve another subnet and a refused port retries promptly`() {
        val local = requireNotNull(schedule.next(0, false))
        schedule.failed(local, null, timedOut = true)
        val first = requireNotNull(schedule.next(1, false))
        schedule.failed(first, plan(first), timedOut = true)
        val second = requireNotNull(schedule.next(2, false))
        assertEquals(SECOND_SUBNET, second.ip)
        schedule.failed(second, plan(second), timedOut = false)
        assertEquals(SECOND_SUBNET, schedule.next(3, true)?.ip)
        assertTrue(schedule.hasPending)
        assertEquals(FIRST_SUBNET, schedule.next(4, true)?.ip)
        assertFalse(schedule.hasPending)
    }

    @Test
    fun `descriptor pressure preserves the candidate and its retry entitlement`() {
        val first = requireNotNull(schedule.next(0, false))
        schedule.retryAfterDrain(first)
        assertSame(first, schedule.next(1, false))
        schedule.failed(first, plan(first), timedOut = false)
        val retry = requireNotNull(schedule.next(2, false))
        schedule.retryAfterDrain(retry)
        assertSame(retry, schedule.next(100, false))
        assertEquals(FIRST_SUBNET, schedule.next(101, false)?.ip)
    }

    private companion object {
        const val NEARBY = "192.168.1.10"
        const val FIRST_SUBNET = "192.168.1.42"
        const val SECOND_SUBNET = "192.168.2.42"
    }
}
