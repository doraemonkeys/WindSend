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

internal enum class CopyDeferral {
    BACKGROUND, REPLACED, BATCH, LATE, EXCEPTION, CANCELLED,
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

    // Snapshot decisions under the lock. Redaction and diagnostic listeners must not delay other claims.
    fun defer(offer: CopyOffer?, reason: CopyDeferral): Boolean {
        if (offer == null) return false
        val opId = offer.target.opId
        val retained: CopyOffer
        val refreshed: Boolean
        val evictedId: String?
        val count: Int
        synchronized(this) {
            if (offer.isRevoked || opId in active) return false
            retained = offer.forReview()
            val current = items
            val others = current.filterNot { it.target.opId == opId }
            refreshed = current.size != others.size
            evictedId = others.getOrNull(MAX_INTERRUPTED_COPIES - 1)?.target?.opId
            pending = listOf(retained) + others.take(MAX_INTERRUPTED_COPIES - 1)
            count = pending.size
        }
        if (evictedId != null) {
            record("clipboard.recovery.evicted", evictedId) {
                put("capacity", MAX_INTERRUPTED_COPIES.toString())
            }
        }
        val level = if (refreshed) DiagnosticLevel.DEBUG else DiagnosticLevel.INFO
        record("clipboard.recovery.deferred", opId, level) {
            put("reason", reason.name.lowercase())
            put("change", if (refreshed) "updated" else "added")
            put("pending", count.toString())
            put("source", when (retained.target.source) {
                is CopySource.ReceivedClip -> "local"
                is CopySource.HistoryText -> "history"
                is CopySource.SavedFile -> "download"
            })
        }
        return true
    }

    @Synchronized
    private fun removePending(opId: String): Boolean {
        if (pending.none { it.target.opId == opId }) return false
        pending = pending.filterNot { it.target.opId == opId }
        return true
    }

    fun onPresented(opId: String) {
        if (!removePending(opId)) return
        record("clipboard.recovery.removed", opId) { put("reason", "current") }
    }

    fun clearPending(offers: Collection<CopyOffer>) {
        if (offers.isEmpty()) return
        val cleared: List<String>
        synchronized(this) {
            if (pending.isEmpty()) return
            val remaining = ArrayList<CopyOffer>(pending.size)
            val removed = mutableListOf<String>()
            for (item in pending) {
                if (offers.any { it === item }) removed += item.target.opId else remaining += item
            }
            if (removed.isEmpty()) return
            pending = remaining
            cleared = removed
        }
        cleared.forEach { opId ->
            record("clipboard.recovery.removed", opId) { put("reason", "user_cleared") }
        }
    }

    fun onHistoryCopied(opId: String) {
        val inFlight: Boolean
        synchronized(this) {
            inFlight = active.remove(opId) != null
            if (!removePending(opId) && !inFlight) return
        }
        record("clipboard.recovery.removed", opId) {
            put("reason", "history_copy")
            put("inFlight", inFlight.toString())
        }
    }

    fun discard(deleted: IncomingRecord) {
        // A different result may share the same trace id. Only report offers owned by the deleted row.
        val queued: List<String>
        val claimed: Set<String>
        synchronized(this) {
            if (pending.isEmpty() && active.isEmpty()) return
            queued = pending.mapNotNull { if (it.target.source.history === deleted) it.target.opId else null }
            if (queued.isNotEmpty()) pending = pending.filterNot { it.target.source.history === deleted }
            claimed = active.filterValues { it.history === deleted }.keys
            claimed.forEach { active.remove(it) }
        }
        fun revoked(opId: String, from: String) {
            record("clipboard.recovery.revoked", opId) {
                put("reason", "history_deleted")
                put("from", from)
            }
        }
        queued.forEach { revoked(it, "pending") }
        claimed.forEach { revoked(it, "in_flight") }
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
        removePending(offer.target.opId)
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
            record("clipboard.recovery.skipped", opId, DiagnosticLevel.DEBUG) {
                put("source", "history")
                put("reason", "copy_in_progress")
            }
            return null
        }
        try {
            val at = nowMillis()
            val result = withContext(DiagnosticOperationContext(opId)) { publish(at) }
            if (owns(opId, attempt)) return result
            ignored(opId, "history_result", "claim_lost")
            return null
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
        // Selecting an offer takes it out of review before the clipboard has accepted anything.
        record("clipboard.recovery.started", opId) {
            put("entry", if (fromReview) "review" else "feedback")
        }
        scope.launch(DiagnosticOperationContext(opId)) {
            val result = try {
                publish(offer, attempt, requestedAt)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                record("clipboard.recovery.failed", opId, DiagnosticLevel.WARN) {
                    put("errorType", error.javaClass.simpleName)
                }
                RecoveryResult.Failed(OperationFailure.from(error))
            }
            val owned = release(opId, attempt)
            when {
                offer.isRevoked -> return@launch ignored(opId, "result", "history_deleted")
                !owned -> return@launch ignored(opId, "result", "claim_lost")
                !isActive -> return@launch ignored(opId, "result", "cancelled")
            }
            if (result is RecoveryResult.Failed) defer(offer, CopyDeferral.EXCEPTION)
            onResult(result)
        }.invokeOnCompletion {
            if (release(opId, attempt) && (fromReview || !scope.isActive)) defer(offer, CopyDeferral.CANCELLED)
        }
    }

    private suspend fun publish(offer: CopyOffer, attempt: Attempt, at: Long): RecoveryResult {
        val opId = offer.target.opId
        // Deletion may win while the tap is queued or while a large reply is loading.
        fun ensureCurrent() {
            if (owns(opId, attempt) && !offer.isRevoked) return
            ignored(opId, "before_write", if (offer.isRevoked) "history_deleted" else "claim_lost")
            throw CancellationException("Copy withdrawn")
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

    private fun ignored(opId: String, phase: String, reason: String) {
        record("clipboard.recovery.ignored", opId, DiagnosticLevel.DEBUG) {
            put("phase", phase)
            put("reason", reason)
        }
    }

    private fun skipped(opId: String, reason: String, result: RecoveryResult): RecoveryResult {
        record("clipboard.recovery.skipped", opId, DiagnosticLevel.WARN) {
            put("source", "history")
            put("reason", reason)
        }
        return result
    }

    private inline fun record(
        event: String,
        opId: String,
        level: DiagnosticLevel = DiagnosticLevel.INFO,
        fields: MutableMap<String, String>.() -> Unit,
    ) {
        if (level.priority < diagnostics.minLevel.priority) return
        diagnostics.record(
            level = level, stage = DiagnosticStage.CLIPBOARD, event = event, opId = opId, fields = buildMap(fields),
        )
    }

    private companion object {
        const val MAX_INTERRUPTED_COPIES = 8
    }
}
