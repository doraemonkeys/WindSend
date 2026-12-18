package com.doraemon.windsend.shortcut

import android.content.Context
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
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.ui.feedback.FeedbackLaunchers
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
        // cannot know whether a push committed, so only a fresh tap may send again.
        val factory = viewModelFactory {
            initializer {
                val launch = if (savedInstanceState == null) ShortcutLaunch.parse(intent) else null
                ShortcutViewModel(graph, launch, applicationContext::warnBackgroundUnavailable)
            }
        }
        session = ViewModelProvider.create(this, factory)[ShortcutViewModel::class].session ?: return finish()
        val launch = graph.launches.begin(session.launch.entryPoint, started, savedInstanceState != null, session.launchOpId)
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
                    val feedback = remember(result, settings.saveDirectories) {
                        result?.let { ShortcutFeedback(it, settings.saveDirectories) }
                    }
                    val presentation = feedback?.presentation
                    LaunchedEffect(state, presentation) {
                        if (state == ShortcutState.Closed || state == ShortcutState.Background) return@LaunchedEffect finish()
                        val timeout = when (presentation) {
                            null, ShortcutPresentation.INTERACTIVE -> return@LaunchedEffect
                            ShortcutPresentation.BRIEF -> accessibility?.calculateRecommendedTimeoutMillis(
                                SUCCESS_DURATION_MS, containsText = true, containsIcons = true,
                            ) ?: SUCCESS_DURATION_MS
                            ShortcutPresentation.EMPTY_NOTICE -> accessibility?.calculateRecommendedTimeoutMillis(
                                EMPTY_DURATION_MS, containsText = true, containsIcons = true,
                            ) ?: EMPTY_DURATION_MS
                            ShortcutPresentation.FILE_ACTIONS -> accessibility?.calculateRecommendedTimeoutMillis(
                                FILE_ACTION_DURATION_MS, containsText = true, containsIcons = true, containsControls = true,
                            ) ?: FILE_ACTION_DURATION_MS
                        }
                        delay(timeout)
                        finish()
                    }
                    if (state == ShortcutState.Closed || state == ShortcutState.Background) return@WindSendTheme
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
                        feedback = feedback,
                        launchers = FeedbackLaunchers(
                            context = this,
                            resources = resources,
                            onLaunched = ::dismiss,
                            onFailure = ::toast,
                        ),
                        onCopy = { session.copySaved(graph.localCopy::publish) },
                        onBackground = { handoff(HandoffTrigger.USER_REQUEST) },
                        onDismiss = ::dismiss,
                        onOpenApp = {
                            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            dismiss()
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
        session.cancel()
        finish()
    }

    private fun toast(message: Int) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun handoff(trigger: HandoffTrigger) {
        when (session.handoff(trigger)) {
            HandoffResult.KEEP_OPEN -> return toast(R.string.share_background_handoff_failed)
            HandoffResult.NOT_RUNNING -> return
            HandoffResult.UNPROTECTED -> warnBackgroundUnavailable()
            HandoffResult.PROTECTED -> if (trigger == HandoffTrigger.USER_REQUEST) toast(R.string.shortcut_background)
        }
        finish()
    }

    private companion object {
        // Keep plain text completion crisp (~0.9s) while giving received files time to open or share.
        const val SUCCESS_DURATION_MS = 900L
        const val EMPTY_DURATION_MS = 1_200L
        const val FILE_ACTION_DURATION_MS = 3_000L
    }
}

private fun Context.warnBackgroundUnavailable() =
    Toast.makeText(this, R.string.shortcut_background_unavailable, Toast.LENGTH_SHORT).show()

private class ShortcutViewModel(
    graph: AppGraph,
    launch: ShortcutLaunch?,
    private val onUnprotected: () -> Unit,
) : ViewModel() {
    val session = launch?.let {
        ShortcutSession(
            scope = graph.shortcutScope,
            launch = launch,
            devices = graph.deviceStoreState,
            reload = { graph.retryDeviceLoad().join() },
            execute = { direction, request ->
                when (direction) {
                    TransferDirection.DOWNLOAD -> graph.deviceOperations.copyFromDevice(request)
                    TransferDirection.UPLOAD -> graph.deviceOperations.pushCurrentClipboard(request.deviceId)
                }
            },
            registerRequest = { device, job, opId ->
                graph.registerClipboardRequest(device, launch.shortcut.direction, job, opId)
            },
            promote = { graph.transferForegroundController.promoteForBackgroundHandoff(it, "shortcut_handoff") },
            reportBackground = graph::reportClipboardCompletion,
            diagnostics = graph.diagnostics,
        )
    }

    override fun onCleared() {
        if (session?.releaseWindow() == HandoffResult.UNPROTECTED) onUnprotected()
    }
}
