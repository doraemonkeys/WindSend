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

private enum class ComposerSendState {
    IDLE,
    SENDING,
    SENT,
    FAILED,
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

    var text by rememberSaveable(device.id) { mutableStateOf("") }
    var sendState by remember(device.id) { mutableStateOf(ComposerSendState.IDLE) }
    var statusMessage by remember(device.id) { mutableStateOf<String?>(null) }
    var failedOpId by remember(device.id) { mutableStateOf<String?>(null) }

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
                    if (text.isNotEmpty() && sendState != ComposerSendState.SENDING) {
                        IconButton(
                            onClick = {
                                text = ""
                                sendState = ComposerSendState.IDLE
                                statusMessage = null
                                failedOpId = null
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = stringResource(R.string.common_clear),
                            )
                        }
                    }
                    IconButton(
                        enabled = text.isNotEmpty() && sendState != ComposerSendState.SENDING,
                        onClick = {
                            sendState = ComposerSendState.SENDING
                            statusMessage = null
                            failedOpId = null
                            val opId = nextDiagnosticOpId()
                            scope.launch(DiagnosticOperationContext(opId)) {
                                try {
                                    onSendText(device.id, text)
                                    sendState = ComposerSendState.SENT
                                    statusMessage = resources.getString(R.string.text_composer_sent, device.name)
                                } catch (err: CancellationException) {
                                    throw err
                                } catch (err: Throwable) {
                                    if (err !is ProtocolException) {
                                        onRecordSendFailure(device.id, opId, err)
                                    }
                                    sendState = ComposerSendState.FAILED
                                    failedOpId = opId
                                    statusMessage = UserErrorMessageMapper.formatThrowable(resources, err)
                                }
                            }
                        },
                    ) {
                        when (sendState) {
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
                statusMessage?.let { msg ->
                    val (bg, fg) = if (sendState == ComposerSendState.FAILED) {
                        MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
                    }
                    val opId = failedOpId
                    StatusBanner(
                        containerColor = bg,
                        contentColor = fg,
                        text = msg,
                        actionLabel = if (sendState == ComposerSendState.FAILED && !opId.isNullOrBlank()) {
                            stringResource(R.string.feedback_action_diagnostics)
                        } else {
                            null
                        },
                        onAction = if (sendState == ComposerSendState.FAILED && !opId.isNullOrBlank()) {
                            { onOpenDiagnostics(opId) }
                        } else {
                            null
                        },
                    )
                }

                OutlinedTextField(
                    value = text,
                    onValueChange = { next ->
                        text = next
                        if (sendState != ComposerSendState.IDLE) {
                            sendState = ComposerSendState.IDLE
                            statusMessage = null
                            failedOpId = null
                        }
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
                        text = pluralStringResource(R.plurals.text_composer_char_count, text.length, text.length),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
