package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

/** Status, feedback, the latest receipt and the command tray above the composer in the managed timeline. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AgentBar(state: FerryUiState, model: FerryViewModel) {
    val agent = state.agent
    val pending = agent.pending
    var abandon by remember { mutableStateOf(false) }
    var commands by remember { mutableStateOf(false) }
    if (abandon) AlertDialog(onDismissRequest = { abandon = false },
        title = { Text(if (agent.media != null) "Discard file draft?" else "Start a new draft?") },
        text = { Text((if (pending?.unknown == true) "The previous turn may already have run. " else "") + if (agent.media != null)
            "Discard this file set and its caption? Files already shared on Ferry will remain. Nothing will be resent."
            else "Leave it unresolved and start a new draft? Nothing will be resent.") },
        confirmButton = { TextButton({ abandon = false; model.abandonAgentTurn() }) {
            Text(if (agent.media != null) "Discard file draft" else "Start new draft", color = MaterialTheme.colorScheme.error)
        } },
        dismissButton = { TextButton({ abandon = false }) { Text("Cancel") } })
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        state.agentStatusLine()?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        agent.feedback?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        val receipt = agent.receipts.find { it.id == agent.selected }
        val problems = agent.receipts.filter { it.unavailable || it.state in setOf("failed", "cancelled", "unknown") }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val catalogue = AgentCommands.catalogue(state.agentStatus)
            if (state.agentStatus?.canOperate == true && catalogue.isNotEmpty()) Box {
                val matches = AgentCommands.matches(state.agentStatus, state.draft)
                TextButton({ commands = true }, enabled = matches.isNotEmpty() && state.agentReady && pending == null,
                    modifier = Modifier.semantics { contentDescription = "Commands — choose to fill the draft" }) { Text("Commands") }
                DropdownMenu(commands && matches.isNotEmpty(), { commands = false }) {
                    for (entry in matches) DropdownMenuItem(text = {
                        Column {
                            Text(entry.command)
                            if (entry.description.isNotBlank()) Text(entry.description, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }, onClick = { commands = false; model.chooseCommand(entry) })
                }
            }
            if (receipt != null) TextButton({ model.checkReceipt() }, enabled = !receipt.checking && pending == null) {
                Text(if (receipt.checking) "Checking…" else "Turn ${receipt.number}: ${receipt.label}")
            }
            if (pending?.unknown == true) TextButton(model::checkAgentOutcome, enabled = !pending.busy) { Text("Check receipt") }
            if ((pending?.unknown == true || agent.media != null) && pending?.busy != true) OutlinedButton({ abandon = true }) {
                Text(if (agent.media != null) "Discard file draft" else "Start a new turn")
            }
            if (state.agentStatus == null || state.agentStatus?.online == false) TextButton(model::refreshAgent) { Text("Refresh status") }
        }
        problems.firstOrNull()?.takeIf { it.id != receipt?.id }?.let {
            ErrorText("Turn ${it.number}: ${it.label}" + if (problems.size > 1) " (+${problems.size - 1} more)" else "")
        }
    }
}

/** A connector reply's one-shot choices. Using one consumes the whole menu. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReplyKeyboard(message: FerryMessage, state: FerryUiState, model: FerryViewModel) {
    val rows = message.replyMarkup ?: return
    if (!state.menuLive(message)) return
    val enabled = state.agentChoiceReady && message.id !in state.agent.used
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).semantics { contentDescription = "Reply options" },
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (line in rows) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (choice in line) OutlinedButton({ model.chooseReply(message, choice) }, enabled = enabled) { Text(choice.text) }
        }
    }
}
