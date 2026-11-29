package com.max1874.ferry

import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

/** Null required = not loaded, never "no password". Separate from both device auth and local lock. */
data class AccessPanel(val required: Boolean? = null, val busy: Boolean = false, val error: String? = null)

internal enum class PickKind { Photos, Files, HeaderPhoto, Save, Folder, GroupZip }
internal data class PickRequest(val kind: PickKind, val ticket: String? = null, val message: FerryMessage.File? = null,
                                val group: GroupSave? = null)

/** Stable registrations even when the private composition is removed. Request identity lives only in
 * the retained model: rotation can finish a request, process recreation cannot resurrect one. */
internal class Pickers(activity: ComponentActivity, private val model: FerryViewModel) {
    private val photos = activity.registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_QUEUED_FILES)) {
        model.pickerResult(PickKind.Photos, it.map { uri -> uri.takeIf { it.scheme == "content" }?.toString() })
    }
    private val files = activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        model.pickerResult(PickKind.Files, it.map { uri -> uri.takeIf { it.scheme == "content" }?.toString() })
    }
    private val photo = activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) {
        model.pickerResult(PickKind.HeaderPhoto, listOfNotNull(it?.takeIf { uri -> uri.scheme == "content" }?.toString()))
    }
    private val save = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.pickerResult(PickKind.Save, listOfNotNull(it.data?.data?.takeIf { uri ->
            it.resultCode == android.app.Activity.RESULT_OK && uri.scheme == "content" }?.toString()))
    }
    private val groupZip = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.pickerResult(PickKind.GroupZip, listOfNotNull(it.data?.data?.takeIf { uri ->
            it.resultCode == android.app.Activity.RESULT_OK && uri.scheme == "content" }?.toString()))
    }
    private val folder = activity.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        model.pickerResult(PickKind.Folder, listOfNotNull(it?.takeIf { uri -> uri.scheme == "content" }?.toString()))
    }

    fun launch(kind: PickKind, message: FerryMessage.File? = null, group: GroupSave? = null) {
        // Android 10+: Save goes into public Downloads with the system's download notifications, without a picker.
        if (model.systemDownloads && kind == PickKind.Save) { model.saveToDownloads(requireNotNull(message)); return }
        if (model.systemDownloads && kind == PickKind.GroupZip) { model.saveGroupToDownloads(requireNotNull(group)); return }
        if (!model.startPicker(kind, message, group)) return
        try {
            when (kind) {
                PickKind.Photos -> photos.launch(PickVisualMediaRequest.Builder().setMediaType(ActivityResultContracts.PickVisualMedia.ImageAndVideo).setOrderedSelection(true).build())
                PickKind.Files -> files.launch(arrayOf("*/*"))
                PickKind.HeaderPhoto -> photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                PickKind.Folder -> folder.launch(model.state.value.export?.tree?.let(android.net.Uri::parse))
                PickKind.GroupZip -> groupZip.launch(android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(android.content.Intent.EXTRA_TITLE, requireNotNull(group).zipName)
                })
                PickKind.Save -> save.launch(android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(android.content.Intent.CATEGORY_OPENABLE)
                    type = requireNotNull(message).file.mediaType
                    putExtra(android.content.Intent.EXTRA_TITLE, message.file.name)
                })
            }
        } catch (_: android.content.ActivityNotFoundException) {
            model.pickerResult(kind, emptyList()); model.settingsNotice("No system picker available.")
        }
    }
}

internal sealed interface TimelineEntry {
    val key: String
    data class Batch(val batch: String, val members: List<FerryMessage.File>) : TimelineEntry { override val key = "batch:$batch" }
    data class Item(val message: FerryMessage) : TimelineEntry { override val key = message.id }

    fun containsMessage(id: String) = when (this) {
        is Batch -> members.any { it.id == id }
        is Item -> message.id == id
    }
}

internal fun timelineEntries(messages: List<FerryMessage>, group: Boolean): List<TimelineEntry> {
    if (!group) return messages.map { TimelineEntry.Item(it) }
    val batches = messages.filterIsInstance<FerryMessage.File>().filter { it.batchId != null }.groupBy { it.batchId }
    return buildList {
        for (message in messages) {
            val batch = (message as? FerryMessage.File)?.batchId
            val members = batch?.let { batches[it] }
            // Anchor the bubble at its newest member in either sort direction. An
            // older sibling must not move the bubble across intervening messages.
            // A lone listed member of an explicit batch already has its final layout.
            if (batch == null || members == null) add(TimelineEntry.Item(message))
            else if (message.sequence == maxOf(members.first().sequence, members.last().sequence)) {
                add(TimelineEntry.Batch(batch, members))
            }
        }
    }
}
