package com.max1874.ferry

internal data class ImageZoomFrame(val zoom: Float = 1f, val x: Float = 0f, val y: Float = 0f)

/** Bounds follow the fitted raster, not the empty letterbox. No decoded image is held here. */
internal class ImageZoomGeometry(private val imageWidth: Int, private val imageHeight: Int,
    private val viewWidth: Int, private val viewHeight: Int) {
    fun clamped(frame: ImageZoomFrame): ImageZoomFrame {
        if (imageWidth <= 0 || imageHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) return ImageZoomFrame()
        val zoom = frame.zoom.coerceIn(1f, 8f)
        val fit = minOf(viewWidth.toFloat() / imageWidth, viewHeight.toFloat() / imageHeight)
        val x = maxOf(0f, (imageWidth * fit * zoom - viewWidth) / 2f)
        val y = maxOf(0f, (imageHeight * fit * zoom - viewHeight) / 2f)
        // A non-pannable axis has one canonical state, including for negative input.
        return ImageZoomFrame(zoom, if (x == 0f) 0f else frame.x.coerceIn(-x, x),
            if (y == 0f) 0f else frame.y.coerceIn(-y, y))
    }

    fun zoomed(frame: ImageZoomFrame, zoom: Float, anchorX: Float = 0f, anchorY: Float = 0f): ImageZoomFrame {
        val next = zoom.coerceIn(1f, 8f)
        val ratio = next / frame.zoom
        return clamped(ImageZoomFrame(next, anchorX - (anchorX - frame.x) * ratio, anchorY - (anchorY - frame.y) * ratio))
    }

    fun panned(frame: ImageZoomFrame, x: Float, y: Float): ImageZoomFrame =
        clamped(frame.copy(x = frame.x + x, y = frame.y + y))
}
