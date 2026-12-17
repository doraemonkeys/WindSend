package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.feedback.ActionFeedback
import com.doraemon.windsend.ui.home.ActionFeedbackBar
import com.doraemon.windsend.ui.home.FeedbackActions
import com.doraemon.windsend.ui.home.FeedbackTitle
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.home.StatusBannerAction
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TextComposerScreen(
    drafts: ComposerDrafts,
    feedback: ActionFeedback?,
    feedbackActions: FeedbackActions,
    onNoClipboardText: () -> Unit,
    device: DeviceProfile?,
    nextDiagnosticOpId: () -> String,
    onRecordSendFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onBack: () -> Unit,
    onSendText: suspend (String, String) -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    if (device == null) {
        MissingComposerDevice(onBack) { ActionFeedbackBar(feedback, feedbackActions) }
        return
    }

    val composerState = remember(device.id, drafts) { TextComposerState(device.id, drafts) }

    fun send() {
        val payload = composerState.startSend() ?: return
        val opId = nextDiagnosticOpId()
        scope.launch(DiagnosticOperationContext(opId)) {
            try {
                onSendText(device.id, payload)
                composerState.onSendSucceeded(payload)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                if (err !is ProtocolException) {
                    onRecordSendFailure(device.id, opId, err)
                }
                composerState.onSendFailed(
                    errorMessage = UserErrorMessageMapper.formatThrowable(resources, err),
                    opId = opId,
                )
            }
        }
    }

    fun paste() {
        scope.launch {
            // Read only on an explicit tap. A file or image URI must never become draft text.
            val clip = try {
                clipboard.getClipEntry()?.clipData
            } catch (_: SecurityException) {
                null
            }
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
            if (text.isNullOrEmpty()) {
                onNoClipboardText()
            } else {
                composerState.paste(text)
            }
        }
    }

    Surface(Modifier.fillMaxSize()) {
        // Only the space remaining after the keyboard and cutouts can host a second toolbar.
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val compact = maxHeight < FULL_COMPOSER_MIN_HEIGHT
            val splitTitle = compact && maxWidth >= MIN_SPLIT_TITLE_WIDTH
            val showLabels = maxWidth / LocalDensity.current.fontScale >= MIN_LABELED_ACTIONS_WIDTH
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                ComposerTopBar(
                    device = device,
                    state = composerState,
                    compact = compact,
                    feedbackTitle = if (splitTitle && feedback != null) {
                        { FeedbackTitle(feedback, feedbackActions) }
                    } else {
                        null
                    },
                    onBack = onBack,
                    onPaste = ::paste,
                    onSend = ::send,
                    onOpenDiagnostics = onOpenDiagnostics,
                )

                // Reserve the toolbar before measuring transient messages. Keep a single
                // editor in composition while IME insets move actions between the two bars.
                Column(Modifier.centeredMaxContentWidth().weight(1f)) {
                    ComposerEditor(
                        state = composerState,
                        compact = compact,
                        modifier = Modifier.weight(1f),
                    )
                    if (!splitTitle) ActionFeedbackBar(feedback, feedbackActions)
                    val failure = composerState.sendState as? ComposerSendState.Failed
                    if (!compact && failure != null) {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            StatusBanner(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                contentColor = MaterialTheme.colorScheme.error,
                                text = failure.message,
                                action = StatusBannerAction(
                                    label = stringResource(R.string.feedback_action_diagnostics),
                                    iconRes = R.drawable.ic_bug_report,
                                    onClick = { onOpenDiagnostics(failure.opId) },
                                ),
                            )
                        }
                    }
                }
                if (!compact) {
                    ComposerActionBar(composerState, showLabels, onPaste = ::paste, onSend = ::send)
                }
            }
        }
    }
}

private val FULL_COMPOSER_MIN_HEIGHT = 320.dp
private val MIN_SPLIT_TITLE_WIDTH = 600.dp
private val MIN_LABELED_ACTIONS_WIDTH = 296.dp
