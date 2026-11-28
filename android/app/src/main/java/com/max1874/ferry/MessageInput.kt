package com.max1874.ferry

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.widget.EditText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ContentInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.widget.doAfterTextChanged

/** A real editor: its context menu, accessibility/IME paste action and hardware Paste shortcut
 * share one explicit command. Normal edits/IME commits never get classified as paste by size. */
private class PasteEditor(context: Context, val model: FerryViewModel) : EditText(context) {
    init {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        maxLines = 5; minLines = 1; hint = "Send to other devices"; isSaveEnabled = false
        // No platform underline. The composer draws the focus outline around the whole field.
        background = null
        val inset = (12 * resources.displayMetrics.density).toInt()
        setPadding(inset, inset, inset, inset)
        setText(model.state.value.draft); setSelection(length())
        doAfterTextChanged { val text = it.toString(); if (text != model.state.value.draft) model.updateDraft(text) }
        ViewCompat.setOnReceiveContentListener(this, arrayOf("image/*", "text/*")) { _, payload ->
            if (payload.source == ContentInfoCompat.SOURCE_CLIPBOARD && receive(payload.clip)) null else payload
        }
    }
    private fun receive(clip: ClipData): Boolean {
        if (!isEnabled || model.state.value.locked) return true
        if (clip.description.hasMimeType("image/*")) {
            val uri = (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it).uri?.takeIf { uri -> uri.scheme == "content" } }
            if (uri != null) {
                val type = (0 until clip.description.mimeTypeCount).map(clip.description::getMimeType)
                    .firstOrNull { it.startsWith("image/") && '*' !in it }
                model.pasteContent(uri.toString(), type); return true
            }
        }
        val items = (0 until clip.itemCount).map { clip.getItemAt(it) }
        if (items.isEmpty() || items.any { it.uri != null || it.intent != null || it.text == null }) return false
        val text = items.singleOrNull()?.text?.toString() ?: items.joinToString("\n") { it.text.toString() }
        if (!model.longPaste(text)) {
            val start = selectionStart.coerceIn(0, length()); val end = selectionEnd.coerceIn(0, length())
            editableText.replace(minOf(start, end), maxOf(start, end), text)
        }
        return true
    }
    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            if (clip != null && receive(clip)) return true
        }
        return super.onTextContextMenuItem(id)
    }
    private fun pasteKey(code: Int, event: KeyEvent) = !event.isAltPressed && (
        (code == KeyEvent.KEYCODE_V && (event.isCtrlPressed || event.isMetaPressed)) ||
            (code == KeyEvent.KEYCODE_INSERT && event.isShiftPressed) || code == KeyEvent.KEYCODE_PASTE)

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean =
        if (pasteKey(keyCode, event)) event.repeatCount > 0 || onTextContextMenuItem(android.R.id.paste)
        else super.onKeyShortcut(keyCode, event)
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        if (pasteKey(keyCode, event)) event.repeatCount > 0 || onTextContextMenuItem(android.R.id.paste)
        else super.onKeyDown(keyCode, event)
}

@Composable
internal fun MessageInput(state: FerryUiState, model: FerryViewModel, modifier: Modifier, onFocus: (Boolean) -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val focus by rememberUpdatedState(onFocus)
    AndroidView(modifier = modifier, factory = { PasteEditor(it, model).apply { setOnFocusChangeListener { _, has -> focus(has) } } }, update = {
        // In the managed timeline the field is the prompt, or the optional caption of a file turn.
        it.isEnabled = state.files.isEmpty() || (state.timelineProtected && state.agent.pending == null)
        it.hint = if (!state.timelineProtected) "Send to other devices" else if (state.files.isNotEmpty() || state.agent.media != null) "Optional caption"
            else "Message the AI connector"
        it.setTextColor(colors.onSurface.toArgb()); it.setHintTextColor(colors.onSurfaceVariant.toArgb())
        // Native editing updates the model synchronously. Only programmatic draft resets write back.
        val current = model.state.value.draft
        if (it.text.toString() != current) { it.setText(current); it.setSelection(it.length()) }
    })
}
