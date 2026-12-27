package com.max1874.ferry

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** Asked before any Save starts; Cancel starts nothing. */
@Composable
internal fun DownloadConfirmDialog(ask: DownloadAsk, cancel: () -> Unit, download: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, title = { Text(ask.title) }, text = { Text(ask.detail) },
        confirmButton = { TextButton(download) { Text("Download") } },
        dismissButton = { TextButton(cancel) { Text("Cancel") } })
}

/** Progress and completion stay visible even when the system notification permission is off. */
@Composable
internal fun DownloadFeedback(state: FerryUiState, model: FerryViewModel) {
    val progress = state.downloadProgress
    val saved = state.savedDownload
    val error = state.downloadError
    if (progress == null && saved == null && error == null) return
    if (progress == null && saved != null) LaunchedEffect(saved) {
        kotlinx.coroutines.delay(6000)
        model.dismissDownloadFeedback(saved)
    }
    val percent = progress?.total?.let { downloadStep(progress.written, it).toInt() }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium,
        color = if (error != null) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(when {
                        progress != null -> "Downloading ${progress.name}…" + (percent?.let { " $it%" } ?: "")
                        error != null -> "Download failed"
                        else -> "Download complete"
                    }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(progress?.let { byteCount(it.written) } ?: error ?: "${saved!!.name} · ${if (saved.photo) "Pictures" else "Downloads"}/Ferry",
                        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (progress != null) TextButton({ model.cancelDownload(progress.id) }) { Text("Cancel") }
                else {
                    if (saved != null) TextButton({ model.openDownload(saved) }) { Text("Open") }
                    TextButton({ model.dismissDownloadFeedback() }) { Text("Dismiss") }
                }
            }
            if (progress != null) {
                if (percent == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
                else LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

/** The row keeps its Open action after the transient completion banner is dismissed. */
@Composable
internal fun RowDownloadFeedback(key: String, state: FerryUiState, model: FerryViewModel, interactive: Boolean = true) {
    val progress = state.downloadProgress?.takeIf { it.id == key }
    val saved = state.savedDownloads[key]
    if (progress == null && saved == null) return
    val enabled = interactive && !state.locked
    Column(Modifier.fillMaxWidth().padding(horizontal = 6.dp).semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (progress == null) "Saved" else progress.total?.let { "${downloadStep(progress.written, it)}%" }
                ?: byteCount(progress.written), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            if (progress != null) TextButton({ model.cancelDownload(key) }, enabled = enabled) { Text("Cancel") }
            else TextButton({ model.openSavedDownload(key) }, enabled = enabled) { Text("Open") }
        }
        if (progress != null) {
            if (progress.total == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { downloadStep(progress.written, progress.total) / 100f }, modifier = Modifier.fillMaxWidth())
        }
    }
}
