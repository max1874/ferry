package com.max1874.ferry

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.window.DialogProperties

/** A reviewed copy. No composer draft, source message or current timeline is modified. */
data class MessageForward(val sources: List<FerryMessage>, val sourceTimeline: String, val targetId: String? = null,
                          val busy: Boolean = false, val submitted: Boolean = false, val complete: Boolean = false,
                          val unknown: Boolean = false, val receipt: String? = null, val receiptTarget: TimelineInfo? = null,
                          val message: String? = null, val completedCount: Int = 0,
                          val stopping: Boolean = false, val id: String = java.util.UUID.randomUUID().toString(),
                          val context: MessageActionContext? = null)

internal val MessageForward.allText: Boolean get() = sources.all { it is FerryMessage.Text }

internal fun forwardDestinations(timelines: List<TimelineInfo>, source: String, allowAgent: Boolean = true): List<TimelineInfo> =
    timelines.filter { it.id != source && (allowAgent || !it.protected) }.distinctBy { it.id }

/** Polling may update tags or an Agent file's menu; those do not change the copied content. */
internal fun forwardSourceMatches(source: FerryMessage, current: FerryMessage?): Boolean =
    current != null && source.id == current.id && source.sequence == current.sequence && when (source) {
        is FerryMessage.Text -> current is FerryMessage.Text && source.text == current.text && source.editSequence == current.editSequence
        is FerryMessage.File -> current is FerryMessage.File && source.file == current.file
    }

internal fun forwardCopyMatches(source: FerryMessage, copied: FerryMessage): Boolean =
    source.id != copied.id && when (source) {
        is FerryMessage.Text -> copied is FerryMessage.Text && source.text == copied.text
        is FerryMessage.File -> copied is FerryMessage.File && source.file.name == copied.file.name &&
            source.file.mediaType == copied.file.mediaType && source.file.size == copied.file.size
    }

@Composable
internal fun ForwardMessageDialog(panel: MessageForward, state: FerryUiState, model: FerryViewModel) {
    val destinations = forwardDestinations(state.timelines, panel.sourceTimeline, allowAgent = panel.allText)
    val target = destinations.find { it.id == panel.targetId }
    val sameContext = panel.context == state.messageActionContext
    AlertDialog(
        onDismissRequest = model::cancelForward,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(if (panel.sources.size == 1) "Forward message" else "Forward ${panel.sources.size} messages") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!panel.complete && !panel.unknown && sameContext) {
                    Text("Choose a timeline", style = MaterialTheme.typography.titleSmall)
                    for (timeline in destinations) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = target?.id == timeline.id, onClick = { model.chooseForwardTarget(timeline.id) }, enabled = !panel.busy && panel.completedCount == 0)
                        TextButton({ model.chooseForwardTarget(timeline.id) }, enabled = !panel.busy && panel.completedCount == 0) {
                            Text(if (timeline.protected) "${timeline.name} · Agent" else timeline.name)
                        }
                    }
                    if (destinations.isEmpty()) Text("No other active timeline is available.")
                    if (target?.protected == true)
                        Text("Forward shares each selected text with the configured AI connector and submits a separate turn.",
                            style = MaterialTheme.typography.bodySmall)
                }
                if (panel.busy && panel.sources.size > 1) Text("${panel.completedCount} of ${panel.sources.size} forwarded.")
                if (!sameContext && !panel.busy && !panel.complete && !panel.unknown) Text("Results changed. Close and review the messages before forwarding.")
                panel.message?.let { Text(it, color = if (panel.complete) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            when {
                panel.unknown && panel.receipt != null -> TextButton(model::checkForwardOutcome, enabled = !panel.busy) {
                    Text(if (panel.busy) "Checking…" else "Check receipt")
                }
                !panel.complete && !panel.unknown -> TextButton(model::forwardMessage, enabled = sameContext && target != null && !panel.busy) {
                    Text(if (panel.busy) "Forwarding…" else if (target?.protected == true) "Forward to Agent" else "Forward")
                }
            }
        },
        dismissButton = {
            if (panel.busy) TextButton(model::stopForward, enabled = !panel.stopping) { Text(if (panel.stopping) "Stopping…" else "Stop") }
            else TextButton(model::cancelForward) { Text(if (panel.complete || panel.unknown) "Close" else "Cancel") }
        },
    )
}
