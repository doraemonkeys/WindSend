package com.doraemon.windsend.shortcut

import android.content.res.Resources
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.feedback.copyMessage
import com.doraemon.windsend.feedback.summaryWithoutPreview
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferFailureKind
import com.doraemon.windsend.transfer.summary

internal enum class ShortcutPresentation { BRIEF, EMPTY_NOTICE, FILE_ACTIONS, INTERACTIVE }
internal enum class ShortcutStatus { SUCCESS, FAILURE, BUSY, NOTICE, EMPTY }

internal class ShortcutFeedback(
    private val result: ClipboardOutcome,
    directories: SaveDirectoryConfig,
) {
    val status = when (result) {
        ClipboardOutcome.Pushed -> ShortcutStatus.SUCCESS
        ClipboardOutcome.EmptyLocal -> ShortcutStatus.EMPTY
        is ClipboardOutcome.Error -> ShortcutStatus.FAILURE
        is ClipboardOutcome.TransferFailed -> when (result.outcome.failureKind) {
            TransferFailureKind.DEVICE_BUSY_LOCAL -> ShortcutStatus.BUSY
            else -> ShortcutStatus.FAILURE
        }
        is ClipboardOutcome.Reply -> when (val receipt = result.receipt) {
            ClipboardReceipt.Empty -> ShortcutStatus.EMPTY
            is ClipboardReceipt.Echo -> ShortcutStatus.NOTICE
            is ClipboardReceipt.Delivery -> if (receipt.copied) ShortcutStatus.SUCCESS else ShortcutStatus.NOTICE
        }
        is ClipboardOutcome.SavedCopy -> if (result.outcome.copied) ShortcutStatus.SUCCESS else ShortcutStatus.NOTICE
        is ClipboardOutcome.Files -> {
            val download = result.outcome.completed as? CompletedTransfer.Downloaded
            if (download != null && (download.result.onlySkippedEmptyDirs || download.clipboard.copySkippedOrFailed)) {
                ShortcutStatus.NOTICE
            } else ShortcutStatus.SUCCESS
        }
    }

    val fileActions: FileActions? = when (result) {
        is ClipboardOutcome.SavedCopy -> FileActions.forSavedItem(result.source.item)
        is ClipboardOutcome.Files -> (result.outcome.completed as? CompletedTransfer.Downloaded)?.let {
            FileActions.forDownload(it.result, directories)
        }
        is ClipboardOutcome.Reply -> {
            val clip = (result.receipt as? ClipboardReceipt.Received)?.clip
            (clip as? RemoteClip.File)?.let(FileActions::forImage)
        }
        else -> null
    }

    // Always render the overlay card so every OEM/ROM shows a clear completion mark;
    // saved files needing a local copy decision stay open until the user acts.
    val presentation = when (status) {
        ShortcutStatus.BUSY, ShortcutStatus.FAILURE, ShortcutStatus.NOTICE -> ShortcutPresentation.INTERACTIVE
        ShortcutStatus.EMPTY -> ShortcutPresentation.EMPTY_NOTICE
        ShortcutStatus.SUCCESS -> if (fileActions != null) ShortcutPresentation.FILE_ACTIONS else ShortcutPresentation.BRIEF
    }

    fun message(resources: Resources): String = when (result) {
        is ClipboardOutcome.Immediate -> result.summaryWithoutPreview(resources)
        is ClipboardOutcome.TransferFailed -> UserErrorMessageMapper.formatTransferFailure(resources, result.outcome)
        is ClipboardOutcome.Files -> result.outcome.summary(resources)
        is ClipboardOutcome.SavedCopy -> result.copyMessage(resources)
    }
}
