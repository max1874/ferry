package com.max1874.ferry

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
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
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.widget.doAfterTextChanged
import java.io.Closeable

/** What the message field does with content the platform hands it. */
internal enum class Received { Attach, Paste, Platform }

/** An image the user put into the field becomes an attachment whichever way it came: Paste, the keyboard (a GIF or
 * sticker) or an autofill suggestion. Text is the field's own business only for Paste, where a long one may become a
 * .txt; typed text never comes this way, and text from autofill or a text-processing action is an ordinary edit.
 * A drop is not for the field: TimelineDropHost takes every drag while the timeline shows. */
internal fun received(source: Int, image: Boolean): Received = when (source) {
    ContentInfoCompat.SOURCE_CLIPBOARD -> if (image) Received.Attach else Received.Paste
    ContentInfoCompat.SOURCE_INPUT_METHOD, ContentInfoCompat.SOURCE_AUTOFILL -> if (image) Received.Attach else Received.Platform
    else -> Received.Platform
}

/** A keyboard lends read access to its image only while the payload that carried it is reachable: the platform takes
 * the permission back when the payload is collected, and offers no call to return it sooner. Whoever reads the image
 * later holds this until the bytes are in memory. */
private class Lease(private var payload: ContentInfoCompat?) : Closeable {
    override fun close() { payload = null }
}

/** A real editor: its context menu, accessibility/IME paste action and hardware Paste shortcut
 * share one explicit command. Normal edits/IME commits never get classified as paste by size. */
private class PasteEditor(context: Context, val model: FerryViewModel) : EditText(context) {
    /** Queued files stand above the text. */
    var hasFiles = false
        set(value) { if (field != value) { field = value; placeHint() } }
    init {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        maxLines = 5; minLines = 1; isSaveEnabled = false
        // No platform underline: the composer draws the field around this text and its controls.
        background = null
        val density = resources.displayMetrics.density
        setPadding((4 * density).toInt(), (12 * density).toInt(), (4 * density).toInt(), (12 * density).toInt())
        setText(model.state.value.draft); setSelection(length())
        placeHint()
        doAfterTextChanged { placeHint(); val text = it.toString(); if (text != model.state.value.draft) model.updateDraft(text) }
        ViewCompat.setOnReceiveContentListener(this, arrayOf("image/*", "text/*")) { _, payload ->
            if (receive(payload.clip, payload.source, payload)) null else payload
        }
    }
    /** The hint rests in the middle of an empty field, and stands where the text starts while editing or under queued files. */
    private fun placeHint() {
        gravity = Gravity.CENTER_VERTICAL or if (length() == 0 && !hasFocus() && !hasFiles) Gravity.CENTER_HORIZONTAL else Gravity.START
    }
    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        placeHint()
    }
    // An ordinary field shows no hint, so its name is given to TalkBack here.
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (hint.isNullOrEmpty()) info.hintText = "Message"
    }
    // Android 12+ tells the keyboard what the listener takes and delivers what the keyboard inserts. Before that only
    // AppCompat's EditText did; this is the same wiring.
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val connection = super.onCreateInputConnection(outAttrs)
        val types = ViewCompat.getOnReceiveContentMimeTypes(this)
        if (connection == null || types == null || Build.VERSION.SDK_INT >= 31) return connection
        EditorInfoCompat.setContentMimeTypes(outAttrs, types)
        return InputConnectionCompat.createWrapper(this, connection, outAttrs)
    }
    /** True when the field took the content; false leaves it to the platform. */
    private fun receive(clip: ClipData, source: Int, payload: ContentInfoCompat? = null): Boolean {
        val image = if (!clip.description.hasMimeType("image/*")) null
            else (0 until clip.itemCount).firstNotNullOfOrNull { clip.getItemAt(it).uri?.takeIf { uri -> uri.scheme == "content" } }
        if (received(source, image != null) == Received.Platform) return false
        if (!isEnabled || model.state.value.locked) return true
        if (image != null) {
            val type = (0 until clip.description.mimeTypeCount).map(clip.description::getMimeType)
                .firstOrNull { it.startsWith("image/") && '*' !in it }
            model.pasteContent(image.toString(), type, payload?.let(::Lease)); return true
        }
        val items = (0 until clip.itemCount).map { clip.getItemAt(it) }
        if (items.isEmpty() || items.any { it.uri != null || it.intent != null || it.text == null }) return false
        val text = items.singleOrNull()?.text?.toString() ?: items.joinToString("\n") { it.text.toString() }
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, length()); val end = maxOf(selectionStart, selectionEnd).coerceIn(0, length())
        if (!model.longPaste(text, start, end)) editableText.replace(start, end, text)
        return true
    }
    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            if (clip != null && receive(clip, ContentInfoCompat.SOURCE_CLIPBOARD)) return true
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
        it.isEnabled = !state.locked && state.upload == null
        it.hint = if (state.reply != null) "Write your reply" else if (state.timelineProtected) { if (state.files.isNotEmpty() || state.agent.media != null) "Optional caption" else "Message the AI connector" } else ""
        it.setTextColor(colors.onSurface.toArgb()); it.setHintTextColor(colors.onSurfaceVariant.toArgb())
        it.hasFiles = state.files.isNotEmpty()
        // Native editing updates the model synchronously. Only programmatic draft resets write back.
        val current = model.state.value.draft
        if (it.text.toString() != current) { it.setText(current); it.setSelection(it.length()) }
    })
}
