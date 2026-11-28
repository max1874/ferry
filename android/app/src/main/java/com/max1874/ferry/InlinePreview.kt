package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory

// Even a small compressed file can describe an enormous bitmap. Reject implausible bounds
// and subsample normal full-resolution photos before allocating the display bitmap.
internal fun previewSampleSize(width: Int, height: Int): Int? {
    if (width <= 0 || height <= 0 || width.toLong() * height > 64_000_000) return null
    var sample = 1
    while (maxOf(width, height) > 1600 * sample) sample *= 2
    return sample
}

internal fun decodeInlinePreview(bytes: ByteArray): Bitmap? {
    if (bytes.size > FerryFile.MAX_INLINE_IMAGE_BYTES) return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    options.inSampleSize = previewSampleSize(options.outWidth, options.outHeight) ?: return null
    options.inJustDecodeBounds = false
    // Start the GPU texture upload from this worker thread (asynchronous on RenderThread), instead of
    // inside the first frame that draws the preview while the list scrolls.
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.apply { prepareToDraw() }
}
