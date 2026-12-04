package com.max1874.ferry

import android.app.Activity
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

internal enum class PickKind { Photos, Files, HeaderPhoto, Save, GroupZip, Folder, ExportZip }
internal data class DownloadSelection(val id: String, val file: FerryFile)
internal data class PickRequest(val kind: PickKind, val ticket: String? = null, val download: DownloadSelection? = null, val group: GroupSave? = null, val zip: ExportZip? = null)

/** Registrations survive removal of the private composition. Request contents live only in the ViewModel. */
internal class FerryPickers(activity: ComponentActivity, private val model: FerryViewModel) {
    private val photos = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_QUEUED_FILES)) {
        model.pickerResult(PickKind.Photos, it.map { uri -> uri.takeIf { it.scheme == "content" }?.toString() })
    }
    private val files = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        model.pickerResult(PickKind.Files, it.map { uri -> uri.takeIf { it.scheme == "content" }?.toString() })
    }
    private val photo = activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        model.pickerResult(PickKind.HeaderPhoto, listOfNotNull(it?.takeIf { it.scheme == "content" }?.toString()))
    }
    private val save = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.pickerResult(PickKind.Save, listOfNotNull(it.data?.data?.takeIf { uri ->
            it.resultCode == Activity.RESULT_OK && uri.scheme == "content" }?.toString()))
    }

    private val groupZip = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.pickerResult(PickKind.GroupZip, listOfNotNull(it.data?.data?.takeIf { uri ->
            it.resultCode == Activity.RESULT_OK && uri.scheme == "content" }?.toString()))
    }
    private val exportZip = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.pickerResult(PickKind.ExportZip, listOfNotNull(it.data?.data?.takeIf { uri ->
            it.resultCode == Activity.RESULT_OK && uri.scheme == "content" }?.toString()))
    }
    private val folder = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        model.pickerResult(PickKind.Folder, listOfNotNull(it?.takeIf { uri -> uri.scheme == "content" }?.toString()))
    }
    fun launchExport(zip: ExportZip) = launch(PickKind.ExportZip, zip = zip)

    fun launchGroup(group: GroupSave) = launch(PickKind.GroupZip, group = group)

    fun launch(kind: PickKind, download: DownloadSelection? = null, group: GroupSave? = null, zip: ExportZip? = null) {
        if (!model.startPicker(kind, download, group, zip)) return
        try {
            when (kind) {
                PickKind.Photos -> photos.launch(PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo).setOrderedSelection(true).build())
                PickKind.Files -> files.launch(arrayOf("*/*"))
                PickKind.HeaderPhoto -> photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                PickKind.Folder -> folder.launch(model.state.value.export?.tree?.let(android.net.Uri::parse))
                PickKind.ExportZip -> exportZip.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, zip!!.name)
                })
                PickKind.GroupZip -> groupZip.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, "Ferry-group-${group!!.batch.take(8)}.zip")
                })
                PickKind.Save -> save.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = download!!.file.mediaType.ifBlank { "application/octet-stream" }
                    putExtra(Intent.EXTRA_TITLE, download.file.name)
                })
            }
        } catch (error: Exception) { model.pickerFailed(error.message ?: "Could not open the system picker.") }
    }
}
