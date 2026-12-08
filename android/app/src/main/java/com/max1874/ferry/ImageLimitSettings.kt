package com.max1874.ferry

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun ImageLimitSettings(state: FerryUiState, model: FerryViewModel, draft: Long?, onDraftChange: (Long) -> Unit) {
    val panel = state.imageLimit
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSectionTitle("Maximum image size", "Server")
        Text("Larger photos are sent as ordinary files with their original name and bytes. This affects new sends on every timeline.")
        if (state.currentDevice == null) {
            Text("Connect to a server to manage the maximum image size.")
            return@Column
        }
        if (!state.features.imageLimit) {
            Text(if (state.sessionInfoLoaded) "Update this server to change the maximum image size." else "Checking server…")
            return@Column
        }
        Text(when {
            panel.busy -> "Checking server…"
            panel.loaded -> "${FerryImageLimit.label(state.maxImageBytes)} per image"
            else -> "Maximum image size is unavailable."
        })
        if (panel.loaded) {
            val selected = draft ?: state.maxImageBytes
            val editable = !panel.busy && !state.locked
            Slider(
                value = selected.toFloat() / FerryImageLimit.MIB,
                onValueChange = { onDraftChange(it.roundToInt().coerceIn(1, 64) * FerryImageLimit.MIB) },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Maximum image size" },
                enabled = editable, valueRange = 1f..64f, steps = 62,
            )
            Text(FerryImageLimit.label(selected))
            Text("1–64 MiB. Only Save changes the server; the example above follows this draft.", style = MaterialTheme.typography.bodySmall)
            Button({ model.saveImageLimit(selected) }, enabled = editable && selected != state.maxImageBytes,
                modifier = Modifier.semantics { contentDescription = "Save maximum image size" }) { Text("Save") }
        }
        panel.notice?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        panel.error?.let {
            Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
        }
        if (!panel.loaded && !panel.busy) TextButton(model::requestImageLimit) { Text("Retry image limit") }
    }
}
