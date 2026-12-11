package com.doraemon.windsend.protocol.device

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.SystemDiagnosticClock
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import kotlinx.coroutines.CancellationException

/**
 * Unified high-frequency action execution engine mirroring WindSend's single-retry LAN rediscovery
 * policy without coupling business retries to UI widgets.
 *
 * Policy:
 * - Executes [block] directly against the device's current endpoint (zero pre-flight overhead).
 * - On the first failure only, if `profile.autoSelect` is enabled and `error.errorKind` triggers
 *   LAN rediscovery (`NETWORK_UNREACHABLE`, `TIMEOUT`, `AUTH_UNAUTHORIZED`), runs a deduplicated
 *   single-flight `findServer()`, persists the discovered IP via [onIpDiscovered], and retries once.
 * - Never retries TLS handshake mismatches, framing errors, relay busy/offline errors, or
 *   coroutine cancellations.
 */
class DeviceActionExecutor(
    private val discoveryService: DeviceDiscoveryService,
    private val runtimeRegistry: DeviceRuntimeRegistry,
    private val diagnostics: DiagnosticRecorder,
    private val clock: DiagnosticClock = SystemDiagnosticClock,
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
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.CONNECTION,
            event = "device_action.$actionName.start",
            deviceId = profile.id,
            fields = mapOf(
                "autoSelect" to profile.autoSelect.toString(),
                "endpoint" to profile.endpoint.authority,
            ),
        )

        var attempt = 0
        while (true) {
            try {
                val result = block(profile)
                runtimeState.recordDirectSuccess(clock.epochMillis())
                trace.complete(
                    event = "device_action.$actionName.complete",
                    fields = mapOf(
                        "attempts" to (attempt + 1).toString(),
                        "endpoint" to profile.endpoint.authority,
                    ),
                )
                return result
            } catch (err: CancellationException) {
                throw err
            } catch (err: ProtocolException) {
                runtimeState.recordDirectFailure(err.errorKind, clock.epochMillis())
                val canRediscover = attempt == 0 &&
                    profile.autoSelect &&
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
                    fields = mapOf("newEndpoint" to profile.endpoint.authority),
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
    }
}
