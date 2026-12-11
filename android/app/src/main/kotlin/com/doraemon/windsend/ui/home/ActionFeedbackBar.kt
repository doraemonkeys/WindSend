package com.doraemon.windsend.ui.home

import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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

/**
 * Non-blocking Material 3 feedback bar replacing queued single-action Snackbars on the Home
 * surface.
 *
 * High-frequency UX properties:
 * - New results replace previous feedback immediately with zero queue lag on rapid Copy/Push taps.
 * - Received images, files, and copied text expose immediate Open and Share actions so users never
 *   hunt through system gallery or file manager apps.
 * - Errors render with distinct error-container colors so failures are immediately recognizable.
 */
@Composable
fun ActionFeedbackBar(
    feedback: ActionFeedback?,
    onOpen: (FeedbackOpenTarget) -> Boolean,
    onShare: (FeedbackShareTarget) -> Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenDiagnostics: ((String) -> Unit)? = null,
) {
    val canOpenDiagnostics = onOpenDiagnostics != null
    val hasActionRow = feedback?.hasVisibleActions(canOpenDiagnostics) == true
    // Keep the most recent non-null feedback across exit transitions so AnimatedVisibility
    // can slide and fade the card out instead of snapping away on null recomposition.
    var lastRenderedFeedback by remember { mutableStateOf(feedback) }
    if (feedback != null) {
        lastRenderedFeedback = feedback
    }

    LaunchedEffect(feedback?.id, hasActionRow) {
        if (feedback == null) return@LaunchedEffect
        val durationMs = if (hasActionRow) {
            ACTIONABLE_DURATION_MS
        } else {
            SIMPLE_DURATION_MS
        }
        delay(durationMs)
        onDismiss()
    }

    AnimatedVisibility(
        visible = feedback != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        val current = feedback ?: lastRenderedFeedback ?: return@AnimatedVisibility
        val containerColor = if (current.isError) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.inverseSurface
        }
        val contentColor = if (current.isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.inverseOnSurface
        }
        val actionColor = if (current.isError) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.inversePrimary
        }

        Surface(
            modifier = Modifier
                .centeredMaxContentWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            shape = RoundedCornerShape(16.dp),
            color = containerColor,
            contentColor = contentColor,
            shadowElevation = 6.dp,
            tonalElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = 16.dp,
                        end = 8.dp,
                        top = 10.dp,
                        bottom = if (current.hasVisibleActions(canOpenDiagnostics)) 6.dp else 10.dp,
                    ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = if (current.isError) Icons.Outlined.Warning else Icons.Outlined.Check,
                        contentDescription = null,
                        tint = if (current.isError) contentColor else actionColor,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = contentColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.common_close),
                            tint = contentColor.copy(alpha = 0.78f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (current.hasVisibleActions(canOpenDiagnostics)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 2.dp, end = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (current.isError) {
                            val opId = current.diagnosticOpId
                            if (opId != null && onOpenDiagnostics != null) {
                                TextButton(
                                    onClick = {
                                        onDismiss()
                                        onOpenDiagnostics(opId)
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = actionColor),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_bug_report),
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.feedback_action_diagnostics))
                                }
                            }
                        } else {
                            current.openTarget?.let { target ->
                                TextButton(
                                    onClick = {
                                        if (onOpen(target)) {
                                            onDismiss()
                                        }
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = actionColor),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_open_in_new),
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.feedback_action_open))
                                }
                            }
                            current.shareTarget?.let { target ->
                                TextButton(
                                    onClick = {
                                        if (onShare(target)) {
                                            onDismiss()
                                        }
                                    },
                                    colors = ButtonDefaults.textButtonColors(contentColor = actionColor),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Share,
                                        contentDescription = null,
                                        modifier = Modifier.size(17.dp),
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(stringResource(R.string.feedback_action_share))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val SIMPLE_DURATION_MS: Long = 3_500L
private const val ACTIONABLE_DURATION_MS: Long = 6_500L
