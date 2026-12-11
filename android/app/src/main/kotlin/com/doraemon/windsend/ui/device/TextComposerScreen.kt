package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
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
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

internal enum class ComposerSendState {
    IDLE,
    SENDING,
    SENT,
    FAILED,
}

internal data class TextComposerState(
    val text: String = "",
    val sendState: ComposerSendState = ComposerSendState.IDLE,
    val statusMessage: String? = null,
    val failedOpId: String? = null,
) {
    val isSending: Boolean get() = sendState == ComposerSendState.SENDING
    val canSend: Boolean get() = text.isNotEmpty() && !isSending
    val canClear: Boolean get() = text.isNotEmpty() && !isSending

    fun onTextChanged(next: String): TextComposerState {
        // Keep SENDING locked while a request is in flight so continuing to edit never enables
        // duplicate sends or dismisses the soft keyboard; clear stale banners once idle.
        return if (isSending) {
            copy(text = next)
        } else {
            copy(
                text = next,
                sendState = ComposerSendState.IDLE,
                statusMessage = null,
                failedOpId = null,
            )
        }
    }

    fun onCleared(): TextComposerState = if (isSending) this else TextComposerState()

    fun startSend(): Pair<TextComposerState, String>? {
        if (!canSend) return null
        val snapshot = text
        return copy(
            sendState = ComposerSendState.SENDING,
            statusMessage = null,
            failedOpId = null,
        ) to snapshot
    }

    fun onSendSucceeded(sentPayload: String, successMessage: String): TextComposerState {
        // If the user modified the draft while sentPayload was in flight, fall back to IDLE
        // rather than falsely marking unsent edits as sent.
        return if (text == sentPayload) {
            copy(
                sendState = ComposerSendState.SENT,
                statusMessage = successMessage,
                failedOpId = null,
            )
        } else {
            copy(
                sendState = ComposerSendState.IDLE,
                statusMessage = null,
                failedOpId = null,
            )
        }
    }

    fun onSendFailed(errorMessage: String, opId: String): TextComposerState {
        return copy(
            sendState = ComposerSendState.FAILED,
            statusMessage = errorMessage,
            failedOpId = opId,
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

    var savedText by rememberSaveable(device.id) { mutableStateOf("") }
    var composerState by remember(device.id) { mutableStateOf(TextComposerState(text = savedText)) }

    LaunchedEffect(device.id) {
        runCatching { focusRequester.requestFocus() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.quick_text_title, device.name)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    if (composerState.canClear) {
                        IconButton(
                            onClick = {
                                composerState = composerState.onCleared()
                                savedText = composerState.text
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
                            ComposerSendState.SENDING -> CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )

                            ComposerSendState.SENT -> Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = stringResource(R.string.common_send),
                                tint = MaterialTheme.colorScheme.primary,
                            )

                            ComposerSendState.FAILED -> Icon(
                                imageVector = Icons.Outlined.Warning,
                                contentDescription = stringResource(R.string.common_send),
                                tint = MaterialTheme.colorScheme.error,
                            )

                            ComposerSendState.IDLE -> Icon(
                                painter = painterResource(R.drawable.ic_send),
                                contentDescription = stringResource(R.string.common_send),
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                composerState.statusMessage?.let { msg ->
                    val isFailed = composerState.sendState == ComposerSendState.FAILED
                    val (bg, fg) = if (isFailed) {
                        MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                    }
                    val opId = composerState.failedOpId
                    StatusBanner(
                        containerColor = bg,
                        contentColor = fg,
                        text = msg,
                        actionLabel = if (isFailed && !opId.isNullOrBlank()) {
                            stringResource(R.string.feedback_action_diagnostics)
                        } else {
                            null
                        },
                        onAction = if (isFailed && !opId.isNullOrBlank()) {
                            { onOpenDiagnostics(opId) }
                        } else {
                            null
                        },
                    )
                }

                OutlinedTextField(
                    value = composerState.text,
                    onValueChange = { next ->
                        composerState = composerState.onTextChanged(next)
                        savedText = next
                    },
                    placeholder = { Text(stringResource(R.string.quick_text_placeholder)) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .focusRequester(focusRequester),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.text_composer_char_count,
                            composerState.text.length,
                            composerState.text.length,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
