package com.doraemon.windsend.ui.home

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.delay

sealed interface FeedbackOpenTarget {
    data class SingleFile(val uri: Uri, val mimeType: String) : FeedbackOpenTarget

    data class SavedDirectory(
        val customTreeUri: String?,
        val isImagesBucket: Boolean,
    ) : FeedbackOpenTarget
}

sealed interface FeedbackShareTarget {
    data class Text(val text: String) : FeedbackShareTarget

    data class Files(val uris: List<Uri>, val mimeType: String) : FeedbackShareTarget
}

data class ActionFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val openTarget: FeedbackOpenTarget? = null,
    val shareTarget: FeedbackShareTarget? = null,
    val diagnosticOpId: String? = null,
) {
    fun hasVisibleActions(canOpenDiagnostics: Boolean): Boolean {
        return (!isError && (openTarget != null || shareTarget != null)) ||
            (isError && diagnosticOpId != null && canOpenDiagnostics)
    }
}

internal class FeedbackActions(
    val onOpen: (FeedbackOpenTarget) -> Boolean,
    val onShare: (FeedbackShareTarget) -> Boolean,
    val onOpenDiagnostics: ((String) -> Unit)?,
    val onDismiss: () -> Unit,
)

@Composable
internal fun FeedbackTimeout(feedback: ActionFeedback?, actions: FeedbackActions) {
    val actionable = feedback?.hasVisibleActions(actions.onOpenDiagnostics != null) == true
    val dismiss by rememberUpdatedState(actions.onDismiss)
    LaunchedEffect(feedback?.id, actionable) {
        if (feedback == null) return@LaunchedEffect
        delay(if (actionable) ACTIONABLE_DURATION_MS else SIMPLE_DURATION_MS)
        dismiss()
    }
}

@Composable
internal fun ActionFeedbackBar(
    feedback: ActionFeedback?,
    actions: FeedbackActions,
    modifier: Modifier = Modifier,
) {
    // Preserve the outgoing message until the exit animation finishes.
    var lastRenderedFeedback by remember { mutableStateOf(feedback) }
    if (feedback != null) lastRenderedFeedback = feedback
    AnimatedVisibility(
        visible = feedback != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        val current = feedback ?: lastRenderedFeedback ?: return@AnimatedVisibility
        val actionable = current.hasVisibleActions(actions.onOpenDiagnostics != null)
        FeedbackSurface(
            feedback = current,
            modifier = Modifier.centeredMaxContentWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        ) { actionColor ->
            Column(
                Modifier.padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = if (actionable) 6.dp else 10.dp),
            ) {
                FeedbackRow(current, actions.onDismiss, maxLines = 3)
                if (actionable) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, end = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    ) {
                        FeedbackButtons(current, actions, actionColor, showLabels = true)
                    }
                }
            }
        }
    }
}

@Composable
internal fun FeedbackTitle(feedback: ActionFeedback, actions: FeedbackActions) {
    FeedbackSurface(
        feedback = feedback,
        modifier = Modifier.heightIn(max = TITLE_HEIGHT).padding(end = 8.dp),
    ) { actionColor ->
        BoxWithConstraints {
            val showLabels = maxWidth >= LABELED_ACTIONS_MIN_WIDTH
            FeedbackRow(feedback, actions.onDismiss, maxLines = 2, modifier = Modifier.padding(horizontal = 12.dp)) {
                FeedbackButtons(feedback, actions, actionColor, showLabels)
            }
        }
    }
}

@Composable
private fun FeedbackSurface(
    feedback: ActionFeedback,
    modifier: Modifier,
    content: @Composable (Color) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = if (feedback.isError) colors.errorContainer else colors.inverseSurface,
        contentColor = if (feedback.isError) colors.onErrorContainer else colors.inverseOnSurface,
        shadowElevation = 6.dp,
        tonalElevation = 4.dp,
    ) {
        content(if (feedback.isError) colors.onErrorContainer else colors.inversePrimary)
    }
}

@Composable
private fun FeedbackRow(
    feedback: ActionFeedback,
    onDismiss: () -> Unit,
    maxLines: Int,
    modifier: Modifier = Modifier,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (feedback.isError) Icons.Outlined.Warning else Icons.Outlined.Check,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = if (feedback.isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.inversePrimary,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = feedback.message,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        actions()
        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.common_close),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun FeedbackButtons(
    feedback: ActionFeedback,
    actions: FeedbackActions,
    color: Color,
    showLabels: Boolean,
) {
    @Composable
    fun Action(label: String, onClick: () -> Unit, icon: @Composable (String?) -> Unit) {
        if (showLabels) {
            TextButton(
                onClick = onClick,
                colors = ButtonDefaults.textButtonColors(contentColor = color),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                icon(null)
                Spacer(Modifier.width(6.dp))
                Text(label)
            }
        } else {
            IconButton(onClick = onClick) { icon(label) }
        }
    }

    if (feedback.isError) {
        val opId = feedback.diagnosticOpId ?: return
        val open = actions.onOpenDiagnostics ?: return
        Action(stringResource(R.string.feedback_action_diagnostics), onClick = {
            actions.onDismiss()
            open(opId)
        }) { label -> Icon(painterResource(R.drawable.ic_bug_report), label, Modifier.size(20.dp), tint = color) }
    } else {
        feedback.openTarget?.let { target ->
            Action(stringResource(R.string.feedback_action_open), onClick = {
                if (actions.onOpen(target)) actions.onDismiss()
            }) { label -> Icon(painterResource(R.drawable.ic_open_in_new), label, Modifier.size(20.dp), tint = color) }
        }
        feedback.shareTarget?.let { target ->
            Action(stringResource(R.string.feedback_action_share), onClick = {
                if (actions.onShare(target)) actions.onDismiss()
            }) { label -> Icon(Icons.Outlined.Share, label, Modifier.size(20.dp), tint = color) }
        }
    }
}

private val TITLE_HEIGHT = 48.dp
private val LABELED_ACTIONS_MIN_WIDTH = 600.dp
private const val SIMPLE_DURATION_MS: Long = 3_500L
private const val ACTIONABLE_DURATION_MS: Long = 6_500L
