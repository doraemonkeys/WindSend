package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

sealed interface EndpointReachability {
    data object Unknown : EndpointReachability

    data class Reachable(val checkedAtEpochMs: Long) : EndpointReachability

    // A device can be offline or busy even when the route to its relay is healthy.
    data class Unavailable(val errorKind: DiagnosticErrorKind, val checkedAtEpochMs: Long) : EndpointReachability
}

/** Per-device session availability and single-flight LAN rediscovery. */
class DeviceConnectionState {
    private data class Observations(
        val generation: Long,
        val direct: EndpointReachability = EndpointReachability.Unknown,
        val relay: EndpointReachability = EndpointReachability.Unknown,
        val acceptedScanGeneration: Long? = null,
    )

    @Volatile
    private var observations = Observations(0L)
    private val scans = ConcurrentHashMap<Long, CompletableDeferred<RediscoveryOutcome>>()

    val directReachability get() = observations.direct
    val relayReachability get() = observations.relay

    // Both observations belong to the same network. A late prewarm or tunnel must not roll
    // either one back, even if its wall-clock completion time is newer.
    @Synchronized
    private fun update(generation: Long, change: (Observations) -> Observations) {
        val previous = observations
        if (generation < previous.generation) return
        observations = change(if (generation == previous.generation) previous else Observations(generation))
    }

    fun recordDirectSuccess(epochMs: Long, networkGeneration: Long) = update(networkGeneration) {
        it.copy(direct = EndpointReachability.Reachable(epochMs))
    }

    fun recordDirectFailure(errorKind: DiagnosticErrorKind, epochMs: Long, networkGeneration: Long) = update(networkGeneration) {
        it.copy(direct = EndpointReachability.Unavailable(errorKind, epochMs))
    }

    fun recordRelaySuccess(epochMs: Long, networkGeneration: Long) = update(networkGeneration) {
        it.copy(relay = EndpointReachability.Reachable(epochMs))
    }

    fun recordRelayFailure(errorKind: DiagnosticErrorKind, epochMs: Long, networkGeneration: Long) = update(networkGeneration) {
        it.copy(relay = EndpointReachability.Unavailable(errorKind, epochMs))
    }

    // Independent scans can both verify on the new LAN. Once its own scan commits, a
    // previous LAN's scan must not reset newer observations, even if the IP didn't change.
    @Synchronized
    internal fun acceptRediscovery(scanGeneration: Long, verified: VerifiedLanEndpoint): Boolean {
        val current = observations
        if (verified.networkGeneration < current.generation) return false
        val sameNetwork = verified.networkGeneration == current.generation
        if (sameNetwork && current.acceptedScanGeneration != null && current.acceptedScanGeneration > scanGeneration) {
            return false
        }
        val base = if (sameNetwork) current else Observations(verified.networkGeneration)
        observations = base.copy(direct = EndpointReachability.Unknown, acceptedScanGeneration = scanGeneration)
        return true
    }

    @Synchronized
    fun resetAll() {
        observations = Observations(observations.generation)
    }

    fun shouldPreferRelayFirst(
        nowEpochMs: Long,
        currentNetworkGeneration: Long,
        directFailureTtlMs: Long = DEFAULT_DIRECT_FAILURE_TTL_MS,
    ): Boolean {
        val current = observations
        if (current.generation != currentNetworkGeneration || current.relay !is EndpointReachability.Reachable) return false
        val direct = current.direct as? EndpointReachability.Unavailable ?: return false
        return nowEpochMs - direct.checkedAtEpochMs in 0L..directFailureTtlMs
    }

    /**
     * Only callers on the same LAN generation may share a device scan.
     *
     * The first caller executes [scan]; concurrent callers share the in-flight result. Cancelling a
     * follower only cancels its own await, and cancelling the leader wakes surviving followers to
     * elect a new leader rather than propagating the leader's [CancellationException].
     */
    internal suspend fun runSingleFlightRediscovery(
        scanGeneration: Long,
        scan: suspend () -> VerifiedLanEndpoint?,
    ): VerifiedLanEndpoint? {
        while (true) {
            currentCoroutineContext().ensureActive()
            val owned = CompletableDeferred<RediscoveryOutcome>()
            val shared = scans.putIfAbsent(scanGeneration, owned)
            if (shared != null) {
                return when (val outcome = shared.await()) {
                    is RediscoveryOutcome.Completed -> outcome.verified
                    is RediscoveryOutcome.Failed -> throw outcome.error
                    RediscoveryOutcome.LeaderCancelled -> continue
                }
            }

            var finalOutcome: RediscoveryOutcome = RediscoveryOutcome.LeaderCancelled
            return try {
                val verified = scan()
                finalOutcome = RediscoveryOutcome.Completed(verified)
                verified
            } catch (err: CancellationException) {
                finalOutcome = RediscoveryOutcome.LeaderCancelled
                throw err
            } catch (err: Throwable) {
                finalOutcome = RediscoveryOutcome.Failed(err)
                throw err
            } finally {
                // Remove before waking followers so they can immediately replace a cancelled leader.
                scans.remove(scanGeneration, owned)
                owned.complete(finalOutcome)
            }
        }
    }

    private sealed interface RediscoveryOutcome {
        data class Completed(val verified: VerifiedLanEndpoint?) : RediscoveryOutcome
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
