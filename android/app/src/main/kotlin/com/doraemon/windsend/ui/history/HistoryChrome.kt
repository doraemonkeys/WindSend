package com.doraemon.windsend.ui.history

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryContentType
import com.doraemon.windsend.history.HistoryDirection
import com.doraemon.windsend.history.HistoryDirectionFilter
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryPeerOption
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.history.TransferHistoryEntry
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistoryTopBar(
    searchActive: Boolean,
    rawSearchQuery: String,
    searchFocusRequester: FocusRequester,
    onSearchQueryChange: (String) -> Unit,
    onEnterSearch: () -> Unit,
    onExitSearch: () -> Unit,
    onBack: () -> Unit,
    onRequestCleanup: () -> Unit,
    onRequestClear: () -> Unit,
) {
    var showTopMenu by remember { mutableStateOf(false) }

    TopAppBar(
        title = {
            if (searchActive) {
                BasicTextField(
                    value = rawSearchQuery,
                    onValueChange = onSearchQueryChange,
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(searchFocusRequester),
                    decorationBox = { innerField ->
                        Box(contentAlignment = Alignment.CenterStart) {
                            if (rawSearchQuery.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.history_search_placeholder),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            innerField()
                        }
                    },
                )
            } else {
                Text(stringResource(R.string.history_title))
            }
        },
        navigationIcon = {
            IconButton(onClick = { if (searchActive) onExitSearch() else onBack() }) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.common_back),
                )
            }
        },
        actions = {
            if (searchActive) {
                if (rawSearchQuery.isNotEmpty()) {
                    IconButton(onClick = { onSearchQueryChange("") }) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.common_clear),
                        )
                    }
                }
            } else {
                IconButton(onClick = onEnterSearch) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = stringResource(R.string.history_search),
                    )
                }
                Box {
                    IconButton(onClick = { showTopMenu = true }) {
                        Icon(
                            imageVector = Icons.Outlined.MoreVert,
                            contentDescription = stringResource(R.string.history_more_actions),
                        )
                    }
                    DropdownMenu(
                        expanded = showTopMenu,
                        onDismissRequest = { showTopMenu = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.history_menu_cleanup)) },
                            leadingIcon = {
                                Icon(painterResource(R.drawable.ic_cleaning_services), contentDescription = null)
                            },
                            onClick = {
                                showTopMenu = false
                                onRequestCleanup()
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.history_menu_clear),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete_sweep),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                showTopMenu = false
                                onRequestClear()
                            },
                        )
                    }
                }
            }
        },
    )
}

@Composable
internal fun HistoryFilterBar(
    directionFilter: HistoryDirectionFilter,
    peerFilterId: String?,
    distinctPeers: List<HistoryPeerOption>,
    devicesById: Map<String, DeviceProfile>,
    onDirectionFilterChange: (HistoryDirectionFilter) -> Unit,
    onPeerFilterChange: (String?) -> Unit,
    onResetBarFilters: () -> Unit,
) {
    var showDeviceFilterMenu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HistoryDirectionFilter.entries.forEach { option ->
            val labelRes = when (option) {
                HistoryDirectionFilter.ALL -> R.string.history_filter_all
                HistoryDirectionFilter.OUTGOING -> R.string.history_filter_sent
                HistoryDirectionFilter.INCOMING -> R.string.history_filter_received
            }
            FilterChip(
                selected = directionFilter == option,
                onClick = { onDirectionFilterChange(option) },
                leadingIcon = when (option) {
                    HistoryDirectionFilter.OUTGOING -> {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_upward),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    HistoryDirectionFilter.INCOMING -> {
                        {
                            Icon(
                                painter = painterResource(R.drawable.ic_arrow_downward),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }

                    HistoryDirectionFilter.ALL -> null
                },
                label = { Text(stringResource(labelRes)) },
            )
        }

        if (distinctPeers.isNotEmpty()) {
            Box {
                val selectedPeerLabel = peerFilterId?.let { id ->
                    distinctPeers.firstOrNull { it.deviceId == id }?.resolveDisplayName(devicesById)
                        ?: devicesById[id]?.name
                        ?: id
                } ?: stringResource(R.string.history_filter_device_all)
                FilterChip(
                    selected = peerFilterId != null,
                    onClick = { showDeviceFilterMenu = true },
                    leadingIcon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_devices),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    label = {
                        Text(
                            text = selectedPeerLabel,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                )
                DropdownMenu(
                    expanded = showDeviceFilterMenu,
                    onDismissRequest = { showDeviceFilterMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.history_filter_device_all)) },
                        onClick = {
                            showDeviceFilterMenu = false
                            onPeerFilterChange(null)
                        },
                    )
                    HorizontalDivider()
                    distinctPeers.forEach { peer ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = peer.resolveDisplayName(devicesById),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            onClick = {
                                showDeviceFilterMenu = false
                                onPeerFilterChange(peer.deviceId)
                            },
                        )
                    }
                }
            }
        }

        if (directionFilter != HistoryDirectionFilter.ALL || peerFilterId != null) {
            IconButton(
                onClick = onResetBarFilters,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.history_filter_reset),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun PinnedSectionHeader(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(durationMillis = 180),
        label = "pinnedSectionChevron",
    )
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Row(
            modifier = Modifier
                .centeredMaxContentWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_push_pin),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.history_section_pinned, count),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Icon(
                painter = painterResource(R.drawable.ic_expand_more),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(20.dp)
                    .graphicsLayer { rotationZ = rotation },
            )
        }
    }
}

@Composable
internal fun DateSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .centeredMaxContentWidth()
                .padding(start = 6.dp, top = 8.dp, bottom = 2.dp),
        )
    }
}

@Composable
internal fun HistoryEmptyCanvas(
    filtered: Boolean,
    onResetFilters: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(if (filtered) R.drawable.ic_filter_list_off else R.drawable.ic_history),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.6f),
            modifier = Modifier.size(56.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(if (filtered) R.string.history_filtered_empty_title else R.string.history_empty_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(if (filtered) R.string.history_filtered_empty_body else R.string.history_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        if (filtered) {
            Spacer(modifier = Modifier.height(20.dp))
            OutlinedButton(onClick = onResetFilters) {
                Text(stringResource(R.string.history_filter_reset))
            }
        }
    }
}

@Composable
internal fun HistoryErrorCanvas(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_history),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.7f),
            modifier = Modifier.size(56.dp),
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.history_load_failed_title),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.history_load_failed_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(onClick = onRetry) {
            Text(stringResource(R.string.common_retry))
        }
    }
}

@Composable
internal fun HistoryThumbnailBox(
    file: HistoryFileItem?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val uriString = file?.takeIf { it.hasUsableUri }?.locationUri
    var bitmap by remember(uriString) {
        mutableStateOf<ImageBitmap?>(
            uriString?.let { HistoryThumbnailLoader.getCachedThumbnail(it, HistoryThumbnailLoader.DEFAULT_THUMB_PX) },
        )
    }

    LaunchedEffect(uriString) {
        if (uriString != null && bitmap == null) {
            bitmap = HistoryThumbnailLoader.loadThumbnail(
                context = context,
                uriString = uriString,
                targetPx = HistoryThumbnailLoader.DEFAULT_THUMB_PX,
            )
        }
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)),
        contentAlignment = Alignment.Center,
    ) {
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded,
                contentDescription = file?.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                painter = painterResource(R.drawable.ic_image),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@Composable
internal fun MetadataRow(
    entry: TransferHistoryEntry,
    peerDisplayName: String,
) {
    val isOutgoing = entry.direction == HistoryDirection.OUTGOING
    val directionTint = if (isOutgoing) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = formatHistoryTime(entry.createdAtEpochMs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = "·",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            painter = painterResource(
                if (isOutgoing) R.drawable.ic_arrow_upward else R.drawable.ic_arrow_downward,
            ),
            contentDescription = null,
            tint = directionTint,
            modifier = Modifier.size(13.dp),
        )
        Text(
            text = peerDisplayName,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun CardTrailingControls(
    entry: TransferHistoryEntry,
    showMenu: Boolean,
    onShowMenuChanged: (Boolean) -> Unit,
    onOpenDetail: () -> Unit,
    onPrimaryAction: () -> Unit,
    onOpenSavedFolder: (() -> Unit)? = null,
    onShare: () -> Unit,
    onResend: () -> Unit,
    onTogglePin: () -> Unit,
    onRequestDelete: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = onTogglePin,
            modifier = Modifier.size(40.dp),
        ) {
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
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
                },
                modifier = Modifier.size(18.dp),
            )
        }
        Box {
            IconButton(
                onClick = { onShowMenuChanged(true) },
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.history_more_actions),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { onShowMenuChanged(false) },
            ) {
                val primaryLabelRes = when (entry.contentType) {
                    HistoryContentType.TEXT -> R.string.history_action_copy
                    HistoryContentType.IMAGE -> R.string.history_action_preview
                    HistoryContentType.FILE -> R.string.history_action_open
                    HistoryContentType.BATCH -> R.string.history_action_details
                }
                val primaryIconRes = when (entry.contentType) {
                    HistoryContentType.TEXT -> R.drawable.ic_content_copy
                    HistoryContentType.IMAGE -> R.drawable.ic_image
                    HistoryContentType.FILE -> R.drawable.ic_open_in_new
                    HistoryContentType.BATCH -> R.drawable.ic_description
                }
                DropdownMenuItem(
                    text = { Text(stringResource(primaryLabelRes)) },
                    leadingIcon = { Icon(painterResource(primaryIconRes), contentDescription = null) },
                    onClick = {
                        onShowMenuChanged(false)
                        onPrimaryAction()
                    },
                )
                if (entry.contentType != HistoryContentType.BATCH) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.history_action_details)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_description), contentDescription = null) },
                        onClick = {
                            onShowMenuChanged(false)
                            onOpenDetail()
                        },
                    )
                }
                if (HistoryActionPolicy.supportsOpenSavedFolder(entry) && onOpenSavedFolder != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.history_action_open_folder)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_folder), contentDescription = null) },
                        onClick = {
                            onShowMenuChanged(false)
                            onOpenSavedFolder()
                        },
                    )
                }
                if (HistoryActionPolicy.supportsSystemShare(entry)) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.history_action_share)) },
                        leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                        onClick = {
                            onShowMenuChanged(false)
                            onShare()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.history_action_resend)) },
                    leadingIcon = { Icon(painterResource(R.drawable.ic_send), contentDescription = null) },
                    onClick = {
                        onShowMenuChanged(false)
                        onResend()
                    },
                )
                DropdownMenuItem(
                    text = {
                        Text(
                            stringResource(
                                if (entry.isPinned) R.string.history_action_unpin else R.string.history_action_pin,
                            ),
                        )
                    },
                    leadingIcon = {
                        Icon(
                            painterResource(
                                if (entry.isPinned) R.drawable.ic_push_pin else R.drawable.ic_push_pin_outlined,
                            ),
                            contentDescription = null,
                        )
                    },
                    onClick = {
                        onShowMenuChanged(false)
                        onTogglePin()
                    },
                )
                HorizontalDivider()
                DropdownMenuItem(
                    text = {
                        Text(
                            text = stringResource(R.string.history_action_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    },
                    onClick = {
                        onShowMenuChanged(false)
                        onRequestDelete()
                    },
                )
            }
        }
    }
}
