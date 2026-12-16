package com.doraemon.windsend.shortcut

import android.app.Application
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
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalResources
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.ClipboardStatus
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.transfer.CompletionDestination
import com.doraemon.windsend.ui.home.FeedbackActions
import com.doraemon.windsend.ui.home.open
import com.doraemon.windsend.ui.home.share
import com.doraemon.windsend.ui.theme.WindSendTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
                ShortcutViewModel(graph, shortcut, intent.getStringExtra(ClipboardShortcut.SOLE_DEVICE), application)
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
            ProvideAppLocale(settings.appLanguage) {
                WindSendTheme(settings.themePreference, settings.colorSeed, settings.useDynamicColor) {
                    val result = (state as? ShortcutState.Finished)?.result
                    val resources = LocalResources.current
                    val fileActions = remember(result, settings, resources) { result?.fileActions(resources, settings) }
                    LaunchedEffect(state) {
                        if (state == ShortcutState.Closed || state == ShortcutState.Background) return@LaunchedEffect finish()
                        val duration = when (result?.status) {
                            ClipboardStatus.SUCCESS -> if (fileActions == null) SUCCESS_DURATION_MS else FILE_ACTION_DURATION_MS
                            ClipboardStatus.EMPTY -> EMPTY_DURATION_MS
                            else -> return@LaunchedEffect
                        }
                        delay(accessibility?.calculateRecommendedTimeoutMillis(
                            duration, containsText = true, containsIcons = true, containsControls = fileActions != null,
                        ) ?: duration)
                        finish()
                    }
                    val transfer = state as? ShortcutState.Transferring
                    val active = if (transfer == null) null else {
                        graph.activeTransfers.collectAsState().value[transfer.device.id]?.takeIf {
                            it.transferId == transfer.handle.transferId
                        }
                    }
                    ShortcutOverlay(
                        shortcut = session.shortcut,
                        state = state,
                        active = active,
                        onSelect = session::select,
                        onRetry = session::retry,
                        onSendCurrent = session::sendCurrent,
                        fileActions = fileActions,
                        feedbackActions = FeedbackActions(
                            onCopy = { copySaved() },
                            onOpen = { target ->
                                target.open(this).also { if (!it) toast(R.string.feedback_open_failed) }
                            },
                            onShare = { target ->
                                target.share(this, resources.getString(R.string.feedback_share_chooser))
                                    .also { if (!it) toast(R.string.feedback_share_failed) }
                            },
                            onOpenDiagnostics = null,
                            onDismiss = ::dismiss,
                        ),
                        onCopy = ::copySaved,
                        onBackground = { background(leaving = false) },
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

    private fun copySaved() {
        val app = graph
        val id = session.sessionId
        session.copySaved { result, at ->
            result.copySaved(app.clipboardBridge, app.clipboardBridge, at, app.diagnostics, id)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::session.isInitialized) return
        if (inFlight()) background(leaving = true)
        else {
            graph.transferForegroundController.onUserLeavingForeground()
            if (session.state.value == ShortcutState.Opening) dismiss()
        }
    }

    override fun onStop() {
        super.onStop()
        // Locking the screen or covering the task need not produce a leave hint.
        if (::session.isInitialized && !isChangingConfigurations && !isFinishing && inFlight()) {
            background(leaving = true)
        }
    }

    private fun inFlight() = when (session.state.value) {
        is ShortcutState.Running, is ShortcutState.Transferring -> true
        else -> false
    }

    private fun dismiss() {
        session.close()
        finish()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun background(leaving: Boolean) {
        val accepted = session.background(leaving)
        when {
            !accepted && leaving -> toast(R.string.shortcut_background_unavailable)
            !accepted -> toast(R.string.share_background_handoff_failed)
            !leaving -> toast(R.string.shortcut_background)
        }
        if (accepted || leaving) finish()
    }

    private companion object {
        // The overlay blocks the launcher. Keep quick actions brief and honor TalkBack timeouts.
        const val FILE_ACTION_DURATION_MS = 3_000L
        const val SUCCESS_DURATION_MS = 1_100L
        const val EMPTY_DURATION_MS = 1_800L
    }
}

private class ShortcutViewModel(
    graph: AppGraph,
    shortcut: ClipboardShortcut?,
    confirmedSoleDeviceId: String?,
    app: Application,
) : ViewModel() {
    val session = shortcut?.let { launch ->
        ShortcutSession(
            scope = graph.shortcutScope,
            shortcut = launch,
            confirmedSoleDeviceId = confirmedSoleDeviceId,
            devices = graph.deviceStoreState,
            reload = { graph.retryDeviceLoad().join() },
            rememberSoleDevice = { id ->
                // Saving an explicit preference must not hold up the foreground clipboard read.
                graph.shortcutScope.launch {
                    val saved = LauncherShortcuts(app, graph.diagnostics).rememberSoleDevice(launch, confirmedSoleDeviceId, id)
                    if (!saved) Toast.makeText(app, R.string.shortcut_remember_failed, Toast.LENGTH_LONG).show()
                }
            },
            readClipboard = { graph.clipboardBridge.readContent() },
            execute = { request, action ->
                when (action) {
                    ShortcutAction.Fetch -> graph.deviceOperations.copyFromDevice(request, CompletionDestination.CALLER)
                    is ShortcutAction.Push -> graph.deviceOperations.pushClipboardToDevice(
                        request.deviceId, action.content, CompletionDestination.CALLER,
                    )
                }
            },
            registerRequest = { device, job, opId ->
                graph.registerClipboardRequest(device, launch.direction, job, opId)
            },
            promote = { graph.transferForegroundController.promoteForBackgroundHandoff(it, "shortcut_handoff") },
            reportBackground = graph::reportClipboardCompletion,
            diagnostics = graph.diagnostics,
        )
    }

    override fun onCleared() {
        session?.close()
    }
}
