package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerTopBar(
    device: DeviceProfile,
    state: TextComposerState,
    compact: Boolean,
    feedbackTitle: (@Composable () -> Unit)?,
    onBack: () -> Unit,
    onPaste: () -> Unit,
    onSend: () -> Unit,
    onOpenDiagnostics: (String) -> Unit,
) {
    TopAppBar(
        windowInsets = WindowInsets(0, 0, 0, 0),
        expandedHeight = if (compact) COMPACT_BAR_HEIGHT else STANDARD_BAR_HEIGHT,
        navigationIcon = { BackButton(onBack) },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!compact) {
                    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { DeviceIcon(device) }
                    }
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = device.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                    ComposerSubtitle(state.sendState, compact)
                }
                if (feedbackTitle != null) {
                    Column(Modifier.weight(1.5f)) { feedbackTitle() }
                }
            }
        },
        actions = {
            if (compact) {
                state.failedOpId?.let { opId ->
                    IconButton(onClick = { onOpenDiagnostics(opId) }) {
                        Icon(
                            painterResource(R.drawable.ic_bug_report),
                            contentDescription = stringResource(R.string.feedback_action_diagnostics),
                        )
                    }
                }
            }
            if (state.canClear) {
                IconButton(onClick = state::clear) {
                    Icon(painterResource(R.drawable.ic_cleaning_services), stringResource(R.string.common_clear))
                }
            }
            if (compact) {
                PasteButton(showLabel = false, onPaste = onPaste)
                SendButton(state, showLabel = false, onSend = onSend)
            }
        },
    )
}

@Composable
private fun ComposerSubtitle(status: ComposerSendState, compact: Boolean) {
    val colors = MaterialTheme.colorScheme
    val (subtitle, color) = when {
        status == ComposerSendState.Sent -> stringResource(R.string.text_composer_sent) to colors.primary
        compact && status is ComposerSendState.Failed -> status.message to colors.error
        compact -> return
        else -> stringResource(R.string.quick_text_destination) to colors.onSurfaceVariant
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        if (status == ComposerSendState.Sent) {
            Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint = color)
        }
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ComposerActionBar(
    state: TextComposerState,
    showLabels: Boolean,
    onPaste: () -> Unit,
    onSend: () -> Unit,
) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        modifier = Modifier.centeredMaxContentWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val count = state.draft.text.length
        Text(
            text = pluralStringResource(R.plurals.text_composer_char_count, count, count),
            modifier = Modifier.weight(1f).padding(start = 8.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        PasteButton(showLabels, onPaste)
        SendButton(state, showLabels, onSend)
    }
}

@Composable
private fun PasteButton(showLabel: Boolean, onPaste: () -> Unit) {
    val label = stringResource(R.string.text_composer_paste)
    val icon = painterResource(R.drawable.ic_content_paste)
    if (showLabel) {
        TextButton(onClick = onPaste) {
            Icon(icon, null, Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(label)
        }
    } else {
        IconButton(onClick = onPaste) { Icon(icon, label) }
    }
}

@Composable
private fun SendButton(state: TextComposerState, showLabel: Boolean, onSend: () -> Unit) {
    val label = stringResource(if (state.failedOpId != null) R.string.common_retry else R.string.common_send)
    if (showLabel) {
        Button(onClick = onSend, enabled = state.canSend) {
            SendIcon(state.isSending, null)
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(label)
        }
    } else {
        FilledIconButton(onClick = onSend, enabled = state.canSend) {
            SendIcon(state.isSending, label)
        }
    }
}

@Composable
private fun SendIcon(sending: Boolean, description: String?) {
    if (sending) {
        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
    } else {
        Icon(painterResource(R.drawable.ic_send), description, Modifier.size(20.dp))
    }
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MissingComposerDevice(onBack: () -> Unit, feedback: @Composable () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.device_action_quick_text)) },
                navigationIcon = { BackButton(onBack) },
            )
        },
        snackbarHost = { feedback() },
    ) { padding ->
        Text(stringResource(R.string.device_settings_missing), Modifier.fillMaxSize().padding(padding).padding(24.dp))
    }
}

private val STANDARD_BAR_HEIGHT = 64.dp
private val COMPACT_BAR_HEIGHT = 48.dp
