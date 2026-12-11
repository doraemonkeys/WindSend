package com.doraemon.windsend.protocol.discovery

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.ClientTimeouts
import com.doraemon.windsend.protocol.client.MatchOutcome
import com.doraemon.windsend.protocol.client.WindSendClient
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class DiscoveryException(
    val errorKind: DiagnosticErrorKind,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class NoLocalNetwork :
        DiscoveryException(
            DiagnosticErrorKind.NETWORK_UNREACHABLE,
            "No private local network interface is available",
        )

    class NoPairableDevice(val sawPairingRejectedPeer: Boolean = false) :
        DiscoveryException(
            if (sawPairingRejectedPeer) {
                DiagnosticErrorKind.PAIRING_REJECTED
            } else {
                DiagnosticErrorKind.NETWORK_UNREACHABLE
            },
            if (sawPairingRejectedPeer) {
                "Found a WindSend server on LAN, but Quick Pair ('Allow to be searched') is disabled"
            } else {
                "No pairable WindSend device was found on the local network"
            },
        )

    class ConnectionFailed(
        val endpoint: DeviceEndpoint,
        cause: Throwable,
    ) : DiscoveryException(
        errorKind = (cause as? ProtocolException)?.errorKind ?: DiagnosticErrorKind.NETWORK_UNREACHABLE,
        message = "Could not connect to ${endpoint.authority}: ${cause.message ?: cause::class.java.simpleName}",
        cause = cause,
    )

    class PairingRejected(
        val endpoint: DeviceEndpoint,
        val statusCode: Int,
        val serverMessage: String,
    ) : DiscoveryException(
        errorKind = DiagnosticErrorKind.PAIRING_REJECTED,
        message = "Pairing rejected by ${endpoint.authority} ($statusCode): $serverMessage",
    )

    class ProtocolFailed(
        val endpoint: DeviceEndpoint,
        cause: Throwable,
    ) : DiscoveryException(
        errorKind = (cause as? ProtocolException)?.errorKind ?: DiagnosticErrorKind.PROTOCOL_FRAMING,
        message = "Invalid pairing response from ${endpoint.authority}: ${cause.message ?: cause::class.java.simpleName}",
        cause = cause,
    )
}

interface DeviceDiscoveryService {
    suspend fun discover(
        localDeviceName: String,
        port: Int = DeviceEndpoint.DEFAULT_PORT,
        probeTimeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
    ): MatchOutcome

    suspend fun pairAt(
        endpoint: DeviceEndpoint,
        localDeviceName: String,
        timeoutMs: Int = ClientTimeouts.DEFAULT_MATCH_TIMEOUT_MS,
    ): MatchOutcome

    suspend fun findServer(
        profile: DeviceProfile,
        localDeviceName: String,
        probeTimeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
    ): String?
}

/**
 * Bounded-concurrency LAN pairing and IP rediscovery service.
 *
 * Key improvements over an unbounded 254-socket burst:
 * - Caps simultaneous probes via [maxConcurrency] to avoid Android FD exhaustion and router ARP drops.
 * - Runs outward ±15 nearby IPs first with a short head start, immediately cascading to the rest
 *   if the priority wave completes early.
 * - Cancels and closes all remaining probe sockets the moment the first peer matches.
 * - Emits a single aggregated diagnostic trace per scan so high-frequency debugging logs are never
 *   evicted by hundreds of expected connection-refused probes.
 */
class LanDiscoveryService(
    private val client: WindSendClient,
    private val networkProvider: LocalNetworkProvider = JvmLocalNetworkProvider,
    private val diagnostics: DiagnosticRecorder,
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val priorityHeadStartMs: Long = DEFAULT_PRIORITY_HEAD_START_MS,
    private val scanDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DeviceDiscoveryService {
    init {
        require(maxConcurrency > 0) { "maxConcurrency must be > 0, got $maxConcurrency" }
        require(priorityHeadStartMs >= 0L) { "priorityHeadStartMs must be >= 0, got $priorityHeadStartMs" }
    }

    override suspend fun pairAt(
        endpoint: DeviceEndpoint,
        localDeviceName: String,
        timeoutMs: Int,
    ): MatchOutcome {
        return try {
            client.match(
                endpoint = endpoint,
                localDeviceName = localDeviceName,
                timeoutMs = timeoutMs,
                emitDiagnostics = true,
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: ProtocolException.PairingRejected) {
            throw DiscoveryException.PairingRejected(endpoint, err.statusCode, err.message ?: "")
        } catch (err: ProtocolException.NetworkUnreachable) {
            throw DiscoveryException.ConnectionFailed(endpoint, err)
        } catch (err: ProtocolException.Timeout) {
            throw DiscoveryException.ConnectionFailed(endpoint, err)
        } catch (err: ProtocolException) {
            throw DiscoveryException.ProtocolFailed(endpoint, err)
        }
    }

    override suspend fun discover(
        localDeviceName: String,
        port: Int,
        probeTimeoutMs: Int,
    ): MatchOutcome {
        val localIps = withContext(scanDispatcher) {
            networkProvider.localPrivateIpv4Addresses()
        }
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.DISCOVERY,
            event = "discovery.discover.start",
            opId = currentDiagnosticOpId(),
            fields = mapOf(
                "subnets" to localIps.size.toString(),
                "port" to port.toString(),
                "maxConcurrency" to maxConcurrency.toString(),
            ),
        )
        if (localIps.isEmpty()) {
            val err = DiscoveryException.NoLocalNetwork()
            trace.fail(errorKind = err.errorKind, event = "discovery.discover.no_network")
            throw err
        }

        val plan = LanSubnetPlanner.planProbeSequence(localIps)
        val rejectedCount = AtomicInteger(0)
        val scanResult = runBoundedScan(plan) { ip ->
            try {
                client.match(
                    endpoint = DeviceEndpoint(host = ip, port = port),
                    localDeviceName = localDeviceName,
                    timeoutMs = probeTimeoutMs,
                    emitDiagnostics = false,
                )
            } catch (err: ProtocolException.PairingRejected) {
                rejectedCount.incrementAndGet()
                null
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                null
            }
        }

        if (scanResult.hit != null) {
            trace.complete(
                event = "discovery.discover.found",
                fields = mapOf(
                    "matchedWave" to scanResult.hit.wave,
                    "probesStarted" to scanResult.probesStarted.toString(),
                    "remoteDevice" to scanResult.hit.value.deviceName,
                ),
            )
            return scanResult.hit.value
        }

        val err = DiscoveryException.NoPairableDevice(sawPairingRejectedPeer = rejectedCount.get() > 0)
        trace.fail(
            errorKind = err.errorKind,
            event = "discovery.discover.not_found",
            fields = mapOf(
                "probesStarted" to scanResult.probesStarted.toString(),
                "rejectedPeers" to rejectedCount.get().toString(),
            ),
        )
        throw err
    }

    override suspend fun findServer(
        profile: DeviceProfile,
        localDeviceName: String,
        probeTimeoutMs: Int,
    ): String? {
        val localIps = withContext(scanDispatcher) {
            networkProvider.localPrivateIpv4Addresses()
        }
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.DISCOVERY,
            event = "discovery.find_server.start",
            opId = currentDiagnosticOpId(),
            deviceId = profile.id,
            fields = mapOf(
                "subnets" to localIps.size.toString(),
                "port" to profile.port.toString(),
            ),
        )
        if (localIps.isEmpty()) {
            trace.complete(
                event = "discovery.find_server.no_network",
                fields = mapOf("found" to "false"),
            )
            return null
        }

        val plan = LanSubnetPlanner.planProbeSequence(
            localIps = localIps,
            preferredIp = profile.ip,
        )
        val scanResult = runBoundedScan(plan) { ip ->
            try {
                client.ping(
                    profile = profile,
                    localDeviceName = localDeviceName,
                    endpointOverride = DeviceEndpoint(host = ip, port = profile.port),
                    timeoutMs = probeTimeoutMs,
                    emitDiagnostics = false,
                )
                ip
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                null
            }
        }

        val discoveredIp = scanResult.hit?.value
        trace.complete(
            event = if (discoveredIp != null) "discovery.find_server.found" else "discovery.find_server.not_found",
            fields = mapOf(
                "found" to (discoveredIp != null).toString(),
                "matchedWave" to (scanResult.hit?.wave ?: "none"),
                "probesStarted" to scanResult.probesStarted.toString(),
            ),
        )
        return discoveredIp
    }

    private suspend fun <R : Any> runBoundedScan(
        plan: LanProbePlan,
        probe: suspend (String) -> R?,
    ): BoundedScanResult<R> = coroutineScope {
        val hitRef = AtomicReference<ProbeHit<R>?>(null)
        val semaphore = Semaphore(maxConcurrency)
        val probesStarted = AtomicInteger(0)

        val scanJob = launch {
            supervisorScope {
                fun launchWave(ips: List<String>, waveName: String): List<Job> {
                    return ips.map { ip ->
                        launch(scanDispatcher) {
                            if (hitRef.get() != null) return@launch
                            semaphore.withPermit {
                                if (hitRef.get() != null) return@withPermit
                                probesStarted.incrementAndGet()
                                val result = probe(ip)
                                if (result != null &&
                                    hitRef.compareAndSet(null, ProbeHit(wave = waveName, value = result))
                                ) {
                                    this@supervisorScope.cancel("Discovery target found")
                                }
                            }
                        }
                    }
                }

                val priorityJobs = launchWave(plan.priorityIps, WAVE_PRIORITY)
                if (plan.remainingIps.isNotEmpty()) {
                    val priorityDone = CompletableDeferred<Unit>()
                    launch {
                        priorityJobs.forEach { it.join() }
                        priorityDone.complete(Unit)
                    }
                    if (priorityHeadStartMs > 0L) {
                        withTimeoutOrNull(priorityHeadStartMs) { priorityDone.await() }
                    } else {
                        priorityDone.await()
                    }
                    if (hitRef.get() == null) {
                        launchWave(plan.remainingIps, WAVE_REMAINING)
                    }
                }
            }
        }

        scanJob.join()
        BoundedScanResult(hit = hitRef.get(), probesStarted = probesStarted.get())
    }

    private data class ProbeHit<R : Any>(
        val wave: String,
        val value: R,
    )

    private data class BoundedScanResult<R : Any>(
        val hit: ProbeHit<R>?,
        val probesStarted: Int,
    )

    companion object {
        const val DEFAULT_MAX_CONCURRENCY: Int = 32
        const val DEFAULT_PRIORITY_HEAD_START_MS: Long = 300L
        private const val WAVE_PRIORITY: String = "priority"
        private const val WAVE_REMAINING: String = "remaining"
    }
}
