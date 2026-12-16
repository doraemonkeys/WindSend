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
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardActionResult
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardRequest
import com.doraemon.windsend.runtime.forRetention
import com.doraemon.windsend.transfer.TransferOutcome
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
    data object Copy : ClipboardOrigin
    data class Swap(val peer: String) : ClipboardOrigin
    data class Shortcut(val peer: String) : ClipboardOrigin
}

// A reply can arrive between windows. Resolve strings only in the composition displaying it.
internal sealed interface FeedbackMessage {
    data object TextUnavailable : FeedbackMessage
    data class Ready(val feedback: ActionFeedback) : FeedbackMessage
    data class Clipboard(
        val receipt: ClipboardReceipt,
        val opId: String,
        val origin: ClipboardOrigin = ClipboardOrigin.Copy,
    ) : FeedbackMessage {
        val copyTarget = (receipt as? ClipboardReceipt.Delivery)?.recoveryTarget(opId)
        val failed = receipt is ClipboardReceipt.Delivery && receipt.write == ClipboardWriteResult.FAILED
    }
    data class Pushed(val peer: String) : FeedbackMessage
    data object EmptyClipboard : FeedbackMessage
    data class Ping(val peer: String) : FeedbackMessage
    data class Failed(val error: Throwable, val opId: String) : FeedbackMessage
}

internal data class EarlierResults(val count: Int, val failures: Int)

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
    // Only an unfinished local copy warrants returning to an interrupted message.
    // Normal successes and stale Open/Share targets must never delay a newer result.
    private val recoveries = ArrayDeque<FeedbackMessage.Clipboard>()
    private val copying = mutableSetOf<String>()
    private var sequence = 0L
    var feedback by mutableStateOf<FeedbackEntry?>(null)
        private set

    fun runningAction(deviceId: String): HomeAction? = running[deviceId]

    fun postFeedback(value: ActionFeedback) = post(FeedbackMessage.Ready(value))

    fun showCompletions(batch: List<AppCompletion>, fileFeedback: (TransferOutcome) -> ActionFeedback) {
        val latest = batch.lastOrNull() ?: return
        // Only the newest result owns the bar's actions. Preserve earlier copies without
        // building Open/Share intents or replaying a sequence of stale success messages.
        val earlier = batch.dropLast(1)
        val failures = earlier.count {
            when (it) {
                is AppCompletion.Files -> it.event.outcome is TransferOutcome.Failed
                is AppCompletion.Clipboard -> it.result is ClipboardOutcome.Error
            }
        }
        for (completion in earlier) {
            if (completion is AppCompletion.Clipboard && completion.needsCopy) post(completion.toMessage())
        }
        val message = when (latest) {
            is AppCompletion.Files -> FeedbackMessage.Ready(fileFeedback(latest.event.outcome))
            is AppCompletion.Clipboard -> latest.toMessage()
        }
        post(message, if (earlier.isEmpty()) null else EarlierResults(earlier.size, failures))
    }

    private fun AppCompletion.Clipboard.toMessage(): FeedbackMessage = when (val outcome = result) {
        ClipboardOutcome.EmptyLocal -> FeedbackMessage.EmptyClipboard
        ClipboardOutcome.Pushed -> FeedbackMessage.Pushed(peer)
        is ClipboardOutcome.Received -> FeedbackMessage.Clipboard(
            outcome.receipt, opId, ClipboardOrigin.Shortcut(peer),
        )
        is ClipboardOutcome.Error -> FeedbackMessage.Failed(outcome.cause, opId)
    }

    private fun post(message: FeedbackMessage, earlier: EarlierResults? = null) {
        val previous = feedback?.message as? FeedbackMessage.Clipboard
        if (previous?.copyTarget != null && previous.opId !in copying &&
            (message as? FeedbackMessage.Clipboard)?.opId != previous.opId
        ) {
            deferCopy(previous)
        }
        feedback = FeedbackEntry(++sequence, message, earlier)
    }

    private fun deferCopy(previous: FeedbackMessage.Clipboard) {
        if (recoveries.size == MAX_INTERRUPTED_COPIES) recoveries.removeFirst()
        recoveries.addLast(previous.copy(receipt = previous.receipt.forRetention()))
        diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI,
            event = "ui.clipboard.copy_deferred", opId = previous.opId,
            fields = mapOf("pending" to recoveries.size.toString()),
        )
    }

    fun dismiss(entry: FeedbackEntry?) {
        if (feedback !== entry || entry == null) return
        feedback = recoveries.removeLastOrNull()?.let { FeedbackEntry(++sequence, it) }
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
                    errorKind = UserErrorMessageMapper.classifyErrorKind(err),
                    event = "ui.device_action.failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
                post(FeedbackMessage.Failed(err, trace.opId))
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
            is ClipboardReceipt -> FeedbackMessage.Clipboard(result, opId)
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
        if (message.copyTarget !== target || !copying.add(target.opId)) return
        val requestedAt = nowMillis()
        scope.launch(DiagnosticOperationContext(target.opId)) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_received",
                opId = target.opId,
            )
            val next = try {
                val clip = when (target) {
                    is FeedbackCopyTarget.Available -> target.clip
                    is FeedbackCopyTarget.StoredText -> readIncomingText(target.opId)?.let(RemoteClip::Text)
                }
                if (clip == null) FeedbackMessage.TextUnavailable else {
                    val write = clipboard.publish(clip, requestedAt)
                    val receipt = ClipboardReceipt.Received(clip, write).forRetention()
                    val origin = message.origin as? ClipboardOrigin.Shortcut ?: ClipboardOrigin.Copy
                    FeedbackMessage.Clipboard(receipt, target.opId, origin)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN, stage = DiagnosticStage.UI, opId = target.opId,
                    event = "ui.clipboard.copy_received.failed", fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                FeedbackMessage.Failed(error, target.opId)
            } finally {
                copying.remove(target.opId)
            }
            if (feedback === entry) {
                // This replaces the attempted recovery, including when its history row has expired.
                feedback = FeedbackEntry(++sequence, next)
            } else if (next is FeedbackMessage.Clipboard && next.copyTarget != null) {
                if (feedback == null) post(next) else deferCopy(next)
            }
        }
    }

    fun close() {
        recoveries.clear()
        scope.cancel()
    }

    private companion object {
        const val MAX_INTERRUPTED_COPIES = 8
    }
}
