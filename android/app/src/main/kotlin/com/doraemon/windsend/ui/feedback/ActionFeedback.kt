package com.doraemon.windsend.ui.feedback

import android.content.res.Resources
import com.doraemon.windsend.feedback.FileActions
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.platform.UserErrorMessageMapper

internal sealed interface FeedbackCopyTarget {
    val opId: String
    data class Available(val clip: RemoteClip, override val opId: String) : FeedbackCopyTarget
    data class HistoryText(override val opId: String, val preview: String) : FeedbackCopyTarget
}

internal sealed interface FeedbackContent {
    data class History(val opId: String) : FeedbackContent
    data class Text(val text: String) : FeedbackContent
    data class Files(val actions: FileActions) : FeedbackContent
}

internal data class ActionFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val content: FeedbackContent? = null,
    val diagnosticOpId: String? = null,
    val copyTarget: FeedbackCopyTarget? = null,
) {
    fun hasVisibleActions(canOpenDiagnostics: Boolean): Boolean = actionCount(canOpenDiagnostics) > 0

    // A clipboard error does not invalidate the saved file's Open and Share targets.
    fun actionCount(canOpenDiagnostics: Boolean): Int {
        var count = when (content) {
            null -> 0
            is FeedbackContent.History, is FeedbackContent.Text -> 1
            is FeedbackContent.Files -> if (content.actions.share == null) 1 else 2
        }
        if (copyTarget != null) count++
        if (diagnosticOpId != null && canOpenDiagnostics) count++
        return count
    }
}

internal fun OperationFailure.toActionFeedback(resources: Resources, diagnosticOpId: String?) = ActionFeedback(
    id = 0L,
    message = UserErrorMessageMapper.describeFailure(this).resolve(resources),
    isError = true,
    diagnosticOpId = diagnosticOpId,
)
