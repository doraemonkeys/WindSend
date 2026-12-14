package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.protocol.relay.RelayTransportConnector
import com.doraemon.windsend.protocol.relay.RelayTunnelPurpose
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.RouteAttempt
import com.doraemon.windsend.protocol.transport.RouteIdentity
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class TransportRouterTest {
    @Test
    fun `classifies private LAN vs public DDNS hosts accurately`() {
        assertTrue(LanAddressClassifier.isPrivateLanHost("192.168.1.10"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("10.0.0.8"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("172.16.4.2"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("169.254.1.9"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("desktop.local"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("[fe80::1]"))
        assertTrue(LanAddressClassifier.isPrivateLanHost("fd12:3456::1"))

        assertFalse(LanAddressClassifier.isPrivateLanHost("8.8.8.8"))
        assertFalse(LanAddressClassifier.isPrivateLanHost("home.example.com"))
        assertFalse(LanAddressClassifier.isPrivateLanHost("172.32.0.1"))
    }

    @Test
    fun `protects high-frequency LAN via network-generation invalidation, bounded TTL, large-transfer direct-first, and cellular fast-skip`() =
        runBlocking {
            val nowMs = AtomicLong(10_000L)
            val clock = object : DiagnosticClock {
                override fun epochMillis(): Long = nowMs.get()
                override fun monotonicNanos(): Long = nowMs.get() * 1_000_000L
            }
            val networkRef = AtomicReference(NetworkSnapshot(generation = 1L, hasLanTransport = true))
            val directShouldSucceed = AtomicBoolean(false)
            val directCalls = AtomicInteger(0)
            val relayCalls = AtomicInteger(0)
            val fallbackHookCalls = AtomicInteger(0)

            // A cold VPN may publish its first LAN paths while the dialer waits for readiness.
            val firstLink = NetworkSnapshot(generation = 10L, hasLanTransport = true)
            val directFactory = object : TlsConnectionFactory {
                override suspend fun connect(
                    endpoint: DeviceEndpoint,
                    trustPolicy: TlsTrustPolicy,
                    connectTimeoutMs: Int,
                    attempt: RouteAttempt,
                ): TransportConnection {
                    if (directCalls.incrementAndGet() == 1) networkRef.set(firstLink)
                    attempt.selected(RouteIdentity(null, networkRef.get().generation))
                    if (!directShouldSucceed.get()) {
                        throw ProtocolException.Timeout("direct timeout")
                    }
                    return dummyConnection()
                }
            }
            val relayConnector = object : RelayTransportConnector {
                override suspend fun pingRelay(
                    relayEndpoint: DeviceEndpoint,
                    relaySecretKey: String?,
                    cachedKdf: RelayKdfCache?,
                    timeoutMs: Int,
                    onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit,
                ) = RelayPingResult(cachedKdf)

                override suspend fun openRelayTunnel(
                    profile: DeviceProfile,
                    attempt: RouteAttempt,
                    timeoutMs: Int,
                    purpose: RelayTunnelPurpose,
                    onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit,
                ): TransportConnection {
                    relayCalls.incrementAndGet()
                    return dummyConnection()
                }
            }

            val router = TransportRouter(
                directConnector = directFactory,
                relayConnector = relayConnector,
                runtimeRegistry = DeviceRuntimeRegistry(),
                networkEnvironment = NetworkEnvironmentProvider { networkRef.get() },
                diagnostics = DiagnosticRecorder(),
                diagnosticClock = clock,
                directFailureTtlMs = 45_000L,
            )

            val profile = DeviceProfile(
                id = "dev-home",
                name = "HomePC",
                ip = "192.168.1.20",
                secretKeyHex = MockWindSendTlsServer.DEFAULT_SECRET_KEY_HEX,
                trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----",
                autoSelect = true,
                enableRelay = true,
                relayServerAddress = "relay.example.com:6778",
            )

            // 1. On Wi-Fi after initial link readiness: direct fails -> falls back to relay + fires async LAN rediscovery hook.
            val first = router.openSession(
                profile = profile,
                localDeviceName = "Pixel",
                onDirectFallbackToRelay = { fallbackHookCalls.incrementAndGet() },
            )
            assertEquals(ConnectionMode.RELAY, first.mode)
            assertEquals(1, directCalls.get())
            assertEquals(1, relayCalls.get())
            assertEquals(1, fallbackHookCalls.get())

            // 2. Rapid 2nd tap within 45s on same Wi-Fi: skips 2s direct timeout and uses relay first!
            nowMs.addAndGet(5_000L)
            val second = router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(ConnectionMode.RELAY, second.mode)
            assertEquals(1, directCalls.get(), "Should not re-pay 2s direct timeout within TTL on same network")
            assertEquals(2, relayCalls.get())

            // 3. Large transfer (`preferDirectFirst = true`) ALWAYS probes Direct LAN even inside TTL!
            directShouldSucceed.set(true)
            val largeTransfer = router.openSession(
                profile = profile,
                localDeviceName = "Pixel",
                preferDirectFirst = true,
            )
            assertEquals(ConnectionMode.DIRECT, largeTransfer.mode)
            assertEquals(2, directCalls.get())
            assertEquals(2, relayCalls.get())

            // 4. Direct fails again, then user switches to a new Wi-Fi (gen 2) -> sticky relay INVALIDATED immediately!
            directShouldSucceed.set(false)
            router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(3, directCalls.get())
            assertEquals(3, relayCalls.get())

            directShouldSucceed.set(true)
            networkRef.set(NetworkSnapshot(generation = 2L, hasLanTransport = true))
            val returnedHome = router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(ConnectionMode.DIRECT, returnedHome.mode)
            assertEquals(4, directCalls.get(), "Returning to home Wi-Fi must immediately try Direct LAN first")
            assertEquals(3, relayCalls.get())

            // 5. Same network, TTL expired (>45s) -> re-probes Direct LAN instead of sticking to relay forever!
            directShouldSucceed.set(false)
            router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(5, directCalls.get())
            assertEquals(4, relayCalls.get())

            directShouldSucceed.set(true)
            nowMs.addAndGet(46_000L)
            val afterTtl = router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(ConnectionMode.DIRECT, afterTtl.mode)
            assertEquals(6, directCalls.get())

            // 6. Cellular-only (`hasLanTransport = false`) + private LAN IP -> skips direct (0 wasted timeout)!
            networkRef.set(NetworkSnapshot(generation = 3L, hasLanTransport = false))
            val onCellular = router.openSession(profile = profile, localDeviceName = "Pixel")
            assertEquals(ConnectionMode.RELAY, onCellular.mode)
            assertEquals(6, directCalls.get(), "Cellular-only must skip direct connect to private RFC1918 IP")
            assertEquals(5, relayCalls.get())

            // 7. Cellular-only + public DDNS host -> still tries direct first!
            val publicHostProfile = profile.copy(id = "dev-ddns", ip = "pc.mydomain.com")
            val onCellularPublic = router.openSession(profile = publicHostProfile, localDeviceName = "Pixel")
            assertEquals(ConnectionMode.DIRECT, onCellularPublic.mode)
            assertEquals(7, directCalls.get())
        }

    private fun dummyConnection(): TransportConnection = object : TransportConnection {
        override val input: InputStream = ByteArrayInputStream(ByteArray(0))
        override val output: OutputStream = ByteArrayOutputStream()
        override val peerCertificates: List<X509Certificate> = emptyList()
        override val sniHost: String = "dummy.internal"
        override fun setReadTimeoutMillis(timeoutMs: Int) = Unit
        override fun close() = Unit
    }
}
