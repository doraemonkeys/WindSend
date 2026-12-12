package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal sealed interface ComposerSendState {
    data object Idle : ComposerSendState
    data object Sending : ComposerSendState
    data class Sent(val message: String) : ComposerSendState
    data class Failed(val message: String, val opId: String) : ComposerSendState
}

internal data class TextComposerState(
    val draft: TextFieldValue = TextFieldValue(),
    val sendState: ComposerSendState = ComposerSendState.Idle,
) {
    val isSending: Boolean get() = sendState == ComposerSendState.Sending
    val canSend: Boolean get() = draft.text.isNotEmpty() && !isSending
    val canClear: Boolean get() = draft.text.isNotEmpty() && !isSending
    val failedOpId: String? get() = (sendState as? ComposerSendState.Failed)?.opId
    val statusMessage: String? get() = when (sendState) {
        is ComposerSendState.Sent -> sendState.message
        is ComposerSendState.Failed -> sendState.message
        else -> null
    }

    fun edit(next: TextFieldValue): TextComposerState {
        // Moving the cursor doesn't invalidate feedback. Editing in flight must not unlock Send.
        return if (isSending || next.text == draft.text) copy(draft = next) else TextComposerState(next)
    }

    fun onCleared(): TextComposerState = if (isSending) this else TextComposerState()

    fun startSend(): Pair<TextComposerState, String>? {
        if (!canSend) return null
        return copy(sendState = ComposerSendState.Sending) to draft.text
    }

    fun onSendSucceeded(sentPayload: String, successMessage: String): TextComposerState {
        // Never mark edits made after dispatch as sent.
        val status = if (draft.text == sentPayload) ComposerSendState.Sent(successMessage) else ComposerSendState.Idle
        return copy(sendState = status)
    }

    fun onSendFailed(errorMessage: String, opId: String): TextComposerState =
        copy(sendState = ComposerSendState.Failed(errorMessage, opId))

    companion object {
        // A recreated Activity can restore the selection, but can't resume the old send coroutine.
        val DraftSaver = Saver<TextComposerState, Any>(
            save = { with(TextFieldValue.Saver) { save(it.draft) } },
            restore = { TextFieldValue.Saver.restore(it)?.let { draft -> TextComposerState(draft) } },
        )
    }
}

/**
 * Full-screen quick text composer replacing the small AlertDialog so users get an expandable
 * editor with live character count, inline retry feedback, and zero risk of losing typed text on
 * transient network failures.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TextComposerScreen(
    feedbackTitle: (@Composable () -> Unit)?,
    device: DeviceProfile?,
    nextDiagnosticOpId: () -> String,
    onRecordSendFailure: (deviceId: String, opId: String, err: Throwable) -> Unit,
    onOpenDiagnostics: (String) -> Unit,
    onBack: () -> Unit,
    onSendText: suspend (String, String) -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }

    if (device == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.device_action_quick_text)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.common_back),
                            )
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp)) {
                Text(stringResource(R.string.device_settings_missing))
            }
        }
        return
    }

    var composerState by rememberSaveable(device.id, stateSaver = TextComposerState.DraftSaver) {
        mutableStateOf(TextComposerState())
    }

    LaunchedEffect(device.id) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(Modifier.fillMaxSize()) {
        // Measure after system bars, cutouts and IME. Rotation alone doesn't tell us how
        // much space a floating keyboard or a split-screen window leaves for the editor.
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val compact = maxHeight < FULL_COMPOSER_MIN_HEIGHT
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                TopAppBar(
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    expandedHeight = if (compact) COMPACT_BAR_HEIGHT else STANDARD_BAR_HEIGHT,
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ComposerTitle(device, composerState, compact, Modifier.weight(1f))
                            if (feedbackTitle != null) {
                                Column(Modifier.weight(1.5f)) { feedbackTitle() }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.common_back),
                            )
                        }
                    },
                    actions = {
                        if (compact) {
                            composerState.failedOpId?.let { opId ->
                                IconButton(onClick = { onOpenDiagnostics(opId) }) {
                                    Icon(
                                        painterResource(R.drawable.ic_bug_report),
                                        contentDescription = stringResource(R.string.feedback_action_diagnostics),
                                    )
                                }
                            }
                        }
                        if (composerState.canClear) {
                            IconButton(
                                onClick = {
                                    composerState = composerState.onCleared()
                                },
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.common_clear),
                                )
                            }
                        }
                        IconButton(
                            enabled = composerState.canSend,
                            onClick = {
                                val (sendingState, payload) = composerState.startSend() ?: return@IconButton
                                composerState = sendingState
                                val opId = nextDiagnosticOpId()
                                scope.launch(DiagnosticOperationContext(opId)) {
                                    try {
                                        onSendText(device.id, payload)
                                        composerState = composerState.onSendSucceeded(
                                            sentPayload = payload,
                                            successMessage = resources.getString(R.string.text_composer_sent, device.name),
                                        )
                                    } catch (err: CancellationException) {
                                        throw err
                                    } catch (err: Throwable) {
                                        if (err !is ProtocolException) {
                                            onRecordSendFailure(device.id, opId, err)
                                        }
                                        composerState = composerState.onSendFailed(
                                            errorMessage = UserErrorMessageMapper.formatThrowable(resources, err),
                                            opId = opId,
                                        )
                                    }
                                }
                            },
                        ) {
                            when (composerState.sendState) {
                                ComposerSendState.Sending -> CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                )

                                is ComposerSendState.Sent -> Icon(
                                    imageVector = Icons.Outlined.Check,
                                    contentDescription = stringResource(R.string.common_send),
                                    tint = MaterialTheme.colorScheme.primary,
                                )

                                is ComposerSendState.Failed -> Icon(
                                    imageVector = Icons.Outlined.Warning,
                                    contentDescription = stringResource(R.string.common_send),
                                    tint = MaterialTheme.colorScheme.error,
                                )

                                ComposerSendState.Idle -> Icon(
                                    painter = painterResource(R.drawable.ic_send),
                                    contentDescription = stringResource(R.string.common_send),
                                )
                            }
                        }
                    },
                )

                Column(
                    modifier = Modifier
                        .centeredMaxContentWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp, vertical = if (compact) 4.dp else 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    if (!compact) ComposerStatus(composerState, onOpenDiagnostics)

                    // Keep a single field in composition as IME insets animate, preserving
                    // the input connection, selection and cursor scroll position.
                    OutlinedTextField(
                        value = composerState.draft,
                        onValueChange = { composerState = composerState.edit(it) },
                        placeholder = { Text(stringResource(R.string.quick_text_placeholder)) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .focusRequester(focusRequester),
                    )

                    if (!compact) {
                        Text(
                            text = pluralStringResource(
                                R.plurals.text_composer_char_count,
                                composerState.draft.text.length,
                                composerState.draft.text.length,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ComposerTitle(device: DeviceProfile, state: TextComposerState, compact: Boolean, modifier: Modifier) {
    Column(modifier) {
        Text(
            text = stringResource(R.string.quick_text_title, device.name),
            style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
        )
        val message = state.statusMessage
        if (compact && message != null) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.failedOpId != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ComposerStatus(state: TextComposerState, onOpenDiagnostics: (String) -> Unit) {
    val message = state.statusMessage ?: return
    val opId = state.failedOpId
    val colors = MaterialTheme.colorScheme
    StatusBanner(
        containerColor = if (opId != null) colors.errorContainer else colors.primaryContainer,
        contentColor = if (opId != null) colors.onErrorContainer else colors.onPrimaryContainer,
        text = message,
        actionLabel = if (opId != null) stringResource(R.string.feedback_action_diagnostics) else null,
        onAction = opId?.let { { onOpenDiagnostics(it) } },
    )
}

private val STANDARD_BAR_HEIGHT = 64.dp
private val COMPACT_BAR_HEIGHT = 48.dp
private val FULL_COMPOSER_MIN_HEIGHT = 320.dp
