package com.doraemon.windsend.ui.feedback

import android.content.Context
import android.content.res.Resources
import androidx.core.net.toUri
import com.doraemon.windsend.R
import com.doraemon.windsend.feedback.FileOpenTarget
import com.doraemon.windsend.feedback.FileShareTarget
import com.doraemon.windsend.platform.FileActionLauncher
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket

// The activity owns the intent, but the chooser uses the language of the current composition.
internal class FeedbackLaunchers(
    private val context: Context,
    private val resources: Resources,
    private val onLaunched: () -> Unit,
    private val onFailure: (Int) -> Unit,
) {
    fun open(target: FileOpenTarget) {
        val opened = when (target) {
            is FileOpenTarget.SingleFile -> FileActionLauncher.openFile(context, target.uri.toUri(), target.mimeType)
            is FileOpenTarget.SavedDirectory -> FileActionLauncher.openSavedDirectory(
                context, target.treeUri, target.bucket == DownloadTargetBucket.IMAGES,
            )
        }
        if (opened) onLaunched() else onFailure(R.string.feedback_open_failed)
    }

    fun share(target: FileShareTarget) {
        val uris = target.uris.map { it.toUri() }
        handleShareResult(FileActionLauncher.shareFiles(context, uris, target.mimeType, chooserTitle))
    }

    fun shareText(text: String) {
        handleShareResult(FileActionLauncher.shareText(context, text, chooserTitle))
    }

    private val chooserTitle get() = resources.getString(R.string.feedback_share_chooser)

    private fun handleShareResult(success: Boolean) {
        if (success) onLaunched() else onFailure(R.string.feedback_share_failed)
    }
}
