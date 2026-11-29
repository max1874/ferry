package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.IOException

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
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
    return oriented(bytes, decoded).apply { prepareToDraw() }
}

/** EXIF orientation as a clockwise rotation followed by an optional horizontal mirror. */
internal data class ExifTransform(val degrees: Int, val mirror: Boolean)

/** Maps the EXIF orientation tag (1–8); unknown or missing values draw the raster as stored. */
internal fun exifTransform(orientation: Int): ExifTransform = when (orientation) {
    ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> ExifTransform(0, true)
    ExifInterface.ORIENTATION_ROTATE_180 -> ExifTransform(180, false)
    ExifInterface.ORIENTATION_FLIP_VERTICAL -> ExifTransform(180, true)
    ExifInterface.ORIENTATION_TRANSPOSE -> ExifTransform(90, true)
    ExifInterface.ORIENTATION_ROTATE_90 -> ExifTransform(90, false)
    ExifInterface.ORIENTATION_TRANSVERSE -> ExifTransform(270, true)
    ExifInterface.ORIENTATION_ROTATE_270 -> ExifTransform(270, false)
    else -> ExifTransform(0, false)
}

/**
 * BitmapFactory ignores EXIF, so a photo taken with the phone sideways decodes in sensor order.
 * Apply the file's orientation to the decoded raster for display only; the original bytes that are
 * uploaded or saved are never rewritten.
 */
internal fun oriented(bytes: ByteArray, bitmap: Bitmap): Bitmap {
    val orientation = try {
        ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (unreadable: IOException) {
        ExifInterface.ORIENTATION_NORMAL // No readable EXIF block (PNG, GIF, …): the raster is already upright.
    }
    val transform = exifTransform(orientation)
    if (transform.degrees == 0 && !transform.mirror) return bitmap
    val matrix = Matrix().apply { setRotate(transform.degrees.toFloat()); if (transform.mirror) postScale(-1f, 1f) }
    val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (upright !== bitmap) bitmap.recycle()
    return upright
}
