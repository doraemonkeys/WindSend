package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.feedback.CopyDeferral
import com.doraemon.windsend.feedback.CopyOffer
import com.doraemon.windsend.feedback.CopyRecovery
import com.doraemon.windsend.feedback.CopyTarget
import com.doraemon.windsend.feedback.RecoveryResult
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.feedback.ActionFeedback
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive

/** Only this window can replace its feedback. Copy availability outlives individual bars. */
internal class FeedbackSession(
    private val diagnostics: DiagnosticRecorder,
    private val recoveries: CopyRecovery,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var lastEntryId = 0L
    private var current by mutableStateOf<FeedbackEntry?>(null)
    private var pendingUpdate: Update? = null

    private sealed interface Update {
        class Refresh(val owner: FeedbackEntry) : Update
        class Selection(val batch: FeedbackEntry?) : Update
    }

    val feedback: FeedbackEntry?
        get() = current?.takeIf { it.message !== FeedbackMessage.ReviewOnly || review != null }
    val interruptedCopies get() = if (scope.isActive) recoveries.items else emptyList()
    val review: FeedbackReview?
        get() {
            val entry = current ?: return null
            val copies = if (entry.interruptedIds.isEmpty()) emptyList() else {
                interruptedCopies.takeIf { items -> items.any { it.target.opId in entry.interruptedIds } }.orEmpty()
            }
            return FeedbackReview.of(entry.earlier?.failures.orEmpty(), copies)
        }

    fun postFeedback(value: ActionFeedback) = post(FeedbackMessage.Ready(value))

    fun showCompletions(batch: List<AppCompletion>, directories: SaveDirectoryConfig) {
        val messages = batch.map { it.toMessage(directories) }.filterNot { it.isWithdrawn }
        val latest = messages.lastOrNull() ?: return
        replace(latest, messages.dropLast(1))
    }

    private fun AppCompletion.toMessage(directories: SaveDirectoryConfig): FeedbackMessage = when (this) {
        is AppCompletion.Files -> when (val outcome = event.outcome) {
            is TransferOutcome.Failed -> FailedCompletion.Files(outcome)
            is TransferOutcome.Cancelled -> FeedbackMessage.Cancelled(outcome)
            is TransferOutcome.Success -> FeedbackMessage.Transfer(outcome, opId, directories)
        }
        is AppCompletion.Clipboard -> when (val outcome = result) {
            ClipboardOutcome.EmptyLocal -> FeedbackMessage.EmptyClipboard
            ClipboardOutcome.Pushed -> FeedbackMessage.Pushed(peer)
            is ClipboardOutcome.Reply -> FeedbackMessage.Clipboard(
                outcome.receipt, opId, ClipboardOrigin.Shortcut(peer),
            )
            is ClipboardOutcome.Error -> FailedCompletion.Clipboard(peer, outcome, opId)
        }
    }

    fun post(message: FeedbackMessage) {
        if (!message.isWithdrawn) replace(message, emptyList())
    }

    private fun replace(message: FeedbackMessage, prior: List<FeedbackMessage>) {
        val currentId = (message as? FeedbackMessage.Receipt)?.opId
        val previous = feedback?.message as? FeedbackMessage.Receipt
        if (currentId != null) recoveries.onPresented(currentId)
        pendingUpdate = null
        val entryId = ++lastEntryId
        val interrupted = mutableSetOf<String>()
        // Surface a review shortcut only on the interruption, never on unrelated later successes.
        fun interrupt(result: FeedbackMessage.Receipt, reason: CopyDeferral) {
            if (result.opId == currentId) return
            if (recoveries.defer(result.offer, reason)) interrupted.add(result.opId)
        }
        if (previous != null) interrupt(previous, CopyDeferral.REPLACED)
        val summary = summarize(prior) { interrupt(it, CopyDeferral.BATCH) }
        current = FeedbackEntry(entryId, message, summary, interrupted)
        summary?.failures?.forEach { failure ->
            diagnostics.record(
                level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
                event = "ui.feedback.failure_grouped", opId = failure.diagnosticOpId,
                fields = mapOf(
                    "entry" to entryId.toString(), "direction" to failure.direction.name,
                    "earlier" to summary.count.toString(), "failures" to summary.failures.size.toString(),
                ),
            )
        }
    }

    // Prior successes must not build file actions or compete with the current result for the bar.
    private inline fun summarize(
        prior: List<FeedbackMessage>,
        onReceipt: (FeedbackMessage.Receipt) -> Unit,
    ): EarlierResults? {
        if (prior.isEmpty()) return null
        val failures = prior.mapNotNull { result ->
            when (result) {
                is FailedCompletion -> result
                is FeedbackMessage.Receipt -> {
                    onReceipt(result)
                    null
                }
                else -> null
            }
        }
        return EarlierResults(prior.size, failures)
    }

    fun onHistoryCopied(opId: String) {
        recoveries.onHistoryCopied(opId)
        val entry = feedback ?: return
        if ((entry.message as? FeedbackMessage.Receipt)?.copyTarget?.opId == opId) dismiss(entry)
    }

    fun dismiss(entry: FeedbackEntry?) {
        if (entry == null || feedback !== entry) return
        current = null
        // A selection starts a new action. Only a refresh depends on the bar staying visible.
        if (pendingUpdate is Update.Refresh) pendingUpdate = null
    }

    fun expire(entry: FeedbackEntry?) = deferAndDismiss(entry, CopyDeferral.TIMEOUT)

    // Opening a viewer or share sheet leaves the clipboard action available for later.
    fun onActionLaunched(entry: FeedbackEntry?) = deferAndDismiss(entry, CopyDeferral.ACTION_LAUNCHED)

    private fun deferAndDismiss(entry: FeedbackEntry?, reason: CopyDeferral) {
        if (entry == null || feedback !== entry) return
        recoveries.defer((entry.message as? FeedbackMessage.Receipt)?.offer, reason)
        dismiss(entry)
    }

    fun copyReceived(target: CopyTarget) {
        val entry = feedback ?: return
        val offer = (entry.message as? FeedbackMessage.Receipt)?.offer ?: return
        // The outgoing animation can still dispatch a tap after a retry of the same operation.
        if (offer.target === target) copy(offer, Update.Refresh(entry))
    }

    fun copyInterrupted(item: CopyOffer) {
        if (item !in interruptedCopies) return
        copy(item, Update.Selection(feedback?.takeIf { item.target.opId in it.interruptedIds }))
    }

    private fun copy(offer: CopyOffer, update: Update) {
        recoveries.start(
            scope = scope, offer = offer, fromReview = update is Update.Selection,
            onStart = { pendingUpdate = update },
        ) { result ->
            val next = offer.message(result)
            if (pendingUpdate !== update) {
                val deferred = recoveries.defer((next as? FeedbackMessage.Receipt)?.offer, CopyDeferral.LATE)
                if (!deferred) {
                    diagnostics.record(
                        level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
                        event = "ui.feedback.copy_result_ignored", opId = offer.target.opId,
                        fields = mapOf("reason" to "feedback_changed"),
                    )
                }
                return@start
            }
            pendingUpdate = null
            when (update) {
                // Refreshing the current result must not discard diagnostics from its batch.
                is Update.Refresh -> if (feedback === update.owner) {
                    current = update.owner.copy(id = ++lastEntryId, result = next)
                }
                is Update.Selection -> promote(offer.target.opId, next, update.batch)
            }
        }
    }

    // Selecting a member of the displayed batch exchanges its place with the latest result.
    // A selection from an older batch is a new action and must not inherit unrelated diagnostics.
    private fun promote(id: String, next: FeedbackMessage, batch: FeedbackEntry?) {
        if (batch == null || feedback !== batch) return post(next)
        val interrupted = batch.interruptedIds.toMutableSet()
        interrupted.remove(id)
        val previous = batch.message
        if (previous is FeedbackMessage.Receipt && recoveries.defer(previous.offer, CopyDeferral.REPLACED)) {
            interrupted.add(previous.opId)
        }
        val earlier = if (previous is FailedCompletion) {
            val failures = batch.earlier?.failures.orEmpty() + previous
            EarlierResults(maxOf(failures.size, batch.earlier?.count ?: 0), failures)
        } else batch.earlier
        current = FeedbackEntry(++lastEntryId, next, earlier, interrupted)
    }

    private fun CopyOffer.message(recovery: RecoveryResult): FeedbackMessage = when (recovery) {
        is RecoveryResult.Failed -> FeedbackMessage.Failed(recovery.failure, target.opId)
        RecoveryResult.PartialText -> FeedbackMessage.PartialText(target.opId, target.source.history)
        RecoveryResult.TextUnavailable -> FeedbackMessage.TextUnavailable
        is RecoveryResult.Download -> FeedbackMessage.SavedCopy(recovery.copy, target.opId, peer)
        is RecoveryResult.Reply -> FeedbackMessage.Clipboard(recovery.receipt, target.opId, recovery.origin)
    }

    fun close() {
        recoveries.defer((feedback?.message as? FeedbackMessage.Receipt)?.offer, CopyDeferral.WINDOW_CLOSED)
        pendingUpdate = null
        current = null
        scope.cancel()
    }
}
