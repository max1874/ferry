package com.max1874.ferry
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp

@Composable
internal fun IntegrationsSettings(state: FerryUiState, model: FerryViewModel) {
    androidx.compose.runtime.LaunchedEffect(state.currentDevice?.id) { model.refreshAi() }
    val panel = state.integrations
    val connected = state.currentDevice != null
    Text("API tokens", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text("Give apps access to shared timelines. Every device sees and can revoke every token; only the device that issued one can regenerate it.")
    FerryOutlinedButton({ model.openTokens() }, enabled = connected && !state.lockBusy) { Text("Manage API tokens") }
    HorizontalDivider()
    Text("Agent timeline", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text("Allow a connector on the shared Agent timeline. Enabling this won’t issue a token or send a prompt.")
    val ai = panel.ai
    if (!panel.aiSupported) Text("AI compatibility is not available on this server.") else {
        CheckOption("AI compatibility", ai?.enabled == true, enabled = ai?.canOperate == true && !panel.aiBusy) {
            model.refreshAi(enabled = it)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!panel.aiBusy && ai?.enabled == true) Box(Modifier.size(8.dp).background(
                if (ai.online) Color(0xFF6FCF97) else Color(0xFFF28B82), CircleShape))
            Text(when {
                panel.aiBusy -> "Updating…"
                ai == null -> panel.aiError ?: if (connected) "Checking AI compatibility…" else "Connect to a server to manage AI compatibility."
                else -> (if (ai.enabled) "${ai.timelineName} · Connector ${if (ai.online) "online" else "offline"}" else "Off") +
                    if (ai.canOperate) "" else " · Use an authorized device to change this setting."
            }, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val bound = ai?.takeIf { it.timelineId.isNotEmpty() }
            val binding = bound?.takeIf { it.enabled && it.canOperate }
            if (bound != null && panel.aiTokenExists != null && (binding != null || panel.aiTokenExists == true)) FerryOutlinedButton({ model.openTokens(bound.timelineId) },
                enabled = !panel.aiBusy && !state.lockBusy) { Text(if (panel.aiTokenExists == false) "Generate AI token" else "Manage AI token") }
            if (ai?.enabled == true && state.timelines.any { it.id == ai.timelineId }) FerryOutlinedButton(model::openAgent, enabled = !panel.aiBusy) {
                Text("Open " + ai.timelineName)
            }
            if (connected) FerryOutlinedButton({ model.refreshAi(); model.loadTimelines() }, enabled = !panel.aiBusy) { Text("Refresh status") }
        }
    }
    panel.notice?.let { Text(it) }
}
