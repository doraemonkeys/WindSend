package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.history.IncomingRecord
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadResult
import com.doraemon.windsend.protocol.transfer.UploadResult
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Deferred

@JvmInline
value class TransferId(val value: String)

@JvmInline
value class ForegroundSessionId(val value: String)

enum class TransferDirection {
    UPLOAD,
    DOWNLOAD,
}

enum class TransferPhase {
    PREPARING,
    TRANSFERRING,
}

data class ActiveTransferState(
    val transferId: TransferId,
    val deviceId: String,
    val deviceName: String?,
    val direction: TransferDirection,
    val phase: TransferPhase,
    val startKind: TransferStartKind = TransferStartKind.FILE_UPLOAD,
    val transferredBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val completedFiles: Int = 0,
    val totalFiles: Int = 0,
    val currentFileName: String = "",
    val bytesPerSecond: Long = 0L,
    val connectionMode: ConnectionMode? = null,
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
        val clipboard: DownloadPublication,
        val history: IncomingRecord? = null,
    ) : CompletedTransfer
}

enum class TransferFailureKind {
    DEVICE_NOT_FOUND,
    DEVICE_LOAD_FAILED,
    DEVICE_BUSY_LOCAL,
    NO_FILES_TO_UPLOAD,
    NO_FILES_TO_DOWNLOAD,
    FOLDER_NOT_READY,
    FOLDER_UNREADABLE,
    FOLDER_PERMISSION_DENIED,
    SOURCE_LENGTH_MISMATCH,
    SOURCE_EOF_TIMEOUT,
    SERVER_REJECTED,
    PROTOCOL_OR_IO,
}

sealed interface TransferOutcome {
    val deviceId: String
    val deviceName: String?
    val direction: TransferDirection
    val diagnosticOpId: String?

    data class Success(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val completed: CompletedTransfer,
        override val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Cancelled(
        override val deviceId: String,
        override val deviceName: String?,
        override val direction: TransferDirection,
        override val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Failed(
        override val deviceId: String,
        override val deviceName: String?,
        override val direction: TransferDirection,
        val failureKind: TransferFailureKind = TransferFailureKind.PROTOCOL_OR_IO,
        val errorKind: DiagnosticErrorKind = DiagnosticErrorKind.UNKNOWN,
        override val diagnosticOpId: String? = null,
        val detailMessage: String? = null,
        val serverStatusCode: Int? = null,
    ) : TransferOutcome
}

data class TransferCompletionEvent(
    val transferId: TransferId,
    val outcome: TransferOutcome,
) {
    // Routing, notifications and recovery must remain searchable together even without a parent trace.
    val opId: String get() = outcome.diagnosticOpId?.takeIf(String::isNotBlank) ?: transferId.value
}

class TransferHandle internal constructor(
    val transferId: TransferId,
    private val cancelAction: () -> Unit,
    private val outcomeDeferred: Deferred<TransferOutcome>,
) {
    fun cancel() = cancelAction()
    suspend fun awaitOutcome(): TransferOutcome = outcomeDeferred.await()
}

/** The right to decide where the result appears is independent of observing progress or cancelling. */
internal class OwnedTransfer(
    val handle: TransferHandle,
    onRelease: () -> Unit,
) {
    private val release = AtomicReference<(() -> Unit)?>(onRelease)

    // Awaiting alone must not consume the result if the window leaves before the continuation resumes.
    fun claimCompletion(): Boolean = release.getAndSet(null) != null

    fun releaseToApplication(): TransferHandle {
        release.getAndSet(null)?.invoke()
        return handle
    }
}
