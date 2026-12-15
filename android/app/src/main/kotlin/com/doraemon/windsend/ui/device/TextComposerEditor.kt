package com.doraemon.windsend.ui.device

import android.os.Build
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.view.doOnLayout
import androidx.core.widget.TextViewCompat
import androidx.core.widget.doAfterTextChanged
import com.doraemon.windsend.R

@Composable
internal fun ComposerEditor(
    state: TextComposerState,
    compact: Boolean,
    modifier: Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    val hintText = stringResource(R.string.quick_text_placeholder)
    val fontSizePx = with(LocalDensity.current) { style.fontSize.toPx() }
    val lineHeightPx = with(LocalDensity.current) { style.lineHeight.roundToPx() }

    // EditText's DynamicLayout reflows edited paragraphs and draws only visible lines.
    // IME animation changes the viewport height without rebuilding the document.
    AndroidView(
        modifier = modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = if (compact) 4.dp else 16.dp),
        factory = { context ->
            EditText(context).apply {
                // The native hierarchy would parcel every undo operation as well as the text.
                isSaveEnabled = false
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                background = null
                setPadding(0, 0, 0, 0)
                gravity = Gravity.START or Gravity.TOP
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_PX, fontSizePx)
                TextViewCompat.setLineHeight(this, lineHeightPx)
                letterSpacing = style.letterSpacing.value / style.fontSize.value
                hint = hintText

                state.attach(EditTextDraft(this))
                doAfterTextChanged { state.onTextChanged() }
                doOnLayout {
                    if (requestFocus()) SoftwareKeyboardControllerCompat(this).show()
                }
            }
        },
        onRelease = { state.detach() },
        update = { editor ->
            editor.setTextColor(colors.onSurface.toArgb())
            editor.setHintTextColor(colors.outline.toArgb())
            editor.highlightColor = colors.primary.copy(alpha = SELECTION_ALPHA).toArgb()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                editor.textCursorDrawable?.mutate()?.setTint(colors.primary.toArgb())
            }
        },
    )
}

private class EditTextDraft(private val editor: EditText) : ComposerDraft {
    override val content: CharSequence get() = editor.text
    override val selection: TextRange get() = TextRange(editor.selectionStart, editor.selectionEnd)

    override fun restore(snapshot: DraftSnapshot) {
        editor.setText(snapshot.text)
        editor.setSelection(snapshot.selection.start, snapshot.selection.end)
    }

    override fun replace(start: Int, endExclusive: Int, text: String) {
        editor.beginBatchEdit()
        try {
            // A toolbar edit commits any composing region before changing its offsets.
            BaseInputConnection.removeComposingSpans(editor.text)
            editor.text.replace(start, endExclusive, text)
            editor.setSelection(start + text.length)
        } finally {
            editor.endBatchEdit()
        }
        editor.requestFocus()
    }
}

private const val SELECTION_ALPHA = 0.4f
