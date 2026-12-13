package com.doraemon.windsend.protocol.discovery

import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.RoutePlan
import com.doraemon.windsend.protocol.transport.TcpRoutes
import com.doraemon.windsend.protocol.transport.numericAddress
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit

data class TcpReachableHost(
    val ip: String,
    val wave: String,
)

data class TcpScanSummary(
    val probesStarted: Int,
    val tcpHits: Int,
    val reachedDeadline: Boolean,
    val routeRetries: Int = 0,
)

/**
 * Pre-screens LAN candidate IPs for open TCP ports before invoking full TLS handshakes.
 *
 * Separating fast non-blocking TCP reachability probing from TLS + RPC verification prevents
 * silent-drop `/24` scans from blocking dozens of `Dispatchers.IO` threads or starving concurrent
 * high-frequency actions on other devices.
 */
interface LanTcpProber {
    suspend fun scanReachable(
        plan: LanProbePlan,
        port: Int,
        tcpConnectTimeoutMs: Int,
        scanDeadlineMs: Long,
        onReachable: (TcpReachableHost) -> Unit,
    ): TcpScanSummary

    /**
     * Sentinel indicating callers should bypass raw TCP pre-screening and probe directly through
     * `WindSendClient` (for deterministic unit tests backed by an in-memory `TlsConnectionFactory`).
     */
    data object Direct : LanTcpProber {
        override suspend fun scanReachable(
            plan: LanProbePlan,
            port: Int,
            tcpConnectTimeoutMs: Int,
            scanDeadlineMs: Long,
            onReachable: (TcpReachableHost) -> Unit,
        ): TcpScanSummary {
            var count = 0
            for (ip in plan.priorityIps) {
                currentCoroutineContext().ensureActive()
                count++
                onReachable(TcpReachableHost(ip = ip, wave = WAVE_PRIORITY))
            }
            for (ip in plan.remainingIps) {
                currentCoroutineContext().ensureActive()
                count++
                onReachable(TcpReachableHost(ip = ip, wave = WAVE_REMAINING))
            }
            return TcpScanSummary(probesStarted = count, tcpHits = count, reachedDeadline = false)
        }
    }

    companion object {
        const val WAVE_PRIORITY: String = "priority"
        const val WAVE_REMAINING: String = "remaining"
    }
}

/**
 * Single-threaded Java NIO [Selector] TCP reachability scanner with bounded socket concurrency.
 *
 * Design trade-offs:
 * - Uses 1 thread regardless of [maxConcurrentSockets] (default 96), eliminating `Dispatchers.IO`
 *   thread-pool starvation even when a background prewarm scan runs against an offline desktop.
 * - Caps simultaneous open descriptors well below Android's `RLIMIT_NOFILE` while scanning a full
 *   silent-drop `/24` subnet in ~1.9s (vs ~12s with 32 blocking threads × 1.5s).
 * - Parses dotted-quad IPv4 literals directly into raw bytes so zero DNS lookups ever occur.
 * - Hooks coroutine cancellation directly into `selector.wakeup()` for sub-5ms teardown on hit
 *   or user cancel.
 */
class NioLanTcpProber(
    private val maxConcurrentSockets: Int = DEFAULT_MAX_CONCURRENT_SOCKETS,
    private val priorityHeadStartMs: Long = DEFAULT_PRIORITY_HEAD_START_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val routes: TcpRoutes = TcpRoutes(),
) : LanTcpProber {
    init {
        require(maxConcurrentSockets > 0) {
            "maxConcurrentSockets must be > 0, got $maxConcurrentSockets"
        }
        require(priorityHeadStartMs >= 0L) {
            "priorityHeadStartMs must be >= 0, got $priorityHeadStartMs"
        }
    }

    override suspend fun scanReachable(
        plan: LanProbePlan,
        port: Int,
        tcpConnectTimeoutMs: Int,
        scanDeadlineMs: Long,
        onReachable: (TcpReachableHost) -> Unit,
    ): TcpScanSummary {
        require(port in 1..65_535) { "port must be in 1..65535, got $port" }
        require(tcpConnectTimeoutMs > 0) { "tcpConnectTimeoutMs must be > 0, got $tcpConnectTimeoutMs" }
        require(scanDeadlineMs > 0L) { "scanDeadlineMs must be > 0, got $scanDeadlineMs" }
        if (plan.totalCount == 0) {
            return TcpScanSummary(probesStarted = 0, tcpHits = 0, reachedDeadline = false)
        }

        return withContext(ioDispatcher) {
            routes.awaitReady(plan.priorityIps.firstOrNull() ?: plan.remainingIps.first(), ConnectionMode.DIRECT)
            runSelectorLoop(
                plan = plan,
                port = port,
                tcpConnectTimeoutMs = tcpConnectTimeoutMs,
                scanDeadlineMs = scanDeadlineMs,
                onReachable = onReachable,
            )
        }
    }

    private suspend fun runSelectorLoop(
        plan: LanProbePlan,
        port: Int,
        tcpConnectTimeoutMs: Int,
        scanDeadlineMs: Long,
        onReachable: (TcpReachableHost) -> Unit,
    ): TcpScanSummary {
        val ctx = currentCoroutineContext()
        val selector = Selector.open()
        val cancelHandle = ctx[Job]?.invokeOnCompletion { selector.wakeup() }

        val priorityQueue = ArrayDeque(plan.priorityIps)
        val remainingQueue = ArrayDeque(plan.remainingIps)
        val inFlight = HashMap<SelectionKey, PendingProbe>(maxConcurrentSockets)

        val scanStartNanos = System.nanoTime()
        val tcpTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(tcpConnectTimeoutMs.toLong())
        val scanDeadlineNanos = scanStartNanos + TimeUnit.MILLISECONDS.toNanos(scanDeadlineMs)
        val priorityReleaseNanos = scanStartNanos + TimeUnit.MILLISECONDS.toNanos(priorityHeadStartMs)
        var remainingReleased = priorityQueue.isEmpty() || priorityHeadStartMs == 0L

        val retries = ArrayDeque<PendingProbe>()
        var probesStarted = 0
        var routeRetries = 0
        var tcpHits = 0
        var reachedDeadline = false

        fun complete(probe: PendingProbe, connected: Boolean) {
            if (connected) {
                probe.plan?.let { routes.connected(it, probe.route) }
                tcpHits++
                onReachable(TcpReachableHost(probe.ip, probe.wave))
            } else if (probe.plan != null && !probe.retry) {
                // A failed bind, refused connection and silent timeout all release their descriptor
                // before the alternative competes for a slot under the original host deadline.
                retries.addLast(probe.copy(retry = true, deadlineNanos = probe.hostDeadlineNanos))
            }
        }

        try {
            while (ctx.isActive) {
                val now = System.nanoTime()
                if (now >= scanDeadlineNanos) {
                    reachedDeadline = inFlight.isNotEmpty() || retries.isNotEmpty() ||
                        priorityQueue.isNotEmpty() || remainingQueue.isNotEmpty()
                    break
                }
                if (!remainingReleased && (now >= priorityReleaseNanos ||
                        (priorityQueue.isEmpty() && retries.isEmpty() && inFlight.isEmpty()))
                ) {
                    remainingReleased = true
                }

                while (ctx.isActive && inFlight.size < maxConcurrentSockets) {
                    val start = System.nanoTime()
                    if (start >= scanDeadlineNanos) break
                    val probe = if (retries.isNotEmpty()) {
                        val pending = retries.removeFirst()
                        if (start >= pending.deadlineNanos) continue
                        if (pending.retry && !routes.canRetry(requireNotNull(pending.plan))) continue
                        pending
                    } else {
                        val ip: String
                        val wave: String
                        if (priorityQueue.isNotEmpty()) {
                            ip = priorityQueue.removeFirst()
                            wave = LanTcpProber.WAVE_PRIORITY
                        } else if (remainingReleased && remainingQueue.isNotEmpty()) {
                            ip = remainingQueue.removeFirst()
                            wave = LanTcpProber.WAVE_REMAINING
                        } else {
                            break
                        }
                        val address = resolveNumericSocketAddress(ip, port) ?: continue
                        val selection = routes.plan(DeviceEndpoint(ip, port), ConnectionMode.DIRECT)
                        val end = minOf(start + tcpTimeoutNanos, scanDeadlineNanos)
                        PendingProbe(ip, wave, address, selection, end, selection?.firstDeadline(start, end) ?: end)
                    }
                    val outcome = openAndStartProbe(selector, probe, inFlight)
                    if (outcome == ProbeLaunchOutcome.RETRY_AFTER_DRAIN) {
                        retries.addFirst(probe)
                        break
                    }
                    if (probe.retry) routeRetries++ else probesStarted++
                    if (outcome != ProbeLaunchOutcome.IN_FLIGHT) {
                        complete(probe, outcome == ProbeLaunchOutcome.CONNECTED_IMMEDIATELY)
                    }
                }
                if (!ctx.isActive) break
                if (inFlight.isEmpty()) {
                    if (priorityQueue.isEmpty() && remainingQueue.isEmpty() && retries.isEmpty()) break
                    continue
                }

                val waitMs = computeNextSelectTimeoutMs(
                    nowNanos = System.nanoTime(),
                    inFlight = inFlight,
                    scanDeadlineNanos = scanDeadlineNanos,
                    priorityReleaseNanos = if (!remainingReleased && remainingQueue.isNotEmpty()) priorityReleaseNanos else null,
                )
                selector.select(waitMs)
                if (!ctx.isActive) break

                val selected = selector.selectedKeys().iterator()
                while (selected.hasNext()) {
                    val key = selected.next()
                    selected.remove()
                    val probe = inFlight[key] ?: continue
                    val channel = key.channel() as SocketChannel
                    val connected = try {
                        if (key.isValid && !channel.finishConnect()) continue
                        channel.isConnected
                    } catch (_: IOException) {
                        false
                    } catch (_: SecurityException) {
                        false
                    }
                    inFlight.remove(key)
                    closeKeyAndChannel(key, channel)
                    complete(probe, connected)
                }

                val afterSelect = System.nanoTime()
                val pending = inFlight.entries.iterator()
                while (pending.hasNext()) {
                    val (key, probe) = pending.next()
                    if (afterSelect >= probe.deadlineNanos) {
                        pending.remove()
                        closeKeyAndChannel(key, key.channel() as SocketChannel)
                        complete(probe, connected = false)
                    }
                }
            }
        } finally {
            cancelHandle?.dispose()
            for (key in inFlight.keys) closeKeyAndChannel(key, key.channel() as SocketChannel)
            runCatching { selector.close() }
        }

        ctx.ensureActive()
        return TcpScanSummary(probesStarted, tcpHits, reachedDeadline, routeRetries)
    }

    private fun openAndStartProbe(
        selector: Selector,
        probe: PendingProbe,
        inFlight: MutableMap<SelectionKey, PendingProbe>,
    ): ProbeLaunchOutcome {
        val channel = try {
            SocketChannel.open()
        } catch (_: IOException) {
            return if (inFlight.isNotEmpty()) ProbeLaunchOutcome.RETRY_AFTER_DRAIN else ProbeLaunchOutcome.FAILED_IMMEDIATELY
        }
        var registered = false
        return try {
            probe.route?.bind(channel.socket())
            channel.configureBlocking(false)
            if (channel.connect(probe.address)) {
                ProbeLaunchOutcome.CONNECTED_IMMEDIATELY
            } else {
                val key = channel.register(selector, SelectionKey.OP_CONNECT)
                inFlight[key] = probe
                registered = true
                ProbeLaunchOutcome.IN_FLIGHT
            }
        } catch (_: IOException) {
            ProbeLaunchOutcome.FAILED_IMMEDIATELY
        } catch (_: SecurityException) {
            ProbeLaunchOutcome.FAILED_IMMEDIATELY
        } finally {
            if (!registered) runCatching { channel.close() }
        }
    }

    private fun computeNextSelectTimeoutMs(
        nowNanos: Long,
        inFlight: Map<SelectionKey, PendingProbe>,
        scanDeadlineNanos: Long,
        priorityReleaseNanos: Long?,
    ): Long {
        var earliest = scanDeadlineNanos
        if (priorityReleaseNanos != null && priorityReleaseNanos < earliest) {
            earliest = priorityReleaseNanos
        }
        for (probe in inFlight.values) {
            if (probe.deadlineNanos < earliest) {
                earliest = probe.deadlineNanos
            }
        }
        val remainingNanos = (earliest - nowNanos).coerceAtLeast(1L)
        return ((remainingNanos + NANOS_PER_MS - 1L) / NANOS_PER_MS).coerceAtLeast(1L)
    }

    private fun closeKeyAndChannel(key: SelectionKey, channel: SocketChannel) {
        runCatching { key.cancel() }
        runCatching { channel.close() }
    }

    private enum class ProbeLaunchOutcome {
        CONNECTED_IMMEDIATELY,
        IN_FLIGHT,
        FAILED_IMMEDIATELY,
        RETRY_AFTER_DRAIN,
    }

    private data class PendingProbe(
        val ip: String,
        val wave: String,
        val address: InetSocketAddress,
        val plan: RoutePlan?,
        val hostDeadlineNanos: Long,
        val deadlineNanos: Long,
        val retry: Boolean = false,
    ) {
        val route get() = if (retry) plan?.fallbackRoute else plan?.firstRoute
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_SOCKETS: Int = 96
        const val DEFAULT_PRIORITY_HEAD_START_MS: Long = 150L
        private const val NANOS_PER_MS: Long = 1_000_000L

        internal fun resolveNumericSocketAddress(ip: String, port: Int): InetSocketAddress? =
            runCatching { numericAddress(ip)?.let { InetSocketAddress(it, port) } }.getOrNull()
    }
}
