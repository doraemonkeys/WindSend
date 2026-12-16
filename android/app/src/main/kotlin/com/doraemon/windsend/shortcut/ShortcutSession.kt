package com.doraemon.windsend.shortcut

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RequestTiming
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal sealed interface ShortcutState {
    data object Opening : ShortcutState
    sealed interface Resolution : ShortcutState
    sealed class Waiting(val reason: String) : Resolution
    data class LoadFailed(val target: ShortcutTarget) : Waiting("load_failed")
    data object NoDevices : Waiting("no_devices")
    data object Removed : Waiting("device_removed")
    data class Choose(val devices: List<DeviceProfile>) : Waiting("multiple_devices")
    data class Running(val device: DeviceProfile) : Resolution
    data class Transferring(val device: DeviceProfile, val handle: TransferHandle) : ShortcutState
    data class Finished(val device: DeviceProfile, val result: ShortcutResult) : ShortcutState
    data object Closed : ShortcutState
}

internal fun ShortcutTarget.resolve(snapshot: DeviceStoreState.Settled): ShortcutState.Resolution {
    if (snapshot !is DeviceStoreState.Ready) return ShortcutState.LoadFailed(this)
    return when (this) {
        is ShortcutTarget.Device -> snapshot.findById(id)?.let(ShortcutState::Running) ?: ShortcutState.Removed
        ShortcutTarget.Automatic -> when (snapshot.devices.size) {
            0 -> ShortcutState.NoDevices
            1 -> ShortcutState.Running(snapshot.devices.single())
            else -> ShortcutState.Choose(snapshot.devices)
        }
    }
}

/** All transitions run on the main thread. Focus can return many times for a single tap. */
internal class ShortcutSession(
    private val scope: CoroutineScope,
    val shortcut: ClipboardShortcut,
    private val devices: StateFlow<DeviceStoreState>,
    private val reload: suspend () -> Unit,
    private val execute: suspend (TransferDirection, ClipboardRequest) -> ClipboardActionResult,
    private val promote: (TransferId) -> Boolean,
    private val routeCompletion: (TransferHandle) -> Unit,
    private val diagnostics: DiagnosticRecorder,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val focused = MutableStateFlow(false)
    private val current = MutableStateFlow<ShortcutState>(ShortcutState.Opening)
    val state = current.asStateFlow()
    val sessionId = diagnostics.nextOperationId()
    private var job: Job? = null

    init {
        begin(shortcut.target)
    }

    fun focusChanged(hasFocus: Boolean) {
        focused.value = hasFocus
    }

    fun select(deviceId: String) {
        val picker = current.value as? ShortcutState.Choose ?: return
        if (picker.devices.none { it.id == deviceId }) return
        begin(ShortcutTarget.Device(deviceId))
    }

    fun retry() {
        when (val previous = current.value) {
            is ShortcutState.LoadFailed -> begin(previous.target)
            is ShortcutState.Finished -> if (previous.result.status == ShortcutStatus.FAILURE) {
                // A retry must never switch to a newly paired sole recipient.
                begin(ShortcutTarget.Device(previous.device.id))
            }
            else -> Unit
        }
    }

    private fun begin(target: ShortcutTarget) {
        val requestedAt = nowMillis()
        val previous = current.value
        val trigger = when (previous) {
            is ShortcutState.Choose -> "selection"
            is ShortcutState.Finished -> "retry"
            is ShortcutState.LoadFailed -> "reload"
            else -> "tap"
        }
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI,
            event = "shortcut.resolve",
            sessionId = sessionId,
            deviceId = (target as? ShortcutTarget.Device)?.id,
            fields = mapOf("direction" to shortcut.direction.name, "trigger" to trigger),
        )
        current.value = ShortcutState.Opening
        job = scope.launch(DiagnosticOperationContext(trace.opId, RequestTiming("launcher_shortcut"))) {
            try {
                if (previous is ShortcutState.LoadFailed) reload()
                val next = target.resolve(devices.awaitSettled())
                current.value = next
                val device = when (next) {
                    is ShortcutState.Running -> next.device
                    is ShortcutState.Waiting -> {
                        trace.complete("shortcut.waiting", mapOf("reason" to next.reason))
                        return@launch
                    }
                }
                // On a warm launch hydration can finish before Android grants clipboard access.
                focused.first { it }
                trace.milestone("shortcut.execute", fields = mapOf("targetId" to device.id))
                val request = ClipboardRequest(device.id, requestedAt)
                val result = when (val action = execute(shortcut.direction, request)) {
                    ClipboardActionResult.EmptyLocal -> ShortcutResult.EmptyLocal
                    ClipboardActionResult.Pushed -> ShortcutResult.Pushed
                    is ClipboardReceipt -> ShortcutResult.Received(action)
                    is ClipboardActionResult.Transfer -> {
                        val handle = action.handle
                        trace.milestone("shortcut.transfer", fields = mapOf("transferId" to handle.transferId.value))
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
                current.value = ShortcutState.Finished(device, result)
            } catch (cancel: CancellationException) {
                trace.milestone("shortcut.detached", DiagnosticLevel.INFO)
                throw cancel
            } catch (error: Exception) {
                trace.fail(
                    UserErrorMessageMapper.classifyErrorKind(error), "shortcut.failed",
                    fields = mapOf("errorType" to error.javaClass.simpleName),
                )
                current.value = when (val state = current.value) {
                    is ShortcutState.Running -> ShortcutState.Finished(state.device, ShortcutResult.Error(error))
                    is ShortcutState.Transferring -> ShortcutState.Finished(state.device, ShortcutResult.Error(error))
                    else -> ShortcutState.LoadFailed(target)
                }
            }
        }
    }

    fun cancelTransfer() {
        (current.value as? ShortcutState.Transferring)?.handle?.cancel()
    }

    fun background(): Boolean {
        val transfer = current.value as? ShortcutState.Transferring ?: return false
        if (!promote(transfer.handle.transferId)) return false
        close()
        return true
    }

    // Destruction and a successful handoff both relinquish foreground ownership exactly once.
    fun close() {
        val previous = current.value
        if (previous == ShortcutState.Closed) return
        current.value = ShortcutState.Closed
        job?.cancel()
        if (previous is ShortcutState.Transferring) {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.UI,
                event = "shortcut.background",
                sessionId = sessionId,
                deviceId = previous.device.id,
                fields = mapOf("transferId" to previous.handle.transferId.value),
            )
            routeCompletion(previous.handle)
        }
    }
}
