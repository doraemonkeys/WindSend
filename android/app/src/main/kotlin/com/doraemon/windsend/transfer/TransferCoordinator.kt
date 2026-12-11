package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.io.ResolvedUploadBatch
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.client.TransportRouter
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.DownloadDestinationFactory
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import com.doraemon.windsend.protocol.transfer.FileDownloader
import com.doraemon.windsend.protocol.transfer.FileUploader
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.protocol.transfer.SessionConnector
import com.doraemon.windsend.protocol.transfer.UploadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

enum class TransferDirection {
    UPLOAD,
    DOWNLOAD,
}

enum class TransferPhase {
    PREPARING,
    TRANSFERRING,
}

data class ActiveTransferState(
    val transferId: String,
    val deviceId: String,
    val deviceName: String,
    val direction: TransferDirection,
    val phase: TransferPhase,
    val startKind: TransferStartKind = TransferStartKind.FILE_UPLOAD,
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val currentFileName: String = "",
    val bytesPerSecond: Long = 0L,
) {
    val progressFraction: Float?
        get() = when {
            phase == TransferPhase.PREPARING -> null
            totalBytes > 0L -> (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            totalFiles > 0 -> (completedFiles.toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> 1f
        }
}

sealed interface CompletedTransfer {
    data class Uploaded(val result: UploadResult) : CompletedTransfer

    data class Downloaded(
        val result: DownloadResult,
        val copiedSingleImageToClipboard: Boolean = false,
    ) : CompletedTransfer
}

enum class TransferFailureKind {
    DEVICE_NOT_FOUND,
    DEVICE_BUSY_LOCAL,
    NO_FILES_TO_UPLOAD,
    NO_FILES_TO_DOWNLOAD,
    SERVER_REJECTED,
    PROTOCOL_OR_IO,
}

sealed interface TransferOutcome {
    val deviceId: String
    val deviceName: String
    val direction: TransferDirection

    data class Success(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val completed: CompletedTransfer,
        val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Cancelled(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Failed(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val failureKind: TransferFailureKind = TransferFailureKind.PROTOCOL_OR_IO,
        val errorKind: DiagnosticErrorKind = DiagnosticErrorKind.UNKNOWN,
        val diagnosticOpId: String? = null,
        val detailMessage: String? = null,
        val serverStatusCode: Int? = null,
    ) : TransferOutcome
}

data class TransferCompletionEvent(
    val transferId: String,
    val outcome: TransferOutcome,
)

class TransferHandle(
    val transferId: String,
    private val cancelAction: () -> Unit,
    private val outcomeDeferred: Deferred<TransferOutcome>,
) {
    fun cancel() = cancelAction()

    suspend fun awaitOutcome(): TransferOutcome = outcomeDeferred.await()
}

fun interface TransferExecutionObserver {
    fun onActiveTransfersChanged(activeTransfers: Map<String, ActiveTransferState>)

    companion object {
        val NoOp: TransferExecutionObserver = TransferExecutionObserver {}
    }
}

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
    private val resolveProfile: (String) -> DeviceProfile?,
    private val onIpDiscovered: suspend (DeviceProfile, String) -> DeviceProfile,
    private val localDeviceNameProvider: () -> String,
    private val connectorFactory: (DeviceProfile, String, Boolean) -> SessionConnector,
    private val onSingleImageDownloaded: suspend (SavedDownloadItem) -> Boolean = { false },
    private val executionObserver: TransferExecutionObserver = TransferExecutionObserver.NoOp,
    private val diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
) {
    private val _activeTransfers = MutableStateFlow<Map<String, ActiveTransferState>>(emptyMap())
    val activeTransfers: StateFlow<Map<String, ActiveTransferState>> = _activeTransfers.asStateFlow()

    private val _completionEvents = MutableSharedFlow<TransferCompletionEvent>(extraBufferCapacity = 16)
    val completionEvents: SharedFlow<TransferCompletionEvent> = _completionEvents.asSharedFlow()

    private val lock = Any()
    private val activeJobsByDevice = ConcurrentHashMap<String, ActiveJobEntry>()

    fun startUpload(
        deviceId: String,
        resolveBatch: suspend () -> ResolvedUploadBatch,
        startKind: TransferStartKind = TransferStartKind.FILE_UPLOAD,
        emitGlobalCompletionEvent: Boolean = true,
        opId: String? = null,
    ): TransferHandle {
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.UPLOAD,
            startKind = startKind,
            initialTotalBytes = 0L,
            initialTotalFiles = 0,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
            opId = opId,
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
        items: List<RouteTransferInfo>,
        emitGlobalCompletionEvent: Boolean = true,
        opId: String? = null,
    ): TransferHandle {
        val plan = DownloadPlan.fromServerItems(items)
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.DOWNLOAD,
            startKind = TransferStartKind.DOWNLOAD,
            initialTotalBytes = plan.totalBytes,
            initialTotalFiles = plan.totalFiles,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
            opId = opId,
        ) { transferId, diagnosticOpId, profile ->
            executeDownload(
                transferId = transferId,
                diagnosticOpId = diagnosticOpId,
                deviceId = profile.id,
                deviceName = profile.name,
                plan = plan,
            )
        }
    }

    fun cancelDeviceTransfer(deviceId: String) {
        activeJobsByDevice[deviceId]?.job?.cancel(CancellationException("Transfer cancelled by user"))
    }

    fun cancelTransfer(transferId: String) {
        val entry = activeJobsByDevice.values.firstOrNull { it.transferId == transferId }
        entry?.job?.cancel(CancellationException("Transfer cancelled by user"))
    }

    fun cancelAllTransfers() {
        activeJobsByDevice.values.forEach { entry ->
            entry.job.cancel(CancellationException("Transfer cancelled by user"))
        }
    }

    private fun launchDeviceTransfer(
        deviceId: String,
        direction: TransferDirection,
        startKind: TransferStartKind,
        initialTotalBytes: Long,
        initialTotalFiles: Int,
        emitGlobalCompletionEvent: Boolean,
        opId: String?,
        runTransfer: suspend (transferId: String, diagnosticOpId: String, profile: DeviceProfile) -> TransferOutcome,
    ): TransferHandle {
        val initialProfile = resolveProfile(deviceId)
        val transferId = UUID.randomUUID().toString()
        val diagnosticOpId = opId?.takeIf { it.isNotBlank() } ?: diagnostics.nextOperationId()
        val outcomeDeferred = CompletableDeferred<TransferOutcome>()

        if (initialProfile == null) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.rejected.device_not_found",
                opId = diagnosticOpId,
                deviceId = deviceId,
                fields = mapOf("direction" to direction.name),
            )
            val missing = TransferOutcome.Failed(
                deviceId = deviceId,
                deviceName = deviceId,
                direction = direction,
                failureKind = TransferFailureKind.DEVICE_NOT_FOUND,
                errorKind = DiagnosticErrorKind.UNKNOWN,
                diagnosticOpId = diagnosticOpId,
            )
            outcomeDeferred.complete(missing)
            if (emitGlobalCompletionEvent) {
                _completionEvents.tryEmit(
                    TransferCompletionEvent(transferId = transferId, outcome = missing),
                )
            }
            return TransferHandle(transferId = transferId, cancelAction = {}, outcomeDeferred = outcomeDeferred)
        }

        val initialState = ActiveTransferState(
            transferId = transferId,
            deviceId = initialProfile.id,
            deviceName = initialProfile.name,
            direction = direction,
            phase = TransferPhase.PREPARING,
            startKind = startKind,
            totalBytes = initialTotalBytes,
            totalFiles = initialTotalFiles,
        )

        var launchedJob: Job? = null
        var snapshotAfterClaim: Map<String, ActiveTransferState>? = null
        val claimed = synchronized(lock) {
            if (activeJobsByDevice.containsKey(deviceId)) {
                false
            } else {
                val created = scope.launch(
                    context = DiagnosticOperationContext(diagnosticOpId),
                    start = CoroutineStart.LAZY,
                ) {
                    val outcome = try {
                        runTransfer(transferId, diagnosticOpId, initialProfile)
                    } catch (_: CancellationException) {
                        TransferOutcome.Cancelled(
                            deviceId = initialProfile.id,
                            deviceName = initialProfile.name,
                            direction = direction,
                            diagnosticOpId = diagnosticOpId,
                        )
                    }
                    val snapshotAfterFinish = synchronized(lock) {
                        if (activeJobsByDevice[deviceId]?.transferId == transferId) {
                            activeJobsByDevice.remove(deviceId)
                        }
                        var updated: Map<String, ActiveTransferState> = emptyMap()
                        _activeTransfers.update { current ->
                            updated = if (current[deviceId]?.transferId == transferId) current - deviceId else current
                            updated
                        }
                        updated
                    }
                    runCatching { executionObserver.onActiveTransfersChanged(snapshotAfterFinish) }
                    outcomeDeferred.complete(outcome)
                    if (emitGlobalCompletionEvent) {
                        _completionEvents.tryEmit(
                            TransferCompletionEvent(transferId = transferId, outcome = outcome),
                        )
                    }
                }
                activeJobsByDevice[deviceId] = ActiveJobEntry(transferId = transferId, job = created)
                _activeTransfers.update { current ->
                    val next = current + (deviceId to initialState)
                    snapshotAfterClaim = next
                    next
                }
                launchedJob = created
                true
            }
        }
        if (!claimed) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer.rejected.device_busy",
                opId = diagnosticOpId,
                deviceId = initialProfile.id,
                fields = mapOf("direction" to direction.name),
            )
            val busy = TransferOutcome.Failed(
                deviceId = initialProfile.id,
                deviceName = initialProfile.name,
                direction = direction,
                failureKind = TransferFailureKind.DEVICE_BUSY_LOCAL,
                errorKind = DiagnosticErrorKind.UNKNOWN,
                diagnosticOpId = diagnosticOpId,
            )
            outcomeDeferred.complete(busy)
            if (emitGlobalCompletionEvent) {
                _completionEvents.tryEmit(
                    TransferCompletionEvent(transferId = transferId, outcome = busy),
                )
            }
            return TransferHandle(transferId = transferId, cancelAction = {}, outcomeDeferred = outcomeDeferred)
        }
        snapshotAfterClaim?.let { snapshot ->
            runCatching { executionObserver.onActiveTransfersChanged(snapshot) }
        }
        launchedJob!!.start()

        return TransferHandle(
            transferId = transferId,
            cancelAction = { cancelTransfer(transferId) },
            outcomeDeferred = outcomeDeferred,
        )
    }

    private suspend fun executeUpload(
        transferId: String,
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

                updateTransferState(deviceId, transferId) { state ->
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
                runCatching { executionObserver.onActiveTransfersChanged(_activeTransfers.value) }

                val localName = localDeviceNameProvider()
                val preferDirectFirst = batch.plan.totalBytes > TransportRouter.LARGE_TRANSFER_DIRECT_FIRST_BYTES
                var opAccepted = false
                enteredActionExecutor = true
                val result = actionExecutor.execute(
                    deviceId = deviceId,
                    actionName = "pasteFile",
                    localDeviceName = localName,
                    resolveProfile = { resolveProfile(deviceId) },
                    onIpDiscovered = onIpDiscovered,
                    // Skip LAN rediscovery if the peer already accepted uploadInfo on this IP;
                    // mid-stream socket drops mean the link broke, not that the host changed IP.
                    shouldRediscover = { err -> !opAccepted && err.errorKind.triggersLanRediscovery },
                ) { currentProfile ->
                    opAccepted = false
                    uploader.upload(
                        plan = batch.plan,
                        deviceId = currentProfile.id,
                        connector = connectorFactory(currentProfile, localName, preferDirectFirst),
                        maxConcurrency = currentProfile.uploadThreads.coerceAtLeast(1),
                        onOperationAccepted = { opAccepted = true },
                        onProgress = { snap ->
                            updateTransferState(deviceId, transferId) { state ->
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
        transferId: String,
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

            updateTransferState(deviceId, transferId) { state ->
                state.copy(
                    phase = TransferPhase.TRANSFERRING,
                    totalBytes = plan.totalBytes,
                    totalFiles = plan.totalFiles,
                    currentFileName = plan.files.firstOrNull()?.fileName
                        ?: plan.directories.firstOrNull().orEmpty(),
                )
            }

            val localName = localDeviceNameProvider()
            val preferDirectFirst = plan.totalBytes > TransportRouter.LARGE_TRANSFER_DIRECT_FIRST_BYTES
            var firstResponseAccepted = false
            enteredActionExecutor = true
            val result = actionExecutor.execute(
                deviceId = deviceId,
                actionName = "download",
                localDeviceName = localName,
                resolveProfile = { resolveProfile(deviceId) },
                onIpDiscovered = onIpDiscovered,
                shouldRediscover = { err -> !firstResponseAccepted && err.errorKind.triggersLanRediscovery },
            ) { currentProfile ->
                firstResponseAccepted = false
                downloader.download(
                    plan = plan,
                    deviceId = currentProfile.id,
                    connector = connectorFactory(currentProfile, localName, preferDirectFirst),
                    destinationFactory = destinationFactoryProvider(),
                    maxConcurrency = currentProfile.downloadThreads.coerceAtLeast(1),
                    onFirstResponseAccepted = { firstResponseAccepted = true },
                    onProgress = { snap ->
                        updateTransferState(deviceId, transferId) { state ->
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

            val copiedImageToClipboard = if (
                result.fileCount == 1 &&
                result.savedItems.size == 1 &&
                result.savedItems.first().bucket == DownloadTargetBucket.IMAGES
            ) {
                runCatching { onSingleImageDownloaded(result.savedItems.first()) }.getOrDefault(false)
            } else {
                false
            }

            TransferOutcome.Success(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
                completed = CompletedTransfer.Downloaded(
                    result = result,
                    copiedSingleImageToClipboard = copiedImageToClipboard,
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
                fields = mapOf(
                    "errorType" to err::class.java.simpleName,
                    "errorMessage" to (err.message ?: "no message"),
                ),
            )
        }
        val rejected = (err as? ProtocolException.RequestRejected)
            ?.takeUnless { it.errorKind == DiagnosticErrorKind.AUTH_UNAUTHORIZED }
        return TransferOutcome.Failed(
            deviceId = deviceId,
            deviceName = deviceName,
            direction = direction,
            failureKind = if (rejected != null) {
                TransferFailureKind.SERVER_REJECTED
            } else {
                TransferFailureKind.PROTOCOL_OR_IO
            },
            errorKind = errorKind,
            diagnosticOpId = diagnosticOpId,
            detailMessage = err.message ?: err::class.java.simpleName,
            serverStatusCode = rejected?.statusCode,
        )
    }

    private fun updateTransferState(
        deviceId: String,
        transferId: String,
        transform: (ActiveTransferState) -> ActiveTransferState,
    ) {
        _activeTransfers.update { current ->
            val existing = current[deviceId] ?: return@update current
            if (existing.transferId != transferId) return@update current
            current + (deviceId to transform(existing))
        }
    }

    private data class ActiveJobEntry(
        val transferId: String,
        val job: Job,
    )
}
