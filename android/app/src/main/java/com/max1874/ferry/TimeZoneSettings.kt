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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.time.Instant

/** Display preferences never change an instant, an expiration or any exported content. */
@Composable
internal fun TimeZoneSettings(state: FerryUiState, model: FerryViewModel) {
    val display = state.display
    val system = LocalSystemTimeZone.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionTitle("Time display", "This device")
        Text("Times are saved in UTC. These options only change how times are shown.", style = MaterialTheme.typography.bodySmall)
        CheckOption("Use a custom time zone on this device", display.customTimeZone, enabled = !state.locked) {
            model.updateDisplay(display.copy(customTimeZone = it))
        }
        if (display.customTimeZone) {
            Text("Device time zone", style = MaterialTheme.typography.labelLarge)
            TimeZoneChoice("Device time zone", display.deviceTimeZone, !state.locked, state.lockConfigured) {
                model.updateDisplay(display.copy(deviceTimeZone = it))
            }
            Text("Only changes how times are shown on this device.", style = MaterialTheme.typography.bodySmall)
            if (!FerryTimeZones.supported(display.deviceTimeZone))
                Text("This time zone is unavailable on this device. Times follow Android's time zone: " +
                    FerryTimeZones.label(system.id) + ". Your choice is kept. Choose another time zone or update Android.",
                    style = MaterialTheme.typography.bodySmall)
        } else {
            Text("This device follows Android's time zone: " + FerryTimeZones.label(system.id) + ".",
                style = MaterialTheme.typography.bodySmall)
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
    val choices = remember(query, selected) { FerryTimeZones.choices(selected, query) }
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
