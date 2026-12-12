package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.time.Instant

/** Display preferences never change an instant, an expiration or any exported content. */
@Composable
internal fun TimeZoneSettings(state: FerryUiState, model: FerryViewModel) {
    val panel = state.timeZonePanel
    val display = state.display
    // Polls update the displayed default, but neither the draft nor the value used for a CAS.
    var draft by remember(state.serverAddress, state.currentDevice?.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(panel.notice, panel.expected) {
        if (panel.notice != null && draft == panel.expected) draft = null
    }
    val editable = state.currentDevice != null && !state.locked && !panel.busy && panel.expected != null
    val chosen = draft ?: panel.expected ?: state.serverTimeZone
    val secure = state.lockConfigured
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionTitle("Time display")
        Text("Times are saved in UTC. These options only change how times are shown.", style = MaterialTheme.typography.bodySmall)
        SettingsSectionTitle("Default timezone", "Server")
        Text("Used on all devices unless a device chooses its own time zone.", style = MaterialTheme.typography.bodySmall)
        TimeZoneChoice("Default timezone", chosen, editable, secure) { draft = it }
        if (state.currentDevice == null) Text("Connect to a server to change its default timezone.", style = MaterialTheme.typography.bodySmall)
        else {
            if (panel.busy) Text(if (panel.saving) "Saving server timezone…" else "Checking server…", style = MaterialTheme.typography.bodySmall)
            if (state.timeZoneSupported == false)
                Text("This server does not support time zone settings yet. Update it to set a default timezone. Devices following the server use UTC until then.",
                    style = MaterialTheme.typography.bodySmall)
            if (panel.expected != null && (state.serverTimeZone != panel.expected || draft != null && draft != panel.expected)) {
                Text("Current server timezone: " + FerryTimeZones.label(state.serverTimeZone), style = MaterialTheme.typography.bodySmall)
                if (state.serverTimeZone != panel.expected)
                    Text("The server timezone changed. Read the current value and review your choice before saving.",
                        style = MaterialTheme.typography.bodySmall)
            }
            Button({ draft?.let(model::saveTimeZone) }, enabled = editable && draft != null && draft != panel.expected &&
                FerryTimeZones.supported(chosen), modifier = Modifier.semantics { contentDescription = "Save default timezone" }) {
                Text("Save")
            }
            panel.notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall) }
            panel.error?.let {
                Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            if (panel.error != null || !panel.busy && panel.expected == null ||
                panel.expected != null && state.serverTimeZone != panel.expected) {
                TextButton(model::requestTimeZone, enabled = !panel.busy && !state.locked) { Text("Read current timezone") }
            }
        }
        CheckOption("Use a custom time zone on this device", display.customTimeZone, enabled = !state.locked) {
            model.updateDisplay(display.copy(customTimeZone = it))
        }
        if (display.customTimeZone) {
            Text("Device time zone", style = MaterialTheme.typography.labelLarge)
            TimeZoneChoice("Device time zone", display.deviceTimeZone, !state.locked, secure) {
                model.updateDisplay(display.copy(deviceTimeZone = it))
            }
            Text("Only changes how times are shown on this device.", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(if (state.timeZoneSupported == null) "Connect to check the server timezone. Times are shown in UTC until then."
                else "This device follows the server timezone: " + FerryTimeZones.label(state.serverTimeZone) + ".",
                style = MaterialTheme.typography.bodySmall)
        }
        if (!FerryTimeZones.supported(if (display.customTimeZone) display.deviceTimeZone else state.serverTimeZone))
            Text("This time zone is unavailable on this device. Times are shown in UTC. Choose a device time zone or update Android.",
                style = MaterialTheme.typography.bodySmall)
        state.timeZoneRefreshError?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun TimeZoneChoice(label: String, selected: String, enabled: Boolean, secure: Boolean, choose: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) open = false }
    FerryOutlinedButton({ open = true }, Modifier.fillMaxWidth().semantics {
        contentDescription = label + ": " + selected
    }, enabled = enabled) {
        Text(FerryTimeZones.label(selected), Modifier.weight(1f))
        Text("⌄")
    }
    if (open && enabled) TimeZonePicker(label, selected, secure, { open = false }) { value ->
        open = false
        choose(value)
    }
}

/** Native controls, a searchable IANA catalogue, and wrapping labels also fit narrow screens. */
@Composable
private fun TimeZonePicker(title: String, selected: String, secure: Boolean, dismiss: () -> Unit, choose: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val choices = remember(query) { FerryTimeZones.matching(FerryTimeZones.available, query) }
    val now = remember { Instant.now() }
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false,
        securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.SecureOff)) {
        FerryDialogSurface(Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp)) {
            Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(query, { query = it }, label = { Text("Search time zones") }, singleLine = true,
                    placeholder = { Text("City, region, or IANA name") }, modifier = Modifier.fillMaxWidth())
                if (choices.isEmpty()) Text("No matching time zones.")
                else LazyColumn(Modifier.weight(1f, fill = false)) {
                    items(choices, key = { it }) { zone ->
                        FerryChoiceMenuItem(text = {
                            Column {
                                Text(FerryTimeZones.label(zone))
                                Text(FerryTimeZones.offset(zone, now), style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }, selected = zone == selected, onClick = { choose(zone) },
                            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Time zone: " + zone })
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(dismiss) { Text("Cancel") }
                }
            }
        }
    }
}
