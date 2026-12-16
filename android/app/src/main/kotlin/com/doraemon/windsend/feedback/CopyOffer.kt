package com.doraemon.windsend.feedback

import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.deferredTextPreview
import com.doraemon.windsend.io.SaveDirectoryConfig

internal sealed interface ClipboardOrigin {
    val peer: String
    data class Copy(override val peer: String) : ClipboardOrigin
    data class Swap(override val peer: String) : ClipboardOrigin
    data class Shortcut(override val peer: String) : ClipboardOrigin
}

internal data class CopyTarget(val opId: String, val source: CopySource)

// Identity also protects against stale clicks after a retry of the same operation.
internal sealed class CopyOffer(val peer: String, val target: CopyTarget) {
    val isDeleted get() = target.source.history?.deleted == true

    class Reply(val origin: ClipboardOrigin, opId: String, val source: CopySource.Reply) :
        CopyOffer(origin.peer, CopyTarget(opId, source))

    class Download(peer: String, opId: String, val source: CopySource.SavedFile, val directories: SaveDirectoryConfig) :
        CopyOffer(peer, CopyTarget(opId, source))

    fun forReview(): CopyOffer = when (this) {
        is Download -> Download(peer, target.opId, source, directories)
        is Reply -> {
            val preview = (source as? CopySource.ReceivedClip)?.clip?.deferredTextPreview()
            Reply(origin, target.opId, preview?.let { CopySource.HistoryText(it, source.history) } ?: source)
        }
    }
}

internal fun AppCompletion.copyOffer(directories: SaveDirectoryConfig): CopyOffer? = when (this) {
    is AppCompletion.Files -> copySource?.let {
        CopyOffer.Download(event.outcome.deviceName.orEmpty(), recoveryId, it, directories)
    }
    is AppCompletion.Clipboard -> copySource?.let { CopyOffer.Reply(ClipboardOrigin.Shortcut(peer), opId, it) }
}
