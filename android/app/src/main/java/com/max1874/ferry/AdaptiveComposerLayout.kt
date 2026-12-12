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
    onCollapsedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    leadingActions: @Composable () -> Unit,
    editor: @Composable () -> Unit,
    trailingActions: @Composable () -> Unit,
) {
    Layout(modifier = modifier, content = {
        Box { leadingActions() }
        Box { editor() }
        Box { trailingActions() }
    }) { children, constraints ->
        val width = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val leading = children[0].measure(loose)
        val trailing = children[2].measure(loose)
        val inlineWidth = width - leading.width - trailing.width - 2 * gap
        val needsStacked = inlineWidth < minimumInlineEditorWidth()
        // A resting compact editor keeps a native-sized touch target; focusing restores the writing area.
        val collapsed = needsStacked && !editorFocused() && inlineWidth >= 48.dp.toPx()
        onCollapsedChange(collapsed)
        val inline = !needsStacked || collapsed
        val controlsFit = leading.width + gap + trailing.width <= width
        val controlsHeight = if (controlsFit) maxOf(leading.height, trailing.height)
            else leading.height + gap + trailing.height
        val editorWidth = if (inline) inlineWidth else width
        val editorMaxHeight = if (inline || !constraints.hasBoundedHeight) constraints.maxHeight
            else (constraints.maxHeight - controlsHeight - gap).coerceAtLeast(0)
        val input = children[1].measure(loose.copy(
            minWidth = editorWidth, maxWidth = editorWidth, maxHeight = editorMaxHeight,
        ))
        val height = constraints.constrainHeight(
            if (inline) maxOf(input.height, leading.height, trailing.height)
            else input.height + gap + controlsHeight,
        )
        layout(width, height) {
            if (inline) {
                leading.placeRelative(0, height - leading.height)
                input.placeRelative(leading.width + gap, height - input.height)
                trailing.placeRelative(width - trailing.width, height - trailing.height)
            } else {
                input.placeRelative(0, 0)
                val controlsTop = input.height + gap
                leading.placeRelative(0, controlsTop + if (controlsFit) controlsHeight - leading.height else 0)
                trailing.placeRelative(width - trailing.width,
                    controlsTop + if (controlsFit) controlsHeight - trailing.height else leading.height + gap)
            }
        }
    }
}
