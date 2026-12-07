package com.max1874.ferry

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** A reviewed copy. No composer draft, source message or current timeline is modified. */
data class MessageForward(val source: FerryMessage.Text, val sourceTimeline: String, val targetId: String? = null,
                          val busy: Boolean = false, val submitted: Boolean = false, val complete: Boolean = false,
                          val unknown: Boolean = false, val receipt: String? = null, val receiptTarget: TimelineInfo? = null,
                          val message: String? = null,
                          val sources: List<FerryMessage.Text> = listOf(source), val completedCount: Int = 0,
                          val stopping: Boolean = false, val id: String = java.util.UUID.randomUUID().toString())

internal fun forwardDestinations(timelines: List<TimelineInfo>, source: String): List<TimelineInfo> =
    timelines.filter { it.id != source }.distinctBy { it.id }

@Composable
internal fun ForwardMessageDialog(panel: MessageForward, state: FerryUiState, model: FerryViewModel) {
    val destinations = forwardDestinations(state.timelines, panel.sourceTimeline)
    val target = destinations.find { it.id == panel.targetId }
    AlertDialog(
        onDismissRequest = model::cancelForward,
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text(if (panel.sources.size == 1) "Forward message" else "Forward ${panel.sources.size} messages") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LazyColumn(Modifier.heightIn(max = 180.dp)) {
                    items(panel.sources, key = { it.id }) { Text(it.text, Modifier.padding(bottom = 8.dp)) }
                }
                if (!panel.complete && !panel.unknown) {
                    Text("Choose a timeline", style = MaterialTheme.typography.titleSmall)
                    if (panel.sources.size > 1) Text("Each text is forwarded separately, in timeline order.", style = MaterialTheme.typography.bodySmall)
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
                    else if (target != null) Text("Forward sends new copies to ${target.name}.", style = MaterialTheme.typography.bodySmall)
                }
                if (panel.busy && panel.sources.size > 1) Text("${panel.completedCount} of ${panel.sources.size} forwarded.")
                panel.message?.let { Text(it, color = if (panel.complete) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            when {
                panel.unknown && panel.receipt != null -> TextButton(model::checkForwardOutcome, enabled = !panel.busy) {
                    Text(if (panel.busy) "Checking…" else "Check receipt")
                }
                !panel.complete && !panel.unknown -> TextButton(model::forwardMessage, enabled = target != null && !panel.busy) {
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
