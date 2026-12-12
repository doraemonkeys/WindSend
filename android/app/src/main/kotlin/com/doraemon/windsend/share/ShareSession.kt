package com.doraemon.windsend.share

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class ShareCloseReason { DISMISS, DIAGNOSTICS, OPEN_APP, DESTROYED }

internal interface ShareTransport {
    fun reportDeviceUsed(deviceId: String)
    suspend fun awaitReady(device: DeviceProfile)
    suspend fun sendText(deviceId: String, text: String)
    fun upload(deviceId: String, files: SharedPayload.Files, operation: DiagnosticOperationContext): TransferHandle
}

/**
 * One incoming intent, confined to the Activity's main scope. Closing is synchronous because the
 * sheet remains composed (and can still dispatch clicks) throughout its exit animation.
 */
internal class ShareSession(
    private val scope: CoroutineScope,
    private val devices: StateFlow<DeviceStoreState>,
    private val target: ShareTarget,
    private val payload: SharedPayload,
    private val transport: ShareTransport,
    private val diagnostics: DiagnosticRecorder,
    private val shareOpId: String,
    private val onFinished: (sentTo: DeviceProfile?) -> Unit,
    private val retryDeviceLoad: suspend () -> Unit,
    private val intentNanos: Long = System.nanoTime(),
) {
    private val mutableState = MutableStateFlow<ShareSessionState>(ShareSheetState.LoadingDevices)
    val state = mutableState.asStateFlow()
    private var attemptCount = 0
    private var attemptId = shareOpId
    private var selectedNanos: Long? = null
    private var sendJob: Job? = null
    private var loadingJob: Job?

    init {
        // Resolve synchronously before the first composition on a warm process.
        loadingJob = when (val current = devices.value) {
            is DeviceStoreState.Settled -> {
                resolve(current)
                null
            }
            DeviceStoreState.Loading -> scope.launch { resolve(devices.awaitSettled()) }
        }
    }

    private fun resolve(snapshot: DeviceStoreState.Settled) {
        if (state.value != ShareSheetState.LoadingDevices) return
        if (snapshot !is DeviceStoreState.Ready) {
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.SHARE,
                event = "share.devices.load_failed",
                opId = shareOpId,
                errorKind = DiagnosticErrorKind.IO_SOURCE,
            )
            mutableState.value = ShareSheetState.DeviceLoadFailed(shareOpId)
            return
        }
        val available = snapshot.devices
        val route = target.resolve(available)
        val missing = target != ShareTarget.Standard && route !is ShareSheetState.Sending
        diagnostics.record(
            level = if (missing) DiagnosticLevel.WARN else DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = if (missing) "share.direct_target.missing" else "share.target.resolved",
            opId = shareOpId,
            deviceId = (target as? ShareTarget.Direct)?.deviceId ?: (route as? ShareSheetState.Sending)?.device?.id,
            fields = mapOf(
                "deviceCount" to available.size.toString(),
                "autoSend" to (route is ShareSheetState.Sending).toString(),
                "invalidShortcut" to (target == ShareTarget.InvalidShortcut).toString(),
            ),
        )
        if (route is ShareSheetState.Sending) send(route) else mutableState.value = route
    }

    fun select(device: DeviceProfile) {
        val picker = state.value as? ShareSheetState.SelectDevice ?: return
        if (picker.devices.none { it.id == device.id }) return
        selectedNanos = System.nanoTime()
        // A missing shortcut followed by a successful send to another ID must be distinguishable
        // from an automatic redirect in release diagnostics.
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = "share.target.selected",
            opId = shareOpId,
            deviceId = device.id,
            fields = mapOf("reason" to picker.reason.name),
        )
        sendToCurrentDevice(device.id)
    }

    fun retry() {
        when (val failed = state.value) {
            is ShareSheetState.DeviceLoadFailed -> {
                selectedNanos = System.nanoTime()
                diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.SHARE,
                    event = "share.devices.retry",
                    opId = shareOpId,
                )
                mutableState.value = ShareSheetState.LoadingDevices
                loadingJob = scope.launch {
                    retryDeviceLoad()
                    resolve(devices.awaitSettled())
                }
            }
            is ShareSheetState.Failed -> sendToCurrentDevice(failed.device.id)
            is ShareSheetState.CompanionTextFailed ->
                send(ShareSheetState.Sending(failed.device, ShareSendPhase.CompanionText))
            else -> return
        }
    }

    fun switchDevice() {
        if (state.value !is ShareSheetState.Failed) return
        val available = currentDevices()
        mutableState.value = if (available.isEmpty()) {
            ShareSheetState.NoDevices
        } else {
            ShareSheetState.SelectDevice(available, PickerReason.ChooseDevice)
        }
    }

    private fun currentDevices() = (devices.value as? DeviceStoreState.Ready)?.devices.orEmpty()

    private fun sendToCurrentDevice(id: String) {
        // A peer can disappear while the picker or a failure sheet is open.
        val route = ShareTarget.Direct(id).resolve(currentDevices())
        if (route is ShareSheetState.Sending) send(route) else mutableState.value = route
    }

    fun close(reason: ShareCloseReason): Boolean {
        val sheet = state.value as? ShareSheetState ?: return false
        mutableState.value = ShareSessionState.Closed(sheet)
        loadingJob?.cancel()
        sendJob?.cancel()
        val sending = sheet as? ShareSheetState.Sending
        (sending?.phase as? ShareSendPhase.Uploading)?.handle?.cancel()
        val cancelled = reason == ShareCloseReason.DISMISS &&
            (sending != null || sheet == ShareSheetState.LoadingDevices || sheet is ShareSheetState.SelectDevice)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = if (cancelled) "share.cancelled" else "share.closed",
            opId = attemptId,
            deviceId = when (sheet) {
                is ShareSheetState.Failed -> sheet.device.id
                is ShareSheetState.CompanionTextFailed -> sheet.device.id
                else -> sending?.device?.id
            },
            fields = mapOf(
                "reason" to reason.name,
                "loadingDevices" to (sheet == ShareSheetState.LoadingDevices).toString(),
                "attempts" to attemptCount.toString(),
            ),
        )
        return true
    }

    /** The foreground retains ownership until the service has secured the URI grants. */
    fun handoff(accept: (DeviceProfile, TransferHandle, SharedPayload.Files) -> Boolean): Boolean {
        val sending = state.value as? ShareSheetState.Sending ?: return false
        val upload = sending.phase as? ShareSendPhase.Uploading ?: return false
        val files = payload as? SharedPayload.Files ?: return false
        if (!accept(sending.device, upload.handle, files)) return false
        mutableState.value = ShareSessionState.Closed(sending)
        sendJob?.cancel()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = "share.background_handoff.accepted",
            opId = attemptId,
            deviceId = sending.device.id,
            fields = mapOf("transferId" to upload.handle.transferId),
        )
        return true
    }

    private fun send(sending: ShareSheetState.Sending) {
        mutableState.value = sending
        val device = sending.device
        val textRetry = sending.phase == ShareSendPhase.CompanionText
        val opId = nextAttemptId(device, textRetry)
        attemptId = opId
        val timing = if (attemptCount == 1) {
            RequestTiming("share_intent", intentNanos, selectedNanos)
        } else {
            RequestTiming("share_retry")
        }
        val operation = DiagnosticOperationContext(opId, timing)
        sendJob = scope.launch(operation) {
            try {
                if (!textRetry) transport.reportDeviceUsed(device.id)
                transport.awaitReady(device)
                ensureActive()
                when (payload) {
                    SharedPayload.Empty -> finish(null)
                    is SharedPayload.TextOnly -> {
                        transport.sendText(device.id, payload.text)
                        finish(device)
                    }
                    is SharedPayload.Files -> if (textRetry) {
                        deliverCaption(
                            device, payload.companionText, opId,
                            ShareCompanionTextDeliverer.SOURCE_FOREGROUND_RETRY,
                        )
                    } else {
                        upload(device, payload, operation)
                    }
                }
            } catch (cancelled: CancellationException) {
                // The lifecycle can cancel this waiter before onDestroy. Uploads live in the app
                // scope, so the current foreground owner must still cancel the handle.
                if (scope.isActive) finish(null) else close(ShareCloseReason.DESTROYED)
                throw cancelled
            } catch (err: Exception) {
                if (state.value !is ShareSheetState.Sending) return@launch
                if ((state.value as? ShareSheetState.Sending)?.phase == ShareSendPhase.CompanionText) {
                    failCaption(device, err, opId)
                } else {
                    fail(device, ShareFailure.Error(err), opId)
                }
            }
        }
    }

    private suspend fun upload(device: DeviceProfile, files: SharedPayload.Files, operation: DiagnosticOperationContext) {
        val opId = operation.opId
        val handle = transport.upload(device.id, files, operation)
        mutableState.value = ShareSheetState.Sending(device, ShareSendPhase.Uploading(handle))
        val outcome = handle.awaitOutcome()
        if (state.value !is ShareSheetState.Sending) return
        when (outcome) {
            is TransferOutcome.Cancelled -> finish(null)
            is TransferOutcome.Failed -> fail(device, ShareFailure.Transfer(outcome), outcome.diagnosticOpId ?: opId)
            is TransferOutcome.Success -> {
                // The upload is no longer eligible for handoff. Exactly one owner may send the caption.
                mutableState.value = ShareSheetState.Sending(device, ShareSendPhase.CompanionText)
                deliverCaption(
                    device, files.companionText, outcome.diagnosticOpId ?: opId,
                    ShareCompanionTextDeliverer.SOURCE_FOREGROUND,
                )
            }
        }
    }

    private suspend fun deliverCaption(device: DeviceProfile, caption: String?, opId: String, source: String) {
        val delivery = ShareCompanionTextDeliverer.deliver(
            deviceId = device.id,
            companionText = caption,
            opId = opId,
            source = source,
            diagnostics = diagnostics,
            sendText = transport::sendText,
        )
        if (state.value !is ShareSheetState.Sending) return
        when (delivery) {
            CompanionTextDeliveryResult.Skipped, CompanionTextDeliveryResult.Delivered -> finish(device)
            is CompanionTextDeliveryResult.Failed ->
                failCaption(device, delivery.error, opId)
        }
    }

    private fun failCaption(device: DeviceProfile, error: Throwable, opId: String) {
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.SHARE,
            event = "share.send.partial",
            opId = opId,
            deviceId = device.id,
            errorKind = UserErrorMessageMapper.classifyErrorKind(error),
        )
        mutableState.value = ShareSheetState.CompanionTextFailed(device, error, opId)
    }

    private fun fail(device: DeviceProfile, failure: ShareFailure, opId: String) {
        diagnostics.record(
            level = DiagnosticLevel.ERROR,
            stage = DiagnosticStage.SHARE,
            event = "share.send.failed",
            opId = opId,
            deviceId = device.id,
            errorKind = when (failure) {
                is ShareFailure.Error -> UserErrorMessageMapper.classifyErrorKind(failure.throwable)
                is ShareFailure.Transfer -> failure.outcome.errorKind
            },
            fields = when (failure) {
                is ShareFailure.Error -> mapOf("errorType" to failure.throwable::class.java.simpleName)
                is ShareFailure.Transfer -> mapOf("failureKind" to failure.outcome.failureKind.name)
            },
        )
        mutableState.value = ShareSheetState.Failed(
            device = device,
            failure = failure,
            canSwitchDevice = currentDevices().any { it.id != device.id },
            diagnosticOpId = opId,
        )
    }

    private fun finish(sentTo: DeviceProfile?) {
        val sending = state.value as? ShareSheetState.Sending ?: return
        mutableState.value = ShareSessionState.Closed(sending)
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = if (sentTo == null) "share.send.cancelled" else "share.send.complete",
            opId = attemptId,
            deviceId = sending.device.id,
        )
        onFinished(sentTo)
    }

    private fun nextAttemptId(device: DeviceProfile, textRetry: Boolean): String {
        if (++attemptCount == 1) return shareOpId
        val opId = diagnostics.nextOperationId()
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.SHARE,
            event = if (textRetry) "share.companion_text.retry" else "share.send.retry",
            opId = opId,
            deviceId = device.id,
            fields = mapOf("attempt" to attemptCount.toString(), "initialShareOpId" to shareOpId),
        )
        return opId
    }
}
