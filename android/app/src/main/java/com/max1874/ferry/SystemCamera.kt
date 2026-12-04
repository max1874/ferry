package com.max1874.ferry

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private fun Context.outputUri(file: File): Uri = FileProvider.getUriForFile(this, "$packageName.camera", file)
private fun Context.revokeOutput(file: File) = revokeUriPermission(outputUri(file), grants)

class CameraProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String) = CameraFiles.openLive(uri.lastPathSegment) { super.openFile(uri, mode) }

    override fun onCreate(): Boolean {
        val app = requireNotNull(context)
        // Provider startup also runs if the system camera is first to reopen us after process death.
        CoroutineScope(Dispatchers.IO).launch {
            try { CameraFiles(app.cacheDir).cleanOrphans(app::revokeOutput) }
            catch (_: Exception) { Log.w("Ferry", "Could not clean interrupted camera output.") }
        }
        return super.onCreate()
    }
}

/** Register by random request key, not camera kind. A result from before a server change or
 * process death can never be mistaken for a newer shot. Rotation rebinds the original key.
 * This registration outlives the private composition (the lock removes it on pause).
 */
internal class SystemCamera(private val activity: ComponentActivity, private val model: FerryViewModel, restoredTicket: String?) {
    private val app = activity.applicationContext
    private var launcher: ActivityResultLauncher<Intent>? = null
    var ticket: String? = null
        private set

    init { (model.awaitingCameraTicket ?: restoredTicket)?.let(::bind) }

    private fun bind(id: String) {
        close()
        ticket = id
        launcher = activity.activityResultRegistry.register("ferry-camera:$id", ActivityResultContracts.StartActivityForResult()) {
            // Ignore ALL returned data, including thumbnails and gallery URIs.
            model.cameraResult(id, it.resultCode == Activity.RESULT_OK)
            ticket = null
        }
    }

    fun launch(kind: CameraKind) {
        val context = app // Only application context may be retained by the shot across rotation.
        val shot = model.startCamera { CameraFiles(context.cacheDir).create(kind, context::revokeOutput) } ?: return
        try {
            bind(shot.ticket)
            val uri = app.outputUri(shot.file)
            val intent = Intent(if (kind == CameraKind.Photo) MediaStore.ACTION_IMAGE_CAPTURE else MediaStore.ACTION_VIDEO_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = ClipData.newRawUri("Camera output", uri)
                addFlags(grants)
                if (kind == CameraKind.Video) {
                    putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1)
                    putExtra(MediaStore.EXTRA_SIZE_LIMIT, model.state.value.maxFileBytes) // Hint only. Enforce on import too.
                }
            }
            checkNotNull(launcher).launch(intent)
            model.cameraLaunched(shot.ticket)
        } catch (_: RuntimeException) {
            close()
            model.cameraResult(shot.ticket, false, "Could not open a system camera for this capture.")
        }
    }

    fun close() { launcher?.unregister(); launcher = null; ticket = null }
}
