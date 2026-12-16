package com.doraemon.windsend.transfer

import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.awaitSettled
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.FolderScanException
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.TransportRouter
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.io.StreamLengthException
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.SessionConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application-scoped coordinator owning active upload and download lifecycles independently of
 * Compose Activity / navigation scopes.
 *
 * Design rationale:
 * - Both uploads and downloads survive screen rotation and navigation between Home, Settings, and
 *   Diagnostics without dropping sockets or losing progress.
 * - `HomeScreen`, `DeviceCard`, `ShareReceiverActivity`, and `TransferForegroundService` observe
 *   the exact same [activeTransfers] and [completionEvents] streams with unified cancellation and
 *   per-device concurrency guards.
 */
class TransferCoordinator(
    private val scope: CoroutineScope,
    private val actionExecutor: DeviceActionExecutor,
    private val uploader: FileUploader,
    private val downloader: FileDownloader,
    private val destinationFactoryProvider: () -> DownloadDestinationFactory,
    private val devices: StateFlow<DeviceStoreState>,
    private val localDeviceNameProvider: () -> String,
    private val connectorFactory: (DeviceProfile, String, Boolean) -> SessionConnector,
    private val downloadClipboard: DownloadClipboard,
    private val awaitEnvironmentReady: suspend (DeviceProfile) -> Unit = {},
    private val registry: ActiveTransferRegistry = ActiveTransferRegistry(),
    private val onTransferLifecycleChanged: () -> Unit = {},
    private val diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
    private val onCompletionEvent: (TransferCompletionEvent) -> Unit = {},
    private val historyRecorder: TransferHistoryRecorder = TransferHistoryRecorder.NoOp,
) {
    val activeTransfers = registry.activeTransfers

    private val _completionEvents = MutableSharedFlow<TransferCompletionEvent>(extraBufferCapacity = 16)
    val completionEvents: SharedFlow<TransferCompletionEvent> = _completionEvents.asSharedFlow()

    internal fun protectClipboardRequest(
        device: DeviceProfile,
        direction: TransferDirection,
        job: Job,
        opId: String,
        promote: (TransferId) -> Boolean,
    ): Boolean {
        val id = TransferId(UUID.randomUUID().toString())
        val state = ActiveTransferState(
            id, device.id, device.name, direction, TransferPhase.PREPARING, TransferStartKind.CLIPBOARD_REQUEST,
        )
        val release = registry.trackPreparation(state, job) { notifyLifecycleChanged(id, opId) }
        // Rejected voluntary handoffs leave the same job interactive. Do not publish
        // a second preparation if the user retries or the response becomes a file.
        var accepted = false
        try {
            accepted = promote(id)
            return accepted
        } finally {
            if (!accepted) release()
        }
    }

    fun startUpload(
        deviceId: String,
        resolveBatch: suspend () -> ResolvedUploadBatch,
        startKind: TransferStartKind = TransferStartKind.FILE_UPLOAD,
        completion: CompletionDestination = CompletionDestination.APPLICATION,
        operation: DiagnosticOperationContext? = null,
        sourceUriStrings: List<String> = emptyList(),
    ): TransferHandle {
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.UPLOAD,
            startKind = startKind,
            initialTotalBytes = 0L,
            initialTotalFiles = 0,
            completion = completion,
            operation = operation,
            readGrants = ReadGrantCandidates.fromSources(sourceUriStrings),
        ) { transferId, diagnosticOpId, profile ->
            executeUpload(
                transferId = transferId,
                diagnosticOpId = diagnosticOpId,
                deviceId = profile.id,
                deviceName = profile.name,
                resolveBatch = resolveBatch,
            )
        }
    }

    fun startDownload(
        deviceId: String,
        plan: DownloadPlan,
        requestedAtMillis: Long = System.currentTimeMillis(),
        completion: CompletionDestination = CompletionDestination.APPLICATION,
        operation: DiagnosticOperationContext? = null,
    ): TransferHandle {
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.DOWNLOAD,
            startKind = TransferStartKind.DOWNLOAD,
            initialTotalBytes = plan.totalBytes,
            initialTotalFiles = plan.totalFiles,
            completion = completion,
            operation = operation,
        ) { transferId, diagnosticOpId, profile ->
            executeDownload(
                requestedAtMillis = requestedAtMillis,
                transferId = transferId,
                diagnosticOpId = diagnosticOpId,
                deviceId = profile.id,
                deviceName = profile.name,
                plan = plan,
            )
        }
    }

    fun cancelDeviceTransfer(deviceId: String) = registry.cancelDevice(deviceId)

    fun cancelTransfer(transferId: TransferId) {
        registry.cancelTransfers(setOf(transferId))
    }

    private fun resolveProfile(deviceId: String): DeviceProfile? =
        (devices.value as? DeviceStoreState.Ready)?.findById(deviceId)

    private fun launchDeviceTransfer(
        deviceId: String,
        direction: TransferDirection,
        startKind: TransferStartKind,
        initialTotalBytes: Long,
        initialTotalFiles: Int,
        completion: CompletionDestination,
        operation: DiagnosticOperationContext?,
        readGrants: ReadGrantCandidates = ReadGrantCandidates.None,
        runTransfer: suspend (transferId: TransferId, diagnosticOpId: String, profile: DeviceProfile) -> TransferOutcome,
    ): TransferHandle {
        val initialDevices = devices.value
        val initialProfile = (initialDevices as? DeviceStoreState.Ready)?.findById(deviceId)
        // A UUID is a routing key, never a display name while the picker result awaits storage.
        val initialName = initialProfile?.name
        val transferId = TransferId(UUID.randomUUID().toString())
        val context = operation ?: DiagnosticOperationContext(diagnostics.nextOperationId())
        val diagnosticOpId = context.opId
        val outcomeDeferred = CompletableDeferred<TransferOutcome>()

        fun rejection(reason: Rejection): TransferOutcome.Failed {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = reason.event,
                opId = diagnosticOpId,
                deviceId = deviceId,
                errorKind = reason.error,
                fields = mapOf("direction" to direction.name),
            )
            return TransferOutcome.Failed(
                deviceId = deviceId,
                deviceName = initialName,
                direction = direction,
                failureKind = reason.kind,
                errorKind = reason.error,
                diagnosticOpId = diagnosticOpId,
            )
        }

        fun deliver(outcome: TransferOutcome) {
            outcomeDeferred.complete(outcome)
            if (completion == CompletionDestination.APPLICATION) {
                dispatchCompletionEvent(TransferCompletionEvent(transferId = transferId, outcome = outcome))
            }
        }

        fun handle(cancel: () -> Unit): TransferHandle {
            if (completion == CompletionDestination.APPLICATION) return TransferHandle(transferId, cancel, outcomeDeferred)
            return TransferHandle(transferId, cancel, outcomeDeferred) {
                scope.launch {
                    dispatchCompletionEvent(TransferCompletionEvent(transferId, outcomeDeferred.await()))
                }
            }
        }

        fun reject(reason: Rejection): TransferHandle {
            deliver(rejection(reason))
            return handle {}
        }

        if (initialDevices == DeviceStoreState.Failed) return reject(Rejection.LOAD_FAILED)
        if (initialDevices is DeviceStoreState.Ready && initialProfile == null) {
            return reject(Rejection.MISSING)
        }

        val initialState = ActiveTransferState(
            transferId = transferId,
            deviceId = deviceId,
            deviceName = initialName,
            direction = direction,
            phase = TransferPhase.PREPARING,
            startKind = startKind,
            totalBytes = initialTotalBytes,
            totalFiles = initialTotalFiles,
        )

        val finalized = AtomicBoolean(false)
        fun finalizeTransfer(outcome: TransferOutcome) {
            if (!finalized.compareAndSet(false, true)) return
            registry.release(deviceId, transferId)
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.TRANSFER,
                event = when (outcome) {
                    is TransferOutcome.Cancelled -> "transfer.cancelled"
                    is TransferOutcome.Success -> "transfer.complete"
                    is TransferOutcome.Failed -> "transfer.failed"
                },
                opId = diagnosticOpId,
                deviceId = deviceId,
                fields = buildMap {
                    put("direction", direction.name)
                    put("transferId", transferId.value)
                    if (outcome is TransferOutcome.Failed) put("failure", outcome.failureKind.name)
                },
            )
            notifyLifecycleChanged(transferId, diagnosticOpId)
            deliver(outcome)
        }

        // Publish grant candidates with the claim so an immediate handoff sees them even
        // while the upload is still waiting for the device store or file metadata.
        val job = registry.claim(initialState, readGrants) {
            scope.launch(
                context = context,
                start = CoroutineStart.LAZY,
            ) {
                if (initialProfile != null) {
                    finalizeTransfer(runTransfer(transferId, diagnosticOpId, initialProfile))
                    return@launch
                }
                if (devices.value == DeviceStoreState.Loading) {
                    diagnostics.record(
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.TRANSFER,
                        event = "transfer.awaiting_devices",
                        opId = diagnosticOpId,
                        deviceId = deviceId,
                    )
                }
                val snapshot = devices.awaitSettled()
                ensureActive()
                val profile = (snapshot as? DeviceStoreState.Ready)?.findById(deviceId)
                val outcome = when {
                    snapshot == DeviceStoreState.Failed -> rejection(Rejection.LOAD_FAILED)
                    profile == null -> rejection(Rejection.MISSING)
                    else -> {
                        registry.updateState(deviceId, transferId) { it.copy(deviceName = profile.name) }
                        runTransfer(transferId, diagnosticOpId, profile)
                    }
                }
                finalizeTransfer(outcome)
            }
        } ?: return reject(Rejection.BUSY)
        // Safety net for CoroutineStart.LAZY: if the job or parent scope is cancelled before
        // start() executes the body, invokeOnCompletion still runs and releases the per-device lock.
        job.invokeOnCompletion {
            finalizeTransfer(
                TransferOutcome.Cancelled(
                    deviceId = deviceId,
                    deviceName = initialName,
                    direction = direction,
                    diagnosticOpId = diagnosticOpId,
                ),
            )
        }
        if (!finalized.get()) {
            notifyLifecycleChanged(transferId, diagnosticOpId)
        }
        job.start()

        return handle { cancelTransfer(transferId) }
    }

    private suspend fun executeUpload(
        transferId: TransferId,
        diagnosticOpId: String,
        deviceId: String,
        deviceName: String,
        resolveBatch: suspend () -> ResolvedUploadBatch,
    ): TransferOutcome {
        var enteredActionExecutor = false
        return try {
            resolveBatch().use { batch ->
                if (batch.plan.isEmpty) {
                    diagnostics.record(
                        level = DiagnosticLevel.WARN,
                        stage = DiagnosticStage.TRANSFER,
                        event = "transfer.upload.empty_batch",
                        opId = diagnosticOpId,
                        deviceId = deviceId,
                    )
                    return TransferOutcome.Failed(
                        deviceId = deviceId,
                        deviceName = deviceName,
                        direction = TransferDirection.UPLOAD,
                        failureKind = TransferFailureKind.NO_FILES_TO_UPLOAD,
                        errorKind = DiagnosticErrorKind.IO_SOURCE,
                        diagnosticOpId = diagnosticOpId,
                    )
                }

                registry.updateState(deviceId, transferId) { state ->
                    state.copy(
                        phase = TransferPhase.TRANSFERRING,
                        totalBytes = batch.plan.totalBytes,
                        totalFiles = batch.plan.totalFiles,
                        currentFileName = batch.plan.files.firstOrNull()?.displayName
                            ?: batch.plan.emptyDirs.firstOrNull().orEmpty(),
                    )
                }
                // Notify observer now that resolved totalBytes / totalFiles are known so large
                // uploads promote to FGS immediately while the Activity is still in foreground.
                notifyLifecycleChanged(transferId, diagnosticOpId)

                resolveProfile(deviceId)?.let { awaitEnvironmentReady(it) }
                val localName = localDeviceNameProvider()
                val preferDirectFirst = batch.plan.totalBytes > TransportRouter.LARGE_TRANSFER_DIRECT_FIRST_BYTES
                var opAccepted = false
                enteredActionExecutor = true
                val result = actionExecutor.execute(
                    deviceId = deviceId,
                    actionName = "pasteFile",
                    localDeviceName = localName,
                    // Skip LAN rediscovery if the peer already accepted uploadInfo on this IP;
                    // mid-stream socket drops mean the link broke, not that the host changed IP.
                    canRestart = { !opAccepted },
                ) { currentProfile ->
                    opAccepted = false
                    uploader.upload(
                        plan = batch.plan,
                        deviceId = currentProfile.id,
                        connector = connectorFactory(currentProfile, localName, preferDirectFirst),
                        maxConcurrency = currentProfile.uploadThreads.coerceAtLeast(1),
                        onOperationAccepted = { mode ->
                            opAccepted = true
                            registry.updateState(deviceId, transferId) { state ->
                                state.copy(connectionMode = mode)
                            }
                        },
                        onProgress = { snap ->
                            registry.updateState(deviceId, transferId) { state ->
                                state.copy(
                                    phase = TransferPhase.TRANSFERRING,
                                    transferredBytes = snap.transferredBytes,
                                    totalBytes = snap.totalBytes,
                                    completedFiles = snap.completedFiles,
                                    totalFiles = snap.totalFiles,
                                    currentFileName = snap.currentFileName,
                                    bytesPerSecond = snap.bytesPerSecond,
                                )
                            }
                        },
                    )
                }
                val mappedHistory = TransferHistoryMapper.fromUploadBatch(batch)
                historyRecorder.recordFileTransferAsync(
                    direction = HistoryDirection.OUTGOING,
                    peerDeviceId = deviceId,
                    peerDeviceName = deviceName,
                    items = mappedHistory.items,
                    totalBytes = result.totalBytes,
                    totalFileCount = mappedHistory.totalFileCount,
                    totalDirectoryCount = mappedHistory.totalDirectoryCount,
                    diagnosticOpId = diagnosticOpId,
                )
                TransferOutcome.Success(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    direction = TransferDirection.UPLOAD,
                    completed = CompletedTransfer.Uploaded(result),
                    diagnosticOpId = diagnosticOpId,
                )
            }
        } catch (_: CancellationException) {
            TransferOutcome.Cancelled(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.UPLOAD,
                diagnosticOpId = diagnosticOpId,
            )
        } catch (err: Throwable) {
            buildFailedOutcome(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.UPLOAD,
                diagnosticOpId = diagnosticOpId,
                err = err,
                logPreExecutorFailure = !enteredActionExecutor,
                prepareFailureEvent = "transfer.upload.prepare_failed",
            )
        }
    }

    private suspend fun executeDownload(
        requestedAtMillis: Long,
        transferId: TransferId,
        diagnosticOpId: String,
        deviceId: String,
        deviceName: String,
        plan: DownloadPlan,
    ): TransferOutcome {
        var enteredActionExecutor = false
        return try {
            if (plan.isEmpty) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.TRANSFER,
                    event = "transfer.download.empty_plan",
                    opId = diagnosticOpId,
                    deviceId = deviceId,
                )
                return TransferOutcome.Failed(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    direction = TransferDirection.DOWNLOAD,
                    failureKind = TransferFailureKind.NO_FILES_TO_DOWNLOAD,
                    errorKind = DiagnosticErrorKind.PROTOCOL_FRAMING,
                    diagnosticOpId = diagnosticOpId,
                )
            }

            registry.updateState(deviceId, transferId) { state ->
                state.copy(
                    phase = TransferPhase.TRANSFERRING,
                    totalBytes = plan.totalBytes,
                    totalFiles = plan.totalFiles,
                    currentFileName = plan.files.firstOrNull()?.fileName
                        ?: plan.directories.firstOrNull().orEmpty(),
                )
            }

            resolveProfile(deviceId)?.let { awaitEnvironmentReady(it) }
            val localName = localDeviceNameProvider()
            val preferDirectFirst = plan.totalBytes > TransportRouter.LARGE_TRANSFER_DIRECT_FIRST_BYTES
            var firstResponseAccepted = false
            enteredActionExecutor = true
            val result = actionExecutor.execute(
                deviceId = deviceId,
                actionName = "download",
                localDeviceName = localName,
                canRestart = { !firstResponseAccepted },
            ) { currentProfile ->
                firstResponseAccepted = false
                downloader.download(
                    plan = plan,
                    deviceId = currentProfile.id,
                    connector = connectorFactory(currentProfile, localName, preferDirectFirst),
                    destinationFactory = destinationFactoryProvider(),
                    maxConcurrency = currentProfile.downloadThreads.coerceAtLeast(1),
                    onFirstResponseAccepted = { mode ->
                        firstResponseAccepted = true
                        registry.updateState(deviceId, transferId) { state ->
                            state.copy(connectionMode = mode)
                        }
                    },
                    onProgress = { snap ->
                        registry.updateState(deviceId, transferId) { state ->
                            state.copy(
                                phase = TransferPhase.TRANSFERRING,
                                transferredBytes = snap.transferredBytes,
                                totalBytes = snap.totalBytes,
                                completedFiles = snap.completedFiles,
                                totalFiles = snap.totalFiles,
                                currentFileName = snap.currentFileName,
                                bytesPerSecond = snap.bytesPerSecond,
                            )
                        }
                    },
                )
            }

            val mappedDownloadHistory = TransferHistoryMapper.fromDownloadResult(plan, result)
            historyRecorder.recordFileTransferAsync(
                direction = HistoryDirection.INCOMING,
                peerDeviceId = deviceId,
                peerDeviceName = deviceName,
                items = mappedDownloadHistory.items,
                totalBytes = result.totalBytes,
                totalFileCount = mappedDownloadHistory.totalFileCount,
                totalDirectoryCount = mappedDownloadHistory.totalDirectoryCount,
                diagnosticOpId = diagnosticOpId,
            )

            TransferOutcome.Success(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
                completed = CompletedTransfer.Downloaded(
                    result = result,
                    clipboard = downloadClipboard.publishIfStandalone(
                        plan, result, requestedAtMillis, diagnostics, diagnosticOpId, deviceId,
                    ),
                ),
                diagnosticOpId = diagnosticOpId,
            )
        } catch (_: CancellationException) {
            TransferOutcome.Cancelled(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
                diagnosticOpId = diagnosticOpId,
            )
        } catch (err: Throwable) {
            buildFailedOutcome(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
                diagnosticOpId = diagnosticOpId,
                err = err,
                logPreExecutorFailure = !enteredActionExecutor,
                prepareFailureEvent = "transfer.download.prepare_failed",
            )
        }
    }

    private fun buildFailedOutcome(
        deviceId: String,
        deviceName: String,
        direction: TransferDirection,
        diagnosticOpId: String,
        err: Throwable,
        logPreExecutorFailure: Boolean,
        prepareFailureEvent: String,
    ): TransferOutcome.Failed {
        val errorKind = UserErrorMessageMapper.classifyErrorKind(err)
        if (logPreExecutorFailure) {
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.TRANSFER,
                event = prepareFailureEvent,
                opId = diagnosticOpId,
                deviceId = deviceId,
                errorKind = errorKind,
                fields = buildMap {
                    put("errorType", err::class.java.simpleName)
                    put("errorMessage", err.message ?: "no message")
                    if (err is FolderScanException) {
                        put("scanReason", err.reason.name)
                        put("directoryIndex", err.directoryIndex.toString())
                        put("rowsRead", err.rowsRead.toString())
                        err.cause?.let { put("causeType", it::class.java.simpleName) }
                    }
                },
            )
        }
        val rejected = (err as? ProtocolException.RequestRejected)
            ?.takeUnless { it.errorKind == DiagnosticErrorKind.AUTH_UNAUTHORIZED }
        return TransferOutcome.Failed(
            deviceId = deviceId,
            deviceName = deviceName,
            direction = direction,
            failureKind = when {
                err is FolderScanException -> when (err.reason) {
                    FolderScanException.Reason.LOADING,
                    FolderScanException.Reason.PARTIAL_DOCUMENT,
                    -> TransferFailureKind.FOLDER_NOT_READY
                    FolderScanException.Reason.PERMISSION_DENIED -> TransferFailureKind.FOLDER_PERMISSION_DENIED
                    else -> TransferFailureKind.FOLDER_UNREADABLE
                }
                err is ProtocolException.UploadLength -> when (err.failure.reason) {
                    StreamLengthException.Reason.EARLY_EOF,
                    StreamLengthException.Reason.EXTRA_DATA,
                    -> TransferFailureKind.SOURCE_LENGTH_MISMATCH
                    StreamLengthException.Reason.EOF_TIMEOUT -> TransferFailureKind.SOURCE_EOF_TIMEOUT
                }
                rejected != null -> TransferFailureKind.SERVER_REJECTED
                else -> TransferFailureKind.PROTOCOL_OR_IO
            },
            errorKind = errorKind,
            diagnosticOpId = diagnosticOpId,
            detailMessage = err.message ?: err::class.java.simpleName,
            serverStatusCode = rejected?.statusCode,
        )
    }

    private fun dispatchCompletionEvent(event: TransferCompletionEvent) {
        onCompletionEvent(event)
        _completionEvents.tryEmit(event)
    }

    private fun notifyLifecycleChanged(transferId: TransferId, diagnosticOpId: String) {
        // A service failure must not prevent an accepted job from starting or delivering its result.
        runCatching(onTransferLifecycleChanged).onFailure { error ->
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.lifecycle_notification_failed",
                opId = diagnosticOpId,
                fields = mapOf("transferId" to transferId.value, "errorType" to error.javaClass.simpleName),
            )
        }
    }

    private enum class Rejection(
        val kind: TransferFailureKind,
        val event: String,
        val error: DiagnosticErrorKind = DiagnosticErrorKind.UNKNOWN,
    ) {
        BUSY(TransferFailureKind.DEVICE_BUSY_LOCAL, "transfer.rejected.device_busy"),
        MISSING(TransferFailureKind.DEVICE_NOT_FOUND, "transfer.rejected.device_not_found"),
        LOAD_FAILED(TransferFailureKind.DEVICE_LOAD_FAILED, "transfer.rejected.device_load_failed", DiagnosticErrorKind.IO_SOURCE),
    }
}
