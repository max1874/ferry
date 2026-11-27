package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONObject
import java.net.URI
import java.util.Base64

internal enum class PreviewSurface { Timeline, Favorites, Search }

internal val FerryUiState.activePreviewSurface: PreviewSurface? get() = when {
    locked || access != null || currentDevice == null || export != null || edit != null ||
        pasteOffer != null || bulkRecall?.phase == BulkRecallPhase.CONFIRMING -> null
    viewingFavorites -> PreviewSurface.Favorites
    search != null -> if (search.jump == null) PreviewSurface.Search else null
    else -> PreviewSurface.Timeline
}

/** The only image input is the Ferry response. Never resolve a URL from preview metadata. */
data class LinkPreview(val title: String?, val description: String?, val image: Bitmap?) {
    internal companion object {
        const val MAX_IMAGE_BYTES = 256 * 1024
        const val MAX_RESPONSE_BYTES = 384 * 1024

        fun decode(bytes: ByteArray, url: String): LinkPreview {
            require(bytes.size <= MAX_RESPONSE_BYTES)
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            val uri = URI(url)
            val repeated = listOf(url, uri.host, uri.host.removePrefix("www."), uri.rawAuthority, uri.rawAuthority + uri.rawPath, url.substringAfter("://"))
            fun detail(key: String, limit: Int): String? {
                val text = (json.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                return text.takeUnless { repeated.any { it.trimEnd('/').equals(text.trimEnd('/'), ignoreCase = true) } }?.take(limit)
            }
            val title = detail("title", 512)
            val description = detail("description", 2048)?.takeUnless { it.equals(title, ignoreCase = true) }
            val image = if (json.isNull("image")) null else decodeImage(json.getJSONObject("image"))
            if (image == null && title == null && description == null) throw FerryProtocolException("No preview information available.")
            return LinkPreview(title, description, image)
        }

        fun validDimensions(width: Int, height: Int) = width in 1..2048 && height in 1..2048 && width * height <= 2 * 1024 * 1024

        private fun decodeImage(json: JSONObject): Bitmap {
            val type = json.get("type")
            require(type == "image/jpeg" || type == "image/png")
            val encoded = json.get("data") as String
            require(encoded.length in 4..4 * ((MAX_IMAGE_BYTES + 2) / 3))
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size in 1..MAX_IMAGE_BYTES && Base64.getEncoder().encodeToString(bytes) == encoded)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            require(bounds.outMimeType == type && validDimensions(bounds.outWidth, bounds.outHeight))
            // The card is small. Bound the decoded raster independently of the wire size.
            bounds.inSampleSize = if (maxOf(bounds.outWidth, bounds.outHeight) > 1024) 2 else 1
            bounds.inJustDecodeBounds = false
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) ?: throw FerryProtocolException("Invalid preview image.")
        }
    }
}
