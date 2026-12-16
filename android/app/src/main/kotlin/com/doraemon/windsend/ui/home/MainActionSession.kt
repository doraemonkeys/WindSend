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
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppCompletion
import com.doraemon.windsend.runtime.ClipboardActionResult
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardRequest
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

// A reply can arrive between windows. Resolve strings only in the composition displaying it.
internal sealed interface FeedbackMessage {
    data class Ready(val feedback: ActionFeedback) : FeedbackMessage
    data class Clipboard(val receipt: ClipboardReceipt, val opId: String, val swapPeer: String? = null) : FeedbackMessage {
        val copyTarget = (receipt as? ClipboardReceipt.Received)?.recoveryTarget(opId)
        val failed = receipt is ClipboardReceipt.Received && receipt.write == ClipboardWriteResult.FAILED
    }
    data class Pushed(val peer: String) : FeedbackMessage
    data object EmptyClipboard : FeedbackMessage
    data class Ping(val peer: String) : FeedbackMessage
    data class Failed(val error: Throwable, val opId: String) : FeedbackMessage
}

internal data class FeedbackEntry(val id: Long, val message: FeedbackMessage)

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
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val running = mutableStateMapOf<String, HomeAction>()
    private var sequence = 0L
    var feedback by mutableStateOf<FeedbackEntry?>(null)
        private set

    fun runningAction(deviceId: String): HomeAction? = running[deviceId]

    fun postFeedback(value: ActionFeedback) = post(FeedbackMessage.Ready(value))

    fun showClipboardCompletion(completion: AppCompletion.Clipboard) {
        val message = when (val result = completion.result) {
            ClipboardOutcome.EmptyLocal -> FeedbackMessage.EmptyClipboard
            ClipboardOutcome.Pushed -> FeedbackMessage.Pushed(completion.peer)
            is ClipboardOutcome.Received -> FeedbackMessage.Clipboard(result.receipt, completion.opId)
            is ClipboardOutcome.Error -> FeedbackMessage.Failed(result.cause, completion.opId)
        }
        post(message)
    }

    private fun post(message: FeedbackMessage) {
        feedback = FeedbackEntry(++sequence, message)
    }

    fun dismiss(entry: FeedbackEntry?) {
        if (feedback === entry) feedback = null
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

    // File transfers already own a progress strip and post their own completion.
    private suspend fun execute(
        action: HomeAction,
        deviceId: String,
        peer: String,
        requestedAt: Long,
        opId: String,
    ): FeedbackMessage? = when (action) {
        HomeAction.COPY -> when (val result = copy(ClipboardRequest(deviceId, requestedAt))) {
            is ClipboardReceipt -> FeedbackMessage.Clipboard(result, opId)
            is ClipboardActionResult.Transfer -> null
        }
        HomeAction.PUSH -> when (push(deviceId)) {
            ClipboardActionResult.EmptyLocal -> FeedbackMessage.EmptyClipboard
            ClipboardActionResult.Pushed -> FeedbackMessage.Pushed(peer)
            is ClipboardActionResult.Transfer -> null
        }
        HomeAction.SWAP, HomeAction.PULL_SWAP ->
            FeedbackMessage.Clipboard(swap(ClipboardRequest(deviceId, requestedAt)), opId, peer)
        HomeAction.PING -> {
            ping(deviceId)
            FeedbackMessage.Ping(peer)
        }
    }

    fun copyReceived(target: FeedbackCopyTarget) {
        // A dismissed bar can still receive clicks during its exit animation.
        val entry = feedback ?: return
        if ((entry.message as? FeedbackMessage.Clipboard)?.copyTarget !== target) return
        val requestedAt = nowMillis()
        scope.launch(DiagnosticOperationContext(target.opId)) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.UI,
                event = "ui.clipboard.copy_received",
                opId = target.opId,
            )
            val result = clipboard.publish(target.clip, requestedAt)
            if (feedback === entry) {
                post(FeedbackMessage.Clipboard(ClipboardReceipt.Received(target.clip, result), target.opId))
            }
        }
    }

    fun close() = scope.cancel()
}
