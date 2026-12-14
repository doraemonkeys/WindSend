package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlin.coroutines.CoroutineContext

/** Scan workers share one summary, including when a candidate has no route hint or its hint is stale. */
internal object AggregateRouteDiagnostics : CoroutineContext.Element, CoroutineContext.Key<AggregateRouteDiagnostics> {
    override val key get() = this
}

/** A backup can lose even after it starts. Keep its trigger until the dial has a single outcome. */
internal class TcpRouteTrace(
    private val recorder: DiagnosticRecorder,
    private val plan: RoutePlan,
    private val fallbackDelayMs: Long,
) {
    private class Fallback(val remainingMs: Int, val firstErrorType: String?)
    private var fallback: Fallback? = null

    fun fallbackStarted(error: Throwable?, remainingMs: Int) {
        fallback = Fallback(remainingMs, error?.javaClass?.simpleName)
    }

    suspend fun connected(path: Path, selected: RouteIdentity) {
        val level = if (fallback == null) DiagnosticLevel.DEBUG else DiagnosticLevel.INFO
        record(level, "tcp.network.connected") {
            // The physical candidate in a system dial's snapshot is not the network it used.
            put("selected", path.name)
            put("selectedNetwork", if (path == Path.SYSTEM) "system" else requireNotNull(selected.physical).name)
            put("selectedNetworkGeneration", selected.networkGeneration.toString())
            put("selectedRouteRevision", selected.routeRevision.toString())
        }
    }

    suspend fun failed(error: Exception) {
        if (error is CancellationException) {
            // The enclosing relay budget can expire before either dial reports its own timeout.
            if (error is TimeoutCancellationException && fallback != null) {
                record(DiagnosticLevel.INFO, "tcp.network.interrupted") { put("reason", "TIMEOUT") }
            }
            return
        }
        record(DiagnosticLevel.WARN, "tcp.network.failed") {
            put("errorType", error.javaClass.simpleName)
        }
    }

    private inline suspend fun record(
        level: DiagnosticLevel,
        event: String,
        outcome: MutableMap<String, String>.() -> Unit,
    ) {
        if (level.priority < recorder.minLevel.priority) return
        val planned = plan.key.identity
        recorder.record(
            level = level,
            stage = DiagnosticStage.CONNECTION,
            event = event,
            opId = currentDiagnosticOpId() ?: recorder.nextOperationId(),
            fields = buildMap {
                put("mode", plan.key.mode.wireTag)
                put("plannedPhysicalNetwork", requireNotNull(planned.physical).name)
                put("plannedNetworkGeneration", planned.networkGeneration.toString())
                put("plannedRouteRevision", planned.routeRevision.toString())
                put("first", plan.first.name)
                put("firstSource", plan.firstSource.name)
                put("firstVerified", plan.verified.toString())
                put("fallbackDelayMs", fallbackDelayMs.toString())
                fallback?.let { start ->
                    put("fallback", plan.fallback.name)
                    put("fallbackReason", if (start.firstErrorType == null) "FIRST_PENDING" else "FIRST_FAILED")
                    start.firstErrorType?.let { put("firstErrorType", it) }
                    put("remainingMsAtFallback", start.remainingMs.toString())
                }
                outcome()
            },
        )
    }
}
