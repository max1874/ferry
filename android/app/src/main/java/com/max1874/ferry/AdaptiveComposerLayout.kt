package com.max1874.ferry

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

/**
 * Measure the controls before assigning space to the editor. Reposition the same editor instead of
 * switching Row/Column branches: a native EditText must retain its focus, selection and IME connection.
 */
@Composable
internal fun AdaptiveComposerLayout(
    minimumInlineEditorWidth: () -> Float,
    editorFocused: () -> Boolean,
    draftIsBlank: Boolean,
    hasPendingAttachments: Boolean,
    onCollapsedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    leadingActions: @Composable () -> Unit,
    editor: @Composable () -> Unit,
    trailingActions: @Composable () -> Unit,
    sendAction: @Composable () -> Unit,
) {
    Layout(modifier = modifier, content = {
        Box { leadingActions() }
        Box { editor() }
        Box { trailingActions() }
        Box { sendAction() }
    }) { children, constraints ->
        val width = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leading = children[0].measure(loose)
        val trailing = children[2].measure(loose)
        val send = children[3].measure(loose)
        // Classify the full writing layout even when Send is hidden, so its reclaimed width cannot
        // switch the composer back to wide and immediately bring the button back.
        val writingWidth = width - leading.width - trailing.width - send.width - 2 * gap
        val needsStacked = writingWidth < minimumInlineEditorWidth()
        val previewWidth = writingWidth + if (hasPendingAttachments) 0 else send.width
        // Only an unfocused, blank draft can fold; whitespace is kept in the native editor.
        val collapsed = needsStacked && !editorFocused() && draftIsBlank && previewWidth >= 48.dp.toPx()
        onCollapsedChange(collapsed)
        val showSend = !collapsed || hasPendingAttachments
        val trailingWidth = trailing.width + if (showSend) send.width else 0
        val trailingHeight = maxOf(trailing.height, if (showSend) send.height else 0)
        val inline = !needsStacked || collapsed
        val controlsFit = leading.width + gap + trailingWidth <= width
        val controlsHeight = if (controlsFit) maxOf(leading.height, trailingHeight)
            else leading.height + gap + trailingHeight
        val editorWidth = if (inline) width - leading.width - trailingWidth - 2 * gap else width
        val editorMaxHeight = if (inline || !constraints.hasBoundedHeight) constraints.maxHeight
            else (constraints.maxHeight - controlsHeight - gap).coerceAtLeast(0)
        val input = children[1].measure(loose.copy(
            minWidth = editorWidth, maxWidth = editorWidth, maxHeight = editorMaxHeight,
        ))
        val height = constraints.constrainHeight(
            if (inline) maxOf(input.height, leading.height, trailingHeight)
            else input.height + gap + controlsHeight,
        )
        layout(width, height) {
            if (inline) {
                leading.placeRelative(0, height - leading.height)
                input.placeRelative(leading.width + gap, height - input.height)
                trailing.placeRelative(width - trailingWidth, height - trailing.height)
                // Unplaced Send has no hit target or Android accessibility node.
                if (showSend) send.placeRelative(width - send.width, height - send.height)
            } else {
                input.placeRelative(0, 0)
                val controlsTop = input.height + gap
                leading.placeRelative(0, controlsTop + if (controlsFit) controlsHeight - leading.height else 0)
                val trailingTop = controlsTop + if (controlsFit) controlsHeight - trailingHeight else leading.height + gap
                trailing.placeRelative(width - trailingWidth, trailingTop + trailingHeight - trailing.height)
                if (showSend) send.placeRelative(width - send.width, trailingTop + trailingHeight - send.height)
            }
        }
    }
}
