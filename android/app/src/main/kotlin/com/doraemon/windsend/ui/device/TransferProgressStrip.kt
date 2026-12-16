package com.doraemon.windsend.ui.device

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.transfer.ActiveTransferState
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferFormatting
import com.doraemon.windsend.transfer.TransferPhase

@Composable
internal fun TransferProgressStrip(
    transfer: ActiveTransferState,
    onCancel: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = tween(durationMillis = SIZE_ANIMATION_MS, easing = FastOutSlowInEasing),
            )
            .padding(start = 16.dp, end = 8.dp, bottom = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val headline = if (transfer.phase == TransferPhase.PREPARING || transfer.currentFileName.isBlank()) {
                stringResource(
                    if (transfer.direction == TransferDirection.DOWNLOAD) {
                        R.string.transfer_preparing_download
                    } else {
                        R.string.transfer_preparing
                    },
                )
            } else {
                val arrow = if (transfer.direction == TransferDirection.DOWNLOAD) "↓" else "↑"
                "$arrow ${transfer.currentFileName}"
            }
            Text(
                text = headline,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = onCancel,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Close,
                    contentDescription = stringResource(R.string.transfer_cancel),
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        val fraction = transfer.progressFraction
        if (fraction != null) {
            val animatedFraction by animateFloatAsState(
                targetValue = fraction.coerceIn(0f, 1f),
                animationSpec = ProgressIndicatorDefaults.ProgressAnimationSpec,
                label = "transferProgress",
            )
            LinearProgressIndicator(
                progress = { animatedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
            )
        }

        if (transfer.phase == TransferPhase.TRANSFERRING) {
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val sizeProgress = buildString {
                    append(TransferFormatting.formatBytes(transfer.transferredBytes))
                    append(" / ")
                    append(TransferFormatting.formatBytes(transfer.totalBytes))
                    if (transfer.totalFiles > 1) {
                        append(" · ")
                        append("${transfer.completedFiles}/${transfer.totalFiles}")
                    }
                }
                Text(
                    text = sizeProgress,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                val relayLabel = if (transfer.connectionMode == ConnectionMode.RELAY) {
                    stringResource(R.string.transfer_mode_relay)
                } else {
                    null
                }
                val speedAndPercent = buildString {
                    if (relayLabel != null) {
                        append(relayLabel)
                        append(" · ")
                    }
                    append("${TransferFormatting.formatPercent(fraction ?: 0f)}%")
                    if (transfer.bytesPerSecond > 0L) {
                        append(" · ")
                        append(TransferFormatting.formatSpeed(transfer.bytesPerSecond))
                    }
                }
                Text(
                    text = speedAndPercent,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
    }
}

private const val SIZE_ANIMATION_MS = 180
