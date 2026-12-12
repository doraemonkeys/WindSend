package com.doraemon.windsend.share

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.doOnPreDraw
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.transfer.TransferForegroundService
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.WindSendTheme
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Lightweight translucent Activity handling Android `ACTION_SEND` and `ACTION_SEND_MULTIPLE`.
 *
 * Valid shortcuts and ordinary single-device shares bypass the picker. Only the Activity can
 * transfer temporary URI grants to [TransferForegroundService] before returning to the caller.
 */
class ShareReceiverActivity : ComponentActivity() {
    private lateinit var graph: AppGraph
    private lateinit var session: ShareSession

    override fun onCreate(savedInstanceState: Bundle?) {
        val intentNanos = System.nanoTime()
        val startedMs = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        suppressActivityOpenTransition()
        enableEdgeToEdge()

        graph = (application as WindSendApplication).appGraph
        val factory = shareViewModelFactory(graph, intent, savedInstanceState, intentNanos)
        val owner = ViewModelProvider.create(this, factory)[ShareViewModel::class]
        val launch = graph.launches.begin(EntryPoint.SHARE, startedMs, savedInstanceState != null, owner.session?.shareOpId)
        window.decorView.doOnPreDraw { launch.onPreDraw() }
        session = owner.session ?: run {
            Toast.makeText(this, getString(R.string.share_empty_payload), Toast.LENGTH_SHORT).show()
            finishImmediately()
            return
        }
        // A send can complete between two windows. The next window observes the terminal state
        // immediately, without holding a callback to the destroyed Activity.
        lifecycleScope.launch {
            val completion = session.state.filterIsInstance<ShareSessionState.Completed>().first()
            if (!isFinishing && !isChangingConfigurations) completeAndFinish(completion.sentTo)
        }
        if (isFinishing) return
        // Back can arrive before Compose has installed any handlers on a cold start.
        onBackPressedDispatcher.addCallback(this) { dismissWithAnimation() }

        setContent {
            val settings by graph.settings.collectAsState()
            val activeTransfers by graph.activeTransfers.collectAsState()
            val sessionState by session.state.collectAsState()
            val currentState = when (val current = sessionState) {
                is ShareSessionState.Completed -> return@setContent
                is ShareSessionState.Closed -> current.lastSheet
                is ShareSheetState -> current
            }
            val sending = currentState as? ShareSheetState.Sending
            val upload = sending?.phase as? ShareSendPhase.Uploading
            val currentTransfer = if (sending != null && upload != null) {
                activeTransfers[sending.device.id]?.takeIf { it.transferId == upload.handle.transferId }
            } else {
                null
            }
            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (settings.themePreference) {
                ThemePreference.FOLLOW_SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            DisposableEffect(effectiveDark) {
                val navStyle = if (effectiveDark) {
                    SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                } else {
                    SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                }
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
                    navigationBarStyle = navStyle,
                )
                onDispose {}
            }

            ProvideAppLocale(language = settings.appLanguage) {
                WindSendTheme(
                    themePreference = settings.themePreference,
                    colorSeed = settings.colorSeed,
                    useDynamicColor = settings.useDynamicColor,
                ) {
                    ShareSheetContent(
                        visible = sessionState !is ShareSessionState.Closed,
                        onHidden = { if (!isFinishing) finishImmediately() },
                        state = currentState,
                        payload = session.payload,
                        activeTransfer = currentTransfer,
                        onSelectDevice = session::select,
                        onRetry = session::retry,
                        onSwitchDevice = session::switchDevice,
                        onContinueInBackground = if (currentTransfer != null) {
                            { handoffActiveShareToBackground(showToast = true) }
                        } else {
                            null
                        },
                        onOpenMainApp = {
                            openMainApp(
                                ShareCloseReason.OPEN_APP,
                                Intent(this, MainActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                },
                            )
                        },
                        onOpenDiagnostics = { opId ->
                            openMainApp(ShareCloseReason.DIAGNOSTICS, MainActivity.createDiagnosticsIntent(this, opId))
                        },
                        onDismiss = ::dismissWithAnimation,
                    )
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (!::session.isInitialized) return
        // If the user presses Home or switches apps mid-upload, seamlessly transfer content://
        // read permissions to TransferForegroundService and hand off completion notifications so
        // lazy multi-file uploads never hit SecurityException or finish silently.
        if (!handoffActiveShareToBackground(showToast = false)) {
            graph.transferForegroundController.onUserLeavingForeground()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::session.isInitialized) outState.putString(ShareViewModel.STATE_KEY, session.checkpoint().encode())
        super.onSaveInstanceState(outState)
    }

    private fun handoffActiveShareToBackground(showToast: Boolean): Boolean {
        val accepted = session.handoff { device, handle, files ->
            promoteAndTrack(device, handle, files, showToast)
        }
        if (accepted) finishImmediately()
        return accepted
    }

    private fun promoteAndTrack(
        device: DeviceProfile,
        handle: TransferHandle,
        filesPayload: SharedPayload.Files,
        showToast: Boolean,
    ): Boolean {
        if (graph.activeTransfers.value[device.id]?.transferId != handle.transferId) {
            return false
        }

        // Transfer temporary URI read permissions to TransferForegroundService BEFORE finishing
        // this Activity. If Android refuses FGS promotion, keep the sheet alive so content://
        // grants stay valid until the upload completes rather than crashing with SecurityException.
        val grantableUriStrings = TransferForegroundService.filterGrantableContentUris(filesPayload.uris)
            .map { it.toString() }
        val promoted = graph.transferForegroundController.promoteForBackgroundHandoff(
            reason = if (showToast) "share_background_handoff" else "share_user_leave_handoff",
            grantedUriStrings = grantableUriStrings,
        ) {
            TransferForegroundService.retainSharedUriPermissions(this, filesPayload.uris)
        }
        if (!promoted) {
            val stillActive = graph.activeTransfers.value.containsKey(device.id)
            if (showToast && stillActive) {
                Toast.makeText(
                    applicationContext,
                    getString(R.string.share_background_handoff_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            return false
        }

        graph.trackBackgroundShareUpload(
            handle = handle,
            deviceId = device.id,
            deviceName = device.name,
            companionText = filesPayload.companionText,
        )
        if (showToast) {
            Toast.makeText(
                applicationContext,
                getString(R.string.share_continuing_in_background, device.name),
                Toast.LENGTH_SHORT,
            ).show()
        }
        return true
    }

    private fun completeAndFinish(device: DeviceProfile?) {
        if (device != null) {
            Toast.makeText(
                applicationContext,
                getString(R.string.share_sent_to, device.name),
                Toast.LENGTH_SHORT,
            ).show()
        }
        finishImmediately()
    }

    private fun dismissWithAnimation() {
        // Cancel work immediately. Only the translucent window waits for the sheet to exit.
        if (!isFinishing) session.close(ShareCloseReason.DISMISS)
    }

    private fun openMainApp(reason: ShareCloseReason, intent: Intent) {
        if (!session.close(reason)) return
        startActivity(intent)
        finishImmediately()
    }

    private fun finishImmediately() {
        finish()
        suppressActivityCloseTransition()
    }

    private fun suppressActivityOpenTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun suppressActivityCloseTransition() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
