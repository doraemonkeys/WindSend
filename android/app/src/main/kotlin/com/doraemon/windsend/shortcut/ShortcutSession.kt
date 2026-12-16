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
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.platform.LocalClipboardContent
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
    data class LoadFailed(val target: ShortcutTarget) : Waiting("load_failed")
    data object NoDevices : Waiting("no_devices")
    data object Removed : Waiting("device_removed")
    data class Choose(val devices: List<DeviceProfile>) : Waiting("choose_device")
    data class Resolved(val device: DeviceProfile) : Resolution
    data class Running(val device: DeviceProfile, val registration: ClipboardRequestRegistration) : ShortcutState
    data class Transferring(val device: DeviceProfile, val owner: OwnedTransfer) : ShortcutState
    data class Finished(
        val device: DeviceProfile,
        val result: ClipboardOutcome,
        val original: PushSource? = null,
    ) : ShortcutState {
        val copySource = result.localCopySource
        val canRetry: Boolean
            get() = result is ClipboardOutcome.Failure && (result.direction == TransferDirection.DOWNLOAD || original != null)
        val canSendCurrent: Boolean
            get() = result is ClipboardOutcome.Failure && result.direction == TransferDirection.UPLOAD
    }
    data object Background : ShortcutState
    data object Closed : ShortcutState
}

internal fun ShortcutTarget.resolve(snapshot: DeviceStoreState.Settled, confirmedSoleDeviceId: String?): ShortcutState.Resolution {
    if (snapshot !is DeviceStoreState.Ready) return ShortcutState.LoadFailed(this)
    if (this is ShortcutTarget.Device) {
        return snapshot.findById(id)?.let(ShortcutState::Resolved) ?: ShortcutState.Removed
    }
    if (snapshot.devices.isEmpty()) return ShortcutState.NoDevices
    // A custom label can still name a removed peer. Never grant a new sole peer
    // unattended access just because the previous one disappeared.
    val sole = snapshot.devices.singleOrNull()
    if (this == ShortcutTarget.Automatic && sole != null && sole.id == confirmedSoleDeviceId) {
        return ShortcutState.Resolved(sole)
    }
    return ShortcutState.Choose(snapshot.devices)
}

internal enum class HandoffTrigger { USER_REQUEST, WINDOW_LEAVING }
internal enum class HandoffResult { PROTECTED, UNPROTECTED, KEEP_OPEN, NOT_RUNNING }

internal enum class SelectionPolicy { ONCE, WHEN_SOLE }

internal enum class PushSource { TEXT, URI }

internal sealed interface ShortcutAction {
    data object Fetch : ShortcutAction
    data class Push(val content: LocalClipboardContent) : ShortcutAction
}

private fun ClipboardOutcome.completionFields(background: Boolean): Map<String, String> = buildMap {
    put("destination", if (background) "application" else "shortcut")
    val outcome = when (val result = this@completionFields) {
        ClipboardOutcome.Pushed -> "pushed"
        ClipboardOutcome.EmptyLocal -> "empty_local"
        is ClipboardOutcome.Failure -> "failed"
        is ClipboardOutcome.Received -> when (val reply = result.receipt) {
            ClipboardReceipt.Empty -> "empty_remote"
            is ClipboardReceipt.Echo -> "unchanged"
            is ClipboardReceipt.Delivery -> {
                put("localWriteResult", reply.write.name)
                "received"
            }
        }
        is ClipboardOutcome.Files -> when (val transfer = result.outcome.completed) {
            is CompletedTransfer.Uploaded -> "uploaded"
            is CompletedTransfer.Downloaded -> {
                put("localWriteResult", transfer.clipboard.name)
                "downloaded"
            }
        }
    }
    put("outcome", outcome)
}

/** Main-thread state transitions. The scope belongs to the application, never to an Activity. */
internal class ShortcutSession(
    private val scope: CoroutineScope,
    val shortcut: ClipboardShortcut,
    private val confirmedSoleDeviceId: String?,
    private val devices: StateFlow<DeviceStoreState>,
    private val reload: suspend () -> Unit,
    private val rememberSoleDevice: (String) -> Unit,
    private val readClipboard: suspend () -> LocalClipboardContent,
    private val execute: suspend (ClipboardRequest, ShortcutAction) -> ClipboardActionResult,
    private val registerRequest: (DeviceProfile, Job, String) -> ClipboardRequestRegistration,
    private val promote: (TransferId) -> Boolean,
    private val reportBackground: (AppCompletion.Clipboard) -> Unit,
    private val diagnostics: DiagnosticRecorder,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val focused = MutableStateFlow(false)
    private val current = MutableStateFlow<ShortcutState>(ShortcutState.Opening)
    val state = current.asStateFlow()
    val sessionId = diagnostics.nextOperationId()
    private var job: Job? = null
    private var recovery: Job? = null
    private var operationId = sessionId
    // Memory only. A retry must not pick up a later clipboard or silently replace a revoked URI.
    private var original: ShortcutAction.Push? = null

    init {
        begin(shortcut.target, "tap")
    }

    fun focusChanged(hasFocus: Boolean) {
        focused.value = hasFocus
    }

    fun select(deviceId: String, policy: SelectionPolicy = SelectionPolicy.ONCE) {
        val picker = current.value as? ShortcutState.Choose ?: return
        if (picker.devices.none { it.id == deviceId }) return
        val ready = devices.value as? DeviceStoreState.Ready
        if (policy == SelectionPolicy.WHEN_SOLE && shortcut.target == ShortcutTarget.Automatic &&
            picker.devices.singleOrNull()?.id == deviceId && ready?.devices?.singleOrNull()?.id == deviceId
        ) {
            rememberSoleDevice(deviceId)
        }
        begin(ShortcutTarget.Device(deviceId), "selection")
    }

    fun retry() {
        when (val previous = current.value) {
            is ShortcutState.LoadFailed -> begin(previous.target, "reload")
            is ShortcutState.Finished -> if (previous.canRetry) {
                begin(ShortcutTarget.Device(previous.device.id), "retry")
            }
            else -> Unit
        }
    }

    fun sendCurrent() {
        val previous = current.value as? ShortcutState.Finished ?: return
        if (!previous.canSendCurrent) return
        original = null
        begin(ShortcutTarget.Device(previous.device.id), "send_current")
    }

    fun copySaved(publish: suspend (CopySource.Local, Long) -> ClipboardOutcome.LocalResult) {
        val state = current.value as? ShortcutState.Finished ?: return
        val source = state.copySource ?: return
        if (recovery?.isActive == true) return
        val at = nowMillis()
        recovery = scope.launch(DiagnosticOperationContext(operationId)) {
            val result = publish(source, at)
            if (current.value === state) current.value = state.copy(result = result)
        }
    }

    private suspend fun action(): ShortcutAction {
        if (shortcut.direction == TransferDirection.DOWNLOAD) return ShortcutAction.Fetch
        original?.let { return it }
        val content = readClipboard()
        return ShortcutAction.Push(content).also { if (content != LocalClipboardContent.Empty) original = it }
    }

    // The peer list may change while another window has focus. Only the snapshot
    // at the moment of activation is allowed to authorize an automatic push.
    private suspend fun resolveWhenFocused(target: ShortcutTarget): ShortcutState.Resolution {
        while (true) {
            focused.first { it }
            val snapshot = devices.awaitSettled()
            if (focused.value) return target.resolve(snapshot, confirmedSoleDeviceId)
        }
    }

    private fun begin(target: ShortcutTarget, trigger: String) {
        val requestedAt = nowMillis()
        val previous = current.value
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI,
            event = "shortcut.resolve",
            sessionId = sessionId,
            deviceId = (target as? ShortcutTarget.Device)?.id,
            fields = mapOf("direction" to shortcut.direction.name, "trigger" to trigger),
        )
        operationId = trace.opId
        current.value = ShortcutState.Opening
        job = scope.launch(DiagnosticOperationContext(trace.opId, RequestTiming("launcher_shortcut"))) {
            var device: DeviceProfile? = null
            try {
                if (previous is ShortcutState.LoadFailed) reload()
                val next = resolveWhenFocused(target)
                ensureActive()
                if (next is ShortcutState.Waiting) {
                    current.value = next
                    trace.complete("shortcut.waiting", mapOf("reason" to next.reason))
                    return@launch
                }
                device = (next as ShortcutState.Resolved).device
                val registration = registerRequest(device, coroutineContext.job, trace.opId)
                current.value = ShortcutState.Running(device, registration)
                trace.milestone("shortcut.execute", fields = mapOf("targetId" to device.id))
                val request = ClipboardRequest(device.id, requestedAt)
                val command = action()
                ensureActive()
                val response = execute(request, command)
                // A non-cooperative caller can still return a fresh handle after explicit cancellation.
                if (!isActive && response is ClipboardActionResult.Transfer) response.owner.handle.cancel()
                ensureActive()
                val result: ClipboardOutcome = when (response) {
                    ClipboardActionResult.EmptyLocal -> ClipboardOutcome.EmptyLocal
                    ClipboardActionResult.Pushed -> ClipboardOutcome.Pushed
                    is ClipboardReceipt -> ClipboardOutcome.Received(response)
                    is ClipboardActionResult.Transfer -> {
                        val owner = response.owner
                        val handle = owner.handle
                        trace.milestone("shortcut.transfer", fields = mapOf("transferId" to handle.transferId.value))
                        registration.release()
                        if (current.value == ShortcutState.Background) {
                            owner.releaseToApplication()
                            trace.complete("shortcut.handed_off")
                            return@launch
                        }
                        current.value = ShortcutState.Transferring(device, owner)
                        val outcome = handle.awaitOutcome()
                        ensureActive()
                        check(owner.claimCompletion())
                        when (outcome) {
                            is TransferOutcome.Success -> ClipboardOutcome.Files(outcome)
                            is TransferOutcome.Failed -> ClipboardOutcome.TransferFailed(outcome)
                            is TransferOutcome.Cancelled -> {
                                trace.complete("shortcut.cancelled")
                                current.value = ShortcutState.Closed
                                return@launch
                            }
                        }
                    }
                }
                trace.complete("shortcut.finished", result.completionFields(current.value == ShortcutState.Background))
                finish(device, result)
            } catch (cancel: CancellationException) {
                trace.milestone("shortcut.cancelled", DiagnosticLevel.INFO)
                if (current.value != ShortcutState.Background) current.value = ShortcutState.Closed
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                trace.fail(
                    classifyErrorKind(error), "shortcut.failed",
                    fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                if (device != null) {
                    finish(device, ClipboardOutcome.Error(shortcut.direction, OperationFailure.from(error)))
                } else if (current.value != ShortcutState.Closed) {
                    current.value = ShortcutState.LoadFailed(target)
                }
            }
        }
    }

    private fun finish(device: DeviceProfile, result: ClipboardOutcome) {
        if (current.value == ShortcutState.Background) {
            original = null
            // A late file handle has already handed delivery to the transfer coordinator.
            check(result is ClipboardOutcome.Immediate)
            reportBackground(AppCompletion.Clipboard(operationId, device.name, result))
            return
        }
        if (result !is ClipboardOutcome.Failure) original = null
        val source = when (original?.content) {
            is LocalClipboardContent.Text -> PushSource.TEXT
            is LocalClipboardContent.Image, is LocalClipboardContent.Files -> PushSource.URI
            LocalClipboardContent.Empty, null -> null
        }
        current.value = ShortcutState.Finished(device, result, source)
    }

    fun handoff(trigger: HandoffTrigger): HandoffResult {
        val state = current.value
        val accepted = when (state) {
            is ShortcutState.Running -> state.registration.protect(promote)
            is ShortcutState.Transferring -> promote(state.owner.handle.transferId)
            else -> return HandoffResult.NOT_RUNNING
        }
        // A voluntary request can be refused. Home or a locked screen can take the
        // window away regardless of whether the system accepted the service start.
        val result = when {
            accepted -> HandoffResult.PROTECTED
            trigger == HandoffTrigger.WINDOW_LEAVING -> HandoffResult.UNPROTECTED
            else -> HandoffResult.KEEP_OPEN
        }
        diagnostics.record(
            level = if (accepted) DiagnosticLevel.INFO else DiagnosticLevel.WARN,
            stage = DiagnosticStage.UI,
            event = "shortcut.background",
            sessionId = sessionId,
            opId = operationId,
            fields = mapOf("trigger" to trigger.name, "result" to result.name, "phase" to state.javaClass.simpleName),
        )
        if (result == HandoffResult.KEEP_OPEN) return result
        current.value = ShortcutState.Background
        original = null
        when (state) {
            is ShortcutState.Running -> state.registration.showInBackground()
            is ShortcutState.Transferring -> {
                job?.cancel()
                state.owner.releaseToApplication()
            }
        }
        return result
    }

    fun close() {
        val previous = current.value
        if (previous == ShortcutState.Closed || previous == ShortcutState.Background) return
        current.value = ShortcutState.Closed
        original = null
        recovery?.cancel()
        job?.cancel()
        if (previous is ShortcutState.Transferring) {
            previous.owner.claimCompletion()
            previous.owner.handle.cancel()
        }
    }
}
