package com.doraemon.windsend

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.sync.ClipboardSyncController

/**
 * Bind to the committed destination above AnimatedContent. An outgoing screen can remain in the
 * composition for several frames and must neither watch the clipboard nor reacquire a controller.
 */
@Composable
internal fun rememberSyncBinding(
    graph: AppGraph,
    route: State<AppRoute>,
    screen: AppRoute.ClipboardSync?,
): State<ClipboardSyncController?> {
    val binding = remember(graph, screen) { mutableStateOf<ClipboardSyncController?>(null) }
    if (screen == null) return binding
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val window = LocalWindowInfo.current
    DisposableEffect(graph, screen, lifecycle, window) {
        val controller = if (route.value == screen) graph.clipboardSyncStore.acquire(screen.deviceId) else null
        binding.value = controller
        if (controller != null) {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> if (route.value == screen) {
                        controller.onScreenResumed(window.isWindowFocused)
                    }
                    Lifecycle.Event.ON_PAUSE -> controller.onScreenBackgrounded()
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                controller.onScreenBackgrounded()
            }
        } else {
            onDispose {}
        }
    }
    LaunchedEffect(window, binding) {
        snapshotFlow { window.isWindowFocused }.collect { focused ->
            if (route.value == screen) binding.value?.onWindowFocusChanged(focused)
        }
    }
    return binding
}
