package com.doraemon.windsend.ui.sync

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.sync.CatchUpReceipt
import com.doraemon.windsend.sync.ClipboardSyncTimelineItem
import com.doraemon.windsend.sync.RemoteClipboardApplyOutcome
import com.doraemon.windsend.sync.SyncEventOrigin
import com.doraemon.windsend.ui.history.InlineModalFeedback
import com.doraemon.windsend.ui.history.InlineModalFeedbackBanner

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClipboardSyncEventBubble(
    item: ClipboardSyncTimelineItem.EventItem,
    receipt: CatchUpReceipt?,
    onCopy: () -> Unit,
    onSaveImage: () -> Unit,
    onPreviewImage: () -> Unit,
    onDelete: () -> Unit,
) {
    val resources = LocalResources.current
    val haptic = LocalHapticFeedback.current
    var expanded by remember(item.id) { mutableStateOf(false) }
    var showActionSheet by remember(item.id) { mutableStateOf(false) }

    val isOutgoing = item.isOutgoing
    val bubbleColor = if (isOutgoing) {
        MaterialTheme.colorScheme.primaryContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val bubbleContentColor = if (isOutgoing) {
        MaterialTheme.colorScheme.onPrimaryContainer
    } else {
        MaterialTheme.colorScheme.onSurface
    }
    val bubbleShape = RoundedCornerShape(
        topStart = 20.dp,
        topEnd = 20.dp,
        bottomStart = if (isOutgoing) 20.dp else 4.dp,
        bottomEnd = if (isOutgoing) 4.dp else 20.dp,
    )

    val plainText = item.previewPlainText
    val isLongText = remember(plainText) {
        plainText != null && (plainText.length > TEXT_COLLAPSE_CHAR_THRESHOLD || plainText.count { it == '\n' } >= TEXT_COLLAPSE_MAX_LINES)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = if (isOutgoing) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Bottom,
        ) {
            if (!isOutgoing) {
                BubbleAvatar(
                    iconRes = R.drawable.ic_computer,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                )
                Spacer(modifier = Modifier.width(8.dp))
            }

            Surface(
                shape = bubbleShape,
                color = bubbleColor,
                contentColor = bubbleContentColor,
                tonalElevation = if (isOutgoing) 0.dp else 1.dp,
                modifier = Modifier
                    .widthIn(max = BUBBLE_MAX_WIDTH_DP)
                    .clip(bubbleShape)
                    .combinedClickable(
                        onClick = {
                            when {
                                item.isImage && item.payload is ClipboardPayload.ImagePng -> onPreviewImage()
                                isLongText -> expanded = !expanded
                            }
                        },
                        onLongClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            showActionSheet = true
                        },
                    ),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (item.isImage) {
                        ImageBubbleContent(
                            item = item,
                            contentColor = bubbleContentColor,
                        )
                    } else if (plainText != null) {
                        Text(
                            text = plainText,
                            style = MaterialTheme.typography.bodyLarge,
                            color = bubbleContentColor,
                            maxLines = if (expanded) Int.MAX_VALUE else TEXT_COLLAPSE_MAX_LINES,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (isLongText) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = stringResource(
                                    if (expanded) R.string.sync_show_less else R.string.sync_read_more,
                                ),
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }

            if (isOutgoing) {
                Spacer(modifier = Modifier.width(8.dp))
                BubbleAvatar(
                    iconRes = R.drawable.ic_smartphone,
                    containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                    contentColor = MaterialTheme.colorScheme.primary,
                )
            }
        }

        val outcome = (item.origin as? SyncEventOrigin.Remote)?.outcome
        if (outcome is RemoteClipboardApplyOutcome.Failed || outcome == RemoteClipboardApplyOutcome.Skipped) {
            val failure = outcome as? RemoteClipboardApplyOutcome.Failed
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = if (failure == null) stringResource(R.string.sync_clipboard_unchanged)
                    else failure.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.sync_apply_failed),
                style = MaterialTheme.typography.labelSmall,
                color = if (failure == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(
                    start = if (isOutgoing) 0.dp else AVATAR_OFFSET_DP,
                    end = if (isOutgoing) AVATAR_OFFSET_DP else 0.dp,
                ),
            )
        }

        Spacer(modifier = Modifier.height(3.dp))
        Row(
            modifier = Modifier.padding(
                start = if (isOutgoing) 0.dp else AVATAR_OFFSET_DP,
                end = if (isOutgoing) AVATAR_OFFSET_DP else 0.dp,
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (receipt != null) {
                CatchUpLabel(receipt, Modifier.weight(1f, fill = false))
            }
            val metadata = buildString {
                append(ClipboardSyncFormatting.formatClockTime(resources, item.createdAtEpochMs))
                if (receipt == null) append(" · ${ClipboardSyncFormatting.formatSourceLabel(resources, item.origin)}")
                append(" · #${item.eventId}")
            }
            Text(
                text = metadata,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.hasHtml) {
                Icon(
                    painter = painterResource(R.drawable.ic_code),
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showActionSheet) {
        BubbleActionBottomSheet(
            item = item,
            onCopy = {
                showActionSheet = false
                onCopy()
            },
            onSaveImage = {
                showActionSheet = false
                onSaveImage()
            },
            onDelete = {
                showActionSheet = false
                onDelete()
            },
            onDismiss = { showActionSheet = false },
        )
    }
}

@Composable
private fun CatchUpLabel(receipt: CatchUpReceipt, modifier: Modifier = Modifier) {
    val icon: Painter
    val color: Color
    val label: Int
    when (receipt) {
        CatchUpReceipt.PENDING -> {
            icon = painterResource(R.drawable.ic_sync)
            color = MaterialTheme.colorScheme.onSurfaceVariant
            label = R.string.sync_catch_up_pending
        }
        CatchUpReceipt.CONFIRMED -> {
            icon = rememberVectorPainter(Icons.Outlined.Check)
            color = MaterialTheme.colorScheme.primary
            label = R.string.sync_catch_up_confirmed
        }
        CatchUpReceipt.UNCONFIRMED -> {
            icon = rememberVectorPainter(Icons.Outlined.Warning)
            color = MaterialTheme.colorScheme.error
            label = R.string.sync_catch_up_unconfirmed
        }
    }
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp), tint = color)
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = color)
    }
}

@Composable
private fun BubbleAvatar(
    iconRes: Int,
    containerColor: Color,
    contentColor: Color,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun ImageBubbleContent(
    item: ClipboardSyncTimelineItem.EventItem,
    contentColor: Color,
) {
    val resources = LocalResources.current
    val imagePayload = item.payload as? ClipboardPayload.ImagePng
    var thumbnail by remember(item.id, imagePayload != null) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(item.id, imagePayload) {
        thumbnail = imagePayload?.let { decodeSyncImageBitmap(it.bytes, BUBBLE_THUMB_MAX_PX) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        when {
            thumbnail != null -> Image(
                bitmap = thumbnail!!,
                contentDescription = stringResource(R.string.history_type_image),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 220.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )

            item.imageEvictedFromMemory || imagePayload == null -> Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_image),
                    contentDescription = null,
                    tint = contentColor.copy(alpha = 0.72f),
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = stringResource(R.string.sync_image_evicted_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.78f),
                )
            }

            else -> Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.4f)),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
        Text(
            text = ClipboardSyncFormatting.formatImageSizeKb(resources, item.byteSize),
            style = MaterialTheme.typography.labelSmall,
            color = contentColor.copy(alpha = 0.78f),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BubbleActionBottomSheet(
    item: ClipboardSyncTimelineItem.EventItem,
    onCopy: () -> Unit,
    onSaveImage: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(modifier = Modifier.padding(bottom = 16.dp)) {
            if (item.payload != null) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.sync_action_copy_to_clipboard)) },
                    leadingContent = {
                        Icon(painter = painterResource(R.drawable.ic_content_copy), contentDescription = null)
                    },
                    modifier = Modifier.combinedClickable(onClick = onCopy),
                )
            }
            if (item.payload is ClipboardPayload.ImagePng) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.sync_action_save_image)) },
                    leadingContent = {
                        Icon(painter = painterResource(R.drawable.ic_download), contentDescription = null)
                    },
                    modifier = Modifier.combinedClickable(onClick = onSaveImage),
                )
            }
            ListItem(
                headlineContent = {
                    Text(
                        text = stringResource(R.string.sync_action_delete_bubble),
                        color = MaterialTheme.colorScheme.error,
                    )
                },
                leadingContent = {
                    Icon(
                        imageVector = Icons.Outlined.Delete,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                    )
                },
                modifier = Modifier.combinedClickable(onClick = onDelete),
            )
        }
    }
}

@Composable
internal fun ClipboardSyncStatusPill(
    item: ClipboardSyncTimelineItem.StatusItem,
    deviceName: String,
    onOpenDiagnostics: (String) -> Unit,
) {
    val resources = LocalResources.current
    val message = ClipboardSyncFormatting.formatStatusNotice(resources, item, deviceName)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                val diagOpId = item.diagnosticOpId
                if (!diagOpId.isNullOrBlank()) {
                    TextButton(
                        onClick = { onOpenDiagnostics(diagOpId) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.heightIn(min = 30.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.feedback_action_diagnostics),
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun ClipboardSyncImagePreviewDialog(
    item: ClipboardSyncTimelineItem.EventItem,
    inlineFeedback: InlineModalFeedback?,
    onDismissInlineFeedback: () -> Unit,
    onCopyImage: () -> Unit,
    onSaveImage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    val imagePayload = item.payload as? ClipboardPayload.ImagePng
    var bitmap by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(item.id) { mutableStateOf(true) }
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(item.id, imagePayload) {
        loading = true
        bitmap = imagePayload?.let { decodeSyncImageBitmap(it.bytes, FULL_PREVIEW_MAX_PX) }
        loading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(item.id) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = nextScale
                            offset = if (nextScale > 1f) offset + pan else Offset.Zero
                        }
                    }
                    .pointerInput(item.id) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.2f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    loading -> CircularProgressIndicator(color = Color.White)
                    bitmap != null -> Image(
                        bitmap = bitmap!!,
                        contentDescription = stringResource(R.string.history_type_image),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                    )

                    else -> Text(
                        text = stringResource(R.string.sync_image_evicted_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.85f),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .background(Color.Black.copy(alpha = 0.55f))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.common_close),
                        tint = Color.White,
                    )
                }
                Text(
                    text = ClipboardSyncFormatting.formatImageSizeKb(resources, item.byteSize),
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                val ready = !loading && bitmap != null
                val tint = Color.White.copy(alpha = if (ready) 1f else 0.35f)
                IconButton(onClick = onCopyImage, enabled = ready) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_copy),
                        contentDescription = stringResource(R.string.sync_action_copy_to_clipboard),
                        tint = tint,
                    )
                }
                IconButton(onClick = onSaveImage, enabled = ready) {
                    Icon(
                        painter = painterResource(R.drawable.ic_download),
                        contentDescription = stringResource(R.string.sync_action_save_image),
                        tint = tint,
                    )
                }
            }

            InlineModalFeedbackBanner(
                feedback = inlineFeedback,
                onDismiss = onDismissInlineFeedback,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 64.dp, start = 20.dp, end = 20.dp),
            )
        }
    }
}

private const val TEXT_COLLAPSE_CHAR_THRESHOLD: Int = 300
private const val TEXT_COLLAPSE_MAX_LINES: Int = 10
private const val BUBBLE_THUMB_MAX_PX: Int = 720
private const val FULL_PREVIEW_MAX_PX: Int = 2048
private val BUBBLE_MAX_WIDTH_DP = 296.dp
private val AVATAR_OFFSET_DP = 36.dp
