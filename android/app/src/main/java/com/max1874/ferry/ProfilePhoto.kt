package com.max1874.ferry

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Base64

internal const val HEADER_PHOTO_SIDE = 144
internal const val MAX_HEADER_PHOTO_BYTES = 8L shl 20
internal const val MAX_PHOTO_ENCODING = 160_000

internal fun decodeHeaderPhoto(encoded: String): Bitmap? = runCatching {
    require(encoded.length <= MAX_PHOTO_ENCODING)
    val bytes = Base64.getDecoder().decode(encoded)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    require(bounds.outWidth in 1..HEADER_PHOTO_SIDE && bounds.outHeight in 1..HEADER_PHOTO_SIDE)
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()

/** Read one raster, bounded both before and after decompression; discard its metadata when saving. */
internal fun headerPhotoSource(input: InputStream): Bitmap {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(out.size() + count <= MAX_HEADER_PHOTO_BYTES) { "Choose a raster photo under 8 MiB." }
        out.write(buffer, 0, count)
    }
    val bytes = out.toByteArray()
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    requireNotNull(previewSampleSize(options.outWidth, options.outHeight)) { "Unsupported or oversized photo." }
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) > 1024 * sample) sample *= 2
    options.inJustDecodeBounds = false
    options.inSampleSize = sample
    return oriented(bytes, requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { "Unsupported photo." })
}

internal fun centeredHeaderPhoto(source: Bitmap): String {
    val side = minOf(source.width, source.height)
    val left = (source.width - side) / 2
    val top = (source.height - side) / 2
    val square = Bitmap.createBitmap(HEADER_PHOTO_SIDE, HEADER_PHOTO_SIDE, Bitmap.Config.ARGB_8888)
    return try {
        Canvas(square).drawBitmap(source, Rect(left, top, left + side, top + side), Rect(0, 0, HEADER_PHOTO_SIDE, HEADER_PHOTO_SIDE),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        val out = ByteArrayOutputStream()
        check(square.compress(Bitmap.CompressFormat.PNG, 100, out)) { "Could not prepare photo." }
        Base64.getEncoder().encodeToString(out.toByteArray()).also { require(it.length <= MAX_PHOTO_ENCODING) { "Could not prepare photo." } }
    } finally { square.recycle() }
}

internal data class ExifTransform(val degrees: Int, val mirror: Boolean)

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

internal fun oriented(bytes: ByteArray, bitmap: Bitmap): Bitmap = oriented(ByteArrayInputStream(bytes), bitmap)

internal fun oriented(source: InputStream, bitmap: Bitmap): Bitmap {
    val orientation = try {
        ExifInterface(source).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: IOException) { ExifInterface.ORIENTATION_NORMAL }
    val transform = exifTransform(orientation)
    if (transform.degrees == 0 && !transform.mirror) return bitmap
    val matrix = Matrix().apply { setRotate(transform.degrees.toFloat()); if (transform.mirror) postScale(-1f, 1f) }
    val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (upright !== bitmap) bitmap.recycle()
    return upright
}
