package com.max1874.ferry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoCropTest {
    @Test fun rotationZoomAndExtremePanningKeepTheSavedSquareInsideTheSource() {
        for ((width, height) in listOf(1200 to 800, 800 to 1200)) {
            val crop = PhotoCrop(width, height)
            for (angle in listOf(-180.0, -45.0, 0.0, 31.0, 90.0, 180.0)) {
                for (zoom in listOf(1.0, 2.0, 3.0)) {
                    val frame = crop.panned(crop.turned(crop.zoomed(crop.centered(), zoom), angle), 10000.0, -10000.0, 256.0)
                    crop.corners(frame).forEach { (x, y) ->
                        assertTrue(x >= -0.000001 && x <= width + 0.000001)
                        assertTrue(y >= -0.000001 && y <= height + 0.000001)
                    }
                }
            }
            var frame = crop.centered()
            repeat(4) { frame = crop.rotatedClockwise(frame) }
            assertEquals(crop.centered(), frame)
            assertEquals(3.0, crop.zoomed(frame, 100.0).zoom, 0.0)
            assertEquals(1.0, crop.zoomed(frame, 0.0).zoom, 0.0)
        }
    }
}
