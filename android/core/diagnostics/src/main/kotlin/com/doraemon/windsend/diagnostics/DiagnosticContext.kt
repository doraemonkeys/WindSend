package com.doraemon.windsend.diagnostics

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
) : AbstractCoroutineContextElement(Key) {
    init {
        require(opId.isNotBlank()) { "Diagnostic opId must not be blank" }
    }

    companion object Key : CoroutineContext.Key<DiagnosticOperationContext>
}

suspend fun currentDiagnosticOpId(): String? = coroutineContext[DiagnosticOperationContext]?.opId
