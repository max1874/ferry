package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Separate from FerryClient: the only input is a validated video ID. No session, headers,
 * message URL or browser context are shared, and neither bytes nor cookies are persisted. */
internal class YouTubeThumbnail(
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    suspend fun load(video: SiteLink.YouTube): Bitmap = withContext(Dispatchers.IO) {
        val bytes = jpeg(video)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (!validBounds(options.outMimeType, options.outWidth, options.outHeight)) throw IOException("Invalid thumbnail")
        options.inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: throw IOException("Invalid thumbnail")
    }

    internal suspend fun jpeg(video: SiteLink.YouTube): ByteArray = withTimeoutOrNull(8_000L) {
        withContext(Dispatchers.IO) {
            // Android URL connections can consult a process cookie handler. Ferry installs none;
            // fail closed rather than use an ambient cookie jar or temporarily change global state.
            if (CookieHandler.getDefault() != null) throw IOException("Cannot load a thumbnail privately")
            val connection = open(URL(video.thumbnailUrl))
            try {
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.allowUserInteraction = false
                connection.connectTimeout = 4_000
                connection.readTimeout = 4_000
                connection.setRequestProperty("Accept", "image/jpeg")
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("User-Agent", "ImagePreview")
                withBlockingCancellation(connection::disconnect) {
                    if (connection.responseCode != 200 || !connection.contentType?.substringBefore(';')?.trim().equals("image/jpeg", true) ||
                        connection.contentLengthLong > MAX_BYTES) throw IOException("Thumbnail unavailable")
                    connection.inputStream.use { input ->
                        val output = ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(chunk)
                            if (count < 0) break
                            if (output.size() + count > MAX_BYTES) throw IOException("Thumbnail too large")
                            output.write(chunk, 0, count)
                        }
                        output.toByteArray().also { bytes ->
                            if (bytes.size < 3 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() || bytes[2] != 0xff.toByte()) {
                                throw IOException("Invalid thumbnail JPEG")
                            }
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
        }
    } ?: throw IOException("Thumbnail timed out")

    companion object {
        const val MAX_BYTES = 1024 * 1024
        fun validBounds(mime: String?, width: Int, height: Int) =
            mime == "image/jpeg" && width in 1..1024 && height in 1..1024
    }
}
