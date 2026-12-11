package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

sealed interface EndpointReachability {
    data object Unknown : EndpointReachability

    data class Reachable(
        val checkedAtEpochMs: Long,
        val networkGeneration: Long,
    ) : EndpointReachability

    data class Unreachable(
        val errorKind: DiagnosticErrorKind,
        val checkedAtEpochMs: Long,
        val networkGeneration: Long,
    ) : EndpointReachability
}

/**
 * Ephemeral in-memory reachability and single-flight LAN rediscovery state for a single
 * [DeviceProfile].
 *
 * Reachability observations are scoped to a monotonic `networkGeneration` and a bounded TTL so
 * switching back to home Wi-Fi or waking a desktop immediately resumes high-speed Direct LAN
 * without getting stuck on a stale relay route.
 */
class DeviceConnectionState {
    private val directRef = AtomicReference<EndpointReachability>(EndpointReachability.Unknown)
    private val relayRef = AtomicReference<EndpointReachability>(EndpointReachability.Unknown)
    private val rediscoveryMutex = Mutex()
    private var inFlightRediscovery: CompletableDeferred<RediscoveryOutcome>? = null

    val directReachability: EndpointReachability
        get() = directRef.get()

    val relayReachability: EndpointReachability
        get() = relayRef.get()

    fun recordDirectSuccess(epochMs: Long, networkGeneration: Long = 0L) {
        directRef.set(
            EndpointReachability.Reachable(
                checkedAtEpochMs = epochMs,
                networkGeneration = networkGeneration,
            ),
        )
    }

    fun recordDirectFailure(
        errorKind: DiagnosticErrorKind,
        epochMs: Long,
        networkGeneration: Long = 0L,
    ) {
        directRef.set(
            EndpointReachability.Unreachable(
                errorKind = errorKind,
                checkedAtEpochMs = epochMs,
                networkGeneration = networkGeneration,
            ),
        )
    }

    fun recordRelaySuccess(epochMs: Long, networkGeneration: Long = 0L) {
        relayRef.set(
            EndpointReachability.Reachable(
                checkedAtEpochMs = epochMs,
                networkGeneration = networkGeneration,
            ),
        )
    }

    fun recordRelayFailure(
        errorKind: DiagnosticErrorKind,
        epochMs: Long,
        networkGeneration: Long = 0L,
    ) {
        relayRef.set(
            EndpointReachability.Unreachable(
                errorKind = errorKind,
                checkedAtEpochMs = epochMs,
                networkGeneration = networkGeneration,
            ),
        )
    }

    fun resetDirectStatus() {
        directRef.set(EndpointReachability.Unknown)
    }

    fun resetAll() {
        directRef.set(EndpointReachability.Unknown)
        relayRef.set(EndpointReachability.Unknown)
    }

    /**
     * Returns `true` only when Direct LAN failed recently on the *exact same* network generation
     * within [directFailureTtlMs] AND Relay already succeeded on that same network generation.
     */
    fun shouldPreferRelayFirst(
        nowEpochMs: Long,
        currentNetworkGeneration: Long,
        directFailureTtlMs: Long = DEFAULT_DIRECT_FAILURE_TTL_MS,
    ): Boolean {
        val direct = directRef.get() as? EndpointReachability.Unreachable ?: return false
        if (direct.networkGeneration != currentNetworkGeneration) return false
        val elapsed = nowEpochMs - direct.checkedAtEpochMs
        if (elapsed < 0L || elapsed > directFailureTtlMs) return false

        val relay = relayRef.get() as? EndpointReachability.Reachable ?: return false
        return relay.networkGeneration == currentNetworkGeneration
    }

    /**
     * Deduplicates concurrent `findServer()` LAN scans for the same device.
     *
     * The first caller executes [scan]; concurrent callers share the in-flight result. Cancelling a
     * follower only cancels its own await, and cancelling the leader wakes surviving followers to
     * elect a new leader rather than propagating the leader's [CancellationException].
     */
    suspend fun runSingleFlightRediscovery(scan: suspend () -> String?): String? {
        while (true) {
            var leaderDeferred: CompletableDeferred<RediscoveryOutcome>? = null
            val sharedDeferred = rediscoveryMutex.withLock {
                val existing = inFlightRediscovery
                if (existing != null && existing.isActive) {
                    existing
                } else {
                    CompletableDeferred<RediscoveryOutcome>().also { created ->
                        inFlightRediscovery = created
                        leaderDeferred = created
                    }
                }
            }

            if (leaderDeferred == null) {
                return when (val outcome = sharedDeferred.await()) {
                    is RediscoveryOutcome.Completed -> outcome.ip
                    is RediscoveryOutcome.Failed -> throw outcome.error
                    RediscoveryOutcome.LeaderCancelled -> continue
                }
            }

            val owned = leaderDeferred
            var finalOutcome: RediscoveryOutcome = RediscoveryOutcome.LeaderCancelled
            return try {
                val discoveredIp = scan()
                finalOutcome = RediscoveryOutcome.Completed(discoveredIp)
                discoveredIp
            } catch (err: CancellationException) {
                finalOutcome = RediscoveryOutcome.LeaderCancelled
                throw err
            } catch (err: Throwable) {
                finalOutcome = RediscoveryOutcome.Failed(err)
                throw err
            } finally {
                // Clear inFlightRediscovery BEFORE completing owned under NonCancellable so woken
                // followers immediately see a cleared slot and can elect a new leader cleanly.
                withContext(NonCancellable) {
                    rediscoveryMutex.withLock {
                        if (inFlightRediscovery === owned) {
                            inFlightRediscovery = null
                        }
                    }
                    owned.complete(finalOutcome)
                }
            }
        }
    }

    private sealed interface RediscoveryOutcome {
        data class Completed(val ip: String?) : RediscoveryOutcome
        data class Failed(val error: Throwable) : RediscoveryOutcome
        data object LeaderCancelled : RediscoveryOutcome
    }

    companion object {
        const val DEFAULT_DIRECT_FAILURE_TTL_MS: Long = 45_000L
    }
}

/**
 * Process-wide registry mapping stable [DeviceProfile.id] values to ephemeral [DeviceConnectionState].
 */
class DeviceRuntimeRegistry {
    private val states = ConcurrentHashMap<String, DeviceConnectionState>()

    fun stateFor(deviceId: String): DeviceConnectionState {
        return states.computeIfAbsent(deviceId) { DeviceConnectionState() }
    }

    fun resetDevice(deviceId: String) {
        states[deviceId]?.resetAll()
    }

    fun remove(deviceId: String) {
        states.remove(deviceId)
    }
}
