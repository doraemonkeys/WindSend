package com.doraemon.windsend.shortcut

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.ui.theme.WindSendTheme
import kotlinx.coroutines.delay

class ClipboardShortcutActivity : ComponentActivity() {
    private lateinit var session: ShortcutSession
    private val graph get() = (application as WindSendApplication).appGraph

    override fun onCreate(savedInstanceState: Bundle?) {
        val started = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // A configuration change reuses the ViewModel. A restored task after process death
        // cannot know whether a push committed, so only a fresh launcher tap may send again.
        val factory = viewModelFactory {
            initializer {
                val shortcut = if (savedInstanceState == null) ClipboardShortcut.parse(intent.action) else null
                ShortcutViewModel(graph, shortcut)
            }
        }
        session = ViewModelProvider.create(this, factory)[ShortcutViewModel::class].session ?: return finish()
        val launch = graph.launches.begin(EntryPoint.SHORTCUT, started, savedInstanceState != null, session.sessionId)
        window.decorView.doOnPreDraw { launch.onPreDraw() }
        onBackPressedDispatcher.addCallback(this) { dismiss() }
        setContent {
            val settings by graph.settings.collectAsState()
            val state by session.state.collectAsState()
            val accessibility = LocalAccessibilityManager.current
            LaunchedEffect(state) {
                val result = (state as? ShortcutState.Finished)?.result
                if (result?.status == ShortcutStatus.SUCCESS) {
                    val timeout = accessibility?.calculateRecommendedTimeoutMillis(
                        SUCCESS_DURATION_MS, containsText = true, containsIcons = true,
                    ) ?: SUCCESS_DURATION_MS
                    delay(timeout)
                    finish()
                } else if (state == ShortcutState.Closed) finish()
            }
            ProvideAppLocale(settings.appLanguage) {
                WindSendTheme(settings.themePreference, settings.colorSeed, settings.useDynamicColor) {
                    val transfer = state as? ShortcutState.Transferring
                    val active = if (transfer == null) null else {
                        graph.activeTransfers.collectAsState().value[transfer.device.id]?.takeIf {
                            it.transferId == transfer.handle.transferId
                        }
                    }
                    ShortcutOverlay(
                        direction = session.shortcut.direction,
                        state = state,
                        active = active,
                        onSelect = session::select,
                        onRetry = session::retry,
                        onCancel = session::cancelTransfer,
                        onBackground = { background(showFeedback = true) },
                        onDismiss = ::dismiss,
                        onOpenApp = {
                            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            session.close()
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::session.isInitialized) session.focusChanged(hasFocus)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::session.isInitialized) return
        if (session.state.value is ShortcutState.Transferring) background(showFeedback = false)
        else graph.transferForegroundController.onUserLeavingForeground()
    }

    private fun dismiss() {
        if (session.state.value is ShortcutState.Transferring) {
            background(showFeedback = true)
        } else {
            session.close()
            finish()
        }
    }

    private fun background(showFeedback: Boolean) {
        val accepted = session.background()
        if (showFeedback) {
            val message = if (accepted) R.string.shortcut_background else R.string.share_background_handoff_failed
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
        if (accepted) finish()
    }

    private companion object {
        const val SUCCESS_DURATION_MS = 1_100L
    }
}

private class ShortcutViewModel(graph: AppGraph, shortcut: ClipboardShortcut?) : ViewModel() {
    val session = shortcut?.let {
        ShortcutSession(
            scope = viewModelScope,
            shortcut = it,
            devices = graph.deviceStoreState,
            reload = { graph.retryDeviceLoad().join() },
            execute = { direction, request -> graph.deviceOperations.runClipboardAction(direction, request) },
            promote = { graph.transferForegroundController.promoteForBackgroundHandoff(it, "shortcut_handoff") },
            routeCompletion = { graph.transferCoordinator.routeCompletion(it) },
            diagnostics = graph.diagnostics,
        )
    }

    override fun onCleared() {
        session?.close()
    }
}
