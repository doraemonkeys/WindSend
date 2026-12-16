package com.doraemon.windsend.feedback

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.io.SaveDirectoryConfig
import com.doraemon.windsend.platform.UserErrorMessage
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome
import com.doraemon.windsend.transfer.summary

internal sealed interface NotificationTarget {
    data object MainApp : NotificationTarget
    data class History(val opId: String) : NotificationTarget
    data class Diagnostics(val opId: String) : NotificationTarget
    data class Open(val file: FileOpenTarget) : NotificationTarget
}

internal fun diagnosticsOrMain(opId: String?): NotificationTarget =
    opId?.trim()?.takeIf { it.isNotEmpty() }?.let(NotificationTarget::Diagnostics) ?: NotificationTarget.MainApp

internal fun AppCompletion.Clipboard.notificationTarget(): NotificationTarget = when (result) {
    is ClipboardOutcome.Error -> diagnosticsOrMain(opId)
    is ClipboardOutcome.Received -> when (result.receipt) {
        is ClipboardReceipt.Delivery -> NotificationTarget.History(opId)
        ClipboardReceipt.Empty, is ClipboardReceipt.Echo -> NotificationTarget.MainApp
    }
    ClipboardOutcome.Pushed, ClipboardOutcome.EmptyLocal -> NotificationTarget.MainApp
}

// Keep the publication boundary free of clipboard payloads, previews and transfer handles.
internal data class CompletionNotification(val title: String, val body: String, val target: NotificationTarget)

internal fun AppCompletion.Clipboard.notification(resources: Resources) =
    CompletionNotification(peer, result.summaryWithoutPreview(resources), notificationTarget())

internal fun TransferOutcome.notification(
    resources: Resources,
    directories: SaveDirectoryConfig,
    companionFailure: UserErrorMessage?,
): CompletionNotification? = when (this) {
    is TransferOutcome.Success -> when (val transfer = completed) {
        is CompletedTransfer.Uploaded -> if (companionFailure == null) {
            CompletionNotification(
                resources.getString(R.string.transfer_result_upload_done_title),
                transfer.summary(resources, deviceName),
                NotificationTarget.MainApp,
            )
        } else {
            CompletionNotification(
                resources.getString(R.string.share_files_sent_title, deviceName),
                resources.getString(R.string.share_companion_text_status, companionFailure.resolve(resources)),
                diagnosticsOrMain(diagnosticOpId),
            )
        }
        is CompletedTransfer.Downloaded -> CompletionNotification(
            resources.getString(R.string.transfer_result_download_done_title),
            transfer.summary(resources, deviceName),
            transfer.result.openTarget(directories)?.let(NotificationTarget::Open) ?: NotificationTarget.MainApp,
        )
    }
    is TransferOutcome.Failed -> {
        val title = when (direction) {
            TransferDirection.DOWNLOAD -> R.string.transfer_result_download_failed_title
            TransferDirection.UPLOAD -> R.string.transfer_result_upload_failed_title
        }
        CompletionNotification(
            resources.getString(title, deviceName ?: resources.getString(R.string.transfer_target_device)),
            UserErrorMessageMapper.formatTransferFailure(resources, this),
            diagnosticsOrMain(diagnosticOpId),
        )
    }
    is TransferOutcome.Cancelled -> null
}
