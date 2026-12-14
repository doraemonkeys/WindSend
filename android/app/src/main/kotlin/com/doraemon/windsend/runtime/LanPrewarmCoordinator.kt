package com.doraemon.windsend.runtime

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.transport.NetworkResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Low-overhead post-first-frame LAN reachability prewarmer that heals stale DHCP IPs ahead of
 * the user's first tap without slowing cold start or triggering unwanted relay traffic.
 *
 * High-frequency LAN protection guarantees:
 * - Strictly direct-only probe with a short timeout ([pingTimeoutMs]); never falls back to Relay
 *   and never writes `recordDirectFailure` so a brief blip never forces Relay-first.
 * - Skips completely on cellular-only networks (`!hasLanTransport`), for relay-only devices, or
 *   when `autoSelect` is disabled.
 * - Deduplicated per `(deviceId, networkGeneration)` with a long cooldown ([cooldownMs]) so a
 *   sleeping desktop never causes repeated 254-IP subnet storms across rapid app switches, while
 *   returning from cellular to Wi-Fi bumps `networkGeneration` and probes immediately.
 * - Reuses `DeviceActionExecutor.tryBackgroundRediscovery` single-flight scanning so an immediate
 *   user tap joins the in-flight scan instead of launching a duplicate scan.
 */
class LanPrewarmCoordinator(
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
    private val networkEnvironment: NetworkEnvironmentProvider,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val isAppForeground: () -> Boolean,
    private val resolvePrimaryDevice: () -> DeviceProfile?,
    private val directPing: suspend (DeviceProfile, DeviceEndpoint, Int) -> NetworkResult<Unit>,
    private val backgroundRediscover: suspend (DeviceProfile) -> VerifiedLanEndpoint?,
    private val isTransferActive: () -> Boolean = { false },
    private val clockEpochMs: () -> Long = System::currentTimeMillis,
    private val pingTimeoutMs: Int = DEFAULT_PING_TIMEOUT_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private val lock = Any()
    private var lastAttemptKey: AttemptKey? = null
    private var lastAttemptEpochMs: Long = 0L
    private var inFlightJob: Job? = null

    fun triggerIfEligible(reason: String): Boolean {
        if (!isAppForeground() || isTransferActive()) return false
        val network = networkEnvironment.snapshot()
        if (!network.hasLanTransport) return false

        val profile = resolvePrimaryDevice() ?: return false
        val directEndpoint = profile.directEndpointOrNull ?: return false
        if (!profile.autoSelect || profile.isRelayOnly) return false

        val now = clockEpochMs()
        val key = AttemptKey(deviceId = profile.id, networkGeneration = network.generation)

        val shouldStart = synchronized(lock) {
            if (inFlightJob?.isActive == true) {
                false
            } else if (lastAttemptKey == key && (now - lastAttemptEpochMs) in 0L until cooldownMs) {
                false
            } else {
                lastAttemptKey = key
                lastAttemptEpochMs = now
                true
            }
        }
        if (!shouldStart) return false

        val job = scope.launch {
            runPrewarm(
                profile = profile,
                directEndpoint = directEndpoint,
                networkGeneration = network.generation,
                reason = reason,
            )
        }
        synchronized(lock) {
            inFlightJob = job
        }
        return true
    }

    private suspend fun runPrewarm(
        profile: DeviceProfile,
        directEndpoint: DeviceEndpoint,
        networkGeneration: Long,
        reason: String,
    ) {
        val opId = diagnostics.nextOperationId()
        val startNanos = System.nanoTime()
        val result = try {
            directPing(profile, directEndpoint, pingTimeoutMs)
        } catch (err: CancellationException) {
            throw err
        } catch (_: Exception) {
            // A failed local setup must not poison routing state or trigger a subnet scan.
            return
        }
        val observed = result.networkGeneration
        if (observed != null) {
            val current = networkEnvironment.snapshot()
            if (!current.hasLanTransport || current.generation != observed) {
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.DISCOVERY,
                    event = "lan_prewarm.stale_network",
                    opId = opId,
                    deviceId = profile.id,
                    fields = mapOf(
                        "startGeneration" to networkGeneration.toString(),
                        "probeGeneration" to observed.toString(),
                        "currentGeneration" to current.generation.toString(),
                    ),
                )
                return
            }
            moveCooldown(profile.id, networkGeneration, observed)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
        if (result is NetworkResult.Success) {
            runtimeRegistry.stateFor(profile.id).recordDirectSuccess(clockEpochMs(), result.networkGeneration)
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.DISCOVERY,
                event = "lan_prewarm.direct_ok",
                opId = opId,
                deviceId = profile.id,
                durationMs = elapsedMs,
                fields = mapOf(
                    "reason" to reason,
                    "networkGeneration" to result.networkGeneration.toString(),
                    "endpoint" to directEndpoint.authority,
                ),
            )
        } else if (result is NetworkResult.Failure) {
            val err = result.error
            if (observed == null || !err.errorKind.triggersLanRediscovery) {
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.DISCOVERY,
                    event = "lan_prewarm.skipped_non_rediscovery",
                    opId = opId,
                    deviceId = profile.id,
                    durationMs = elapsedMs,
                    errorKind = err.errorKind,
                    fields = mapOf("reason" to reason, "networkGeneration" to (observed?.toString() ?: "unselected")),
                )
                return
            }
            if (!isAppForeground() || isTransferActive()) return

            val discovered = try {
                withContext(DiagnosticOperationContext(opId)) {
                    backgroundRediscover(profile)
                }
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                null
            }
            val current = networkEnvironment.snapshot()
            val healed = discovered?.takeIf { it.isCurrent(current) }
            if (healed != null) moveCooldown(profile.id, observed, healed.networkGeneration)
            val totalMs = TimeUnit.NANOSECONDS.toMillis((System.nanoTime() - startNanos).coerceAtLeast(0L))
            diagnostics.record(
                level = if (healed != null) DiagnosticLevel.INFO else DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.DISCOVERY,
                event = if (healed != null) "lan_prewarm.healed_ip" else "lan_prewarm.unreachable",
                opId = opId,
                deviceId = profile.id,
                durationMs = totalMs,
                fields = mapOf(
                    "reason" to reason,
                    "probeGeneration" to observed.toString(),
                    "verifiedGeneration" to (discovered?.networkGeneration?.toString() ?: "none"),
                    "currentGeneration" to current.generation.toString(),
                    "triggerError" to err.errorKind.name,
                    "healed" to (healed != null).toString(),
                ),
            )
        }
    }

    // Android may publish its first LAN during either dial. Charge the cooldown to
    // the LAN we actually tried, without suppressing a later move to another LAN.
    private fun moveCooldown(deviceId: String, from: Long, to: Long) {
        if (from == to) return
        synchronized(lock) {
            if (lastAttemptKey == AttemptKey(deviceId, from)) lastAttemptKey = AttemptKey(deviceId, to)
        }
    }

    private data class AttemptKey(
        val deviceId: String,
        val networkGeneration: Long,
    )

    companion object {
        const val DEFAULT_PING_TIMEOUT_MS: Int = 800
        const val DEFAULT_COOLDOWN_MS: Long = 10L * 60L * 1000L
    }
}
