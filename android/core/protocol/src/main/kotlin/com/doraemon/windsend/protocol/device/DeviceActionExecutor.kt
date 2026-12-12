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

/**
 * Start with the cached address so a healthy LAN costs no extra round trip. Rediscovery
 * re-executes the whole action once, so both the failed RPC and any earlier transfer steps
 * must be safe to repeat. Callers can veto a restart but cannot override the wire outcome.
 */
class DeviceActionExecutor(
    private val discoveryService: DeviceDiscoveryService,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val diagnostics: DiagnosticRecorder,
    private val networkEnvironment: NetworkEnvironmentProvider = NetworkEnvironmentProvider.DefaultLan,
) {
    suspend fun <T> execute(
        deviceId: String,
        actionName: String,
        localDeviceName: String,
        resolveProfile: () -> DeviceProfile?,
        onIpDiscovered: suspend (DeviceProfile, String) -> DeviceProfile,
        canRestart: () -> Boolean = { true },
        block: suspend (DeviceProfile) -> T,
    ): T {
        var profile = resolveProfile()
            ?: throw IllegalStateException("Device '$deviceId' no longer exists")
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
                    val canRediscover = attempt == 0 &&
                        err !is ProtocolException.UnconfirmedClipboardWrite &&
                        err.errorKind.triggersLanRediscovery &&
                        canRestart() &&
                        profile.autoSelect &&
                        !profile.isRelayOnly &&
                        networkEnvironment.snapshot().hasLanTransport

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
                    val newIp = runtimeState.runSingleFlightRediscovery {
                        discoveryService.findServer(
                            profile = profile,
                            localDeviceName = localDeviceName,
                        )
                    }
                    if (newIp.isNullOrBlank()) {
                        trace.fail(
                            errorKind = err.errorKind,
                            event = "device_action.$actionName.rediscover.miss",
                            throwable = err,
                        )
                        throw err
                    }

                    profile = onIpDiscovered(profile, newIp)
                    runtimeState.resetDirectStatus()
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

    /**
     * Runs a deduplicated single-flight LAN scan in the background after a direct-to-relay fallback
     * on Wi-Fi so DHCP IP changes heal automatically for the next user tap.
     */
    suspend fun tryBackgroundRediscovery(
        profile: DeviceProfile,
        localDeviceName: String,
        onIpDiscovered: suspend (DeviceProfile, String) -> DeviceProfile,
    ): String? {
        if (!profile.autoSelect || profile.isRelayOnly || !networkEnvironment.snapshot().hasLanTransport) {
            return null
        }
        val runtimeState = runtimeRegistry.stateFor(profile.id)
        val opId = currentDiagnosticOpId() ?: diagnostics.nextOperationId()
        return withContext(DiagnosticOperationContext(opId)) {
            val discovered = runCatching {
                runtimeState.runSingleFlightRediscovery {
                    discoveryService.findServer(profile = profile, localDeviceName = localDeviceName)
                }
            }.getOrNull()
            if (!discovered.isNullOrBlank()) {
                onIpDiscovered(profile, discovered)
                runtimeState.resetDirectStatus()
                diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.DISCOVERY,
                    event = "device_action.background_rediscover.hit",
                    opId = opId,
                    deviceId = profile.id,
                    fields = mapOf("newIp" to discovered),
                )
            }
            discovered
        }
    }
}
