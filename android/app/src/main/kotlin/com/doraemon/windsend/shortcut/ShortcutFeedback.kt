package com.doraemon.windsend.shortcut

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.feedback.summaryWithoutPreview
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.summary

internal enum class ShortcutPresentation { SYSTEM_CLIPBOARD, TOAST, FILE_ACTIONS, INTERACTIVE }
internal enum class ShortcutStatus { SUCCESS, FAILURE, NOTICE, EMPTY }

internal class ShortcutFeedback(
    private val result: ClipboardOutcome,
    directories: SaveDirectoryConfig,
    systemConfirmsCopy: Boolean,
) {
    val status = when (result) {
        ClipboardOutcome.Pushed -> ShortcutStatus.SUCCESS
        ClipboardOutcome.EmptyLocal -> ShortcutStatus.EMPTY
        is ClipboardOutcome.Failure -> ShortcutStatus.FAILURE
        is ClipboardOutcome.Received -> when (val receipt = result.receipt) {
            ClipboardReceipt.Empty -> ShortcutStatus.EMPTY
            is ClipboardReceipt.Echo -> ShortcutStatus.NOTICE
            is ClipboardReceipt.Delivery -> if (receipt.needsCopy) ShortcutStatus.NOTICE else ShortcutStatus.SUCCESS
        }
        is ClipboardOutcome.Files -> {
            val download = result.outcome.completed as? CompletedTransfer.Downloaded
            if (download != null && (download.result.onlySkippedEmptyDirs || download.clipboard.needsCopy)) {
                ShortcutStatus.NOTICE
            } else ShortcutStatus.SUCCESS
        }
    }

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
        status == ShortcutStatus.FAILURE || status == ShortcutStatus.NOTICE -> ShortcutPresentation.INTERACTIVE
        fileActions != null -> ShortcutPresentation.FILE_ACTIONS
        systemConfirmsCopy && result is ClipboardOutcome.Received && result.receipt is ClipboardReceipt.Received &&
            result.receipt.clip is RemoteClip.Text && !result.receipt.needsCopy -> ShortcutPresentation.SYSTEM_CLIPBOARD
        else -> ShortcutPresentation.TOAST
    }

    fun message(resources: Resources): String = when (result) {
        is ClipboardOutcome.Immediate -> result.summaryWithoutPreview(resources)
        is ClipboardOutcome.TransferFailed -> UserErrorMessageMapper.formatTransferFailure(resources, result.outcome)
        is ClipboardOutcome.Files -> when (val completed = result.outcome.completed) {
            is CompletedTransfer.Downloaded -> completed.summary(resources, result.outcome.deviceName)
            is CompletedTransfer.Uploaded -> completed.summary(resources, result.outcome.deviceName)
        }
    }

    fun toast(resources: Resources, peer: String): String {
        val text = message(resources)
        return if (result is ClipboardOutcome.Files) text else resources.getString(R.string.clipboard_peer_result, peer, text)
    }
}
