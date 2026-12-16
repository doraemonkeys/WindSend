package com.doraemon.windsend.ui.home

import androidx.compose.runtime.mutableStateMapOf
import com.doraemon.windsend.clipboard.ClipboardActionResult
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.feedback.ClipboardOrigin
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.classifyErrorKind
import com.doraemon.windsend.protocol.device.DeviceProfile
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
    private val onResult: (FeedbackMessage) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val running = mutableStateMapOf<String, HomeAction>()

    fun runningAction(deviceId: String): HomeAction? = running[deviceId]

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
                    message == FeedbackMessage.EmptyClipboard || message is FeedbackMessage.Clipboard && message.writeFailed ->
                        trace.milestone("ui.device_action.feedback_error", DiagnosticLevel.WARN)
                    else -> trace.complete("ui.device_action.complete")
                }
                if (message != null) onResult(message)
            } catch (err: CancellationException) {
                trace.milestone("ui.device_action.cancelled", DiagnosticLevel.INFO)
                throw err
            } catch (err: Throwable) {
                trace.fail(
                    errorKind = classifyErrorKind(err),
                    event = "ui.device_action.failed",
                    fields = mapOf("errorType" to err::class.java.simpleName),
                )
                onResult(FeedbackMessage.Failed(OperationFailure.from(err), trace.opId))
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

    fun close() {
        scope.cancel()
    }
}
