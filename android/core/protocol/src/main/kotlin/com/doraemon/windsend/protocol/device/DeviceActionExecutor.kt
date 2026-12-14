package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

interface DeviceProfileStore {
    fun findById(deviceId: String): DeviceProfile?

    /** Evaluate [transform] once under the write lock. Null rejects the update and the retry. */
    suspend fun updateById(deviceId: String, transform: (DeviceProfile) -> DeviceProfile?): DeviceProfile?
}

/**
 * Start with the cached address so a healthy LAN costs no extra round trip. Rediscovery
 * re-executes the whole action once, so both the failed RPC and any earlier transfer steps
 * must be safe to repeat. Callers can veto a restart but cannot override the wire outcome.
 */
class DeviceActionExecutor(
    private val discoveryService: DeviceDiscoveryService,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val diagnostics: DiagnosticRecorder,
    private val profiles: DeviceProfileStore,
    private val networkEnvironment: NetworkEnvironmentProvider = NetworkEnvironmentProvider.DefaultLan,
) {
    suspend fun <T> execute(
        deviceId: String,
        actionName: String,
        localDeviceName: String,
        profileForAction: (DeviceProfile) -> DeviceProfile = { it },
        canRestart: () -> Boolean = { true },
        block: suspend (DeviceProfile) -> T,
    ): T {
        val source = profiles.findById(deviceId)
            ?: throw IllegalStateException("Device '$deviceId' no longer exists")
        var profile = profileForAction(source)
        val runtimeState = runtimeRegistry.stateFor(profile.id)
        val operation = coroutineContext[DiagnosticOperationContext]
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.CONNECTION,
            event = "device_action.$actionName.start",
            opId = operation?.opId,
            deviceId = profile.id,
            fields = buildMap {
                // Measure once at dispatch, before any retries, after URI and route preparation.
                operation?.requestTiming?.let { putAll(it.dispatchFields()) }
                put("autoSelect", profile.autoSelect.toString())
                put("endpoint", profile.displayAuthority)
                put("relayEnabled", profile.canUseRelay.toString())
            },
        )

        return withContext(DiagnosticOperationContext(trace.opId)) {
            var attempt = 0
            while (true) {
                try {
                    val result = block(profile)
                    trace.complete(
                        event = "device_action.$actionName.complete",
                        fields = mapOf(
                            "attempts" to (attempt + 1).toString(),
                            "endpoint" to profile.displayAuthority,
                        ),
                    )
                    return@withContext result
                } catch (err: CancellationException) {
                    throw err
                } catch (err: ProtocolException) {
                    val network = networkEnvironment.snapshot()
                    val canRediscover = attempt == 0 &&
                        err !is ProtocolException.UnconfirmedClipboardWrite &&
                        err.errorKind.triggersLanRediscovery &&
                        canRestart() &&
                        profile.autoSelect &&
                        !profile.isRelayOnly &&
                        network.hasLanTransport

                    if (!canRediscover) {
                        trace.fail(
                            errorKind = err.errorKind,
                            event = "device_action.$actionName.failed",
                            throwable = err,
                            fields = buildMap {
                                put("attempts", (attempt + 1).toString())
                                put("rediscovered", (attempt > 0).toString())
                                if (err is ProtocolException.UnconfirmedClipboardWrite) {
                                    put("writeKind", err.operation.name)
                                    put("phase", err.phase.name)
                                    put("retrySkipped", "unconfirmed_write")
                                }
                            },
                        )
                        throw err
                    }

                    trace.milestone(
                        event = "device_action.$actionName.rediscover.start",
                        fields = mapOf("triggerError" to err.errorKind.name),
                    )
                    val hit = runtimeState.findOnNetwork(source, localDeviceName, network.generation)
                    if (hit == null) {
                        trace.fail(
                            errorKind = err.errorKind,
                            event = "device_action.$actionName.rediscover.miss",
                            throwable = err,
                        )
                        throw err
                    }

                    profile = profileForAction(hit.profile)
                    trace.milestone(
                        event = "device_action.$actionName.rediscover.hit",
                        fields = mapOf("newEndpoint" to profile.displayAuthority),
                    )
                    attempt++
                } catch (err: Throwable) {
                    trace.fail(
                        errorKind = DiagnosticErrorKind.UNKNOWN,
                        event = "device_action.$actionName.failed",
                        throwable = err,
                    )
                    throw err
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable")
        }
    }

    private data class RediscoveryHit(val profile: DeviceProfile, val verified: VerifiedLanEndpoint)

    private suspend fun DeviceConnectionState.findOnNetwork(
        source: DeviceProfile,
        localDeviceName: String,
        scanGeneration: Long,
    ): RediscoveryHit? {
        val verified = runSingleFlightRediscovery(scanGeneration) {
            val result = discoveryService.findServer(source, localDeviceName)
                ?: return@runSingleFlightRediscovery null
            // A scan can wait behind another device's disk write. Decide at publication,
            // and share that decision so followers never write or clear routing state again.
            val updated = profiles.updateById(source.id) { current ->
                if (!result.isCurrent(networkEnvironment.snapshot()) ||
                    !current.matchesDiscovery(source, result) ||
                    (current.ip != source.ip && current.ip != result.endpoint.host) ||
                    !acceptRediscovery(scanGeneration, result)
                ) return@updateById null
                if (current.ip == result.endpoint.host) current else current.withUpdatedIp(result.endpoint.host)
            }
            val network = networkEnvironment.snapshot()
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.DISCOVERY,
                event = when {
                    !result.isCurrent(network) -> "device_action.rediscover.stale_network"
                    updated == null -> "device_action.rediscover.superseded"
                    else -> "device_action.rediscover.accepted"
                },
                opId = currentDiagnosticOpId(),
                deviceId = source.id,
                fields = mapOf(
                    "scanGeneration" to scanGeneration.toString(),
                    "verifiedGeneration" to result.networkGeneration.toString(),
                    "currentGeneration" to network.generation.toString(),
                    "hasLanTransport" to network.hasLanTransport.toString(),
                ),
            )
            result.takeIf { updated != null }
        } ?: return null
        // Disk persistence and waiting for a leader can both outlive the verified network.
        val current = profiles.findById(source.id) ?: return null
        if (current.ip != verified.endpoint.host || !current.matchesDiscovery(source, verified)) return null
        if (!verified.isCurrent(networkEnvironment.snapshot())) return null
        return RediscoveryHit(current, verified)
    }

    private fun DeviceProfile.matchesDiscovery(source: DeviceProfile, result: VerifiedLanEndpoint): Boolean =
        autoSelect && isRelayOnly == source.isRelayOnly &&
            port == source.port && port == result.endpoint.port &&
            secretKeyHex == source.secretKeyHex && trustedCertificatePem == source.trustedCertificatePem

    /**
     * Runs a deduplicated single-flight LAN scan in the background after a direct-to-relay fallback
     * on Wi-Fi so DHCP IP changes heal automatically for the next user tap.
     */
    suspend fun tryBackgroundRediscovery(
        profile: DeviceProfile,
        localDeviceName: String,
    ): VerifiedLanEndpoint? {
        val network = networkEnvironment.snapshot()
        if (!profile.autoSelect || profile.isRelayOnly || !network.hasLanTransport) {
            return null
        }
        val runtimeState = runtimeRegistry.stateFor(profile.id)
        val opId = currentDiagnosticOpId() ?: diagnostics.nextOperationId()
        return withContext(DiagnosticOperationContext(opId)) {
            val discovered = try {
                runtimeState.findOnNetwork(profile, localDeviceName, network.generation)?.verified
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
                null
            }
            if (discovered != null) {
                diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.DISCOVERY,
                    event = "device_action.background_rediscover.hit",
                    opId = opId,
                    deviceId = profile.id,
                    fields = mapOf("newEndpoint" to discovered.endpoint.authority),
                )
            }
            discovered
        }
    }
}
