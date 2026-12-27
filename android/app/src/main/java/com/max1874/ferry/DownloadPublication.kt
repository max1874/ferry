package com.max1874.ferry

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** [photo]: in the photo collection rather than Downloads. */
data class SavedDownload(val name: String, val uri: String, val photo: Boolean = false) {
    val folder get() = if (photo) "Pictures/Ferry" else "Downloads/Ferry"
}

/** A save of one message's file; [photo]: into the photo collection. */
data class MessageSave(val messageId: String, val photo: Boolean)

internal fun groupDownloadKey(batch: String) = "group:$batch"
data class DownloadProgress(val id: String, val name: String, val written: Long, val total: Long?)

/**
 * Keep an Android Downloads entry pending until the authenticated transfer has finished and its byte checks
 * have succeeded. The same publication boundary serves one file, a group ZIP and a full export ZIP.
 * The transfer still owns its HTTP checks and SAF cleanup; this also covers failure while publishing.
 */
internal suspend fun publishDownload(
    system: DownloadHost?,
    content: ContentStore,
    key: String,
    name: String,
    uri: String,
    total: Long?,
    progress: (Long) -> Unit = {},
    transfer: suspend ((Long) -> Unit) -> Unit,
) {
    val context = currentCoroutineContext()
    var published = false
    var shown = -1L
    val report: (Long) -> Unit = { written ->
        context.ensureActive()
        val step = downloadStep(written, total)
        if (shown != step) {
            shown = step
            runCatching { system?.progress(key, name, written, total) }
            progress(written)
        }
    }
    try {
        report(0)
        transfer(report)
        currentCoroutineContext().ensureActive()
        system?.publish(uri)
        published = true
        // Notification permission or viewer availability must never turn a published file into a failed save.
        runCatching { if (system?.notifies() == true) system.finished(key, name, uri) else system?.dismiss(key) }
    } catch (error: CancellationException) {
        runCatching { system?.dismiss(key) }
        throw error
    } catch (error: Exception) {
        runCatching { system?.failed(key, name, error.message ?: "The download could not be completed.") }
        throw error
    } finally {
        if (system != null && !published) content.delete(uri)
    }
}


/** A Save awaiting the explicit Download button; Cancel creates no destination and performs no transfer. */
sealed interface DownloadAsk {
    val title: String
    val detail: String
    data class File(val message: FerryMessage.File, val surface: PreviewSurface) : DownloadAsk {
        override val title get() = "Download file?"
        override val detail get() = "${message.file.name} · ${byteCount(message.file.size)}"
    }
    data class Group(val request: GroupSave, val surface: PreviewSurface, val size: Long) : DownloadAsk {
        private val files get() = if (request.ids.size == 1) "1 file" else "${request.ids.size} files"
        override val title get() = "Download $files?"
        override val detail get() = "$files as one ZIP · ${byteCount(size)}"
    }
    data class Export(val request: ExportZip, val timelineName: String) : DownloadAsk {
        override val title get() = "Download this timeline as one ZIP?"
        override val detail get() = "${request.name} · the transcript and original files of “$timelineName”"
    }
}
