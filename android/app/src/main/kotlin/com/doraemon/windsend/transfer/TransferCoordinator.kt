package com.doraemon.windsend.transfer

import com.doraemon.windsend.io.ResolvedUploadBatch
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

sealed interface TransferOutcome {
    val deviceId: String
    val deviceName: String
    val direction: TransferDirection

    data class Success(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val completed: CompletedTransfer,
    ) : TransferOutcome

    data class Cancelled(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
    ) : TransferOutcome

    data class Failed(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val errorMessage: String,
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
    ): TransferHandle {
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.UPLOAD,
            startKind = startKind,
            initialTotalBytes = 0L,
            initialTotalFiles = 0,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
        ) { transferId, profile ->
            executeUpload(
                transferId = transferId,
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
    ): TransferHandle {
        val plan = DownloadPlan.fromServerItems(items)
        return launchDeviceTransfer(
            deviceId = deviceId,
            direction = TransferDirection.DOWNLOAD,
            startKind = TransferStartKind.DOWNLOAD,
            initialTotalBytes = plan.totalBytes,
            initialTotalFiles = plan.totalFiles,
            emitGlobalCompletionEvent = emitGlobalCompletionEvent,
        ) { transferId, profile ->
            executeDownload(
                transferId = transferId,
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
        runTransfer: suspend (transferId: String, profile: DeviceProfile) -> TransferOutcome,
    ): TransferHandle {
        val initialProfile = resolveProfile(deviceId)
        val transferId = UUID.randomUUID().toString()
        val outcomeDeferred = CompletableDeferred<TransferOutcome>()

        if (initialProfile == null) {
            val missing = TransferOutcome.Failed(
                deviceId = deviceId,
                deviceName = deviceId,
                direction = direction,
                errorMessage = "Device no longer exists",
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
                val created = scope.launch(start = CoroutineStart.LAZY) {
                    val outcome = runTransfer(transferId, initialProfile)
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
            val busy = TransferOutcome.Failed(
                deviceId = initialProfile.id,
                deviceName = initialProfile.name,
                direction = direction,
                errorMessage = "Another transfer is already running for ${initialProfile.name}",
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
        deviceId: String,
        deviceName: String,
        resolveBatch: suspend () -> ResolvedUploadBatch,
    ): TransferOutcome {
        return try {
            resolveBatch().use { batch ->
                if (batch.plan.isEmpty) {
                    return TransferOutcome.Failed(
                        deviceId = deviceId,
                        deviceName = deviceName,
                        direction = TransferDirection.UPLOAD,
                        errorMessage = "No files or folders available to upload",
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
                )
            }
        } catch (_: CancellationException) {
            TransferOutcome.Cancelled(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.UPLOAD,
            )
        } catch (err: Throwable) {
            TransferOutcome.Failed(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.UPLOAD,
                errorMessage = err.message ?: err::class.java.simpleName,
            )
        }
    }

    private suspend fun executeDownload(
        transferId: String,
        deviceId: String,
        deviceName: String,
        plan: DownloadPlan,
    ): TransferOutcome {
        return try {
            if (plan.isEmpty) {
                return TransferOutcome.Failed(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    direction = TransferDirection.DOWNLOAD,
                    errorMessage = "Desktop returned no downloadable files",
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
            )
        } catch (_: CancellationException) {
            TransferOutcome.Cancelled(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
            )
        } catch (err: Throwable) {
            TransferOutcome.Failed(
                deviceId = deviceId,
                deviceName = deviceName,
                direction = TransferDirection.DOWNLOAD,
                errorMessage = err.message ?: err::class.java.simpleName,
            )
        }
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
