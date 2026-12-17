package com.doraemon.windsend.ui.history

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import androidx.annotation.StringRes
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.feedback.copyMessage
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.history.TransferHistoryRepository
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.SavedDownloadItem
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.toActionFeedback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates user-triggered history item operations (open, share, copy, resend, and fullscreen
 * image actions) while routing feedback to either the main feedback bar or the active modal window.
 */
internal class HistoryActionCoordinator(
    private val context: Context,
    private val resources: Resources,
    private val scope: CoroutineScope,
    private val repository: TransferHistoryRepository,
    private val settings: AppUiSettings,
    private val nextDiagnosticOpId: () -> String,
    private val onRecordActionFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    private val onCopyDownload: suspend (String, SavedDownloadItem) -> DownloadClipboardResult?,
    private val onCopyText: (String) -> Boolean,
    private val onCopyImage: suspend (uri: Uri, fileName: String, mimeType: String) -> Boolean,
    private val onSendTextToDevice: suspend (deviceId: String, text: String) -> Unit,
    private val onUploadFilesToDevice: (deviceId: String, uris: List<Uri>, uriAccess: HistoryUriAccess) -> Unit,
    private val onPostFeedback: (ActionFeedback) -> Unit,
    private val onIncomingCopied: (String) -> Unit,
    private val onOpenImagePreview: (HistoryFileItem, String?) -> Unit,
    private val onOpenEntryDetail: (TransferHistoryEntry) -> Unit,
) {
    // A swap can record both directions under the same operation.
    private val TransferHistoryEntry.incomingOpId: String?
        get() = diagnosticOpId.takeIf { direction == HistoryDirection.INCOMING }

    fun deleteEntry(entry: TransferHistoryEntry) {
        runDeletion(R.string.history_delete_failed, { repository.deleteEntry(entry.id) }) { deleted ->
            if (!deleted) {
                onPostFeedback(ActionFeedback(0L, resources.getString(R.string.history_result_missing), isError = true))
            }
        }
    }

    fun clearHistory(includePinned: Boolean) {
        runDeletion(R.string.history_clear_failed, { repository.clearHistory(includePinned) }) { count ->
            onPostFeedback(ActionFeedback(0L, resources.getQuantityString(R.plurals.history_clear_result, count, count)))
        }
    }

    private fun <T> runDeletion(@StringRes failureMessage: Int, delete: suspend () -> T, onSuccess: (T) -> Unit) {
        val opId = nextDiagnosticOpId()
        scope.launch(DiagnosticOperationContext(opId)) {
            val result = try {
                delete()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onPostFeedback(
                    ActionFeedback(0L, resources.getString(failureMessage), isError = true, diagnosticOpId = opId),
                )
                return@launch
            }
            onSuccess(result)
        }
    }

    fun openFileItem(
        item: HistoryFileItem,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        if (item.isDirectory) return
        if (item.isImage) {
            onOpenImagePreview(item, null)
            return
        }
        openExternalFile(item, reportFeedback)
    }

    fun openExternalFile(
        item: HistoryFileItem,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        scope.launch {
            val resolved = resolveReadableUri(item, reportFeedback) ?: return@launch
            if (!FileActionLauncher.openFile(context, resolved.uri, resolved.mimeType)) {
                reportFeedback(resources.getString(R.string.feedback_open_failed), true)
            }
        }
    }

    suspend fun copyDownload(
        target: HistoryDownloadCopy,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        val opId = target.incomingOpId ?: nextDiagnosticOpId()
        val result = onCopyDownload(opId, target.item) ?: return
        if (result.copied) target.incomingOpId?.let(onIncomingCopied)
        reportFeedback(result.copyMessage(resources, target.item), !result.copied)
    }

    fun copyPreviewImage(
        preview: HistoryInteraction.Preview,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        val item = preview.file
        scope.launch {
            val resolved = resolveReadableUri(item, reportFeedback) ?: return@launch
            val copied = withContext(Dispatchers.IO) {
                onCopyImage(resolved.uri, item.name, resolved.mimeType)
            }
            if (copied) preview.incomingOpId?.let(onIncomingCopied)
            reportFeedback(
                resources.getString(
                    if (copied) R.string.history_copied_image else R.string.history_copy_image_failed,
                ),
                !copied,
            )
        }
    }

    fun sharePreviewImage(
        item: HistoryFileItem,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        scope.launch {
            val resolved = resolveReadableUri(item, reportFeedback) ?: return@launch
            val chooserTitle = resources.getString(R.string.feedback_share_chooser)
            if (!FileActionLauncher.shareFiles(context, listOf(resolved.uri), resolved.mimeType, chooserTitle)) {
                reportFeedback(resources.getString(R.string.feedback_share_failed), true)
            }
        }
    }

    fun openSavedFolder(
        entry: TransferHistoryEntry,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        if (!HistoryActionPolicy.supportsOpenSavedFolder(entry)) return
        val isImages = entry.filesPayload.imagesOnly
        val customTree = if (isImages) settings.imageSaveTreeUri else settings.fileSaveTreeUri
        if (!FileActionLauncher.openSavedDirectory(context, customTree, isImages)) {
            reportFeedback(resources.getString(R.string.feedback_open_failed), true)
        }
    }

    private suspend fun loadTextForAction(
        entry: TransferHistoryEntry,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ): HistoryTextContent.Complete? {
        val message = when (val content = repository.loadTextContent(entry)) {
            is HistoryTextContent.Complete -> return content
            is HistoryTextContent.Partial -> R.string.history_text_partial_action
            HistoryTextContent.Unavailable -> R.string.history_text_unavailable
        }
        reportFeedback(resources.getString(message), true)
        return null
    }

    fun copyText(
        entry: TransferHistoryEntry,
        content: HistoryTextContent.Readable,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        val copied = onCopyText(content.text)
        if (copied && content is HistoryTextContent.Complete) entry.incomingOpId?.let(onIncomingCopied)
        val message = if (copied) R.string.history_copied_text else R.string.history_copy_text_failed
        reportFeedback(resources.getString(message), !copied)
    }

    fun performPrimaryAction(
        entry: TransferHistoryEntry,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        when (entry.contentType) {
            HistoryContentType.TEXT -> scope.launch {
                val content = loadTextForAction(entry, reportFeedback) ?: return@launch
                copyText(entry, content, reportFeedback)
            }

            HistoryContentType.IMAGE -> {
                val imageItem = entry.filesPayload.firstItem
                if (imageItem != null && imageItem.hasUsableUri) {
                    onOpenImagePreview(imageItem, entry.incomingOpId)
                } else {
                    reportFeedback(resources.getString(R.string.history_file_unavailable), true)
                }
            }

            HistoryContentType.FILE -> {
                val fileItem = entry.filesPayload.firstItem
                if (fileItem != null) {
                    openFileItem(fileItem, reportFeedback)
                } else {
                    reportFeedback(resources.getString(R.string.history_file_unavailable), true)
                }
            }

            HistoryContentType.BATCH -> {
                if (HistoryActionPolicy.supportsOpenSavedFolder(entry)) {
                    openSavedFolder(entry, reportFeedback)
                } else {
                    onOpenEntryDetail(entry)
                }
            }
        }
    }

    fun shareEntry(
        entry: TransferHistoryEntry,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        val chooserTitle = resources.getString(R.string.feedback_share_chooser)
        if (entry.contentType == HistoryContentType.TEXT) {
            scope.launch {
                val content = loadTextForAction(entry, reportFeedback) ?: return@launch
                if (!FileActionLauncher.shareText(context, content.text, chooserTitle)) {
                    reportFeedback(resources.getString(R.string.feedback_share_failed), true)
                }
            }
            return
        }
        scope.launch {
            val accessible = entry.filesPayload.items.filter { item ->
                !item.isDirectory && HistoryThumbnailLoader.isUriReadable(context, item.locationUri)
            }
            if (accessible.isEmpty()) {
                reportFeedback(resources.getString(R.string.history_share_no_files), true)
                return@launch
            }
            val uris = accessible.mapNotNull { it.locationUri?.toUri() }
            val mime = when {
                accessible.size == 1 -> accessible.first().mimeType
                    ?: FileActionLauncher.mimeTypeForFileName(accessible.first().name)
                accessible.all { it.isImage } -> "image/*"
                else -> "*/*"
            }
            if (!FileActionLauncher.shareFiles(context, uris, mime, chooserTitle)) {
                reportFeedback(resources.getString(R.string.feedback_share_failed), true)
            }
        }
    }

    fun resendToDevice(
        entry: TransferHistoryEntry,
        targetDevice: DeviceProfile,
        postScreenFeedback: (message: String, isError: Boolean) -> Unit,
    ) {
        if (entry.contentType == HistoryContentType.TEXT) {
            val opId = nextDiagnosticOpId()
            scope.launch(DiagnosticOperationContext(opId)) {
                val content = loadTextForAction(entry, postScreenFeedback) ?: return@launch
                try {
                    onSendTextToDevice(targetDevice.id, content.text)
                    postScreenFeedback(resources.getString(R.string.history_resend_sent, targetDevice.name), false)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Throwable) {
                    if (err !is ProtocolException) {
                        onRecordActionFailure(targetDevice.id, opId, err)
                    }
                    onPostFeedback(OperationFailure.from(err).toActionFeedback(resources, opId))
                }
            }
            return
        }
        scope.launch {
            val accessible = entry.filesPayload.items.filter { item ->
                !item.isDirectory && HistoryThumbnailLoader.isUriReadable(context, item.locationUri)
            }
            if (accessible.isEmpty()) {
                postScreenFeedback(resources.getString(R.string.history_resend_files_unavailable), true)
                return@launch
            }
            val uris = accessible.mapNotNull { it.locationUri?.toUri() }
            val access = if (accessible.all { it.uriAccess == HistoryUriAccess.PERSISTENT }) {
                HistoryUriAccess.PERSISTENT
            } else {
                HistoryUriAccess.TEMPORARY
            }
            // Post start hint before starting upload so a synchronous DEVICE_BUSY_LOCAL rejection
            // supersedes the start toast instead of being overwritten by it.
            postScreenFeedback(resources.getString(R.string.history_resend_upload_started, targetDevice.name), false)
            onUploadFilesToDevice(targetDevice.id, uris, access)
        }
    }

    private suspend fun resolveReadableUri(
        item: HistoryFileItem,
        reportFeedback: (message: String, isError: Boolean) -> Unit,
    ): ResolvedFileUri? {
        val uriString = item.locationUri
        if (!HistoryThumbnailLoader.isUriReadable(context, uriString) || uriString == null) {
            reportFeedback(resources.getString(R.string.history_file_unavailable), true)
            return null
        }
        val mime = item.mimeType ?: FileActionLauncher.mimeTypeForFileName(item.name)
        return ResolvedFileUri(uri = uriString.toUri(), mimeType = mime)
    }

    private data class ResolvedFileUri(
        val uri: Uri,
        val mimeType: String,
    )
}
