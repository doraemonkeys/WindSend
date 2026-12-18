package com.doraemon.windsend.shortcut

import com.doraemon.windsend.clipboard.ClipboardActionResult
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.localCopySource
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.classifyErrorKind
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.ClipboardRequestRegistration
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.OwnedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal sealed interface ShortcutState {
    data object Opening : ShortcutState
    sealed interface Resolution
    sealed class Waiting(val reason: String) : Resolution, ShortcutState
    data object LoadFailed : Waiting("load_failed")
    data object NoDevices : Waiting("no_devices")
    data object Removed : Waiting("device_removed")
    data class Choose(val devices: List<DeviceProfile>) : Waiting("choose_device")
    data class Resolved(val device: DeviceProfile) : Resolution
    data class Running(val device: DeviceProfile, val registration: ClipboardRequestRegistration) : ShortcutState
    data class Transferring(val device: DeviceProfile, val owner: OwnedTransfer) : ShortcutState
    data class Finished(
        val device: DeviceProfile,
        val result: ClipboardOutcome,
    ) : ShortcutState {
        val copySource get() = result.localCopySource
        val canRetry get() = result is ClipboardOutcome.Failure
    }
    data object Background : ShortcutState
    data object Closed : ShortcutState
}

internal fun ShortcutTarget.resolve(snapshot: DeviceStoreState.Settled): ShortcutState.Resolution {
    if (snapshot !is DeviceStoreState.Ready) return ShortcutState.LoadFailed
    return when (this) {
        is ShortcutTarget.Device -> snapshot.findById(id)?.let(ShortcutState::Resolved) ?: ShortcutState.Removed
        ShortcutTarget.Automatic -> when (snapshot.devices.size) {
            0 -> ShortcutState.NoDevices
            1 -> ShortcutState.Resolved(snapshot.devices.single())
            else -> ShortcutState.Choose(snapshot.devices)
        }
    }
}

internal enum class HandoffTrigger { USER_REQUEST, WINDOW_LEAVING, WINDOW_CLEARED }
internal enum class HandoffResult { PROTECTED, UNPROTECTED, KEEP_OPEN, NOT_RUNNING }

// Cancelling the shortcut's waiter must not report cancellation of the independent transfer.
private class TransferHandedOff(val transferId: TransferId) : CancellationException()

private fun OperationTrace.handedOff(transferId: TransferId) =
    complete("shortcut.handed_off", mapOf("transferId" to transferId.value))

private enum class Trigger(val label: String) {
    TAP("tap"), SELECTION("selection"), RELOAD("reload"), RETRY("retry")
}

// Compose observes only the projection; failed steps retain their target so retry never switches peers.
private sealed class SessionStep(val opId: String) {
    abstract val view: ShortcutState

    class Showing(opId: String, override val view: ShortcutState) : SessionStep(opId)

    class LoadFailed(opId: String, val target: ShortcutTarget) : SessionStep(opId) {
        override val view = ShortcutState.LoadFailed
    }

    class Failed(
        opId: String,
        device: DeviceProfile,
        failure: ClipboardOutcome.Failure,
    ) : SessionStep(opId) {
        val target = ShortcutTarget.Device(device.id)
        override val view = ShortcutState.Finished(device, failure)
    }
}

private fun ClipboardOutcome.completionFields(background: Boolean): Map<String, String> = buildMap {
    put("destination", if (background) "application" else "shortcut")
    val outcome = when (val result = this@completionFields) {
        ClipboardOutcome.Pushed -> "pushed"
        ClipboardOutcome.EmptyLocal -> "empty_local"
        is ClipboardOutcome.Failure -> "failed"
        is ClipboardOutcome.Reply -> when (val reply = result.receipt) {
            ClipboardReceipt.Empty -> "empty_remote"
            is ClipboardReceipt.Echo -> "unchanged"
            is ClipboardReceipt.Delivery -> {
                put("localWriteResult", reply.write.name)
                "received"
            }
        }
        is ClipboardOutcome.SavedCopy -> {
            put("localWriteResult", result.outcome.name)
            "local_copy"
        }
        is ClipboardOutcome.Files -> when (val transfer = result.outcome.completed) {
            is CompletedTransfer.Uploaded -> "uploaded"
            is CompletedTransfer.Downloaded -> {
                put("localWriteResult", transfer.clipboard.traceName)
                "downloaded"
            }
        }
    }
    put("outcome", outcome)
}

/** Main-thread state transitions. The scope belongs to the application, never to an Activity. */
internal class ShortcutSession(
    private val scope: CoroutineScope,
    val launch: ShortcutLaunch,
    private val devices: StateFlow<DeviceStoreState>,
    private val reload: suspend () -> Unit,
    private val execute: suspend (TransferDirection, ClipboardRequest) -> ClipboardActionResult,
    private val registerRequest: (DeviceProfile, Job, String) -> ClipboardRequestRegistration,
    private val promote: (TransferId) -> Boolean,
    private val reportBackground: (AppCompletion.Clipboard) -> Unit,
    private val diagnostics: DiagnosticRecorder,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    val shortcut get() = launch.shortcut
    private val focused = MutableStateFlow(false)
    val sessionId = diagnostics.nextOperationId()
    val launchOpId = (launch as? ShortcutLaunch.ServiceTile)?.clickOpId ?: diagnostics.nextOperationId()
    private val visible = MutableStateFlow<ShortcutState>(ShortcutState.Opening)
    val state = visible.asStateFlow()
    private var current: SessionStep = SessionStep.Showing(launchOpId, ShortcutState.Opening)
        set(value) {
            field = value
            visible.value = value.view
        }
    private var job: Job? = null
    private var recovery: Job? = null

    init {
        begin(shortcut.target, Trigger.TAP)
    }

    fun focusChanged(hasFocus: Boolean) {
        focused.value = hasFocus
    }

    fun select(deviceId: String) {
        val picker = current.view as? ShortcutState.Choose ?: return
        if (picker.devices.none { it.id == deviceId }) return
        begin(ShortcutTarget.Device(deviceId), Trigger.SELECTION)
    }

    fun retry() {
        when (val step = current) {
            is SessionStep.LoadFailed -> begin(step.target, Trigger.RELOAD)
            is SessionStep.Failed -> begin(step.target, Trigger.RETRY)
            is SessionStep.Showing -> Unit
        }
    }

    fun copySaved(publish: suspend (CopySource.Local, Long) -> ClipboardOutcome.LocalResult) {
        val step = current
        val state = step.view as? ShortcutState.Finished ?: return
        val source = state.copySource ?: return
        if (recovery?.isActive == true) return
        val at = nowMillis()
        recovery = scope.launch(DiagnosticOperationContext(step.opId)) {
            val result = publish(source, at)
            if (current === step) current = SessionStep.Showing(step.opId, state.copy(result = result))
        }
    }

    // The peer list may change while another window has focus. Only the snapshot
    // at the moment of activation is allowed to authorize an automatic push.
    private suspend fun resolveWhenFocused(target: ShortcutTarget): ShortcutState.Resolution {
        while (true) {
            focused.first { it }
            val snapshot = devices.awaitSettled()
            if (focused.value) return target.resolve(snapshot)
        }
    }

    private fun begin(target: ShortcutTarget, trigger: Trigger) {
        val requestedAt = nowMillis()
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI,
            event = "shortcut.resolve",
            opId = if (trigger == Trigger.TAP) launchOpId else null,
            sessionId = sessionId,
            deviceId = (target as? ShortcutTarget.Device)?.id,
            fields = buildMap {
                put("source", launch.requestKind)
                put("direction", shortcut.direction.name)
                put("trigger", trigger.label)
                if (launch is ShortcutLaunch.QuickSettings) put("dispatch", launch.dispatch)
            },
        )
        current = SessionStep.Showing(trace.opId, ShortcutState.Opening)
        job = scope.launch(DiagnosticOperationContext(trace.opId, RequestTiming(launch.requestKind))) {
            var device: DeviceProfile? = null
            try {
                if (trigger == Trigger.RELOAD) reload()
                val next = resolveWhenFocused(target)
                ensureActive()
                if (next is ShortcutState.Waiting) {
                    current = if (next == ShortcutState.LoadFailed) {
                        SessionStep.LoadFailed(trace.opId, target)
                    } else {
                        SessionStep.Showing(trace.opId, next)
                    }
                    trace.complete("shortcut.waiting", mapOf("reason" to next.reason))
                    return@launch
                }
                device = (next as ShortcutState.Resolved).device
                val registration = registerRequest(device, coroutineContext.job, trace.opId)
                current = SessionStep.Showing(trace.opId, ShortcutState.Running(device, registration))
                trace.milestone("shortcut.execute", fields = mapOf("targetId" to device.id))
                val request = ClipboardRequest(device.id, requestedAt)
                val response = execute(shortcut.direction, request)
                // A non-cooperative caller can still return a fresh handle after explicit cancellation.
                if (!isActive && response is ClipboardActionResult.Transfer) response.owner.handle.cancel()
                ensureActive()
                val result: ClipboardOutcome = when (response) {
                    ClipboardActionResult.EmptyLocal -> ClipboardOutcome.EmptyLocal
                    ClipboardActionResult.Pushed -> ClipboardOutcome.Pushed
                    is ClipboardReceipt -> ClipboardOutcome.Reply(response)
                    is ClipboardActionResult.Transfer -> {
                        val owner = response.owner
                        val handle = owner.handle
                        trace.milestone("shortcut.transfer", fields = mapOf("transferId" to handle.transferId.value))
                        registration.release()
                        if (current.view == ShortcutState.Background) {
                            owner.releaseToApplication()
                            trace.handedOff(handle.transferId)
                            return@launch
                        }
                        current = SessionStep.Showing(trace.opId, ShortcutState.Transferring(device, owner))
                        val outcome = handle.awaitOutcome()
                        ensureActive()
                        check(owner.claimCompletion())
                        when (outcome) {
                            is TransferOutcome.Success -> ClipboardOutcome.Files(outcome)
                            is TransferOutcome.Failed -> ClipboardOutcome.TransferFailed(outcome)
                            is TransferOutcome.Cancelled -> {
                                trace.complete("shortcut.cancelled")
                                current = SessionStep.Showing(trace.opId, ShortcutState.Closed)
                                return@launch
                            }
                        }
                    }
                }
                trace.complete("shortcut.finished", result.completionFields(current.view == ShortcutState.Background))
                finish(trace.opId, device, result)
            } catch (handoff: TransferHandedOff) {
                trace.handedOff(handoff.transferId)
                throw handoff
            } catch (cancel: CancellationException) {
                trace.complete("shortcut.cancelled")
                if (current.view != ShortcutState.Background) {
                    current = SessionStep.Showing(trace.opId, ShortcutState.Closed)
                }
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                trace.fail(
                    classifyErrorKind(error), "shortcut.failed",
                    throwable = error,
                )
                if (device != null) {
                    val failure = ClipboardOutcome.Error(shortcut.direction, OperationFailure.from(error))
                    finish(trace.opId, device, failure)
                } else if (current.view != ShortcutState.Closed) {
                    current = SessionStep.LoadFailed(trace.opId, target)
                }
            }
        }
    }

    private fun finish(opId: String, device: DeviceProfile, result: ClipboardOutcome) {
        if (current.view == ShortcutState.Background) {
            // A late file handle has already handed delivery to the transfer coordinator.
            check(result is ClipboardOutcome.Immediate)
            reportBackground(AppCompletion.Clipboard(opId, device.name, result))
            return
        }
        current = if (result is ClipboardOutcome.Failure) {
            SessionStep.Failed(opId, device, result)
        } else {
            SessionStep.Showing(opId, ShortcutState.Finished(device, result))
        }
    }

    fun handoff(trigger: HandoffTrigger): HandoffResult {
        val step = current
        val state = step.view
        val (phase, accepted) = when (state) {
            is ShortcutState.Running -> "request" to state.registration.protect(promote)
            is ShortcutState.Transferring -> "transfer" to promote(state.owner.handle.transferId)
            else -> return HandoffResult.NOT_RUNNING
        }
        // Only a voluntary handoff can keep the window if Android denies service protection.
        val result = if (accepted) HandoffResult.PROTECTED else when (trigger) {
            HandoffTrigger.USER_REQUEST -> HandoffResult.KEEP_OPEN
            HandoffTrigger.WINDOW_LEAVING, HandoffTrigger.WINDOW_CLEARED -> HandoffResult.UNPROTECTED
        }
        diagnostics.record(
            level = if (accepted) DiagnosticLevel.INFO else DiagnosticLevel.WARN,
            stage = DiagnosticStage.UI,
            event = "shortcut.background",
            sessionId = sessionId,
            opId = step.opId,
            fields = mapOf("trigger" to trigger.name, "result" to result.name, "phase" to phase),
        )
        if (result == HandoffResult.KEEP_OPEN) return result
        current = SessionStep.Showing(step.opId, ShortcutState.Background)
        when (state) {
            is ShortcutState.Running -> state.registration.showInBackground()
            is ShortcutState.Transferring -> {
                job?.cancel(TransferHandedOff(state.owner.handle.transferId))
                state.owner.releaseToApplication()
            }
        }
        return result
    }

    // CLEAR_TASK can finish the old window without a leave hint or a non-finishing stop.
    // Only work already authorized and started in the focused window may outlive it.
    fun releaseWindow(): HandoffResult {
        val result = handoff(HandoffTrigger.WINDOW_CLEARED)
        if (result == HandoffResult.NOT_RUNNING) discardWindow()
        return result
    }

    fun cancel() {
        val transfer = current.view as? ShortcutState.Transferring
        discardWindow()
        transfer?.owner?.let { owner ->
            owner.claimCompletion()
            owner.handle.cancel()
        }
    }

    private fun discardWindow() {
        if (current.view == ShortcutState.Closed || current.view == ShortcutState.Background) return
        current = SessionStep.Showing(current.opId, ShortcutState.Closed)
        recovery?.cancel()
        job?.cancel()
    }
}
