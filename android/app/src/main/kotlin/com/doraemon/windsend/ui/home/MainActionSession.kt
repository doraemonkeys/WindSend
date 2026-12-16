package com.doraemon.windsend.ui.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.classifyErrorKind
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardActionResult
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardRequest
import com.doraemon.windsend.runtime.forRetention
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackCopyTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class HomeAction(val traceName: String) {
    COPY("copy"), PUSH("push"), PING("ping"), SWAP("syncClipboard"), PULL_SWAP("syncClipboard"),
}

internal sealed interface ClipboardOrigin {
    val peer: String
    data class Copy(override val peer: String) : ClipboardOrigin
    data class Swap(override val peer: String) : ClipboardOrigin
    data class Shortcut(override val peer: String) : ClipboardOrigin
}

internal fun ClipboardReceipt.Delivery.recoveryTarget(opId: String): FeedbackCopyTarget? {
    if (!needsCopy) return null
    return when (this) {
        is ClipboardReceipt.Received -> FeedbackCopyTarget.Available(clip, opId)
        is ClipboardReceipt.TextReference -> FeedbackCopyTarget.HistoryText(opId, preview)
    }
}

// A reply can arrive between windows. Resolve strings only in the composition displaying it.
internal sealed interface FeedbackMessage {
    data object TextUnavailable : FeedbackMessage
    // A change of language should reformat the result without retargeting the Open button.
    data class Transfer(val outcome: TransferOutcome, val directories: SaveDirectoryConfig) : FeedbackMessage
    data class Ready(val feedback: ActionFeedback) : FeedbackMessage
    data class Clipboard(
        val receipt: ClipboardReceipt,
        val opId: String,
        val origin: ClipboardOrigin,
    ) : FeedbackMessage {
        val copyTarget = (receipt as? ClipboardReceipt.Delivery)?.recoveryTarget(opId)
        val failed = receipt is ClipboardReceipt.Delivery && receipt.write == ClipboardWriteResult.FAILED
    }
    data class Pushed(val peer: String) : FeedbackMessage
    data object EmptyClipboard : FeedbackMessage
    data class Ping(val peer: String) : FeedbackMessage
    data class Failed(val reason: OperationFailure, val opId: String) : FeedbackMessage
}

internal data class FeedbackEntry(
    val id: Long,
    val message: FeedbackMessage,
    val earlier: EarlierResults? = null,
)

/**
 * Main-thread owner for the lifetime of the main UI, including route changes and recreation.
 * A swap may already have replaced the peer's clipboard. Only the original request can return
 * the previous content, so neither composition nor saved state may restart it.
 */
internal class MainActionSession(
    private val diagnostics: DiagnosticRecorder,
    private val copy: suspend (ClipboardRequest) -> ClipboardActionResult.Copy,
    private val push: suspend (String) -> ClipboardActionResult.Push,
    private val swap: suspend (ClipboardRequest) -> ClipboardReceipt,
    private val ping: suspend (String) -> Unit,
    private val clipboard: RemoteClipboard,
    private val readIncomingText: suspend (String) -> String?,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val running = mutableStateMapOf<String, HomeAction>()
    private val recoveries = InterruptedCopies(diagnostics)
    private var reviewForEntry: Long? = null
    private val copying = mutableSetOf<String>()
    private var sequence = 0L
    var feedback by mutableStateOf<FeedbackEntry?>(null)
        private set

    val interruptedCopies get() = recoveries.items
    val review: FeedbackReview?
        get() {
            val entry = feedback ?: return null
            val copies = if (entry.id == reviewForEntry) interruptedCopies else emptyList()
            return FeedbackReview.of(entry.earlier?.failures.orEmpty(), copies)
        }

    fun runningAction(deviceId: String): HomeAction? = running[deviceId]

    fun postFeedback(value: ActionFeedback) = post(FeedbackMessage.Ready(value))

    fun showCompletions(batch: List<AppCompletion>, directories: SaveDirectoryConfig) {
        val latest = batch.lastOrNull() ?: return
        // An earlier result in a drained batch may never have been visible, even for a frame.
        val earlier = batch.dropLast(1)
        val message = when (latest) {
            is AppCompletion.Files -> FeedbackMessage.Transfer(latest.event.outcome, directories)
            is AppCompletion.Clipboard -> latest.toMessage()
        }
        post(message, earlier)
    }

    private fun AppCompletion.Clipboard.toMessage(): FeedbackMessage = when (val outcome = result) {
        ClipboardOutcome.EmptyLocal -> FeedbackMessage.EmptyClipboard
        ClipboardOutcome.Pushed -> FeedbackMessage.Pushed(peer)
        is ClipboardOutcome.Received -> FeedbackMessage.Clipboard(
            outcome.receipt, opId, ClipboardOrigin.Shortcut(peer),
        )
        is ClipboardOutcome.Error -> FailedCompletion.Clipboard(peer, outcome, opId)
    }

    private fun post(message: FeedbackMessage, prior: List<AppCompletion> = emptyList()) {
        val currentId = (message as? FeedbackMessage.Clipboard)?.opId
        val previous = feedback?.message as? FeedbackMessage.Clipboard
        if (currentId != null) recoveries.forget(currentId)
        val entryId = ++sequence
        // Surface a review shortcut only on the interruption, never on unrelated later successes.
        fun interrupt(result: FeedbackMessage.Clipboard, reason: String) {
            if (result.opId == currentId || result.opId in copying) return
            if (recoveries.keep(result, reason)) reviewForEntry = entryId
        }
        if (previous != null) interrupt(previous, "replaced")
        val summary = summarize(prior) { interrupt(it, "batch") }
        feedback = FeedbackEntry(entryId, message, summary)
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
        prior: List<AppCompletion>,
        onReceipt: (FeedbackMessage.Clipboard) -> Unit,
    ): EarlierResults? {
        if (prior.isEmpty()) return null
        val failures = prior.mapNotNull { completion ->
            when (completion) {
                is AppCompletion.Files -> (completion.event.outcome as? TransferOutcome.Failed)?.let(FailedCompletion::Files)
                is AppCompletion.Clipboard -> when (val result = completion.toMessage()) {
                    is FailedCompletion -> result
                    is FeedbackMessage.Clipboard -> {
                        onReceipt(result)
                        null
                    }
                    else -> null
                }
            }
        }
        return EarlierResults(prior.size, failures)
    }

    fun onHistoryCopied(opId: String) {
        recoveries.forget(opId)
        val current = feedback?.message as? FeedbackMessage.Clipboard
        if (current?.copyTarget?.opId == opId) feedback = null
    }

    fun dismiss(entry: FeedbackEntry?) {
        if (entry != null && feedback === entry) feedback = null
    }

    fun expire(entry: FeedbackEntry?) {
        if (entry == null || feedback !== entry) return
        val message = entry.message as? FeedbackMessage.Clipboard
        if (message != null && message.opId !in copying) recoveries.keep(message, "timeout")
        feedback = null
    }

    fun start(device: DeviceProfile, action: HomeAction) {
        val id = device.id
        if (id in running || !scope.isActive) return
        val timing = RequestTiming("home_tap")
        val peer = device.name
        val requestedAt = nowMillis()
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI,
            event = "ui.device_action.start",
            deviceId = id,
            fields = mapOf("action" to action.traceName, "gesture" to if (action == HomeAction.PULL_SWAP) "pull" else "tap"),
        )
        running[id] = action
        scope.launch(DiagnosticOperationContext(trace.opId, timing)) {
            try {
                val message = execute(action, id, peer, requestedAt, trace.opId)
                when {
                    message == null -> trace.complete("ui.device_action.transfer_submitted")
                    message == FeedbackMessage.EmptyClipboard || message is FeedbackMessage.Clipboard && message.failed ->
                        trace.milestone("ui.device_action.feedback_error", DiagnosticLevel.WARN)
                    else -> trace.complete("ui.device_action.complete")
                }
                if (message != null) post(message)
            } catch (err: CancellationException) {
                trace.milestone("ui.device_action.cancelled", DiagnosticLevel.INFO)
                throw err
            } catch (err: Throwable) {
                trace.fail(
                    errorKind = classifyErrorKind(err),
                    event = "ui.device_action.failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
                post(FeedbackMessage.Failed(OperationFailure.from(err), trace.opId))
            } finally {
                running.remove(id)
            }
        }
    }

    // Home owns the progress strip, while the application must deliver the result
    // even if the user leaves the screen before the transfer finishes.
    private fun submit(transfer: ClipboardActionResult.Transfer): FeedbackMessage? {
        transfer.owner.releaseToApplication()
        return null
    }

    private suspend fun execute(
        action: HomeAction,
        deviceId: String,
        peer: String,
        requestedAt: Long,
        opId: String,
    ): FeedbackMessage? = when (action) {
        HomeAction.COPY -> when (val result = copy(ClipboardRequest(deviceId, requestedAt))) {
            is ClipboardReceipt -> FeedbackMessage.Clipboard(result, opId, ClipboardOrigin.Copy(peer))
            is ClipboardActionResult.Transfer -> submit(result)
        }
        HomeAction.PUSH -> when (val result = push(deviceId)) {
            ClipboardActionResult.EmptyLocal -> FeedbackMessage.EmptyClipboard
            ClipboardActionResult.Pushed -> FeedbackMessage.Pushed(peer)
            is ClipboardActionResult.Transfer -> submit(result)
        }
        HomeAction.SWAP, HomeAction.PULL_SWAP ->
            FeedbackMessage.Clipboard(swap(ClipboardRequest(deviceId, requestedAt)), opId, ClipboardOrigin.Swap(peer))
        HomeAction.PING -> {
            ping(deviceId)
            FeedbackMessage.Ping(peer)
        }
    }

    fun copyReceived(target: FeedbackCopyTarget) {
        // A dismissed bar can still receive clicks during its exit animation.
        val entry = feedback ?: return
        val message = entry.message as? FeedbackMessage.Clipboard ?: return
        if (message.copyTarget !== target) return
        copyLocally(target, message.origin, entry)
    }

    fun copyInterrupted(item: InterruptedCopy) {
        // Only a tap on the original selection authorizes a write, even if the same op is retried.
        if (!recoveries.take(item)) return
        copyLocally(item.target, item.origin, null)
    }

    private fun copyLocally(target: FeedbackCopyTarget, origin: ClipboardOrigin, owner: FeedbackEntry?) {
        if (!scope.isActive || !copying.add(target.opId)) return
        val generation = ++sequence
        val requestedAt = nowMillis()
        scope.launch(DiagnosticOperationContext(target.opId)) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_received",
                opId = target.opId,
                fields = mapOf("entry" to if (owner == null) "review" else "feedback"),
            )
            val next = try {
                val clip = when (target) {
                    is FeedbackCopyTarget.Available -> target.clip
                    is FeedbackCopyTarget.HistoryText -> readIncomingText(target.opId)?.let(RemoteClip::Text)
                }
                if (clip == null) FeedbackMessage.TextUnavailable else {
                    val write = clipboard.publish(clip, requestedAt)
                    val receipt = ClipboardReceipt.Received(clip, write).forRetention()
                    val source = origin as? ClipboardOrigin.Shortcut ?: ClipboardOrigin.Copy(origin.peer)
                    FeedbackMessage.Clipboard(receipt, target.opId, source)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN, stage = DiagnosticStage.UI, opId = target.opId,
                    event = "ui.clipboard.copy_received.failed", fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                FeedbackMessage.Failed(OperationFailure.from(error), target.opId)
            } finally {
                copying.remove(target.opId)
            }
            // An explicit choice from the picker starts a new action. A bar tap only owns its
            // original entry. Neither completion may bring a dismissed or replaced bar back.
            val current = sequence == generation && (owner == null || feedback === owner)
            if (next is FeedbackMessage.Failed) recoveries.keep(origin, target, "exception")
            when {
                current && owner == null -> post(next)
                current -> feedback = FeedbackEntry(++sequence, next)
                else -> recoveries.keep(next, "late")
            }
        }
    }

    fun close() {
        recoveries.clear()
        scope.cancel()
    }
}
