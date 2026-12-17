package com.doraemon.windsend.ui.history

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryTextContent
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.platform.ProvideAppClipboard
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import java.text.NumberFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryDetailSheet(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    inlineFeedback: InlineModalFeedback?,
    onDismissInlineFeedback: () -> Unit,
    onLoadTextContent: suspend (TransferHistoryEntry) -> HistoryTextContent,
    onCopyDownload: (HistoryDownloadCopy) -> Unit,
    onCopyDisplayedText: (HistoryTextContent.Readable) -> Unit,
    onPrimaryAction: () -> Unit,
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit,
    onOpenDiagnostics: ((String) -> Unit)?,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Null means loading only. Reset synchronously when a notification replaces the open entry.
    var textContent by remember(entry.id) { mutableStateOf<HistoryTextContent?>(entry.cachedFullText) }
    LaunchedEffect(entry.id) {
        if (entry.contentType == HistoryContentType.TEXT && textContent == null) {
            textContent = onLoadTextContent(entry)
        }
    }
    val actionPlan = HistoryActionPolicy.detailActionPlan(entry, textContent)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val typeIconRes = when (entry.contentType) {
                        HistoryContentType.TEXT -> R.drawable.ic_description
                        HistoryContentType.FILE -> R.drawable.ic_file_present
                        HistoryContentType.IMAGE -> R.drawable.ic_image
                        HistoryContentType.BATCH -> R.drawable.ic_folder
                    }
                    val typeLabelRes = when (entry.contentType) {
                        HistoryContentType.TEXT -> R.string.history_type_text
                        HistoryContentType.FILE -> R.string.history_type_file
                        HistoryContentType.IMAGE -> R.string.history_type_image
                        HistoryContentType.BATCH -> R.string.history_type_batch
                    }
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            painter = painterResource(typeIconRes),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(typeLabelRes),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = formatHistoryFullTimestamp(resources, entry.createdAtEpochMs),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = onTogglePin) {
                        Icon(
                            painter = painterResource(
                                if (entry.isPinned) R.drawable.ic_push_pin else R.drawable.ic_push_pin_outlined,
                            ),
                            contentDescription = stringResource(
                                if (entry.isPinned) R.string.history_action_unpin else R.string.history_action_pin,
                            ),
                            tint = if (entry.isPinned) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.common_close),
                        )
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val isOutgoing = entry.direction == HistoryDirection.OUTGOING
                        DetailMetaLine(
                            iconRes = if (isOutgoing) R.drawable.ic_arrow_upward else R.drawable.ic_arrow_downward,
                            label = stringResource(
                                if (isOutgoing) R.string.history_detail_sent_to else R.string.history_detail_received_from,
                            ),
                            value = peerDisplayName,
                        )
                        val sizeDisplay = if (entry.contentType == HistoryContentType.TEXT && entry.textCharCount != null) {
                            val formattedChars = remember(entry.textCharCount) {
                                NumberFormat.getIntegerInstance().format(entry.textCharCount)
                            }
                            "${TransferFormatting.formatBytes(entry.dataSizeBytes)} · ${
                                pluralStringResource(R.plurals.history_char_count, entry.textCharCount, formattedChars)
                            }"
                        } else {
                            TransferFormatting.formatBytes(entry.dataSizeBytes)
                        }
                        DetailMetaLine(
                            iconRes = R.drawable.ic_storage,
                            label = stringResource(R.string.history_detail_size),
                            value = sizeDisplay,
                        )
                        val opId = entry.diagnosticOpId
                        if (!opId.isNullOrBlank() && onOpenDiagnostics != null) {
                            AssistChip(
                                onClick = { onOpenDiagnostics(opId) },
                                leadingIcon = {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_bug_report),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                label = { Text(stringResource(R.string.history_detail_trace_op, opId)) },
                            )
                        }
                    }
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.55f),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.history_detail_content),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        when (entry.contentType) {
                            HistoryContentType.TEXT -> key(entry.id) {
                                // The sheet's window replaces HistoryScreen's LocalClipboard.
                                // Tag native range copies here without treating them as full-text recovery.
                                ProvideAppClipboard {
                                    DetailTextBody(textContent, entry.textPreview, onCopyDisplayedText)
                                }
                            }

                            HistoryContentType.IMAGE -> DetailImageBody(
                                file = entry.filesPayload.firstItem,
                                onPreview = onPrimaryAction,
                            )

                            HistoryContentType.FILE, HistoryContentType.BATCH -> DetailFilesBody(
                                entry = entry,
                                onOpenFileItem = onOpenFileItem,
                            )
                        }
                    }
                }

                InlineModalFeedbackBanner(
                    feedback = inlineFeedback,
                    onDismiss = onDismissInlineFeedback,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )

                actionPlan.primaryAction?.let { primary ->
                    DetailContentActions(
                        primary = primary,
                        supportsShare = actionPlan.supportsShare,
                        onPrimary = {
                            when (primary) {
                                is HistoryDetailPrimaryAction.CopyText -> onCopyDisplayedText(primary.content)
                                HistoryDetailPrimaryAction.ResendToDevice -> onResend()
                                else -> onPrimaryAction()
                            }
                        },
                        onShare = onShare,
                    )
                }

                val downloadCopy = actionPlan.downloadCopy
                if (downloadCopy != null && actionPlan.showSeparateResendButton) {
                    // Let Copy size to its short label so Send to device fits on 360dp screens,
                    // while still wrapping cleanly under large accessibility font scales.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { onCopyDownload(downloadCopy) },
                            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                        ) {
                            Icon(painterResource(R.drawable.ic_content_copy), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.history_action_copy))
                        }
                        OutlinedButton(
                            onClick = onResend,
                            modifier = Modifier.weight(1f).width(IntrinsicSize.Max),
                            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                        ) {
                            Icon(painterResource(R.drawable.ic_send), null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.history_action_resend))
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        DetailDeleteButton(onDelete)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (downloadCopy != null) {
                            OutlinedButton(
                                onClick = { onCopyDownload(downloadCopy) },
                                modifier = Modifier.weight(1f),
                                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            ) {
                                Icon(painterResource(R.drawable.ic_content_copy), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.history_action_copy), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        } else if (actionPlan.showSeparateResendButton) {
                            OutlinedButton(
                                onClick = onResend,
                                modifier = Modifier.weight(1f),
                                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                            ) {
                                Icon(painterResource(R.drawable.ic_send), null, Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.history_action_resend), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        DetailDeleteButton(onDelete)
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailDeleteButton(onDelete: () -> Unit) {
    TextButton(onClick = onDelete) {
        Icon(
            imageVector = Icons.Outlined.Delete,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = stringResource(R.string.history_action_delete),
            color = MaterialTheme.colorScheme.error,
        )
    }
}

@Composable
private fun DetailContentActions(
    primary: HistoryDetailPrimaryAction,
    supportsShare: Boolean,
    onPrimary: () -> Unit,
    onShare: () -> Unit,
) {
    val (label, icon) = when (primary) {
        is HistoryDetailPrimaryAction.CopyText -> {
            val copyLabel = when (primary.content) {
                is HistoryTextContent.Complete -> R.string.history_action_copy
                is HistoryTextContent.Partial -> R.string.history_action_copy_partial
            }
            copyLabel to R.drawable.ic_content_copy
        }
        HistoryDetailPrimaryAction.PreviewImage -> R.string.history_action_preview to R.drawable.ic_image
        HistoryDetailPrimaryAction.OpenFile -> R.string.history_action_open to R.drawable.ic_open_in_new
        HistoryDetailPrimaryAction.OpenSavedFolder -> R.string.history_action_open_folder to R.drawable.ic_folder
        HistoryDetailPrimaryAction.ResendToDevice -> R.string.history_action_resend to R.drawable.ic_send
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Button(
            onClick = onPrimary,
            modifier = Modifier.weight(1f),
            contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
        ) {
            Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (supportsShare) {
            OutlinedButton(
                onClick = onShare,
                modifier = Modifier.weight(1f),
                contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
            ) {
                Icon(imageVector = Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.history_action_share), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun DetailMetaLine(
    iconRes: Int,
    label: String,
    value: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = "$label: ",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun DetailTextBody(
    content: HistoryTextContent?,
    preview: String?,
    onCopyDisplayedText: (HistoryTextContent.Readable) -> Unit,
) {
    val viewport = Modifier.fillMaxWidth().heightIn(max = 260.dp)
    if (content == null) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                text = stringResource(R.string.history_detail_loading),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // While loading, a selectable preview would make Select all silently copy a prefix.
        if (preview != null) {
            Box(modifier = viewport.verticalScroll(rememberScrollState())) { TextBlock(preview) }
        }
        return
    }
    if (content !is HistoryTextContent.Readable) {
        Text(stringResource(R.string.history_text_unavailable), color = MaterialTheme.colorScheme.error)
        return
    }
    if (content is HistoryTextContent.Partial) {
        Text(
            text = stringResource(R.string.history_text_partial_detail),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    val blocks = remember(content.text) { HistoryTextBlocks(content.text) }
    if (blocks.count == 1) {
        Box(modifier = viewport.verticalScroll(rememberScrollState())) {
            SelectionContainer { TextBlock(content.text) }
        }
        return
    }

    SelectionContainer(modifier = Modifier.withHistoryCopyAction(content, onCopyDisplayedText)) {
        LazyColumn(modifier = viewport) {
            items(blocks.count) { index ->
                TextBlock(remember(blocks, index) { blocks[index] })
            }
        }
    }
}

// Select all only covers composed lazy items. Keep range selection, but route whole-document
// requests through the same snapshot and clipboard failure handling as the detail button.
@Composable
private fun Modifier.withHistoryCopyAction(
    content: HistoryTextContent.Readable,
    onCopyDisplayedText: (HistoryTextContent.Readable) -> Unit,
): Modifier {
    val label = stringResource(
        when (content) {
            is HistoryTextContent.Complete -> R.string.history_action_copy_all
            is HistoryTextContent.Partial -> R.string.history_action_copy_partial
        },
    )
    return this
        .filterTextContextMenuComponents { it.key != TextContextMenuKeys.SelectAllKey }
        .appendTextContextMenuComponents {
            item(key = CopyDisplayedTextKey, label = label) {
                close()
                onCopyDisplayedText(content)
            }
        }
}

private object CopyDisplayedTextKey

@Composable
private fun TextBlock(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        fontFamily = FontFamily.Monospace,
    )
}

@Composable
private fun DetailImageBody(
    file: HistoryFileItem?,
    onPreview: () -> Unit,
) {
    val context = LocalContext.current
    val uriString = file?.takeIf { it.hasUsableUri }?.locationUri
    var previewBitmap by remember(uriString) {
        mutableStateOf<ImageBitmap?>(
            uriString?.let {
                HistoryThumbnailLoader.getBestCachedThumbnail(it, HistoryThumbnailLoader.DETAIL_PREVIEW_PX)
            },
        )
    }

    LaunchedEffect(uriString) {
        if (uriString != null) {
            HistoryThumbnailLoader.loadThumbnail(
                context = context,
                uriString = uriString,
                targetPx = HistoryThumbnailLoader.DETAIL_PREVIEW_PX,
            )?.let { loaded ->
                previewBitmap = loaded
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surface)
                .clickable(enabled = uriString != null, onClick = onPreview),
            contentAlignment = Alignment.Center,
        ) {
            val loaded = previewBitmap
            if (loaded != null) {
                Image(
                    bitmap = loaded,
                    contentDescription = file?.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                Icon(
                    painter = painterResource(R.drawable.ic_image),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(40.dp),
                )
            }
        }
        if (file != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = TransferFormatting.formatBytes(file.sizeBytes),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (file.uriAccess != HistoryUriAccess.PERSISTENT) {
                Text(
                    text = stringResource(R.string.history_source_expired_badge),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DetailFilesBody(
    entry: TransferHistoryEntry,
    onOpenFileItem: (HistoryFileItem) -> Unit,
) {
    val payload = entry.filesPayload
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 260.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        payload.items.forEachIndexed { index, fileItem ->
            if (index > 0) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !fileItem.isDirectory) { onOpenFileItem(fileItem) }
                    .padding(vertical = 6.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    painter = painterResource(fileIconRes(fileItem)),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fileItem.relativePath,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaText = buildString {
                        append(
                            if (fileItem.isDirectory) {
                                stringResource(R.string.history_folder_label)
                            } else {
                                TransferFormatting.formatBytes(fileItem.sizeBytes)
                            },
                        )
                        if (!fileItem.isDirectory && fileItem.uriAccess != HistoryUriAccess.PERSISTENT) {
                            append(" · ")
                            append(stringResource(R.string.history_source_expired_badge))
                        }
                    }
                    Text(
                        text = metaText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (payload.omittedItemCount > 0) {
            Text(
                text = pluralStringResource(
                    R.plurals.history_omitted_items_notice,
                    payload.omittedItemCount,
                    payload.omittedItemCount,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}
