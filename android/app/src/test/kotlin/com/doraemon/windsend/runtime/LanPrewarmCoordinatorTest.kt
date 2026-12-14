package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.EndpointReachability
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.transport.NetworkResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class LanPrewarmCoordinatorTest {
    @Test
    fun skipsWhenCellularOrRelayOnlyOrAutoSelectDisabled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pingCalls = AtomicInteger(0)
        val netRef = AtomicReference(NetworkSnapshot(generation = 1L, hasLanTransport = false))
        val profileRef = AtomicReference(sampleProfile(autoSelect = true, onlyUseRelay = false))

        try {
            val coordinator = LanPrewarmCoordinator(
                scope = scope,
                diagnostics = DiagnosticRecorder(),
                networkEnvironment = NetworkEnvironmentProvider { netRef.get() },
                runtimeRegistry = DeviceRuntimeRegistry(),
                isAppForeground = { true },
                resolvePrimaryDevice = { profileRef.get() },
                directPing = { _, _, _ ->
                    pingCalls.incrementAndGet()
                    NetworkResult.Success(Unit, netRef.get().generation)
                },
                backgroundRediscover = { null },
            )

            assertFalse(coordinator.triggerIfEligible("cellular"))

            netRef.set(NetworkSnapshot(generation = 2L, hasLanTransport = true))
            profileRef.set(sampleProfile(autoSelect = false, onlyUseRelay = false))
            assertFalse(coordinator.triggerIfEligible("auto_select_off"))

            profileRef.set(sampleProfile(autoSelect = true, onlyUseRelay = true))
            assertFalse(coordinator.triggerIfEligible("relay_only"))

            delay(30L)
            assertEquals(0, pingCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun directSuccessMarksReachableAndRespectsCooldownUntilNetworkChanges() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pingCalls = AtomicInteger(0)
        val rediscoverCalls = AtomicInteger(0)
        val nowMs = AtomicLong(1_000_000L)
        val netRef = AtomicReference(NetworkSnapshot(generation = 1L, hasLanTransport = true))
        val registry = DeviceRuntimeRegistry()
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)

        try {
            val coordinator = LanPrewarmCoordinator(
                scope = scope,
                diagnostics = DiagnosticRecorder(),
                networkEnvironment = NetworkEnvironmentProvider { netRef.get() },
                runtimeRegistry = registry,
                isAppForeground = { true },
                resolvePrimaryDevice = { profile },
                directPing = { _, _, _ ->
                    pingCalls.incrementAndGet()
                    NetworkResult.Success(Unit, netRef.get().generation)
                },
                backgroundRediscover = { rediscoverCalls.incrementAndGet(); null },
                clockEpochMs = { nowMs.get() },
                cooldownMs = 60_000L,
            )

            assertTrue(coordinator.triggerIfEligible("first_frame"))
            delay(40L)
            assertEquals(1, pingCalls.get())
            assertEquals(0, rediscoverCalls.get())
            assertTrue(registry.stateFor(profile.id).directReachability is EndpointReachability.Reachable)

            // Same network generation within cooldown -> deduped.
            nowMs.addAndGet(5_000L)
            assertFalse(coordinator.triggerIfEligible("resume"))
            assertEquals(1, pingCalls.get())

            // Returning from cellular to Wi-Fi bumps generation -> immediately re-eligible.
            netRef.set(NetworkSnapshot(generation = 2L, hasLanTransport = true))
            assertTrue(coordinator.triggerIfEligible("resume_new_wifi"))
            delay(40L)
            assertEquals(2, pingCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun directTimeoutTriggersBackgroundRediscoveryWithoutPoisoningDirectFailureState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rediscoverCalls = AtomicInteger(0)
        val registry = DeviceRuntimeRegistry()
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)

        try {
            val coordinator = LanPrewarmCoordinator(
                scope = scope,
                diagnostics = DiagnosticRecorder(),
                networkEnvironment = NetworkEnvironmentProvider {
                    NetworkSnapshot(generation = 3L, hasLanTransport = true)
                },
                runtimeRegistry = registry,
                isAppForeground = { true },
                resolvePrimaryDevice = { profile },
                directPing = { _, _, _ -> NetworkResult.Failure(ProtocolException.Timeout("probe timed out"), 3L) },
                backgroundRediscover = {
                    rediscoverCalls.incrementAndGet()
                    VerifiedLanEndpoint(DeviceEndpoint("192.168.1.42"), 3L)
                },
            )

            assertTrue(coordinator.triggerIfEligible("first_frame"))
            delay(50L)

            assertEquals(1, rediscoverCalls.get())
            // Must NOT record Direct Unreachable (which would push next tap onto Relay-first).
            assertEquals(EndpointReachability.Unknown, registry.stateFor(profile.id).directReachability)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun tlsMismatchDoesNotTriggerLanSubnetScan() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val rediscoverCalls = AtomicInteger(0)
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)

        try {
            val coordinator = LanPrewarmCoordinator(
                scope = scope,
                diagnostics = DiagnosticRecorder(),
                networkEnvironment = NetworkEnvironmentProvider {
                    NetworkSnapshot(generation = 4L, hasLanTransport = true)
                },
                runtimeRegistry = DeviceRuntimeRegistry(),
                isAppForeground = { true },
                resolvePrimaryDevice = { profile },
                directPing = { _, _, _ -> NetworkResult.Failure(ProtocolException.TlsHandshake("cert mismatch"), 4L) },
                backgroundRediscover = {
                    rediscoverCalls.incrementAndGet()
                    null
                },
            )

            assertTrue(coordinator.triggerIfEligible("first_frame"))
            delay(40L)
            assertEquals(0, rediscoverCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun skipsPrewarmAndRediscoveryWhenTransferIsActive() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pingCalls = AtomicInteger(0)
        val rediscoverCalls = AtomicInteger(0)
        var transferActive = true
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)

        try {
            val coordinator = LanPrewarmCoordinator(
                scope = scope,
                diagnostics = DiagnosticRecorder(),
                networkEnvironment = NetworkEnvironmentProvider {
                    NetworkSnapshot(generation = 5L, hasLanTransport = true)
                },
                runtimeRegistry = DeviceRuntimeRegistry(),
                isAppForeground = { true },
                isTransferActive = { transferActive },
                resolvePrimaryDevice = { profile },
                directPing = { _, _, _ ->
                    pingCalls.incrementAndGet()
                    // Simulate a transfer starting while the short direct ping was in flight.
                    transferActive = true
                    NetworkResult.Failure(ProtocolException.Timeout("probe timed out"), 5L)
                },
                backgroundRediscover = {
                    rediscoverCalls.incrementAndGet()
                    null
                },
            )

            assertFalse(coordinator.triggerIfEligible("while_transfer_active"))
            assertEquals(0, pingCalls.get())

            transferActive = false
            assertTrue(coordinator.triggerIfEligible("idle_then_transfer_starts"))
            delay(50L)
            assertEquals(1, pingCalls.get())
            assertEquals(0, rediscoverCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prewarmUsesDialNetworkForCooldownAndRediscovery() {
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)
        val registry = DeviceRuntimeRegistry()
        var generation = 1L
        var scans = 0
        val coordinator = LanPrewarmCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined),
            diagnostics = DiagnosticRecorder(),
            networkEnvironment = NetworkEnvironmentProvider { NetworkSnapshot(generation) },
            runtimeRegistry = registry,
            isAppForeground = { true },
            resolvePrimaryDevice = { profile },
            directPing = { _, _, _ ->
                // The first Wi-Fi link is published while the dial awaits readiness.
                generation = 2L
                NetworkResult.Failure(ProtocolException.Timeout("no response"), generation)
            },
            backgroundRediscover = { scans++; null },
        )
        assertTrue(coordinator.triggerIfEligible("cold_start"))
        assertEquals(1, scans)
        assertFalse(coordinator.triggerIfEligible("same_wifi"))
        assertEquals(EndpointReachability.Unknown, registry.stateFor(profile.id).directReachability)
    }

    @Test
    fun noSubnetScanBeforeSelectionOrAfterMovingToAnotherNetwork() {
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)
        var generation = 1L
        var scans = 0
        val coordinator = LanPrewarmCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined),
            diagnostics = DiagnosticRecorder(),
            networkEnvironment = NetworkEnvironmentProvider { NetworkSnapshot(generation) },
            runtimeRegistry = DeviceRuntimeRegistry(),
            isAppForeground = { true },
            resolvePrimaryDevice = { profile },
            directPing = { _, _, _ ->
                val observed = if (generation == 1L) null else generation++
                NetworkResult.Failure(ProtocolException.Timeout("no response"), observed)
            },
            backgroundRediscover = { scans++; null },
        )
        assertTrue(coordinator.triggerIfEligible("readiness_timeout"))
        generation = 2L
        assertTrue(coordinator.triggerIfEligible("changed_while_dialing"))
        assertTrue(coordinator.triggerIfEligible("new_wifi"))
        assertEquals(0, scans)
    }

    @Test
    fun cooldownFollowsTheVerifiedLanWhenItChangesDuringRediscovery() {
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)
        var generation = 1L
        val coordinator = LanPrewarmCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined),
            diagnostics = DiagnosticRecorder(),
            networkEnvironment = NetworkEnvironmentProvider { NetworkSnapshot(generation) },
            runtimeRegistry = DeviceRuntimeRegistry(),
            isAppForeground = { true },
            resolvePrimaryDevice = { profile },
            directPing = { _, _, _ -> NetworkResult.Failure(ProtocolException.Timeout("timeout"), generation) },
            backgroundRediscover = {
                generation++
                VerifiedLanEndpoint(DeviceEndpoint("192.168.1.42", profile.port), generation)
            },
        )
        assertTrue(coordinator.triggerIfEligible("first_frame"))
        assertEquals(2L, generation)
        assertFalse(coordinator.triggerIfEligible("same_wifi"))
        generation++
        assertTrue(coordinator.triggerIfEligible("new_wifi"))
    }

    @Test
    fun lateSuccessfulProbeDoesNotMarkTheNextNetworkReachableOrSuppressItsPrewarm() {
        val profile = sampleProfile(autoSelect = true, onlyUseRelay = false)
        val registry = DeviceRuntimeRegistry()
        var generation = 1L
        val coordinator = LanPrewarmCoordinator(
            scope = CoroutineScope(Dispatchers.Unconfined),
            diagnostics = DiagnosticRecorder(),
            networkEnvironment = NetworkEnvironmentProvider { NetworkSnapshot(generation) },
            runtimeRegistry = registry,
            isAppForeground = { true },
            resolvePrimaryDevice = { profile },
            directPing = { _, _, _ -> NetworkResult.Success(Unit, generation++) },
            backgroundRediscover = { error("Unexpected scan") },
        )
        assertTrue(coordinator.triggerIfEligible("first_frame"))
        assertEquals(EndpointReachability.Unknown, registry.stateFor(profile.id).directReachability)
        assertTrue(coordinator.triggerIfEligible("new_wifi"))
    }

    private fun sampleProfile(autoSelect: Boolean, onlyUseRelay: Boolean): DeviceProfile {
        return DeviceProfile(
            id = "dev-primary",
            name = "Work Desktop",
            ip = "192.168.1.10",
            secretKeyHex = "00112233445566778899aabbccddeeff",
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nFAKE\n-----END CERTIFICATE-----",
            autoSelect = autoSelect,
            enableRelay = true,
            relayServerAddress = "relay.example.com:6779",
            onlyUseRelay = onlyUseRelay,
        )
    }
}
