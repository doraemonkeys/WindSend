package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.SystemDiagnosticClock
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.AuthHeaderGenerator
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.LanAddressClassifier
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayTransportConnector
import com.doraemon.windsend.protocol.relay.RelayTunnelPurpose
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.ConnectionPreference
import com.doraemon.windsend.protocol.transfer.OpenedSession
import com.doraemon.windsend.protocol.transfer.SessionConnector
import com.doraemon.windsend.protocol.transfer.SessionRequest
import com.doraemon.windsend.protocol.transport.RouteAttempt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.time.Clock

/**
 * Network-aware, LAN-first session router uniting direct pinned TLS and cross-network Relay.
 *
 * High-frequency LAN protection guarantees:
 * 1. When `profile.canUseRelay` is false, executes the pure direct TLS path with zero extra logic.
 * 2. On cellular-only networks (`!hasLanTransport`) with a private LAN IP, skips the guaranteed-to-fail
 *    2s LAN TCP timeout and dials Relay immediately.
 * 3. Any network change increments `networkGeneration`, immediately invalidating cached direct-failure
 *    state so returning to home Wi-Fi never stays stuck on slow Relay.
 * 4. Even on the same network, direct-failure caching expires after [directFailureTtlMs] (45s) and
 *    large transfers (`preferDirectFirst = true`) always re-probe Direct LAN first.
 * 5. When Direct falls back to Relay on a LAN-capable network, notifies [onDirectFallbackToRelay]
 *    so DHCP IP changes heal asynchronously without blocking the user's current action.
 */
class TransportRouter(
    private val directConnector: TlsConnectionFactory,
    private val relayConnector: RelayTransportConnector?,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val networkEnvironment: NetworkEnvironmentProvider = NetworkEnvironmentProvider.DefaultLan,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val wallClock: Clock = Clock.systemUTC(),
    private val diagnosticClock: DiagnosticClock = SystemDiagnosticClock,
    private val directFailureTtlMs: Long = com.doraemon.windsend.protocol.device.DeviceConnectionState.DEFAULT_DIRECT_FAILURE_TTL_MS,
) {
    suspend fun openDirectSession(
        endpoint: DeviceEndpoint,
        secretKeyHex: String,
        tlsPolicy: TlsTrustPolicy.PinnedCa,
        localDeviceName: String,
        connectTimeoutMs: Int = ClientTimeouts.DEFAULT_CONNECT_TIMEOUT_MS,
        attempt: RouteAttempt = RouteAttempt(),
    ): WindSendSession {
        val cipher = AesGcmCipher.fromHex(secretKeyHex)
        val authGenerator = AuthHeaderGenerator(cipher = cipher, clock = wallClock)
        val connection = directConnector.connect(
            endpoint = endpoint,
            trustPolicy = tlsPolicy,
            connectTimeoutMs = connectTimeoutMs,
            attempt = attempt,
        )
        return WindSendSession(
            connection = connection,
            localDeviceName = localDeviceName,
            targetIp = endpoint.host,
            cipher = cipher,
            authGenerator = authGenerator,
            ioDispatcher = ioDispatcher,
        )
    }

    suspend fun openSession(
        profile: DeviceProfile,
        localDeviceName: String,
        preference: ConnectionPreference = ConnectionPreference.AUTO,
        preferDirectFirst: Boolean = false,
        timeouts: ClientTimeouts = ClientTimeouts(),
        onKdfCacheUpdated: suspend (DeviceProfile, RelayKdfCache) -> Unit = { _, _ -> },
        onDirectFallbackToRelay: (DeviceProfile) -> Unit = {},
    ): OpenedSession {
        return when (preference) {
            ConnectionPreference.ONLY_DIRECT -> {
                openDirectWithTracking(profile, localDeviceName, timeouts.connectMs)
            }

            ConnectionPreference.ONLY_RELAY -> {
                openRelayWithTracking(profile, localDeviceName, timeouts.relayConnectMs, onKdfCacheUpdated)
            }

            ConnectionPreference.AUTO -> {
                openAuto(
                    profile = profile,
                    localDeviceName = localDeviceName,
                    preferDirectFirst = preferDirectFirst,
                    timeouts = timeouts,
                    onKdfCacheUpdated = onKdfCacheUpdated,
                    onDirectFallbackToRelay = onDirectFallbackToRelay,
                )
            }
        }
    }

    fun sessionConnector(
        profile: DeviceProfile,
        localDeviceName: String,
        preferDirectFirst: Boolean = false,
        timeouts: ClientTimeouts = ClientTimeouts(),
        onKdfCacheUpdated: suspend (DeviceProfile, RelayKdfCache) -> Unit = { _, _ -> },
        onDirectFallbackToRelay: (DeviceProfile) -> Unit = {},
    ): SessionConnector = SessionConnector { request ->
        when (request) {
            is SessionRequest.Required -> openSession(
                profile = profile,
                localDeviceName = localDeviceName,
                preference = request.preference,
                preferDirectFirst = preferDirectFirst,
                timeouts = timeouts,
                onKdfCacheUpdated = onKdfCacheUpdated,
                onDirectFallbackToRelay = onDirectFallbackToRelay,
            )
            SessionRequest.ExpandRelay -> openRelayWithTracking(
                profile, localDeviceName, timeouts.relayConnectMs, onKdfCacheUpdated, RelayTunnelPurpose.EXPANSION,
            )
        }
    }

    private suspend fun openAuto(
        profile: DeviceProfile,
        localDeviceName: String,
        preferDirectFirst: Boolean,
        timeouts: ClientTimeouts,
        onKdfCacheUpdated: suspend (DeviceProfile, RelayKdfCache) -> Unit,
        onDirectFallbackToRelay: (DeviceProfile) -> Unit,
    ): OpenedSession {
        // Fast path: Relay disabled or unconfigured -> pure direct TLS with zero extra branching.
        if (!profile.canUseRelay || relayConnector == null) {
            return openDirectWithTracking(profile, localDeviceName, timeouts.connectMs)
        }

        // Relay-only device (explicit flag or blank direct IP).
        if (profile.isRelayOnly) {
            return openRelayWithTracking(profile, localDeviceName, timeouts.relayConnectMs, onKdfCacheUpdated)
        }

        val network = networkEnvironment.snapshot()
        val runtimeState = runtimeRegistry.stateFor(profile.id)

        val opId = currentDiagnosticOpId()

        // Cellular-only optimization: skip guaranteed-to-fail 2s direct TCP timeout to RFC 1918 LAN IPs.
        if (!network.hasLanTransport && LanAddressClassifier.isPrivateLanHost(profile.ip)) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CONNECTION,
                event = "router.cellular_skip_lan",
                opId = opId,
                deviceId = profile.id,
                fields = mapOf("targetHost" to profile.ip),
            )
            return openRelayWithTracking(profile, localDeviceName, timeouts.relayConnectMs, onKdfCacheUpdated)
        }

        val nowMs = diagnosticClock.epochMillis()
        val useRelayFirst = !preferDirectFirst && runtimeState.shouldPreferRelayFirst(
            nowEpochMs = nowMs,
            currentNetworkGeneration = network.generation,
            directFailureTtlMs = directFailureTtlMs,
        )

        if (useRelayFirst) {
            return try {
                openRelayWithTracking(profile, localDeviceName, timeouts.relayConnectMs, onKdfCacheUpdated)
            } catch (err: CancellationException) {
                throw err
            } catch (relayErr: ProtocolException) {
                if (relayErr is ProtocolException.RelayAuthFailed) throw relayErr
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.CONNECTION,
                    event = "router.relay_first_fallback_direct",
                    opId = opId,
                    deviceId = profile.id,
                    errorKind = relayErr.errorKind,
                )
                openDirectWithTracking(profile, localDeviceName, timeouts.connectMs)
            }
        }

        // Default LAN-first path: try direct first, fall back to relay on connectivity/TLS mismatch.
        val directErr: ProtocolException = try {
            return openDirectWithTracking(profile, localDeviceName, timeouts.connectMs)
        } catch (err: CancellationException) {
            throw err
        } catch (err: ProtocolException) {
            err
        }

        return try {
            val relaySession = openRelayWithTracking(
                profile = profile,
                localDeviceName = localDeviceName,
                timeoutMs = timeouts.relayConnectMs,
                onKdfCacheUpdated = onKdfCacheUpdated,
            )
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.CONNECTION,
                event = "router.direct_fallback_relay",
                opId = opId,
                deviceId = profile.id,
                fields = mapOf("directErrorKind" to directErr.errorKind.name),
            )
            if (network.hasLanTransport && profile.autoSelect && directErr.errorKind.triggersLanRediscovery) {
                onDirectFallbackToRelay(profile)
            }
            relaySession
        } catch (err: CancellationException) {
            throw err
        } catch (relayErr: ProtocolException) {
            // Preserve auth failures so the user knows their relay secret key is wrong; otherwise
            // prefer directErr when LAN rediscovery can still locate a changed DHCP IP.
            if (relayErr is ProtocolException.RelayAuthFailed) {
                throw relayErr
            }
            if (network.hasLanTransport && profile.autoSelect && directErr.errorKind.triggersLanRediscovery) {
                throw directErr
            }
            throw relayErr
        }
    }

    private suspend fun openDirectWithTracking(
        profile: DeviceProfile,
        localDeviceName: String,
        connectTimeoutMs: Int,
    ): OpenedSession {
        val endpoint = profile.directEndpointOrNull
            ?: throw ProtocolException.NetworkUnreachable(
                "Direct LAN address is not configured for ${profile.name}",
            )
        val attempt = RouteAttempt()
        val initialGeneration = networkEnvironment.snapshot().generation
        val runtimeState = runtimeRegistry.stateFor(profile.id)
        return try {
            val session = openDirectSession(
                endpoint = endpoint,
                secretKeyHex = profile.secretKeyHex,
                tlsPolicy = profile.tlsPolicy,
                localDeviceName = localDeviceName,
                connectTimeoutMs = connectTimeoutMs,
                attempt = attempt,
            )
            runtimeState.recordDirectSuccess(diagnosticClock.epochMillis(), attempt.generation ?: initialGeneration)
            OpenedSession(session = session, mode = ConnectionMode.DIRECT)
        } catch (err: CancellationException) {
            throw err
        } catch (err: ProtocolException) {
            runtimeState.recordDirectFailure(err.errorKind, diagnosticClock.epochMillis(), attempt.generation ?: initialGeneration)
            throw err
        }
    }

    private suspend fun openRelayWithTracking(
        profile: DeviceProfile,
        localDeviceName: String,
        timeoutMs: Int,
        onKdfCacheUpdated: suspend (DeviceProfile, RelayKdfCache) -> Unit,
        purpose: RelayTunnelPurpose = RelayTunnelPurpose.REQUIRED,
    ): OpenedSession {
        val connector = relayConnector
            ?: throw ProtocolException.RelayDeviceOffline(
                "Relay transport is not available for ${profile.name}",
            )
        if (!profile.enableRelay || profile.relayEndpointOrNull == null) {
            throw ProtocolException.RelayDeviceOffline(
                "Relay transport is not enabled for ${profile.name}",
            )
        }
        val attempt = RouteAttempt()
        val initialGeneration = networkEnvironment.snapshot().generation
        val runtimeState = runtimeRegistry.stateFor(profile.id)
        return try {
            val cipher = AesGcmCipher.fromHex(profile.secretKeyHex)
            val authGenerator = AuthHeaderGenerator(cipher = cipher, clock = wallClock)
            val connection = connector.openRelayTunnel(
                profile = profile,
                attempt = attempt,
                timeoutMs = timeoutMs,
                purpose = purpose,
                onKdfCacheUpdated = { updatedCache -> onKdfCacheUpdated(profile, updatedCache) },
            )
            val session = WindSendSession(
                connection = connection,
                localDeviceName = localDeviceName,
                targetIp = profile.ip,
                cipher = cipher,
                authGenerator = authGenerator,
                ioDispatcher = ioDispatcher,
            )
            runtimeState.recordRelaySuccess(diagnosticClock.epochMillis(), attempt.generation ?: initialGeneration)
            OpenedSession(session = session, mode = ConnectionMode.RELAY)
        } catch (err: CancellationException) {
            throw err
        } catch (err: ProtocolException) {
            // An optional channel can be refused while the first tunnel is still carrying data.
            if (purpose == RelayTunnelPurpose.REQUIRED) {
                runtimeState.recordRelayFailure(err.errorKind, diagnosticClock.epochMillis(), attempt.generation ?: initialGeneration)
            }
            throw err
        }
    }

    companion object {
        const val LARGE_TRANSFER_DIRECT_FIRST_BYTES: Long = 10L * 1024L * 1024L
    }
}
