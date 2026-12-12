package com.doraemon.windsend.share

import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.runtime.AppGraph
import kotlinx.coroutines.CoroutineScope

/** A new window observes the same session. Only clearing its owner ends foreground work. */
internal class ShareViewModel(createSession: (CoroutineScope) -> ShareSession?) : ViewModel() {
    val session = createSession(viewModelScope)

    override fun onCleared() {
        session?.close(ShareCloseReason.DESTROYED)
    }

    companion object {
        const val STATE_KEY = "share.checkpoint"
    }
}

internal fun shareViewModelFactory(graph: AppGraph, intent: Intent, savedState: Bundle?, intentNanos: Long) =
    viewModelFactory {
        initializer {
            ShareViewModel { scope -> createShareSession(scope, graph, intent, savedState, intentNanos) }
        }
    }

private fun createShareSession(
    scope: CoroutineScope,
    graph: AppGraph,
    intent: Intent,
    savedState: Bundle?,
    intentNanos: Long,
): ShareSession? {
    val diagnostics = graph.diagnostics
    val start = if (savedState == null) {
        ShareStart.Fresh(diagnostics.nextOperationId(), ShareIntentParser.target(intent))
    } else {
        ShareCheckpoint.restore(savedState.getString(ShareViewModel.STATE_KEY), diagnostics::nextOperationId)
    }
    val payload = ShareIntentParser.parse(intent)
    if (payload == SharedPayload.Empty) {
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.SHARE,
            event = "share.intent.empty",
            opId = start.shareOpId,
            fields = mapOf("action" to (intent.action ?: "null")),
        )
        return null
    }
    if (start is ShareStart.Fresh) {
        val files = payload as? SharedPayload.Files
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = "share.intent.received",
            opId = start.shareOpId,
            fields = mapOf(
                "fileCount" to (files?.uris?.size ?: 0).toString(),
                "hasText" to (payload is SharedPayload.TextOnly || files?.companionText != null).toString(),
                "directShare" to (start.target != ShareTarget.Standard).toString(),
            ),
        )
    }
    return ShareSession(
        scope = scope,
        devices = graph.deviceStoreState,
        start = start,
        payload = payload,
        transport = AppShareTransport(graph),
        diagnostics = diagnostics,
        intentNanos = intentNanos,
        retryDeviceLoad = { graph.retryDeviceLoad().join() },
    )
}
