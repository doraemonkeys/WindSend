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
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.transport.AggregateRouteDiagnostics
import com.doraemon.windsend.protocol.transport.RouteHint
import com.doraemon.windsend.protocol.transport.requireSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
                "Found a WindSend server on LAN, but Quick Pair is disabled"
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
    ): VerifiedLanEndpoint?
}

/**
 * Two-stage, bounded-concurrency LAN pairing and IP rediscovery service.
 *
 * Architecture:
 * - Stage 1 ([tcpProber], default [NioLanTcpProber]): scans candidate `/24` subnets on a single
 *   non-blocking `Selector` thread with bounded open sockets (96) and a tight TCP SYN window
 *   (600ms), avoiding `Dispatchers.IO` thread-pool starvation so concurrent high-frequency actions
 *   on other devices stay completely unaffected while cutting worst-case offline `/24` scans from
 *   ~12s down to ~1.9s.
 * - Stage 2 (TLS + RPC verification): runs full pinned/bootstrap TLS `ping`/`match` with the full
 *   [ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS] budget exclusively against hosts that accepted TCP.
 * - Cancels and closes all remaining sockets immediately on the first verified match, and emits a
 *   single aggregated diagnostic trace per scan so debug buffers never flood.
 */
class LanDiscoveryService(
    private val client: WindSendClient,
    private val networkProvider: LocalNetworkProvider = JvmLocalNetworkProvider,
    private val diagnostics: DiagnosticRecorder,
    private val tcpProber: LanTcpProber = NioLanTcpProber(),
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val priorityHeadStartMs: Long = DEFAULT_PRIORITY_HEAD_START_MS,
    private val tcpConnectTimeoutMs: Int = ClientTimeouts.DEFAULT_LAN_TCP_PROBE_TIMEOUT_MS,
    private val scanDeadlineMs: Long = DEFAULT_SCAN_DEADLINE_MS,
    private val scanDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : DeviceDiscoveryService {
    init {
        require(maxConcurrency > 0) { "maxConcurrency must be > 0, got $maxConcurrency" }
        require(priorityHeadStartMs >= 0L) { "priorityHeadStartMs must be >= 0, got $priorityHeadStartMs" }
        require(tcpConnectTimeoutMs > 0) { "tcpConnectTimeoutMs must be > 0, got $tcpConnectTimeoutMs" }
        require(scanDeadlineMs > 0L) { "scanDeadlineMs must be > 0, got $scanDeadlineMs" }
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
        val effectiveTcpTimeoutMs = minOf(tcpConnectTimeoutMs, probeTimeoutMs)
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.DISCOVERY,
            event = "discovery.discover.start",
            opId = currentDiagnosticOpId(),
            fields = mapOf(
                "subnets" to localIps.size.toString(),
                "port" to port.toString(),
                "tcpTimeoutMs" to effectiveTcpTimeoutMs.toString(),
                "scanDeadlineMs" to scanDeadlineMs.toString(),
            ),
        )
        if (localIps.isEmpty()) {
            val err = DiscoveryException.NoLocalNetwork()
            trace.fail(errorKind = err.errorKind, event = "discovery.discover.no_network")
            throw err
        }

        val plan = LanSubnetPlanner.planProbeSequence(localIps)
        val rejectedCount = AtomicInteger(0)
        val scanResult = runScan(
            plan = plan,
            port = port,
            effectiveTcpTimeoutMs = effectiveTcpTimeoutMs,
        ) { ip, hint ->
            try {
                client.match(
                    endpoint = DeviceEndpoint(host = ip, port = port),
                    hint = hint,
                    localDeviceName = localDeviceName,
                    timeoutMs = probeTimeoutMs,
                    emitDiagnostics = false,
                )
            } catch (_: ProtocolException.PairingRejected) {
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
                    "tcpHits" to scanResult.tcpHits.toString(),
                    "routeRetries" to scanResult.routeRetries.toString(),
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
                "tcpHits" to scanResult.tcpHits.toString(),
                "routeRetries" to scanResult.routeRetries.toString(),
                "reachedDeadline" to scanResult.reachedDeadline.toString(),
                "rejectedPeers" to rejectedCount.get().toString(),
            ),
        )
        throw err
    }

    override suspend fun findServer(
        profile: DeviceProfile,
        localDeviceName: String,
        probeTimeoutMs: Int,
    ): VerifiedLanEndpoint? {
        val localIps = withContext(scanDispatcher) {
            networkProvider.localPrivateIpv4Addresses()
        }
        val effectiveTcpTimeoutMs = minOf(tcpConnectTimeoutMs, probeTimeoutMs)
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.DISCOVERY,
            event = "discovery.find_server.start",
            opId = currentDiagnosticOpId(),
            deviceId = profile.id,
            fields = mapOf(
                "subnets" to localIps.size.toString(),
                "port" to profile.port.toString(),
                "tcpTimeoutMs" to effectiveTcpTimeoutMs.toString(),
                "scanDeadlineMs" to scanDeadlineMs.toString(),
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
        val scanResult = runScan(
            plan = plan,
            port = profile.port,
            effectiveTcpTimeoutMs = effectiveTcpTimeoutMs,
        ) { ip, hint ->
            try {
                val endpoint = DeviceEndpoint(host = ip, port = profile.port)
                val verified = client.probeDirect(
                    profile = profile,
                    localDeviceName = localDeviceName,
                    endpoint = endpoint,
                    hint = hint,
                    timeoutMs = probeTimeoutMs,
                ).requireSuccess()
                VerifiedLanEndpoint(endpoint, verified.networkGeneration)
            } catch (err: CancellationException) {
                throw err
            } catch (_: Throwable) {
                null
            }
        }

        val verifiedEndpoint = scanResult.hit?.value
        trace.complete(
            event = if (verifiedEndpoint != null) "discovery.find_server.found" else "discovery.find_server.not_found",
            fields = mapOf(
                "found" to (verifiedEndpoint != null).toString(),
                "verifiedGeneration" to (verifiedEndpoint?.networkGeneration?.toString() ?: "none"),
                "matchedWave" to (scanResult.hit?.wave ?: "none"),
                "probesStarted" to scanResult.probesStarted.toString(),
                "tcpHits" to scanResult.tcpHits.toString(),
                "routeRetries" to scanResult.routeRetries.toString(),
                "reachedDeadline" to scanResult.reachedDeadline.toString(),
            ),
        )
        return verifiedEndpoint
    }

    private suspend fun <R : Any> runScan(
        plan: LanProbePlan,
        port: Int,
        effectiveTcpTimeoutMs: Int,
        verify: suspend (String, RouteHint?) -> R?,
    ): BoundedScanResult<R> {
        return if (tcpProber === LanTcpProber.Direct) {
            runDirectBoundedScan(plan = plan) { verify(it, null) }
        } else {
            runScreenedScan(
                plan = plan,
                port = port,
                effectiveTcpTimeoutMs = effectiveTcpTimeoutMs,
                verify = verify,
            )
        }
    }

    private suspend fun <R : Any> runScreenedScan(
        plan: LanProbePlan,
        port: Int,
        effectiveTcpTimeoutMs: Int,
        verify: suspend (String, RouteHint?) -> R?,
    ): BoundedScanResult<R> = coroutineScope {
        val hitRef = AtomicReference<ProbeHit<R>?>(null)
        val summaryRef = AtomicReference<TcpScanSummary?>(null)
        val tcpHits = AtomicInteger(0)
        val reachableChannel = Channel<TcpReachableHost>(Channel.UNLIMITED)
        val workerCount = minOf(maxConcurrency, MAX_VERIFY_CONCURRENCY).coerceAtLeast(1)

        val scanJob = launch(AggregateRouteDiagnostics) {
            supervisorScope {
                launch(scanDispatcher) {
                    try {
                        val summary = tcpProber.scanReachable(
                            plan = plan,
                            port = port,
                            tcpConnectTimeoutMs = effectiveTcpTimeoutMs,
                            scanDeadlineMs = scanDeadlineMs,
                            listener = object : TcpScanListener {
                                override fun onReachable(host: TcpReachableHost) {
                                    tcpHits.incrementAndGet()
                                    reachableChannel.trySend(host)
                                }

                                override fun onInterrupted(summary: TcpScanSummary) {
                                    summaryRef.set(summary)
                                }
                            },
                        )
                        summaryRef.set(summary)
                    } finally {
                        reachableChannel.close()
                    }
                }

                repeat(workerCount) {
                    launch(scanDispatcher) {
                        for (candidate in reachableChannel) {
                            if (hitRef.get() != null) break
                            val verified = verify(candidate.ip, candidate.hint)
                            if (verified != null &&
                                hitRef.compareAndSet(null, ProbeHit(wave = candidate.wave, value = verified))
                            ) {
                                this@supervisorScope.cancel("Discovery target found")
                                break
                            }
                        }
                    }
                }
            }
        }

        scanJob.join()
        reachableChannel.close()
        val summary = summaryRef.get()
        BoundedScanResult(
            hit = hitRef.get(),
            probesStarted = summary?.probesStarted ?: tcpHits.get(),
            tcpHits = summary?.tcpHits ?: tcpHits.get(),
            reachedDeadline = summary?.reachedDeadline ?: false,
            routeRetries = summary?.routeRetries ?: 0,
        )
    }

    private suspend fun <R : Any> runDirectBoundedScan(
        plan: LanProbePlan,
        probe: suspend (String) -> R?,
    ): BoundedScanResult<R> = coroutineScope {
        val hitRef = AtomicReference<ProbeHit<R>?>(null)
        val semaphore = Semaphore(maxConcurrency)
        val probesStarted = AtomicInteger(0)

        val completedWithinDeadline = withTimeoutOrNull(scanDeadlineMs) {
            val scanJob = launch(AggregateRouteDiagnostics) {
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

                    val priorityJobs = launchWave(plan.priorityIps, LanTcpProber.WAVE_PRIORITY)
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
                            launchWave(plan.remainingIps, LanTcpProber.WAVE_REMAINING)
                        }
                    }
                }
            }
            scanJob.join()
            true
        } != null

        val started = probesStarted.get()
        BoundedScanResult(
            hit = hitRef.get(),
            probesStarted = started,
            tcpHits = started,
            reachedDeadline = !completedWithinDeadline && hitRef.get() == null,
        )
    }

    private data class ProbeHit<R : Any>(
        val wave: String,
        val value: R,
    )

    private data class BoundedScanResult<R : Any>(
        val hit: ProbeHit<R>?,
        val probesStarted: Int,
        val tcpHits: Int,
        val reachedDeadline: Boolean,
        val routeRetries: Int = 0,
    )

    companion object {
        const val DEFAULT_MAX_CONCURRENCY: Int = 32
        const val DEFAULT_PRIORITY_HEAD_START_MS: Long = 150L
        // Safety ceiling for extreme multi-subnet cases; a full /24 silent-drop sweep finishes in ~1.9s.
        const val DEFAULT_SCAN_DEADLINE_MS: Long = 4_500L
        private const val MAX_VERIFY_CONCURRENCY: Int = 8
    }
}
