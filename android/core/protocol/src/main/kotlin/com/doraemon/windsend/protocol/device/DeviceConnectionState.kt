package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

sealed interface DirectReachability {
    data object Unknown : DirectReachability

    data class Reachable(val checkedAtEpochMs: Long) : DirectReachability

    data class Unreachable(
        val errorKind: DiagnosticErrorKind,
        val checkedAtEpochMs: Long,
    ) : DirectReachability
}

/**
 * Ephemeral in-memory connection and single-flight rediscovery state for a single [DeviceProfile].
 */
class DeviceConnectionState {
    private val reachabilityRef = AtomicReference<DirectReachability>(DirectReachability.Unknown)
    private val rediscoveryMutex = Mutex()
    private var inFlightRediscovery: CompletableDeferred<String?>? = null

    val directReachability: DirectReachability
        get() = reachabilityRef.get()

    fun recordDirectSuccess(epochMs: Long) {
        reachabilityRef.set(DirectReachability.Reachable(checkedAtEpochMs = epochMs))
    }

    fun recordDirectFailure(errorKind: DiagnosticErrorKind, epochMs: Long) {
        reachabilityRef.set(
            DirectReachability.Unreachable(
                errorKind = errorKind,
                checkedAtEpochMs = epochMs,
            ),
        )
    }

    fun resetDirectStatus() {
        reachabilityRef.set(DirectReachability.Unknown)
    }

    /**
     * Deduplicates concurrent `findServer()` LAN scans for the same device.
     *
     * The first caller executes [scan]; concurrent callers share the in-flight result. Cancelling a
     * follower only cancels its own await without tearing down the leader's scan.
     */
    suspend fun runSingleFlightRediscovery(scan: suspend () -> String?): String? {
        var leaderDeferred: CompletableDeferred<String?>? = null
        val sharedDeferred = rediscoveryMutex.withLock {
            val existing = inFlightRediscovery
            if (existing != null && existing.isActive) {
                existing
            } else {
                CompletableDeferred<String?>().also { created ->
                    inFlightRediscovery = created
                    leaderDeferred = created
                }
            }
        }

        if (leaderDeferred == null) {
            return sharedDeferred.await()
        }

        val owned = leaderDeferred
        return try {
            val discoveredIp = scan()
            owned.complete(discoveredIp)
            discoveredIp
        } catch (err: Throwable) {
            owned.completeExceptionally(err)
            throw err
        } finally {
            rediscoveryMutex.withLock {
                if (inFlightRediscovery === owned) {
                    inFlightRediscovery = null
                }
            }
        }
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

    fun remove(deviceId: String) {
        states.remove(deviceId)
    }
}
