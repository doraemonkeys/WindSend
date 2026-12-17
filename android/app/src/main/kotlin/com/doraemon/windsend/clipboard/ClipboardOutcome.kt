package com.doraemon.windsend.clipboard

import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.transfer.DownloadClipboardResult
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferOutcome

internal sealed interface ClipboardOutcome {
    // File completions already have a transfer owner. Only immediate replies may be handed
    // to the clipboard completion route when the shortcut leaves the foreground.
    sealed interface Immediate : ClipboardOutcome
    data object Pushed : Immediate
    data object EmptyLocal : Immediate
    // A local retry can update a receipt or a saved download, never start or fail a transfer.
    sealed interface LocalResult : ClipboardOutcome
    data class Reply(val receipt: ClipboardReceipt) : Immediate, LocalResult
    data class Files(val outcome: TransferOutcome.Success) : ClipboardOutcome
    data class SavedCopy(val source: CopySource.SavedFile, val outcome: DownloadClipboardResult) : LocalResult {
        val retrySource get() = source.takeUnless { outcome.copied || it.isRevoked }
    }

    // A rejected local clipboard write after receipt never authorizes another network operation.
    sealed interface Failure : ClipboardOutcome {
        val direction: TransferDirection
    }
    data class Error(override val direction: TransferDirection, val reason: OperationFailure) : Immediate, Failure
    data class TransferFailed(val outcome: TransferOutcome.Failed) : Failure {
        override val direction get() = outcome.direction
    }
}
