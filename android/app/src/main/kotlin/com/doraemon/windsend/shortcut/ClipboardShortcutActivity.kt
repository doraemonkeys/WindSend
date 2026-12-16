package com.doraemon.windsend.shortcut

import android.app.Application
import android.content.Intent
import android.os.Build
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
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
import com.doraemon.windsend.runtime.ClipboardOutcome
import com.doraemon.windsend.runtime.EntryPoint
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
        val overlayDim = window.attributes.dimAmount
        window.setDimAmount(0f)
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
                    val presentation = result?.presentation(
                        hasFileActions = fileActions != null,
                        systemConfirmsCopy = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                    )
                    LaunchedEffect(state, presentation) {
                        if (state == ShortcutState.Closed || state == ShortcutState.Background) return@LaunchedEffect finish()
                        when (presentation) {
                            null, ShortcutPresentation.INTERACTIVE -> return@LaunchedEffect
                            ShortcutPresentation.SYSTEM_CLIPBOARD -> Unit
                            ShortcutPresentation.TOAST -> {
                                val completed = state as ShortcutState.Finished
                                val message = completed.result.message(resources)
                                val text = if (completed.result is ClipboardOutcome.Files) {
                                    message
                                } else {
                                    resources.getString(R.string.clipboard_peer_result, completed.device.name, message)
                                }
                                Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
                            }
                            ShortcutPresentation.FILE_ACTIONS -> delay(accessibility?.calculateRecommendedTimeoutMillis(
                                FILE_ACTION_DURATION_MS, containsText = true, containsIcons = true, containsControls = true,
                            ) ?: FILE_ACTION_DURATION_MS)
                        }
                        finish()
                    }
                    // A fast text action needs focus but never needs a modal success screen.
                    var showProgress by remember { mutableStateOf(false) }
                    val waiting = state == ShortcutState.Opening || state is ShortcutState.Running
                    val awaitingFocus = state == ShortcutState.Opening && !LocalWindowInfo.current.isWindowFocused
                    LaunchedEffect(waiting, awaitingFocus) {
                        showProgress = false
                        if (waiting && !awaitingFocus) {
                            delay(PROGRESS_DELAY_MS)
                            showProgress = true
                        }
                    }
                    val visible = (!waiting || showProgress) && presentation != ShortcutPresentation.TOAST &&
                        presentation != ShortcutPresentation.SYSTEM_CLIPBOARD &&
                        state != ShortcutState.Closed && state != ShortcutState.Background
                    LaunchedEffect(visible) { window.setDimAmount(if (visible) overlayDim else 0f) }
                    if (!visible) return@WindSendTheme
                    val transfer = state as? ShortcutState.Transferring
                    val active = if (transfer == null) null else {
                        graph.activeTransfers.collectAsState().value[transfer.device.id]?.takeIf {
                            it.transferId == transfer.owner.handle.transferId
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
                        onBackground = { handoff(HandoffTrigger.USER_REQUEST) },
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
        if (inFlight()) handoff(HandoffTrigger.WINDOW_LEAVING)
        else {
            graph.transferForegroundController.onUserLeavingForeground()
            if (session.state.value == ShortcutState.Opening) dismiss()
        }
    }

    override fun onStop() {
        super.onStop()
        // Locking the screen or covering the task need not produce a leave hint.
        if (::session.isInitialized && !isChangingConfigurations && !isFinishing && inFlight()) {
            handoff(HandoffTrigger.WINDOW_LEAVING)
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

    private fun handoff(trigger: HandoffTrigger) {
        when (session.handoff(trigger)) {
            HandoffResult.KEEP_OPEN -> return toast(R.string.share_background_handoff_failed)
            HandoffResult.NOT_RUNNING -> return
            HandoffResult.UNPROTECTED -> toast(R.string.shortcut_background_unavailable)
            HandoffResult.PROTECTED -> if (trigger == HandoffTrigger.USER_REQUEST) toast(R.string.shortcut_background)
        }
        finish()
    }

    private companion object {
        // The overlay blocks the launcher. Keep quick actions brief and honor TalkBack timeouts.
        const val FILE_ACTION_DURATION_MS = 3_000L
        const val PROGRESS_DELAY_MS = 140L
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
                    ShortcutAction.Fetch -> graph.deviceOperations.copyFromDevice(request)
                    is ShortcutAction.Push -> graph.deviceOperations.pushClipboardToDevice(
                        request.deviceId, action.content,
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
