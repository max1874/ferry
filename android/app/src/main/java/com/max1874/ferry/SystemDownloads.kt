package com.max1874.ferry

import android.app.DownloadManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap

/**
 * Save on Android 10+ writes into the public Downloads collection, and the system shows it like any other
 * download: a progress notification, then one that opens the saved file itself (an `.apk` opens the installer),
 * or the Downloads app when no installed app opens that type.
 *
 * The bytes still travel through the app's own authenticated transfer. `DownloadManager` cannot keep its rules:
 * it would store the device's bearer token in the system download database, it follows redirects (carrying that
 * header to wherever they point), and it cannot enforce the exact declared size or the exact `/api/v1/files/<id>`
 * path the in-app transfer checks. Below Android 10 there is no Downloads collection without a storage
 * permission, so Save keeps the system "Save to" picker there.
 */
interface DownloadHost {
    /** Whether public Downloads can be written without a storage permission (Android 10+). */
    val available: Boolean
    /** A pending, not yet visible Downloads entry for [name]; throws when it cannot be created. */
    fun create(name: String): String
    /** Makes a completely written entry visible to the Downloads app and other apps. */
    fun publish(uri: String)
    /** Whether the system shows this app's notifications; otherwise the app reports completion itself. */
    fun notifies(): Boolean
    /** [total] null: the size is not known in advance (a group ZIP). */
    fun progress(key: String, name: String, written: Long, total: Long?)
    /** [uri] is the published entry from [create]; tapping the notification opens it. */
    fun finished(key: String, name: String, uri: String)
    fun failed(key: String, name: String, reason: String)
    fun dismiss(key: String)
}

/** Progress updates only when the visible value changes: whole percents, or every MiB when the size is unknown. */
internal fun downloadStep(written: Long, total: Long?): Long =
    if (total == null) written shr 20 else if (total <= 0L) 100L else (written.coerceIn(0L, total) * 100 / total)

/** The type used only to open a saved file; MediaStore keeps deriving its own from the name (see [AndroidDownloadHost.create]). */
internal fun downloadMimeType(name: String, lookup: (String) -> String?): String? {
    val dot = name.lastIndexOf('.')
    if (dot < 0 || dot == name.length - 1) return null
    val extension = name.substring(dot + 1).lowercase()
    if (extension == "apk") return APK_MIME
    return lookup(extension)?.takeIf { it.isNotBlank() }
}

internal const val APK_MIME = "application/vnd.android.package-archive"

/** What tapping "Download complete" does. */
internal sealed interface DownloadOpen {
    /** ACTION_VIEW on the entry with this exact type. */
    data class View(val mimeType: String) : DownloadOpen
    /** Unknown type: ACTION_VIEW with any type, through the system chooser. */
    data object Choose : DownloadOpen
    /** Nothing opens it: the Downloads app, which lists the file. */
    data object Downloads : DownloadOpen
}

internal fun downloadOpen(name: String, lookup: (String) -> String?, canOpen: (String) -> Boolean): DownloadOpen {
    val type = downloadMimeType(name, lookup)
    return when {
        type != null -> if (canOpen(type)) DownloadOpen.View(type) else DownloadOpen.Downloads
        canOpen(ANY_TYPE) -> DownloadOpen.Choose
        else -> DownloadOpen.Downloads
    }
}

private const val ANY_TYPE = "*/*"

internal class AndroidDownloadHost(private val context: Context) : DownloadHost {
    private val manager = context.getSystemService(NotificationManager::class.java)

    init {
        manager?.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
    }

    override val available = Build.VERSION.SDK_INT >= 29

    override fun create(name: String): String {
        check(Build.VERSION.SDK_INT >= 29) { "Downloads needs Android 10 or later." }
        val values = ContentValues().apply {
            // No MIME_TYPE: MediaStore then derives it from the name. Given a type whose usual extension differs
            // (text/plain for notes.md), it would append that extension and change the original filename.
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        return checkNotNull(uri) { "Downloads is unavailable." }.toString()
    }

    override fun publish(uri: String) {
        check(Build.VERSION.SDK_INT >= 29)
        val values = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
        check(context.contentResolver.update(Uri.parse(uri), values, null, null) == 1) { "The file could not be published to Downloads." }
    }

    override fun notifies() = FerryNotices.allowed(context)

    private fun builder(name: String) = Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ferry_notification)
        .setContentTitle(name).setVisibility(Notification.VISIBILITY_PRIVATE)

    private fun viewDownloads(): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)

    private fun view(uri: Uri, type: String) = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    /** The saved file itself; the Downloads app only when no installed app can open it. */
    private fun openFile(key: String, name: String, uri: String): PendingIntent {
        val entry = Uri.parse(uri)
        val packages = context.packageManager
        // The manifest's <queries> makes viewer apps visible to this check on Android 11+.
        val intent = when (val open = downloadOpen(name, { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) },
            { type -> view(entry, type).resolveActivity(packages) != null })) {
            is DownloadOpen.View -> view(entry, open.mimeType)
            DownloadOpen.Choose -> Intent.createChooser(view(entry, ANY_TYPE), null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            DownloadOpen.Downloads -> return viewDownloads()
        }
        return PendingIntent.getActivity(context, key.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    override fun progress(key: String, name: String, written: Long, total: Long?) = post(key, builder(name)
        .setContentText("Downloading…").setCategory(Notification.CATEGORY_PROGRESS).setOngoing(true).setOnlyAlertOnce(true)
        .setProgress(100, if (total == null) 0 else downloadStep(written, total).toInt(), total == null).build())

    override fun finished(key: String, name: String, uri: String) = post(key, builder(name)
        .setContentText("Download complete").setContentIntent(openFile(key, name, uri)).setAutoCancel(true).build())

    override fun failed(key: String, name: String, reason: String) = post(key, builder(name)
        .setContentText("Download failed").setStyle(Notification.BigTextStyle().bigText("Download failed. $reason")).setAutoCancel(true).build())

    override fun dismiss(key: String) { manager?.cancel(key, ID) }

    private fun post(key: String, notification: Notification) {
        if (!FerryNotices.allowed(context)) return
        try {
            manager?.notify(key, ID, notification)
        } catch (error: SecurityException) {
            Log.w(FerryNotices.TAG, "Download notification not posted: ${error.javaClass.simpleName}") // Permission revoked since the check.
        }
    }

    private companion object {
        const val CHANNEL = "downloads"
        const val ID = 4 // FerryNotices uses 1–3.
    }
}
