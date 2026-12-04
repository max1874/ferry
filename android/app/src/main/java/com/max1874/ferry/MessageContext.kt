package com.max1874.ferry

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import android.view.KeyEvent

/** Observe before clickable children (links, previews) but leave their normal taps and scrolls alone. */
@Composable
internal fun Modifier.messageContext(label: String = "Message actions", open: (Offset) -> Unit): Modifier {
    val show by rememberUpdatedState(open)
    return semantics { onLongClick(label) { show(Offset.Zero); true } }
        .onPreviewKeyEvent {
            val key = it.nativeKeyEvent
            val menu = key.keyCode == KeyEvent.KEYCODE_MENU || (key.isShiftPressed && key.keyCode == KeyEvent.KEYCODE_F10)
            if (menu && key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) show(Offset.Zero)
            menu
        }.focusable().pointerInput(Unit) {
            awaitEachGesture {
                val pass = PointerEventPass.Initial
                // awaitFirstDown's default mouse filtering only admits primary clicks.
                val first = awaitPointerEvent(pass)
                val down = first.changes.firstOrNull { it.pressed && !it.previousPressed } ?: return@awaitEachGesture
                if (down.type == PointerType.Mouse && !first.buttons.isSecondaryPressed && !first.buttons.isPrimaryPressed) return@awaitEachGesture
                if (first.buttons.isSecondaryPressed) {
                    down.consume()
                } else {
                    val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                        do {
                            val event = awaitPointerEvent(pass)
                            val change = event.changes.singleOrNull()
                            if (change == null || change.id != down.id || !change.pressed || change.isConsumed ||
                                (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                        } while (true)
                        true
                    }
                    if (cancelled == true) return@awaitEachGesture
                }
                show(down.position)
                // Suppress the trailing up so a hold cannot also open a URL or start a save.
                do {
                    val event = awaitPointerEvent(pass)
                    event.changes.forEach { it.consume() }
                } while (event.changes.any { it.pressed })
            }
        }
}
