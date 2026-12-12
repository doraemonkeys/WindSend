package com.doraemon.windsend.diagnostics

import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Coroutine-scoped diagnostic correlation identifier linking multi-layer traces (UI ->
 * `DeviceActionExecutor` -> `WindSendClient` -> `TransportRouter` -> `RelayConnector` /
 * `LanDiscoveryService` / `FileUploader` / `FileDownloader` / storage) under one filterable `opId`.
 *
 * Uses `kotlin-stdlib` coroutine context primitives directly so `:core:diagnostics` stays decoupled
 * from `kotlinx-coroutines-core`.
 */
class DiagnosticOperationContext(
    val opId: String,
    val requestTiming: RequestTiming? = null,
) : AbstractCoroutineContextElement(Key) {
    init {
        require(opId.isNotBlank()) { "Diagnostic opId must not be blank" }
    }

    companion object Key : CoroutineContext.Key<DiagnosticOperationContext>
}

/** A selection may involve arbitrary user dwell. Keep both the total and the post-selection delay. */
data class RequestTiming(
    val entry: String,
    val startedNanos: Long = System.nanoTime(),
    val selectedNanos: Long? = null,
) {
    fun dispatchFields(nowNanos: Long = System.nanoTime()): Map<String, String> = buildMap {
        fun elapsed(start: Long) = TimeUnit.NANOSECONDS.toMillis((nowNanos - start).coerceAtLeast(0L)).toString()
        put("entry", entry)
        put("entryToRequestMs", elapsed(startedNanos))
        selectedNanos?.let { put("selectionToRequestMs", elapsed(it)) }
    }
}

suspend fun currentDiagnosticOpId(): String? = coroutineContext[DiagnosticOperationContext]?.opId
