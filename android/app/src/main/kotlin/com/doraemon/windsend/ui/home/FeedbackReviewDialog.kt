package com.doraemon.windsend.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.clipboardPreview
import com.doraemon.windsend.feedback.CopyOffer
import com.doraemon.windsend.platform.RemoteClip

@Composable
internal fun FeedbackReviewDialog(
    review: FeedbackReview,
    availableCopies: List<CopyOffer>,
    onOpenDiagnostics: ((String) -> Unit)?,
    onCopy: (CopyOffer) -> Unit,
    onClearCopies: () -> Unit,
    onOpenHistory: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val copies = review.copies.filterNot { it.isRevoked }
    val mixed = review.failures.isNotEmpty() && copies.isNotEmpty()
    val title = when {
        mixed -> R.string.feedback_earlier_results
        review.failures.isNotEmpty() -> R.string.feedback_earlier_failures
        else -> R.string.feedback_earlier_copies
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (mixed) SectionTitle(stringResource(R.string.feedback_earlier_failures))
                review.failures.forEachIndexed { index, failure ->
                    if (index != 0) HorizontalDivider()
                    val details = HomeFeedbackMapper.failureDetails(LocalResources.current, failure)
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(details.title, style = MaterialTheme.typography.titleSmall)
                        Text(details.reason, style = MaterialTheme.typography.bodyMedium)
                        val opId = failure.diagnosticOpId
                        if (opId != null && onOpenDiagnostics != null) {
                            TextButton(
                                modifier = Modifier.align(Alignment.End),
                                onClick = {
                                    onDismiss()
                                    onOpenDiagnostics(opId)
                                },
                            ) { Text(stringResource(R.string.feedback_action_diagnostics)) }
                        }
                    }
                }
                if (mixed) SectionTitle(stringResource(R.string.feedback_earlier_copies))
                copies.forEachIndexed { index, item ->
                    if (index != 0) HorizontalDivider()
                    val target = item.target
                    val preview = when (val source = target.source) {
                        is CopySource.HistoryText -> source.preview
                        is CopySource.SavedFile -> source.item.displayName
                        is CopySource.ReceivedClip -> when (val clip = source.clip) {
                            is RemoteClip.Text -> clip.value.clipboardPreview()
                            is RemoteClip.File -> clip.displayName
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(item.peer, style = MaterialTheme.typography.labelLarge)
                            Text(
                                preview.ifBlank { stringResource(R.string.history_type_text) },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        IconButton(onClick = {
                            onDismiss()
                            onOpenHistory(target.opId)
                        }) {
                            Icon(painterResource(R.drawable.ic_history), stringResource(R.string.home_menu_history))
                        }
                        TextButton(
                            enabled = item in availableCopies,
                            onClick = {
                                onDismiss()
                                onCopy(item)
                            },
                        ) { Text(stringResource(R.string.history_action_copy)) }
                    }
                }
            }
        },
        dismissButton = if (copies.isNotEmpty()) {
            {
                TextButton(
                    onClick = {
                        onClearCopies()
                        if (review.failures.isEmpty()) onDismiss()
                    },
                ) { Text(stringResource(R.string.common_clear)) }
            }
        } else null,
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
    )
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title, modifier = Modifier.padding(vertical = 8.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
}
