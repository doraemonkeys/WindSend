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
 * Unified high-frequency action execution engine mirroring WindSend's single-retry LAN rediscovery
 * policy without coupling business retries to UI widgets.
 *
 * Policy:
 * - Executes [block] directly against the device's current profile (zero pre-flight overhead).
 * - On the first failure only, if `profile.autoSelect` is enabled, the device is not relay-only,
 *   the phone has a LAN transport, and `error.errorKind` triggers LAN rediscovery
 *   (`NETWORK_UNREACHABLE`, `TIMEOUT`, `AUTH_UNAUTHORIZED`), runs a deduplicated single-flight
 *   `findServer()`, persists the discovered IP via [onIpDiscovered], and retries once.
 * - Also exposes [tryBackgroundRediscovery] so a direct-to-relay fallback on Wi-Fi can self-heal
 *   a DHCP IP change asynchronously without delaying the user's current tap.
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
        shouldRediscover: (ProtocolException) -> Boolean = { it.errorKind.triggersLanRediscovery },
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
                        profile.autoSelect &&
                        !profile.isRelayOnly &&
                        networkEnvironment.snapshot().hasLanTransport &&
                        shouldRediscover(err)

                    if (!canRediscover) {
                        trace.fail(
                            errorKind = err.errorKind,
                            event = "device_action.$actionName.failed",
                            throwable = err,
                            fields = mapOf(
                                "attempts" to (attempt + 1).toString(),
                                "rediscovered" to (attempt > 0).toString(),
                            ),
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
