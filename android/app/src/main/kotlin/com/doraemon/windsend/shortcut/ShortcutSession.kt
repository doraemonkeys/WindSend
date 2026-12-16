package com.doraemon.windsend.shortcut

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.platform.LocalClipboardContent
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.ClipboardActionResult
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardRequest
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferHandle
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
import kotlinx.coroutines.launch

internal sealed interface ShortcutState {
    data object Opening : ShortcutState
    sealed interface Resolution : ShortcutState
    sealed class Waiting(val reason: String) : Resolution
    data class LoadFailed(val target: ShortcutTarget) : Waiting("load_failed")
    data object NoDevices : Waiting("no_devices")
    data object Removed : Waiting("device_removed")
    data class Choose(val devices: List<DeviceProfile>) : Waiting("choose_device")
    data class Running(val device: DeviceProfile) : Resolution
    data class Transferring(val device: DeviceProfile, val handle: TransferHandle) : ShortcutState
    data class Finished(val device: DeviceProfile, val result: ShortcutResult, val original: PushSource? = null) : ShortcutState
    data object Closed : ShortcutState
}

internal fun ShortcutTarget.resolve(snapshot: DeviceStoreState.Settled, soleDeviceAtPin: String?): ShortcutState.Resolution {
    if (snapshot !is DeviceStoreState.Ready) return ShortcutState.LoadFailed(this)
    if (this is ShortcutTarget.Device) {
        return snapshot.findById(id)?.let(ShortcutState::Running) ?: ShortcutState.Removed
    }
    if (snapshot.devices.isEmpty()) return ShortcutState.NoDevices
    // A custom label can still name a removed peer. Never grant a new sole peer
    // unattended access just because the previous one disappeared.
    val sole = snapshot.devices.singleOrNull()
    if (this == ShortcutTarget.Automatic && sole != null && sole.id == soleDeviceAtPin) {
        return ShortcutState.Running(sole)
    }
    return ShortcutState.Choose(snapshot.devices)
}

internal enum class PushSource { TEXT, URI }

internal sealed interface ShortcutAction {
    data object Fetch : ShortcutAction
    data class Push(val content: LocalClipboardContent) : ShortcutAction
}

/** Main-thread state transitions. The scope belongs to the application, never to an Activity. */
internal class ShortcutSession(
    private val scope: CoroutineScope,
    val shortcut: ClipboardShortcut,
    private val soleDeviceAtPin: String?,
    private val devices: StateFlow<DeviceStoreState>,
    private val reload: suspend () -> Unit,
    private val readClipboard: suspend () -> LocalClipboardContent,
    private val execute: suspend (ClipboardRequest, ShortcutAction) -> ClipboardActionResult,
    private val protectRequest: (DeviceProfile, Job, String) -> Boolean,
    private val promote: (TransferId) -> Boolean,
    private val reportBackground: (ShortcutResult) -> Unit,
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

    fun select(deviceId: String) {
        val picker = current.value as? ShortcutState.Choose ?: return
        if (picker.devices.any { it.id == deviceId }) begin(ShortcutTarget.Device(deviceId), "selection")
    }

    fun retry() {
        when (val previous = current.value) {
            is ShortcutState.LoadFailed -> begin(previous.target, "reload")
            is ShortcutState.Finished -> if (previous.result.status == ShortcutStatus.FAILURE) {
                if (shortcut.direction == TransferDirection.UPLOAD && previous.original == null) return
                begin(ShortcutTarget.Device(previous.device.id), "retry")
            }
            else -> Unit
        }
    }

    fun sendCurrent() {
        val previous = current.value as? ShortcutState.Finished ?: return
        if (shortcut.direction != TransferDirection.UPLOAD || previous.result.status != ShortcutStatus.FAILURE) return
        original = null
        begin(ShortcutTarget.Device(previous.device.id), "send_current")
    }

    fun copySaved(publish: suspend (ShortcutResult, Long) -> ShortcutResult) {
        val state = current.value as? ShortcutState.Finished ?: return
        if (!state.result.canCopy || recovery?.isActive == true) return
        val at = nowMillis()
        recovery = scope.launch(DiagnosticOperationContext(operationId)) {
            val result = publish(state.result, at)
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
            if (focused.value) return target.resolve(snapshot, soleDeviceAtPin)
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
                device = (next as ShortcutState.Running).device
                current.value = next
                trace.milestone("shortcut.execute", fields = mapOf("targetId" to device.id))
                val request = ClipboardRequest(device.id, requestedAt)
                val command = action()
                ensureActive()
                val response = execute(request, command)
                // A non-cooperative caller can still return a fresh handle after explicit cancellation.
                if (!isActive && response is ClipboardActionResult.Transfer) response.handle.cancel()
                ensureActive()
                val result = when (response) {
                    ClipboardActionResult.EmptyLocal -> ShortcutResult.EmptyLocal
                    ClipboardActionResult.Pushed -> ShortcutResult.Pushed
                    is ClipboardReceipt -> ShortcutResult.Received(response)
                    is ClipboardActionResult.Transfer -> {
                        val handle = response.handle
                        trace.milestone("shortcut.transfer", fields = mapOf("transferId" to handle.transferId.value))
                        if (current.value == ShortcutState.Closed) {
                            handle.releaseToApplication()
                            trace.complete("shortcut.handed_off")
                            return@launch
                        }
                        current.value = ShortcutState.Transferring(device, handle)
                        when (val outcome = handle.awaitOutcome()) {
                            is TransferOutcome.Success -> ShortcutResult.Files(outcome)
                            is TransferOutcome.Failed -> ShortcutResult.TransferFailed(outcome)
                            is TransferOutcome.Cancelled -> {
                                trace.complete("shortcut.cancelled")
                                current.value = ShortcutState.Closed
                                return@launch
                            }
                        }
                    }
                }
                trace.complete("shortcut.finished", mapOf("status" to result.status.name))
                finish(device, result)
            } catch (cancel: CancellationException) {
                trace.milestone("shortcut.detached", DiagnosticLevel.INFO)
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                trace.fail(
                    UserErrorMessageMapper.classifyErrorKind(error), "shortcut.failed",
                    fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                if (device != null) finish(device, ShortcutResult.Error(error))
                else if (current.value != ShortcutState.Closed) current.value = ShortcutState.LoadFailed(target)
            }
        }
    }

    private fun finish(device: DeviceProfile, result: ShortcutResult) {
        if (current.value == ShortcutState.Closed) {
            original = null
            reportBackground(result)
            return
        }
        if (result.status != ShortcutStatus.FAILURE) original = null
        val source = when (original?.content) {
            is LocalClipboardContent.Text -> PushSource.TEXT
            is LocalClipboardContent.Image, is LocalClipboardContent.Files -> PushSource.URI
            LocalClipboardContent.Empty, null -> null
        }
        current.value = ShortcutState.Finished(device, result, source)
    }

    fun cancel() {
        when (val state = current.value) {
            is ShortcutState.Transferring -> state.handle.cancel()
            else -> close()
        }
    }

    // Home can take the window away even if Android refuses to start the service.
    // A voluntary dismissal can instead keep the window open and show the failure.
    fun background(leaving: Boolean = false): Boolean {
        val state = current.value
        val accepted = when (state) {
            is ShortcutState.Running -> protectRequest(state.device, checkNotNull(job), operationId)
            is ShortcutState.Transferring -> promote(state.handle.transferId)
            else -> return false
        }
        if (accepted || leaving) {
            diagnostics.record(
                level = if (accepted) DiagnosticLevel.INFO else DiagnosticLevel.WARN,
                stage = DiagnosticStage.UI,
                event = "shortcut.background",
                sessionId = sessionId,
                opId = operationId,
                fields = mapOf("accepted" to accepted.toString(), "phase" to state.javaClass.simpleName),
            )
            if (state is ShortcutState.Running) current.value = ShortcutState.Closed else close()
        }
        return accepted
    }

    fun close() {
        val previous = current.value
        if (previous == ShortcutState.Closed) return
        current.value = ShortcutState.Closed
        original = null
        recovery?.cancel()
        job?.cancel()
        if (previous is ShortcutState.Transferring) previous.handle.releaseToApplication()
    }
}
