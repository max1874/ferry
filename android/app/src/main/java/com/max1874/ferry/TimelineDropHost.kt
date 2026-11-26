package com.max1874.ferry

import android.app.Activity
import android.provider.DocumentsContract
import android.view.DragEvent
import android.widget.FrameLayout
import java.io.Closeable

/** Own platform drag dispatch while the timeline is visible: the text field's image-paste
 * receiver must never treat an external drop as a clipboard image or insert dropped text. */
internal class TimelineDropHost(
    private val activity: Activity,
    private val model: FerryViewModel,
    private val showTarget: (Boolean) -> Unit,
) : FrameLayout(activity) {
    override fun dispatchDragEvent(event: DragEvent): Boolean {
        val state = model.state.value
        if (event.action == DragEvent.ACTION_DRAG_ENDED || event.action == DragEvent.ACTION_DRAG_EXITED) showTarget(false)
        if (state.phase != ConnectionPhase.CONNECTED && state.phase != ConnectionPhase.OFFLINE) return super.dispatchDragEvent(event)
        if (state.bulkRecall != null) return false
        return when (event.action) {
            // ClipData itself is not available until DROP. In particular, text/plain can describe a .txt file.
            DragEvent.ACTION_DRAG_STARTED -> true
            DragEvent.ACTION_DRAG_ENTERED, DragEvent.ACTION_DRAG_LOCATION -> {
                showTarget(state.selectedFile == null && !state.preparingFile && !state.isSending)
                true
            }
            DragEvent.ACTION_DROP -> {
                showTarget(false)
                val clip = event.clipData ?: return false
                if (clip.itemCount != 1) return model.rejectDrop("Drop one file at a time.")
                val item = clip.getItemAt(0)
                val uri = item.uri
                if (item.intent != null || item.text != null || item.htmlText != null || uri?.scheme != "content" || uri.authority.isNullOrBlank()) {
                    return model.rejectDrop("Drop a file from a file provider, not text or a link.")
                }
                if ((DocumentsContract.isTreeUri(uri) && !DocumentsContract.isDocumentUri(activity, uri)) ||
                    (0 until clip.description.mimeTypeCount).any { directoryType(clip.description.getMimeType(it)) }) {
                    return model.rejectDrop("Drop a file, not a directory.")
                }
                model.dropContent(uri.toString(), activity.cacheDir) {
                    activity.requestDragAndDropPermissions(event)?.let { Closeable(it::release) }
                }
            }
            else -> true
        }
    }
}
