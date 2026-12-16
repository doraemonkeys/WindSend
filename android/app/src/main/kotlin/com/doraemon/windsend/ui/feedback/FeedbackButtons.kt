package com.doraemon.windsend.ui.feedback

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.feedback.FileActions

internal val FEEDBACK_BUTTON_VERTICAL_PADDING = 4.dp

internal enum class FeedbackButtonKind(@StringRes val label: Int) {
    COPY(R.string.history_action_copy),
    OPEN(R.string.feedback_action_open),
    SHARE(R.string.feedback_action_share),
    DIAGNOSTICS(R.string.feedback_action_diagnostics),
}

@Composable
internal fun FileActionButtons(
    files: FileActions,
    launchers: FeedbackLaunchers,
    color: Color,
    showLabels: Boolean,
    modifier: Modifier = Modifier,
) {
    FeedbackButton(FeedbackButtonKind.OPEN, color, showLabels, modifier) { launchers.open(files.open) }
    files.share?.let { share ->
        FeedbackButton(FeedbackButtonKind.SHARE, color, showLabels, modifier) { launchers.share(share) }
    }
}

@Composable
internal fun FeedbackButton(
    kind: FeedbackButtonKind,
    color: Color,
    showLabels: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val label = stringResource(kind.label)
    @Composable
    fun Glyph(description: String?) {
        val size = Modifier.size(20.dp)
        when (kind) {
            FeedbackButtonKind.COPY -> Icon(painterResource(R.drawable.ic_content_copy), description, size, tint = color)
            FeedbackButtonKind.OPEN -> Icon(painterResource(R.drawable.ic_open_in_new), description, size, tint = color)
            FeedbackButtonKind.SHARE -> Icon(Icons.Outlined.Share, description, size, tint = color)
            FeedbackButtonKind.DIAGNOSTICS -> Icon(painterResource(R.drawable.ic_bug_report), description, size, tint = color)
        }
    }

    if (showLabels) {
        TextButton(
            onClick = onClick,
            colors = ButtonDefaults.textButtonColors(contentColor = color),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = FEEDBACK_BUTTON_VERTICAL_PADDING),
        ) {
            Glyph(null)
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
    } else {
        IconButton(onClick = onClick, modifier = modifier) { Glyph(label) }
    }
}
