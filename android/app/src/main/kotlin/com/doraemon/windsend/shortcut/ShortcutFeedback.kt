package com.doraemon.windsend.shortcut

import android.content.res.Resources
import androidx.core.net.toUri
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardStatus
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.ui.home.ActionFeedback
import com.doraemon.windsend.ui.home.FeedbackOpenTarget
import com.doraemon.windsend.ui.home.FeedbackShareTarget
import com.doraemon.windsend.ui.home.HomeFeedbackMapper
import kotlinx.coroutines.CancellationException

internal enum class ShortcutPresentation { SYSTEM_CLIPBOARD, TOAST, FILE_ACTIONS, INTERACTIVE }

internal fun ClipboardOutcome.presentation(hasFileActions: Boolean, systemConfirmsCopy: Boolean): ShortcutPresentation =
    when {
        status == ClipboardStatus.FAILURE || status == ClipboardStatus.NOTICE -> ShortcutPresentation.INTERACTIVE
        hasFileActions -> ShortcutPresentation.FILE_ACTIONS
        systemConfirmsCopy && this is ClipboardOutcome.Received && receipt is ClipboardReceipt.Received &&
            receipt.clip is RemoteClip.Text && !receipt.needsCopy -> ShortcutPresentation.SYSTEM_CLIPBOARD
        else -> ShortcutPresentation.TOAST
    }

internal fun ClipboardOutcome.fileActions(resources: Resources, settings: AppUiSettings): ActionFeedback? {
    if (this is ClipboardOutcome.Files && outcome.completed is CompletedTransfer.Downloaded) {
        return HomeFeedbackMapper.fromTransferOutcome(
            resources, outcome, settings.fileSaveTreeUri, settings.imageSaveTreeUri,
        ).takeIf { it.hasVisibleActions(false) }
    }
    val received = (this as? ClipboardOutcome.Received)?.receipt as? ClipboardReceipt.Received
    val image = received?.clip as? RemoteClip.File ?: return null
    val uri = image.uri.toUri()
    return ActionFeedback(
        id = 0L,
        message = message(resources),
        openTarget = FeedbackOpenTarget.SingleFile(uri, image.mimeType),
        shareTarget = FeedbackShareTarget.Files(listOf(uri), image.mimeType),
    )
}

internal val ClipboardOutcome.canCopy: Boolean
    get() = when (this) {
        is ClipboardOutcome.Received -> receipt is ClipboardReceipt.Received && receipt.needsCopy
        is ClipboardOutcome.Files -> {
            val download = outcome.completed as? CompletedTransfer.Downloaded
            download != null && download.result.savedItems.size == 1 && when (download.clipboard) {
                DownloadClipboardResult.FAILED, DownloadClipboardResult.NEWER_CLIP,
                DownloadClipboardResult.UNVERIFIED_CLIP -> true
                else -> false
            }
        }
        else -> false
    }

// A new tap authorizes only a local write. Never issue another network request for a saved result.
internal suspend fun ClipboardOutcome.copySaved(
    clipboard: RemoteClipboard,
    downloads: DownloadClipboard,
    atMillis: Long,
    diagnostics: DiagnosticRecorder,
    sessionId: String,
): ClipboardOutcome {
    if (!canCopy) return this
    suspend fun <T> publish(failed: T, write: suspend () -> T): T = try {
        write()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.CLIPBOARD,
            event = "shortcut.copy_saved.failed",
            sessionId = sessionId,
            fields = mapOf("errorType" to error.javaClass.simpleName),
        )
        failed
    }

    return when (this) {
        is ClipboardOutcome.Received -> {
            val received = receipt as? ClipboardReceipt.Received ?: return this
            val write = publish(ClipboardWriteResult.FAILED) { clipboard.publish(received.clip, atMillis) }
            copy(receipt = received.copy(write = write))
        }
        is ClipboardOutcome.Files -> {
            val download = outcome.completed as? CompletedTransfer.Downloaded ?: return this
            val write = publish(DownloadClipboardResult.FAILED) {
                downloads.publish(download.result.savedItems.single(), atMillis)
            }
            copy(outcome = outcome.copy(completed = download.copy(clipboard = write)))
        }
        else -> this
    }
}
