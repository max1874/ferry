package com.max1874.ferry

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** What became of shares after their screen closed. Only a failure or something worth knowing appears. */
@Composable
internal fun ShareOutcomeDialog(state: FerryUiState, model: FerryViewModel) {
    val settled by ShareOutbox.settled.collectAsStateWithLifecycle()
    val items by model.shareOutcomes.collectAsStateWithLifecycle()
    // Also after an unlock, and after the sign-in the shares belong to ended.
    LaunchedEffect(settled, state.locked, state.phase, state.currentDevice?.id) { model.refreshShares() }
    if (items.isNotEmpty() && !state.locked) ShareOutcomeDialog(items, model::retryShares, model::removeShares, model::postponeShares)
}

@Composable
internal fun ShareOutcomeDialog(items: List<OutboxItem>, retry: () -> Unit, remove: () -> Unit, postpone: () -> Unit) {
    val failed = items.filter { it.outcome?.failed == true }
    AlertDialog(onDismissRequest = postpone,
        title = { Text(when (failed.size) {
            0 -> "Your share was sent"
            1 -> "“${failed[0].name}” wasn’t sent to ${failed[0].timeline.name}"
            else -> "${failed.size} shared items weren’t sent"
        }) },
        text = { Text(items.mapNotNull { it.outcome?.message }.distinct().joinToString("\n")) },
        confirmButton = { if (failed.isEmpty()) TextButton(remove) { Text("OK") } else TextButton(retry) { Text("Try again") } },
        dismissButton = { if (failed.isNotEmpty()) Row {
            TextButton(postpone) { Text("Not now") }
            TextButton(remove) { Text("Don’t send", color = MaterialTheme.colorScheme.error) }
        } })
}
