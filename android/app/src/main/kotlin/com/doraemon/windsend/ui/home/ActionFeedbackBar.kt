package com.doraemon.windsend.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.doraemon.windsend.R
import com.doraemon.windsend.feedback.CopyTarget
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.feedback.FeedbackButton
import com.doraemon.windsend.ui.feedback.FeedbackButtonKind
import com.doraemon.windsend.ui.feedback.FEEDBACK_BUTTON_VERTICAL_PADDING
import com.doraemon.windsend.ui.feedback.FeedbackContent
import com.doraemon.windsend.ui.feedback.FeedbackLaunchers
import com.doraemon.windsend.ui.feedback.FileActionButtons
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.delay

internal class FeedbackReviewAction(val selection: FeedbackReview, val open: () -> Unit)

internal class FeedbackActions(
    val onCopy: (CopyTarget) -> Unit,
    val onOpenHistory: (String) -> Unit,
    val launchers: FeedbackLaunchers,
    val onOpenDiagnostics: ((String) -> Unit)?,
    val onDismiss: () -> Unit,
    val review: FeedbackReviewAction? = null,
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
            ACTION_GAP + maxOf(MIN_ACTION_SIZE, typography.labelLarge.lineHeight.toDp() + FEEDBACK_BUTTON_VERTICAL_PADDING * 2)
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
        val actionCount = current.actionCount(actions.onOpenDiagnostics != null)
        val actionable = actionCount > 0
        FeedbackSurface(
            feedback = current,
            modifier = Modifier.centeredMaxContentWidth().padding(horizontal = 16.dp, vertical = BAR_MARGIN),
        ) { actionColor ->
            Column(
                Modifier.padding(start = 16.dp, end = 8.dp, top = BAR_PADDING, bottom = if (actionable) 6.dp else BAR_PADDING),
            ) {
                FeedbackRow(current, actions, actionColor, maxLines = BAR_MAX_LINES)
                if (actionable) {
                    // A wrapped button would exceed the space reserved above the device cards.
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = ACTION_GAP, end = 4.dp)) {
                        val showLabels = maxWidth / LocalDensity.current.fontScale >= LABELED_ACTION_WIDTH * actionCount
                        Row(Modifier.align(Alignment.CenterEnd), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            FeedbackButtons(current, actions, actionColor, showLabels)
                        }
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
            val count = feedback.actionCount(actions.onOpenDiagnostics != null) + if (actions.review == null) 0 else 1
            val fontScale = LocalDensity.current.fontScale
            if (count > 0 && maxWidth < MIN_INLINE_TEXT_WIDTH * fontScale + MIN_ACTION_SIZE * count + CLOSE_SIZE) {
                StackedFeedbackTitle(feedback, actions, actionColor)
                return@BoxWithConstraints
            }
            val showLabels = maxWidth / fontScale >= maxOf(
                LABELED_ACTIONS_MIN_WIDTH, MIN_INLINE_TEXT_WIDTH + LABELED_ACTION_WIDTH * count + CLOSE_SIZE,
            )
            val compact = maxWidth < COMPACT_TITLE_WIDTH || fontScale > 1f ||
                (!showLabels && actions.review != null && count > 1)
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

// The title has fixed height. When icons would consume the whole row, share the width
// between them below the message to keep the latest result visible.
@Composable
private fun StackedFeedbackTitle(feedback: ActionFeedback, actions: FeedbackActions, color: Color) {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp)) {
        Text(
            feedback.message, modifier = Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val slot = Modifier.weight(1f, fill = false).heightIn(max = STACKED_ACTION_HEIGHT)
            FeedbackButtons(feedback, actions, color, showLabels = false, modifier = slot)
            FeedbackControls(actions, color, compact = true, modifier = slot)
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
        FeedbackControls(feedbackActions, actionColor, compact || LocalDensity.current.fontScale > 1f)
    }
}

@Composable
private fun FeedbackControls(actions: FeedbackActions, color: Color, compact: Boolean, modifier: Modifier = Modifier) {
    actions.review?.let { review -> ReviewButton(review, color, compact, modifier) }
    IconButton(onClick = actions.onDismiss, modifier = modifier.size(CLOSE_SIZE)) {
        Icon(
            imageVector = Icons.Outlined.Close,
            contentDescription = stringResource(R.string.common_close),
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun ReviewButton(review: FeedbackReviewAction, color: Color, compact: Boolean, modifier: Modifier) {
    val failures = review.selection.failures.size
    val copies = review.selection.copies.size
    val label = when {
        failures == 0 -> pluralStringResource(R.plurals.feedback_review_copies, copies, copies)
        copies == 0 -> pluralStringResource(R.plurals.feedback_review_failures, failures, failures)
        else -> stringResource(
            R.string.feedback_review_both,
            pluralStringResource(R.plurals.feedback_review_failures, failures, failures),
            pluralStringResource(R.plurals.feedback_review_copies, copies, copies),
        )
    }
    if (compact) {
        IconButton(onClick = review.open, modifier = modifier) {
            // The badge counts only the category represented by the icon.
            val count = if (failures > 0) failures else copies
            BadgedBox(badge = { Badge { Text(count.toString()) } }) {
                if (failures > 0) Icon(Icons.Outlined.Warning, label, tint = color)
                else Icon(painterResource(R.drawable.ic_history), label, tint = color)
            }
        }
    } else {
        TextButton(onClick = review.open) { Text(label, color = color, textAlign = TextAlign.Center) }
    }
}

@Composable
private fun FeedbackButtons(
    feedback: ActionFeedback,
    actions: FeedbackActions,
    color: Color,
    showLabels: Boolean,
    modifier: Modifier = Modifier,
) {
    feedback.copyTarget?.let { target ->
        FeedbackButton(FeedbackButtonKind.COPY, color, showLabels, modifier) { actions.onCopy(target) }
    }
    when (val content = feedback.content) {
        null -> Unit
        is FeedbackContent.Files -> FileActionButtons(content.actions, actions.launchers, color, showLabels, modifier)
        is FeedbackContent.History -> FeedbackButton(FeedbackButtonKind.OPEN, color, showLabels, modifier) {
            actions.onOpenHistory(content.opId)
            actions.onDismiss()
        }
        is FeedbackContent.Text -> FeedbackButton(FeedbackButtonKind.SHARE, color, showLabels, modifier) {
            actions.launchers.shareText(content.text)
        }
    }
    val opId = feedback.diagnosticOpId
    val open = actions.onOpenDiagnostics
    if (opId != null && open != null) {
        FeedbackButton(FeedbackButtonKind.DIAGNOSTICS, color, showLabels, modifier) {
            actions.onDismiss()
            open(opId)
        }
    }
}

private const val BAR_MAX_LINES = 3
private val BAR_MARGIN = 10.dp
private val BAR_PADDING = 10.dp
private val CLOSE_SIZE = 32.dp
private val MIN_ACTION_SIZE = 48.dp
private val ACTION_GAP = 2.dp
private val TITLE_HEIGHT = 56.dp
private val STACKED_ACTION_HEIGHT = 34.dp
private val COMPACT_TITLE_WIDTH = 320.dp
private val MIN_INLINE_TEXT_WIDTH = 128.dp
private val LABELED_ACTION_WIDTH = 112.dp
private val LABELED_ACTIONS_MIN_WIDTH = 600.dp
private const val SIMPLE_DURATION_MS: Long = 3_500L
private const val ACTIONABLE_DURATION_MS: Long = 6_500L
