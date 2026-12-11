package com.doraemon.windsend.ui.history

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.transfer.TransferFormatting
import java.text.NumberFormat
import java.util.Locale

private const val CARD_BORDER_ALPHA: Float = 0.65f
private const val BATCH_INLINE_PREVIEW_LIMIT: Int = 5

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HistoryItemCard(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    onPrimaryAction: (TransferHistoryEntry) -> Unit,
    onOpenDetail: (TransferHistoryEntry) -> Unit,
    onOpenSavedFolder: (TransferHistoryEntry) -> Unit,
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: (TransferHistoryEntry) -> Unit,
    onResend: (TransferHistoryEntry) -> Unit,
    onTogglePin: (TransferHistoryEntry) -> Unit,
    onRequestDelete: (TransferHistoryEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    var showMenu by remember { mutableStateOf(false) }
    var batchExpanded by remember(entry.id) { mutableStateOf(false) }

    OutlinedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = CARD_BORDER_ALPHA),
        ),
    ) {
        val primaryClick = {
            if (entry.contentType == HistoryContentType.BATCH) {
                batchExpanded = !batchExpanded
            } else {
                onPrimaryAction(entry)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = primaryClick,
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onOpenDetail(entry)
                    },
                ),
        ) {
            when (entry.contentType) {
                HistoryContentType.TEXT -> TextCardBody(
                    entry = entry,
                    peerDisplayName = peerDisplayName,
                    showMenu = showMenu,
                    onShowMenuChanged = { showMenu = it },
                    onOpenDetail = { onOpenDetail(entry) },
                    onPrimaryAction = { onPrimaryAction(entry) },
                    onShare = { onShare(entry) },
                    onResend = { onResend(entry) },
                    onTogglePin = { onTogglePin(entry) },
                    onRequestDelete = { onRequestDelete(entry) },
                )

                HistoryContentType.IMAGE -> ImageCardBody(
                    entry = entry,
                    peerDisplayName = peerDisplayName,
                    showMenu = showMenu,
                    onShowMenuChanged = { showMenu = it },
                    onOpenDetail = { onOpenDetail(entry) },
                    onPrimaryAction = { onPrimaryAction(entry) },
                    onShare = { onShare(entry) },
                    onResend = { onResend(entry) },
                    onTogglePin = { onTogglePin(entry) },
                    onRequestDelete = { onRequestDelete(entry) },
                )

                HistoryContentType.FILE -> SingleFileCardBody(
                    entry = entry,
                    peerDisplayName = peerDisplayName,
                    showMenu = showMenu,
                    onShowMenuChanged = { showMenu = it },
                    onOpenDetail = { onOpenDetail(entry) },
                    onPrimaryAction = { onPrimaryAction(entry) },
                    onShare = { onShare(entry) },
                    onResend = { onResend(entry) },
                    onTogglePin = { onTogglePin(entry) },
                    onRequestDelete = { onRequestDelete(entry) },
                )

                HistoryContentType.BATCH -> BatchCardBody(
                    entry = entry,
                    peerDisplayName = peerDisplayName,
                    expanded = batchExpanded,
                    showMenu = showMenu,
                    onShowMenuChanged = { showMenu = it },
                    onOpenDetail = { onOpenDetail(entry) },
                    onOpenSavedFolder = { onOpenSavedFolder(entry) },
                    onOpenFileItem = onOpenFileItem,
                    onShare = { onShare(entry) },
                    onResend = { onResend(entry) },
                    onTogglePin = { onTogglePin(entry) },
                    onRequestDelete = { onRequestDelete(entry) },
                )
            }
        }
    }
}

@Composable
private fun TextCardBody(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    showMenu: Boolean,
    onShowMenuChanged: (Boolean) -> Unit,
    onOpenDetail: () -> Unit,
    onPrimaryAction: () -> Unit,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    Column(modifier = Modifier.padding(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_description),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                val charCount = entry.textCharCount ?: entry.textPreview?.length ?: 0
                val titleText = if (charCount > 0) {
                    val formatted = remember(charCount) { NumberFormat.getIntegerInstance().format(charCount) }
                    "${stringResource(R.string.history_type_text)} · ${pluralStringResource(R.plurals.history_char_count, charCount, formatted)}"
                } else {
                    stringResource(R.string.history_type_text)
                }
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                MetadataRow(entry = entry, peerDisplayName = peerDisplayName)
            }
            CardTrailingControls(
                entry = entry,
                showMenu = showMenu,
                onShowMenuChanged = onShowMenuChanged,
                onOpenDetail = onOpenDetail,
                onPrimaryAction = onPrimaryAction,
                onShare = onShare,
                onResend = onResend,
                onTogglePin = onTogglePin,
                onRequestDelete = onRequestDelete,
            )
        }
        Spacer(modifier = Modifier.height(10.dp))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                width = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
            ),
        ) {
            Text(
                text = entry.textPreview.orEmpty().ifBlank { stringResource(R.string.device_copy_empty_text) },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.88f),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            )
        }
    }
}

@Composable
private fun ImageCardBody(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    showMenu: Boolean,
    onShowMenuChanged: (Boolean) -> Unit,
    onOpenDetail: () -> Unit,
    onPrimaryAction: () -> Unit,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val file = entry.filesPayload.firstItem
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HistoryThumbnailBox(
            file = file,
            modifier = Modifier.size(60.dp),
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file?.name ?: stringResource(R.string.history_type_image),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = TransferFormatting.formatBytes(entry.dataSizeBytes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            MetadataRow(entry = entry, peerDisplayName = peerDisplayName)
        }
        CardTrailingControls(
            entry = entry,
            showMenu = showMenu,
            onShowMenuChanged = onShowMenuChanged,
            onOpenDetail = onOpenDetail,
            onPrimaryAction = onPrimaryAction,
            onShare = onShare,
            onResend = onResend,
            onTogglePin = onTogglePin,
            onRequestDelete = onRequestDelete,
        )
    }
}

@Composable
private fun SingleFileCardBody(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    showMenu: Boolean,
    onShowMenuChanged: (Boolean) -> Unit,
    onOpenDetail: () -> Unit,
    onPrimaryAction: () -> Unit,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val file = entry.filesPayload.firstItem
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painter = painterResource(fileIconRes(file)),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(26.dp),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = file?.name ?: stringResource(R.string.history_type_file),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            val extSuffix = file?.extension?.takeIf { it.isNotEmpty() }?.uppercase(Locale.ROOT)
            val subtitle = if (extSuffix != null) {
                "$extSuffix · ${TransferFormatting.formatBytes(entry.dataSizeBytes)}"
            } else {
                TransferFormatting.formatBytes(entry.dataSizeBytes)
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            MetadataRow(entry = entry, peerDisplayName = peerDisplayName)
        }
        CardTrailingControls(
            entry = entry,
            showMenu = showMenu,
            onShowMenuChanged = onShowMenuChanged,
            onOpenDetail = onOpenDetail,
            onPrimaryAction = onPrimaryAction,
            onShare = onShare,
            onResend = onResend,
            onTogglePin = onTogglePin,
            onRequestDelete = onRequestDelete,
        )
    }
}

@Composable
private fun BatchCardBody(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
    expanded: Boolean,
    showMenu: Boolean,
    onShowMenuChanged: (Boolean) -> Unit,
    onOpenDetail: () -> Unit,
    onOpenSavedFolder: () -> Unit,
    onOpenFileItem: (HistoryFileItem) -> Unit,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    val resources = LocalResources.current
    val payload = entry.filesPayload
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "historyBatchChevron",
    )

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(
                        if (payload.imagesOnly) R.drawable.ic_image else R.drawable.ic_folder,
                    ),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(24.dp),
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = formatBatchSummary(resources, payload),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = TransferFormatting.formatBytes(entry.dataSizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                MetadataRow(entry = entry, peerDisplayName = peerDisplayName)
            }
            Icon(
                painter = painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(22.dp)
                    .graphicsLayer { rotationZ = chevronRotation },
            )
            CardTrailingControls(
                entry = entry,
                showMenu = showMenu,
                onShowMenuChanged = onShowMenuChanged,
                onOpenDetail = onOpenDetail,
                onPrimaryAction = onOpenDetail,
                onOpenSavedFolder = onOpenSavedFolder,
                onShare = onShare,
                onResend = onResend,
                onTogglePin = onTogglePin,
                onRequestDelete = onRequestDelete,
            )
        }

        AnimatedVisibility(visible = expanded && payload.items.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
            ) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(modifier = Modifier.height(8.dp))
                payload.items.take(BATCH_INLINE_PREVIEW_LIMIT).forEach { fileItem ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !fileItem.isDirectory) { onOpenFileItem(fileItem) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            painter = painterResource(fileIconRes(fileItem)),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = fileItem.relativePath,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (fileItem.isDirectory) {
                                stringResource(R.string.history_folder_label)
                            } else {
                                TransferFormatting.formatBytes(fileItem.sizeBytes)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val totalListed = payload.totalFileCount + payload.totalDirectoryCount
                if (totalListed > BATCH_INLINE_PREVIEW_LIMIT) {
                    TextButton(
                        onClick = onOpenDetail,
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(pluralStringResource(R.plurals.history_action_view_all_items, totalListed, totalListed))
                    }
                }
            }
        }
    }
}
