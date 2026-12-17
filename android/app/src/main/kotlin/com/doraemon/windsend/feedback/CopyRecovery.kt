package com.doraemon.windsend.feedback

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.LocalCopy
import com.doraemon.windsend.clipboard.forRetention
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface RecoveryResult {
    data class Reply(val receipt: ClipboardReceipt, val origin: ClipboardOrigin) : RecoveryResult
    data class Download(val copy: ClipboardOutcome.SavedCopy) : RecoveryResult
    data object PartialText : RecoveryResult
    data object TextUnavailable : RecoveryResult
    data class Failed(val failure: OperationFailure) : RecoveryResult
}

/** Process-local recovery survives a background delivery without creating a second inbox. */
internal class CopyRecovery(
    private val diagnostics: DiagnosticRecorder,
    private val localCopy: LocalCopy,
    private val readIncomingText: suspend (String) -> HistoryTextContent,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private var pending by mutableStateOf(emptyList<CopyOffer>())
    val items get() = pending.filterNot { it.isRevoked }
    private class Attempt(val history: IncomingRecord?)
    private val active = mutableMapOf<String, Attempt>()

    // Notification delivery can finish on a worker while the window is consuming a selection.
    // The lock only protects admission and ownership. Never hold it across provider or history I/O.
    @Synchronized
    fun defer(offer: CopyOffer?, reason: String): Boolean {
        if (offer == null || offer.isRevoked || offer.target.opId in active) return false
        val retained = offer.forReview()
        val opId = retained.target.opId
        val others = items.filterNot { it.target.opId == opId }
        pending = listOf(retained) + others.take(MAX_INTERRUPTED_COPIES - 1)
        if (others.size == MAX_INTERRUPTED_COPIES) {
            diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_evicted", opId = others.last().target.opId,
                fields = mapOf("capacity" to MAX_INTERRUPTED_COPIES.toString()),
            )
        }
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.clipboard.copy_deferred", opId = opId,
            fields = mapOf(
                "reason" to reason, "pending" to items.size.toString(),
                "source" to when (retained.target.source) {
                    is CopySource.ReceivedClip -> "local"
                    is CopySource.HistoryText -> "history"
                    is CopySource.SavedFile -> "download"
                },
            ),
        )
        return true
    }

    @Synchronized
    fun forget(opId: String, reason: String) {
        if (pending.none { it.target.opId == opId }) return
        pending = pending.filterNot { it.isRevoked || it.target.opId == opId }
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.CLIPBOARD,
            event = "clipboard.recovery.removed", opId = opId, fields = mapOf("reason" to reason),
        )
    }

    @Synchronized
    fun discard(record: IncomingRecord) {
        // Purge the body as well as hiding the action. A different result may share a trace id.
        pending = pending.filterNot { it.target.source.history === record }
        active.entries.removeAll { it.value.history === record }
    }

    @Synchronized
    fun consume(opId: String) {
        active.remove(opId)
        forget(opId, "history_copy")
    }

    @Synchronized
    private fun claim(id: String, history: IncomingRecord? = null): Attempt? {
        if (id in active) return null
        return Attempt(history).also { active[id] = it }
    }

    @Synchronized
    private fun claim(offer: CopyOffer, fromReview: Boolean): Attempt? {
        if (offer.isRevoked || fromReview && pending.none { it === offer }) return null
        val attempt = claim(offer.target.opId, offer.target.source.history) ?: return null
        forget(offer.target.opId, "selected")
        return attempt
    }

    @Synchronized
    private fun owns(id: String, attempt: Attempt) = active[id] === attempt

    @Synchronized
    private fun release(id: String, attempt: Attempt) = active.remove(id, attempt)

    // History can reuse a file long after its offer has gone. Share only the in-flight
    // claim with home, leaving the offer intact until the caller confirms a successful copy.
    suspend fun <T : Any> withCopyClaim(opId: String, publish: suspend (requestedAtMillis: Long) -> T): T? {
        val attempt = claim(opId)
        if (attempt == null) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.CLIPBOARD,
                event = "clipboard.recovery.skipped", opId = opId,
                fields = mapOf("source" to "history", "reason" to "copy_in_progress"),
            )
            return null
        }
        try {
            val at = nowMillis()
            val result = withContext(DiagnosticOperationContext(opId)) { publish(at) }
            return result.takeIf { owns(opId, attempt) }
        } finally {
            release(opId, attempt)
        }
    }

    fun start(
        scope: CoroutineScope,
        offer: CopyOffer,
        fromReview: Boolean,
        onStart: () -> Unit,
        onResult: (RecoveryResult) -> Unit,
    ) {
        if (!scope.isActive) return
        val attempt = claim(offer, fromReview) ?: return
        val opId = offer.target.opId
        val requestedAt = nowMillis()
        onStart()
        scope.launch(DiagnosticOperationContext(opId)) {
            diagnostics.record(
                level = DiagnosticLevel.INFO, stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_received", opId = opId,
                fields = mapOf("entry" to if (fromReview) "review" else "feedback"),
            )
            val result = try {
                publish(offer, attempt, requestedAt)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN, stage = DiagnosticStage.UI, opId = opId,
                    event = "ui.clipboard.copy_received.failed", fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                RecoveryResult.Failed(OperationFailure.from(error))
            }
            if (!release(opId, attempt) || offer.isRevoked || !isActive) return@launch
            if (result is RecoveryResult.Failed) defer(offer, "exception")
            onResult(result)
        }.invokeOnCompletion {
            if (release(opId, attempt) && (fromReview || !scope.isActive)) defer(offer, "cancelled")
        }
    }

    private suspend fun publish(offer: CopyOffer, attempt: Attempt, at: Long): RecoveryResult {
        val opId = offer.target.opId
        // Deletion may win while the tap is queued or while a large reply is loading.
        fun ensureCurrent() {
            if (!owns(opId, attempt) || offer.isRevoked) throw CancellationException("Copy withdrawn")
        }
        ensureCurrent()
        val reply = when (offer) {
            is CopyOffer.Download -> return RecoveryResult.Download(localCopy.publishFile(offer.source, at))
            is CopyOffer.Reply -> offer
        }
        val clip = when (val source = reply.source) {
            is CopySource.ReceivedClip -> source
            is CopySource.HistoryText -> when (val content = readIncomingText(opId)) {
                is HistoryTextContent.Complete -> {
                    ensureCurrent()
                    CopySource.ReceivedClip(RemoteClip.Text(content.text), source.history)
                }
                is HistoryTextContent.Partial -> return skipped(opId, "partial_text", RecoveryResult.PartialText)
                HistoryTextContent.Unavailable -> return skipped(opId, "text_unavailable", RecoveryResult.TextUnavailable)
            }
        }
        val written = localCopy.publishClip(clip, at)
        // A local write cannot report a second clipboard swap.
        val origin = reply.origin as? ClipboardOrigin.Shortcut ?: ClipboardOrigin.Copy(offer.peer)
        return RecoveryResult.Reply(written.receipt.forRetention(), origin)
    }

    private fun skipped(opId: String, reason: String, result: RecoveryResult): RecoveryResult {
        diagnostics.record(
            level = DiagnosticLevel.WARN, stage = DiagnosticStage.CLIPBOARD,
            event = "clipboard.recovery.skipped", opId = opId,
            fields = mapOf("source" to "history", "reason" to reason),
        )
        return result
    }

    private companion object {
        const val MAX_INTERRUPTED_COPIES = 8
    }
}
