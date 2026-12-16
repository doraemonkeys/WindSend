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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.runtime.ClipboardReceipt
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.delay

sealed interface FeedbackOpenTarget {
    data class History(val opId: String) : FeedbackOpenTarget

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

sealed interface FeedbackCopyTarget {
    val opId: String
    data class Available(val clip: RemoteClip, override val opId: String) : FeedbackCopyTarget
    data class HistoryText(override val opId: String, val preview: String) : FeedbackCopyTarget
}

internal fun ClipboardReceipt.Delivery.recoveryTarget(opId: String): FeedbackCopyTarget? {
    if (!needsCopy) return null
    return when (this) {
        is ClipboardReceipt.Received -> FeedbackCopyTarget.Available(clip, opId)
        is ClipboardReceipt.TextReference -> FeedbackCopyTarget.HistoryText(opId, preview)
    }
}

data class ActionFeedback(
    val id: Long,
    val message: String,
    val isError: Boolean = false,
    val openTarget: FeedbackOpenTarget? = null,
    val shareTarget: FeedbackShareTarget? = null,
    val diagnosticOpId: String? = null,
    val copyTarget: FeedbackCopyTarget? = null,
) {
    fun hasVisibleActions(canOpenDiagnostics: Boolean): Boolean {
        // A clipboard error does not invalidate the saved file's Open and Share targets.
        return copyTarget != null || openTarget != null || shareTarget != null ||
            (diagnosticOpId != null && canOpenDiagnostics)
    }
}

internal class CopyReview(val count: Int, val open: () -> Unit)

internal class FeedbackActions(
    val onCopy: (FeedbackCopyTarget) -> Unit,
    val onOpen: (FeedbackOpenTarget) -> Boolean,
    val onShare: (FeedbackShareTarget) -> Boolean,
    val onOpenDiagnostics: ((String) -> Unit)?,
    val onDismiss: () -> Unit,
    val review: CopyReview? = null,
)

@Composable
internal fun FeedbackTimeout(feedback: ActionFeedback?, actions: FeedbackActions, onTimeout: () -> Unit) {
    if (feedback == null) return
    val actionable = actions.review != null || feedback.hasVisibleActions(actions.onOpenDiagnostics != null)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(feedback.id, actionable, lifecycle) {
        // Only time spent in a visible window counts toward the opportunity to act.
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(if (actionable) ACTIONABLE_DURATION_MS else SIMPLE_DURATION_MS)
            onTimeout()
        }
    }
}

@Composable
internal fun homeFeedbackNeedsTitle(list: LazyListState, feedback: ActionFeedback?): Boolean {
    if (feedback == null) return false
    // Reserve the full message height up front. Waiting for a rendered snackbar's bounds would
    // let it intercept the first tap and then jump to the title one frame later.
    val typography = MaterialTheme.typography
    val requiredPx = with(LocalDensity.current) {
        val message = maxOf(CLOSE_SIZE, typography.bodyMedium.lineHeight.toDp() * BAR_MAX_LINES)
        val buttons = if (feedback.hasVisibleActions(canOpenDiagnostics = true)) {
            ACTION_GAP + maxOf(MIN_ACTION_HEIGHT, typography.labelLarge.lineHeight.toDp() + BUTTON_PADDING * 2)
        } else 0.dp
        (message + buttons + (BAR_MARGIN + BAR_PADDING) * 2).roundToPx()
    }
    val needsTitle by remember(list, requiredPx) {
        derivedStateOf {
            val layout = list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull() ?: return@derivedStateOf true
            !hasFeedbackSpace(
                lastCardVisible = last.index == layout.totalItemsCount - 1,
                lastCardBottom = last.offset + last.size,
                viewportEnd = layout.viewportEndOffset,
                bottomPadding = layout.afterContentPadding,
                requiredHeight = requiredPx,
            )
        }
    }
    return needsTitle
}

// Scaffold keeps the navigation bar and FAB below the feedback. Both are already included
// in the device list's end padding, so only the space before that padding is available.
internal fun hasFeedbackSpace(
    lastCardVisible: Boolean,
    lastCardBottom: Int,
    viewportEnd: Int,
    bottomPadding: Int,
    requiredHeight: Int,
): Boolean = lastCardVisible && viewportEnd - bottomPadding - lastCardBottom >= requiredHeight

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
            modifier = Modifier.centeredMaxContentWidth().padding(horizontal = 16.dp, vertical = BAR_MARGIN),
        ) { actionColor ->
            Column(
                Modifier.padding(start = 16.dp, end = 8.dp, top = BAR_PADDING, bottom = if (actionable) 6.dp else BAR_PADDING),
            ) {
                FeedbackRow(current, actions, actionColor, maxLines = BAR_MAX_LINES)
                if (actionable) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = ACTION_GAP, end = 4.dp),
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
            val compact = maxWidth < COMPACT_TITLE_WIDTH || LocalDensity.current.fontScale > 1f
            FeedbackRow(
                feedback, actions, actionColor, maxLines = 2,
                modifier = Modifier.padding(start = 12.dp, end = if (compact) 6.dp else 12.dp),
                compact = compact,
            ) {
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
    feedbackActions: FeedbackActions,
    actionColor: Color,
    maxLines: Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!compact) {
            Icon(
                imageVector = when {
                    feedback.isError -> Icons.Outlined.Warning
                    feedback.copyTarget != null -> Icons.Outlined.Info
                    else -> Icons.Outlined.Check
                },
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = actionColor,
            )
            Spacer(Modifier.width(12.dp))
        }
        Text(
            text = feedback.message,
            style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        actions()
        feedbackActions.review?.let { review ->
            val label = pluralStringResource(R.plurals.feedback_review_copies, review.count, review.count)
            if (compact || LocalDensity.current.fontScale > 1f) {
                IconButton(onClick = review.open) {
                    BadgedBox(badge = { Badge { Text(review.count.toString()) } }) {
                        Icon(painterResource(R.drawable.ic_history), label, tint = actionColor)
                    }
                }
            } else {
                TextButton(onClick = review.open) { Text(label, color = actionColor) }
            }
        }
        IconButton(onClick = feedbackActions.onDismiss, modifier = Modifier.size(CLOSE_SIZE)) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.common_close),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
internal fun FeedbackButtons(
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
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = BUTTON_PADDING),
            ) {
                icon(null)
                Spacer(Modifier.width(6.dp))
                Text(label)
            }
        } else {
            IconButton(onClick = onClick) { icon(label) }
        }
    }

    feedback.copyTarget?.let { target ->
        Action(stringResource(R.string.history_action_copy), onClick = { actions.onCopy(target) }) { label ->
            Icon(painterResource(R.drawable.ic_content_copy), label, Modifier.size(20.dp), tint = color)
        }
    }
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
    val opId = feedback.diagnosticOpId
    val open = actions.onOpenDiagnostics
    if (opId != null && open != null) {
        Action(stringResource(R.string.feedback_action_diagnostics), onClick = {
            actions.onDismiss()
            open(opId)
        }) { label -> Icon(painterResource(R.drawable.ic_bug_report), label, Modifier.size(20.dp), tint = color) }
    }
}

private const val BAR_MAX_LINES = 3
private val BAR_MARGIN = 10.dp
private val BAR_PADDING = 10.dp
private val CLOSE_SIZE = 32.dp
private val MIN_ACTION_HEIGHT = 48.dp
private val BUTTON_PADDING = 4.dp
private val ACTION_GAP = 2.dp
private val TITLE_HEIGHT = 56.dp
private val COMPACT_TITLE_WIDTH = 320.dp
private val LABELED_ACTIONS_MIN_WIDTH = 600.dp
private const val SIMPLE_DURATION_MS: Long = 3_500L
private const val ACTIONABLE_DURATION_MS: Long = 6_500L
