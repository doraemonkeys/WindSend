package com.doraemon.windsend.ui.home

import android.content.Context
import com.doraemon.windsend.platform.FileActionLauncher

internal fun FeedbackOpenTarget.open(context: Context): Boolean = when (this) {
    is FeedbackOpenTarget.SingleFile -> FileActionLauncher.openFile(context, uri, mimeType)
    is FeedbackOpenTarget.SavedDirectory -> FileActionLauncher.openSavedDirectory(context, customTreeUri, isImagesBucket)
}

internal fun FeedbackShareTarget.share(context: Context, title: String): Boolean = when (this) {
    is FeedbackShareTarget.Text -> FileActionLauncher.shareText(context, text, title)
    is FeedbackShareTarget.Files -> FileActionLauncher.shareFiles(context, uris, mimeType, title)
}
