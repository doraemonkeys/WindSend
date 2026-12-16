package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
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
        val clipboard: DownloadClipboardResult,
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

    data class Success(
        override val deviceId: String,
        override val deviceName: String,
        override val direction: TransferDirection,
        val completed: CompletedTransfer,
        val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Cancelled(
        override val deviceId: String,
        override val deviceName: String?,
        override val direction: TransferDirection,
        val diagnosticOpId: String? = null,
    ) : TransferOutcome

    data class Failed(
        override val deviceId: String,
        override val deviceName: String?,
        override val direction: TransferDirection,
        val failureKind: TransferFailureKind = TransferFailureKind.PROTOCOL_OR_IO,
        val errorKind: DiagnosticErrorKind = DiagnosticErrorKind.UNKNOWN,
        val diagnosticOpId: String? = null,
        val detailMessage: String? = null,
        val serverStatusCode: Int? = null,
    ) : TransferOutcome
}

data class TransferCompletionEvent(
    val transferId: TransferId,
    val outcome: TransferOutcome,
)

enum class CompletionDestination { APPLICATION, CALLER }

class TransferHandle internal constructor(
    val transferId: TransferId,
    private val cancelAction: () -> Unit,
    private val outcomeDeferred: Deferred<TransferOutcome>,
    onRelease: (() -> Unit)? = null,
) {
    fun cancel() = cancelAction()

    private val release = AtomicReference(onRelease)

    suspend fun awaitOutcome(): TransferOutcome = outcomeDeferred.await()

    // Observing a result never consumes its delivery right. A window claims that right
    // only when it can present the result, after its cancellable await has resumed.
    fun claimCompletion(): Boolean = release.getAndSet(null) != null

    fun releaseToApplication() {
        release.getAndSet(null)?.invoke()
    }
}
