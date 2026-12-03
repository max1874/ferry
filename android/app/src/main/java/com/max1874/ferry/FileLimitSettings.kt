package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

data class FileLimitPanel(val loaded: Boolean = false, val busy: Boolean = false, val error: String? = null, val notice: String? = null)

@Composable
fun FileLimitSettings(state: FerryUiState, model: FerryViewModel) {
    val panel = state.fileLimit
    val current = state.maxFileBytes
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Maximum file size", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        Text("Applies to every device on this server. Existing files remain available after lowering the limit.")
        if (state.currentDevice == null) {
            Text("Connect to a server to manage the maximum file size.")
            return@Column
        }
        Text(when {
            panel.busy -> "Checking server…"
            panel.loaded -> "${FileLimitFormat.formatLimit(current)} per file"
            else -> "Maximum file size is unavailable."
        })
        val editable = panel.loaded && !panel.busy
        if (panel.loaded) key(state.serverAddress, state.currentDevice?.id, current) {
            val initial = remember { FileLimitFormat.editable(current) }
            var text by remember { mutableStateOf(initial.first) }
            var unit by remember { mutableStateOf(initial.second) }
            var fraction by remember { mutableFloatStateOf(FileLimitFormat.fractionFor(current).toFloat()) }
            val bytes = FileLimitFormat.parse(text, unit)
            fun edit(newText: String, newUnit: FileLimitFormat.SizeUnit) {
                text = newText; unit = newUnit
                FileLimitFormat.parse(newText, newUnit)?.let { fraction = FileLimitFormat.fractionFor(it).toFloat() }
            }
            Slider(fraction, { f ->
                fraction = f
                val (snapped, snappedUnit) = FileLimitFormat.editable(FileLimitFormat.bytesAt(f.toDouble()))
                text = snapped; unit = snappedUnit
            }, Modifier.fillMaxWidth().semantics { contentDescription = "Maximum file size" }, enabled = editable)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { edit(it, unit) }, Modifier.weight(1f), enabled = editable, singleLine = true, label = { Text("Size") },
                    isError = bytes == null, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                var menu by remember { mutableStateOf(false) }
                Box {
                    OutlinedButton({ menu = true }, Modifier.semantics { contentDescription = "Unit: ${unit.label}" }, enabled = editable) { Text(unit.label) }
                    DropdownMenu(menu && editable, { menu = false }) {
                        FileLimitFormat.SizeUnit.entries.forEach { option -> DropdownMenuItem({ Text(option.label) }, { menu = false; edit(text, option) }) }
                    }
                }
            }
            if (bytes == null) Text("Enter a size from 1 B to ${FileLimitFormat.formatLimit(FerryFileLimit.MAX_BYTES)}.", color = MaterialTheme.colorScheme.error)
            Button({ bytes?.let(model::saveFileLimit) }, enabled = editable && bytes != null && bytes != current) { Text("Save") }
        }
        panel.notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        panel.error?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error) }
        if (!panel.loaded && !panel.busy) TextButton(model::requestFileLimit) { Text("Retry") }
    }
}
