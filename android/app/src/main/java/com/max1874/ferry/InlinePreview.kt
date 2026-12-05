package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory

// Compressed bytes are not a bound on decoded memory. Inspect dimensions before allocating.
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
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    // Match the profile photo decoder: rotate/mirror display pixels, preserving the original attachment.
    return oriented(bytes, decoded).apply { prepareToDraw() }
}
