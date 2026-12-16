package com.doraemon.windsend.shortcut

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.RemoteClipboard
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.runtime.ClipboardStatus
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.DownloadClipboard
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.CancellationException

internal enum class ShortcutPresentation { SYSTEM_CLIPBOARD, TOAST, FILE_ACTIONS, INTERACTIVE }

internal class ShortcutFeedback(
    result: ClipboardOutcome,
    directories: SaveDirectoryConfig,
    systemConfirmsCopy: Boolean,
) {
    val fileActions: FileActions? = when (result) {
        is ClipboardOutcome.Files -> (result.outcome.completed as? CompletedTransfer.Downloaded)?.let {
            FileActions.forDownload(it.result, directories)
        }
        is ClipboardOutcome.Received -> {
            val clip = (result.receipt as? ClipboardReceipt.Received)?.clip
            (clip as? RemoteClip.File)?.let(FileActions::forImage)
        }
        else -> null
    }

    // A saved file can still require a local copy decision. Never time out that choice.
    val presentation = when {
        result.status == ClipboardStatus.FAILURE || result.status == ClipboardStatus.NOTICE -> ShortcutPresentation.INTERACTIVE
        fileActions != null -> ShortcutPresentation.FILE_ACTIONS
        systemConfirmsCopy && result is ClipboardOutcome.Received && result.receipt is ClipboardReceipt.Received &&
            result.receipt.clip is RemoteClip.Text && !result.receipt.needsCopy -> ShortcutPresentation.SYSTEM_CLIPBOARD
        else -> ShortcutPresentation.TOAST
    }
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
