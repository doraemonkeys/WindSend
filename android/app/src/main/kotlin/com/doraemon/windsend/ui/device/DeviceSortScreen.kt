package com.doraemon.windsend.ui.device

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import kotlinx.coroutines.launch

internal data class VisibleDragSlot(
    val index: Int,
    val offsetPx: Int,
    val sizePx: Int,
)

/**
 * Pure-JVM midpoint-crossing calculator deciding whether a dragged item should swap with an
 * adjacent slot. Returns the new target index or `null` when no threshold has been crossed.
 */
internal fun computeDragSwapTargetIndex(
    currentIndex: Int,
    dragOffsetYPx: Float,
    visibleSlots: List<VisibleDragSlot>,
    itemCount: Int,
): Int? {
    if (currentIndex !in 0 until itemCount || itemCount <= 1) return null
    val currentSlot = visibleSlots.firstOrNull { it.index == currentIndex } ?: return null
    val draggedCenterY = currentSlot.offsetPx + currentSlot.sizePx / 2f + dragOffsetYPx

    if (dragOffsetYPx > 0f && currentIndex < itemCount - 1) {
        val nextSlot = visibleSlots.firstOrNull { it.index == currentIndex + 1 }
        if (nextSlot != null && draggedCenterY > nextSlot.offsetPx + nextSlot.sizePx / 2f) {
            return nextSlot.index
        }
    } else if (dragOffsetYPx < 0f && currentIndex > 0) {
        val prevSlot = visibleSlots.firstOrNull { it.index == currentIndex - 1 }
        if (prevSlot != null && draggedCenterY < prevSlot.offsetPx + prevSlot.sizePx / 2f) {
            return prevSlot.index
        }
    }
    return null
}

/**
 * Preserves an in-progress user drag order when [latestDevices] emits property updates (such as
 * background LAN IP healing), while dropping removed IDs and appending newly added ones.
 */
internal fun reconcileOrderedDeviceIds(
    currentOrder: List<String>,
    latestDevices: List<DeviceProfile>,
): List<String> {
    val latestIds = latestDevices.mapTo(LinkedHashSet(latestDevices.size)) { it.id }
    val reconciled = ArrayList<String>(latestDevices.size)
    val seen = HashSet<String>(latestDevices.size)
    for (id in currentOrder) {
        if (id in latestIds && seen.add(id)) {
            reconciled.add(id)
        }
    }
    for (device in latestDevices) {
        if (seen.add(device.id)) {
            reconciled.add(device.id)
        }
    }
    return reconciled
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSortScreen(
    devices: List<DeviceProfile>,
    onBack: () -> Unit,
    onConfirmOrder: (List<String>) -> Unit,
) {
    val orderedIds = remember { mutableStateListOf<String>().apply { addAll(devices.map { it.id }) } }
    LaunchedEffect(devices) {
        val reconciled = reconcileOrderedDeviceIds(orderedIds, devices)
        if (reconciled != orderedIds) {
            orderedIds.clear()
            orderedIds.addAll(reconciled)
        }
    }
    val devicesById = remember(devices) { devices.associateBy { it.id } }
    val ordered = orderedIds.mapNotNull { devicesById[it] }
    val listState = rememberLazyListState()
    val haptic = LocalHapticFeedback.current
    val layoutDirection = LocalLayoutDirection.current
    val scope = rememberCoroutineScope()

    var draggingDeviceId by remember { mutableStateOf<String?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    fun beginDrag(deviceId: String) {
        draggingDeviceId = deviceId
        dragOffsetY = 0f
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    fun endDrag() {
        draggingDeviceId = null
        dragOffsetY = 0f
    }

    fun onDragDelta(deltaY: Float) {
        val activeId = draggingDeviceId ?: return
        dragOffsetY += deltaY

        val currentIndex = orderedIds.indexOf(activeId)
        if (currentIndex < 0) return

        val layoutInfo = listState.layoutInfo
        val visibleItems: List<LazyListItemInfo> = layoutInfo.visibleItemsInfo
        val visibleSlots = visibleItems.map { VisibleDragSlot(it.index, it.offset, it.size) }
        val targetIndex = computeDragSwapTargetIndex(
            currentIndex = currentIndex,
            dragOffsetYPx = dragOffsetY,
            visibleSlots = visibleSlots,
            itemCount = orderedIds.size,
        )
        if (targetIndex != null) {
            val currentSlot = visibleSlots.firstOrNull { it.index == currentIndex }
            val targetSlot = visibleSlots.firstOrNull { it.index == targetIndex }
            val moved = orderedIds.removeAt(currentIndex)
            orderedIds.add(targetIndex, moved)
            if (currentSlot != null && targetSlot != null) {
                // Compensate for the layout slot shift so the dragged card stays glued to the finger.
                dragOffsetY -= (targetSlot.offsetPx - currentSlot.offsetPx).toFloat()
            }
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }

        // Gently auto-scroll when dragging near the top or bottom edge of long device lists.
        val activeSlot = visibleItems.firstOrNull { it.index == orderedIds.indexOf(activeId) }
        if (activeSlot != null) {
            val draggedTop = activeSlot.offset + dragOffsetY
            val draggedBottom = draggedTop + activeSlot.size
            val overscroll = when {
                draggedBottom > layoutInfo.viewportEndOffset - EDGE_SCROLL_THRESHOLD_PX -> EDGE_SCROLL_STEP_PX
                draggedTop < layoutInfo.viewportStartOffset + EDGE_SCROLL_THRESHOLD_PX -> -EDGE_SCROLL_STEP_PX
                else -> 0f
            }
            if (overscroll != 0f) {
                scope.launch { listState.scrollBy(overscroll) }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.device_sort_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            onConfirmOrder(orderedIds.toList())
                            onBack()
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = stringResource(R.string.common_save),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection)),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .fillMaxSize(),
            ) {
                Text(
                    text = stringResource(R.string.device_sort_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = 16.dp + innerPadding.calculateBottomPadding(),
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                itemsIndexed(items = ordered, key = { _, item -> item.id }) { index, device ->
                    val isDragging = draggingDeviceId == device.id
                    val elevation by animateDpAsState(
                        targetValue = if (isDragging) 10.dp else 1.dp,
                        label = "sortCardElevation",
                    )
                    val dragHandleDesc = stringResource(R.string.device_sort_drag_handle)

                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(if (isDragging) Modifier else Modifier.animateItem())
                            .zIndex(if (isDragging) 1f else 0f)
                            .graphicsLayer {
                                if (isDragging) {
                                    translationY = dragOffsetY
                                    scaleX = DRAG_SCALE
                                    scaleY = DRAG_SCALE
                                }
                            }
                            .pointerInput(device.id) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = { beginDrag(device.id) },
                                    onDragEnd = ::endDrag,
                                    onDragCancel = ::endDrag,
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        onDragDelta(dragAmount.y)
                                    },
                                )
                            },
                        elevation = CardDefaults.cardElevation(defaultElevation = elevation),
                        colors = if (isDragging) {
                            CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            )
                        } else {
                            CardDefaults.cardColors()
                        },
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (device.isRelayOnly) R.drawable.ic_cloud else R.drawable.ic_computer,
                                ),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = device.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = device.displayAuthority,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                enabled = index > 0 && draggingDeviceId == null,
                                onClick = {
                                    val moved = orderedIds.removeAt(index)
                                    orderedIds.add(index - 1, moved)
                                },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_arrow_upward),
                                    contentDescription = stringResource(R.string.device_sort_move_up),
                                )
                            }
                            IconButton(
                                enabled = index < orderedIds.lastIndex && draggingDeviceId == null,
                                onClick = {
                                    val moved = orderedIds.removeAt(index)
                                    orderedIds.add(index + 1, moved)
                                },
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_arrow_downward),
                                    contentDescription = stringResource(R.string.device_sort_move_down),
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .semantics { contentDescription = dragHandleDesc }
                                    .pointerInput(device.id) {
                                        detectDragGestures(
                                            onDragStart = { beginDrag(device.id) },
                                            onDragEnd = ::endDrag,
                                            onDragCancel = ::endDrag,
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                onDragDelta(dragAmount.y)
                                            },
                                        )
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_drag_handle),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
}

private const val DRAG_SCALE: Float = 1.02f
private const val EDGE_SCROLL_THRESHOLD_PX: Float = 96f
private const val EDGE_SCROLL_STEP_PX: Float = 18f
