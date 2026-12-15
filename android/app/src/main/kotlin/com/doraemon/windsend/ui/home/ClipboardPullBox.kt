package com.doraemon.windsend.ui.home

import android.view.MotionEvent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.motionEventSpy
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile

private val TriggerDistance = 96.dp
private val SwappingDistance = 64.dp

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun ClipboardPullBox(
    target: DeviceProfile,
    runningAction: HomeAction?,
    onSwap: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (Modifier) -> Unit,
) {
    val triggerPx = with(LocalDensity.current) { TriggerDistance.toPx() }
    val swappingPx = with(LocalDensity.current) { SwappingDistance.toPx() }
    val swapping = runningAction == HomeAction.PULL_SWAP
    val haptics = LocalHapticFeedback.current
    val requestSwap by rememberUpdatedState(onSwap)
    val gesture = remember(target.id, triggerPx, haptics) {
        ClipboardPullGesture(
            triggerPx = triggerPx,
            onArmed = { haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) },
            onSwap = { requestSwap() },
        )
    }
    // A different peer or a busy device invalidates the original touch.
    DisposableEffect(gesture, runningAction) {
        onDispose { gesture.cancel() }
    }
    val rebound = gesture.rebound
    LaunchedEffect(rebound, swapping) {
        val destination = if (swapping) swappingPx else 0f
        if (rebound != null && rebound.travelPx != destination) {
            animate(
                initialValue = rebound.travelPx,
                targetValue = destination,
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
            ) { value, _ -> rebound.travelPx = value }
        }
    }

    // Observe the release without competing with LazyColumn or the card's long press.
    val input = if (runningAction == null) {
        Modifier.motionEventSpy { event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> gesture.down()
                MotionEvent.ACTION_UP -> gesture.up()
                MotionEvent.ACTION_CANCEL -> gesture.cancel()
            }
        }.nestedScroll(gesture)
    } else {
        Modifier
    }
    Box(modifier.clipToBounds().then(input), contentAlignment = Alignment.TopCenter) {
        val visible by remember(gesture) {
            derivedStateOf { gesture.offsetPx > 0f }
        }
        if (visible) {
            ClipboardPullIndicator(target.name, gesture, swapping || rebound?.submitted == true)
        }
        // Layer reads bypass composition and measurement for every drag sample.
        content(Modifier.fillMaxSize().graphicsLayer {
            translationY = gesture.offsetPx
        })
    }
}

@Composable
private fun ClipboardPullIndicator(
    peer: String,
    gesture: ClipboardPullGesture,
    submitted: Boolean,
) {
    val label = when {
        submitted -> R.string.home_pull_swapping
        gesture.armed -> R.string.home_pull_release
        else -> R.string.home_pull_swap
    }
    val tint = if (submitted || gesture.armed) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier.padding(horizontal = 16.dp).graphicsLayer {
            val gap = gesture.offsetPx
            translationY = (gap - size.height) / 2f
            alpha = (gap / size.height).coerceIn(0f, 1f)
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (submitted) {
                CircularProgressIndicator(Modifier.size(28.dp), color = tint, strokeWidth = 2.dp)
            } else {
                CircularProgressIndicator(
                    progress = { gesture.progress },
                    modifier = Modifier.size(28.dp),
                    color = tint,
                    strokeWidth = 2.dp,
                )
            }
            Icon(
                painterResource(R.drawable.ic_sync_alt),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = tint,
            )
        }
        Text(
            text = stringResource(label, peer),
            style = MaterialTheme.typography.labelLarge,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
