package com.max1874.ferry

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

data class ExportPanel(val tree: String?, val picker: String? = null, val run: String? = null,
                       val stopping: Boolean = false, val message: String? = null) {
    val busy: Boolean get() = run != null
}

@Composable
internal fun ExportDialog(panel: ExportPanel, model: FerryViewModel) {
    var ticket by rememberSaveable { mutableStateOf<String?>(null) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        model.finishExportPick(ticket, uri?.toString())
        ticket = null
    }
    AlertDialog(onDismissRequest = model::closeExport, title = { Text("Export chat") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("Save conversa.txt and attachments to a Ferry folder. Keep Ferry open. Export again to update the transcript and save only missing attachments.")
            panel.tree?.let { Text("Parent: ${DocumentsContract.getTreeDocumentId(Uri.parse(it))}") }
            TextButton(enabled = !panel.busy && panel.picker == null, onClick = {
                ticket = model.beginExportPick()
                if (ticket != null) folder.launch(panel.tree?.let(Uri::parse))
            }) { Text(if (panel.tree == null) "Choose folder" else "Change folder") }
            if (panel.busy) LinearProgressIndicator()
            panel.message?.let { Text(it) }
        }
    }, confirmButton = {
        if (panel.busy) TextButton(enabled = !panel.stopping, onClick = model::stopExport) { Text("Stop") }
        else TextButton(enabled = panel.tree != null && panel.picker == null, onClick = model::exportChat) {
            Text(if (panel.message == null) "Export" else "Export again")
        }
    }, dismissButton = { TextButton(enabled = !panel.busy, onClick = model::closeExport) { Text("Close") } })
}
