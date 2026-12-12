package com.max1874.ferry

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp

/**
 * Select text: a long-press on a bubble opens the message menu, so part of a message's text is selected in a
 * dialog that shows the whole text. Offered for a chat message that has text, outside bulk selection.
 */
internal fun FerryUiState.offersSelectText(message: FerryMessage): Boolean =
    message is FerryMessage.Text && message.text.isNotEmpty() && bulkRecall == null && !locked

/** The open dialog's message with its current text: an edit shows through, and a message that is gone closes it. */
internal val FerryUiState.selectTextTarget: FerryMessage.Text? get() =
    selectText?.let { id -> visibleActionMessages.find { it.id == id } as? FerryMessage.Text }?.takeIf(::offersSelectText)

/** The message's whole text, where the system selection handles and their Copy work on any part of it. */
@Composable
internal fun SelectTextDialog(message: FerryMessage.Text, display: DisplayOptions, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text("Select text") },
        text = {
            // Keyed by the text: when the message is edited underneath, the dialog shows the current text and
            // selection starts over, instead of keeping handles on offsets of text that no longer exists.
            key(message.text) {
                SelectionContainer(Modifier.verticalScroll(rememberScrollState())) {
                    Text(message.text, fontSize = display.size.sp.sp, lineHeight = (display.size.sp + 7).sp)
                }
            }
        },
        confirmButton = { TextButton(close) { Text("Close") } })
}
